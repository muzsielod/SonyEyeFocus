package com.muzsielod.sonyeyefocus;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Opt-in diagnostic sessions. No writer, queue activity, or crash hook exists while OFF.
 * Active sessions use a bounded queue and a dedicated background writer.
 */
final class AppLog {
    private static final String TAG = "SonyEyeFocus";
    private static final String DIRECTORY = "SonyEye";
    private static final String FILE_PREFIX = "log";
    private static final String FILE_SUFFIX = ".txt";
    // One sequential filename is reserved per launcher entry. The file is created
    // and synced immediately when automatic startup logging begins.
    private static volatile String activeFileName;
    private static boolean activeFileNameResolved;
    private static final int MAX_PENDING_ENTRIES = 128;
    private static final long MAX_LOG_FILE_BYTES = 1024L * 1024L;
    private static final int MAX_LOG_READ_BYTES = 256 * 1024;
    private static final int MAX_BATCH_CHARS = 200 * 1024;
    private static final long FLUSH_TIMEOUT_MS = 4000L;
    private static final long LOG_BATCH_DELAY_MS = 650L;

    private static final Object QUEUE_LOCK = new Object();
    private static final Object FILE_LOCK = new Object();
    private static final ArrayList<String> PENDING = new ArrayList<String>();

    private static boolean crashHandlerInstalled;
    private static boolean drainScheduled;
    private static boolean fallbackDrainRunning;
    private static volatile boolean stopping;
    private static long droppedEntries;
    private static Context appContext;
    private static HandlerThread writerThread;
    private static Handler writerHandler;
    private static volatile boolean externalStorageWriteFailed;
    private static volatile boolean loggingEnabled;
    private static Thread.UncaughtExceptionHandler previousCrashHandler;
    private static Thread.UncaughtExceptionHandler loggingCrashHandler;

    private AppLog() {}

    /** Called by the Application class; this only retains context and performs no logging I/O. */
    static void initialize(Context context) {
        Context app = applicationContext(context);
        synchronized (QUEUE_LOCK) {
            appContext = app;
        }
    }

    /**
     * Called by the launcher Activity for each new app entry. This is intentionally
     * separate from Application.onCreate because Android may keep the process alive
     * after the launcher Activity has finished.
     */
    static void beginApplicationRun(Context context) {
        final Context app = applicationContext(context);
        if (app == null) return;
        synchronized (QUEUE_LOCK) {
            appContext = app;
        }
        synchronized (FILE_LOCK) {
            // Do not move an active session to a different file.
            if (loggingEnabled) return;
            activeFileName = nextAvailableRunFileName(app);
            activeFileNameResolved = false;
        }
    }

    /** Starts automatic logging into this launch's sequential file; prior logs are preserved. */
    static boolean startSession(Context context) {
        final Context app = applicationContext(context);
        if (app == null) return false;
        ensureUniqueRunFileName(app);
        synchronized (QUEUE_LOCK) {
            if (loggingEnabled) return false;
            appContext = app;
            PENDING.clear();
            drainScheduled = false;
            fallbackDrainRunning = false;
            droppedEntries = 0L;
            externalStorageWriteFailed = false;
            stopping = false;
            loggingEnabled = true;
            ensureWriterLocked(app);
        }
        PerformanceMonitor.reset();
        installCrashHandler(app);
        boolean headerWritten = writeSessionHeader(app);
        writeEvent(app, "Logging session started automatically at application launch; detailed diagnostics enabled");
        if (!headerWritten) {
            Log.e(TAG, "Could not create the initial diagnostic log in shared or private storage");
        }
        return headerWritten;
    }

