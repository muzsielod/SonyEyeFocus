package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.util.Pair;

import com.sony.scalar.hardware.CameraEx;
import com.sony.scalar.meta.FaceInfo;
import com.sony.scalar.sysutil.ScalarInput;

import java.util.ArrayList;
import java.util.List;

public final class LiveViewActivity extends Activity implements SurfaceHolder.Callback {
    private static final long EYE_LOSS_GRACE_MS = 6100L;
    private static final long SHARPNESS_SAMPLE_INTERVAL_MS = 180L;
    private static final float MIN_SHARPNESS_SCORE = 500.0f;

    private final Handler handler = new Handler();

    private SurfaceView previewView;
    private SurfaceHolder surfaceHolder;
    private TextView statusView;
    private EyeFocusOverlay eyeOverlay;

    private CameraEx cameraEx;
    private Camera normalCamera;
    private List magnificationLevels = new ArrayList();

    private boolean resumed;
    private boolean previewStarted;
    private boolean faceDetectionStarted;
    private boolean magnified;
    private boolean manualOverride;
    private boolean capturing;
    private boolean runtimeAutoEnabled;

    private int selectedMagnificationLevel;
    private int magnificationFactor = 100;
    private int magnificationChoice;
    private int eyeSelection;
    private int sensitivity;
    private int magnifierX;
    private int magnifierY;
    private int magnifierLimit;

    private int previewWidth = 0;
    private int previewHeight = 0;
    private int previewFormat = -1;
    private boolean previewUsesNv21;

    private Point leftEyePoint;
    private Point rightEyePoint;
    private volatile Point sharpnessEye;
    private volatile boolean sharpnessAvailable;
    private volatile boolean sharpnessGood;
    private volatile float sharpnessScore;
    private float sharpnessPeak;
    private int sharpFrames;
    private int softFrames;
    private int sharpnessAnchorX = Integer.MIN_VALUE;
    private int sharpnessAnchorY = Integer.MIN_VALUE;
    private long lastSharpnessSampleAt;
    private long lastSharpnessFrameAt;
    private long lastSharpnessUiAt;

    private long lastEyeSeenAt;
    private long lastMagnifierUpdateAt;
    private long lastEyeLogAt;
    private int lastEyeX = Integer.MIN_VALUE;
    private int lastEyeY = Integer.MIN_VALUE;

    private Point currentEye;
    private Point smoothedEye;

    private final Runnable lossMonitor = new Runnable() {
        public void run() {
            if (!resumed) return;
            long now = SystemClock.uptimeMillis();
            if (lastEyeSeenAt > 0 && now - lastEyeSeenAt > EYE_LOSS_GRACE_MS) {
                if (magnified && runtimeAutoEnabled && !manualOverride) {
                    stopMagnification("Eye lost for 6 seconds - full frame");
                }
                currentEye = null;
                leftEyePoint = null;
                rightEyePoint = null;
                smoothedEye = null;
                sharpnessEye = null;
                sharpnessGood = false;
                sharpnessAvailable = false;
                lastEyeSeenAt = 0;
                updateEyeOverlay();
            }
            if (sharpnessAvailable && lastSharpnessFrameAt > 0
                    && now - lastSharpnessFrameAt > 1400L) {
                sharpnessAvailable = false;
                sharpnessGood = false;
                updateEyeOverlay();
            }
            handler.postDelayed(this, 300L);
        }
    };

    private final CameraEx.PreviewMagnificationListener magnificationListener =
            new CameraEx.PreviewMagnificationListener() {
        public void onChanged(final boolean enabled, final int factor, final int level,
                             final Pair coords, final CameraEx source) {
            handler.post(new Runnable() {
                public void run() {
                    if (source != cameraEx) return;
                    magnified = enabled;
                    magnificationFactor = enabled ? factor : 100;
                    selectedMagnificationLevel = enabled ? level : 0;
                    if (coords != null) {
                        try {
                            magnifierX = ((Integer) coords.first).intValue();
                            magnifierY = ((Integer) coords.second).intValue();
                        } catch (Exception ignored) {}
                    }
                    updateMagnifierLimit();
                    updateEyeOverlay();
                    updateStatus(enabled ? "Magnified " + formatFactor(magnificationFactor)
                            + (manualOverride ? "  |  MANUAL POSITION" : "  |  EYE TRACKING")
                            : "Full frame - waiting for eye");
                }
            });
        }

        public void onInfoUpdated(boolean enabled, Pair coords, CameraEx source) {
            if (source != cameraEx) return;
            AppLog.write(LiveViewActivity.this, "Magnifier info update enabled=" + enabled
                    + " coords=" + coords);
        }
    };

