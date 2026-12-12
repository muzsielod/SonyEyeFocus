package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.media.FaceDetector;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.provider.BaseColumns;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.graphics.Color;

import com.sony.scalar.media.AvindexContentInfo;
import com.sony.scalar.provider.AvindexStore;
import com.sony.scalar.sysutil.KeyStatus;
import com.sony.scalar.sysutil.ScalarInput;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;

public final class ImageReviewActivity extends Activity {
    private static final int[] ZOOM_LEVELS = new int[] { 1, 2, 4, 8 };
    private static final int MAX_FACE_PREVIEW_SIDE = 512;
    private static final int MAX_FACES = 5;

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
    private int zoomIndex = 0;
    private boolean screenNailFallback;

    private final Handler handler = new Handler();
    private boolean resumed;
    private boolean polledPlayPressed;

    private final Runnable playbackKeyMonitor = new Runnable() {
        public void run() {
            if (!resumed || isFinishing()) return;
            boolean pressed = isScalarKeyPressed(ScalarInput.ISV_KEY_PLAY)
                    || isScalarKeyPressed(ScalarInput.ISV_KEY_IR_PLAY)
                    || isScalarKeyPressed(ScalarInput.ISV_KEY_PREVIEW);
            if (pressed && !polledPlayPressed) returnToLiveView();
            polledPlayPressed = pressed;
            handler.postDelayed(this, 80L);
        }
    };

    // A real EyeFocus tracking point is preferred for the most recent EyeFocus
    // capture. Other pictures get their own lightweight face/eye detection pass.
    private boolean capturedEyeAnchorAvailable;
    private float capturedEyeX = 0.5f;
    private float capturedEyeY = 0.5f;

    // Anchor coordinates are always stored in the JPEG decoder's raw orientation.
    private float anchorX = 0.5f;
    private float anchorY = 0.5f;
    private float subjectAnchorX = 0.5f;
    private float subjectAnchorY = 0.5f;
    private String anchorDescription = "image centre";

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
        anchorX = 0.5f;
        anchorY = 0.5f;
        subjectAnchorX = 0.5f;
        subjectAnchorY = 0.5f;
        anchorDescription = "image centre";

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

