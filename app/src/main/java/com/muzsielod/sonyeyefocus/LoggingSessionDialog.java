package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.widget.Button;
import android.widget.Toast;

/** Shared confirmation dialog for stopping automatic diagnostics or restarting them after a manual stop. */
final class LoggingSessionDialog {
    static final long LONG_PRESS_MS = 850L;

    private LoggingSessionDialog() {}

    static void show(final Activity activity) {
        show(activity, null);
    }

    static void show(final Activity activity, final Runnable onDismiss) {
        if (activity == null || activity.isFinishing()) return;

        final boolean stopping = AppLog.isLoggingEnabled();
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("DIAGNOSTIC LOGGING")
                .setMessage(stopping
                        ? "Do you want to STOP logging?"
                        : "Do you want to START logging?")
                .setPositiveButton("Yes", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        if (stopping) {
                            Toast.makeText(activity, "Stopping logging and syncing the log...",
                                    Toast.LENGTH_SHORT).show();
                            Thread stopThread = new Thread(new Runnable() {
                                public void run() {
                                    final boolean stopped = AppLog.stopSession(activity);
                                    activity.runOnUiThread(new Runnable() {
                                        public void run() {
                                            if (activity.isFinishing()) return;
                                            if (stopped) {
                                                Toast.makeText(activity,
                                                        "Logging stopped and saved to "
                                                                + AppLog.filePath(activity),
                                                        Toast.LENGTH_LONG).show();
                                            } else {
                                                Toast.makeText(activity,
                                                        "The log could not be fully flushed; logging remains ON.",
                                                        Toast.LENGTH_LONG).show();
                                            }
                                        }
                                    });
                                }
                            }, "EyeFocusLogStop");
                            stopThread.setPriority(Thread.NORM_PRIORITY - 1);
                            stopThread.setDaemon(true);
                            stopThread.start();
                        } else {
                            if (AppLog.startSession(activity)) {
                                Toast.makeText(activity,
                                        "Logging started: " + AppLog.filePath(activity),
                                        Toast.LENGTH_LONG).show();
                            } else {
                                Toast.makeText(activity, "Logging is already active.",
                                        Toast.LENGTH_SHORT).show();
                            }
                        }
                    }
                })
                .setNegativeButton("No", null)
                .create();

        // On the camera's directional controls, ENTER should activate Yes by default.
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface dismissed) {
                if (onDismiss != null) onDismiss.run();
            }
        });
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            public void onShow(DialogInterface shown) {
                Button yes = ((AlertDialog) shown).getButton(AlertDialog.BUTTON_POSITIVE);
                if (yes != null) {
                    yes.setFocusable(true);
                    yes.setFocusableInTouchMode(true);
                    yes.requestFocus();
                }
            }
        });
        dialog.show();
    }
}