    /**
     * Writes and syncs the session-end marker before disabling the logger and shutting down
     * its worker. If the flush cannot be confirmed, logging remains active for another attempt.
     */
    static boolean stopSession(Context context) {
        final Context app = applicationContext(context);
        synchronized (QUEUE_LOCK) {
            if (!loggingEnabled) return true;
            if (stopping) return false;
            stopping = true;
            PENDING.add(formatEntry("SONY EYEFOCUS SESSION STOP"));
            scheduleDrainLocked(true);
        }

        if (!flushPending(app) || !syncActiveLog(app)) {
            synchronized (QUEUE_LOCK) {
                stopping = false;
                QUEUE_LOCK.notifyAll();
            }
            return false;
        }

        HandlerThread thread;
        synchronized (QUEUE_LOCK) {
            if (!PENDING.isEmpty() || fallbackDrainRunning) {
                stopping = false;
                scheduleDrainLocked(true);
                return false;
            }
            loggingEnabled = false;
            stopping = false;
            if (writerHandler != null) writerHandler.removeCallbacks(drainRunnable);
            thread = writerThread;
            writerHandler = null;
            writerThread = null;
            drainScheduled = false;
            fallbackDrainRunning = false;
            QUEUE_LOCK.notifyAll();
        }
        if (thread != null) thread.quit();
        uninstallCrashHandler();
        return true;
    }

    static boolean isLoggingEnabled() {
        return loggingEnabled;
    }