            detectImageAnchor();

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
                    + "\nLEFT/RIGHT or dial: previous/next    PLAY or DELETE: return");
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

    private void detectImageAnchor() {
        if (capturedEyeAnchorAvailable && selectedIndex == 0) {
            anchorX = capturedEyeX;
            anchorY = capturedEyeY;
            subjectAnchorX = anchorX;
            subjectAnchorY = anchorY;
            anchorDescription = "tracked EyeFocus eye";
            AppLog.write(this, "Photo review anchor: captured EyeFocus eye "
                    + anchorX + "," + anchorY);
            return;
        }

        Bitmap rawThumbnail = null;
        Bitmap detectorBitmap = null;
        try {
            int sample = 1;
            while (sourceWidth / sample > MAX_FACE_PREVIEW_SIDE
                    || sourceHeight / sample > MAX_FACE_PREVIEW_SIDE) {
                sample *= 2;
            }

            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            rawThumbnail = currentDecoder.decodeRegion(
                    new Rect(0, 0, sourceWidth, sourceHeight), options);
            if (rawThumbnail == null) {
                AppLog.write(this, "Photo review face detection skipped: thumbnail decode returned null");
                return;
            }

            // FaceDetector expects an upright RGB_565 bitmap. Convert EXIF-oriented
            // points back to the decoder's raw coordinates after detection.
            detectorBitmap = orient(rawThumbnail, imageOrientation);
            rawThumbnail = null;
            if (detectorBitmap == null) return;

            if (detectorBitmap.getConfig() != Bitmap.Config.RGB_565) {
                Bitmap converted = detectorBitmap.copy(Bitmap.Config.RGB_565, false);
                detectorBitmap.recycle();
                detectorBitmap = converted;
            }
            if (detectorBitmap == null || detectorBitmap.getWidth() < 2
                    || detectorBitmap.getHeight() < 2) return;

            if ((detectorBitmap.getWidth() & 1) != 0) {
                Bitmap evenWidth = Bitmap.createBitmap(detectorBitmap, 0, 0,
                        detectorBitmap.getWidth() - 1, detectorBitmap.getHeight());
                detectorBitmap.recycle();
                detectorBitmap = evenWidth;
            }

            FaceDetector detector = new FaceDetector(
                    detectorBitmap.getWidth(), detectorBitmap.getHeight(), MAX_FACES);
            FaceDetector.Face[] faces = new FaceDetector.Face[MAX_FACES];
            int faceCount = detector.findFaces(detectorBitmap, faces);
            FaceDetector.Face bestFace = null;
            float bestFaceScore = -1.0f;

            for (int i = 0; i < faceCount; i++) {
                FaceDetector.Face face = faces[i];
                if (face == null || face.confidence() < 0.30f) continue;
                float eyeDistance = face.eyesDistance();
                float score = Math.max(1.0f, eyeDistance) * (0.5f + face.confidence());
                if (score > bestFaceScore) {
                    bestFace = face;
                    bestFaceScore = score;
                }
            }

            if (bestFace == null) {
                anchorDescription = "image centre";
                AppLog.write(this, "Photo review human face detection: no target; using centre");
                return;
            }

            PointF eyeMidpoint = new PointF();
            bestFace.getMidPoint(eyeMidpoint);
            float eyeDistance = bestFace.eyesDistance();
            float displayX = eyeMidpoint.x;
            float displayY = eyeMidpoint.y;

            if (eyeDistance > 2.0f) {
                float angle = bestFace.pose(FaceDetector.Face.EULER_Z);
                if (Float.isNaN(angle) || Float.isInfinite(angle)) angle = 0.0f;
                double radians = angle * Math.PI / 180.0;
                float halfDx = (float) (Math.cos(radians) * eyeDistance * 0.5);
                float halfDy = (float) (Math.sin(radians) * eyeDistance * 0.5);
                float eyeAX = eyeMidpoint.x - halfDx;
                float eyeAY = eyeMidpoint.y - halfDy;
                float eyeBX = eyeMidpoint.x + halfDx;
                float eyeBY = eyeMidpoint.y + halfDy;

                int selection = EyeFocusSettings.eyeSelection(this);
                if (selection == EyeFocusSettings.EYE_LEFT) {
                    // Subject-left is the right-hand eye in a normal, unmirrored photo.
                    displayX = eyeBX;
                    displayY = eyeBY;
                } else if (selection == EyeFocusSettings.EYE_RIGHT) {
                    displayX = eyeAX;
                    displayY = eyeAY;
                } else {
                    float centreX = detectorBitmap.getWidth() * 0.5f;
                    float centreY = detectorBitmap.getHeight() * 0.5f;
                    float distanceA = distanceSquared(eyeAX, eyeAY, centreX, centreY);
                    float distanceB = distanceSquared(eyeBX, eyeBY, centreX, centreY);
                    if (distanceB < distanceA) {
                        displayX = eyeBX;
                        displayY = eyeBY;
                    } else {
                        displayX = eyeAX;
                        displayY = eyeAY;
                    }
                }
                anchorDescription = "detected eye";
            } else {
                // FaceDetector still supplies a face landmark at the eye-line midpoint,
                // even when it cannot estimate inter-eye distance.
                anchorDescription = "detected face";
            }

            float uprightX = clamp01(displayX / detectorBitmap.getWidth());
            float uprightY = clamp01(displayY / detectorBitmap.getHeight());
            setAnchorFromUprightImage(uprightX, uprightY);
            subjectAnchorX = anchorX;
            subjectAnchorY = anchorY;
            AppLog.write(this, "Photo review anchor: " + anchorDescription
                    + " raw=" + anchorX + "," + anchorY
                    + " confidence=" + bestFace.confidence()
                    + " eyesDistance=" + eyeDistance);
        } catch (Throwable error) {
            anchorX = 0.5f;
            anchorY = 0.5f;
            subjectAnchorX = 0.5f;
            subjectAnchorY = 0.5f;
            anchorDescription = "image centre";
            AppLog.write(this, "Photo review face detection failed; using centre: " + error);
        } finally {
            if (rawThumbnail != null && !rawThumbnail.isRecycled()) rawThumbnail.recycle();
            if (detectorBitmap != null && !detectorBitmap.isRecycled()) detectorBitmap.recycle();
        }
    }

    private void setAnchorFromUprightImage(float uprightX, float uprightY) {
        if (imageOrientation == 3) {
            anchorX = 1.0f - uprightX;
            anchorY = 1.0f - uprightY;
        } else if (imageOrientation == 6) {
            anchorX = uprightY;
            anchorY = 1.0f - uprightX;
        } else if (imageOrientation == 8) {
            anchorX = 1.0f - uprightY;
            anchorY = uprightX;
        } else {
            anchorX = uprightX;
            anchorY = uprightY;
        }
        anchorX = clamp01(anchorX);
        anchorY = clamp01(anchorY);
    }

    private static float distanceSquared(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2;
        float dy = y1 - y2;
        return dx * dx + dy * dy;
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

        float centreX = anchorX * sourceWidth;
        float centreY = anchorY * sourceHeight;

        int width = Math.max(2, Math.min(sourceWidth, Math.round(cropWidth)));
        int height = Math.max(2, Math.min(sourceHeight, Math.round(cropHeight)));
        int left = Math.round(centreX - width * 0.5f);
        int top = Math.round(centreY - height * 0.5f);
        left = clamp(left, 0, sourceWidth - width);
        top = clamp(top, 0, sourceHeight - height);
        return new Rect(left, top, left + width, top + height);
    }

    private void panImage(int displayDx, int displayDy) {
        if (currentDecoder == null || zoomIndex <= 0) return;
        int viewWidth = imageView.getWidth();
        int viewHeight = imageView.getHeight();
        if (viewWidth < 2 || viewHeight < 2) return;

        Rect crop = makeCropRect(ZOOM_LEVELS[zoomIndex], viewWidth, viewHeight);
        float shiftX = displayDx * crop.width() * 0.30f;
        float shiftY = displayDy * crop.height() * 0.30f;
        float rawShiftX;
        float rawShiftY;

        if (imageOrientation == 3) {
            rawShiftX = -shiftX;
            rawShiftY = -shiftY;
        } else if (imageOrientation == 6) {
            rawShiftX = displayDy * crop.width() * 0.30f;
            rawShiftY = -displayDx * crop.height() * 0.30f;
        } else if (imageOrientation == 8) {
            rawShiftX = -displayDy * crop.width() * 0.30f;
            rawShiftY = displayDx * crop.height() * 0.30f;
        } else {
            rawShiftX = shiftX;
            rawShiftY = shiftY;
        }

        float halfWidth = crop.width() * 0.5f / sourceWidth;
        float halfHeight = crop.height() * 0.5f / sourceHeight;
        anchorX = clamp01Range(anchorX + rawShiftX / sourceWidth,
                halfWidth, 1.0f - halfWidth);
        anchorY = clamp01Range(anchorY + rawShiftY / sourceHeight,
                halfHeight, 1.0f - halfHeight);
        renderCurrentFrame();
    }

    private static float clamp01Range(float value, float minimum, float maximum) {
        if (maximum < minimum) return 0.5f;
        return Math.max(minimum, Math.min(maximum, value));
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

    private void zoomToEye() {
        if (currentDecoder == null) return;
        anchorX = subjectAnchorX;
        anchorY = subjectAnchorY;
        zoomIndex = ZOOM_LEVELS.length - 1;
        renderCurrentFrame();
    }

    private void showFullImage() {
        if (currentDecoder == null) return;
        zoomIndex = 0;
        renderCurrentFrame();
    }

    private void zoomOut() {
        if (currentDecoder == null || zoomIndex <= 0) return;
        zoomIndex--;
        renderCurrentFrame();
    }

    private void navigatePhoto(int direction) {
        if (imageIds.length == 0) return;
        int nextIndex = selectedIndex + direction;
        if (nextIndex < 0 || nextIndex >= imageIds.length) return;
        selectedIndex = nextIndex;
        showSelectedImage();
    }

    private void updateInfo() {
        if (infoView == null || imageIds.length == 0) return;
        String source = screenNailFallback ? "screen preview" : "full JPEG";
        infoView.setText((selectedIndex + 1) + " / " + imageIds.length + "    "
                + imageNames[selectedIndex] + "    " + ZOOM_LEVELS[zoomIndex] + "x"
                + "\nAF/MF: 8x eye/subject    CENTER: 1x    C2: zoom out one step"
                + "\nLEFT/RIGHT: previous/next at fit, pan when zoomed"
                + "    SCROLL WHEEL: previous/next photo"
                + "\nZoom target: " + anchorDescription + "    Source: " + source
                + "    PLAY or DELETE: return");
    }

    private void recycleCurrentImage() {
        if (imageView != null) imageView.setImageDrawable(null);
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

    private boolean isPlay(KeyEvent event) {
        return isKey(event, ScalarInput.ISV_KEY_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY)
                || isKey(event, ScalarInput.ISV_KEY_IR_PLAY, -1)
                || isKey(event, ScalarInput.ISV_KEY_PREVIEW, -1)
                || event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY
                || event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
    }

    private boolean isAfMf(KeyEvent event) {
        return isKey(event, ScalarInput.ISV_KEY_AFMF, -1)
                || isKey(event, ScalarInput.ISV_KEY_AEL_AFMF, -1);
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

    private void returnToLiveView() {
        handler.removeCallbacks(playbackKeyMonitor);
        finish();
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

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        polledPlayPressed = isScalarKeyPressed(ScalarInput.ISV_KEY_PLAY)
                || isScalarKeyPressed(ScalarInput.ISV_KEY_IR_PLAY)
                || isScalarKeyPressed(ScalarInput.ISV_KEY_PREVIEW);
        handler.removeCallbacks(playbackKeyMonitor);
        handler.postDelayed(playbackKeyMonitor, 80L);
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(playbackKeyMonitor);
        super.onPause();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && (isAfMf(event)
                || isKey(event, ScalarInput.ISV_KEY_CUSTOM2, -1)
                || isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1)
                || isPlay(event)
                || isKey(event, ScalarInput.ISV_KEY_MENU, KeyEvent.KEYCODE_MENU)
                || isKey(event, ScalarInput.ISV_KEY_LEFT, KeyEvent.KEYCODE_DPAD_LEFT)
                || isKey(event, ScalarInput.ISV_KEY_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT)
                || isKey(event, ScalarInput.ISV_KEY_UP, KeyEvent.KEYCODE_DPAD_UP)
                || isKey(event, ScalarInput.ISV_KEY_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
                || isKey(event, ScalarInput.ISV_KEY_ENTER, KeyEvent.KEYCODE_DPAD_CENTER)
                || event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                || isDialClockwise(event)
                || isDialCounterClockwise(event)
                || event.getKeyCode() == KeyEvent.KEYCODE_BACK)) {
            return onKeyDown(event.getKeyCode(), event);
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_SCROLL) {
            float vertical = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            float horizontal = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
            if (vertical != 0.0f) {
                navigatePhoto(vertical > 0.0f ? -1 : 1);
                return true;
            }
            if (horizontal != 0.0f) {
                navigatePhoto(horizontal > 0.0f ? -1 : 1);
                return true;
            }
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isAfMf(event)) {
            if (event.getRepeatCount() == 0) zoomToEye();
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_ENTER, KeyEvent.KEYCODE_DPAD_CENTER)
                || keyCode == KeyEvent.KEYCODE_ENTER) {
            if (event.getRepeatCount() == 0) showFullImage();
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_CUSTOM2, -1)) {
            if (event.getRepeatCount() == 0) zoomOut();
            return true;
        }
        if (isDialClockwise(event)) {
            if (event.getRepeatCount() == 0) navigatePhoto(1);
            return true;
        }
        if (isDialCounterClockwise(event)) {
            if (event.getRepeatCount() == 0) navigatePhoto(-1);
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1)
                || isPlay(event)
                || isKey(event, ScalarInput.ISV_KEY_MENU, KeyEvent.KEYCODE_MENU)
                || keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.getRepeatCount() == 0) returnToLiveView();
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_LEFT, KeyEvent.KEYCODE_DPAD_LEFT)) {
            if (event.getRepeatCount() == 0) {
                if (zoomIndex > 0) panImage(-1, 0);
                else navigatePhoto(1);
            }
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (event.getRepeatCount() == 0) {
                if (zoomIndex > 0) panImage(1, 0);
                else navigatePhoto(-1);
            }
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_UP, KeyEvent.KEYCODE_DPAD_UP)) {
            if (event.getRepeatCount() == 0 && zoomIndex > 0) panImage(0, -1);
            return zoomIndex > 0;
        }
        if (isKey(event, ScalarInput.ISV_KEY_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)) {
            if (event.getRepeatCount() == 0 && zoomIndex > 0) panImage(0, 1);
            return zoomIndex > 0;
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
