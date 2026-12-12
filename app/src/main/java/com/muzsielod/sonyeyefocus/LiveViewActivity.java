package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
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
import com.sony.scalar.hardware.CameraSequence;
import com.sony.scalar.hardware.DeviceBuffer;
import com.sony.scalar.hardware.DeviceMemory;
import com.sony.scalar.meta.FaceInfo;
import com.sony.scalar.sysutil.KeyStatus;
import com.sony.scalar.sysutil.ScalarInput;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class LiveViewActivity extends Activity implements SurfaceHolder.Callback {
    private static final long SHARPNESS_SAMPLE_INTERVAL_MS = 180L;
    // Tenengrad is mean squared luminance-gradient energy. The former 500-point
    // floor was too high for the compressed low-resolution Sony preview frames.
    private static final float MIN_SHARPNESS_SCORE = 35.0f;
    private static final float SHARP_RELATIVE_THRESHOLD = 0.90f;

    // Sony exposes several AF/MF controls; discover which ones the ILCE-7
    // actually reports at runtime instead of assuming every body uses the same code.
    private static final int[] AF_MF_INPUT_CODES = { 533, 638, 590, 596, 589, 597 };

    /** Per-eye sharpness history, updated from preview frames. */
    private static final class SharpnessMeter {
        volatile boolean available;
        volatile boolean good;
        volatile float score;
        private float peak;
        private int anchorX = Integer.MIN_VALUE;
        private int anchorY = Integer.MIN_VALUE;
        private int sharpFrames;
        private int softFrames;
        private long lastFrameAt;

        synchronized void update(float value, Point anchor, long now) {
            if (value < 0.0f || anchor == null) return;
            if (anchorX == Integer.MIN_VALUE
                    || Math.abs(anchor.x - anchorX) > 160
                    || Math.abs(anchor.y - anchorY) > 160) {
                peak = value;
                anchorX = anchor.x;
                anchorY = anchor.y;
                sharpFrames = 0;
                softFrames = 0;
            } else {
                peak = Math.max(value, peak * 0.996f);
            }
            score = value;
            available = true;
            lastFrameAt = now;
            boolean candidate = value >= MIN_SHARPNESS_SCORE
                    && value >= peak * SHARP_RELATIVE_THRESHOLD;
            if (candidate) {
                sharpFrames++;
                softFrames = 0;
                if (sharpFrames >= 2) good = true;
            } else {
                softFrames++;
                sharpFrames = 0;
                if (softFrames >= 2) good = false;
            }
        }

        synchronized boolean expire(long now) {
            if (available && lastFrameAt > 0 && now - lastFrameAt > 1400L) {
                available = false;
                good = false;
                return true;
            }
            return false;
        }

        synchronized void reset() {
            available = false;
            good = false;
            score = 0.0f;
            peak = 0.0f;
            anchorX = Integer.MIN_VALUE;
            anchorY = Integer.MIN_VALUE;
            sharpFrames = 0;
            softFrames = 0;
            lastFrameAt = 0L;
        }
    }

    private final Handler handler = new Handler();

    private SurfaceView previewView;
    private SurfaceHolder surfaceHolder;
    private TextView statusView;
    private EyeFocusOverlay eyeOverlay;

    private CameraEx cameraEx;
    private Camera normalCamera;
    private CameraEx.AutoPictureReviewControl autoPictureReviewControl;
    private int cameraPictureReviewTime;
    private boolean cameraPictureReviewTimeSaved;
    private List magnificationLevels = new ArrayList();

    private boolean resumed;
    private boolean previewStarted;
    private boolean faceDetectionStarted;
    private boolean magnified;
    private boolean manualOverride;
    private boolean capturing;
    private boolean shutterSequenceActive;
    private boolean shutterHeld;
    private boolean exitConfirmationShowing;
    private boolean exitConfirmed;
    private boolean deletePressed;
    private boolean enterPressed;
    private boolean photoViewerOpening;
    private boolean photoReviewReturnPending;
    private boolean polledPlaybackKeyPressed;
    private boolean polledAfMfPressed;
    private final ArrayList<Integer> scalarProbeCodes = new ArrayList<Integer>();
    private final Map<Integer, String> scalarProbeNames = new HashMap<Integer, String>();
    private final Map<Integer, Boolean> scalarProbeStates = new HashMap<Integer, Boolean>();
    private boolean scalarProbeReady;
    private String lastInputTrace = "";
    private volatile int captureRequestSequence;
    private int queuedShutterPresses;
    private Runnable nextShutterCapture;
    private long nextCaptureAllowedAt;
    private static final long SHUTTER_PREVIEW_SETTLE_MS = 1200L;
    private Runnable pendingCaptureAfterMagnificationStop;
    private Runnable magnificationStopTimeout;
    private Runnable previewSequenceRestart;
    private boolean runtimeAutoEnabled;
    private boolean cameraMenuOpen;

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
    private boolean previewLumaSupported;
    private volatile boolean previewCallbackSeen;
    private volatile boolean previewSequenceFailed;
    private volatile boolean previewSequenceActive;
    private volatile boolean previewSequenceFrameSeen;
    private HandlerThread previewSequenceThread;
    private Handler previewSequenceHandler;
    private CameraSequence cameraSequence;
    private ByteBuffer previewSequenceBuffer = ByteBuffer.allocateDirect(256 * 1024);
    private int previewSequenceEmptyFrames;
    private int previewSequenceErrors;

    private volatile Point leftEyePoint;
    private volatile Point rightEyePoint;
    private volatile Point leftEyeForSharpness;
    private volatile Point rightEyeForSharpness;
    private volatile Point sharpnessEye;
    private final SharpnessMeter leftSharpness = new SharpnessMeter();
    private final SharpnessMeter rightSharpness = new SharpnessMeter();
    private long lastSharpnessSampleAt;
    private long lastSharpnessUiAt;
    private int eyeLossHoldSeconds = 4;
    private String lastStatusMessage = "Opening Sony camera...";

    private long lastEyeSeenAt;
    private long lastKeyTraceAt;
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
            if (!shutterSequenceActive && eyeLossHoldSeconds > 0 && lastEyeSeenAt > 0
                    && now - lastEyeSeenAt > eyeLossHoldSeconds * 1000L) {
                if (magnified && runtimeAutoEnabled && !manualOverride) {
                    stopMagnification("Eye lost for " + eyeLossHoldSeconds + "s - full frame");
                }
                currentEye = null;
                leftEyePoint = null;
                rightEyePoint = null;
                leftEyeForSharpness = null;
                rightEyeForSharpness = null;
                sharpnessEye = null;
                leftSharpness.reset();
                rightSharpness.reset();
                smoothedEye = null;
                lastEyeSeenAt = 0;
                updateEyeOverlay();
                updateStatus(lastStatusMessage);
            }
            boolean focusExpired = leftSharpness.expire(now);
            focusExpired = rightSharpness.expire(now) || focusExpired;
            if (focusExpired) {
                updateEyeOverlay();
                updateStatus(lastStatusMessage);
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
                    boolean wasMagnified = magnified;
                    int previousFactor = magnificationFactor;
                    int previousLevel = selectedMagnificationLevel;
                    magnified = enabled;
                    magnificationFactor = enabled ? factor : 100;
                    selectedMagnificationLevel = enabled ? level : 0;
                    if (wasMagnified != enabled || previousFactor != magnificationFactor
                            || previousLevel != selectedMagnificationLevel) {
                        AppLog.write(LiveViewActivity.this,
                                "Native preview magnification callback: enabled=" + enabled
                                        + " factor=" + magnificationFactor
                                        + " level=" + selectedMagnificationLevel
                                        + " coords=" + coords);
                    }
                    if (coords != null) {
                        try {
                            magnifierX = ((Integer) coords.first).intValue();
                            magnifierY = ((Integer) coords.second).intValue();
                        } catch (Exception ignored) {}
                    }
                    updateMagnifierLimit();
                    updateEyeOverlay();
                    if (!enabled && pendingCaptureAfterMagnificationStop != null) {
                        final Runnable pendingCapture = pendingCaptureAfterMagnificationStop;
                        pendingCaptureAfterMagnificationStop = null;
                        if (magnificationStopTimeout != null) {
                            handler.removeCallbacks(magnificationStopTimeout);
                            magnificationStopTimeout = null;
                        }
                        AppLog.write(LiveViewActivity.this,
                                "Native magnification-off callback received; capture can proceed");
                        handler.postDelayed(pendingCapture, 150L);
                    }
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
            if (!resumed || cameraMenuOpen || !previewStarted || !previewLumaSupported || data == null
                    || previewWidth < 32 || previewHeight < 32) return;
            long now = SystemClock.uptimeMillis();
            if (!previewCallbackSeen) {
                previewCallbackSeen = true;
                AppLog.write(LiveViewActivity.this, "First luminance preview callback received: "
                        + data.length + " bytes; format=" + previewFormatName()
                        + " size=" + previewWidth + "x" + previewHeight);
            }
            if (now - lastSharpnessSampleAt < SHARPNESS_SAMPLE_INTERVAL_MS) return;
            lastSharpnessSampleAt = now;

            if (magnified) {
                Point eye = sharpnessEye;
                SharpnessMeter meter = selectedSharpnessMeter();
                if (eye != null && meter != null) {
                    updateSharpnessMeter(meter, calculateSharpness(data, eye, true), eye, now, "selected");
                }
            } else {
                Point left = leftEyeForSharpness;
                Point right = rightEyeForSharpness;
                if (left != null) {
                    updateSharpnessMeter(leftSharpness, calculateSharpness(data, left, false), left, now, "left");
                }
                if (right != null) {
                    updateSharpnessMeter(rightSharpness, calculateSharpness(data, right, false), right, now, "right");
                }
            }

            if (now - lastSharpnessUiAt > 450L) {
                lastSharpnessUiAt = now;
                handler.post(new Runnable() {
                    public void run() {
                        updateEyeOverlay();
                        updateStatus(lastStatusMessage);
                    }
                });
            }
        }
    };

    private final Runnable previewSequenceFallback = new Runnable() {
        public void run() {
            if (resumed && previewStarted && !previewCallbackSeen
                    && !previewSequenceFrameSeen && !previewSequenceFailed) {
                AppLog.write(LiveViewActivity.this,
                        "Android PreviewCallback did not deliver a frame; trying Sony CameraSequence");
                startSonyPreviewReader();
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
        eyeLossHoldSeconds = EyeFocusSettings.eyeLossHoldSeconds(this);
        AppLog.write(this, "Detection backend: Sony CameraEx human face detection only; software pet detection removed");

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
        statusView.setTextSize(12);
        statusView.setMaxLines(4);
        statusView.setIncludeFontPadding(false);
        statusView.setBackgroundColor(0xB8000000);
        statusView.setPadding(10, 5, 10, 5);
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
        SonyAppInfo.notifyShooting(this);
        photoViewerOpening = false;
        cameraMenuOpen = false;
        if (eyeOverlay != null) eyeOverlay.setVisibility(View.VISIBLE);
        if (statusView != null) statusView.setVisibility(View.VISIBLE);
        if (photoReviewReturnPending) {
            photoReviewReturnPending = false;
            // Re-arm the user's saved eye-tracking settings after photo review.
            // The CameraEx instance was released while the viewer was foregrounded,
            // so all coordinates and magnifier state must be reacquired from a fresh
            // FaceInfo callback rather than reusing a stale eye position.
            runtimeAutoEnabled = EyeFocusSettings.autoMagnification(this);
            magnificationChoice = EyeFocusSettings.magnificationChoice(this);
            manualOverride = false;
            currentEye = null;
            leftEyePoint = null;
            rightEyePoint = null;
            smoothedEye = null;
            lastEyeSeenAt = 0L;
            lastEyeX = Integer.MIN_VALUE;
            lastEyeY = Integer.MIN_VALUE;
            leftEyeForSharpness = null;
            rightEyeForSharpness = null;
            sharpnessEye = null;
            leftSharpness.reset();
            rightSharpness.reset();
            clearMagnificationState();
            AppLog.write(this,
                    "Returned from photo review; restored auto eye magnification="
                            + runtimeAutoEnabled + " choice="
                            + EyeFocusSettings.magnificationLabel(magnificationChoice)
                            + "; waiting for fresh face/eye coordinates");
        }
        handler.removeCallbacks(lossMonitor);
        handler.postDelayed(lossMonitor, 300L);
        polledPlaybackKeyPressed = isPlaybackKeyPressed();
        polledAfMfPressed = isAfMfPressed();
        handler.removeCallbacks(playbackKeyMonitor);
        handler.postDelayed(playbackKeyMonitor, 80L);
        handler.removeCallbacks(scalarKeyProbeMonitor);
        scalarProbeReady = false;
        scalarProbeCodes.clear();
        scalarProbeNames.clear();
        scalarProbeStates.clear();
        handler.postDelayed(scalarKeyProbeMonitor, 180L);
        handler.removeCallbacks(captureKeyMonitor);
        handler.postDelayed(captureKeyMonitor, 80L);
        if (surfaceHolder != null && surfaceHolder.getSurface() != null
                && surfaceHolder.getSurface().isValid()) {
            openCameraIfNeeded();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(lossMonitor);
        handler.removeCallbacks(captureKeyMonitor);
        handler.removeCallbacks(playbackKeyMonitor);
        handler.removeCallbacks(scalarKeyProbeMonitor);
        polledPlaybackKeyPressed = false;
        polledAfMfPressed = false;
        releaseCamera();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!resumed || cameraMenuOpen || exitConfirmationShowing || exitConfirmed) return;
        if (!hasWindowFocus) {
            if (cameraEx != null) {
                AppLog.write(this, "Live View lost window focus; releasing CameraEx before photo viewing");
                releaseCamera();
            }
        } else {
            if (cameraEx == null && surfaceHolder != null
                && surfaceHolder.getSurface() != null && surfaceHolder.getSurface().isValid()) {
                AppLog.write(this, "Live View regained window focus; reopening CameraEx");
                openCameraIfNeeded();
            }
        }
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
            AppLog.write(this, "Opening CameraEx with preview and inherited camera settings");
            CameraEx.OpenOptions openOptions = new CameraEx.OpenOptions();
            openOptions.setPreview(true);
            openOptions.setInheritSetting(true);
            openOptions.setRecordingMode(CameraEx.RECORDING_MODE_STILL);
            cameraEx = CameraEx.open(0, openOptions);
            if (cameraEx == null) throw new IllegalStateException("CameraEx.open returned null");
            normalCamera = cameraEx.getNormalCamera();
            if (normalCamera == null) throw new IllegalStateException("getNormalCamera returned null");
            disableCameraAutoReview();

            Camera.Parameters parameters = normalCamera.getParameters();
            Camera.Size size = parameters.getPreviewSize();
            if (size != null) {
                previewWidth = size.width;
                previewHeight = size.height;
            }
            previewFormat = parameters.getPreviewFormat();
            previewLumaSupported = previewFormat == ImageFormat.NV21
                    || previewFormat == ImageFormat.YV12 || previewFormat == ImageFormat.YUY2;
            previewCallbackSeen = false;
            previewSequenceFailed = false;
            previewSequenceFrameSeen = false;
            AppLog.write(this, "Camera opened. preview=" + previewWidth + "x" + previewHeight
                    + " format=" + previewFormatName() + " androidLumaCallback=" + previewLumaSupported
                    + " focusMode=" + parameters.getFocusMode()
                    + " eyeLossHold=" + EyeFocusSettings.eyeLossHoldLabel(eyeLossHoldSeconds));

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

    private void disableCameraAutoReview() {
        try {
            autoPictureReviewControl = new CameraEx.AutoPictureReviewControl();
            cameraEx.setAutoPictureReviewControl(autoPictureReviewControl);
            cameraPictureReviewTime = autoPictureReviewControl.getPictureReviewTime();
            cameraPictureReviewTimeSaved = true;
            autoPictureReviewControl.setPictureReviewTime(0);
            autoPictureReviewControl.cancelAutoPictureReview();
            AppLog.write(this, "Native picture review disabled for live view");
        } catch (Throwable error) {
            AppLog.write(this, "Could not disable native picture review: " + error);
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
                normalCamera.setPreviewCallback(previewLumaSupported ? sharpnessPreviewCallback : null);
            } catch (Throwable callbackError) {
                previewLumaSupported = false;
                AppLog.write(this, "Preview sharpness callback unavailable: " + callbackError);
            }
            normalCamera.startPreview();
            previewStarted = true;
            AppLog.write(this, "Native preview started; sharpnessCallback=" + previewLumaSupported);
            try {
                cameraEx.startFaceDetection(5);
                faceDetectionStarted = true;
                AppLog.write(this, "CameraEx.startFaceDetection(5) requested");
            } catch (Throwable error) {
                faceDetectionStarted = false;
                AppLog.write(this, "CameraEx face detection start failed: " + error);
            }
            handler.removeCallbacks(previewSequenceFallback);
            if (previewLumaSupported) {
                handler.postDelayed(previewSequenceFallback, 1600L);
            } else {
                startSonyPreviewReader();
            }
            updateStatus(runtimeAutoEnabled
                    ? "Waiting for Sony eye coordinates..."
                    : "Live view - automatic eye magnification OFF");
        } catch (Throwable error) {
            AppLog.write(this, "Preview start failed: " + error);
            updateStatus("Preview start failed: " + error.getClass().getSimpleName());
        }
    }

    private void resumePreviewTracking() {
        if (!resumed || cameraEx == null || normalCamera == null || !previewStarted
                || capturing || shutterSequenceActive) return;

        try {
            normalCamera.setPreviewCallback(previewLumaSupported ? sharpnessPreviewCallback : null);
        } catch (Throwable error) {
            AppLog.write(this, "Preview callback restart after shutter release failed: " + error);
        }
        if (!faceDetectionStarted) {
            try {
                cameraEx.startFaceDetection(5);
                faceDetectionStarted = true;
            } catch (Throwable error) {
                faceDetectionStarted = false;
                AppLog.write(this, "Face detection restart after shutter release failed: " + error);
            }
        }

        handler.removeCallbacks(previewSequenceFallback);
        if (previewLumaSupported) {
            handler.postDelayed(previewSequenceFallback, 1600L);
        } else {
            if (previewSequenceRestart != null) handler.removeCallbacks(previewSequenceRestart);
            previewSequenceRestart = new Runnable() {
                public void run() {
                    previewSequenceRestart = null;
                    if (resumed && previewStarted && !capturing && !shutterSequenceActive
                            && cameraEx != null) {
                        startSonyPreviewReader();
                    }
                }
            };
            handler.postDelayed(previewSequenceRestart, 1500L);
        }
    }

    private void clearCaptureShutterListener() {
        if (cameraEx == null) return;
        try {
            cameraEx.setShutterListener(null);
        } catch (Throwable error) {
            AppLog.write(this, "Shutter listener cleanup failed: " + error);
        }
    }

    /**
     * Sony cameras may not invoke Android Camera.PreviewCallback at all.
     * CameraSequence is the Sony-specific pull-based preview path documented by
     * OpenMemories. It is started only as a fallback so the working native preview
     * and face tracking are not changed when the Android callback is available.
     */
    private void startSonyPreviewReader() {
        if (!resumed || !previewStarted || cameraEx == null
                || previewSequenceThread != null || previewSequenceFailed) return;

        final CameraEx source = cameraEx;
        final HandlerThread worker = new HandlerThread("EyeFocusSonyPreview");
        worker.start();
        previewSequenceThread = worker;
        previewSequenceHandler = new Handler(worker.getLooper());
        final Handler workerHandler = previewSequenceHandler;

        workerHandler.post(new Runnable() {
            public void run() {
                CameraSequence sequence = null;
                try {
                    sequence = CameraSequence.open(source);
                    if (sequence == null) throw new IllegalStateException("CameraSequence.open returned null");

                    CameraSequence.Options options = new CameraSequence.Options();
                    options.setOption(CameraSequence.Options.PREVIEW_FRAME_RATE, 5000);
                    options.setOption(CameraSequence.Options.PREVIEW_FRAME_WIDTH, 640);
                    options.setOption(CameraSequence.Options.PREVIEW_FRAME_HEIGHT, 480);
                    // 256 is the JPEG preview format used by the OpenMemories live-preview example.
                    options.setOption(CameraSequence.Options.PREVIEW_FRAME_FORMAT, 256);
                    options.setOption(CameraSequence.Options.PREVIEW_FRAME_MAX_NUM, 1);
                    options.setOption(CameraSequence.Options.JPEG_COMPRESS_MAX_SIZE, 256);
                    options.setOption(CameraSequence.Options.JPEG_COMPRESS_RATE_DENOM, 5);
                    sequence.startPreviewSequence(options);

                    if (source != cameraEx || !resumed || !previewStarted) {
                        try { sequence.stopPreviewSequence(); } catch (Throwable ignored) {}
                        try { sequence.release(); } catch (Throwable ignored) {}
                        worker.quit();
                        return;
                    }

                    cameraSequence = sequence;
                    previewSequenceActive = true;
                    previewSequenceEmptyFrames = 0;
                    previewSequenceErrors = 0;
                    AppLog.write(LiveViewActivity.this,
                            "Sony CameraSequence preview started: 640x480, 5fps request, format=256");
                    pollSonyPreviewFrame(workerHandler, worker);
                } catch (Throwable error) {
                    if (sequence != null) {
                        try { sequence.stopPreviewSequence(); } catch (Throwable ignored) {}
                        try { sequence.release(); } catch (Throwable ignored) {}
                    }
                    previewSequenceActive = false;
                    previewSequenceFailed = true;
                    AppLog.write(LiveViewActivity.this,
                            "Sony CameraSequence preview unavailable on this body: " + error);
                    if (previewSequenceThread == worker) {
                        previewSequenceThread = null;
                        previewSequenceHandler = null;
                    }
                    worker.quit();
                    handler.post(new Runnable() {
                        public void run() {
                            updateStatus(lastStatusMessage);
                        }
                    });
                }
            }
        });
    }

    private void pollSonyPreviewFrame(final Handler workerHandler, final HandlerThread worker) {
        if (!previewSequenceActive || cameraSequence == null) return;

        DeviceMemory[] memories = null;
        try {
            memories = cameraSequence.getPreviewSequenceFrames(1);
            if (memories == null || memories.length == 0 || memories[0] == null) {
                previewSequenceEmptyFrames++;
                if (previewSequenceEmptyFrames == 1 || previewSequenceEmptyFrames % 5 == 0) {
                    AppLog.write(this, "CameraSequence returned no frame; empty count="
                            + previewSequenceEmptyFrames);
                }
                if (previewSequenceEmptyFrames >= 20) {
                    throw new IllegalStateException("CameraSequence produced no preview frames");
                }
            } else if (!(memories[0] instanceof DeviceBuffer)) {
                throw new IllegalStateException("Preview memory is not a DeviceBuffer: "
                        + memories[0].getClass().getName());
            } else {
                DeviceBuffer deviceBuffer = (DeviceBuffer) memories[0];
                int size = deviceBuffer.getSize();
                if (size <= 0 || size > 1024 * 1024) {
                    throw new IllegalStateException("Unexpected CameraSequence frame size=" + size);
                }
                if (size > previewSequenceBuffer.capacity()) {
                    previewSequenceBuffer = ByteBuffer.allocateDirect(size);
                }
                previewSequenceBuffer.clear();
                deviceBuffer.read(previewSequenceBuffer, size, 0);
                previewSequenceBuffer.position(0);

                byte[] jpeg = new byte[size];
                previewSequenceBuffer.get(jpeg, 0, size);
                if (size >= 4 && (jpeg[0] & 0xff) == 0xff && (jpeg[1] & 0xff) == 0xd8) {
                    Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, size);
                    if (bitmap != null) {
                        boolean firstFrame = !previewSequenceFrameSeen;
                        previewSequenceFrameSeen = true;
                        processSonyPreviewBitmap(bitmap, firstFrame);
                        bitmap.recycle();
                        previewSequenceErrors = 0;
                    } else {
                        throw new IllegalStateException("CameraSequence frame has JPEG header but decode failed");
                    }
                } else {
                    throw new IllegalStateException("CameraSequence format=256 was not JPEG; size="
                            + size + " header=" + hexByte(jpeg[0]) + " " + hexByte(jpeg[1])
                            + " " + hexByte(jpeg[2]) + " " + hexByte(jpeg[3]));
                }
            }
        } catch (Throwable error) {
            previewSequenceErrors++;
            if (previewSequenceErrors == 1 || previewSequenceErrors >= 3) {
                AppLog.write(this, "CameraSequence frame read/decode error "
                        + previewSequenceErrors + ": " + error);
            }
            if (previewSequenceErrors >= 3) {
                previewSequenceActive = false;
                previewSequenceFailed = true;
                stopSonyPreviewReader();
                return;
            }
        } finally {
            if (memories != null) {
                for (int i = 0; i < memories.length; i++) {
                    if (memories[i] != null) {
                        try { memories[i].release(); } catch (Throwable ignored) {}
                    }
                }
            }
        }

        if (previewSequenceActive && previewSequenceThread == worker) {
            workerHandler.postDelayed(new Runnable() {
                public void run() {
                    pollSonyPreviewFrame(workerHandler, worker);
                }
            }, 250L);
        }
    }

    private void processSonyPreviewBitmap(Bitmap bitmap, boolean firstFrame) {
        long now = SystemClock.uptimeMillis();
        Point left = copyPoint(leftEyeForSharpness);
        Point right = copyPoint(rightEyeForSharpness);
        boolean transitioned = false;

        if (left != null) {
            boolean before = leftSharpness.good;
            leftSharpness.update(calculateSharpness(bitmap, left), left, now);
            transitioned = transitioned || before != leftSharpness.good;
        }
        if (right != null) {
            boolean before = rightSharpness.good;
            rightSharpness.update(calculateSharpness(bitmap, right), right, now);
            transitioned = transitioned || before != rightSharpness.good;
        }

        if (firstFrame || transitioned) {
            AppLog.write(this, "CameraSequence sharpness frame "
                    + bitmap.getWidth() + "x" + bitmap.getHeight()
                    + " left=" + scoreText(leftSharpness) + (leftSharpness.good ? "/GREEN" : "/AMBER")
                    + " right=" + scoreText(rightSharpness) + (rightSharpness.good ? "/GREEN" : "/AMBER")
                    + " format=JPEG");
        }

        if (now - lastSharpnessUiAt > 350L || transitioned) {
            lastSharpnessUiAt = now;
            handler.post(new Runnable() {
                public void run() {
                    updateEyeOverlay();
                    updateStatus(lastStatusMessage);
                }
            });
        }
    }

    private void stopSonyPreviewReader() {
        previewSequenceActive = false;
        final Handler workerHandler = previewSequenceHandler;
        final HandlerThread worker = previewSequenceThread;
        if (workerHandler == null || worker == null) return;

        workerHandler.removeCallbacksAndMessages(null);
        workerHandler.post(new Runnable() {
            public void run() {
                CameraSequence sequence = cameraSequence;
                cameraSequence = null;
                if (sequence != null) {
                    try { sequence.stopPreviewSequence(); } catch (Throwable error) {
                        AppLog.write(LiveViewActivity.this, "Stopping CameraSequence: " + error);
                    }
                    try { sequence.release(); } catch (Throwable error) {
                        AppLog.write(LiveViewActivity.this, "Releasing CameraSequence: " + error);
                    }
                }
                worker.quit();
            }
        });

        if (Thread.currentThread() != worker) {
            try {
                worker.join(500L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        if (worker.isAlive()) {
            AppLog.write(this, "CameraSequence reader did not stop within 500ms; requesting thread quit");
            worker.quit();
        } else {
            AppLog.write(this, "CameraSequence reader stopped after cleanup attempt");
        }
        if (previewSequenceThread == worker) {
            previewSequenceThread = null;
            previewSequenceHandler = null;
        }
    }

    private static String hexByte(byte value) {
        String text = Integer.toHexString(value & 0xff).toUpperCase(java.util.Locale.US);
        return text.length() == 1 ? "0" + text : text;
    }

    private void processFaces(FaceInfo[] faces) {
        if (!resumed || cameraMenuOpen || cameraEx == null || capturing || shutterSequenceActive) return;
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
        leftEyeForSharpness = copyPoint(leftEyePoint);
        rightEyeForSharpness = copyPoint(rightEyePoint);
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
                String pose = best.faceAngle == null ? "unknown"
                        : "angle=" + best.faceAngle.angle + ",yaw=" + best.faceAngle.yaw;
                AppLog.write(this, "Eye geometry target=(" + eye.x + "," + eye.y + ")"
                        + " faceId=" + best.id + " rect=" + best.rect
                        + " leftEye=" + best.leftEye + " rightEye=" + best.rightEye
                        + " pose={" + pose + "} preview=" + previewWidth + "x" + previewHeight
                        + " overlay=" + (eyeOverlay == null ? "unmeasured"
                            : eyeOverlay.getWidth() + "x" + eyeOverlay.getHeight()));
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
        clearMagnificationState();
        updateStatus(reason);
    }

    private void clearMagnificationState() {
        magnified = false;
        magnificationFactor = 100;
        selectedMagnificationLevel = 0;
        magnifierX = 0;
        magnifierY = 0;
        updateEyeOverlay();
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
        final int captureId = ++captureRequestSequence;
        if (previewSequenceRestart != null) {
            handler.removeCallbacks(previewSequenceRestart);
            previewSequenceRestart = null;
        }
        handler.removeCallbacks(previewSequenceFallback);
        stopSonyPreviewReader();
        manualOverride = false;
        try {
            if (faceDetectionStarted) {
                cameraEx.stopFaceDetection();
                faceDetectionStarted = false;
            }
        } catch (Throwable error) {
            AppLog.write(this, "stopFaceDetection before capture: " + error);
        }

        final Camera captureCamera = normalCamera;
        final boolean[] restartStarted = new boolean[] { false };
        final boolean[] shutterCallbackReceived = new boolean[] { false };
        final boolean[] captureSucceeded = new boolean[] { false };
        final Runnable restartPreview = new Runnable() {
            public void run() {
                if (captureId != captureRequestSequence) return;
                if (restartStarted[0]) return;
                restartStarted[0] = true;
                if (!resumed || normalCamera != captureCamera || captureCamera == null) {
                    capturing = false;
                    clearCaptureShutterListener();
                    return;
                }
                try {
                    captureCamera.setPreviewCallback(shutterSequenceActive ? null
                            : (previewLumaSupported ? sharpnessPreviewCallback : null));
                    captureCamera.startPreview();
                    previewStarted = true;
                    if (shutterSequenceActive) {
                        nextCaptureAllowedAt = SystemClock.uptimeMillis()
                                + SHUTTER_PREVIEW_SETTLE_MS;
                        AppLog.write(LiveViewActivity.this,
                                "Preview started; next shutter request blocked for "
                                + SHUTTER_PREVIEW_SETTLE_MS + "ms to allow A7 preview pipeline to settle");
                    }
                    handler.removeCallbacks(previewSequenceFallback);
                    if (shutterSequenceActive) faceDetectionStarted = false;
                    AppLog.write(LiveViewActivity.this, shutterSequenceActive
                            ? "Preview restarted in shutter-sequence mode; eye tracking remains disabled"
                            : "Preview and face detection restarted after CameraEx shutter callback");
                    updateStatus(shutterSequenceActive
                            ? "Full frame locked - press shutter again or hold for continuous shots"
                            : "Capture complete - live view resumed");
                } catch (Throwable error) {
                    AppLog.writeException(LiveViewActivity.this,
                            "Preview restart after capture failed", error);
                    updateStatus("Preview restart failed - exit and reopen");
                } finally {
                    capturing = false;
                    clearCaptureShutterListener();
                    resumePreviewTracking();
                    if (captureSucceeded[0] && (queuedShutterPresses > 0 || shutterHeld)) {
                        scheduleNextShutterCapture();
                    }
                }
            }
        };
        final Runnable captureTimeout = new Runnable() {
            public void run() {
                if (captureId != captureRequestSequence || !capturing || restartStarted[0]) return;
                AppLog.write(LiveViewActivity.this,
                        "CameraEx shutter callback timeout after 8000ms; stopping shutter sequence and attempting preview recovery");
                shutterHeld = false;
                shutterSequenceActive = false;
                queuedShutterPresses = 0;
                try {
                    cameraEx.cancelTakePicture();
                    AppLog.write(LiveViewActivity.this,
                            "CameraEx capture request canceled after shutter callback timeout");
                } catch (Throwable error) {
                    AppLog.writeException(LiveViewActivity.this,
                            "CameraEx capture cancel after timeout failed", error);
                }
                restartPreview.run();
            }
        };

        final Runnable takePictureRequest = new Runnable() {
            public void run() {
                if (captureId != captureRequestSequence || !capturing
                        || cameraEx == null || normalCamera != captureCamera) return;
                try {
                    captureCamera.setPreviewCallback(null);
                    AppLog.write(LiveViewActivity.this,
                            "Physical shutter pressed: calling CameraEx.burstableTakePicture");
                    cameraEx.setShutterListener(new CameraEx.ShutterListener() {
                        public void onShutter(final int status, CameraEx source) {
                            if (source != cameraEx || captureId != captureRequestSequence) return;
                            handler.post(new Runnable() {
                                public void run() {
                                    if (captureId != captureRequestSequence || !capturing
                                            || restartStarted[0] || shutterCallbackReceived[0]) return;
                                    shutterCallbackReceived[0] = true;
                                    captureSucceeded[0] = status == 0;
                                    AppLog.write(LiveViewActivity.this,
                                            "CameraEx shutter callback received; status=" + status);
                                    try {
                                        cameraEx.cancelTakePicture();
                                        AppLog.write(LiveViewActivity.this,
                                                "CameraEx capture request released after shutter callback");
                                    } catch (Throwable error) {
                                        captureSucceeded[0] = false;
                                        AppLog.writeException(LiveViewActivity.this,
                                                "CameraEx capture request release failed", error);
                                    }
                                    handler.removeCallbacks(captureTimeout);
                                    handler.postDelayed(restartPreview, 1000L);
                                }
                            });
                        }
                    });
                    cameraEx.burstableTakePicture();
                    previewStarted = false;
                    handler.postDelayed(captureTimeout, 8000L);
                } catch (Throwable error) {
                    handler.removeCallbacks(captureTimeout);
                    restartStarted[0] = true;
                    capturing = false;
                    clearCaptureShutterListener();
                    AppLog.writeException(LiveViewActivity.this, "Capture request failed", error);
                    try {
                        cameraEx.cancelTakePicture();
                    } catch (Throwable cancelError) {
                        AppLog.writeException(LiveViewActivity.this,
                                "CameraEx capture cleanup after request failure failed", cancelError);
                    }
                    shutterHeld = false;
                    shutterSequenceActive = false;
                    queuedShutterPresses = 0;
                    updateStatus("Capture failed: " + error.getClass().getSimpleName());
                    try {
                        captureCamera.setPreviewCallback(shutterSequenceActive ? null
                                : (previewLumaSupported ? sharpnessPreviewCallback : null));
                        captureCamera.startPreview();
                        previewStarted = true;
                        if (shutterSequenceActive) {
                            nextCaptureAllowedAt = SystemClock.uptimeMillis()
                                    + SHUTTER_PREVIEW_SETTLE_MS;
                            AppLog.write(LiveViewActivity.this,
                                    "Preview recovery started; delaying next shutter request by "
                                    + SHUTTER_PREVIEW_SETTLE_MS + "ms");
                        }
                        resumePreviewTracking();
                    } catch (Throwable restartError) {
                        AppLog.writeException(LiveViewActivity.this,
                                "Preview recovery after capture request failure failed", restartError);
                    }
                }
            }
        };

        // CameraEx magnification is asynchronous on this body. Do not issue the
        // next still request until the native listener confirms the full-frame state.
        if (magnified && cameraEx != null) {
            pendingCaptureAfterMagnificationStop = takePictureRequest;
            magnificationStopTimeout = new Runnable() {
                public void run() {
                    final Runnable pendingCapture = pendingCaptureAfterMagnificationStop;
                    if (pendingCapture == null) return;
                    pendingCaptureAfterMagnificationStop = null;
                    magnificationStopTimeout = null;
                    clearMagnificationState();
                    AppLog.write(LiveViewActivity.this,
                            "Magnification-off callback not received within 900ms; continuing with fallback");
                    handler.postDelayed(pendingCapture, 150L);
                }
            };
            handler.postDelayed(magnificationStopTimeout, 900L);
            try {
                AppLog.write(this,
                        "Requesting native magnification stop; waiting for disabled callback before capture");
                cameraEx.stopPreviewMagnification();
            } catch (Throwable error) {
                handler.removeCallbacks(magnificationStopTimeout);
                magnificationStopTimeout = null;
                pendingCaptureAfterMagnificationStop = null;
                clearMagnificationState();
                AppLog.write(this, "Native magnification stop failed; continuing capture: " + error);
                handler.postDelayed(takePictureRequest, 150L);
            }
        } else {
            clearMagnificationState();
            takePictureRequest.run();
        }
    }

    private void scheduleNextShutterCapture() {
        if (nextShutterCapture != null) return;
        nextShutterCapture = new Runnable() {
            public void run() {
                nextShutterCapture = null;
                if (!resumed || capturing || !previewStarted || cameraEx == null || normalCamera == null
                        || (queuedShutterPresses == 0 && !shutterHeld)) return;
                long remaining = nextCaptureAllowedAt - SystemClock.uptimeMillis();
                if (remaining > 0L) {
                    AppLog.write(LiveViewActivity.this,
                            "Deferring next shutter request; A7 preview still settling for "
                            + remaining + "ms");
                    nextShutterCapture = this;
                    handler.postDelayed(this, remaining);
                    return;
                }
                if (queuedShutterPresses > 0) {
                    queuedShutterPresses--;
                    AppLog.write(LiveViewActivity.this,
                            "Starting queued shutter press; remaining queued=" + queuedShutterPresses);
                    capture();
                } else if (shutterHeld) {
                    AppLog.write(LiveViewActivity.this,
                            "Shutter remains held; starting next continuous frame");
                    capture();
                }
            }
        };
        long remaining = nextCaptureAllowedAt - SystemClock.uptimeMillis();
        long delay = Math.max(700L, remaining);
        AppLog.write(this, "Next burst frame scheduled in " + delay
                + "ms (minimum preview-ready interval=" + SHUTTER_PREVIEW_SETTLE_MS + "ms)");
        handler.postDelayed(nextShutterCapture, delay);
    }

    private void requestShutterCapture() {
        shutterSequenceActive = true;
        manualOverride = true;
        long remaining = nextCaptureAllowedAt - SystemClock.uptimeMillis();
        if (capturing || !previewStarted || remaining > 0L) {
            queuedShutterPresses++;
            AppLog.write(this, "Shutter press queued; capturing=" + capturing
                    + " previewStarted=" + previewStarted + " previewSettleRemainingMs="
                    + Math.max(0L, remaining) + " queued=" + queuedShutterPresses);
            if (!capturing && previewStarted) scheduleNextShutterCapture();
            return;
        }
        capture();
    }

    private void stopPreviewOnly() {
        handler.removeCallbacks(previewSequenceFallback);
        stopSonyPreviewReader();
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
        handler.removeCallbacks(previewSequenceFallback);
        captureRequestSequence++;
        if (nextShutterCapture != null) handler.removeCallbacks(nextShutterCapture);
        nextShutterCapture = null;
        nextCaptureAllowedAt = 0L;
        shutterHeld = false;
        shutterSequenceActive = false;
        queuedShutterPresses = 0;
        if (magnificationStopTimeout != null) handler.removeCallbacks(magnificationStopTimeout);
        magnificationStopTimeout = null;
        pendingCaptureAfterMagnificationStop = null;
        stopSonyPreviewReader();
        if (cameraEx != null) {
            if (capturing) {
                try {
                    cameraEx.cancelTakePicture();
                } catch (Throwable error) {
                    AppLog.writeException(this, "CameraEx capture cancel during release failed", error);
                }
            }
            clearCaptureShutterListener();
            if (autoPictureReviewControl != null) {
                if (cameraPictureReviewTimeSaved) {
                    try {
                        autoPictureReviewControl.setPictureReviewTime(cameraPictureReviewTime);
                    } catch (Throwable error) {
                        AppLog.write(this, "Could not restore native picture review time: " + error);
                    }
                }
                try {
                    cameraEx.setAutoPictureReviewControl(null);
                } catch (Throwable error) {
                    AppLog.write(this, "Could not release native picture review control: " + error);
                }
            }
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
        autoPictureReviewControl = null;
        cameraPictureReviewTimeSaved = false;
        previewStarted = false;
        faceDetectionStarted = false;
        magnified = false;
        capturing = false;
        currentEye = null;
        leftEyePoint = rightEyePoint = null;
        sharpnessEye = null;
        leftSharpness.reset();
        rightSharpness.reset();
        updateEyeOverlay();
    }

    private static Point copyPoint(Point point) {
        return point == null ? null : new Point(point.x, point.y);
    }

    private SharpnessMeter selectedSharpnessMeter() {
        Point selected = currentEye;
        if (leftEyePoint == null) return rightEyePoint == null ? null : rightSharpness;
        if (rightEyePoint == null) return leftSharpness;
        if (selected == null) return leftSharpness;
        long leftDx = (long) selected.x - leftEyePoint.x;
        long leftDy = (long) selected.y - leftEyePoint.y;
        long rightDx = (long) selected.x - rightEyePoint.x;
        long rightDy = (long) selected.y - rightEyePoint.y;
        return leftDx * leftDx + leftDy * leftDy <= rightDx * rightDx + rightDy * rightDy
                ? leftSharpness : rightSharpness;
    }

    /**
     * Prefer the current camera AF area. Android Camera.Area coordinates are
     * normalized to -1000..1000, which is the coordinate space used by
     * CameraEx.setPreviewMagnification. If this body/mode does not expose AF
     * areas (e.g. manual focus), fall back to EyeFocus's current selected eye.
     */
    private Point findFocusedAreaTarget() {
        if (normalCamera != null) {
            try {
                List focusAreas = normalCamera.getParameters().getFocusAreas();
                Camera.Area bestArea = null;
                int bestWeight = Integer.MIN_VALUE;
                if (focusAreas != null) {
                    for (int i = 0; i < focusAreas.size(); i++) {
                        Object item = focusAreas.get(i);
                        if (!(item instanceof Camera.Area)) continue;
                        Camera.Area area = (Camera.Area) item;
                        if (area.rect == null) continue;
                        if (bestArea == null || area.weight > bestWeight) {
                            bestArea = area;
                            bestWeight = area.weight;
                        }
                    }
                }
                if (bestArea != null) {
                    Point center = new Point(
                            EyeFocusSettings.clamp(bestArea.rect.centerX(), -1000, 1000),
                            EyeFocusSettings.clamp(bestArea.rect.centerY(), -1000, 1000));
                    AppLog.write(this, "AF/MF using camera AF area rect=" + bestArea.rect
                            + " weight=" + bestArea.weight + " center=" + center);
                    return center;
                }
                AppLog.write(this, "AF/MF: camera reports no active AF areas; falling back to tracked eye");
            } catch (Throwable error) {
                AppLog.write(this, "AF/MF: camera AF area query unavailable; using tracked eye: " + error);
            }
        }

        Point selected = copyPoint(currentEye);
        if (selected != null) return selected;

        Point left = copyPoint(leftEyePoint);
        Point right = copyPoint(rightEyePoint);
        if (eyeSelection == EyeFocusSettings.EYE_LEFT && left != null) return left;
        if (eyeSelection == EyeFocusSettings.EYE_RIGHT && right != null) return right;
        if (left != null && right == null) return left;
        if (right != null && left == null) return right;
        return null;
    }

    private void jumpToFocusedArea() {
        if (!resumed || cameraMenuOpen || cameraEx == null || !previewStarted
                || capturing || shutterSequenceActive) {
            return;
        }

        Point target = findFocusedAreaTarget();
        if (target == null) {
            AppLog.write(this, "AF/MF focus-jump requested, but no face/eye target is available");
            updateStatus("No eye target yet - waiting for face detection");
            return;
        }

        int level = magnified ? selectedMagnificationLevel : getSelectedLevel();
        if (level == 0) {
            AppLog.write(this, "AF/MF focus-jump requested, but no native magnification level is available");
            updateStatus("Native magnification is unavailable");
            return;
        }

        // AF/MF is an explicit focus-area jump. Hold the camera's AF point in
        // the magnifier until ENTER resumes face/eye tracking.
        manualOverride = true;
        currentEye = copyPoint(target);
        sharpnessEye = copyPoint(target);
        smoothedEye = copyPoint(target);
        AppLog.write(this, "AF/MF focus jump requested: target=(" + target.x + "," + target.y + ")"
                + " auto=" + runtimeAutoEnabled
                + " alreadyMagnified=" + magnified
                + " level=" + level
                + " leftScore=" + scoreText(leftSharpness)
                + " rightScore=" + scoreText(rightSharpness));
        if (magnified) {
            setMagnificationPosition(target.x, target.y);
        } else {
            startMagnification(target.x, target.y);
        }

        updateEyeOverlay();
        updateStatus("AF area magnified - ENTER resumes eye tracking");
    }

    private void updateEyeOverlay() {
        if (eyeOverlay != null) {
            SharpnessMeter selected = selectedSharpnessMeter();
            eyeOverlay.setTargets(leftEyePoint, rightEyePoint, currentEye, magnified,
                    manualOverride, magnifierX, magnifierY, magnificationFactor,
                    leftSharpness.available, leftSharpness.good, leftSharpness.score,
                    rightSharpness.available, rightSharpness.good, rightSharpness.score,
                    selected != null && selected.available,
                    selected != null && selected.good,
                    selected == null ? 0.0f : selected.score);
        }
    }

    private String previewFormatName() {
        if (previewFormat == ImageFormat.NV21) return "NV21";
        if (previewFormat == ImageFormat.YV12) return "YV12";
        if (previewFormat == ImageFormat.YUY2) return "YUY2";
        return "format-" + previewFormat;
    }

    /** Android callback fallback; CameraSequence is preferred on bodies that omit this callback. */
    private int calculateSharpness(byte[] frame, Point eye, boolean zoomed) {
        int width = previewWidth;
        int height = previewHeight;
        if (width < 32 || height < 32 || frame == null || eye == null) return -1;

        int pixelStride = previewFormat == ImageFormat.YUY2 ? 2 : 1;
        int rowStride;
        if (previewFormat == ImageFormat.YV12) rowStride = (width + 15) & ~15;
        else if (previewFormat == ImageFormat.YUY2) rowStride = width * 2;
        else if (previewFormat == ImageFormat.NV21) rowStride = width;
        else return -1;
        if (frame.length < rowStride * height) return -1;

        int centerX = zoomed ? width / 2
                : (int) (((long) (eye.x + 1000) * width) / 2000L);
        int centerY = zoomed ? height / 2
                : (int) (((long) (eye.y + 1000) * height) / 2000L);
        centerX = EyeFocusSettings.clamp(centerX, 2, width - 3);
        centerY = EyeFocusSettings.clamp(centerY, 2, height - 3);
        int radiusX = Math.max(8, Math.min(18, width / 35));
        int radiusY = Math.max(8, Math.min(18, height / 35));
        int left = Math.max(1, centerX - radiusX);
        int right = Math.min(width - 2, centerX + radiusX);
        int top = Math.max(1, centerY - radiusY);
        int bottom = Math.min(height - 2, centerY + radiusY);
        long energy = 0L;
        int count = 0;
        for (int y = top + 1; y < bottom - 1; y += 2) {
            int row = y * rowStride;
            for (int x = left + 1; x < right - 1; x += 2) {
                int index = row + x * pixelStride;
                int gx = (frame[index + pixelStride] & 0xff)
                        - (frame[index - pixelStride] & 0xff);
                int gy = (frame[index + rowStride] & 0xff)
                        - (frame[index - rowStride] & 0xff);
                energy += (long) gx * gx + (long) gy * gy;
                count++;
            }
        }
        return count == 0 ? -1 : (int) (energy / count);
    }

    private static int luminance(int color) {
        int red = (color >> 16) & 0xff;
        int green = (color >> 8) & 0xff;
        int blue = color & 0xff;
        return (red * 77 + green * 150 + blue * 29) >> 8;
    }

    private int calculateSharpness(Bitmap frame, Point eye) {
        if (frame == null || eye == null) return -1;
        int width = frame.getWidth();
        int height = frame.getHeight();
        if (width < 32 || height < 32) return -1;

        int centerX = (int) (((long) (eye.x + 1000) * width) / 2000L);
        int centerY = (int) (((long) (eye.y + 1000) * height) / 2000L);
        centerX = EyeFocusSettings.clamp(centerX, 2, width - 3);
        centerY = EyeFocusSettings.clamp(centerY, 2, height - 3);

        int radiusX = Math.max(8, Math.min(18, width / 35));
        int radiusY = Math.max(8, Math.min(18, height / 35));
        int left = Math.max(1, centerX - radiusX);
        int right = Math.min(width - 2, centerX + radiusX);
        int top = Math.max(1, centerY - radiusY);
        int bottom = Math.min(height - 2, centerY + radiusY);

        long energy = 0L;
        int count = 0;
        for (int y = top + 1; y < bottom - 1; y += 2) {
            for (int x = left + 1; x < right - 1; x += 2) {
                int gx = luminance(frame.getPixel(x + 1, y))
                        - luminance(frame.getPixel(x - 1, y));
                int gy = luminance(frame.getPixel(x, y + 1))
                        - luminance(frame.getPixel(x, y - 1));
                energy += (long) gx * gx + (long) gy * gy;
                count++;
            }
        }
        return count == 0 ? -1 : (int) (energy / count);
    }

    private void updateSharpnessMeter(SharpnessMeter meter, float score,
                                      Point anchor, long now, String eyeName) {
        boolean wasGood = meter.good;
        meter.update(score, anchor, now);
        if (wasGood != meter.good) {
            AppLog.write(this, "Sharpness state changed: eye=" + eyeName
                    + " state=" + (meter.good ? "GREEN" : "AMBER")
                    + " score=" + score + " floor=" + MIN_SHARPNESS_SCORE
                    + " relativeThreshold=" + SHARP_RELATIVE_THRESHOLD);
        }
    }

    private static String scoreText(SharpnessMeter meter) {
        return meter != null && meter.available ? String.valueOf((int) meter.score) : "--";
    }

    private void updateStatus(String message) {
        lastStatusMessage = message;
        SharpnessMeter selected = selectedSharpnessMeter();
        String focusText;
        if (magnified && selected != null) {
            focusText = "FOCUS " + scoreText(selected)
                    + (selected.available ? (selected.good ? " SHARP" : " ADJUST") : " TRACKING");
        } else {
            focusText = "L " + scoreText(leftSharpness) + "  R " + scoreText(rightSharpness);
        }
        String holdText = eyeLossHoldSeconds == 0 ? "HOLD: UNTIL SHUTTER"
                : "HOLD: " + eyeLossHoldSeconds + "s";
        String previewText = previewCallbackSeen ? "ANDROID PREVIEW"
                : (previewSequenceFrameSeen ? "SONY PREVIEW"
                : (previewSequenceFailed ? "PREVIEW DATA UNAVAILABLE" : "WAITING FOR PREVIEW DATA"));
        final String controls = shutterSequenceActive
                ? "SHUTTER: photo  |  HOLD: burst  |  RELEASE: stop"
                : "FN Auto  AF/MF Focus  ENTER Track  PLAY Photo  SHUTTER Shoot";
        final String controlsOrInput = lastInputTrace.length() == 0
                ? controls : "INPUT " + lastInputTrace;
        final String text = message + "\n" + focusText + "  " + holdText
                + "  |  " + previewText + "\n" + controlsOrInput;
        if (statusView != null) statusView.setText(text);
    }

    private static String formatFactor(int ratio) {
        return String.format(java.util.Locale.US, "%.1fx", ratio / 100.0);
    }

    private boolean isKey(KeyEvent event, int scalarCode, int androidCode) {
        return event.getScanCode() == scalarCode || event.getKeyCode() == scalarCode
                || (androidCode >= 0 && event.getKeyCode() == androidCode);
    }

    private boolean isPlaybackKey(KeyEvent event) {
        return event.getScanCode() == SonyAppInfo.SCAN_CODE_PLAYBACK
                || isKey(event, ScalarInput.ISV_KEY_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY)
                || isKey(event, ScalarInput.ISV_KEY_IR_PLAY, -1)
                || isKey(event, ScalarInput.ISV_KEY_PREVIEW, -1)
                || event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
    }

    private boolean isAfMfKey(KeyEvent event) {
        if (event == null) return false;
        for (int i = 0; i < AF_MF_INPUT_CODES.length; i++) {
            if (isKey(event, AF_MF_INPUT_CODES[i], -1)) return true;
        }
        return isAfMfInputCode(event.getScanCode()) || isAfMfInputCode(event.getKeyCode());
    }

    private boolean isAfMfInputCode(int code) {
        for (int i = 0; i < AF_MF_INPUT_CODES.length; i++) {
            if (AF_MF_INPUT_CODES[i] == code) return true;
        }
        return isAfMfInputName(scalarProbeNames.get(Integer.valueOf(code)));
    }

    private boolean isAfMfInputName(String name) {
        return name != null && (name.indexOf("ISV_KEY_AFMF") >= 0
                || name.indexOf("ISV_KEY_AEL_AFMF") >= 0
                || name.indexOf("ISV_KEY_BODY_AFMF") >= 0
                || name.indexOf("ISV_KEY_SLI_AF_MF") >= 0
                || name.indexOf("ISV_KEY_AF_MF_MODE") >= 0);
    }

    /** Discover the physical keys exposed by this specific camera and firmware. */
    private void discoverScalarKeys() {
        scalarProbeReady = true;
        TreeMap<Integer, StringBuilder> discovered = new TreeMap<Integer, StringBuilder>();
        try {
            Field[] fields = ScalarInput.class.getFields();
            for (int i = 0; i < fields.length; i++) {
                Field field = fields[i];
                String name = field.getName();
                if (!name.startsWith("ISV_KEY_") || "ISV_KEY_UNKNOWN".equals(name)
                        || field.getType() != Integer.TYPE
                        || !Modifier.isStatic(field.getModifiers())) continue;
                int code = field.getInt(null);
                Integer key = Integer.valueOf(code);
                StringBuilder names = discovered.get(key);
                if (names == null) {
                    names = new StringBuilder();
                    discovered.put(key, names);
                } else {
                    names.append(",");
                }
                names.append(name);
            }
        } catch (Throwable error) {
            AppLog.writeException(this, "ScalarInput capability discovery failed", error);
            return;
        }

        StringBuilder afCandidates = new StringBuilder();
        int validCount = 0;
        for (Map.Entry<Integer, StringBuilder> entry : discovered.entrySet()) {
            int code = entry.getKey().intValue();
            String name = entry.getValue().toString();
            KeyStatus status = null;
            try {
                status = ScalarInput.getKeyStatus(code);
            } catch (Throwable ignored) {
            }
            if (status == null || status.valid != ScalarInput.VALID) continue;

            scalarProbeCodes.add(Integer.valueOf(code));
            scalarProbeNames.put(Integer.valueOf(code), name);
            if (status.status == ScalarInput.STATUS_ON) {
                scalarProbeStates.put(Integer.valueOf(code), Boolean.TRUE);
            } else if (status.status == ScalarInput.STATUS_OFF) {
                scalarProbeStates.put(Integer.valueOf(code), Boolean.FALSE);
            }
            validCount++;
            if (isAfMfInputName(name)) {
                if (afCandidates.length() > 0) afCandidates.append(" | ");
                afCandidates.append(name).append("=").append(code)
                        .append(status.status == ScalarInput.STATUS_ON ? "(ON)" : "(OFF)");
            }
        }
        AppLog.write(this, "ScalarInput hardware probe ready: validKeys=" + validCount
                + " AF/MF candidates=" + (afCandidates.length() == 0 ? "none reported valid" : afCandidates));
    }

    private void handleScalarKeyTransition(int code, boolean down) {
        String name = scalarProbeNames.get(Integer.valueOf(code));
        if (name == null) name = "UNKNOWN";
        lastInputTrace = (down ? "DOWN " : "UP ") + name + " #" + code;
        AppLog.write(this, "ScalarInput key transition: " + lastInputTrace);
        if (isAfMfInputName(name)) {
            if (down) {
                if (!polledAfMfPressed) {
                    polledAfMfPressed = true;
                    if (!photoViewerOpening && !cameraMenuOpen && !capturing
                            && !shutterSequenceActive && cameraEx != null && previewStarted) {
                        AppLog.write(this, "AF/MF input confirmed from discovered key "
                                + name + " (#" + code + "); requesting focus-area magnification");
                        jumpToFocusedArea();
                    } else {
                        AppLog.write(this, "AF/MF input discovered, but Live View is not ready to magnify");
                    }
                }
            } else {
                polledAfMfPressed = false;
            }
        }
        updateStatus(lastStatusMessage);
    }

    private final Runnable scalarKeyProbeMonitor = new Runnable() {
        public void run() {
            if (!resumed || isFinishing()) return;
            if (!scalarProbeReady) discoverScalarKeys();
            for (int i = 0; i < scalarProbeCodes.size(); i++) {
                Integer key = scalarProbeCodes.get(i);
                KeyStatus status = null;
                try {
                    status = ScalarInput.getKeyStatus(key.intValue());
                } catch (Throwable ignored) {
                }
                if (status == null || status.valid != ScalarInput.VALID
                        || (status.status != ScalarInput.STATUS_ON
                        && status.status != ScalarInput.STATUS_OFF)) continue;
                boolean down = status.status == ScalarInput.STATUS_ON;
                Boolean previous = scalarProbeStates.get(key);
                if (previous == null) {
                    scalarProbeStates.put(key, Boolean.valueOf(down));
                } else if (previous.booleanValue() != down) {
                    scalarProbeStates.put(key, Boolean.valueOf(down));
                    handleScalarKeyTransition(key.intValue(), down);
                }
            }
            handler.postDelayed(this, 100L);
        }
    };

    private int getPressedAfMfInputCode() {
        for (int i = 0; i < AF_MF_INPUT_CODES.length; i++) {
            int code = AF_MF_INPUT_CODES[i];
            if (isScalarKeyPressed(code)) return code;
        }
        return -1;
    }

    private boolean isAfMfPressed() {
        return getPressedAfMfInputCode() >= 0;
    }

    private boolean isEnter(KeyEvent event) {
        return isKey(event, ScalarInput.ISV_KEY_ENTER, KeyEvent.KEYCODE_ENTER)
                || event.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER;
    }

    private void openPhotoViewer() {
        if (photoViewerOpening || cameraMenuOpen || capturing
                || shutterSequenceActive || shutterHeld) return;
        photoViewerOpening = true;
        photoReviewReturnPending = true;
        AppLog.write(this, "Opening latest captured-photo viewer from PLAY button");
        try {
            startActivity(new Intent(this, PhotoViewerActivity.class));
        } catch (Throwable error) {
            photoViewerOpening = false;
            photoReviewReturnPending = false;
            AppLog.writeException(this, "Could not open last-photo viewer", error);
        }
    }

    private final Runnable captureKeyMonitor = new Runnable() {
        public void run() {
            if (!resumed || isFinishing()) return;
            if (shutterHeld && isScalarKeyKnownReleased(ScalarInput.ISV_KEY_S2)) {
                shutterHeld = false;
                AppLog.write(LiveViewActivity.this,
                        "Shutter key-status polling detected release; continuous capture will stop");
            }
            if (shutterHeld) handler.postDelayed(this, 80L);
        }
    };

    private final Runnable playbackKeyMonitor = new Runnable() {
        public void run() {
            if (!resumed || isFinishing()) return;
            boolean pressed = isPlaybackKeyPressed();
            if (pressed && !polledPlaybackKeyPressed && !photoViewerOpening
                    && !cameraMenuOpen && !capturing && !shutterSequenceActive) {
                AppLog.write(LiveViewActivity.this,
                        "PLAY detected through ScalarInput key-status polling");
                openPhotoViewer();
            }

            polledPlaybackKeyPressed = pressed;
            handler.postDelayed(this, 80L);
        }
    };

    private void confirmExitFromLiveView() {
        exitConfirmationShowing = true;
        AppExit.confirmExit(this, new Runnable() {
            public void run() {
                exitConfirmed = true;
                AppExit.requestExitWhenMainResumes();
                finish();
            }
        }, new Runnable() {
            public void run() {
                exitConfirmationShowing = false;
            }
        });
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

    private boolean isScalarKeyKnownReleased(int scalarKey) {
        try {
            KeyStatus status = ScalarInput.getKeyStatus(scalarKey);
            return status != null && status.valid == ScalarInput.VALID
                    && status.status != ScalarInput.STATUS_ON;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void traceRawKeyEvent(KeyEvent event) {
        if (event == null || event.getRepeatCount() != 0) return;
        int scanCode = event.getScanCode();
        int keyCode = event.getKeyCode();
        String name = scalarProbeNames.get(Integer.valueOf(scanCode));
        if (name == null) name = scalarProbeNames.get(Integer.valueOf(keyCode));
        String action = event.getAction() == KeyEvent.ACTION_DOWN ? "DOWN" : "UP";
        lastInputTrace = "EVENT " + action + " key=" + keyCode + " scan=" + scanCode
                + (name == null ? "" : " " + name);
        AppLog.write(this, "Android KeyEvent " + action + " keyCode=" + keyCode
                + " scanCode=" + scanCode + " repeat=" + event.getRepeatCount()
                + (name == null ? "" : " name=" + name));
        updateStatus(lastStatusMessage);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null && event.getAction() != KeyEvent.ACTION_MULTIPLE) {
            traceRawKeyEvent(event);
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (isKey(event, ScalarInput.ISV_KEY_MENU, KeyEvent.KEYCODE_MENU)
                    || isKey(event, ScalarInput.ISV_KEY_SK1, -1)
                    || isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                    || isKey(event, ScalarInput.ISV_KEY_SK2, -1)
                    || isKey(event, ScalarInput.ISV_KEY_S1_1, -1)
                    || isKey(event, ScalarInput.ISV_KEY_S1_2, -1)
                    || isKey(event, ScalarInput.ISV_KEY_S2, KeyEvent.KEYCODE_CAMERA)
                    || isPlaybackKey(event)
                    || isAfMfKey(event)
                    || isKey(event, ScalarInput.ISV_KEY_FN, -1)
                    || isKey(event, ScalarInput.ISV_KEY_ENTER, KeyEvent.KEYCODE_ENTER)
                    || isKey(event, ScalarInput.ISV_KEY_LEFT, KeyEvent.KEYCODE_DPAD_LEFT)
                    || isKey(event, ScalarInput.ISV_KEY_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT)
                    || isKey(event, ScalarInput.ISV_KEY_UP, KeyEvent.KEYCODE_DPAD_UP)
                    || isKey(event, ScalarInput.ISV_KEY_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)
                    || event.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER) {
                return onKeyDown(event.getKeyCode(), event);
            }
        } else if (event.getAction() == KeyEvent.ACTION_UP && isAfMfKey(event)) {
            polledAfMfPressed = false;
            return true;
        } else if (event.getAction() == KeyEvent.ACTION_UP
                && (isKey(event, ScalarInput.ISV_KEY_S1_1, -1)
                || isKey(event, ScalarInput.ISV_KEY_S1_2, -1))) {
            return true;
        } else if (event.getAction() == KeyEvent.ACTION_UP
                && (isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1))) {
            if (cameraMenuOpen) return super.dispatchKeyEvent(event);
            return onKeyUp(event.getKeyCode(), event);
        } else if (event.getAction() == KeyEvent.ACTION_UP
                && isKey(event, ScalarInput.ISV_KEY_S2, KeyEvent.KEYCODE_CAMERA)) {
            shutterHeld = false;
            handler.removeCallbacks(captureKeyMonitor);
            shutterSequenceActive = false;
            manualOverride = false;
            AppLog.write(this, "Shutter released; continuous capture will stop after the current frame");
            resumePreviewTracking();
            return true;
        } else if (event.getAction() == KeyEvent.ACTION_UP && isEnter(event)) {
            if (cameraMenuOpen) return super.dispatchKeyEvent(event);
            return onKeyUp(event.getKeyCode(), event);
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isKey(event, ScalarInput.ISV_KEY_MENU, KeyEvent.KEYCODE_MENU)
                || isKey(event, ScalarInput.ISV_KEY_SK1, -1)) {
            if (event.getRepeatCount() == 0) {
                cameraMenuOpen = !cameraMenuOpen;
                if (cameraMenuOpen) {
                    if (magnified) stopMagnification("Camera menu opened");
                    if (eyeOverlay != null) eyeOverlay.setVisibility(View.INVISIBLE);
                    if (statusView != null) statusView.setVisibility(View.INVISIBLE);
                    AppLog.write(this, "Camera MENU opened; directional and camera keys pass through");
                } else {
                    if (eyeOverlay != null) eyeOverlay.setVisibility(View.VISIBLE);
                    if (statusView != null) statusView.setVisibility(View.VISIBLE);
                    updateEyeOverlay();
                    updateStatus(lastStatusMessage);
                    AppLog.write(this, "Camera MENU closed; EyeFocus controls resumed");
                    if (runtimeAutoEnabled && currentEye != null) trackEye(currentEye);
                }
            }
            // Let the camera firmware draw and operate its native menu.
            return super.onKeyDown(keyCode, event);
        }
        if (cameraMenuOpen) return super.onKeyDown(keyCode, event);
        if (isPlaybackKey(event)) {
            if (event.getRepeatCount() == 0) openPhotoViewer();
            return true;
        }
        if (isAfMfKey(event)) {
            if (event.getRepeatCount() == 0) {
                polledAfMfPressed = true;
                AppLog.write(this, "AF/MF detected through KeyEvent: keyCode="
                        + event.getKeyCode() + " scanCode=" + event.getScanCode());
                jumpToFocusedArea();
            }
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1)) {
            if (event.getRepeatCount() == 0) deletePressed = true;
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_S1_1, -1)
                || isKey(event, ScalarInput.ISV_KEY_S1_2, -1)) {
            // Do not invoke autofocus: EyeFocus is deliberately a manual-focus assistant.
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_S2, KeyEvent.KEYCODE_CAMERA)) {
            if (event.getRepeatCount() == 0) {
                shutterHeld = true;
                handler.removeCallbacks(captureKeyMonitor);
                handler.postDelayed(captureKeyMonitor, 80L);
                AppLog.write(this, "Shutter pressed; entering full-frame capture sequence");
                requestShutterCapture();
            }
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_FN, -1)) {
            if (event.getRepeatCount() == 0) toggleAuto();
            return true;
        }
        if (isEnter(event)) {
            if (event.getRepeatCount() == 0) enterPressed = true;
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_LEFT, KeyEvent.KEYCODE_DPAD_LEFT)) {
            if (event.getRepeatCount() == 0) moveMagnifier(-1, 0);
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_RIGHT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (event.getRepeatCount() == 0) moveMagnifier(1, 0);
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_UP, KeyEvent.KEYCODE_DPAD_UP)) {
            if (event.getRepeatCount() == 0) moveMagnifier(0, -1);
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)) {
            if (event.getRepeatCount() == 0) moveMagnifier(0, 1);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (isEnter(event)) {
            if (enterPressed) {
                enterPressed = false;
                toggleEnterAction();
            }
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1)) {
            if (deletePressed) {
                deletePressed = false;
                if (AppExit.registerDeletePress()) {
                    confirmExitFromLiveView();
                } else {
                    finish();
                }
            }
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }
}