    private static synchronized void installCrashHandler(final Context context) {
        if (crashHandlerInstalled || !loggingEnabled) return;
        final Context app = applicationContext(context);
        previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler();
        loggingCrashHandler = new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    writeException(app, "UNCAUGHT EXCEPTION on thread "
                            + (thread == null ? "unknown" : thread.getName()), error);
                } catch (Throwable ignored) {
                    // Preserve the platform's original uncaught-exception handling.
                }
                if (previousCrashHandler != null) previousCrashHandler.uncaughtException(thread, error);
                else if (error != null) error.printStackTrace();
            }
        };
        Thread.setDefaultUncaughtExceptionHandler(loggingCrashHandler);
        crashHandlerInstalled = true;
        writeEvent(app, "Crash handler installed for this logging session");
    }

    private static synchronized void uninstallCrashHandler() {
        if (!crashHandlerInstalled) return;
        if (Thread.getDefaultUncaughtExceptionHandler() == loggingCrashHandler) {
            Thread.setDefaultUncaughtExceptionHandler(previousCrashHandler);
        }
        loggingCrashHandler = null;
        previousCrashHandler = null;
        crashHandlerInstalled = false;
    }

    /** Return the first unused sequential filename, preserving all earlier launch files. */
    private static String nextAvailableRunFileName(Context context) {
        long sequence = 1L;
        while (sequence < Long.MAX_VALUE) {
            String digits = String.valueOf(sequence);
            StringBuilder padded = new StringBuilder();
            for (int i = digits.length(); i < 3; i++) padded.append('0');
            padded.append(digits);
            String candidate = FILE_PREFIX + padded.toString() + FILE_SUFFIX;
            if (!runFileExists(context, candidate)) return candidate;
            sequence++;
        }
        throw new IllegalStateException("No available sequential diagnostic log filename");
    }

    /** Reserve the selected launch filename without ever replacing an existing file. */
    private static void ensureUniqueRunFileName(Context context) {
        synchronized (FILE_LOCK) {
            if (activeFileName == null) {
                activeFileName = nextAvailableRunFileName(context);
            }
            if (activeFileNameResolved) return;
            while (runFileExists(context, activeFileName)) {
                activeFileName = nextAvailableRunFileName(context);
            }
            activeFileNameResolved = true;
        }
    }

    private static boolean runFileExists(Context context, String fileName) {
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root != null) {
                File directory = new File(root, DIRECTORY);
                File active = new File(directory, fileName);
                if (active.exists() || previousSegmentFile(active).exists()) return true;
            }
        } catch (Throwable ignored) {}
        try {
            File directory = context == null ? null : context.getFilesDir();
            if (directory == null) return false;
            File active = new File(directory, "diagnostics-" + fileName);
            return active.exists() || previousSegmentFile(active).exists();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String currentFileName() {
        String name = activeFileName;
        if (name != null) return name;
        synchronized (FILE_LOCK) {
            if (activeFileName == null) activeFileName = nextAvailableRunFileName(appContext);
            return activeFileName;
        }
    }

    private static File previousSegmentFile(File activeFile) {
        String name = activeFile.getName();
        int extension = name.lastIndexOf('.');
        String previousName = extension <= 0
                ? name + ".previous"
                : name.substring(0, extension) + ".previous" + name.substring(extension);
        return new File(activeFile.getParentFile(), previousName);
    }

    private static boolean writeSessionHeader(Context context) {
        StringBuilder header = new StringBuilder();
        header.append("============================================================\n");
        header.append("SONY EYEFOCUS SESSION START\n");
        header.append("Clock: ").append(readableTime()).append('\n');
        header.append("Package: ").append(context == null ? "unknown" : context.getPackageName()).append('\n');
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(
                    context.getPackageName(), 0);
            header.append("App version: ").append(info.versionName)
                    .append(" (code ").append(info.versionCode).append(")\n");
        } catch (Throwable error) {
            header.append("App version: unavailable (").append(error).append(")\n");
        }
        header.append("Android: ").append(Build.VERSION.RELEASE)
                .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        header.append("Device: manufacturer=").append(Build.MANUFACTURER)
                .append(", model=").append(Build.MODEL)
                .append(", product=").append(Build.PRODUCT)
                .append(", board=").append(Build.BOARD)
                .append(", hardware=").append(Build.HARDWARE).append('\n');
        header.append("Process: pid=").append(Process.myPid())
                .append(", name=").append(Thread.currentThread().getName()).append('\n');
        header.append("Camera target: Sony A7 ILCE-7, firmware 3.20 ")
                .append("(project target; not dynamically queried at startup)\n");
        header.append("External storage: state=").append(Environment.getExternalStorageState())
                .append(", root=").append(Environment.getExternalStorageDirectory())
                .append(", log=").append(expectedExternalPath()).append('\n');
        header.append("Writer: created automatically during main application launch\n");
        header.append("Logging mode: automatic from app launch until the app exits or logging is explicitly stopped\n");
        header.append("============================================================");
        // Create the file immediately and sync the launch header before returning to
        // the UI. Do not rely on the delayed background queue for first-file creation.
        return appendBatch(context, formatEntry(header.toString()), true);
    }

    private static String readableTime() {
        long wallClock = System.currentTimeMillis();
        long elapsed = SystemClock.elapsedRealtime();
        if (wallClock < 1577836800000L) {
            return "device wall clock not set; boot+"
                    + formatElapsedDuration(elapsed);
        }
        try {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
                    .format(new Date(wallClock)) + "; boot+"
                    + formatElapsedDuration(elapsed);
        } catch (Throwable ignored) {
            return "device wall clock unavailable; boot+"
                    + formatElapsedDuration(elapsed);
        }
    }

    /**
     * Human-readable elapsed time since Android boot. Kept alongside wall-clock
     * timestamps so callback latency and event ordering remain diagnosable even
     * when the camera clock is unset or adjusted during a logging session.
     */
    private static String formatElapsedDuration(long elapsedMillis) {
        long value = Math.max(0L, elapsedMillis);
        long hours = value / 3600000L;
        long minutes = (value / 60000L) % 60L;
        long seconds = (value / 1000L) % 60L;
        long millis = value % 1000L;
        return twoDigits(hours) + ":" + twoDigits(minutes) + ":"
                + twoDigits(seconds) + "." + threeDigits(millis);
    }

    private static String twoDigits(long value) {
        return value < 10L ? "0" + value : String.valueOf(value);
    }

    private static String threeDigits(long value) {
        if (value < 10L) return "00" + value;
        if (value < 100L) return "0" + value;
        return String.valueOf(value);
    }

    /** All diagnostic detail is recorded only while the user-started session is active. */
    static void write(Context context, String message) {
        if (loggingEnabled) enqueue(context, message, false);
    }

    static void writeEvent(Context context, String message) {
        if (loggingEnabled) enqueue(context, message, false);
    }

    static void writeWarning(Context context, String message) {
        if (loggingEnabled) enqueue(context,
                "WARNING: " + (message == null ? "null" : message), true);
    }

    private static void enqueue(Context context, String message, boolean immediate) {
        if (!loggingEnabled || stopping) return;
        String safeMessage = message == null ? "null" : message;
        synchronized (QUEUE_LOCK) {
            if (!loggingEnabled || stopping) return;
            Context app = applicationContext(context);
            if (app != null) appContext = app;
            if (PENDING.size() >= MAX_PENDING_ENTRIES) {
                PENDING.remove(0);
                droppedEntries++;
            }
            PENDING.add(formatEntry(safeMessage));
            scheduleDrainLocked(immediate);
        }
    }

    /** Exceptions are synchronously flushed and fsynced during an active logging session. */
    static void writeException(Context context, String message, Throwable error) {
        if (!loggingEnabled || stopping) return;
        StringWriter trace = new StringWriter();
        if (error != null) error.printStackTrace(new PrintWriter(trace));
        String full = message + (error == null ? "" : "\n" + trace.toString());
        Log.e(TAG, full);
        flushPending(context);
        appendBatch(context, formatEntry("CRITICAL " + full), true);
    }

    private static String formatEntry(String message) {
        long wallClock = System.currentTimeMillis();
        long elapsed = SystemClock.elapsedRealtime();
        StringBuilder entry = new StringBuilder(96 + (message == null ? 4 : message.length()));
        if (wallClock >= 1577836800000L) {
            try {
                entry.append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
                        .format(new Date(wallClock)));
            } catch (Throwable ignored) {
                entry.append("CLOCK-UNAVAILABLE");
            }
        } else {
            // Do not turn an unset A7 clock into a misleading 1970 date.
            entry.append("CLOCK-UNSET");
        }
        entry.append(" [boot+").append(formatElapsedDuration(elapsed)).append("] [")
                .append(Thread.currentThread().getName()).append("] ")
                .append(message == null ? "null" : message).append("\n");
        return entry.toString();
    }

    private static void ensureWriterLocked(Context context) {
        if (writerHandler != null) return;
        Context app = applicationContext(context);
        if (app != null) appContext = app;
        try {
            writerThread = new HandlerThread("EyeFocusLogWriter");
            writerThread.start();
            writerHandler = new Handler(writerThread.getLooper());
        } catch (Throwable error) {
            writerHandler = null;
            writerThread = null;
            Log.e(TAG, "Could not start HandlerThread; using dedicated fallback writer", error);
        }
    }

    private static Context applicationContext(Context context) {
        if (context == null) return appContext;
        Context app = context.getApplicationContext();
        return app == null ? context : app;
    }

    /** Must be called while QUEUE_LOCK is held. */
    private static void scheduleDrainLocked(boolean immediate) {
        if (drainScheduled) {
            if (!immediate) return;
            if (writerHandler != null) writerHandler.removeCallbacks(drainRunnable);
        } else {
            drainScheduled = true;
        }

        if (writerHandler != null) {
            boolean queued = immediate
                    ? writerHandler.post(drainRunnable)
                    : writerHandler.postDelayed(drainRunnable, LOG_BATCH_DELAY_MS);
            if (queued) return;
        }

        if (fallbackDrainRunning) return;
        drainScheduled = false;
        fallbackDrainRunning = true;
        try {
            Thread fallback = new Thread(new Runnable() {
                public void run() {
                    drainFallbackOnWriter();
                }
            }, "EyeFocusLogFallback");
            fallback.setDaemon(true);
            fallback.setPriority(Thread.NORM_PRIORITY - 1);
            fallback.start();
            drainScheduled = true;
        } catch (Throwable error) {
            fallbackDrainRunning = false;
            drainScheduled = false;
            Log.e(TAG, "Could not start fallback log writer; entries remain queued", error);
        }
    }

    private static final Runnable drainRunnable = new Runnable() {
        public void run() {
            drainPendingOnWriter();
        }
    };

    private static void drainPendingOnWriter() {
        while (true) {
            List<String> batch;
            Context context;
            synchronized (QUEUE_LOCK) {
                if (PENDING.isEmpty()) {
                    drainScheduled = false;
                    QUEUE_LOCK.notifyAll();
                    return;
                }
                batch = new ArrayList<String>(PENDING);
                PENDING.clear();
                context = appContext;
            }
            appendBatch(context, join(batch), false);
        }
    }

    /** Fallback writer uses the same queue and never writes on the caller's camera/UI thread. */
    private static void drainFallbackOnWriter() {
        while (true) {
            List<String> batch;
            Context context;
            synchronized (QUEUE_LOCK) {
                if (PENDING.isEmpty()) {
                    drainScheduled = false;
                    fallbackDrainRunning = false;
                    QUEUE_LOCK.notifyAll();
                    return;
                }
                batch = new ArrayList<String>(PENDING);
                PENDING.clear();
                context = appContext;
            }
            appendBatch(context, join(batch), false);
        }
    }

    private static String join(List<String> batch) {
        StringBuilder contents = new StringBuilder();
        for (int i = 0; i < batch.size(); i++) contents.append(batch.get(i));
        return contents.toString();
    }

    private static boolean flushPending(Context context) {
        final CountDownLatch flushed = new CountDownLatch(1);
        Handler handler;
        boolean drainHere = false;
        synchronized (QUEUE_LOCK) {
            if (!loggingEnabled) return true;
            handler = writerHandler;
            if (Thread.currentThread() == writerThread) {
                drainHere = true;
            } else if (handler == null) {
                scheduleDrainLocked(true);
            }
        }
        if (drainHere) {
            drainPendingOnWriter();
            synchronized (QUEUE_LOCK) {
                return PENDING.isEmpty();
            }
        }
        if (handler == null) {
            long deadline = System.currentTimeMillis() + FLUSH_TIMEOUT_MS;
            synchronized (QUEUE_LOCK) {
                while ((!PENDING.isEmpty() || fallbackDrainRunning)
                        && System.currentTimeMillis() < deadline) {
                    try {
                        QUEUE_LOCK.wait(100L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return PENDING.isEmpty() && !fallbackDrainRunning;
            }
        }
        if (!handler.post(new Runnable() {
            public void run() {
                try {
                    drainPendingOnWriter();
                } finally {
                    flushed.countDown();
                }
            }
        })) {
            synchronized (QUEUE_LOCK) {
                scheduleDrainLocked(true);
            }
            long deadline = System.currentTimeMillis() + FLUSH_TIMEOUT_MS;
            synchronized (QUEUE_LOCK) {
                while ((!PENDING.isEmpty() || fallbackDrainRunning)
                        && System.currentTimeMillis() < deadline) {
                    try {
                        QUEUE_LOCK.wait(100L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return PENDING.isEmpty() && !fallbackDrainRunning;
            }
        }
        try {
            if (!flushed.await(FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return false;
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return false;
        }
        synchronized (QUEUE_LOCK) {
            return PENDING.isEmpty() && !fallbackDrainRunning;
        }
    }

    private static boolean appendBatch(Context context, String contents, boolean sync) {
        if (contents == null || contents.length() == 0) return true;
        String boundedContents = boundBatch(contents);
        byte[] bytes;
        try {
            bytes = boundedContents.getBytes("UTF-8");
        } catch (Exception error) {
            Log.e(TAG, "Cannot encode diagnostic log batch", error);
            return false;
        }

        synchronized (FILE_LOCK) {
            File file = getExternalFile();
            if (file == null) {
                externalStorageWriteFailed = true;
                return writePrivateFallback(context, "SHARED LOG DIRECTORY UNAVAILABLE:\n"
                        + boundedContents, sync);
            }

            rotateIfNeeded(file, bytes.length);
            FileOutputStream output = null;
            try {
                output = new FileOutputStream(file, true);
                output.write(bytes);
                output.flush();
                if (sync) output.getFD().sync();
                externalStorageWriteFailed = false;
                return true;
            } catch (Exception error) {
                externalStorageWriteFailed = true;
                Log.e(TAG, "Cannot append diagnostic log at " + file.getAbsolutePath(), error);
                return writePrivateFallback(context, "EXTERNAL LOG WRITE FAILED: " + error
                        + "\nStorage state: " + Environment.getExternalStorageState()
                        + "\nOriginal entries:\n" + boundedContents, sync);
            } finally {
                if (output != null) try { output.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static String boundBatch(String contents) {
        if (contents.length() <= MAX_BATCH_CHARS) return contents;
        int start = contents.length() - MAX_BATCH_CHARS;
        int newline = contents.indexOf('\n', start);
        if (newline >= 0 && newline + 1 < contents.length()) start = newline + 1;
        return "[Older log content omitted to keep the log bounded.]\n"
                + contents.substring(start);
    }

    /** Retains at most one previous segment for this run plus its active log, each around 1 MB. */
    private static void rotateIfNeeded(File file, int incomingBytes) {
        if (file == null || !file.exists()
                || file.length() + (long) incomingBytes <= MAX_LOG_FILE_BYTES) return;
        File previous = previousSegmentFile(file);
        if (previous.exists() && !previous.delete()) {
            Log.e(TAG, "Could not delete previous diagnostic log " + previous.getAbsolutePath());
            return;
        }
        if (!file.renameTo(previous)) {
            Log.e(TAG, "Could not rotate diagnostic log " + file.getAbsolutePath());
        } else {
            Log.i(TAG, "Rotated diagnostic log; previous file=" + previous.getAbsolutePath());
        }
    }

    private static boolean writePrivateFallback(Context context, String message, boolean sync) {
        File file = getPrivateFile(context);
        if (file == null) return false;
        String boundedMessage = boundBatch(message);
        byte[] bytes;
        try {
            // The entries already contain their formatted wall-clock/boot timestamps.
            // Do not prepend a raw epoch value here; it would duplicate and obscure them.
            bytes = boundedMessage.getBytes("UTF-8");
        } catch (Exception error) {
            Log.e(TAG, "Cannot encode private diagnostic log batch", error);
            return false;
        }
        rotateIfNeeded(file, bytes.length);
        FileOutputStream output = null;
        try {
            output = new FileOutputStream(file, true);
            output.write(bytes);
            output.flush();
            if (sync) output.getFD().sync();
            return true;
        } catch (Exception error) {
            Log.e(TAG, "Private diagnostic fallback also failed", error);
            return false;
        } finally {
            if (output != null) try { output.close(); } catch (Exception ignored) {}
        }
    }

    static synchronized String readAll(Context context) {
        flushPending(context);
        synchronized (FILE_LOCK) {
            File file = externalStorageWriteFailed ? null : getExternalFile();
            if (file == null || !file.exists()) file = getPrivateFile(context);
            if (file == null || !file.exists()) return "No diagnostic log has been created yet.";

            StringBuilder text = new StringBuilder();
            File previous = previousSegmentFile(file);
            if (previous.exists()) {
                text.append("===== PREVIOUS LOG (recent portion) =====\n");
                text.append(readFileTail(previous, MAX_LOG_READ_BYTES)).append('\n');
            }
            text.append("===== CURRENT LOG (recent portion) =====\n");
            text.append(readFileTail(file, MAX_LOG_READ_BYTES));
            if (droppedEntries > 0L) {
                text.append("\nNOTE: ").append(droppedEntries)
                        .append(" low-priority log entries were dropped because the queue was full.\n");
            }
            return text.toString();
        }
    }

    private static String readFileTail(File file, int maxBytes) {
        FileInputStream input = null;
        BufferedReader reader = null;
        try {
            long length = file.length();
            long remaining = Math.max(0L, length - maxBytes);
            input = new FileInputStream(file);
            while (remaining > 0L) {
                long skipped = input.skip(remaining);
                if (skipped <= 0L) {
                    if (input.read() < 0) break;
                    skipped = 1L;
                }
                remaining -= skipped;
            }
            reader = new BufferedReader(new InputStreamReader(input, "UTF-8"));
            input = null;
            if (length > maxBytes) reader.readLine();
            StringBuilder tail = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) tail.append(line).append('\n');
            return tail.toString();
        } catch (Exception error) {
            return "Unable to read " + file.getName() + ": " + error;
        } finally {
            if (reader != null) try { reader.close(); } catch (Exception ignored) {}
            if (input != null) try { input.close(); } catch (Exception ignored) {}
        }
    }

    static String readRecent(Context context, int maxChars) {
        String text = readAll(context);
        if (maxChars <= 0 || text.length() <= maxChars) return text;
        int start = text.length() - maxChars;
        int newline = text.indexOf('\n', start);
        if (newline >= 0 && newline + 1 < text.length()) start = newline + 1;
        return "[Earlier diagnostic text hidden in this view.]\n" + text.substring(start);
    }

    /**
     * Forces pending events to disk and syncs the live log. The export control does not
     * replace the active file; the log is already continuously updated during normal use.
     */
    static String exportLog(Context context) {
        if (!loggingEnabled) return "Logging is OFF; no active session to export.";
        if (!flushPending(context)) return "EXPORT FAILED: pending log entries could not be flushed.";
        synchronized (FILE_LOCK) {
            if (!externalStorageWriteFailed) {
                File file = getExternalFile();
                String result = syncFile(file);
                if (result != null) {
                    externalStorageWriteFailed = false;
                    return result + " (live log flushed and synced)";
                }
                externalStorageWriteFailed = true;
            }

            File privateFile = getPrivateFile(context);
            String privateResult = syncFile(privateFile);
            if (privateResult != null) {
                return privateResult + " (private app-storage fallback; not directly visible over USB)";
            }
            return "EXPORT FAILED: shared and private diagnostic log files could not be synced; "
                    + "storageState=" + Environment.getExternalStorageState();
        }
    }

    /** Fsync the active shared log, or the private fallback if shared storage failed. */
    private static boolean syncActiveLog(Context context) {
        synchronized (FILE_LOCK) {
            File file = externalStorageWriteFailed ? getPrivateFile(context) : getExternalFile();
            return syncFile(file) != null;
        }
    }

    private static String syncFile(File file) {
        if (file == null) return null;
        FileOutputStream output = null;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory()
                    && !parent.mkdirs() && !parent.isDirectory()) return null;
            output = new FileOutputStream(file, true);
            output.flush();
            output.getFD().sync();
            return file.getAbsolutePath();
        } catch (Exception error) {
            Log.e(TAG, "Could not sync diagnostic log " + file.getAbsolutePath(), error);
            return null;
        } finally {
            if (output != null) try { output.close(); } catch (Exception ignored) {}
        }
    }

    static String filePath(Context context) {
        if (externalStorageWriteFailed) {
            File fallback = getPrivateFile(context);
            return fallback == null ? "shared storage failed; private fallback unavailable"
                    : "PRIVATE FALLBACK: " + fallback.getAbsolutePath();
        }
        return expectedExternalPath();
    }

    private static String expectedExternalPath() {
        try {
            File root = Environment.getExternalStorageDirectory();
            return root == null ? "external storage root unavailable"
                    : new File(new File(root, DIRECTORY), currentFileName()).getAbsolutePath();
        } catch (Throwable error) {
            return "external log path unavailable: " + error;
        }
    }

    private static File getExternalFile() {
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root == null) throw new IllegalStateException("external storage root is null");
            File directory = new File(root, DIRECTORY);
            if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
                throw new IllegalStateException("Cannot create " + directory
                        + "; rootExists=" + root.exists()
                        + "; rootDirectory=" + root.isDirectory()
                        + "; rootWritable=" + root.canWrite()
                        + "; storageState=" + Environment.getExternalStorageState());
            }
            return new File(directory, currentFileName());
        } catch (Throwable error) {
            Log.e(TAG, "Cannot prepare shared diagnostic log", error);
            return null;
        }
    }

    private static File getPrivateFile(Context context) {
        try {
            if (context == null) return null;
            File directory = context.getFilesDir();
            if (directory == null) return null;
            if (!directory.exists() && !directory.mkdirs() && !directory.exists()) return null;
            return new File(directory, "diagnostics-" + currentFileName());
        } catch (Throwable ignored) {
            return null;
        }
    }

    static long droppedEntryCount() {
        synchronized (QUEUE_LOCK) {
            return droppedEntries;
        }
    }
}
