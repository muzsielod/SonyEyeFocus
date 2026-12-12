package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.provider.BaseColumns;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.sony.scalar.media.AvindexContentInfo;
import com.sony.scalar.provider.AvindexStore;
import com.sony.scalar.sysutil.ScalarInput;

import java.io.File;
import java.util.Locale;

public final class PhotoViewerActivity extends Activity {
    public static final String EXTRA_RETURN_TO_LIVE_VIEW = "return_to_live_view";
    private static final int REQUEST_EXTERNAL_VIEWER = 6021;

    private final Handler handler = new Handler();
    private ImageView imageView;
    private TextView statusView;
    private volatile boolean loading;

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
        statusView.setTextSize(15);
        statusView.setGravity(Gravity.CENTER);
        statusView.setText("Loading latest photo...");
        root.addView(statusView, new LinearLayout.LayoutParams(-1, 44));
        setContentView(root);
        loadLatestPhoto();
    }

    private void loadLatestPhoto() {
        if (loading) return;
        loading = true;
        new Thread(new Runnable() {
            public void run() {
                LatestImage latest = null;
                String errorMessage = null;
                try {
                    latest = findLatestImage();
                    if (latest == null) throw new IllegalStateException("No captured photo was found");
                } catch (Throwable error) {
                    errorMessage = "Photo unavailable: " + error.getMessage();
                    AppLog.writeException(PhotoViewerActivity.this, "Could not find latest photo", error);
                }

                final LatestImage foundImage = latest;
                final String message = errorMessage;
                handler.post(new Runnable() {
                    public void run() {
                        loading = false;
                        if (isFinishing()) return;
                        if (foundImage == null) {
                            statusView.setText(message == null ? "Photo unavailable" : message);
                            return;
                        }
                        if (!launchExternalViewer(foundImage.path)) {
                            loadScreenNail(foundImage.id);
                        }
                    }
                });
            }
        }, "EyeFocusPhotoViewer").start();
    }

    private boolean launchExternalViewer(String path) {
        if (path == null || path.length() == 0) return false;
        File image = new File(path);
        String lowerPath = path.toLowerCase(Locale.US);
        if (!lowerPath.endsWith(".jpg") && !lowerPath.endsWith(".jpeg")) return false;
        if (!image.isFile()) {
            AppLog.write(this, "Latest photo path is unavailable to external viewer: " + path);
            return false;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(Uri.fromFile(image), "image/jpeg");
        if (intent.resolveActivity(getPackageManager()) == null) return false;
        try {
            AppLog.write(this, "Opening latest photo through Android ACTION_VIEW");
            statusView.setText("Opening photo viewer...");
            startActivityForResult(intent, REQUEST_EXTERNAL_VIEWER);
            return true;
        } catch (Throwable error) {
            AppLog.writeException(this, "Could not launch Android photo viewer", error);
            return false;
        }
    }

    private void loadScreenNail(final long imageId) {
        if (loading) return;
        loading = true;
        final int targetWidth = Math.max(640, getWindowManager().getDefaultDisplay().getWidth());
        final int targetHeight = Math.max(360, getWindowManager().getDefaultDisplay().getHeight());
        statusView.setText("Opening screen preview...");
        new Thread(new Runnable() {
            public void run() {
                Bitmap bitmap = null;
                String message = null;
                try {
                    byte[] screennail = AvindexStore.Images.Media.getScreennail(
                            getContentResolver(), AvindexStore.Images.Media.EXTERNAL_CONTENT_URI,
                            imageId);
                    if (screennail == null || screennail.length == 0) {
                        throw new IllegalStateException("No camera preview image is available");
                    }

                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(screennail, 0, screennail.length, bounds);
                    if (bounds.outWidth < 1 || bounds.outHeight < 1) {
                        throw new IllegalStateException("The camera preview image is invalid");
                    }

                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight,
                            targetWidth, targetHeight);
                    options.inPreferredConfig = Bitmap.Config.RGB_565;
                    bitmap = BitmapFactory.decodeByteArray(
                            screennail, 0, screennail.length, options);
                    if (bitmap == null) throw new IllegalStateException("Could not decode the preview image");

                    int orientation = readOrientation(imageId);
                    int degrees = orientation == 6 ? 90 : orientation == 3 ? 180
                            : orientation == 8 ? 270 : 0;
                    if (degrees != 0) {
                        Matrix matrix = new Matrix();
                        matrix.postRotate(degrees);
                        Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(),
                                bitmap.getHeight(), matrix, true);
                        if (rotated != bitmap) bitmap.recycle();
                        bitmap = rotated;
                    }
                } catch (Throwable error) {
                    message = "Screen preview unavailable: " + error.getMessage();
                    AppLog.writeException(PhotoViewerActivity.this,
                            "Could not load camera screen-nail", error);
                }

                final Bitmap loadedBitmap = bitmap;
                final String result = message;
                handler.post(new Runnable() {
                    public void run() {
                        loading = false;
                        if (isFinishing()) {
                            if (loadedBitmap != null) loadedBitmap.recycle();
                            return;
                        }
                        if (loadedBitmap != null) {
                            imageView.setImageBitmap(loadedBitmap);
                            statusView.setText("Screen preview  |  PLAY / DELETE / ENTER: return");
                        } else {
                            statusView.setText(result == null
                                    ? "Photo unavailable  |  PLAY / DELETE / ENTER: return"
                                    : result + "  |  PLAY / DELETE / ENTER: return");
                        }
                    }
                });
            }
        }, "EyeFocusScreenNail").start();
    }

    private LatestImage findLatestImage() {
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(
                    AvindexStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[] { BaseColumns._ID, AvindexStore.Images.Media.DATA },
                    null, null,
                    AvindexStore.Images.Media.CONTENT_CREATED_UTC_DATE_TIME + " DESC");
            if (cursor == null || !cursor.moveToFirst()) return null;
            long imageId = cursor.getLong(cursor.getColumnIndexOrThrow(BaseColumns._ID));
            String path = cursor.getString(
                    cursor.getColumnIndexOrThrow(AvindexStore.Images.Media.DATA));
            return new LatestImage(imageId, path);
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private static final class LatestImage {
        final long id;
        final String path;

        LatestImage(long id, String path) {
            this.id = id;
            this.path = path;
        }
    }

    private int readOrientation(long imageId) {
        AvindexContentInfo info = null;
        try {
            info = AvindexStore.Images.Media.getImageInfo(
                    getContentResolver(), AvindexStore.Images.Media.EXTERNAL_CONTENT_URI, imageId);
            return info == null ? 1 : info.getAttributeInt(AvindexContentInfo.TAG_ORIENTATION, 1);
        } catch (Throwable error) {
            AppLog.writeException(this, "Photo orientation unavailable", error);
            return 1;
        } finally {
            if (info != null) {
                try { info.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    private static int sampleSize(int width, int height, int targetWidth, int targetHeight) {
        int sample = 1;
        while (width / (sample * 2) >= targetWidth
                && height / (sample * 2) >= targetHeight) {
            sample *= 2;
        }
        return sample;
    }

    private void returnToCapture() {
        if (getIntent().getBooleanExtra(EXTRA_RETURN_TO_LIVE_VIEW, false)) {
            startActivity(new android.content.Intent(this, LiveViewActivity.class));
        }
        finish();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_EXTERNAL_VIEWER) returnToCapture();
    }

    @Override
    public void onBackPressed() {
        returnToCapture();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isKey(event, ScalarInput.ISV_KEY_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY)
                || isKey(event, ScalarInput.ISV_KEY_IR_PLAY, -1)
                || isKey(event, ScalarInput.ISV_KEY_PREVIEW, -1)
                || event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || isKey(event, ScalarInput.ISV_KEY_DELETE, KeyEvent.KEYCODE_DEL)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1)
                || isKey(event, ScalarInput.ISV_KEY_ENTER, KeyEvent.KEYCODE_ENTER)
                || event.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER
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
}
