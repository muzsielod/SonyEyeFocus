package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.sony.scalar.sysutil.KeyStatus;
import com.sony.scalar.sysutil.ScalarInput;

public final class MainActivity extends Activity {
    private static final long DELETE_LONG_PRESS_MS = 850L;

    private final Handler handler = new Handler();
    private final TextView[] rows = new TextView[8];
    private LinearLayout menu;
    private ScrollView menuScroll;
    private TextView footer;
    private int selected;
    private boolean deleteLongPressed;
    private boolean deleteIsDown;
    private boolean resumed;
    private boolean polledPlayPressed;
    private boolean reviewOpening;
    private boolean liveViewOpening;

    private final Runnable playbackKeyMonitor = new Runnable() {
        public void run() {
            if (!resumed || isFinishing()) return;
            boolean pressed = isScalarKeyPressed(ScalarInput.ISV_KEY_PLAY)
                    || isScalarKeyPressed(ScalarInput.ISV_KEY_IR_PLAY)
                    || isScalarKeyPressed(ScalarInput.ISV_KEY_PREVIEW);
            if (pressed && !polledPlayPressed && !reviewOpening) {
                AppLog.write(MainActivity.this, "PLAY detected through ScalarInput key-status polling on main menu");
                openPhotoReview();
            }
            polledPlayPressed = pressed;
            handler.postDelayed(this, 80L);
        }
    };

    private boolean isScalarKeyPressed(int scalarKey) {
        try {
            KeyStatus status = ScalarInput.getKeyStatus(scalarKey);
            return status != null && status.valid == ScalarInput.VALID
                    && status.status == ScalarInput.STATUS_ON;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private final Runnable deleteLongPress = new Runnable() {
        public void run() {
            if (!deleteIsDown || isFinishing()) return;
            deleteLongPressed = true;
            AppLog.write(MainActivity.this, "Menu long-press Delete: opening diagnostics");
            startActivity(new Intent(MainActivity.this, DiagnosticActivity.class));
        }
    };

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        AppLog.installCrashHandler(this);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        buildMenu();
        renderMenu();
    }

    private void buildMenu() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setPadding(34, 20, 34, 14);

        TextView title = new TextView(this);
        title.setText("SONY EYEFOCUS");
        title.setTextColor(Color.WHITE);
        title.setTextSize(27);
        title.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(title, new LinearLayout.LayoutParams(-1, 52));

        TextView subtitle = new TextView(this);
        subtitle.setText("ILCE-7  |  MANUAL EYE-FOCUS ASSIST PROTOTYPE");
        subtitle.setTextColor(Color.rgb(150, 170, 190));
        subtitle.setTextSize(13);
        root.addView(subtitle, new LinearLayout.LayoutParams(-1, 30));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setFocusable(false);
        scroll.setFocusableInTouchMode(false);
        menuScroll = scroll;
        menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        String[] labels = new String[] {
                "START LIVE VIEW", "AUTOMATIC EYE MAGNIFICATION", "MAGNIFICATION LEVEL",
                "EYE SELECTION", "TRACKING SENSITIVITY", "EYE-LOSS HOLD TIME",
                "PHOTO REVIEW", "EXIT"
        };
        for (int i = 0; i < labels.length; i++) {
            TextView row = new TextView(this);
            row.setTextSize(18);
            row.setTextColor(Color.WHITE);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(16, 5, 16, 5);
            rows[i] = row;
            menu.addView(row, new LinearLayout.LayoutParams(-1, 52));
        }
        scroll.addView(menu);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        footer = new TextView(this);
        footer.setTextColor(Color.LTGRAY);
        footer.setTextSize(13);
        footer.setText("UP/DOWN or SCROLL WHEEL: select   LEFT/RIGHT: change   ENTER: open\nS1/S2: Live View   DELETE: exit   LONG-PRESS DELETE: diagnostics");
        root.addView(footer, new LinearLayout.LayoutParams(-1, 45));
        setContentView(root);
    }

    private void renderMenu() {
        boolean auto = EyeFocusSettings.autoMagnification(this);
        for (int i = 0; i < rows.length; i++) {
            String value = "";
            if (i == 1) value = auto ? "   ON" : "   OFF";
            if (i == 2) value = "   " + EyeFocusSettings.magnificationLabel(EyeFocusSettings.magnificationChoice(this));
            if (i == 3) value = "   " + EyeFocusSettings.eyeLabel(EyeFocusSettings.eyeSelection(this));
            if (i == 4) value = "   " + EyeFocusSettings.sensitivityLabel(EyeFocusSettings.sensitivity(this));
            if (i == 5) value = "   " + EyeFocusSettings.eyeLossHoldLabel(EyeFocusSettings.eyeLossHoldSeconds(this));
            String label;
            switch (i) {
                case 0: label = "START LIVE VIEW"; break;
                case 1: label = "AUTOMATIC EYE MAGNIFICATION" + value; break;
                case 2: label = "MAGNIFICATION LEVEL" + value; break;
                case 3: label = "EYE SELECTION" + value; break;
                case 4: label = "TRACKING SENSITIVITY" + value; break;
                case 5: label = "EYE-LOSS HOLD TIME" + value; break;
                case 6: label = "PHOTO REVIEW"; break;
                default: label = "EXIT"; break;
            }
            rows[i].setText((i == selected ? "▶  " : "   ") + label);
            rows[i].setBackgroundColor(i == selected ? Color.rgb(35, 75, 110) : Color.BLACK);
            rows[i].setTextColor(i == selected ? Color.WHITE : Color.rgb(205, 215, 225));
            rows[i].setSelected(i == selected);
        }
        keepSelectedRowVisible();
    }

