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
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    writeException(context, "UNCAUGHT EXCEPTION on thread "
                            + (thread == null ? "unknown" : thread.getName()), error);
                } catch (Throwable loggingError) {
                    Log.e(TAG, "Failed to persist uncaught exception", loggingError);
                }
                if (previous != null) previous.uncaughtException(thread, error);
                else error.printStackTrace();
            }
        });
        crashHandlerInstalled = true;
        write(context, "Crash logging enabled; uncaught exceptions will be included in diagnostics.txt");
    }

    static synchronized void write(Context context, String message) {
        String line = System.currentTimeMillis() + " " + message;
        Log.i(TAG, message);
        File file = getFile();
        if (file == null) return;
        OutputStreamWriter writer = null;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            writer = new OutputStreamWriter(new FileOutputStream(file, true), "UTF-8");
            writer.write(line);
            writer.write("\n");
            writer.flush();
        } catch (Exception error) {
            Log.w(TAG, "Cannot write diagnostic log", error);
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

    static synchronized String readAll() {
        File file = getFile();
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

    static synchronized String exportCopy() {
        File source = getFile();
        if (source == null) return "external storage unavailable";
        File copy = new File(source.getParentFile(), "diagnostics-export-" + System.currentTimeMillis() + ".txt");
        FileOutputStream output = null;
        try {
            File parent = copy.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) return "could not create log directory";
            output = new FileOutputStream(copy);
            output.write(readAll().getBytes("UTF-8"));
            output.flush();
            return copy.getAbsolutePath();
        } catch (Exception error) {
            Log.w(TAG, "Cannot export diagnostic log", error);
            return "export failed: " + error.toString();
        } finally {
            if (output != null) try { output.close(); } catch (Exception ignored) {}
        }
    }

    static String filePath() {
        File file = getFile();
        return file == null ? "external storage unavailable" : file.getAbsolutePath();
    }

    private static File getFile() {
        try {
            if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) return null;
            return new File(new File(Environment.getExternalStorageDirectory(), DIRECTORY), FILE_NAME);
        } catch (Exception ignored) {
            return null;
        }
    }
}
