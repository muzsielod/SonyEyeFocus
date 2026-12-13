package com.muzsielod.sonyeyefocus;

import android.content.Context;
import android.content.SharedPreferences;

final class EyeFocusSettings {
    static final String PREFS = "sony_eye_focus";
    static final String AUTO_MAG = "auto_magnification";
    static final String MAG_CHOICE = "magnification_choice";
    static final String HALF_PRESS_MAG = "half_press_eye_magnifier";
    static final String EYE = "eye_selection";
    static final String SENSITIVITY = "tracking_sensitivity";
    static final String EYE_LOSS_HOLD = "eye_loss_hold_seconds";
    static final String MIN_AUTO_ISO_SHUTTER = "min_auto_iso_shutter_denominator";
    static final String SUBJECT_LOCK = "subject_lock";
    static final String DETECTION_MODE = "detection_mode";

    static final int DETECT_HUMAN = 0;
    static final int DETECT_PET = 1;
    private static final int LEGACY_DETECT_AUTO = 2;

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

    static final int MIN_SS_AUTO = 0;
    static final int[] MIN_SS_DENOMINATORS = { 0, 30, 60, 125, 250, 500, 1000 };

    private EyeFocusSettings() {}

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean subjectLock(Context context) {
        return prefs(context).getBoolean(SUBJECT_LOCK, false);
    }

    static void setSubjectLock(Context context, boolean value) {
        prefs(context).edit().putBoolean(SUBJECT_LOCK, value).commit();
    }

    static boolean halfPressMagnification(Context context) {
        return prefs(context).getBoolean(HALF_PRESS_MAG, false);
    }

    static void setHalfPressMagnification(Context context, boolean value) {
        prefs(context).edit().putBoolean(HALF_PRESS_MAG, value).commit();
    }

    static int magnificationChoice(Context context) {
        return clamp(prefs(context).getInt(MAG_CHOICE, MAG_MAX), MAG_2X, MAG_MAX);
    }

    static int minAutoIsoShutterDenominator(Context context) {
        int value = prefs(context).getInt(MIN_AUTO_ISO_SHUTTER, MIN_SS_AUTO);
        for (int i = 0; i < MIN_SS_DENOMINATORS.length; i++) {
            if (MIN_SS_DENOMINATORS[i] == value) return value;
        }
        return MIN_SS_AUTO;
    }

    static void setMinAutoIsoShutterDenominator(Context context, int value) {
        for (int i = 0; i < MIN_SS_DENOMINATORS.length; i++) {
            if (MIN_SS_DENOMINATORS[i] == value) {
                prefs(context).edit().putInt(MIN_AUTO_ISO_SHUTTER, value).commit();
                return;
            }
        }
        prefs(context).edit().putInt(MIN_AUTO_ISO_SHUTTER, MIN_SS_AUTO).commit();
    }

    static String minAutoIsoShutterLabel(int denominator) {
        return denominator <= 0 ? "AUTO" : "1/" + denominator;
    }

    static int nextMinAutoIsoShutterDenominator(int current, int direction) {
        int index = 0;
        for (int i = 0; i < MIN_SS_DENOMINATORS.length; i++) {
            if (MIN_SS_DENOMINATORS[i] == current) index = i;
        }
        return MIN_SS_DENOMINATORS[(index + direction + MIN_SS_DENOMINATORS.length)
                % MIN_SS_DENOMINATORS.length];
    }

    static int eyeSelection(Context context) {
        return clamp(prefs(context).getInt(EYE, EYE_AUTO), EYE_AUTO, EYE_RIGHT);
    }

    static int sensitivity(Context context) {
        return clamp(prefs(context).getInt(SENSITIVITY, SENS_MEDIUM), SENS_LOW, SENS_HIGH);
    }

    /**
     * HUMAN is the safe default. AUTO from older app versions is migrated to
     * HUMAN so an upgrade never silently enables the experimental Pet detector.
     */
    static int detectionMode(Context context) {
        SharedPreferences preferences = prefs(context);
        int saved = preferences.getInt(DETECTION_MODE, DETECT_HUMAN);
        if (saved == DETECT_PET) return DETECT_PET;
        if (saved != DETECT_HUMAN) {
            preferences.edit().putInt(DETECTION_MODE, DETECT_HUMAN).commit();
        }
        return DETECT_HUMAN;
    }

    static void setDetectionMode(Context context, int value) {
        int mode = value == DETECT_PET ? DETECT_PET : DETECT_HUMAN;
        prefs(context).edit().putInt(DETECTION_MODE, mode).commit();
    }

    static String detectionModeLabel(int value) {
        return value == DETECT_PET ? "PET" : "HUMAN";
    }

    /** 0 means hold the last magnified position until the shutter is pressed. */
    static int eyeLossHoldSeconds(Context context) {
        int value = prefs(context).getInt(EYE_LOSS_HOLD, 4);
        return value == 0 || value == 3 || value == 4 || value == 5 ? value : 4;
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

    static void setEyeLossHoldSeconds(Context context, int value) {
        if (value != 0 && value != 3 && value != 4 && value != 5) value = 4;
        prefs(context).edit().putInt(EYE_LOSS_HOLD, value).commit();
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

    static String eyeLossHoldLabel(int seconds) {
        return seconds == 0 ? "UNLIMITED (UNTIL SHUTTER)" : seconds + "s";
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
