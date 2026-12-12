package com.muzsielod.sonyeyefocus;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;

final class AppLog {
    private static final String TAG = "SonyEyeFocus";
    private static final String DIRECTORY = "SonyEyeFocus";
    private static final String FILE_NAME = "diagnostics.txt";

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
        write(appContext, "Crash logging enabled; app-private diagnostics file="
                + filePath(appContext));
    }

    static synchronized void write(Context context, String message) {
        String line = System.currentTimeMillis() + " " + message;
        Log.i(TAG, message);
        File file = getFile(context);
        if (file == null) {
            Log.e(TAG, "Cannot resolve app-private diagnostics file");
            return;
        }
        OutputStreamWriter writer = null;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
                throw new IllegalStateException("Cannot create private files directory: " + parent);
            }
            writer = new OutputStreamWriter(new FileOutputStream(file, true), "UTF-8");
            writer.write(line);
            writer.write("\n");
            writer.flush();
        } catch (Exception error) {
            Log.e(TAG, "Cannot write diagnostic log at " + file.getAbsolutePath(), error);
        } finally {
            if (writer != null) {
                try { writer.close(); } catch (Exception ignored) {}
            }
        }
    }

    static void writeException(Context context, String message, Throwable error) {
        StringWriter trace = new StringWriter();
        if (error != null) error.printStackTrace(new PrintWriter(trace));
        write(context, message + (error == null ? "" : "\n" + trace.toString()));
    }

    static synchronized String readAll(Context context) {
        File file = getFile(context);
        if (file == null || !file.exists()) return "No diagnostic log has been created yet.";
        StringBuilder text = new StringBuilder();
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) {
                text.append(line).append('\n');
            }
        } catch (Exception error) {
            text.append("Unable to read log: ").append(error.toString());
        } finally {
            if (reader != null) {
                try { reader.close(); } catch (Exception ignored) {}
            }
        }
        return text.toString();
    }

    static synchronized String exportCopy(Context context) {
        File source = getFile(context);
        if (source == null || !source.exists()) return "diagnostic log is not available";
        FileOutputStream output = null;
        FileInputStream input = null;
        try {
            // Match the working Darkroom implementation exactly: do not gate access on
            // getExternalStorageState(). Some legacy Sony runtimes report a non-mounted
            // state even though the shared storage path is writable.
            File externalRoot = Environment.getExternalStorageDirectory();
            if (externalRoot == null) {
                return "external storage root is null; state="
                        + Environment.getExternalStorageState()
                        + "; private log=" + source.getAbsolutePath();
            }
            File exportDirectory = new File(externalRoot, DIRECTORY);
            if (!exportDirectory.isDirectory() && !exportDirectory.mkdirs()
                    && !exportDirectory.isDirectory()) {
                return "cannot create export folder " + exportDirectory.getAbsolutePath()
                        + "; exists=" + exportDirectory.exists()
                        + "; writable-root=" + externalRoot.canWrite()
                        + "; state=" + Environment.getExternalStorageState()
                        + "; private log=" + source.getAbsolutePath();
            }

            File copy = new File(exportDirectory,
                    "diagnostics-export-" + System.currentTimeMillis() + ".txt");
            input = new FileInputStream(source);
            output = new FileOutputStream(copy);
            byte[] buffer = new byte[4096];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            output.flush();
            output.getFD().sync();
            return copy.getAbsolutePath();
        } catch (Exception error) {
            Log.e(TAG, "Cannot export diagnostic log", error);
            return "export failed: " + error.toString()
                    + "; log retained at " + source.getAbsolutePath();
        } finally {
            if (input != null) try { input.close(); } catch (Exception ignored) {}
            if (output != null) try { output.close(); } catch (Exception ignored) {}
        }
    }

    static String filePath(Context context) {
        File file = getFile(context);
        return file == null ? "app-private storage unavailable" : file.getAbsolutePath();
    }

    private static File getFile(Context context) {
        try {
            if (context == null) return null;
            File directory = context.getFilesDir();
            if (directory == null) return null;
            if (!directory.exists() && !directory.mkdirs() && !directory.exists()) return null;
            return new File(directory, FILE_NAME);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
