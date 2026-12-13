package com.muzsielod.sonyeyefocus;

import android.content.Context;
import android.content.Intent;

/**
 * Registers the active EyeFocus screen with Sony's camera-app connection
 * manager. Sony's native apps publish this message so playback/shooting keys
 * are routed to the camera application instead of the firmware's default UI.
 *
 * The values and broadcast contract mirror the public AppInfo helper used by
 * Sony's PlayMemories camera applications.
 */
final class SonyAppInfo {
    static final int SCAN_CODE_PLAYBACK = 207;

    private static final String ACTION_NOTIFY_APP_INFO =
            "com.android.server.DAConnectionManagerService.AppInfoReceive";

    private static final String[] PULLING_BACK_KEYS_FOR_SHOOTING = {
            "KEY_USB_CONNECT"
    };

    private static final String[] RESUME_KEYS_FOR_SHOOTING = {
            "KEY_POWER_SLIDE_PON",
            "KEY_RELEASE_APO",
            "KEY_PLAY_APO",
            "KEY_MEDIA_INOUT_APO",
            "KEY_LENS_APO",
            "KEY_ACCESSORY_APO",
            "KEY_DEDICATED_APO",
            "KEY_POWER_APO",
            "KEY_PLAY_PON"
    };

    private SonyAppInfo() {
    }

    static void notifyShooting(Context context) {
        notifyAppInfo(context, "CATEGORY_REC", "STILL",
                PULLING_BACK_KEYS_FOR_SHOOTING, RESUME_KEYS_FOR_SHOOTING);
    }

    private static void notifyAppInfo(Context context, String largeCategory,
                                      String smallCategory, String[] pullingBackKeys,
                                      String[] resumeKeys) {
        Intent intent = new Intent(ACTION_NOTIFY_APP_INFO);
        intent.putExtra("large_category", largeCategory);
        intent.putExtra("small_category", smallCategory);
        // Sony expects the registered application root, not the current child
        // Activity. MainActivity is the MAIN/LAUNCHER activity for EyeFocus.
        intent.putExtra("class_name", MainActivity.class.getName());
        intent.putExtra("package_name", context.getPackageName());
        intent.putExtra("pullingback_key", pullingBackKeys);
        intent.putExtra("resume_key", resumeKeys);
        try {
            context.sendBroadcast(intent);
            if (AppLog.isLoggingEnabled()) AppLog.write(context, "Sony AppInfo registered: " + largeCategory + "/"
                    + smallCategory + " class=" + MainActivity.class.getName()
                    + " playbackScanCode=" + SCAN_CODE_PLAYBACK);
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeException(context, "Sony AppInfo registration failed", error);
        }
    }
}
