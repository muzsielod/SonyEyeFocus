package com.muzsielod.sonyeyefocus;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;

final class AppLog {
    private static final String TAG = "SonyEyeFocus";
    private static final String DIRECTORY = "LOG";
    private static final String FILE_NAME = "log.txt";
    private static boolean crashHandlerInstalled;

    private AppLog() {}

    static synchronized void installCrashHandler(final Context context) {
        if (crashHandlerInstalled) return;
        final Context appContext = context.getApplicationContext() == null
                ? context : context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    writeException(appContext, "UNCAUGHT EXCEPTION on thread "
                            + (thread == null ? "unknown" : thread.getName()), error);
                } catch (Throwable loggingError) {
                    Log.e(TAG, "Failed to persist uncaught exception", loggingError);
                }
                if (previous != null) previous.uncaughtException(thread, error);
                else error.printStackTrace();
            }
        });
        crashHandlerInstalled = true;
        write(appContext, "Crash logging enabled; diagnostic log=" + filePath(appContext));
    }

    /** Appends directly to /sdcard/LOG/log.txt, syncing each write like Darkroom. */
    static synchronized void write(Context context, String message) {
        Log.i(TAG, message);
        File file = getFile();
        if (file == null) {
            Log.e(TAG, "Cannot resolve shared diagnostic log file; using private fallback");
            writePrivateFallback(context, "SHARED LOG DIRECTORY UNAVAILABLE; original message: " + message);
            return;
        }
        FileOutputStream output = null;
        try {
            output = new FileOutputStream(file, true);
            output.write((System.currentTimeMillis() + " " + message + "\n").getBytes("UTF-8"));
            output.flush();
            output.getFD().sync();
        } catch (Exception error) {
            Log.e(TAG, "Cannot append diagnostic log at " + file.getAbsolutePath(), error);
            writePrivateFallback(context, "EXTERNAL LOG WRITE FAILED: " + error
                    + "\nOriginal message: " + message);
        } finally {
            if (output != null) try { output.close(); } catch (Exception ignored) {}
        }
    }

    private static void writePrivateFallback(Context context, String message) {
        File file = getPrivateFile(context);
        if (file == null) return;
        FileOutputStream output = null;
        try {
            output = new FileOutputStream(file, true);
            output.write((System.currentTimeMillis() + " " + message + "\n").getBytes("UTF-8"));
            output.flush();
            output.getFD().sync();
        } catch (Exception error) {
            Log.e(TAG, "Private diagnostic fallback also failed", error);
        } finally {
            if (output != null) try { output.close(); } catch (Exception ignored) {}
        }
    }

    static void writeException(Context context, String message, Throwable error) {
        StringWriter trace = new StringWriter();
        if (error != null) error.printStackTrace(new PrintWriter(trace));
        write(context, message + (error == null ? "" : "\n" + trace.toString()));
    }

    static synchronized String readAll(Context context) {
        File file = getFile();
        if (file == null || !file.exists()) file = getPrivateFile(context);
        if (file == null || !file.exists()) return "No diagnostic log has been created yet.";
        StringBuilder text = new StringBuilder();
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) text.append(line).append('\n');
        } catch (Exception error) {
            text.append("Unable to read log: ").append(error.toString());
        } finally {
            if (reader != null) try { reader.close(); } catch (Exception ignored) {}
        }
        return text.toString();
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
}