    private void keepSelectedRowVisible() {
        if (menuScroll == null) return;
        menuScroll.post(new Runnable() {
            public void run() {
                if (selected < 0 || selected >= rows.length || menuScroll.getHeight() <= 0) return;
                TextView selectedRow = rows[selected];
                int visibleTop = menuScroll.getScrollY();
                int visibleBottom = visibleTop + menuScroll.getHeight();
                int rowTop = selectedRow.getTop();
                int rowBottom = selectedRow.getBottom();
                if (rowTop < visibleTop) {
                    menuScroll.scrollTo(0, rowTop);
                } else if (rowBottom > visibleBottom) {
                    menuScroll.scrollTo(0, rowBottom - menuScroll.getHeight());
                }
            }
        });
    }

    private void changeSelected(int direction) {
        if (selected == 1) {
            EyeFocusSettings.setAutoMagnification(this, !EyeFocusSettings.autoMagnification(this));
        } else if (selected == 2) {
            EyeFocusSettings.setMagnificationChoice(this, (EyeFocusSettings.magnificationChoice(this) + direction + 4) % 4);
        } else if (selected == 3) {
            EyeFocusSettings.setEyeSelection(this, (EyeFocusSettings.eyeSelection(this) + direction + 3) % 3);
        } else if (selected == 4) {
            EyeFocusSettings.setSensitivity(this, (EyeFocusSettings.sensitivity(this) + direction + 3) % 3);
        } else if (selected == 5) {
            int[] holds = new int[] { 3, 4, 5, 0 };
            int current = EyeFocusSettings.eyeLossHoldSeconds(this);
            int index = 0;
            for (int i = 0; i < holds.length; i++) {
                if (holds[i] == current) index = i;
            }
            EyeFocusSettings.setEyeLossHoldSeconds(this,
                    holds[(index + direction + holds.length) % holds.length]);
        }
        renderMenu();
    }

    private void activateSelected() {
        if (selected == 0) {
            startLiveView();
        } else if (selected >= 1 && selected <= 5) {
            changeSelected(1);
        } else if (selected == 6) {
            openPhotoReview();
        } else {
            finish();
        }
    }

    private void startLiveView() {
        if (liveViewOpening) return;
        liveViewOpening = true;
        AppLog.write(this, "Starting Live View from menu shutter/selection");
        try {
            startActivity(new Intent(this, LiveViewActivity.class));
        } catch (Throwable error) {
            liveViewOpening = false;
            AppLog.write(this, "Could not open Live View from main menu: " + error);
        }
    }

    private void openPhotoReview() {
        if (reviewOpening) return;
        reviewOpening = true;
        AppLog.write(this, "Opening EyeFocus photo review from main menu");
        try {
            startActivity(new Intent(this, ImageReviewActivity.class));
        } catch (Throwable error) {
            reviewOpening = false;
            AppLog.write(this, "Could not open EyeFocus photo review from main menu: " + error);
        }
    }

    private static int scan(KeyEvent event) {
        int value = event.getScanCode();
        return value == 0 ? event.getKeyCode() : value;
    }

    private boolean isKey(KeyEvent event, int scalarCode, int androidCode) {
        return event.getScanCode() == scalarCode || event.getKeyCode() == scalarCode
                || (androidCode >= 0 && event.getKeyCode() == androidCode);
    }

