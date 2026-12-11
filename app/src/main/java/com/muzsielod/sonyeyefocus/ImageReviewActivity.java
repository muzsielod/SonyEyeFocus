package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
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

import java.util.ArrayList;

public final class ImageReviewActivity extends Activity {
    private Uri imagesUri;
    private Cursor imagesCursor;
    private long[] imageIds = new long[0];
    private String[] imageNames = new String[0];
    private int selectedIndex;
    private ImageView imageView;
    private TextView infoView;
    private Bitmap currentBitmap;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        buildUi();
        loadImageIndex();
        if (state != null) {
            int restored = state.getInt("selected_index", 0);
            if (restored >= 0 && restored < imageIds.length) selectedIndex = restored;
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
        if (imageIds.length == 0) {
            imageView.setImageDrawable(null);
            infoView.setText("No photos found on the memory card.\nPLAY or DELETE: return to live view");
            return;
        }

        if (currentBitmap != null) {
            imageView.setImageDrawable(null);
            currentBitmap.recycle();
            currentBitmap = null;
        }

        try {
            byte[] data = AvindexStore.Images.Media.getScreennail(
                    getContentResolver(), imagesUri, imageIds[selectedIndex]);
            if (data == null || data.length == 0) {
                throw new IllegalStateException("No JPEG preview available for this photo");
            }

            Bitmap decoded = BitmapFactory.decodeByteArray(data, 0, data.length);
            if (decoded == null) throw new IllegalStateException("Could not decode photo preview");

            int orientation = 1;
            AvindexContentInfo meta = null;
            try {
                meta = AvindexStore.Images.Media.getImageInfo(
                        getContentResolver(), imagesUri, imageIds[selectedIndex]);
                if (meta != null) {
                    orientation = meta.getAttributeInt(AvindexContentInfo.TAG_ORIENTATION, 1);
                }
            } catch (Throwable ignored) {
            } finally {
                if (meta != null) {
                    try { meta.recycle(); } catch (Throwable ignored) {}
                }
            }

            currentBitmap = orient(decoded, orientation);
            imageView.setImageBitmap(currentBitmap);
            imageView.setVisibility(ImageView.VISIBLE);
            infoView.setText((selectedIndex + 1) + " / " + imageIds.length + "    "
                    + imageNames[selectedIndex]
                    + "\nLEFT/RIGHT: previous/next    PLAY or DELETE: return to EyeFocus");
        } catch (Throwable error) {
            imageView.setImageDrawable(null);
            infoView.setText(imageNames[selectedIndex] + "\nPreview unavailable: "
                    + error.getClass().getSimpleName()
                    + "\nLEFT/RIGHT: previous/next    PLAY or DELETE: return");
            AppLog.write(this, "Image review failed for id=" + imageIds[selectedIndex] + ": " + error);
        }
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

    private static int scan(KeyEvent event) {
        int value = event.getScanCode();
        return value == 0 ? event.getKeyCode() : value;
    }

    private void returnToLiveView() {
        finish();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        int code = scan(event);
        if (code == ScalarInput.ISV_KEY_DELETE || code == ScalarInput.ISV_KEY_SK2
                || code == ScalarInput.ISV_KEY_PLAY || code == ScalarInput.ISV_KEY_MENU
                || keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.getRepeatCount() == 0) returnToLiveView();
            return true;
        }
        if (code == ScalarInput.ISV_KEY_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (event.getRepeatCount() == 0 && selectedIndex + 1 < imageIds.length) {
                selectedIndex++;
                showSelectedImage();
            }
            return true;
        }
        if (code == ScalarInput.ISV_KEY_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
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
        if (imagesCursor != null) {
            try { imagesCursor.close(); } catch (Throwable ignored) {}
            imagesCursor = null;
        }
        if (currentBitmap != null) {
            currentBitmap.recycle();
            currentBitmap = null;
        }
        super.onDestroy();
    }
}