    private final Camera.PreviewCallback sharpnessPreviewCallback = new Camera.PreviewCallback() {
        public void onPreviewFrame(byte[] data, Camera source) {
            if (!resumed || !previewStarted || !previewUsesNv21 || data == null
                    || previewWidth < 32 || previewHeight < 32) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastSharpnessSampleAt < SHARPNESS_SAMPLE_INTERVAL_MS) return;
            lastSharpnessSampleAt = now;

            Point eye = sharpnessEye;
            if (eye == null) return;
            float score = calculateSharpness(data, eye, magnified);
            if (score < 0) return;

            lastSharpnessFrameAt = now;
            if (sharpnessAnchorX == Integer.MIN_VALUE
                    || Math.abs(eye.x - sharpnessAnchorX) > 160
                    || Math.abs(eye.y - sharpnessAnchorY) > 160) {
                sharpnessPeak = score;
                sharpnessAnchorX = eye.x;
                sharpnessAnchorY = eye.y;
                sharpFrames = 0;
                softFrames = 0;
            } else {
                sharpnessPeak = Math.max(score, sharpnessPeak * 0.996f);
            }

            sharpnessScore = score;
            sharpnessAvailable = true;
            boolean candidate = score >= MIN_SHARPNESS_SCORE
                    && score >= sharpnessPeak * 0.86f;
            boolean previous = sharpnessGood;
            if (candidate) {
                sharpFrames++;
                softFrames = 0;
                if (sharpFrames >= 2) sharpnessGood = true;
            } else {
                softFrames++;
                sharpFrames = 0;
                if (softFrames >= 2) sharpnessGood = false;
            }

            if (previous != sharpnessGood || now - lastSharpnessUiAt > 450L) {
                lastSharpnessUiAt = now;
                handler.post(new Runnable() {
                    public void run() {
                        updateEyeOverlay();
                    }
                });
            }
        }
    };

    private final CameraEx.FaceDetectionListener faceListener =
            new CameraEx.FaceDetectionListener() {
        public void onFaceDetected(final FaceInfo[] faces, CameraEx source) {
            if (source != cameraEx || !resumed) return;
            handler.post(new Runnable() {
                public void run() {
                    processFaces(faces);
                }
            });
        }
    };

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        runtimeAutoEnabled = EyeFocusSettings.autoMagnification(this);
        magnificationChoice = EyeFocusSettings.magnificationChoice(this);
        eyeSelection = EyeFocusSettings.eyeSelection(this);
        sensitivity = EyeFocusSettings.sensitivity(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        previewView = new SurfaceView(this);
        surfaceHolder = previewView.getHolder();
        surfaceHolder.setType(SurfaceHolder.SURFACE_TYPE_PUSH_BUFFERS);
        surfaceHolder.addCallback(this);
        root.addView(previewView, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        eyeOverlay = new EyeFocusOverlay(this);
        eyeOverlay.setClickable(false);
        root.addView(eyeOverlay, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        statusView = new TextView(this);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(15);
        statusView.setBackgroundColor(0xB8000000);
        statusView.setPadding(12, 8, 12, 8);
        statusView.setText("Opening Sony camera...");
        FrameLayout.LayoutParams hud = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(statusView, hud);

        setContentView(root);
        AppLog.write(this, "Live view activity opened. auto=" + runtimeAutoEnabled
                + " magChoice=" + magnificationChoice + " eye=" + eyeSelection
                + " sensitivity=" + sensitivity);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        handler.removeCallbacks(lossMonitor);
        handler.postDelayed(lossMonitor, 300L);
        if (surfaceHolder != null && surfaceHolder.getSurface() != null
                && surfaceHolder.getSurface().isValid()) {
            openCameraIfNeeded();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(lossMonitor);
        releaseCamera();
        super.onPause();
    }

    public void surfaceCreated(SurfaceHolder holder) {
        surfaceHolder = holder;
        openCameraIfNeeded();
    }

    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceHolder = null;
        stopPreviewOnly();
    }

    private void openCameraIfNeeded() {
        if (!resumed || cameraEx != null || surfaceHolder == null) return;
        try {
            AppLog.write(this, "Opening CameraEx.open(0,null)");
            cameraEx = CameraEx.open(0, null);
            if (cameraEx == null) throw new IllegalStateException("CameraEx.open returned null");
            normalCamera = cameraEx.getNormalCamera();
            if (normalCamera == null) throw new IllegalStateException("getNormalCamera returned null");

            Camera.Parameters parameters = normalCamera.getParameters();
            Camera.Size size = parameters.getPreviewSize();
            if (size != null) {
                previewWidth = size.width;
                previewHeight = size.height;
            }
            previewFormat = parameters.getPreviewFormat();
            previewUsesNv21 = previewFormat == ImageFormat.NV21;
            AppLog.write(this, "Camera opened. preview=" + previewWidth + "x" + previewHeight
                    + " format=" + previewFormat + " nv21Sharpness=" + previewUsesNv21
                    + " focusMode=" + parameters.getFocusMode());
            if (!previewUsesNv21) {
                AppLog.write(this, "Focus sharpness overlay unavailable: this preview format is not NV21");
            }

            setupMagnifier();
            setupFaceDetection(parameters);
            startPreview();
        } catch (Throwable error) {
            AppLog.write(this, "Camera initialization failed: " + error);
            updateStatus("Camera initialization failed: " + error.getClass().getSimpleName()
                    + "  |  See diagnostics");
        }
    }

    private void setupMagnifier() {
        try {
            Camera.Parameters parameters = normalCamera.getParameters();
            CameraEx.ParametersModifier modifier = cameraEx.createParametersModifier(parameters);
            magnificationLevels = modifier.getSupportedPreviewMagnification();
            cameraEx.setPreviewMagnificationListener(magnificationListener);

            StringBuilder values = new StringBuilder();
            if (magnificationLevels != null) {
                for (int i = 0; i < magnificationLevels.size(); i++) {
                    Object value = magnificationLevels.get(i);
                    if (!(value instanceof Integer)) continue;
                    int level = ((Integer) value).intValue();
                    int ratio = cameraEx.getPreviewMagnificationRatio(level);
                    if (values.length() > 0) values.append(", ");
                    values.append(level).append("=>").append(formatFactor(ratio));
                }
            }
            AppLog.write(this, "Native magnification levels: " + values);
            if (magnificationLevels == null || magnificationLevels.size() == 0) {
                updateStatus("Camera reports no native preview magnification levels");
            }
        } catch (Throwable error) {
            magnificationLevels = new ArrayList();
            AppLog.write(this, "Magnification API unavailable: " + error);
            updateStatus("Magnifier API unavailable - see diagnostics");
        }
    }

    private void setupFaceDetection(Camera.Parameters parameters) {
        // Register the listener independently: a rejected mode write must not suppress callbacks.
        try {
            cameraEx.setFaceDetectionListener(faceListener);
            AppLog.write(this, "CameraEx FaceDetectionListener registered");
        } catch (Throwable error) {
            AppLog.write(this, "FaceDetectionListener registration failed: " + error);
            updateStatus("Face listener unavailable - see diagnostics");
            return;
        }

        try {
            Camera.Parameters current = normalCamera.getParameters();
            CameraEx.ParametersModifier modifier = cameraEx.createParametersModifier(current);
            List modes = modifier.getSupportedFaceDetectionModes();
            AppLog.write(this, "Supported face detection modes: " + modes);
            String faceMode = null;
            if (modes != null && modes.contains("auto")) faceMode = "auto";
            else if (modes != null && modes.size() > 0) faceMode = String.valueOf(modes.get(0));

            if (faceMode != null && !"off".equals(faceMode)) {
                modifier.setFaceDetectionMode(faceMode);
                normalCamera.setParameters(current);
                AppLog.write(this, "Face detection mode requested: " + faceMode);
            } else {
                AppLog.write(this, "No active face detection mode reported by camera");
            }
        } catch (Throwable error) {
            AppLog.write(this, "Face detection mode configuration failed; listener remains registered: " + error);
            updateStatus("Face mode setting rejected - checking listener support");
        }
    }

    private void startPreview() {
        if (!resumed || cameraEx == null || normalCamera == null || previewStarted
                || surfaceHolder == null) return;
        try {
            normalCamera.setPreviewDisplay(surfaceHolder);
            try {
                normalCamera.setPreviewCallback(previewUsesNv21 ? sharpnessPreviewCallback : null);
            } catch (Throwable callbackError) {
                previewUsesNv21 = false;
                AppLog.write(this, "Preview sharpness callback unavailable: " + callbackError);
            }
            normalCamera.startPreview();
            previewStarted = true;
            AppLog.write(this, "Native preview started; sharpnessCallback=" + previewUsesNv21);
            try {
                cameraEx.startFaceDetection(5);
                faceDetectionStarted = true;
                AppLog.write(this, "CameraEx.startFaceDetection(5) requested");
            } catch (Throwable error) {
                faceDetectionStarted = false;
                AppLog.write(this, "CameraEx face detection start failed: " + error);
            }
            updateStatus(runtimeAutoEnabled
                    ? "Waiting for Sony eye coordinates..."
                    : "Live view - automatic eye magnification OFF");
        } catch (Throwable error) {
            AppLog.write(this, "Preview start failed: " + error);
            updateStatus("Preview start failed: " + error.getClass().getSimpleName());
        }
    }

    private void processFaces(FaceInfo[] faces) {
        if (!resumed || cameraEx == null) return;
        if (faces == null || faces.length == 0) return;

        FaceInfo best = null;
        long bestArea = -1;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < faces.length; i++) {
            FaceInfo face = faces[i];
            if (face == null) continue;
            long area = 0;
            if (face.rect != null) {
                area = (long) Math.max(0, face.rect.width()) * (long) Math.max(0, face.rect.height());
            }
            if (best == null || face.score > bestScore || (face.score == bestScore && area > bestArea)) {
                best = face;
                bestScore = face.score;
                bestArea = area;
            }
        }
        if (best == null) return;

        leftEyePoint = normalizePoint(best.leftEye);
        rightEyePoint = normalizePoint(best.rightEye);
        Point eye = selectEye(best);
        if (eye == null) {
            updateEyeOverlay();
            updateStatus("Face found, but eye coordinates are unavailable");
            long now = SystemClock.uptimeMillis();
            if (now - lastEyeLogAt > 2000L) {
                lastEyeLogAt = now;
                AppLog.write(this, "Face has no usable eye points. id=" + best.id
                        + " score=" + best.score + " rect=" + best.rect
                        + " leftEye=" + best.leftEye + " rightEye=" + best.rightEye);
            }
            return;
        }

        currentEye = new Point(eye.x, eye.y);
        sharpnessEye = new Point(eye.x, eye.y);
        lastEyeSeenAt = SystemClock.uptimeMillis();
        updateEyeOverlay();
        if (Math.abs(eye.x - lastEyeX) > 80 || Math.abs(eye.y - lastEyeY) > 80
                || lastEyeX == Integer.MIN_VALUE || lastEyeY == Integer.MIN_VALUE) {
            lastEyeX = eye.x;
            lastEyeY = eye.y;
            if (lastEyeSeenAt - lastEyeLogAt > 1500L) {
                lastEyeLogAt = lastEyeSeenAt;
                AppLog.write(this, "Eye target x=" + eye.x + " y=" + eye.y
                        + " score=" + best.score + " faceId=" + best.id);
            }
        }

        if (!runtimeAutoEnabled || manualOverride) return;
        trackEye(eye);
    }

    private Point selectEye(FaceInfo face) {
        Point left = normalizePoint(face.leftEye);
        Point right = normalizePoint(face.rightEye);

        if (eyeSelection == EyeFocusSettings.EYE_LEFT) {
            return left != null ? left : right;
        }
        if (eyeSelection == EyeFocusSettings.EYE_RIGHT) {
            return right != null ? right : left;
        }
        if (left == null) return right;
        if (right == null) return left;

        // AUTO selects the eye nearer the centre of the frame. This avoids jumping between eyes.
        long leftDistance = (long) left.x * left.x + (long) left.y * left.y;
        long rightDistance = (long) right.x * right.x + (long) right.y * right.y;
        return leftDistance <= rightDistance ? left : right;
    }

    private Point normalizePoint(Point source) {
        if (source == null) return null;
        int x = source.x;
        int y = source.y;

        // Sony's FaceInfo points normally use Camera's -1000..1000 coordinate space.
        // If a firmware build instead supplies preview pixels, convert those to the same range.
        if ((Math.abs(x) > 1000 || Math.abs(y) > 1000)
                && previewWidth > 0 && previewHeight > 0) {
            x = (int) Math.round((x * 2000.0 / previewWidth) - 1000.0);
            y = (int) Math.round((y * 2000.0 / previewHeight) - 1000.0);
        }
        return new Point(EyeFocusSettings.clamp(x, -1000, 1000),
                EyeFocusSettings.clamp(y, -1000, 1000));
    }

    private void trackEye(Point eye) {
        long now = SystemClock.uptimeMillis();
        float alpha;
        int deadband;
        if (sensitivity == EyeFocusSettings.SENS_LOW) {
            alpha = 0.22f;
            deadband = 34;
        } else if (sensitivity == EyeFocusSettings.SENS_HIGH) {
            alpha = 0.68f;
            deadband = 9;
        } else {
            alpha = 0.43f;
            deadband = 18;
        }

        if (smoothedEye == null) {
            smoothedEye = new Point(eye.x, eye.y);
        } else {
            smoothedEye.x = Math.round(smoothedEye.x + (eye.x - smoothedEye.x) * alpha);
            smoothedEye.y = Math.round(smoothedEye.y + (eye.y - smoothedEye.y) * alpha);
        }

        if (!magnified) {
            startMagnification(smoothedEye.x, smoothedEye.y);
            return;
        }
        if (now - lastMagnifierUpdateAt < 100L) return;
        if (Math.abs(smoothedEye.x - magnifierX) < deadband
                && Math.abs(smoothedEye.y - magnifierY) < deadband) return;
        setMagnificationPosition(smoothedEye.x, smoothedEye.y);
    }

    private int getSelectedLevel() {
        if (magnificationLevels == null || magnificationLevels.size() == 0 || cameraEx == null) return 0;
        int target = magnificationChoice == EyeFocusSettings.MAG_2X ? 200
                : (magnificationChoice == EyeFocusSettings.MAG_4X ? 400 : 590);
        int selected = 0;
        int smallestDifference = Integer.MAX_VALUE;
        int maximumRatio = Integer.MIN_VALUE;
        int maximumLevel = 0;
        for (int i = 0; i < magnificationLevels.size(); i++) {
            Object value = magnificationLevels.get(i);
            if (!(value instanceof Integer)) continue;
            int level = ((Integer) value).intValue();
            try {
                int ratio = cameraEx.getPreviewMagnificationRatio(level);
                if (ratio > maximumRatio) {
                    maximumRatio = ratio;
                    maximumLevel = level;
                }
                int difference = Math.abs(ratio - target);
                if (difference < smallestDifference) {
                    smallestDifference = difference;
                    selected = level;
                }
            } catch (Throwable error) {
                AppLog.write(this, "Could not read magnification ratio for level " + level + ": " + error);
            }
        }
        if (magnificationChoice == EyeFocusSettings.MAG_MAX) {
            AppLog.write(this, "MAX magnification selected: native level=" + maximumLevel
                    + " ratio=" + maximumRatio);
            return maximumLevel;
        }
        return selected;
    }

    private int ratioForLevel(int level) {
        if (cameraEx == null || level == 0) return 100;
        try {
            return Math.max(100, cameraEx.getPreviewMagnificationRatio(level));
        } catch (Throwable ignored) {
            return 200;
        }
    }

    private void startMagnification(int x, int y) {
        if (cameraEx == null || magnificationLevels == null || magnificationLevels.size() == 0) {
            updateStatus("Native magnification not available");
            return;
        }
        int level = getSelectedLevel();
        if (level == 0) {
            updateStatus("No usable magnification level found");
            return;
        }
        setMagnificationAtLevel(level, x, y);
    }

    private void setMagnificationAtLevel(int level, int x, int y) {
        if (cameraEx == null) return;
        int factor = ratioForLevel(level);
        magnifierLimit = Math.max(0, 1000 - (100000 / factor));
        int nextX = EyeFocusSettings.clamp(x, -magnifierLimit, magnifierLimit);
        int nextY = EyeFocusSettings.clamp(y, -magnifierLimit, magnifierLimit);
        try {
            cameraEx.setPreviewMagnification(level, new Pair<Integer, Integer>(nextX, nextY));
            magnifierX = nextX;
            magnifierY = nextY;
            selectedMagnificationLevel = level;
            lastMagnifierUpdateAt = SystemClock.uptimeMillis();
            AppLog.write(this, "setPreviewMagnification level=" + level + " factor="
                    + factor + " center=(" + nextX + "," + nextY + ")");
        } catch (Throwable error) {
            AppLog.write(this, "setPreviewMagnification failed: " + error);
            updateStatus("Native magnifier rejected request - see diagnostics");
        }
    }

    private void setMagnificationPosition(int x, int y) {
        if (cameraEx == null || !magnified) return;
        setMagnificationAtLevel(selectedMagnificationLevel, x, y);
    }

    private void updateMagnifierLimit() {
        if (magnificationFactor > 100) {
            magnifierLimit = Math.max(0, 1000 - (100000 / magnificationFactor));
        } else {
            magnifierLimit = 0;
        }
    }

    private void stopMagnification(String reason) {
        if (cameraEx != null && magnified) {
            try {
                cameraEx.stopPreviewMagnification();
                AppLog.write(this, "stopPreviewMagnification: " + reason);
            } catch (Throwable error) {
                AppLog.write(this, "stopPreviewMagnification failed: " + error);
            }
        }
        magnified = false;
        magnificationFactor = 100;
        selectedMagnificationLevel = 0;
        magnifierX = 0;
        magnifierY = 0;
        updateEyeOverlay();
        updateStatus(reason);
    }

    private void moveMagnifier(int dx, int dy) {
        if (!magnified) {
            Point point = currentEye == null ? new Point(0, 0) : currentEye;
            startMagnification(point.x, point.y);
            return;
        }
        manualOverride = true;
        int step = Math.max(18, 50000 / Math.max(100, magnificationFactor));
        setMagnificationPosition(magnifierX + dx * step, magnifierY + dy * step);
        updateEyeOverlay();
        updateStatus("Manual magnifier position - ENTER resumes eye tracking");
    }

    private void toggleEnterAction() {
        if (runtimeAutoEnabled) {
            if (manualOverride) {
                manualOverride = false;
                smoothedEye = null;
                if (currentEye != null) trackEye(currentEye);
                updateStatus("Eye tracking resumed");
            } else if (!magnified) {
                Point point = currentEye == null ? new Point(0, 0) : currentEye;
                startMagnification(point.x, point.y);
                manualOverride = true;
                updateStatus("Manual magnifier - ENTER resumes eye tracking");
            } else {
                manualOverride = true;
                updateStatus("Manual override - arrows move the magnifier");
            }
        } else {
            if (magnified) stopMagnification("Manual magnifier OFF");
            else {
                Point point = currentEye == null ? new Point(0, 0) : currentEye;
                startMagnification(point.x, point.y);
            }
        }
    }

    private void toggleAuto() {
        runtimeAutoEnabled = !runtimeAutoEnabled;
        manualOverride = false;
        smoothedEye = null;
        if (!runtimeAutoEnabled) {
            stopMagnification("Automatic eye magnification OFF");
        } else {
            updateStatus("Automatic eye magnification ON - waiting for eye");
            if (currentEye != null) trackEye(currentEye);
        }
    }

    private void capture() {
        if (cameraEx == null || normalCamera == null || capturing || !previewStarted) return;
        capturing = true;
        stopMagnification("Returning to full frame for capture");
        manualOverride = false;
        try {
            if (faceDetectionStarted) {
                cameraEx.stopFaceDetection();
                faceDetectionStarted = false;
            }
        } catch (Throwable error) {
            AppLog.write(this, "stopFaceDetection before capture: " + error);
        }

        try {
            normalCamera.setPreviewCallback(null);
            AppLog.write(this, "Physical shutter pressed: calling Camera.takePicture");
            normalCamera.takePicture(null, null, null);
            previewStarted = false;
            handler.postDelayed(new Runnable() {
                public void run() {
                    if (!resumed || normalCamera == null) return;
                    try {
                        normalCamera.setPreviewCallback(previewUsesNv21 ? sharpnessPreviewCallback : null);
                        normalCamera.startPreview();
                        previewStarted = true;
                        cameraEx.startFaceDetection(5);
                        faceDetectionStarted = true;
                        AppLog.write(LiveViewActivity.this, "Preview and face detection restarted after capture");
                        updateStatus("Capture requested - live view resumed");
                    } catch (Throwable error) {
                        AppLog.write(LiveViewActivity.this, "Preview restart after capture failed: " + error);
                        updateStatus("Preview restart failed - exit and reopen");
                    } finally {
                        capturing = false;
                    }
                }
            }, 1200L);
        } catch (Throwable error) {
            capturing = false;
            AppLog.write(this, "Capture request failed: " + error);
            updateStatus("Capture failed: " + error.getClass().getSimpleName());
            try {
                normalCamera.setPreviewCallback(previewUsesNv21 ? sharpnessPreviewCallback : null);
                normalCamera.startPreview();
                previewStarted = true;
            } catch (Throwable ignored) {}
        }
    }

    private void stopPreviewOnly() {
        if (normalCamera != null && previewStarted) {
            try { normalCamera.setPreviewCallback(null); } catch (Throwable ignored) {}
            try {
                if (faceDetectionStarted) cameraEx.stopFaceDetection();
            } catch (Throwable ignored) {}
            try { normalCamera.stopPreview(); } catch (Throwable ignored) {}
        }
        previewStarted = false;
        faceDetectionStarted = false;
    }

    private void releaseCamera() {
        if (cameraEx != null) {
            try { cameraEx.stopFaceDetection(); } catch (Throwable ignored) {}
            try { cameraEx.stopPreviewMagnification(); } catch (Throwable ignored) {}
            try { cameraEx.setFaceDetectionListener(null); } catch (Throwable ignored) {}
            try { cameraEx.setPreviewMagnificationListener(null); } catch (Throwable ignored) {}
        }
        if (normalCamera != null) {
            try { normalCamera.setPreviewCallback(null); } catch (Throwable ignored) {}
            try { normalCamera.stopPreview(); } catch (Throwable ignored) {}
        }
        if (cameraEx != null) {
            try { cameraEx.release(); } catch (Throwable error) {
                AppLog.write(this, "Camera release error: " + error);
            }
        }
        cameraEx = null;
        normalCamera = null;
        previewStarted = false;
        faceDetectionStarted = false;
        magnified = false;
        capturing = false;
        currentEye = null;
        leftEyePoint = rightEyePoint = null;
        sharpnessEye = null;
        sharpnessAvailable = false;
        sharpnessGood = false;
        updateEyeOverlay();
    }

    private void updateEyeOverlay() {
        if (eyeOverlay != null) {
            eyeOverlay.setTargets(leftEyePoint, rightEyePoint, currentEye, magnified,
                    manualOverride, sharpnessAvailable, sharpnessGood, sharpnessScore);
        }
    }

    private float calculateSharpness(byte[] frame, Point eye, boolean zoomed) {
        int width = previewWidth;
        int height = previewHeight;
        if (width < 32 || height < 32 || frame == null || frame.length < width * height) return -1.0f;

        int centerX = zoomed ? width / 2
                : (int) (((long) (eye.x + 1000) * width) / 2000L);
        int centerY = zoomed ? height / 2
                : (int) (((long) (eye.y + 1000) * height) / 2000L);
        centerX = EyeFocusSettings.clamp(centerX, 2, width - 3);
        centerY = EyeFocusSettings.clamp(centerY, 2, height - 3);

        int radiusX = Math.max(14, Math.min(26, width / 18));
        int radiusY = Math.max(14, Math.min(26, height / 18));
        int left = Math.max(1, centerX - radiusX);
        int right = Math.min(width - 2, centerX + radiusX);
        int top = Math.max(1, centerY - radiusY);
        int bottom = Math.min(height - 2, centerY + radiusY);

        long energy = 0L;
        int count = 0;
        for (int y = top + 1; y < bottom - 1; y += 2) {
            int row = y * width;
            for (int x = left + 1; x < right - 1; x += 2) {
                int index = row + x;
                int gx = (frame[index + 1] & 0xff) - (frame[index - 1] & 0xff);
                int gy = (frame[index + width] & 0xff) - (frame[index - width] & 0xff);
                // Tenengrad energy: higher local gradients generally indicate finer detail.
                energy += (long) gx * gx + (long) gy * gy;
                count++;
            }
        }
        return count == 0 ? -1.0f : ((float) energy / (float) count);
    }

    private void updateStatus(String message) {
        String sharpnessLabel = !sharpnessAvailable ? "FOCUS ASSIST: TRACKING ONLY"
                : (sharpnessGood ? "FOCUS ASSIST: SHARP ESTIMATE" : "FOCUS ASSIST: ADJUST");
        final String text = message + "\n" + sharpnessLabel
                + "   |   FN: AUTO   ENTER: manual/resume   ARROWS: move   SHUTTER: capture   DELETE: menu";
        if (statusView != null) {
            statusView.setText(text);
        }
    }

    private static String formatFactor(int ratio) {
        return String.format(java.util.Locale.US, "%.1fx", ratio / 100.0);
    }

    private static int scan(KeyEvent event) {
        int value = event.getScanCode();
        return value == 0 ? event.getKeyCode() : value;
    }

    private boolean isDelete(int code) {
        return code == ScalarInput.ISV_KEY_DELETE || code == ScalarInput.ISV_KEY_SK2;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        int code = scan(event);
        if (isDelete(code)) {
            if (event.getRepeatCount() == 0) finish();
            return true;
        }
        if (code == ScalarInput.ISV_KEY_S1_1) {
            // Do not invoke autofocus: EyeFocus is deliberately a manual-focus assistant.
            return true;
        }
        if (code == ScalarInput.ISV_KEY_S2) {
            if (event.getRepeatCount() == 0) capture();
            return true;
        }
        if (code == ScalarInput.ISV_KEY_FN) {
            if (event.getRepeatCount() == 0) toggleAuto();
            return true;
        }
        if (code == ScalarInput.ISV_KEY_ENTER || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            if (event.getRepeatCount() == 0) toggleEnterAction();
            return true;
        }
        if (code == ScalarInput.ISV_KEY_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (event.getRepeatCount() == 0) moveMagnifier(-1, 0);
            return true;
        }
        if (code == ScalarInput.ISV_KEY_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (event.getRepeatCount() == 0) moveMagnifier(1, 0);
            return true;
        }
        if (code == ScalarInput.ISV_KEY_UP || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (event.getRepeatCount() == 0) moveMagnifier(0, -1);
            return true;
        }
        if (code == ScalarInput.ISV_KEY_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (event.getRepeatCount() == 0) moveMagnifier(0, 1);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
