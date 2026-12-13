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
 * Process-wide logging independent of camera preview, diagnostics UI and Activity lifetime.
 * Normal events are queued to a dedicated writer; fatal exceptions are flushed and synced.
 */
final class AppLog {
    private static final String TAG = "SonyEyeFocus";
    private static final String DIRECTORY = "SonyEye";
    private static final String FILE_NAME = "log.txt";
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
    private static long droppedEntries;
    private static Context appContext;
    private static HandlerThread writerThread;
    private static Handler writerHandler;
    private static volatile boolean externalStorageWriteFailed;
    private static volatile boolean verboseLogging;

    private AppLog() {}

    /** Called by SonyEyeFocusApplication before the first Activity is created. */
    static synchronized void initialize(Context context) {
        installCrashHandler(context);
        Context app = applicationContext(context);
        synchronized (QUEUE_LOCK) {
            appContext = app;
            verboseLogging = EyeFocusSettings.verboseLogging(app);
            ensureWriterLocked(app);
        }
        writeSessionHeader(app);
    }

    static synchronized void installCrashHandler(final Context context) {
        if (crashHandlerInstalled) return;
        final Context app = applicationContext(context);
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    writeException(app, "UNCAUGHT EXCEPTION on thread "
                            + (thread == null ? "unknown" : thread.getName()), error);
                } catch (Throwable loggingError) {
                    Log.e(TAG, "Failed to persist uncaught exception", loggingError);
                }
                if (previous != null) previous.uncaughtException(thread, error);
                else if (error != null) error.printStackTrace();
            }
        });
        crashHandlerInstalled = true;
        writeEvent(app, "Crash handler installed; log target=" + expectedExternalPath());
    }

    private static void writeSessionHeader(Context context) {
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
        header.append("Writer: dedicated background thread; diagnostics screen not required\n");
        header.append("Verbose logging: ").append(verboseLogging ? "ON" : "OFF")
                .append(" (errors and important events are always retained)\n");
        header.append("============================================================");
        writeEvent(context, header.toString());
    }

    private static String readableTime() {
        long wallClock = System.currentTimeMillis();
        long elapsed = SystemClock.elapsedRealtime();
        if (wallClock < 1577836800000L) {
            return "device wall clock not set; elapsed since boot="
                    + elapsed + "ms";
        }
        try {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
                    .format(new Date(wallClock)) + "; elapsed since boot=" + elapsed + "ms";
        } catch (Throwable ignored) {
            return "wallClock=" + wallClock + "; elapsed since boot=" + elapsed + "ms";
        }
    }

    /**
     * Routine diagnostic details are opt-in. The default profile deliberately
     * avoids string/file/logcat work for high-frequency tracking telemetry.
     */
    static void write(Context context, String message) {
        if (verboseLogging) enqueue(context, message, false);
    }

    /** Important lifecycle/capture milestones are always retained, even in quiet mode. */
    static void writeEvent(Context context, String message) {
        enqueue(context, message, false);
    }

    /** Warnings are always retained and queued for prompt background persistence. */
    static void writeWarning(Context context, String message) {
        enqueue(context, "WARNING: " + (message == null ? "null" : message), true);
    }

    static boolean isVerboseLoggingEnabled() {
        return verboseLogging;
    }

    static void setVerboseLogging(Context context, boolean enabled) {
        EyeFocusSettings.setVerboseLogging(context, enabled);
        verboseLogging = enabled;
        writeEvent(context, "Verbose diagnostic logging " + (enabled ? "ENABLED" : "DISABLED"));
    }

    private static void enqueue(Context context, String message, boolean immediate) {
        String safeMessage = message == null ? "null" : message;
        synchronized (QUEUE_LOCK) {
            Context app = applicationContext(context);
            if (app != null) appContext = app;
            ensureWriterLocked(context);
            if (PENDING.size() >= MAX_PENDING_ENTRIES) {
                PENDING.remove(0);
                droppedEntries++;
            }
            PENDING.add(formatEntry(safeMessage));
            scheduleDrainLocked(immediate);
        }
    }

    /** Exceptions are synchronously flushed and fsynced so the trace survives a crash. */
    static void writeException(Context context, String message, Throwable error) {
        StringWriter trace = new StringWriter();
        if (error != null) error.printStackTrace(new PrintWriter(trace));
        String full = message + (error == null ? "" : "\n" + trace.toString());
        Log.e(TAG, full);
        flushPending(context);
        appendBatch(context, formatEntry("CRITICAL " + full), true);
    }

    private static String formatEntry(String message) {
        return SystemClock.elapsedRealtime() + "ms [" + Thread.currentThread().getName()
                + "] " + message + "\n";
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

    private static void flushPending(Context context) {
        final CountDownLatch flushed = new CountDownLatch(1);
        Handler handler;
        boolean drainHere = false;
        synchronized (QUEUE_LOCK) {
            ensureWriterLocked(context);
            handler = writerHandler;
            if (Thread.currentThread() == writerThread) {
                drainHere = true;
            } else if (handler == null) {
                scheduleDrainLocked(true);
            }
        }
        if (drainHere) {
            drainPendingOnWriter();
            return;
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
                        return;
                    }
                }
            }
            return;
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
            return;
        }
        try {
            flushed.await(FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void appendBatch(Context context, String contents, boolean sync) {
        if (contents == null || contents.length() == 0) return;
        String boundedContents = boundBatch(contents);
        byte[] bytes;
        try {
            bytes = boundedContents.getBytes("UTF-8");
        } catch (Exception error) {
            Log.e(TAG, "Cannot encode diagnostic log batch", error);
            return;
        }

        synchronized (FILE_LOCK) {
            File file = getExternalFile();
            if (file == null) {
                externalStorageWriteFailed = true;
                writePrivateFallback(context, "SHARED LOG DIRECTORY UNAVAILABLE:\n"
                        + boundedContents, sync);
                return;
            }

            rotateIfNeeded(file, bytes.length);
            FileOutputStream output = null;
            try {
                output = new FileOutputStream(file, true);
                output.write(bytes);
                output.flush();
                if (sync) output.getFD().sync();
                externalStorageWriteFailed = false;
            } catch (Exception error) {
                externalStorageWriteFailed = true;
                Log.e(TAG, "Cannot append diagnostic log at " + file.getAbsolutePath(), error);
                writePrivateFallback(context, "EXTERNAL LOG WRITE FAILED: " + error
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

    /** Retains at most one previous log plus the active log, each around 1 MB. */
    private static void rotateIfNeeded(File file, int incomingBytes) {
        if (file == null || !file.exists()
                || file.length() + (long) incomingBytes <= MAX_LOG_FILE_BYTES) return;
        File previous = new File(file.getParentFile(), "log.previous.txt");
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

    private static void writePrivateFallback(Context context, String message, boolean sync) {
        File file = getPrivateFile(context);
        if (file == null) return;
        String boundedMessage = boundBatch(message);
        byte[] bytes;
        try {
            bytes = (System.currentTimeMillis() + " " + boundedMessage + "\n").getBytes("UTF-8");
        } catch (Exception error) {
            Log.e(TAG, "Cannot encode private diagnostic log batch", error);
            return;
        }
        rotateIfNeeded(file, bytes.length);
        FileOutputStream output = null;
        try {
            output = new FileOutputStream(file, true);
            output.write(bytes);
            output.flush();
            if (sync) output.getFD().sync();
        } catch (Exception error) {
            Log.e(TAG, "Private diagnostic fallback also failed", error);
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
            File previous = new File(file.getParentFile(), "log.previous.txt");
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
        flushPending(context);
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
                    : new File(new File(root, DIRECTORY), FILE_NAME).getAbsolutePath();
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
            return new File(directory, FILE_NAME);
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
            return new File(directory, "diagnostics-private-fallback.txt");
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
