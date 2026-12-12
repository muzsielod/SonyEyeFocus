package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.SystemClock;
import android.widget.Button;

final class AppExit {
    private static final long DOUBLE_DELETE_INTERVAL_MS = 1000L;

    private static long lastDeletePressAt;
    private static boolean exitWhenMainResumes;

    private AppExit() {
    }

    static synchronized boolean registerDeletePress() {
        long now = SystemClock.uptimeMillis();
        boolean doublePress = lastDeletePressAt > 0L
                && now - lastDeletePressAt <= DOUBLE_DELETE_INTERVAL_MS;
        lastDeletePressAt = doublePress ? 0L : now;
        return doublePress;
    }

    static synchronized void resetDeleteSequence() {
        lastDeletePressAt = 0L;
    }

    static synchronized void requestExitWhenMainResumes() {
        exitWhenMainResumes = true;
    }

    static synchronized boolean consumeExitWhenMainResumes() {
        boolean shouldExit = exitWhenMainResumes;
        exitWhenMainResumes = false;
        return shouldExit;
    }

    static void confirmExit(Activity activity, final Runnable onYes) {
        confirmExit(activity, onYes, null);
    }

    static void confirmExit(Activity activity, final Runnable onYes, final Runnable onDismiss) {
        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setMessage("Do you want to exit?")
                .setPositiveButton("Yes", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        onYes.run();
                    }
                })
                .setNegativeButton("No", null)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface ignored) {
                if (onDismiss != null) onDismiss.run();
            }
        });
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            public void onShow(DialogInterface ignored) {
                Button yes = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                if (yes != null) yes.requestFocus();
            }
        });
        dialog.show();
    }
}
