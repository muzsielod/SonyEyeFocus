package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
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
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(PhotoViewerActivity.this,
                        "PLAY detected in photo viewer; returning to capture");
                returnToCapture();
                return;
            }
            if (halfShutterPressed && !polledHalfShutterPressed) {
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(PhotoViewerActivity.this,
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

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xff000000);

        imageView = new ImageView(this);
        imageView.setBackgroundColor(0xff000000);
        // Show the raw camera preview orientation. Portrait captures are not rotated
        // into a narrow upright strip; CENTER_CROP uses the whole landscape LCD
        // while preserving image proportions.
        imageView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(imageView, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        // Photo-review information belongs on the photo preview, not on Live View.
        // Keep it in the lower-right image area, clear of the display edge.
        statusView = new TextView(this);
        statusView.setTextColor(0xffffffff);
        statusView.setTextSize(12);
        statusView.setBackgroundColor(0xB8000000);
        statusView.setPadding(dp(8), dp(6), dp(8), dp(6));
        statusView.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        statusView.setMaxLines(4);
        statusView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        statusView.setText("LOADING PHOTO PREVIEW...");
        FrameLayout.LayoutParams status = new FrameLayout.LayoutParams(dp(248), -2,
                Gravity.BOTTOM | Gravity.RIGHT);
        status.setMargins(0, 0, dp(8), dp(24));
        root.addView(statusView, status);
        setContentView(root);

        loadLatestPhoto();
    }

    private void loadLatestPhoto() {
        statusView.setText("LOADING PHOTO PREVIEW...");
        final int targetWidth = Math.max(640, getResources().getDisplayMetrics().widthPixels);
        final int targetHeight = Math.max(480, getResources().getDisplayMetrics().heightPixels);
        new Thread(new Runnable() {
            public void run() {
                Bitmap bitmap = null;
                String message = null;
                String imageName = null;
                String previewSource = "camera screen-nail";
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

                    // On some Scalar firmware builds AvindexGraphics.getScreenNail()
                    // returns null. OpenMemories' CameraImageInfo wraps that null in a
                    // ByteArrayInputStream without checking it, which throws an NPE.
                    // Treat this as a missing preview and continue with safe fallbacks.
                    try {
                        previewStream = imageInfo.getPreviewImage();
                    } catch (Throwable previewError) {
                        if (AppLog.isLoggingEnabled()) AppLog.writeWarning(
                                PhotoViewerActivity.this,
                                "Camera screen-nail unavailable; trying JPEG fallback: "
                                        + previewError);
                    }

                    if (previewStream != null) {
                        try {
                            BitmapFactory.Options options = new BitmapFactory.Options();
                            options.inPreferredConfig = Bitmap.Config.RGB_565;
                            options.inDither = true;
                            bitmap = BitmapFactory.decodeStream(previewStream, null, options);
                        } catch (Throwable previewDecodeError) {
                            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(
                                    PhotoViewerActivity.this,
                                    "Camera screen-nail decode failed; trying JPEG fallback: "
                                            + previewDecodeError);
                        } finally {
                            try { previewStream.close(); } catch (Exception ignored) {}
                            previewStream = null;
                        }
                    }

                    // A JPEG full-image stream is available for JPEG captures. Decode
                    // it at a screen-sized sample rate so a 24 MP file is never loaded
                    // as a full-resolution Bitmap on the camera's limited Android RAM.
                    if (bitmap == null) {
                        bitmap = decodeSampledFullImage(imageInfo, targetWidth, targetHeight);
                        if (bitmap != null) {
                            previewSource = "sampled JPEG fallback";
                            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(
                                    PhotoViewerActivity.this,
                                    "Camera screen-nail unavailable; displayed sampled full JPEG");
                        }
                    }

                    // RAW captures may not expose a full JPEG stream. A small embedded
                    // camera thumbnail is the final fallback when it is available.
                    if (bitmap == null) {
                        bitmap = decodeCameraThumbnail(imageInfo);
                        if (bitmap != null) {
                            previewSource = "camera thumbnail";
                            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(
                                    PhotoViewerActivity.this,
                                    "Screen-nail/JPEG unavailable; displayed camera thumbnail");
                        }
                    }

                    if (bitmap == null) {
                        throw new IllegalStateException(
                                "Camera supplied no usable screen-nail, JPEG preview, or thumbnail");
                    }
                    if (AppLog.isLoggingEnabled()) AppLog.write(PhotoViewerActivity.this,
                            "Photo preview loaded: source=" + previewSource
                                    + " metadata=" + imageInfo.getOrientation()
                                    + " size=" + bitmap.getWidth() + "x" + bitmap.getHeight()
                                    + " scale=CENTER_CROP");
                } catch (Throwable error) {
                    message = "Photo preview unavailable: " + error.getMessage();
                    if (AppLog.isLoggingEnabled()) AppLog.writeWarning(PhotoViewerActivity.this,
                            "Could not display latest photo: " + error);
                } finally {
                    if (previewStream != null) {
                        try { previewStream.close(); } catch (Exception ignored) {}
                    }
                    if (cursor != null) {
                        try { cursor.close(); } catch (Exception ignored) {}
                    }
                }

                final Bitmap loadedPreview = bitmap;
                final String loadedMessage = message;
                final String loadedName = imageName;
                final String loadedSource = previewSource;
                handler.post(new Runnable() {
                    public void run() {
                        if (isFinishing()) {
                            if (loadedPreview != null) loadedPreview.recycle();
                            return;
                        }
                        if (loadedPreview == null) {
                            statusView.setText("PHOTO PREVIEW UNAVAILABLE\n"
                                    + (loadedMessage == null ? "No photo available" : loadedMessage)
                                    + "\nS1 / PLAY / ENTER / DELETE: BACK");
                            return;
                        }
                        previewBitmap = loadedPreview;
                        imageView.setImageBitmap(previewBitmap);
                        statusView.setText("PHOTO PREVIEW (" + loadedSource + ")"
                                + (loadedName == null ? "" : "\n" + loadedName)
                                + "\nS1 / PLAY / ENTER / DELETE: BACK");
                    }
                });
            }
        }, "EyeFocusPhotoPreview").start();
    }

    private Bitmap decodeSampledFullImage(ImageInfo imageInfo, int targetWidth, int targetHeight) {
        InputStream boundsStream = null;
        InputStream imageStream = null;
        try {
            boundsStream = imageInfo.getFullImage();
            if (boundsStream == null) return null;

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(boundsStream, null, bounds);
            int sourceWidth = bounds.outWidth;
            int sourceHeight = bounds.outHeight;
            if (sourceWidth <= 0 || sourceHeight <= 0) return null;

            int sampleSize = 1;
            while (sampleSize < 32
                    && sourceWidth / (sampleSize * 2) >= targetWidth
                    && sourceHeight / (sampleSize * 2) >= targetHeight) {
                sampleSize *= 2;
            }

            try { boundsStream.close(); } catch (Exception ignored) {}
            boundsStream = null;

            // getFullImage() returns a new stream for each call; reopen after the
            // bounds pass because BitmapFactory has consumed the first stream.
            imageStream = imageInfo.getFullImage();
            if (imageStream == null) return null;

            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSize;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            options.inDither = true;
            return BitmapFactory.decodeStream(imageStream, null, options);
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(PhotoViewerActivity.this,
                    "Sampled full-JPEG fallback unavailable: " + error);
            return null;
        } finally {
            if (boundsStream != null) {
                try { boundsStream.close(); } catch (Exception ignored) {}
            }
            if (imageStream != null) {
                try { imageStream.close(); } catch (Exception ignored) {}
            }
        }
    }

    private Bitmap decodeCameraThumbnail(ImageInfo imageInfo) {
        InputStream thumbnailStream = null;
        try {
            thumbnailStream = imageInfo.getThumbnail();
            if (thumbnailStream == null) return null;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            options.inDither = true;
            return BitmapFactory.decodeStream(thumbnailStream, null, options);
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(PhotoViewerActivity.this,
                    "Camera thumbnail fallback unavailable: " + error);
            return null;
        } finally {
            if (thumbnailStream != null) {
                try { thumbnailStream.close(); } catch (Exception ignored) {}
            }
        }
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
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


    private void returnToCapture() {
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Photo preview closed; returning to shooting activity");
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
