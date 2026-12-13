package com.muzsielod.sonyeyefocus;

import android.app.Application;

/**
 * Starts process-wide diagnostics before any camera Activity or preview is opened.
 */
public final class SonyEyeFocusApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        AppLog.initialize(this);
        AppLog.write(this, "SonyEyeFocusApplication.onCreate completed; background logging is active");
    }
}