    private boolean isDelete(KeyEvent event) {
        return isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1);
    }

    private boolean isPlay(KeyEvent event) {
        return isKey(event, ScalarInput.ISV_KEY_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY)
                || isKey(event, ScalarInput.ISV_KEY_IR_PLAY, -1)
                || isKey(event, ScalarInput.ISV_KEY_PREVIEW, -1)
                || event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
    }

    private boolean isShutterKey(KeyEvent event) {
        return isKey(event, ScalarInput.ISV_KEY_S1_1, -1)
                || isKey(event, ScalarInput.ISV_KEY_S1_2, -1)
                || isKey(event, ScalarInput.ISV_KEY_S2, KeyEvent.KEYCODE_CAMERA);
    }

    private boolean isDialClockwise(KeyEvent event) {
        return isKey(event, ScalarInput.ISV_DIAL_1_CLOCKWISE, -1)
                || isKey(event, ScalarInput.ISV_DIAL_2_CLOCKWISE, -1)
                || isKey(event, ScalarInput.ISV_DIAL_3_CLOCKWISE, -1)
                || isKey(event, ScalarInput.ISV_DIAL_KURU_CLOCKWISE, -1);
    }

    private boolean isDialCounterClockwise(KeyEvent event) {
        return isKey(event, ScalarInput.ISV_DIAL_1_COUNTERCW, -1)
                || isKey(event, ScalarInput.ISV_DIAL_2_COUNTERCW, -1)
                || isKey(event, ScalarInput.ISV_DIAL_3_COUNTERCW, -1)
                || isKey(event, ScalarInput.ISV_DIAL_KURU_COUNTERCW, -1);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        reviewOpening = false;
        liveViewOpening = false;
        // The long-press opens another Activity while Delete may still be held.
        handler.removeCallbacks(deleteLongPress);
        deleteIsDown = false;
        renderMenu();
        polledPlayPressed = isPlaybackKeyPressed();
        handler.removeCallbacks(playbackKeyMonitor);
        handler.postDelayed(playbackKeyMonitor, 80L);
    }

    private boolean isPlaybackKeyPressed() {
        return isScalarKeyPressed(ScalarInput.ISV_KEY_PLAY)
                || isScalarKeyPressed(ScalarInput.ISV_KEY_IR_PLAY)
                || isScalarKeyPressed(ScalarInput.ISV_KEY_PREVIEW);
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(playbackKeyMonitor);
        handler.removeCallbacks(deleteLongPress);
        super.onPause();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (isDelete(event)
                    || isKey(event, ScalarInput.ISV_KEY_UP, KeyEvent.KEYCODE_DPAD_UP)
                    || isKey(event, ScalarInput.ISV_KEY_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
                    || isKey(event, ScalarInput.ISV_KEY_LEFT, KeyEvent.KEYCODE_DPAD_LEFT)
                    || isKey(event, ScalarInput.ISV_KEY_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT)
                    || isKey(event, ScalarInput.ISV_KEY_ENTER, KeyEvent.KEYCODE_ENTER)
                    || isPlay(event)
                    || isShutterKey(event)
                    || isDialClockwise(event)
                    || isDialCounterClockwise(event)
                    || event.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER) {
                return onKeyDown(event.getKeyCode(), event);
            }
        } else if (event.getAction() == KeyEvent.ACTION_UP
                && (isDelete(event) || isShutterKey(event))) {
            return onKeyUp(event.getKeyCode(), event);
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_SCROLL) {
            float vertical = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            float horizontal = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
            if (vertical > 0.0f || horizontal < 0.0f) {
                selected = (selected + rows.length - 1) % rows.length;
                renderMenu();
                return true;
            }
            if (vertical < 0.0f || horizontal > 0.0f) {
                selected = (selected + 1) % rows.length;
                renderMenu();
                return true;
            }
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isShutterKey(event)) {
            if (event.getRepeatCount() == 0) startLiveView();
            return true;
        }
        if (isPlay(event)) {
            if (event.getRepeatCount() == 0) openPhotoReview();
            return true;
        }
        if (isDialClockwise(event)) {
            if (event.getRepeatCount() == 0) {
                selected = (selected + 1) % rows.length;
                renderMenu();
            }
            return true;
        }
        if (isDialCounterClockwise(event)) {
            if (event.getRepeatCount() == 0) {
                selected = (selected + rows.length - 1) % rows.length;
                renderMenu();
            }
            return true;
        }
        if (isDelete(event)) {
            if (!deleteIsDown && event.getRepeatCount() == 0) {
                deleteIsDown = true;
                deleteLongPressed = false;
                handler.postDelayed(deleteLongPress, DELETE_LONG_PRESS_MS);
            }
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_UP, KeyEvent.KEYCODE_DPAD_UP)) {
            selected = (selected + rows.length - 1) % rows.length;
            renderMenu();
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)) {
            selected = (selected + 1) % rows.length;
            renderMenu();
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_LEFT, KeyEvent.KEYCODE_DPAD_LEFT)) {
            changeSelected(-1);
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            changeSelected(1);
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_ENTER, KeyEvent.KEYCODE_ENTER)
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            if (event.getRepeatCount() == 0) activateSelected();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (isShutterKey(event)) return true;
        if (isDelete(event)) {
            handler.removeCallbacks(deleteLongPress);
            boolean wasLongPress = deleteLongPressed;
            deleteIsDown = false;
            deleteLongPressed = false;
            if (!wasLongPress) finish();
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(deleteLongPress);
        super.onDestroy();
    }
}
