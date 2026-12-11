package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.provider.BaseColumns;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.graphics.Color;

import com.sony.scalar.media.AvindexContentInfo;
import com.sony.scalar.provider.AvindexStore;
import com.sony.scalar.sysutil.ScalarInput;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;

public final class ImageReviewActivity extends Activity {
    private static final int[] ZOOM_LEVELS = new int[] { 1, 2, 4, 8 };

    private Uri imagesUri;
    private Cursor imagesCursor;
    private long[] imageIds = new long[0];
    private String[] imageNames = new String[0];
    private int selectedIndex;
    private ImageView imageView;
    private TextView infoView;

    private Bitmap currentBitmap;
    private BitmapRegionDecoder currentDecoder;
    private int sourceWidth;
    private int sourceHeight;
    private int imageOrientation = 1;
    private int zoomIndex;
    private boolean screenNailFallback;

    // On the original ILCE-7, a verified MakerNote AF-point coordinate is not
    // available. For the most recent EyeFocus capture we can instead use the
    // tracked eye position saved at shutter time. Older photos use image centre.
    private boolean capturedEyeAnchorAvailable;
    private float capturedEyeX = 0.5f;
    private float capturedEyeY = 0.5f;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        capturedEyeAnchorAvailable = getIntent().getBooleanExtra("eye_anchor_valid", false);
        capturedEyeX = clamp01(getIntent().getFloatExtra("eye_anchor_x", 0.5f));
        capturedEyeY = clamp01(getIntent().getFloatExtra("eye_anchor_y", 0.5f));

        buildUi();
        loadImageIndex();
        if (state != null) {
            int restored = state.getInt("selected_index", 0);
            if (restored >= 0 && restored < imageIds.length) selectedIndex = restored;
            zoomIndex = 0;
        }
        showSelectedImage();
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        imageView = new ImageView(this);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(imageView, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        infoView = new TextView(this);
        infoView.setTextColor(Color.WHITE);
        infoView.setTextSize(14);
        infoView.setBackgroundColor(0xB8000000);
        infoView.setPadding(16, 10, 16, 10);
        infoView.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams info = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(infoView, info);
        setContentView(root);
    }

    private void loadImageIndex() {
        imagesUri = AvindexStore.Images.Media.EXTERNAL_CONTENT_URI;
        try {
            imagesCursor = getContentResolver().query(imagesUri,
                    new String[] { BaseColumns._ID, AvindexStore.Images.Media.DATA },
                    null, null, AvindexStore.Images.Media.CONTENT_CREATED_UTC_DATE_TIME + " DESC");
            if (imagesCursor == null) throw new IllegalStateException("Avindex returned no cursor");

            ArrayList<Long> ids = new ArrayList<Long>();
            ArrayList<String> names = new ArrayList<String>();
            int idColumn = imagesCursor.getColumnIndex(BaseColumns._ID);
            int dataColumn = imagesCursor.getColumnIndex(AvindexStore.Images.Media.DATA);
            while (imagesCursor.moveToNext()) {
                if (idColumn < 0) continue;
                ids.add(Long.valueOf(imagesCursor.getLong(idColumn)));
                String path = dataColumn >= 0 ? imagesCursor.getString(dataColumn) : null;
                if (path == null) {
                    names.add("Photo " + ids.size());
                } else {
                    int slash = path.lastIndexOf('/');
                    names.add(slash >= 0 ? path.substring(slash + 1) : path);
                }
                if (ids.size() >= 80) break;
            }

            imageIds = new long[ids.size()];
            imageNames = new String[names.size()];
            for (int i = 0; i < ids.size(); i++) {
                imageIds[i] = ids.get(i).longValue();
                imageNames[i] = names.get(i);
            }
        } catch (Throwable error) {
            AppLog.write(this, "Image review index failed: " + error);
            infoView.setText("Photo review is unavailable.\n" + error.getClass().getSimpleName()
                    + "\nPLAY or DELETE: return to live view");
        }
    }

    private void showSelectedImage() {
        recycleCurrentImage();
        zoomIndex = 0;

        if (imageIds.length == 0) {
            imageView.setImageDrawable(null);
            infoView.setText("No photos found on the memory card.\nPLAY or DELETE: return to live view");
            return;
        }

        try {
            imageOrientation = readOrientation(imageIds[selectedIndex]);
            screenNailFallback = false;
            currentDecoder = openFullResolutionDecoder(imageIds[selectedIndex]);

            if (currentDecoder == null) {
                byte[] thumbnail = AvindexStore.Images.Media.getScreennail(
                        getContentResolver(), imagesUri, imageIds[selectedIndex]);
                if (thumbnail == null || thumbnail.length == 0) {
                    throw new IllegalStateException("No JPEG or screen-nail preview available");
                }
                currentDecoder = BitmapRegionDecoder.newInstance(
                        new ByteArrayInputStream(thumbnail), false);
                screenNailFallback = true;
            }

            if (currentDecoder == null) throw new IllegalStateException("Could not open photo decoder");
            sourceWidth = currentDecoder.getWidth();
            sourceHeight = currentDecoder.getHeight();
            if (sourceWidth < 1 || sourceHeight < 1) {
                throw new IllegalStateException("Invalid image dimensions");
            }

            final int renderedIndex = selectedIndex;
            final BitmapRegionDecoder renderedDecoder = currentDecoder;
            imageView.post(new Runnable() {
                public void run() {
                    if (renderedIndex != selectedIndex || renderedDecoder != currentDecoder) return;
                    renderCurrentFrame();
                }
            });
            updateInfo();
        } catch (Throwable error) {
            recycleCurrentImage();
            imageView.setImageDrawable(null);
            infoView.setText(imageNames[selectedIndex] + "\nPreview unavailable: "
                    + error.getClass().getSimpleName()
                    + "\nLEFT/RIGHT: previous/next    PLAY or DELETE: return");
            AppLog.write(this, "Image review failed for id=" + imageIds[selectedIndex] + ": " + error);
        }
    }

