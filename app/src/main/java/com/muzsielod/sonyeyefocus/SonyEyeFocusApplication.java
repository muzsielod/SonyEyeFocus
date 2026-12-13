package com.muzsielod.sonyeyefocus;

import android.app.Application;

/**
 * Retains application context. Diagnostic logging starts only after an explicit user action.
 */
public final class SonyEyeFocusApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        AppLog.initialize(this);
    }
}
