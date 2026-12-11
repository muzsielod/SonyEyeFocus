package com.muzsielod.sonyeyefocus;

import android.content.Context;
import android.content.SharedPreferences;

final class EyeFocusSettings {
    static final String PREFS = "sony_eye_focus";
    static final String AUTO_MAG = "auto_magnification";
    static final String MAG_CHOICE = "magnification_choice";
    static final String EYE = "eye_selection";
    static final String SENSITIVITY = "tracking_sensitivity";

    static final int EYE_AUTO = 0;
    static final int EYE_LEFT = 1;
    static final int EYE_RIGHT = 2;

    static final int SENS_LOW = 0;
    static final int SENS_MEDIUM = 1;
    static final int SENS_HIGH = 2;

    static final int MAG_2X = 0;
    static final int MAG_4X = 1;
    static final int MAG_5_9X = 2;
    static final int MAG_MAX = 3;

    private EyeFocusSettings() {}

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean autoMagnification(Context context) {
        return prefs(context).getBoolean(AUTO_MAG, true);
    }

    static int magnificationChoice(Context context) {
        return clamp(prefs(context).getInt(MAG_CHOICE, 1), MAG_2X, MAG_MAX);
    }

    static int eyeSelection(Context context) {
        return clamp(prefs(context).getInt(EYE, EYE_AUTO), EYE_AUTO, EYE_RIGHT);
    }

    static int sensitivity(Context context) {
        return clamp(prefs(context).getInt(SENSITIVITY, SENS_MEDIUM), SENS_LOW, SENS_HIGH);
    }

    static void setAutoMagnification(Context context, boolean value) {
        prefs(context).edit().putBoolean(AUTO_MAG, value).commit();
    }

    static void setMagnificationChoice(Context context, int value) {
        prefs(context).edit().putInt(MAG_CHOICE, clamp(value, MAG_2X, MAG_MAX)).commit();
    }

    static void setEyeSelection(Context context, int value) {
        prefs(context).edit().putInt(EYE, clamp(value, EYE_AUTO, EYE_RIGHT)).commit();
    }

    static void setSensitivity(Context context, int value) {
        prefs(context).edit().putInt(SENSITIVITY, clamp(value, SENS_LOW, SENS_HIGH)).commit();
    }

    static String eyeLabel(int value) {
        if (value == EYE_LEFT) return "SUBJECT LEFT";
        if (value == EYE_RIGHT) return "SUBJECT RIGHT";
        return "AUTO";
    }

    static String sensitivityLabel(int value) {
        if (value == SENS_LOW) return "LOW";
        if (value == SENS_HIGH) return "HIGH";
        return "MEDIUM";
    }

    static String magnificationLabel(int value) {
        if (value == MAG_2X) return "2.0x";
        if (value == MAG_5_9X) return "5.9x";
        if (value == MAG_MAX) return "MAX (body limit)";
        return "4.0x";
    }

    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
