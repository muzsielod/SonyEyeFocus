package com.muzsielod.sonyeyefocus;

import android.content.Context;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Non-blocking normal logging with durable synchronous writes for exceptions. */
final class AppLog {
    private static final String TAG = "SonyEyeFocus";
    private static final String DIRECTORY = "LOG";
    private static final String FILE_NAME = "log.txt";
    private static final int MAX_PENDING_ENTRIES = 512;
    private static final long MAX_LOG_FILE_BYTES = 1024L * 1024L;
    private static final int MAX_LOG_READ_BYTES = 256 * 1024;
    private static final int MAX_BATCH_CHARS = 200 * 1024;

    private static final Object QUEUE_LOCK = new Object();
    private static final Object FILE_LOCK = new Object();
    private static final ArrayList<String> PENDING = new ArrayList<String>();

    private static boolean crashHandlerInstalled;
    private static boolean drainScheduled;
    private static long droppedEntries;
    private static Context appContext;
    private static HandlerThread writerThread;
    private static Handler writerHandler;

    private AppLog() {}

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
                else error.printStackTrace();
            }
        });
        crashHandlerInstalled = true;
        write(app, "Crash logging enabled; diagnostic log=" + filePath(app));
    }

    /** Normal log entries are queued and written off the camera/UI thread. */
    static void write(Context context, String message) {
        String safeMessage = message == null ? "null" : message;
        Log.i(TAG, safeMessage);
        boolean queued = false;
        synchronized (QUEUE_LOCK) {
            ensureWriterLocked(context);
            if (writerHandler != null) {
                if (PENDING.size() >= MAX_PENDING_ENTRIES) {
                    PENDING.remove(0);
                    droppedEntries++;
                }
                PENDING.add(formatEntry(safeMessage));
                if (!drainScheduled) {
                    drainScheduled = true;
                    queued = writerHandler.post(drainRunnable);
                    if (!queued) {
                        drainScheduled = false;
                        PENDING.remove(PENDING.size() - 1);
                    }
                } else {
                    queued = true;
                }
            }
        }
        if (!queued) {
            appendBatch(context, formatEntry(safeMessage), false);
        }
    }

    /** Exceptions are written synchronously and fsynced so failures survive a crash. */
    static void writeException(Context context, String message, Throwable error) {
        StringWriter trace = new StringWriter();
        if (error != null) error.printStackTrace(new PrintWriter(trace));
        String full = message + (error == null ? "" : "\n" + trace.toString());
        Log.e(TAG, full);
        // Preserve preceding context before the durable exception record.
        flushPending(context);
        appendBatch(context, formatEntry(full), true);
    }

    private static final Runnable drainRunnable = new Runnable() {
        public void run() {
            drainPendingOnWriter();
        }
    };

    private static void ensureWriterLocked(Context context) {
        if (writerHandler != null) return;
        appContext = applicationContext(context);
        try {
            writerThread = new HandlerThread("EyeFocusLogWriter");
            writerThread.start();
            writerHandler = new Handler(writerThread.getLooper());
        } catch (Throwable error) {
            writerHandler = null;
            writerThread = null;
            Log.e(TAG, "Could not start asynchronous log writer; using direct writes", error);
        }
    }

    private static Context applicationContext(Context context) {
        if (context == null) return appContext;
        Context app = context.getApplicationContext();
        return app == null ? context : app;
    }

    private static String formatEntry(String message) {
        return System.currentTimeMillis() + " " + message + "\n";
    }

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
            StringBuilder contents = new StringBuilder();
            for (int i = 0; i < batch.size(); i++) contents.append(batch.get(i));
            appendBatch(context, contents.toString(), false);
        }
    }

    private static void flushPending(Context context) {
        final CountDownLatch flushed = new CountDownLatch(1);
        Handler handler;
        synchronized (QUEUE_LOCK) {
            ensureWriterLocked(context);
            handler = writerHandler;
        }
        if (handler == null) return;
        if (!handler.post(new Runnable() {
            public void run() {
                try {
                    drainPendingOnWriter();
                } finally {
                    flushed.countDown();
                }
            }
        })) return;
        try {
            flushed.await(1200L, TimeUnit.MILLISECONDS);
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
            File file = getFile();
            if (file == null) {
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
            } catch (Exception error) {
                Log.e(TAG, "Cannot append diagnostic log at " + file.getAbsolutePath(), error);
                writePrivateFallback(context, "EXTERNAL LOG WRITE FAILED: " + error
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

    /** Keeps one previous file plus one active file; total shared log storage stays bounded. */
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
            File file = getFile();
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
            if (length > maxBytes) reader.readLine(); // Discard a possibly partial first line.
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

    /** Exports a bounded current+previous log to one predictable file in the LOG folder. */
    static String exportLog(Context context) {
        String snapshot = readAll(context);
        File sharedLog = getFile();
        String sharedFailure = "EXPORT FAILED: shared LOG directory is unavailable";

        if (sharedLog != null) {
            String result = writeExportSnapshot(sharedLog.getParentFile(), snapshot);
            if (!result.startsWith("EXPORT FAILED:")) return result;
            sharedFailure = result;
        }

        // Keep a useful copy even when the SD card is absent or not writable.
        File privateLog = getPrivateFile(context);
        if (privateLog != null) {
            String fallback = writeExportSnapshot(privateLog.getParentFile(), snapshot);
            if (!fallback.startsWith("EXPORT FAILED:")) {
                return fallback + " (private app-storage fallback; not directly visible over USB)";
            }
            return sharedFailure + "; private fallback also failed: " + fallback;
        }
        return sharedFailure + "; private app-storage fallback is unavailable";
    }

    /**
     * Writes / replaces SonyEyeFocusLog.txt. FileOutputStream(false) creates it when absent
     * and truncates the previous export when present, avoiding timestamp/name/path issues.
     */
    private static String writeExportSnapshot(File directory, String snapshot) {
        if (directory == null) return "EXPORT FAILED: destination directory is null";
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            return "EXPORT FAILED: cannot create directory " + directory.getAbsolutePath();
        }
        if (!directory.isDirectory()) {
            return "EXPORT FAILED: destination is not a directory: " + directory.getAbsolutePath();
        }
        // Do not rely on File.canWrite() here: older Scalar/Android external-storage
        // mounts can report a false negative even when a direct write is permitted.
        // FileOutputStream below is the authoritative test; its exception is reported
        // together with the directory and mount state for camera-side diagnosis.

        File outputFile = new File(directory, "SonyEyeFocusLog.txt");
        FileOutputStream output = null;
        try {
            output = new FileOutputStream(outputFile, false);
            output.write(snapshot.getBytes("UTF-8"));
            output.flush();
            output.getFD().sync();
            return outputFile.getAbsolutePath();
        } catch (Exception error) {
            File parent = outputFile.getParentFile();
            return "EXPORT FAILED: cannot write " + outputFile.getAbsolutePath() + ": " + error
                    + " [parentExists=" + (parent != null && parent.exists())
                    + ", parentIsDirectory=" + (parent != null && parent.isDirectory())
                    + ", parentCanRead=" + (parent != null && parent.canRead())
                    + ", parentCanWrite=" + (parent != null && parent.canWrite())
                    + ", targetExists=" + outputFile.exists()
                    + ", targetCanWrite=" + outputFile.canWrite()
                    + ", storageState=" + Environment.getExternalStorageState() + "]";
        } finally {
            if (output != null) try { output.close(); } catch (Exception ignored) {}
        }
    }

    static String filePath(Context context) {
        File file = getFile();
        if (file != null) return file.getAbsolutePath();
        File fallback = getPrivateFile(context);
        return fallback == null ? "diagnostic storage unavailable"
                : "SHARED STORAGE FAILED; private fallback: " + fallback.getAbsolutePath();
    }

    private static File getFile() {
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
