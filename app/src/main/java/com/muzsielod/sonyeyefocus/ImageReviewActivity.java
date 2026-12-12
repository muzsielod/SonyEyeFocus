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
import android.os.SystemClock;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ImageReviewActivity extends Activity {
    private static final int[] ZOOM_LEVELS = new int[] { 1, 2, 4, 8 };
    private static final int MAX_FACE_PREVIEW_SIDE = 512;
    private static final int MAX_FACES = 5;

    private Uri imagesUri;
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
    private final ExecutorService imageWorker = Executors.newSingleThreadExecutor();
    private volatile int imageGeneration;
    private volatile int frameRequest;
    private boolean destroyed;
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
    private boolean subjectAnchorReady;
    private boolean pendingEyeZoom;

    private static final class ImageAnchor {
        final float x;
        final float y;
        final String description;

        ImageAnchor(float x, float y, String description) {
            this.x = x;
            this.y = y;
            this.description = description;
        }
    }

    private static final class LoadedImage {
        BitmapRegionDecoder decoder;
        int width;
        int height;
        int orientation;
        boolean screenNailFallback;
        ImageAnchor anchor;
        Throwable error;
    }

    private static final class ImageIndex {
        long[] ids;
        String[] names;
        Throwable error;
    }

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
        int restoredIndex = 0;
        if (state != null) {
            restoredIndex = state.getInt("selected_index", 0);
        }
        loadImageIndex(restoredIndex);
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

    private void loadImageIndex(final int restoredIndex) {
        imagesUri = AvindexStore.Images.Media.EXTERNAL_CONTENT_URI;
        final Uri uri = imagesUri;
        infoView.setText("Finding recent photos...\nPLAY or DELETE: return to live view");
        imageWorker.execute(new Runnable() {
            public void run() {
                long startedAt = SystemClock.uptimeMillis();
                ImageIndex index = new ImageIndex();
                Cursor cursor = null;
                try {
                    cursor = getContentResolver().query(uri,
                            new String[] { BaseColumns._ID, AvindexStore.Images.Media.DATA },
                            null, null, AvindexStore.Images.Media.CONTENT_CREATED_UTC_DATE_TIME + " DESC");
                    if (cursor == null) throw new IllegalStateException("Avindex returned no cursor");

                    ArrayList<Long> ids = new ArrayList<Long>();
                    ArrayList<String> names = new ArrayList<String>();
                    int idColumn = cursor.getColumnIndex(BaseColumns._ID);
                    int dataColumn = cursor.getColumnIndex(AvindexStore.Images.Media.DATA);
                    while (cursor.moveToNext()) {
                        if (idColumn < 0) continue;
                        ids.add(Long.valueOf(cursor.getLong(idColumn)));
                        String path = dataColumn >= 0 ? cursor.getString(dataColumn) : null;
                        if (path == null) {
                            names.add("Photo " + ids.size());
                        } else {
                            int slash = path.lastIndexOf('/');
                            names.add(slash >= 0 ? path.substring(slash + 1) : path);
                        }
                        if (ids.size() >= 80) break;
                    }

                    index.ids = new long[ids.size()];
                    index.names = new String[names.size()];
                    for (int i = 0; i < ids.size(); i++) {
                        index.ids[i] = ids.get(i).longValue();
                        index.names[i] = names.get(i);
                    }
                } catch (Throwable error) {
                    index.error = error;
                    AppLog.write(ImageReviewActivity.this, "Image review index failed: " + error);
                } finally {
                    if (cursor != null) {
                        try { cursor.close(); } catch (Throwable ignored) {}
                    }
                }

                final ImageIndex result = index;
                final long elapsed = SystemClock.uptimeMillis() - startedAt;
                handler.post(new Runnable() {
                    public void run() {
                        if (destroyed) return;
                        if (result.error != null) {
                            infoView.setText("Photo review is unavailable.\n"
                                    + result.error.getClass().getSimpleName()
                                    + "\nPLAY or DELETE: return to live view");
                            AppLog.write(ImageReviewActivity.this,
                                    "Photo review index failed elapsedMs=" + elapsed);
                            return;
                        }
                        imageIds = result.ids;
                        imageNames = result.names;
                        selectedIndex = restoredIndex >= 0 && restoredIndex < imageIds.length
                                ? restoredIndex : 0;
                        AppLog.write(ImageReviewActivity.this, "Photo review index loaded count="
                                + imageIds.length + " elapsedMs=" + elapsed);
                        showSelectedImage();
                    }
                });
            }
        });
    }

    private void showSelectedImage() {
        recycleCurrentImage();
        final int generation = ++imageGeneration;
        frameRequest++;
        zoomIndex = 0;
        anchorX = 0.5f;
        anchorY = 0.5f;
        subjectAnchorX = 0.5f;
        subjectAnchorY = 0.5f;
        anchorDescription = "image centre";
        subjectAnchorReady = false;
        pendingEyeZoom = false;

        if (imageIds.length == 0) {
            imageView.setImageDrawable(null);
            infoView.setText("No photos found on the memory card.\nPLAY or DELETE: return to live view");
            return;
        }

        final long imageId = imageIds[selectedIndex];
        final boolean useCapturedAnchor = capturedEyeAnchorAvailable && selectedIndex == 0;
        final float capturedX = capturedEyeX;
        final float capturedY = capturedEyeY;
        infoView.setText("Loading " + imageNames[selectedIndex]
                + "\nPLAY or DELETE: return to live view");
        imageWorker.execute(new Runnable() {
            public void run() {
                final LoadedImage loaded = loadImage(imageId, useCapturedAnchor, capturedX, capturedY);
                handler.post(new Runnable() {
                    public void run() {
                        if (destroyed || generation != imageGeneration) {
                            recycleLoadedImage(loaded);
                            return;
                        }
                        if (loaded.error != null) {
                            imageView.setImageDrawable(null);
                            infoView.setText(imageNames[selectedIndex] + "\nPreview unavailable: "
                                    + loaded.error.getClass().getSimpleName()
                                    + "\nLEFT/RIGHT or dial: previous/next    PLAY or DELETE: return");
                            AppLog.write(ImageReviewActivity.this,
                                    "Image review failed for id=" + imageId + ": " + loaded.error);
                            return;
                        }

                        currentDecoder = loaded.decoder;
                        sourceWidth = loaded.width;
                        sourceHeight = loaded.height;
                        imageOrientation = loaded.orientation;
                        screenNailFallback = loaded.screenNailFallback;
                        anchorX = loaded.anchor.x;
                        anchorY = loaded.anchor.y;
                        subjectAnchorX = anchorX;
                        subjectAnchorY = anchorY;
                        anchorDescription = loaded.anchor.description;
                        subjectAnchorReady = useCapturedAnchor;
                        if (pendingEyeZoom && subjectAnchorReady) {
                            pendingEyeZoom = false;
                            anchorX = subjectAnchorX;
                            anchorY = subjectAnchorY;
                            zoomIndex = ZOOM_LEVELS.length - 1;
                        }
                        updateInfo();
                        imageView.post(new Runnable() {
                            public void run() {
                                if (!destroyed && generation == imageGeneration
                                        && currentDecoder == loaded.decoder) {
                                    renderCurrentFrame();
                                    if (!useCapturedAnchor && generation == imageGeneration
                                            && currentDecoder == loaded.decoder) {
                                        detectImageAnchorInBackground(imageId, generation,
                                                loaded.decoder, loaded.width, loaded.height,
                                                loaded.orientation);
                                    }
                                }
                            }
                        });
                    }
                });
            }
        });
    }

    private LoadedImage loadImage(long imageId, boolean useCapturedAnchor,
                                  float capturedX, float capturedY) {
        long startedAt = SystemClock.uptimeMillis();
        LoadedImage loaded = new LoadedImage();
        BitmapRegionDecoder decoder = null;
        try {
            long orientationStartedAt = SystemClock.uptimeMillis();
            loaded.orientation = readOrientation(imageId);
            long orientationElapsed = SystemClock.uptimeMillis() - orientationStartedAt;

            long decoderStartedAt = SystemClock.uptimeMillis();
            decoder = openFullResolutionDecoder(imageId);
            if (decoder == null) {
                byte[] thumbnail = AvindexStore.Images.Media.getScreennail(
                        getContentResolver(), imagesUri, imageId);
                if (thumbnail == null || thumbnail.length == 0) {
                    throw new IllegalStateException("No JPEG or screen-nail preview available");
                }
                decoder = BitmapRegionDecoder.newInstance(
                        new ByteArrayInputStream(thumbnail), false);
                loaded.screenNailFallback = true;
            }
            if (decoder == null) throw new IllegalStateException("Could not open photo decoder");
            loaded.width = decoder.getWidth();
            loaded.height = decoder.getHeight();
            if (loaded.width < 1 || loaded.height < 1) {
                throw new IllegalStateException("Invalid image dimensions");
            }
            long decoderElapsed = SystemClock.uptimeMillis() - decoderStartedAt;

            loaded.anchor = useCapturedAnchor
                    ? new ImageAnchor(capturedX, capturedY, "tracked EyeFocus eye")
                    : new ImageAnchor(0.5f, 0.5f, "image centre");
            loaded.decoder = decoder;
            if (useCapturedAnchor) {
                AppLog.write(this, "Photo review anchor: captured EyeFocus eye "
                        + capturedX + "," + capturedY);
            }
            AppLog.write(this, "Photo review load id=" + imageId
                    + " dimensions=" + loaded.width + "x" + loaded.height
                    + " orientationMs=" + orientationElapsed
                    + " decoderMs=" + decoderElapsed
                    + " totalMs=" + (SystemClock.uptimeMillis() - startedAt));
        } catch (Throwable error) {
            if (decoder != null) {
                try { decoder.recycle(); } catch (Throwable ignored) {}
            }
            loaded.error = error;
            AppLog.write(this, "Photo review load failed id=" + imageId
                    + " elapsedMs=" + (SystemClock.uptimeMillis() - startedAt)
                    + " error=" + error);
        }
        return loaded;
    }

    private void detectImageAnchorInBackground(final long imageId, final int generation,
                                               final BitmapRegionDecoder decoder,
                                               final int width, final int height,
                                               final int orientation) {
        imageWorker.execute(new Runnable() {
            public void run() {
                if (destroyed || generation != imageGeneration
                        || decoder != currentDecoder) return;
                long startedAt = SystemClock.uptimeMillis();
                final ImageAnchor anchor = detectImageAnchor(
                        decoder, width, height, orientation);
                final long elapsed = SystemClock.uptimeMillis() - startedAt;
                handler.post(new Runnable() {
                    public void run() {
                        if (destroyed || generation != imageGeneration
                                || decoder != currentDecoder) return;
                        subjectAnchorX = anchor.x;
                        subjectAnchorY = anchor.y;
                        anchorDescription = anchor.description;
                        subjectAnchorReady = true;
                        AppLog.write(ImageReviewActivity.this,
                                "Photo review anchor analysis id=" + imageId
                                        + " totalMs=" + elapsed);
                        if (pendingEyeZoom) {
                            pendingEyeZoom = false;
                            anchorX = subjectAnchorX;
                            anchorY = subjectAnchorY;
                            zoomIndex = ZOOM_LEVELS.length - 1;
                            renderCurrentFrame();
                        } else {
                            updateInfo();
                        }
                    }
                });
            }
        });
    }

    private void recycleLoadedImage(LoadedImage loaded) {
        if (loaded != null && loaded.decoder != null) {
            try { loaded.decoder.recycle(); } catch (Throwable ignored) {}
            loaded.decoder = null;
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

    private ImageAnchor detectImageAnchor(BitmapRegionDecoder decoder, int width, int height,
                                          int orientation) {
        ImageAnchor centre = new ImageAnchor(0.5f, 0.5f, "image centre");
        Bitmap rawThumbnail = null;
        Bitmap detectorBitmap = null;
        try {
            int sample = 1;
            while (width / sample > MAX_FACE_PREVIEW_SIDE
                    || height / sample > MAX_FACE_PREVIEW_SIDE) {
                sample *= 2;
            }

            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            long thumbnailStartedAt = SystemClock.uptimeMillis();
            rawThumbnail = decoder.decodeRegion(
                    new Rect(0, 0, width, height), options);
            if (rawThumbnail == null) {
                AppLog.write(this, "Photo review face detection skipped: thumbnail decode returned null");
                return centre;
            }

            // FaceDetector expects an upright RGB_565 bitmap. Convert EXIF-oriented
            // points back to the decoder's raw coordinates after detection.
            detectorBitmap = orient(rawThumbnail, orientation);
            rawThumbnail = null;
            long thumbnailElapsed = SystemClock.uptimeMillis() - thumbnailStartedAt;
            if (detectorBitmap == null) return centre;

            if (detectorBitmap.getConfig() != Bitmap.Config.RGB_565) {
                Bitmap converted = detectorBitmap.copy(Bitmap.Config.RGB_565, false);
                detectorBitmap.recycle();
                detectorBitmap = converted;
            }
            if (detectorBitmap == null || detectorBitmap.getWidth() < 2
                    || detectorBitmap.getHeight() < 2) return centre;

            if ((detectorBitmap.getWidth() & 1) != 0) {
                Bitmap evenWidth = Bitmap.createBitmap(detectorBitmap, 0, 0,
                        detectorBitmap.getWidth() - 1, detectorBitmap.getHeight());
                detectorBitmap.recycle();
                detectorBitmap = evenWidth;
            }

            FaceDetector detector = new FaceDetector(
                    detectorBitmap.getWidth(), detectorBitmap.getHeight(), MAX_FACES);
            FaceDetector.Face[] faces = new FaceDetector.Face[MAX_FACES];
            long faceDetectorStartedAt = SystemClock.uptimeMillis();
            int faceCount = detector.findFaces(detectorBitmap, faces);
            long faceDetectorElapsed = SystemClock.uptimeMillis() - faceDetectorStartedAt;
            AppLog.write(this, "Photo review anchor processing thumbnailMs=" + thumbnailElapsed
                    + " faceDetectorMs=" + faceDetectorElapsed + " faces=" + faceCount);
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
                AppLog.write(this, "Photo review human face detection: no target; using centre");
                return centre;
            }

            PointF eyeMidpoint = new PointF();
            bestFace.getMidPoint(eyeMidpoint);
            float eyeDistance = bestFace.eyesDistance();
            float displayX = eyeMidpoint.x;
            float displayY = eyeMidpoint.y;
            String detectedAnchorDescription;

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
                detectedAnchorDescription = "detected eye";
            } else {
                // FaceDetector still supplies a face landmark at the eye-line midpoint,
                // even when it cannot estimate inter-eye distance.
                detectedAnchorDescription = "detected face";
            }

            float uprightX = clamp01(displayX / detectorBitmap.getWidth());
            float uprightY = clamp01(displayY / detectorBitmap.getHeight());
            ImageAnchor anchor = anchorFromUprightImage(
                    uprightX, uprightY, orientation, detectedAnchorDescription);
            AppLog.write(this, "Photo review anchor: " + detectedAnchorDescription
                    + " raw=" + anchor.x + "," + anchor.y
                    + " confidence=" + bestFace.confidence()
                    + " eyesDistance=" + eyeDistance);
            return anchor;
        } catch (Throwable error) {
            AppLog.write(this, "Photo review face detection failed; using centre: " + error);
            return centre;
        } finally {
            if (rawThumbnail != null && !rawThumbnail.isRecycled()) rawThumbnail.recycle();
            if (detectorBitmap != null && !detectorBitmap.isRecycled()) detectorBitmap.recycle();
        }
    }

    private static ImageAnchor anchorFromUprightImage(float uprightX, float uprightY,
                                                       int orientation, String description) {
        float anchorX;
        float anchorY;
        if (orientation == 3) {
            anchorX = 1.0f - uprightX;
            anchorY = 1.0f - uprightY;
        } else if (orientation == 6) {
            anchorX = uprightY;
            anchorY = 1.0f - uprightX;
        } else if (orientation == 8) {
            anchorX = 1.0f - uprightY;
            anchorY = uprightX;
        } else {
            anchorX = uprightX;
            anchorY = uprightY;
        }
        return new ImageAnchor(clamp01(anchorX), clamp01(anchorY), description);
    }

    private static float distanceSquared(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2;
        float dy = y1 - y2;
        return dx * dx + dy * dy;
    }

    private void renderCurrentFrame() {
        if (currentDecoder == null || imageView == null) return;
        final int viewWidth = imageView.getWidth();
        final int viewHeight = imageView.getHeight();
        if (viewWidth < 2 || viewHeight < 2) return;

        final int generation = imageGeneration;
        final int request = ++frameRequest;
        final int factor = ZOOM_LEVELS[zoomIndex];
        final BitmapRegionDecoder decoder = currentDecoder;
        final int orientation = imageOrientation;
        final int selected = selectedIndex;
        final Rect crop = makeCropRect(factor, viewWidth, viewHeight);
        imageWorker.execute(new Runnable() {
            public void run() {
                if (destroyed || generation != imageGeneration
                        || request != frameRequest || decoder != currentDecoder) return;
                long startedAt = SystemClock.uptimeMillis();
                long decodeStartedAt = startedAt;
                Bitmap decoded = null;
                Bitmap rendered = null;
                Throwable failure = null;
                try {
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = chooseSampleSize(
                            crop.width(), crop.height(), viewWidth, viewHeight);
                    options.inPreferredConfig = Bitmap.Config.RGB_565;
                    decoded = decoder.decodeRegion(crop, options);
                    if (decoded == null) {
                        throw new IllegalStateException("Image region could not be decoded");
                    }
                    long decodeElapsed = SystemClock.uptimeMillis() - decodeStartedAt;
                    long orientationStartedAt = SystemClock.uptimeMillis();
                    rendered = orient(decoded, orientation);
                    decoded = null;
                    AppLog.write(ImageReviewActivity.this, "Photo review frame factor=" + factor
                            + "x crop=" + crop.width() + "x" + crop.height()
                            + " decodeMs=" + decodeElapsed
                            + " orientMs=" + (SystemClock.uptimeMillis() - orientationStartedAt)
                            + " totalMs=" + (SystemClock.uptimeMillis() - startedAt));
                } catch (Throwable error) {
                    if (decoded != null && !decoded.isRecycled()) decoded.recycle();
                    failure = error;
                    AppLog.write(ImageReviewActivity.this, "Photo review frame failed factor="
                            + factor + "x elapsedMs="
                            + (SystemClock.uptimeMillis() - startedAt) + " error=" + error);
                }

                final Bitmap result = rendered;
                final Throwable renderError = failure;
                handler.post(new Runnable() {
                    public void run() {
                        if (destroyed || generation != imageGeneration
                                || request != frameRequest || decoder != currentDecoder) {
                            if (result != null && !result.isRecycled()) result.recycle();
                            return;
                        }
                        if (renderError != null) {
                            AppLog.write(ImageReviewActivity.this,
                                    "Photo zoom decode failed at " + factor + "x: " + renderError);
                            if (factor > 1) {
                                zoomIndex = 0;
                                renderCurrentFrame();
                            } else {
                                infoView.setText(imageNames[selected] + "\nImage decode failed: "
                                        + renderError.getClass().getSimpleName());
                            }
                            return;
                        }

                        Bitmap previous = currentBitmap;
                        currentBitmap = result;
                        imageView.setImageBitmap(result);
                        if (previous != null && previous != result && !previous.isRecycled()) {
                            previous.recycle();
                        }
                        updateInfo();
                    }
                });
            }
        });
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
        if (currentDecoder == null) {
            pendingEyeZoom = true;
            return;
        }
        if (!subjectAnchorReady) {
            pendingEyeZoom = true;
            infoView.setText(imageNames[selectedIndex] + "\nLocating the subject for 8x...");
            return;
        }
        pendingEyeZoom = false;
        anchorX = subjectAnchorX;
        anchorY = subjectAnchorY;
        zoomIndex = ZOOM_LEVELS.length - 1;
        renderCurrentFrame();
    }

    private void showFullImage() {
        pendingEyeZoom = false;
        if (currentDecoder == null) return;
        zoomIndex = 0;
        renderCurrentFrame();
    }

    private void zoomOut() {
        if (currentDecoder == null || zoomIndex <= 0) {
            pendingEyeZoom = false;
            return;
        }
        pendingEyeZoom = false;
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
            final BitmapRegionDecoder decoder = currentDecoder;
            try {
                imageWorker.execute(new Runnable() {
                    public void run() {
                        try { decoder.recycle(); } catch (Throwable ignored) {}
                    }
                });
            } catch (RuntimeException error) {
                try { decoder.recycle(); } catch (Throwable ignored) {}
                AppLog.write(this, "Photo review decoder cleanup failed: " + error);
            }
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
        destroyed = true;
        imageGeneration++;
        frameRequest++;
        handler.removeCallbacks(playbackKeyMonitor);
        recycleCurrentImage();
        imageWorker.shutdown();
        super.onDestroy();
    }
}
