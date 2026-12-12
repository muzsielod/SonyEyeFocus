package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.os.Bundle;
import android.os.Handler;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.github.ma1co.openmemories.framework.ImageInfo;
import com.github.ma1co.openmemories.framework.MediaManager;
import com.sony.scalar.sysutil.KeyStatus;
import com.sony.scalar.sysutil.ScalarInput;

import java.io.InputStream;

public final class PhotoViewerActivity extends Activity {
    public static final String EXTRA_RETURN_TO_LIVE_VIEW = "return_to_live_view";

    private final Handler handler = new Handler();
    private ImageView imageView;
    private TextView statusView;
    private TextView controlsView;
    private Bitmap previewBitmap;
    private boolean resumed;
    private boolean polledPlaybackKeyPressed;
    private boolean polledHalfShutterPressed;

    private final Runnable playbackKeyMonitor = new Runnable() {
        public void run() {
            if (!resumed || isFinishing()) return;
            boolean pressed = isPlaybackKeyPressed();
            boolean halfShutterPressed = isHalfShutterPressed();
            if (pressed && !polledPlaybackKeyPressed) {
                AppLog.write(PhotoViewerActivity.this,
                        "PLAY detected in photo viewer; returning to capture");
                returnToCapture();
                return;
            }
            if (halfShutterPressed && !polledHalfShutterPressed) {
                AppLog.write(PhotoViewerActivity.this,
                        "Half-press shutter detected by ScalarInput polling; returning to Live View");
                returnToCapture();
                return;
            }
            polledPlaybackKeyPressed = pressed;
            polledHalfShutterPressed = halfShutterPressed;
            handler.postDelayed(this, 80L);
        }
    };

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff000000);

        imageView = new ImageView(this);
        imageView.setBackgroundColor(0xff000000);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(imageView, new LinearLayout.LayoutParams(-1, 0, 1));

        statusView = new TextView(this);
        statusView.setTextColor(0xffffffff);
        statusView.setTextSize(12);
        statusView.setSingleLine(true);
        statusView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(10, 2, 10, 2);
        statusView.setText("Loading latest photo preview...");
        root.addView(statusView, new LinearLayout.LayoutParams(-1, 24));

        controlsView = new TextView(this);
        controlsView.setTextColor(0xffdddddd);
        controlsView.setTextSize(11);
        controlsView.setSingleLine(true);
        controlsView.setGravity(Gravity.CENTER);
        controlsView.setPadding(8, 2, 8, 2);
        controlsView.setText("HALF-PRESS = LIVE VIEW   |   PLAY / ENTER / DELETE = BACK");
        root.addView(controlsView, new LinearLayout.LayoutParams(-1, 24));
        setContentView(root);

        loadLatestPhoto();
    }

    private void loadLatestPhoto() {
        statusView.setText("Loading latest photo preview...");
        new Thread(new Runnable() {
            public void run() {
                Bitmap bitmap = null;
                String message = null;
                String imageName = null;
                Cursor cursor = null;
                InputStream previewStream = null;
                try {
                    MediaManager mediaManager = MediaManager.create(PhotoViewerActivity.this);
                    cursor = mediaManager.queryNewestImages();
                    if (cursor == null || !cursor.moveToFirst()) {
                        throw new IllegalStateException("No captured photo was found");
                    }

                    long imageId = mediaManager.getImageId(cursor);
                    ImageInfo imageInfo = mediaManager.getImageInfo(imageId);
                    imageName = imageInfo.getFilename();
                    previewStream = imageInfo.getPreviewImage();
                    if (previewStream == null) {
                        throw new IllegalStateException("Camera did not provide a screen-nail preview");
                    }

                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inPreferredConfig = Bitmap.Config.RGB_565;
                    options.inDither = true;
                    bitmap = BitmapFactory.decodeStream(previewStream, null, options);
                    if (bitmap == null) {
                        throw new IllegalStateException("Could not decode the screen-nail preview");
                    }
                    bitmap = orientPreview(bitmap, imageInfo.getOrientation());
                } catch (Throwable error) {
                    message = "Photo preview unavailable: " + error.getMessage();
                    AppLog.writeException(PhotoViewerActivity.this,
                            "Could not load preview through MediaManager", error);
                } finally {
                    if (previewStream != null) {
                        try { previewStream.close(); } catch (Exception ignored) {}
                    }
                    if (cursor != null) cursor.close();
                }

                final Bitmap loadedPreview = bitmap;
                final String loadedMessage = message;
                final String loadedName = imageName;
                handler.post(new Runnable() {
                    public void run() {
                        if (isFinishing()) {
                            if (loadedPreview != null) loadedPreview.recycle();
                            return;
                        }
                        if (loadedPreview == null) {
                            statusView.setText(loadedMessage == null
                                    ? "Photo preview unavailable"
                                    : loadedMessage);
                            return;
                        }
                        previewBitmap = loadedPreview;
                        imageView.setImageBitmap(previewBitmap);
                        statusView.setText("LATEST PHOTO"
                                + (loadedName == null ? "" : "  |  " + loadedName));
                    }
                });
            }
        }, "EyeFocusPhotoPreview").start();
    }

    private boolean isScalarKeyPressed(int scalarKey) {
        try {
            KeyStatus status = ScalarInput.getKeyStatus(scalarKey);
            return status != null && status.valid == ScalarInput.VALID
                    && status.status == ScalarInput.STATUS_ON;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isPlaybackKeyPressed() {
        return isScalarKeyPressed(ScalarInput.ISV_KEY_PLAY)
                || isScalarKeyPressed(ScalarInput.ISV_KEY_IR_PLAY)
                || isScalarKeyPressed(ScalarInput.ISV_KEY_PREVIEW);
    }

    private boolean isHalfShutterPressed() {
        return isScalarKeyPressed(ScalarInput.ISV_KEY_S1_1)
                || isScalarKeyPressed(ScalarInput.ISV_KEY_S1_2);
    }

    private boolean isHalfShutterKey(KeyEvent event) {
        return isKey(event, ScalarInput.ISV_KEY_S1_1, -1)
                || isKey(event, ScalarInput.ISV_KEY_S1_2, -1);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        SonyAppInfo.notifyShooting(this);
        // The PLAY press that opened this Activity may still be held. Seed the
        // edge detector from the current state so it only closes on a new press.
        polledPlaybackKeyPressed = isPlaybackKeyPressed();
        // Ignore a half-press already held while this screen is being opened;
        // only a new half-press should leave photo review.
        polledHalfShutterPressed = isHalfShutterPressed();
        handler.removeCallbacks(playbackKeyMonitor);
        handler.postDelayed(playbackKeyMonitor, 80L);
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(playbackKeyMonitor);
        super.onPause();
    }

    private static Bitmap orientPreview(Bitmap bitmap, int orientation) {
        int degrees = orientation == 6 ? 90 : orientation == 3 ? 180
                : orientation == 8 ? 270 : 0;
        if (degrees == 0) return bitmap;

        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(),
                bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) bitmap.recycle();
        return rotated;
    }

    private void returnToCapture() {
        AppLog.write(this, "Photo preview closed; returning to shooting activity");
        if (getIntent().getBooleanExtra(EXTRA_RETURN_TO_LIVE_VIEW, false)) {
            startActivity(new android.content.Intent(this, LiveViewActivity.class));
        }
        finish();
    }

    @Override
    public void onBackPressed() {
        returnToCapture();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (event.getScanCode() == SonyAppInfo.SCAN_CODE_PLAYBACK
                || isKey(event, ScalarInput.ISV_KEY_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY)
                || isKey(event, ScalarInput.ISV_KEY_IR_PLAY, -1)
                || isKey(event, ScalarInput.ISV_KEY_PREVIEW, -1)
                || event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || isKey(event, ScalarInput.ISV_KEY_DELETE, KeyEvent.KEYCODE_DEL)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1)
                || isKey(event, ScalarInput.ISV_KEY_ENTER, KeyEvent.KEYCODE_ENTER)
                || event.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER
                || isHalfShutterKey(event)
                || isKey(event, ScalarInput.ISV_KEY_S2, KeyEvent.KEYCODE_CAMERA)
                || event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (event.getRepeatCount() == 0) returnToCapture();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private boolean isKey(KeyEvent event, int scalarCode, int androidCode) {
        return event.getScanCode() == scalarCode || event.getKeyCode() == scalarCode
                || (androidCode >= 0 && event.getKeyCode() == androidCode);
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        handler.removeCallbacks(playbackKeyMonitor);
        if (previewBitmap != null && !previewBitmap.isRecycled()) {
            previewBitmap.recycle();
            previewBitmap = null;
        }
        super.onDestroy();
    }
}