    private BitmapRegionDecoder openFullResolutionDecoder(long imageId) {
        InputStream input = null;
        try {
            input = AvindexStore.Images.Media.getJpegImageInputStream(
                    getContentResolver(), imagesUri, imageId);
            if (input != null) {
                return BitmapRegionDecoder.newInstance(input, false);
            }
        } catch (Throwable error) {
            AppLog.write(this, "Full-resolution JPEG decoder unavailable for id=" + imageId + ": " + error);
        } finally {
            if (input != null) {
                try { input.close(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private int readOrientation(long imageId) {
        AvindexContentInfo meta = null;
        try {
            meta = AvindexStore.Images.Media.getImageInfo(
                    getContentResolver(), imagesUri, imageId);
            if (meta != null) {
                return meta.getAttributeInt(AvindexContentInfo.TAG_ORIENTATION, 1);
            }
        } catch (Throwable error) {
            AppLog.write(this, "Image orientation unavailable: " + error);
        } finally {
            if (meta != null) {
                try { meta.recycle(); } catch (Throwable ignored) {}
            }
        }
        return 1;
    }

    private void renderCurrentFrame() {
        if (currentDecoder == null || imageView == null) return;
        int viewWidth = imageView.getWidth();
        int viewHeight = imageView.getHeight();
        if (viewWidth < 2 || viewHeight < 2) return;

        int factor = ZOOM_LEVELS[zoomIndex];
        Rect crop = makeCropRect(factor, viewWidth, viewHeight);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = chooseSampleSize(crop.width(), crop.height(), viewWidth, viewHeight);
        options.inPreferredConfig = Bitmap.Config.RGB_565;

        Bitmap decoded = null;
        try {
            decoded = currentDecoder.decodeRegion(crop, options);
            if (decoded == null) throw new IllegalStateException("Image region could not be decoded");
            currentBitmap = orient(decoded, imageOrientation);
            decoded = null;
            imageView.setImageBitmap(currentBitmap);
            updateInfo();
        } catch (Throwable error) {
            if (decoded != null && !decoded.isRecycled()) decoded.recycle();
            AppLog.write(this, "Photo zoom decode failed at " + factor + "x: " + error);
            if (factor > 1) {
                zoomIndex = 0;
                renderCurrentFrame();
            } else {
                infoView.setText(imageNames[selectedIndex] + "\nImage decode failed: "
                        + error.getClass().getSimpleName());
            }
        }
    }

    private Rect makeCropRect(int factor, int viewWidth, int viewHeight) {
        if (factor <= 1) return new Rect(0, 0, sourceWidth, sourceHeight);

        boolean rotated = imageOrientation == 6 || imageOrientation == 8;
        float rawViewAspect = rotated
                ? (float) viewHeight / (float) viewWidth
                : (float) viewWidth / (float) viewHeight;

        float baseHeight = Math.min((float) sourceHeight,
                (float) sourceWidth / rawViewAspect);
        float cropHeight = baseHeight / (float) factor;
        float cropWidth = cropHeight * rawViewAspect;
        if (cropWidth > sourceWidth) {
            cropWidth = sourceWidth;
            cropHeight = cropWidth / rawViewAspect;
        }
        if (cropHeight > sourceHeight) {
            cropHeight = sourceHeight;
            cropWidth = cropHeight * rawViewAspect;
        }

        float anchorX = capturedEyeAnchorAvailable && selectedIndex == 0 ? capturedEyeX : 0.5f;
        float anchorY = capturedEyeAnchorAvailable && selectedIndex == 0 ? capturedEyeY : 0.5f;
        float centreX = anchorX * sourceWidth;
        float centreY = anchorY * sourceHeight;

        int left = Math.round(centreX - cropWidth * 0.5f);
        int top = Math.round(centreY - cropHeight * 0.5f);
        int width = Math.max(2, Math.round(cropWidth));
        int height = Math.max(2, Math.round(cropHeight));
        left = clamp(left, 0, sourceWidth - width);
        top = clamp(top, 0, sourceHeight - height);
        return new Rect(left, top, left + width, top + height);
    }

    private static int chooseSampleSize(int regionWidth, int regionHeight,
                                        int viewWidth, int viewHeight) {
        int ratioWidth = Math.max(1, regionWidth / Math.max(1, viewWidth));
        int ratioHeight = Math.max(1, regionHeight / Math.max(1, viewHeight));
        int ratio = Math.min(ratioWidth, ratioHeight);
        int sample = 1;
        while (sample <= 8 && sample * 2 <= ratio) sample *= 2;
        return sample;
    }

    private Bitmap orient(Bitmap bitmap, int exifOrientation) {
        float degrees = 0.0f;
        if (exifOrientation == 3) degrees = 180.0f;
        else if (exifOrientation == 6) degrees = 90.0f;
        else if (exifOrientation == 8) degrees = 270.0f;
        if (degrees == 0.0f) return bitmap;

        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0,
                bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) bitmap.recycle();
        return rotated;
    }

    private void zoomIn() {
        if (currentDecoder == null || zoomIndex >= ZOOM_LEVELS.length - 1) return;
        zoomIndex++;
        renderCurrentFrame();
    }

    private void zoomOut() {
        if (currentDecoder == null || zoomIndex <= 0) return;
        zoomIndex--;
        renderCurrentFrame();
    }

    private void updateInfo() {
        if (infoView == null || imageIds.length == 0) return;
        String anchor = capturedEyeAnchorAvailable && selectedIndex == 0
                ? "EyeFocus eye target" : "image centre";
        String source = screenNailFallback ? "screen preview" : "full JPEG";
        infoView.setText((selectedIndex + 1) + " / " + imageIds.length + "    "
                + imageNames[selectedIndex] + "    " + ZOOM_LEVELS[zoomIndex] + "x"
                + "\nAF/MF: zoom in    CUSTOM 2: zoom out    LEFT/RIGHT: previous/next"
                + "\nZoom anchor: " + anchor + "    Source: " + source
                + "    PLAY or DELETE: return");
    }

    private void recycleCurrentImage() {
        imageView.setImageDrawable(null);
        if (currentBitmap != null) {
            if (!currentBitmap.isRecycled()) currentBitmap.recycle();
            currentBitmap = null;
        }
        if (currentDecoder != null) {
            try { currentDecoder.recycle(); } catch (Throwable ignored) {}
            currentDecoder = null;
        }
        sourceWidth = 0;
        sourceHeight = 0;
    }

    private static float clamp01(float value) {
        if (value < 0.0f) return 0.0f;
        if (value > 1.0f) return 1.0f;
        return value;
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static int scan(KeyEvent event) {
        int value = event.getScanCode();
        return value == 0 ? event.getKeyCode() : value;
    }

    private boolean isKey(KeyEvent event, int scalarCode, int androidCode) {
        return event.getScanCode() == scalarCode || event.getKeyCode() == scalarCode
                || (androidCode >= 0 && event.getKeyCode() == androidCode);
    }

    private boolean isAfMf(KeyEvent event) {
        return isKey(event, ScalarInput.ISV_KEY_AFMF, -1)
                || isKey(event, ScalarInput.ISV_KEY_AEL_AFMF, -1);
    }

    private void returnToLiveView() {
        finish();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && (isAfMf(event)
                || isKey(event, ScalarInput.ISV_KEY_CUSTOM2, -1)
                || isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1)
                || isKey(event, ScalarInput.ISV_KEY_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY)
                || event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || isKey(event, ScalarInput.ISV_KEY_MENU, KeyEvent.KEYCODE_MENU)
                || isKey(event, ScalarInput.ISV_KEY_LEFT, KeyEvent.KEYCODE_DPAD_LEFT)
                || isKey(event, ScalarInput.ISV_KEY_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT)
                || event.getKeyCode() == KeyEvent.KEYCODE_BACK)) {
            return onKeyDown(event.getKeyCode(), event);
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isAfMf(event)) {
            if (event.getRepeatCount() == 0) zoomIn();
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_CUSTOM2, -1)) {
            if (event.getRepeatCount() == 0) zoomOut();
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1)
                || isKey(event, ScalarInput.ISV_KEY_PLAY, -1)
                || isKey(event, ScalarInput.ISV_KEY_MENU, KeyEvent.KEYCODE_MENU)
                || keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.getRepeatCount() == 0) returnToLiveView();
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_LEFT, KeyEvent.KEYCODE_DPAD_LEFT)) {
            if (event.getRepeatCount() == 0 && selectedIndex + 1 < imageIds.length) {
                selectedIndex++;
                showSelectedImage();
            }
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (event.getRepeatCount() == 0 && selectedIndex > 0) {
                selectedIndex--;
                showSelectedImage();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putInt("selected_index", selectedIndex);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onDestroy() {
        recycleCurrentImage();
        if (imagesCursor != null) {
            try { imagesCursor.close(); } catch (Throwable ignored) {}
            imagesCursor = null;
        }
        super.onDestroy();
    }
}
