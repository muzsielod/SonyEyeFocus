package com.muzsielod.sonyeyefocus;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.widget.RemoteViews;

import com.sony.scalar.sysutil.KeyStatus;
import com.sony.scalar.sysutil.ScalarInput;

public final class PlaybackReturnService extends Service {
    private static final int NOTIFICATION_ID = 4317;
    private static final long KEY_POLL_INTERVAL_MS = 120L;
    private static final int SCREEN_MAIN = 0;
    private static final int SCREEN_LIVE_VIEW = 1;
    private static final String LAST_SCREEN_PREFERENCE = "playback_return_last_screen";
    private static final int[] RETURN_KEYS = new int[] {
            ScalarInput.ISV_KEY_PLAY,
            ScalarInput.ISV_KEY_PREVIEW,
            ScalarInput.ISV_KEY_S1_1,
            ScalarInput.ISV_KEY_S1_2,
            ScalarInput.ISV_KEY_S2
    };

    private static volatile boolean activityVisible;
    private static volatile int lastVisibleScreen = SCREEN_MAIN;
    private static boolean returnToLiveViewPending;

    private final boolean[] previousKnown = new boolean[RETURN_KEYS.length];
    private final boolean[] previousPressed = new boolean[RETURN_KEYS.length];
    private HandlerThread monitorThread;
    private Handler monitorHandler;
    private boolean armed;
    private boolean keyApiErrorLogged;
    private boolean keyStatusUnavailableLogged;

    private final Runnable keyMonitor = new Runnable() {
        public void run() {
            if (monitorHandler == null) return;
            if (activityVisible) {
                armed = false;
                clearPreviousKeys();
                monitorHandler.postDelayed(this, KEY_POLL_INTERVAL_MS);
                return;
            }

            boolean anyKnown = false;
            boolean allKnownReleased = true;
            int pressedKey = -1;
            for (int i = 0; i < RETURN_KEYS.length; i++) {
                KeyStatus status;
                try {
                    status = ScalarInput.getKeyStatus(RETURN_KEYS[i]);
                    keyApiErrorLogged = false;
                } catch (Throwable error) {
                    if (!keyApiErrorLogged) {
                        AppLog.writeException(PlaybackReturnService.this,
                                "Background camera-key status polling failed", error);
                        keyApiErrorLogged = true;
                    }
                    previousKnown[i] = false;
                    continue;
                }

                if (status == null || status.valid != ScalarInput.VALID
                        || (status.status != ScalarInput.STATUS_ON
                        && status.status != ScalarInput.STATUS_OFF)) {
                    previousKnown[i] = false;
                    continue;
                }

                anyKnown = true;
                boolean pressed = status.status == ScalarInput.STATUS_ON;
                if (pressed) {
                    allKnownReleased = false;
                    if (armed && previousKnown[i] && !previousPressed[i]) {
                        pressedKey = RETURN_KEYS[i];
                    }
                }
                previousKnown[i] = true;
                previousPressed[i] = pressed;
            }

            if (!anyKnown) {
                if (!keyStatusUnavailableLogged) {
                    AppLog.write(PlaybackReturnService.this,
                            "Background return monitor has no valid Sony camera key statuses");
                    keyStatusUnavailableLogged = true;
                }
            } else {
                keyStatusUnavailableLogged = false;
            }

            if (!armed && anyKnown && allKnownReleased) {
                armed = true;
                AppLog.write(PlaybackReturnService.this,
                        "Background return monitor armed after camera keys were released");
            } else if (armed && pressedKey >= 0) {
                reopenEyeFocus(pressedKey);
            }

            monitorHandler.postDelayed(this, KEY_POLL_INTERVAL_MS);
        }
    };

    static void start(Context context) {
        context.startService(new Intent(context, PlaybackReturnService.class));
    }

    static void setActivityResumed(Context context, boolean liveView) {
        lastVisibleScreen = liveView ? SCREEN_LIVE_VIEW : SCREEN_MAIN;
        EyeFocusSettings.prefs(context).edit()
                .putInt(LAST_SCREEN_PREFERENCE, lastVisibleScreen).apply();
        activityVisible = true;
    }

    static void setActivityPaused() {
        activityVisible = false;
    }

    static synchronized boolean consumeReturnToLiveView() {
        boolean pending = returnToLiveViewPending;
        returnToLiveViewPending = false;
        return pending;
    }

    static void stopForExplicitExit(Context context) {
        context.stopService(new Intent(context, PlaybackReturnService.class));
        activityVisible = false;
        lastVisibleScreen = SCREEN_MAIN;
        EyeFocusSettings.prefs(context).edit()
                .putInt(LAST_SCREEN_PREFERENCE, SCREEN_MAIN).apply();
        synchronized (PlaybackReturnService.class) {
            returnToLiveViewPending = false;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        lastVisibleScreen = EyeFocusSettings.prefs(this)
                .getInt(LAST_SCREEN_PREFERENCE, SCREEN_MAIN);
        monitorThread = new HandlerThread("EyeFocusPlaybackReturn");
        monitorThread.start();
        monitorHandler = new Handler(monitorThread.getLooper());
        startForeground(NOTIFICATION_ID, buildNotification());
        AppLog.write(this, "Playback return service started");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        monitorHandler.removeCallbacks(keyMonitor);
        monitorHandler.post(keyMonitor);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (monitorHandler != null) monitorHandler.removeCallbacks(keyMonitor);
        if (monitorThread != null) monitorThread.quit();
        stopForeground(true);
        AppLog.write(this, "Playback return service stopped");
        super.onDestroy();
    }

    private Notification buildNotification() {
        Intent openApp = new Intent(this, MainActivity.class);
        openApp.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notification = new Notification(R.drawable.ic_launcher,
                "EyeFocus is ready", System.currentTimeMillis());
        notification.flags |= Notification.FLAG_ONGOING_EVENT;
        notification.contentIntent = pendingIntent;
        RemoteViews content = new RemoteViews(getPackageName(), R.layout.notification_keep_alive);
        content.setTextViewText(R.id.notification_title, "Sony EyeFocus");
        content.setTextViewText(R.id.notification_message, "Press PLAY or the shutter to return");
        notification.contentView = content;
        return notification;
    }

    private void clearPreviousKeys() {
        for (int i = 0; i < RETURN_KEYS.length; i++) {
            previousKnown[i] = false;
            previousPressed[i] = false;
        }
    }

    private void reopenEyeFocus(int keyCode) {
        if (activityVisible) {
            armed = false;
            clearPreviousKeys();
            return;
        }
        armed = false;
        clearPreviousKeys();
        synchronized (PlaybackReturnService.class) {
            returnToLiveViewPending = lastVisibleScreen == SCREEN_LIVE_VIEW;
        }
        AppLog.write(this, "Background camera key " + keyCode
                + " requested EyeFocus return; lastScreen=" + lastVisibleScreen);
        Intent openApp = new Intent(this, MainActivity.class);
        openApp.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            startActivity(openApp);
        } catch (Throwable error) {
            synchronized (PlaybackReturnService.class) {
                returnToLiveViewPending = false;
            }
            AppLog.writeException(this, "Could not reopen EyeFocus from background", error);
        }
    }
}
