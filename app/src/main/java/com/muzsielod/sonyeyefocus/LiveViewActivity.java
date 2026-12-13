package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.Rect;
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
import android.util.Pair;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.sony.scalar.hardware.CameraEx;
import com.sony.scalar.hardware.CameraSequence;
import com.sony.scalar.hardware.DeviceBuffer;
import com.sony.scalar.hardware.DeviceMemory;
import com.sony.scalar.meta.FaceInfo;
import com.sony.scalar.sysutil.KeyStatus;
import com.sony.scalar.sysutil.ScalarInput;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public final class LiveViewActivity extends Activity implements SurfaceHolder.Callback {
    private static final long SHARPNESS_SAMPLE_INTERVAL_MS = 180L;
    // Tenengrad is mean squared luminance-gradient energy. The former 500-point
    // floor was too high for the compressed low-resolution Sony preview frames.
    private static final float MIN_SHARPNESS_SCORE = 35.0f;
    private static final float SHARP_RELATIVE_THRESHOLD = 0.90f;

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

    /** Filters short-lived FaceInfo coordinate jitter without changing Sony detection. */
    private static final class EyePointFilter {
        private Point filtered;
        private Point pendingJump;
        private long lastAt;

        synchronized Point update(Point raw, long now, float baseAlpha) {
            if (raw == null) {
                filtered = null;
                pendingJump = null;
                lastAt = 0L;
                return null;
            }
            if (filtered == null || lastAt == 0L) {
                filtered = copy(raw);
                pendingJump = null;
                lastAt = now;
                return copy(filtered);
            }
            long elapsed = Math.max(1L, Math.min(500L, now - lastAt));
            int dx = raw.x - filtered.x;
            int dy = raw.y - filtered.y;
            double distance = Math.sqrt((double) dx * dx + (double) dy * dy);
            // Reject isolated coordinate spikes. Accept a genuine large movement only
            // after the next FaceInfo sample confirms approximately the same location.
            double jumpLimit = Math.max(115.0, 900.0 * elapsed / 1000.0);
            if (distance > jumpLimit) {
                if (pendingJump == null
                        || Math.abs(raw.x - pendingJump.x) > 85
                        || Math.abs(raw.y - pendingJump.y) > 85) {
                    pendingJump = copy(raw);
                    lastAt = now;
                    return copy(filtered);
                }
                filtered = copy(raw);
                pendingJump = null;
                lastAt = now;
                return copy(filtered);
            }
            pendingJump = null;
            float alpha = baseAlpha;
            if (distance > 55.0) alpha = Math.min(0.82f, alpha + 0.18f);
            filtered.x += Math.round(dx * alpha);
            filtered.y += Math.round(dy * alpha);
            lastAt = now;
            return copy(filtered);
        }

        synchronized void reset() {
            filtered = null;
            pendingJump = null;
            lastAt = 0L;
        }

        private static Point copy(Point point) {
            return point == null ? null : new Point(point.x, point.y);
        }
    }

    private final Handler handler = new Handler();

    // Keep at most one pending face update. New Sony callbacks replace older
    // pending data while the main thread is busy, avoiding a stale callback backlog.
    private final Object faceUpdateLock = new Object();
    private FaceInfo[] latestPendingFaces;
    private boolean hasPendingFaceUpdate;
    private boolean faceProcessorQueued;

    private final Runnable faceProcessor = new Runnable() {
        public void run() {
            FaceInfo[] latest;
            synchronized (faceUpdateLock) {
                if (!hasPendingFaceUpdate) {
                    faceProcessorQueued = false;
                    return;
                }
                latest = latestPendingFaces;
                latestPendingFaces = null;
                hasPendingFaceUpdate = false;
            }
            long startedAt = SystemClock.uptimeMillis();
            processFaces(latest);
            if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordFaceProcessed(
                    SystemClock.uptimeMillis() - startedAt);
            synchronized (faceUpdateLock) {
                if (hasPendingFaceUpdate) {
                    handler.post(this);
                } else {
                    faceProcessorQueued = false;
                }
            }
        }
    };

    private void queueFaceUpdate(FaceInfo[] faces) {
        synchronized (faceUpdateLock) {
            if (hasPendingFaceUpdate && AppLog.isLoggingEnabled()) PerformanceMonitor.recordFaceCoalesced();
            latestPendingFaces = faces == null ? null : (FaceInfo[]) faces.clone();
            hasPendingFaceUpdate = true;
            if (!faceProcessorQueued) {
                faceProcessorQueued = true;
                if (!handler.post(faceProcessor)) faceProcessorQueued = false;
            }
        }
    }

    private void clearPendingFaceUpdates() {
        synchronized (faceUpdateLock) {
            latestPendingFaces = null;
            hasPendingFaceUpdate = false;
            faceProcessorQueued = false;
            handler.removeCallbacks(faceProcessor);
        }
    }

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
    // Native levels and ratios are stable for the lifetime of an open CameraEx.
    // Cache them here so face callbacks do not repeatedly query the camera API.
    private int[] magnificationNativeLevels = new int[0];
    private int[] magnificationRatios = new int[0];
    private boolean halfPressMagnificationEnabled;
    private boolean halfShutterHeld;
    private boolean polledHalfShutterPressed;
    // Ignore a one-off stale ScalarInput "pressed" value during Live View startup.
    private int halfShutterPressedPollSamples;
    // Once Android delivers S1 key events, do not let an unsynchronised ScalarInput
    // poll override those authoritative press/release transitions.
    private boolean androidHalfPressEventsSeen;
    // As with S1, Android's physical S2 down/up events take priority over
    // ScalarInput polling once this camera session has delivered the stream.
    private boolean androidFullShutterEventsSeen;
    private boolean androidS1_1Down;
    private boolean androidS1_2Down;
    private boolean magnified;
    // A timed-out Sony callback does not prove that the camera rejected the
    // request. Preserve this uncertainty until an explicit stop or state callback.
    private boolean magnificationMayBeActive;
    private boolean magnificationRequestPending;
    private int magnificationTimeoutRetries;
    private volatile long magnificationRequestStartedAt;
    private Runnable magnificationRequestTimeout;
    private int magnificationRequestSequence;
    private int magnificationChoice;
    private int selectedMagnificationLevel = -1;
    private int magnificationFactor = 100;
    private int magnifierX;
    private int magnifierY;
    private int magnifierLimit;
    private long lastMagnifierUpdateAt;
    private Point magnificationEye;
    private Point smoothedMagnificationEye;

    private int minimumShutterSpeedDenominator;
    private String autoMinShutterApplyStatus = "not applied";

    private boolean resumed;
    private boolean previewStarted;
    private boolean faceDetectionStarted;
    private boolean capturing;
    private boolean shutterSequenceActive;
    private boolean shutterHeld;
    private boolean nativeDirectShutterEnabled;
    private int nativeDirectShutterCallbackCount;
    private boolean exitConfirmationShowing;
    private boolean exitConfirmed;
    private boolean deletePressed;
    private boolean deleteLongPressed;
    private boolean loggingConfirmationShowing;

    private final Runnable deleteLongPress = new Runnable() {
        public void run() {
            if (!deletePressed || isFinishing() || cameraMenuOpen) return;
            deleteLongPressed = true;
            AppExit.resetDeleteSequence();
            loggingConfirmationShowing = true;
            LoggingSessionDialog.show(LiveViewActivity.this, new Runnable() {
                public void run() {
                    loggingConfirmationShowing = false;
                }
            });
        }
    };
    private boolean photoViewerOpening;
    private boolean photoReviewReturnPending;
    private boolean polledPlaybackKeyPressed;
    private volatile int captureRequestSequence;
    private int queuedShutterPresses;
    private Runnable nextShutterCapture;
    private Runnable pendingCaptureAfterMagnificationStop;
    private Runnable magnificationStopTimeout;
    private long nextCaptureAllowedAt;
    private static final long SHUTTER_PREVIEW_SETTLE_MS = 1200L;
    private Runnable previewSequenceRestart;
    private boolean cameraMenuOpen;

    private int eyeSelection;
    private int sensitivity;
    private int detectionMode;
    private boolean subjectLockEnabled;
    private int lockedSubjectFaceId = -1;
    private long lockedSubjectLastSeenAt;

    private int previewWidth = 0;
    private int previewHeight = 0;
    private int previewFormat = -1;
    private boolean previewLumaSupported;
    private volatile boolean previewCallbackSeen;
    private volatile boolean previewSequenceFailed;
    private volatile boolean previewSequenceActive;
    private volatile boolean previewSequenceFrameSeen;
    // CameraSequence is created, read, stopped, and released only by its worker.
    // The main thread never joins this worker or touches the sequence object.
    private final Object previewSequenceLock = new Object();
    private final ArrayList<Runnable> previewSequenceStopCallbacks = new ArrayList<Runnable>();
    private volatile HandlerThread previewSequenceThread;
    private volatile Handler previewSequenceHandler;
    private volatile CameraSequence cameraSequence;
    private boolean previewSequenceStopping;
    private ByteBuffer previewSequenceBuffer = ByteBuffer.allocateDirect(256 * 1024);
    private byte[] previewJpegBuffer = new byte[256 * 1024];
    private final int[] sharpnessPixelBuffer = new int[36 * 36];
    private final PetEyeDetector petEyeDetector = new PetEyeDetector();
    private DogFaceDetector dogFaceDetector;
    private int previewSequenceEmptyFrames;
    private int previewSequenceErrors;
    private boolean cameraReleasePending;

    private volatile Point leftEyePoint;
    private volatile Point rightEyePoint;
    private volatile Point leftEyeForSharpness;
    private volatile Point rightEyeForSharpness;
    private final EyePointFilter leftEyeFilter = new EyePointFilter();
    private final EyePointFilter rightEyeFilter = new EyePointFilter();
    private Point petCandidateLeft;
    private Point petCandidateRight;
    private int petCandidateFrames;
    private long lastPetCandidateAt;
    private Point petLockedLeft;
    private Point petLockedRight;
    private Rect petFaceCandidateRect;
    private int petFaceCandidateFrames;
    private long lastPetFaceCandidateAt;
    private Rect petLockedFaceRect;
    private int petFaceImageWidth;
    private int petFaceImageHeight;
    private long lastPetFaceAt;
    private long lastPetEyePairAt;
    private long lastPetFaceLogAt;
    private long lastPetDetectorErrorAt;
    private boolean petFaceFallbackActive;
    private long lastPetStatusAt;
    private long lastPetPairLogAt;
    private long petStatsWindowStartedAt;
    private int petStatsFrames;
    private int petStatsFaces;
    private int petStatsPairs;
    private long petStatsScanMs;
    private long petStatsMaxScanMs;
    private static final int PET_INITIAL_CONFIRM_FRAMES = 4;
    private static final int PET_SWITCH_CONFIRM_FRAMES = 6;
    private static final int PET_FACE_INITIAL_CONFIRM_FRAMES = 3;
    private static final int PET_FACE_SWITCH_CONFIRM_FRAMES = 5;
    private static final int PET_LOCK_MATCH_DISTANCE = 220;
    private int lastTrackedFaceId = -1;
    private long lastTrackedFaceAt;
    private boolean autoSelectedLeft = true;
    private final SharpnessMeter leftSharpness = new SharpnessMeter();
    private final SharpnessMeter rightSharpness = new SharpnessMeter();
    private long lastSharpnessSampleAt;
    private long lastSharpnessUiAt;
    private static final long EYE_OVERLAY_STALE_MS = 600L;
    // Bridge brief gaps in Sony eye metadata without keeping a stale face target indefinitely.
    private static final long FACE_CENTER_TARGET_MAX_AGE_MS = 2200L;
    private int eyeLossHoldSeconds = 4;
    private String lastStatusMessage = "Opening Sony camera...";

    private long lastEyeSeenAt;
    private long lastEyeLogAt;
    private int lastEyeX = Integer.MIN_VALUE;
    private int lastEyeY = Integer.MIN_VALUE;

    private Point currentEye;
    // Used only as a temporary native magnification target when FaceInfo has no eye points.
    // The visible overlay remains eye-only.
    private Point currentFaceCenter;

    private final Runnable lossMonitor = new Runnable() {
        public void run() {
            if (!resumed) return;
            long now = SystemClock.uptimeMillis();
            if (!shutterSequenceActive && lastEyeSeenAt > 0L
                    && now - lastEyeSeenAt > EYE_OVERLAY_STALE_MS
                    && (currentEye != null || leftEyePoint != null || rightEyePoint != null)) {
                clearEyeOverlayTargets();
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                        "Eye markers cleared after " + EYE_OVERLAY_STALE_MS
                                + "ms without fresh eye coordinates; subject hold unchanged");
            }
            if (!shutterSequenceActive && currentFaceCenter != null && lastTrackedFaceAt > 0L
                    && now - lastTrackedFaceAt > FACE_CENTER_TARGET_MAX_AGE_MS) {
                currentFaceCenter = null;
            }
            if (!shutterSequenceActive && eyeLossHoldSeconds > 0 && lastEyeSeenAt > 0
                    && now - lastEyeSeenAt > eyeLossHoldSeconds * 1000L) {
                if (magnified || magnificationRequestPending || magnificationMayBeActive) {
                    stopHalfPressMagnification("Eye lost for " + eyeLossHoldSeconds + "s - full frame");
                }
                currentEye = null;
                resetEyeTrackingFilters();
                leftEyePoint = null;
                rightEyePoint = null;
                leftEyeForSharpness = null;
                rightEyeForSharpness = null;
                leftSharpness.reset();
                rightSharpness.reset();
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

    private final Camera.PreviewCallback sharpnessPreviewCallback = new Camera.PreviewCallback() {
        public void onPreviewFrame(byte[] data, Camera source) {
            if (!resumed || cameraMenuOpen || !previewStarted || !previewLumaSupported || data == null
                    || previewWidth < 32 || previewHeight < 32) return;
            long now = SystemClock.uptimeMillis();
            if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordAndroidPreviewFrame(now);
            if (!previewCallbackSeen) {
                previewCallbackSeen = true;
                if (AppLog.isLoggingEnabled()) AppLog.write(LiveViewActivity.this, "First luminance preview callback received: "
                        + data.length + " bytes; format=" + previewFormatName()
                        + " size=" + previewWidth + "x" + previewHeight);
            }
            if (now - lastSharpnessSampleAt < SHARPNESS_SAMPLE_INTERVAL_MS) return;
            lastSharpnessSampleAt = now;

            {
                Point left = leftEyeForSharpness;
                Point right = rightEyeForSharpness;
                if (left != null) {
                    updateSharpnessMeter(leftSharpness, calculateSharpness(data, left), left, now, "left");
                }
                if (right != null) {
                    updateSharpnessMeter(rightSharpness, calculateSharpness(data, right), right, now, "right");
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
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                        "Android PreviewCallback did not deliver a frame; trying Sony CameraSequence");
                startSonyPreviewReader();
            }
        }
    };

    private final CameraEx.FaceDetectionListener faceListener =
            new CameraEx.FaceDetectionListener() {
        public void onFaceDetected(final FaceInfo[] faces, CameraEx source) {
            if (source != cameraEx || !resumed
                    || detectionMode != EyeFocusSettings.DETECT_HUMAN) return;
            if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordFaceCallback(SystemClock.uptimeMillis());
            queueFaceUpdate(faces);
        }
    };

    // The camera handles physical S2 presses in native direct-shutter mode. The
    // listener acknowledges completed frames but deliberately does not restart
    // preview: the camera's own drive mode controls the burst while S2 is held.
    private final CameraEx.ShutterListener nativeDirectShutterListener =
            new CameraEx.ShutterListener() {
        public void onShutter(final int status, final CameraEx source) {
            if (source != cameraEx) return;
            handler.post(new Runnable() {
                public void run() {
                    if (source != cameraEx || !nativeDirectShutterEnabled) return;
                    nativeDirectShutterCallbackCount++;
                    if (status == 0) {
                        if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordNativeDirectShutterFrame(SystemClock.uptimeMillis());
                        if (nativeDirectShutterCallbackCount == 1
                                || nativeDirectShutterCallbackCount % 10 == 0) {
                            if (AppLog.isLoggingEnabled()) AppLog.write(LiveViewActivity.this,
                                    "Native direct-shutter frame completed: #"
                                    + nativeDirectShutterCallbackCount);
                        }
                    } else {
                        if (AppLog.isLoggingEnabled()) AppLog.writeWarning(LiveViewActivity.this,
                                "Native direct-shutter callback status=" + status
                                + " after " + nativeDirectShutterCallbackCount + " successful frames");
                    }
                    try {
                        source.cancelTakePicture();
                    } catch (Throwable error) {
                        if (AppLog.isLoggingEnabled()) AppLog.writeException(LiveViewActivity.this,
                                "Native direct-shutter capture cleanup failed", error);
                    }
                    if (!shutterHeld && shutterSequenceActive) {
                        scheduleNativeDirectShutterTrackingResume();
                    }
                }
            });
        }
    };

    private final CameraEx.PreviewMagnificationListener magnificationListener =
            new CameraEx.PreviewMagnificationListener() {
        public void onChanged(final boolean enabled, final int factor, final int level,
                              final Pair coords, final CameraEx source) {
            handler.post(new Runnable() {
                public void run() {
                    if (source != cameraEx) return;
                    if (enabled && ((halfPressMagnificationEnabled && !halfShutterHeld)
                            || capturing || shutterSequenceActive || cameraMenuOpen)) {
                        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                                "Ignoring late magnification-on callback because its trigger is no longer active");
                        try { source.stopPreviewMagnification(); } catch (Throwable ignored) {}
                        clearMagnificationState();
                        return;
                    }
                    cancelMagnificationRequestTimeout();
                    if (magnificationRequestPending) {
                        if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordMagnificationCallback(SystemClock.uptimeMillis());
                    }
                    magnificationRequestPending = false;
                    magnificationTimeoutRetries = 0;
                    magnificationRequestStartedAt = 0L;
                    magnified = enabled;
                    magnificationMayBeActive = enabled;
                    magnificationFactor = enabled ? factor : 100;
                    selectedMagnificationLevel = enabled ? level : -1;
                    if (coords != null) {
                        try {
                            magnifierX = ((Integer) coords.first).intValue();
                            magnifierY = ((Integer) coords.second).intValue();
                        } catch (Throwable ignored) {}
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
                        if (AppLog.isLoggingEnabled()) AppLog.write(LiveViewActivity.this,
                                "Native magnification-off callback received; capture can proceed");
                        handler.postDelayed(pendingCapture, 150L);
                    }
                    if (enabled) {
                        if (AppLog.isLoggingEnabled()) AppLog.write(LiveViewActivity.this,
                                (halfPressMagnificationEnabled ? "Half-press" : "Automatic")
                                        + (petFaceFallbackActive ? " native face-centre magnification confirmed: level="
                                                : " native eye magnification confirmed: level=") + level
                                        + " factor=" + factor + " center=("
                                        + magnifierX + "," + magnifierY + ")");
                        updateStatus(petFaceFallbackActive
                                ? "PET face-centre focus assist active"
                                : (halfPressMagnificationEnabled
                                    ? "Half-press focus assist active" : "Automatic eye tracking active"));
                    } else {
                        magnificationEye = null;
                        updateStatus(halfPressMagnificationEnabled && halfShutterHeld
                                ? "Half-press held - waiting for eye"
                                : (halfPressMagnificationEnabled
                                    ? "Full frame - half-press to magnify"
                                    : "Automatic eye magnification ready"));
                    }
                }
            });
        }

        public void onInfoUpdated(boolean enabled, Pair coords, CameraEx source) {
            if (source != cameraEx) return;
            if (AppLog.isLoggingEnabled()) {
                if (AppLog.isLoggingEnabled()) AppLog.write(LiveViewActivity.this,
                        "Native preview magnification info enabled=" + enabled + " coords=" + coords);
            }
        }
    };

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        halfPressMagnificationEnabled = EyeFocusSettings.halfPressMagnification(this);
        magnificationChoice = EyeFocusSettings.magnificationChoice(this);
        minimumShutterSpeedDenominator = EyeFocusSettings.minAutoIsoShutterDenominator(this);
        eyeSelection = EyeFocusSettings.eyeSelection(this);
        sensitivity = EyeFocusSettings.sensitivity(this);
        detectionMode = EyeFocusSettings.detectionMode(this);
        eyeLossHoldSeconds = EyeFocusSettings.eyeLossHoldSeconds(this);
        if (detectionMode == EyeFocusSettings.DETECT_PET) {
            try {
                dogFaceDetector = new DogFaceDetector(getAssets());
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                        "PET dog-face cascade loaded; face-first tracking enabled");
            } catch (Throwable error) {
                dogFaceDetector = null;
                if (AppLog.isLoggingEnabled()) AppLog.writeException(this,
                        "Could not load PET dog-face cascade", error);
            }
        }
        subjectLockEnabled = EyeFocusSettings.subjectLock(this);
        lockedSubjectFaceId = -1;
        lockedSubjectLastSeenAt = 0L;
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                detectionMode == EyeFocusSettings.DETECT_HUMAN
                        ? "Detection mode: HUMAN (Sony CameraEx FaceInfo eye landmarks)"
                        : "Detection mode: PET (dog-face cascade with optional eye refinement on Sony JPEG preview)");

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
        statusView.setTextSize(13);
        statusView.setBackgroundColor(0xB8000000);
        statusView.setPadding(dp(10), dp(5), dp(10), dp(5));
        statusView.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        statusView.setMaxLines(3);
        statusView.setText("Opening Sony camera...");
        // Keep the entire HUD clear of the display's bottom edge, where the final
        // text row was being clipped on the camera's live-view screen.
        FrameLayout.LayoutParams hud = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        hud.setMargins(dp(6), 0, dp(6), dp(20));
        root.addView(statusView, hud);

        setContentView(root);
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Live View opened. halfPressMagnification=" + halfPressMagnificationEnabled
                + " magnificationChoice=" + magnificationChoice
                + " minAutoIsoShutter=1/" + minimumShutterSpeedDenominator
                + " eye=" + eyeSelection + " sensitivity=" + sensitivity);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        SonyAppInfo.notifyShooting(this);
        photoViewerOpening = false;
        cameraMenuOpen = false;
        halfPressMagnificationEnabled = EyeFocusSettings.halfPressMagnification(this);
        magnificationChoice = EyeFocusSettings.magnificationChoice(this);
        minimumShutterSpeedDenominator = EyeFocusSettings.minAutoIsoShutterDenominator(this);
        androidHalfPressEventsSeen = false;
        androidFullShutterEventsSeen = false;
        androidS1_1Down = false;
        androidS1_2Down = false;
        // Start from released. The legacy ScalarInput status can briefly report a
        // stale press during Activity resume; the fallback poll debounces activation.
        halfShutterHeld = false;
        polledHalfShutterPressed = false;
        halfShutterPressedPollSamples = 0;
        smoothedMagnificationEye = null;
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                "S1 startup state initialized as released; fallback press requires two consecutive pressed polls");
        if (eyeOverlay != null) eyeOverlay.setVisibility(View.VISIBLE);
        if (statusView != null) statusView.setVisibility(View.VISIBLE);
        if (photoReviewReturnPending) {
            photoReviewReturnPending = false;
            // Reacquire face/eye coordinates after photo review; remain in full-frame mode.
            currentEye = null;
            resetEyeTrackingFilters();
            leftEyePoint = null;
            rightEyePoint = null;
            lastEyeSeenAt = 0L;
            lastEyeX = Integer.MIN_VALUE;
            lastEyeY = Integer.MIN_VALUE;
            leftEyeForSharpness = null;
            rightEyeForSharpness = null;
            leftSharpness.reset();
            rightSharpness.reset();
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                    "Returned from photo review; waiting for fresh face/eye coordinates in full-frame mode");
        }
        handler.removeCallbacks(lossMonitor);
        handler.postDelayed(lossMonitor, 300L);
        handler.removeCallbacks(halfPressKeyMonitor);
        handler.postDelayed(halfPressKeyMonitor, 80L);
        polledPlaybackKeyPressed = isPlaybackKeyPressed();
        handler.removeCallbacks(playbackKeyMonitor);
        handler.postDelayed(playbackKeyMonitor, 80L);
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
        handler.removeCallbacks(deleteLongPress);
        deletePressed = false;
        deleteLongPressed = false;
        handler.removeCallbacks(lossMonitor);
        handler.removeCallbacks(captureKeyMonitor);
        handler.removeCallbacks(playbackKeyMonitor);
        handler.removeCallbacks(halfPressKeyMonitor);
        halfShutterHeld = false;
        polledHalfShutterPressed = false;
        halfShutterPressedPollSamples = 0;
        polledPlaybackKeyPressed = false;
        releaseCamera();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!resumed || cameraMenuOpen || exitConfirmationShowing
                || loggingConfirmationShowing || exitConfirmed) return;
        if (!hasWindowFocus) {
            if (cameraEx != null) {
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Live View lost window focus; releasing CameraEx before photo viewing");
                releaseCamera();
            }
        } else {
            if (cameraEx == null && surfaceHolder != null
                && surfaceHolder.getSurface() != null && surfaceHolder.getSurface().isValid()) {
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Live View regained window focus; reopening CameraEx");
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
        if (!resumed || cameraReleasePending || surfaceHolder == null) return;
        // SurfaceView can be destroyed and recreated while this Activity remains
        // alive. In that case CameraEx is still valid, but its preview was stopped.
        if (cameraEx != null) {
            if (normalCamera != null && !previewStarted && !capturing
                    && !shutterSequenceActive) {
                startPreview();
            }
            return;
        }
        try {
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Opening CameraEx with preview and inherited camera settings");
            CameraEx.OpenOptions openOptions = new CameraEx.OpenOptions();
            openOptions.setPreview(true);
            openOptions.setInheritSetting(true);
            openOptions.setRecordingMode(CameraEx.RECORDING_MODE_STILL);
            cameraEx = CameraEx.open(0, openOptions);
            if (cameraEx == null) throw new IllegalStateException("CameraEx.open returned null");
            normalCamera = cameraEx.getNormalCamera();
            if (normalCamera == null) throw new IllegalStateException("getNormalCamera returned null");
            disableCameraAutoReview();
            enableNativeDirectShutter();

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
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Camera opened. preview=" + previewWidth + "x" + previewHeight
                    + " format=" + previewFormatName() + " androidLumaCallback=" + previewLumaSupported
                    + " focusMode=" + parameters.getFocusMode()
                    + " eyeLossHold=" + EyeFocusSettings.eyeLossHoldLabel(eyeLossHoldSeconds));

            setupMagnifier();
            if (detectionMode == EyeFocusSettings.DETECT_HUMAN) {
                setupFaceDetection(parameters);
            } else {
                try { cameraEx.setFaceDetectionListener(null); } catch (Throwable ignored) {}
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                        "PET mode selected: dedicated dog-face cascade is used; Sony human FaceInfo is bypassed");
            }
            // Apply this last: face-detection setup also writes Camera.Parameters.
            applyMinimumShutterSpeed();
            startPreview();
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Camera initialization failed: " + error);
            updateStatus("Camera initialization failed: " + error.getClass().getSimpleName()
                    + "  |  See diagnostics");
        }
    }

    /**
     * Use the camera's own direct-shutter path when this firmware exposes it.
     * This lets native Single/Continuous drive modes control their capture cadence
     * instead of restarting Android preview between every exposure. If the API
     * is unavailable on a body/firmware, the existing capture loop remains active.
     */
    private void enableNativeDirectShutter() {
        if (cameraEx == null) return;
        try {
            cameraEx.setShutterListener(nativeDirectShutterListener);
            cameraEx.startDirectShutter();
            nativeDirectShutterEnabled = true;
            nativeDirectShutterCallbackCount = 0;
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                    "CameraEx native direct-shutter mode enabled; physical S2 is delegated to camera drive mode");
        } catch (Throwable error) {
            nativeDirectShutterEnabled = false;
            try { cameraEx.setShutterListener(null); } catch (Throwable ignored) {}
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this,
                    "CameraEx native direct-shutter mode unavailable; using EyeFocus managed capture loop: "
                    + error);
        }
    }

    /** Pause tracking work before handing S2 to the camera's native shutter handler. */
    private void beginNativeDirectShutterSequence() {
        shutterHeld = true;
        shutterSequenceActive = true;
        nativeDirectShutterCallbackCount = 0;
        if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordNativeDirectShutterStarted(SystemClock.uptimeMillis());
        handler.removeCallbacks(resumeNativeDirectShutterTracking);
        handler.removeCallbacks(captureKeyMonitor);
        if (!androidFullShutterEventsSeen) handler.postDelayed(captureKeyMonitor, 80L);

        if (detectionMode == EyeFocusSettings.DETECT_HUMAN && subjectLockEnabled && eyeLossHoldSeconds == 0) {
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                    "Unlimited subject lock released by shutter; reacquiring subject after burst");
            resetEyeTrackingFilters();
            currentEye = null;
            leftEyePoint = rightEyePoint = null;
            leftEyeForSharpness = rightEyeForSharpness = null;
            lastEyeSeenAt = 0L;
            leftSharpness.reset();
            rightSharpness.reset();
        }

        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                "Physical S2 pressed; native direct-shutter burst active, face tracking paused");
        stopHalfPressMagnification("Native direct-shutter burst");
        handler.removeCallbacks(previewSequenceFallback);
        if (previewSequenceRestart != null) {
            handler.removeCallbacks(previewSequenceRestart);
            previewSequenceRestart = null;
        }
        clearPendingFaceUpdates();
        stopSonyPreviewReader();
        try {
            if (normalCamera != null) normalCamera.setPreviewCallback(null);
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Could not pause preview analysis during native burst: " + error);
        }
        try {
            if (faceDetectionStarted && cameraEx != null) cameraEx.stopFaceDetection();
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Could not pause face detection during native burst: " + error);
        } finally {
            faceDetectionStarted = false;
        }
    }

    private final Runnable resumeNativeDirectShutterTracking = new Runnable() {
        public void run() {
            if (!resumed || !nativeDirectShutterEnabled || shutterHeld) return;
            shutterSequenceActive = false;
            if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordNativeDirectShutterStopped(SystemClock.uptimeMillis());
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                    "Native direct-shutter burst ended; restarting face/eye tracking");
            resumePreviewTracking();
            updateStatus("Live view - face tracking resumed after shutter release");
        }
    };

    private void scheduleNativeDirectShutterTrackingResume() {
        handler.removeCallbacks(resumeNativeDirectShutterTracking);
        // A final exposure callback can arrive just after the physical key-up.
        // Wait briefly after the most recent callback before restarting detection.
        handler.postDelayed(resumeNativeDirectShutterTracking, 300L);
    }

    /** Discover native preview magnification levels for automatic or half-press-only tracking. */
    private void setupMagnifier() {
        magnificationNativeLevels = new int[0];
        magnificationRatios = new int[0];
        try {
            Camera.Parameters parameters = normalCamera.getParameters();
            CameraEx.ParametersModifier modifier = cameraEx.createParametersModifier(parameters);
            magnificationLevels = modifier.getSupportedPreviewMagnification();
            cameraEx.setPreviewMagnificationListener(magnificationListener);
            ArrayList<Integer> cachedLevels = new ArrayList<Integer>();
            ArrayList<Integer> cachedRatios = new ArrayList<Integer>();
            StringBuilder values = new StringBuilder();
            if (magnificationLevels != null) {
                for (int i = 0; i < magnificationLevels.size(); i++) {
                    Object value = magnificationLevels.get(i);
                    if (!(value instanceof Integer)) continue;
                    int level = ((Integer) value).intValue();
                    try {
                        int ratio = cameraEx.getPreviewMagnificationRatio(level);
                        cachedLevels.add(Integer.valueOf(level));
                        cachedRatios.add(Integer.valueOf(ratio));
                        if (values.length() > 0) values.append(", ");
                        values.append(level).append("=>").append(formatFactor(ratio));
                    } catch (Throwable ratioError) {
                        if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this,
                                "Could not query native magnification ratio for level "
                                        + level + ": " + ratioError);
                    }
                }
            }
            magnificationNativeLevels = new int[cachedLevels.size()];
            magnificationRatios = new int[cachedRatios.size()];
            for (int i = 0; i < cachedLevels.size(); i++) {
                magnificationNativeLevels[i] = cachedLevels.get(i).intValue();
                magnificationRatios[i] = cachedRatios.get(i).intValue();
            }
            if (AppLog.isLoggingEnabled()) AppLog.write(this, "Native preview magnification levels: " + values);
            cameraEx.stopPreviewMagnification();
            clearMagnificationState();
            if (halfPressMagnificationEnabled
                    && (magnificationLevels == null || magnificationLevels.size() == 0)) {
                updateStatus("Half-press magnification not supported by this camera");
            }
        } catch (Throwable error) {
            magnificationLevels = new ArrayList();
            if (AppLog.isLoggingEnabled()) AppLog.writeException(this, "Native preview magnification setup failed", error);
            if (halfPressMagnificationEnabled) {
                updateStatus("Half-press magnification unavailable - see diagnostics");
            }
        }
        updateEyeOverlay();
    }

    /**
     * Apply the Auto ISO minimum-shutter setting through an isolated Sony parameter update.
     * Sony's own camera app uses createEmptyParameters() plus the isEmptyParameters marker
     * for this setting; modifying the full current parameter bundle can be overwritten by
     * unrelated camera setup writes.
     */
    /**
     * Apply the camera-wide minimum shutter limit using the legacy CameraEx API.
     *
     * The original α7 runtime does not expose the newer ISO Auto Min. SS V12 API.
     * The standalone MinShutter app supplied for this project instead uses
     * isSupportedAutoShutterSpeedLowLimit/getAutoShutterSpeedLowLimit/
     * setAutoShutterSpeedLowLimit. Mirror its exact empty-parameter update path.
     *
     * Values are the camera's native shutter-duration codes from that app:
     * AUTO=0, 1/1000=1000, 1/500=2000, 1/250=4000, 1/125=8000,
     * 1/60=16000, and 1/30=32000.
     *
     * This setting belongs to the camera, not the app session. Deliberately do
     * not restore it when Live View closes; selecting AUTO clears the limit.
     */
    private int nativeAutoShutterSpeedLowLimit(int denominator) {
        switch (denominator) {
            case 0: return 0;
            case 30: return 32000;
            case 60: return 16000;
            case 125: return 8000;
            case 250: return 4000;
            case 500: return 2000;
            case 1000: return 1000;
            default:
                throw new IllegalArgumentException("Unsupported minimum shutter denominator: "
                        + denominator);
        }
    }

    private void applyMinimumShutterSpeed() {
        if (normalCamera == null || cameraEx == null) return;
        try {
            int requestedValue =
                    nativeAutoShutterSpeedLowLimit(minimumShutterSpeedDenominator);

            Camera.Parameters currentParameters = normalCamera.getParameters();
            CameraEx.ParametersModifier currentModifier =
                    cameraEx.createParametersModifier(currentParameters);
            boolean supported = currentModifier.isSupportedAutoShutterSpeedLowLimit();
            if (!supported) {
                autoMinShutterApplyStatus = "camera API reports unsupported";
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Camera does not support Auto Shutter Speed Low Limit");
                updateStatus("Minimum shutter limit not supported by this camera");
                return;
            }

            int previousValue = currentModifier.getAutoShutterSpeedLowLimit();
            if (previousValue != requestedValue) {
                // Match the supplied MinShutter APK: create empty parameters,
                // set the native integer limit, then apply through the normal camera.
                Camera.Parameters updateParameters = cameraEx.createEmptyParameters();
                CameraEx.ParametersModifier updateModifier =
                        cameraEx.createParametersModifier(updateParameters);
                updateModifier.setAutoShutterSpeedLowLimit(requestedValue);
                normalCamera.setParameters(updateParameters);
            }

            Camera.Parameters verifiedParameters = normalCamera.getParameters();
            CameraEx.ParametersModifier verifiedModifier =
                    cameraEx.createParametersModifier(verifiedParameters);
            boolean verifiedSupported =
                    verifiedModifier.isSupportedAutoShutterSpeedLowLimit();
            int actualValue = verifiedSupported
                    ? verifiedModifier.getAutoShutterSpeedLowLimit() : -1;
            boolean confirmed = verifiedSupported && actualValue == requestedValue;
            autoMinShutterApplyStatus = confirmed
                    ? "camera confirmed" : "camera read-back mismatch";

            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Auto Shutter Speed Low Limit: requested="
                    + EyeFocusSettings.minAutoIsoShutterLabel(minimumShutterSpeedDenominator)
                    + " nativeValue=" + requestedValue
                    + " previousValue=" + previousValue
                    + " readBackValue=" + actualValue
                    + " supported=" + verifiedSupported
                    + " result=" + autoMinShutterApplyStatus);
            if (confirmed) {
                updateStatus("Minimum shutter: "
                        + EyeFocusSettings.minAutoIsoShutterLabel(minimumShutterSpeedDenominator));
            } else {
                updateStatus("Camera did not confirm minimum shutter - see diagnostics");
            }
            logExposureState("after minimum-shutter update");
        } catch (Throwable error) {
            autoMinShutterApplyStatus = "application failed";
            if (AppLog.isLoggingEnabled()) AppLog.writeException(this, "Could not apply camera minimum shutter limit", error);
            updateStatus("Minimum shutter setting failed - see diagnostics");
        }
    }

    private void logExposureState(String stage) {
        if (normalCamera == null || cameraEx == null) return;
        try {
            Camera.Parameters parameters = normalCamera.getParameters();
            CameraEx.ParametersModifier modifier = cameraEx.createParametersModifier(parameters);
            Pair<Integer, Integer> actualShutter = modifier.getShutterSpeed();
            boolean supported = modifier.isSupportedAutoShutterSpeedLowLimit();
            int minimumShutter = supported
                    ? modifier.getAutoShutterSpeedLowLimit() : -1;
            if (AppLog.isLoggingEnabled()) AppLog.write(this, "Exposure snapshot [" + stage + "]: ISO="
                    + modifier.getISOSensitivity() + " shutter=" + actualShutter
                    + " minShutterLowLimit=" + minimumShutter
                    + " supported=" + supported
                    + " selectedAppSetting="
                    + EyeFocusSettings.minAutoIsoShutterLabel(minimumShutterSpeedDenominator)
                    + " settingStatus=" + autoMinShutterApplyStatus);
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeException(this, "Could not read exposure snapshot [" + stage + "]", error);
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
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Native picture review disabled for live view");
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Could not disable native picture review: " + error);
        }
    }

    private void setupFaceDetection(Camera.Parameters parameters) {
        // Register the listener independently: a rejected mode write must not suppress callbacks.
        try {
            cameraEx.setFaceDetectionListener(faceListener);
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "CameraEx FaceDetectionListener registered");
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "FaceDetectionListener registration failed: " + error);
            updateStatus("Face listener unavailable - see diagnostics");
            return;
        }

        try {
            Camera.Parameters current = normalCamera.getParameters();
            CameraEx.ParametersModifier modifier = cameraEx.createParametersModifier(current);
            List modes = modifier.getSupportedFaceDetectionModes();
            if (AppLog.isLoggingEnabled()) AppLog.write(this, "Supported face detection modes: " + modes);
            String faceMode = null;
            if (modes != null && modes.contains("auto")) faceMode = "auto";
            else if (modes != null && modes.size() > 0) faceMode = String.valueOf(modes.get(0));

            if (faceMode != null && !"off".equals(faceMode)) {
                modifier.setFaceDetectionMode(faceMode);
                normalCamera.setParameters(current);
                if (AppLog.isLoggingEnabled()) AppLog.write(this, "Face detection mode requested: " + faceMode);
            } else {
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "No active face detection mode reported by camera");
            }
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Face detection mode configuration failed; listener remains registered: " + error);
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
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Preview sharpness callback unavailable: " + callbackError);
            }
            normalCamera.startPreview();
            previewStarted = true;
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Native preview started; sharpnessCallback=" + previewLumaSupported);
            if (detectionMode == EyeFocusSettings.DETECT_HUMAN) {
                try {
                    cameraEx.startFaceDetection(5);
                    faceDetectionStarted = true;
                    if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "CameraEx.startFaceDetection(5) requested");
                } catch (Throwable error) {
                    faceDetectionStarted = false;
                    if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "CameraEx face detection start failed: " + error);
                }
            } else {
                faceDetectionStarted = false;
            }
            handler.removeCallbacks(previewSequenceFallback);
            if (detectionMode == EyeFocusSettings.DETECT_PET) {
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                        "PET preview analysis starting immediately through Sony CameraSequence");
                startSonyPreviewReader();
            } else if (previewLumaSupported) {
                handler.postDelayed(previewSequenceFallback, 1600L);
            } else {
                startSonyPreviewReader();
            }
            updateStatus(detectionMode == EyeFocusSettings.DETECT_PET
                    ? "PET mode - detecting dog face; eye detail when available"
                    : (halfPressMagnificationEnabled
                        ? "Live view - full frame; half-press to magnify"
                        : "Live view - automatic eye magnification waiting for an eye"));
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Preview start failed: " + error);
            updateStatus("Preview start failed: " + error.getClass().getSimpleName());
        }
    }

    private void resumePreviewTracking() {
        if (!resumed || cameraEx == null || normalCamera == null || !previewStarted
                || capturing || shutterSequenceActive) return;

        // A still capture stops the Sony CameraSequence reader. Treat resumed
        // preview as a new analysis run so its fallback is allowed to start again
        // if Android PreviewCallback remains unavailable on this camera.
        previewCallbackSeen = false;
        previewSequenceFrameSeen = false;
        lastSharpnessSampleAt = 0L;

        try {
            normalCamera.setPreviewCallback(previewLumaSupported ? sharpnessPreviewCallback : null);
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Preview callback restart after shutter release failed: " + error);
        }
        if (detectionMode == EyeFocusSettings.DETECT_HUMAN && !faceDetectionStarted) {
            try {
                cameraEx.startFaceDetection(5);
                faceDetectionStarted = true;
            } catch (Throwable error) {
                faceDetectionStarted = false;
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Face detection restart after shutter release failed: " + error);
            }
        }

        handler.removeCallbacks(previewSequenceFallback);
        if (previewLumaSupported && detectionMode == EyeFocusSettings.DETECT_HUMAN) {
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
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Shutter listener cleanup failed: " + error);
        }
    }

    /**
     * Sony cameras may not invoke Android Camera.PreviewCallback at all.
     * CameraSequence is the Sony-specific pull-based preview path documented by
     * OpenMemories. HUMAN mode uses it as a fallback when Android preview callbacks
     * are absent; PET mode uses it as the isolated JPEG image-analysis source.
     */
    private void startSonyPreviewReader() {
        if (!resumed || !previewStarted || cameraEx == null || previewSequenceFailed) return;

        final CameraEx source = cameraEx;
        final HandlerThread worker;
        final Handler workerHandler;
        synchronized (previewSequenceLock) {
            if (previewSequenceThread != null || previewSequenceStopping) {
                if (previewSequenceStopping && previewSequenceRestart == null) {
                    previewSequenceRestart = new Runnable() {
                        public void run() {
                            previewSequenceRestart = null;
                            if (resumed && previewStarted && !capturing && !shutterSequenceActive) {
                                startSonyPreviewReader();
                            }
                        }
                    };
                    handler.postDelayed(previewSequenceRestart, 300L);
                }
                return;
            }
            try {
                worker = new HandlerThread("EyeFocusSonyPreview");
                worker.start();
                workerHandler = new Handler(worker.getLooper());
                previewSequenceThread = worker;
                previewSequenceHandler = workerHandler;
                previewSequenceActive = true;
            } catch (Throwable error) {
                previewSequenceActive = false;
                previewSequenceFailed = true;
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Could not start Sony preview worker: " + error);
                return;
            }
        }

        if (!workerHandler.post(new Runnable() {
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

                    if (source != cameraEx || !resumed || !previewStarted
                            || !previewSequenceActive || !isPreviewSequenceWorker(worker)) {
                        releaseCameraSequence(sequence);
                        finishPreviewSequenceWorker(worker);
                        return;
                    }

                    cameraSequence = sequence;
                    previewSequenceEmptyFrames = 0;
                    previewSequenceErrors = 0;
                    if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                            "Sony CameraSequence preview started: 640x480, 5fps request, format=256");
                    pollSonyPreviewFrame(workerHandler, worker);
                } catch (Throwable error) {
                    previewSequenceActive = false;
                    previewSequenceFailed = true;
                    releaseCameraSequence(sequence);
                    if (AppLog.isLoggingEnabled()) AppLog.writeWarning(LiveViewActivity.this,
                            "Sony CameraSequence preview unavailable on this body: " + error);
                    finishPreviewSequenceWorker(worker);
                    handler.post(new Runnable() {
                        public void run() {
                            updateStatus(detectionMode == EyeFocusSettings.DETECT_PET
                                    ? "PET preview unavailable - see diagnostics"
                                    : lastStatusMessage);
                        }
                    });
                }
            }
        })) {
            previewSequenceActive = false;
            previewSequenceFailed = true;
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Could not queue Sony preview worker startup");
            finishPreviewSequenceWorker(worker);
        }
    }

    private boolean isPreviewSequenceWorker(HandlerThread worker) {
        synchronized (previewSequenceLock) {
            return previewSequenceThread == worker;
        }
    }

    /** Must be called by the CameraSequence owner thread. */
    private void releaseCameraSequence(CameraSequence sequence) {
        if (sequence == null) return;
        try {
            sequence.stopPreviewSequence();
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Stopping CameraSequence: " + error);
        }
        try {
            sequence.release();
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Releasing CameraSequence: " + error);
        }
    }

    /** Completes worker teardown and delivers any waiting camera-lifecycle callbacks. */
    private void finishPreviewSequenceWorker(HandlerThread worker) {
        ArrayList<Runnable> callbacks = null;
        synchronized (previewSequenceLock) {
            if (previewSequenceThread == worker) {
                previewSequenceThread = null;
                previewSequenceHandler = null;
                cameraSequence = null;
                previewSequenceStopping = false;
                if (!previewSequenceStopCallbacks.isEmpty()) {
                    callbacks = new ArrayList<Runnable>(previewSequenceStopCallbacks);
                    previewSequenceStopCallbacks.clear();
                }
            }
        }
        worker.quit();
        if (callbacks != null) {
            for (int i = 0; i < callbacks.size(); i++) {
                final Runnable callback = callbacks.get(i);
                handler.post(callback);
            }
        }
    }

    private void pollSonyPreviewFrame(final Handler workerHandler, final HandlerThread worker) {
        if (!previewSequenceActive || cameraSequence == null) return;

        DeviceMemory[] memories = null;
        try {
            memories = cameraSequence.getPreviewSequenceFrames(1);
            if (memories == null || memories.length == 0 || memories[0] == null) {
                previewSequenceEmptyFrames++;
                if (previewSequenceEmptyFrames == 1 || previewSequenceEmptyFrames % 5 == 0) {
                    if (AppLog.isLoggingEnabled()) AppLog.write(this, "CameraSequence returned no frame; empty count="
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

                if (size > previewJpegBuffer.length) {
                    previewJpegBuffer = new byte[Math.max(size, previewJpegBuffer.length * 2)];
                }
                previewSequenceBuffer.get(previewJpegBuffer, 0, size);
                if (size >= 4 && (previewJpegBuffer[0] & 0xff) == 0xff
                        && (previewJpegBuffer[1] & 0xff) == 0xd8) {
                    Bitmap bitmap = BitmapFactory.decodeByteArray(previewJpegBuffer, 0, size);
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
                            + size + " header=" + hexByte(previewJpegBuffer[0]) + " "
                            + hexByte(previewJpegBuffer[1]) + " "
                            + hexByte(previewJpegBuffer[2]) + " "
                            + hexByte(previewJpegBuffer[3]));
                }
            }
        } catch (Throwable error) {
            previewSequenceErrors++;
            if (previewSequenceErrors == 1 || previewSequenceErrors >= 3) {
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "CameraSequence frame read/decode error "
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
        if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordSonyPreviewFrame(now);
        if (detectionMode == EyeFocusSettings.DETECT_PET) {
            long petScanStartedAt = SystemClock.uptimeMillis();
            DogFaceDetector.FaceRegion detectedFace = null;
            try {
                if (dogFaceDetector != null) detectedFace = dogFaceDetector.findFace(bitmap);
            } catch (Throwable error) {
                if (AppLog.isLoggingEnabled() && now - lastPetDetectorErrorAt > 3000L) {
                    lastPetDetectorErrorAt = now;
                    AppLog.writeException(this, "PET dog-face detection failed for preview frame", error);
                }
            }
            final DogFaceDetector.FaceRegion face = detectedFace;
            final PetEyeDetector.EyePair pair = face == null
                    ? null : petEyeDetector.findEyePair(bitmap, face);
            final long detectedAt = now;
            long scanMs = Math.max(0L, SystemClock.uptimeMillis() - petScanStartedAt);
            petStatsFrames++;
            petStatsScanMs += scanMs;
            petStatsMaxScanMs = Math.max(petStatsMaxScanMs, scanMs);
            if (face != null) petStatsFaces++;
            if (pair != null) petStatsPairs++;
            if (petStatsWindowStartedAt == 0L) petStatsWindowStartedAt = detectedAt;
            if (detectedAt - petStatsWindowStartedAt >= 5000L) {
                final int frames = petStatsFrames;
                final int faces = petStatsFaces;
                final int pairs = petStatsPairs;
                final long scanTotalMs = petStatsScanMs;
                final long scanMaxMs = petStatsMaxScanMs;
                petStatsFrames = 0;
                petStatsFaces = 0;
                petStatsPairs = 0;
                petStatsScanMs = 0L;
                petStatsMaxScanMs = 0L;
                petStatsWindowStartedAt = detectedAt;
                if (AppLog.isLoggingEnabled()) {
                    int facePercent = frames > 0 ? (faces * 100) / frames : 0;
                    int pairPercent = frames > 0 ? (pairs * 100) / frames : 0;
                    AppLog.writeEvent(this, "PET detector statistics: previewFrames=" + frames
                            + " dogFaceFrames=" + faces + " faceRate=" + facePercent + "%"
                            + " eyePairsInsideFace=" + pairs + " eyePairRate=" + pairPercent + "%"
                            + " avgAnalysisMs=" + (frames > 0 ? scanTotalMs / frames : 0)
                            + " maxAnalysisMs=" + scanMaxMs);
                }
            }
            handler.post(new Runnable() {
                public void run() {
                    applyPetDetection(face, pair, detectedAt);
                }
            });
        }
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
            if (AppLog.isLoggingEnabled()) AppLog.write(this, "CameraSequence sharpness frame "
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

    private void applyPetDetection(DogFaceDetector.FaceRegion face,
                                   PetEyeDetector.EyePair pair, long detectedAt) {
        if (detectionMode != EyeFocusSettings.DETECT_PET || !resumed
                || cameraMenuOpen || cameraEx == null || capturing || shutterSequenceActive) return;

        if (face != null) {
            updatePetFaceLock(face, detectedAt);
        } else if (petFaceCandidateRect != null
                && detectedAt - lastPetFaceCandidateAt > 700L) {
            resetPetFaceCandidate();
        }

        if (pair != null) {
            lastPetEyePairAt = detectedAt;
            applyPetEyePair(pair, detectedAt);
        } else if (petCandidateLeft != null && detectedAt - lastPetCandidateAt > 700L) {
            resetPetCandidate();
        }

        boolean eyePairFresh = petLockedLeft != null && petLockedRight != null
                && lastPetEyePairAt > 0L && detectedAt - lastPetEyePairAt <= 700L;
        if (eyePairFresh) return;

        if (petLockedLeft != null || petLockedRight != null) {
            clearPetEyeTargetsForFaceFallback();
        }
        if (petLockedFaceRect != null && lastPetFaceAt > 0L
                && detectedAt - lastPetFaceAt <= FACE_CENTER_TARGET_MAX_AGE_MS) {
            applyPetFaceFallback(detectedAt);
        }
    }

    private void updatePetFaceLock(DogFaceDetector.FaceRegion face, long detectedAt) {
        petFaceImageWidth = face.imageWidth;
        petFaceImageHeight = face.imageHeight;
        Rect next = face.bounds;
        if (petLockedFaceRect != null && lastPetFaceAt > 0L
                && detectedAt - lastPetFaceAt <= FACE_CENTER_TARGET_MAX_AGE_MS
                && petFaceRectMatches(petLockedFaceRect, next)) {
            petLockedFaceRect = blendPetFaceRect(petLockedFaceRect, next, 0.30f);
            lastPetFaceAt = detectedAt;
            resetPetFaceCandidate();
            return;
        }

        if (petLockedFaceRect != null && lastPetFaceAt > 0L
                && detectedAt - lastPetFaceAt > FACE_CENTER_TARGET_MAX_AGE_MS) {
            petLockedFaceRect = null;
            lastPetFaceAt = 0L;
        }

        boolean continuous = petFaceCandidateRect != null
                && detectedAt - lastPetFaceCandidateAt <= 700L
                && petFaceRectMatches(petFaceCandidateRect, next);
        if (!continuous) {
            petFaceCandidateRect = new Rect(next);
            petFaceCandidateFrames = 1;
        } else {
            petFaceCandidateRect = blendPetFaceRect(petFaceCandidateRect, next, 0.38f);
            petFaceCandidateFrames = Math.min(PET_FACE_SWITCH_CONFIRM_FRAMES,
                    petFaceCandidateFrames + 1);
        }
        lastPetFaceCandidateAt = detectedAt;

        int requiredFrames = petLockedFaceRect == null
                ? PET_FACE_INITIAL_CONFIRM_FRAMES : PET_FACE_SWITCH_CONFIRM_FRAMES;
        if (petFaceCandidateFrames < requiredFrames) {
            if (detectedAt - lastPetStatusAt > 900L) {
                lastPetStatusAt = detectedAt;
                updateStatus("PET mode - confirming dog face "
                        + petFaceCandidateFrames + "/" + requiredFrames);
            }
            return;
        }

        boolean switched = petLockedFaceRect != null;
        petLockedFaceRect = new Rect(petFaceCandidateRect);
        lastPetFaceAt = detectedAt;
        resetPetFaceCandidate();
        if (switched) {
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                    "PET face region switched after stable challenger frames");
        } else if (AppLog.isLoggingEnabled()) {
            AppLog.writeEvent(this, "PET face region locked: rect=" + petLockedFaceRect
                    + " cascadeNeighbors=" + face.neighborCount);
        }
    }

    private boolean petFaceRectMatches(Rect oldRect, Rect nextRect) {
        if (oldRect == null || nextRect == null) return false;
        int oldWidth = Math.max(1, oldRect.width());
        int oldHeight = Math.max(1, oldRect.height());
        int newWidth = Math.max(1, nextRect.width());
        int newHeight = Math.max(1, nextRect.height());
        int dx = oldRect.centerX() - nextRect.centerX();
        int dy = oldRect.centerY() - nextRect.centerY();
        int tolerance = Math.max(28, Math.max(oldWidth, oldHeight) / 2);
        if (dx * dx + dy * dy > tolerance * tolerance) return false;
        double widthRatio = Math.min(oldWidth, newWidth) / (double) Math.max(oldWidth, newWidth);
        double heightRatio = Math.min(oldHeight, newHeight) / (double) Math.max(oldHeight, newHeight);
        return widthRatio >= 0.45 && heightRatio >= 0.45;
    }

    private Rect blendPetFaceRect(Rect previous, Rect current, float amount) {
        return new Rect(
                Math.round(previous.left * (1.0f - amount) + current.left * amount),
                Math.round(previous.top * (1.0f - amount) + current.top * amount),
                Math.round(previous.right * (1.0f - amount) + current.right * amount),
                Math.round(previous.bottom * (1.0f - amount) + current.bottom * amount));
    }

    private void applyPetFaceFallback(long detectedAt) {
        if (petLockedFaceRect == null) return;
        if (!petFaceFallbackActive) smoothedMagnificationEye = null;
        petFaceFallbackActive = true;
        currentEye = null;
        currentFaceCenter = new Point(
                (int) Math.round(petLockedFaceRect.centerX() * 2000.0
                        / Math.max(1.0, petFaceImageWidth) - 1000.0),
                (int) Math.round(petLockedFaceRect.centerY() * 2000.0
                        / Math.max(1.0, petFaceImageHeight) - 1000.0));
        currentFaceCenter.x = EyeFocusSettings.clamp(currentFaceCenter.x, -1000, 1000);
        currentFaceCenter.y = EyeFocusSettings.clamp(currentFaceCenter.y, -1000, 1000);
        lastTrackedFaceAt = detectedAt;
        lastEyeSeenAt = detectedAt;
        if (!halfPressMagnificationEnabled || halfShutterHeld) {
            updateEyeMagnification(currentFaceCenter);
        }
        updateEyeOverlay();
        if (detectedAt - lastPetStatusAt > 900L) {
            lastPetStatusAt = detectedAt;
            updateStatus("PET face detected - using face centre");
        }
        if (AppLog.isLoggingEnabled() && detectedAt - lastPetFaceLogAt > 2000L) {
            lastPetFaceLogAt = detectedAt;
            AppLog.writeEvent(this, "PET face-centre fallback active: rect=" + petLockedFaceRect
                    + " target=" + currentFaceCenter);
        }
    }

    private void clearPetEyeTargetsForFaceFallback() {
        petLockedLeft = null;
        petLockedRight = null;
        resetPetCandidate();
        currentEye = null;
        leftEyePoint = null;
        rightEyePoint = null;
        leftEyeForSharpness = null;
        rightEyeForSharpness = null;
        leftEyeFilter.reset();
        rightEyeFilter.reset();
        leftSharpness.reset();
        rightSharpness.reset();
        smoothedMagnificationEye = null;
        updateEyeOverlay();
    }

    private void resetPetFaceCandidate() {
        petFaceCandidateRect = null;
        petFaceCandidateFrames = 0;
        lastPetFaceCandidateAt = 0L;
    }

    private void applyPetEyePair(PetEyeDetector.EyePair pair, long detectedAt) {
        if (detectionMode != EyeFocusSettings.DETECT_PET || !resumed
                || cameraMenuOpen || cameraEx == null || capturing || shutterSequenceActive) return;

        if (pair == null) {
            if (petCandidateLeft != null && detectedAt - lastPetCandidateAt > 700L) {
                resetPetCandidate();
            }
            return;
        }

        Point left = pair.leftEye;
        Point right = pair.rightEye;

        // Once locked, follow small movements directly. A different pair becomes
        // a challenger and must stabilise for six frames before replacing the
        // current target, avoiding zoom oscillation from a single false pair.
        if (petLockedLeft != null && petLockedRight != null
                && petPairMatchesLocked(left, right)) {
            petLockedLeft = blendPoint(petLockedLeft, left, 0.30f);
            petLockedRight = blendPoint(petLockedRight, right, 0.30f);
            resetPetCandidate();
            applyConfirmedPetPair(pair.score, detectedAt, PET_SWITCH_CONFIRM_FRAMES, false);
            return;
        }

        boolean continuous = petCandidateLeft != null && petCandidateRight != null
                && detectedAt - lastPetCandidateAt <= 700L
                && petPairIsContinuous(left, right);
        if (!continuous) {
            petCandidateLeft = copyPoint(left);
            petCandidateRight = copyPoint(right);
            petCandidateFrames = 1;
        } else {
            petCandidateLeft = blendPoint(petCandidateLeft, left, 0.38f);
            petCandidateRight = blendPoint(petCandidateRight, right, 0.38f);
            petCandidateFrames = Math.min(PET_SWITCH_CONFIRM_FRAMES, petCandidateFrames + 1);
        }
        lastPetCandidateAt = detectedAt;

        int requiredFrames = petLockedLeft == null
                ? PET_INITIAL_CONFIRM_FRAMES : PET_SWITCH_CONFIRM_FRAMES;
        if (petCandidateFrames < requiredFrames) {
            if (detectedAt - lastPetStatusAt > 900L) {
                lastPetStatusAt = detectedAt;
                updateStatus("PET mode - confirming eye pair "
                        + petCandidateFrames + "/" + requiredFrames);
            }
            return;
        }

        boolean switching = petLockedLeft != null;
        petLockedLeft = copyPoint(petCandidateLeft);
        petLockedRight = copyPoint(petCandidateRight);
        int confirmedFrames = petCandidateFrames;
        resetPetCandidate();
        if (switching) {
            smoothedMagnificationEye = null;
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                    "PET eye pair switched after " + confirmedFrames
                            + " stable challenger frames; new pairScore=" + pair.score);
        }
        applyConfirmedPetPair(pair.score, detectedAt, confirmedFrames, switching);
    }

    private boolean petPairMatchesLocked(Point left, Point right) {
        int leftDx = left.x - petLockedLeft.x;
        int leftDy = left.y - petLockedLeft.y;
        int rightDx = right.x - petLockedRight.x;
        int rightDy = right.y - petLockedRight.y;
        if (leftDx * leftDx + leftDy * leftDy
                > PET_LOCK_MATCH_DISTANCE * PET_LOCK_MATCH_DISTANCE) return false;
        if (rightDx * rightDx + rightDy * rightDy
                > PET_LOCK_MATCH_DISTANCE * PET_LOCK_MATCH_DISTANCE) return false;
        int oldSpacing = petLockedRight.x - petLockedLeft.x;
        int newSpacing = right.x - left.x;
        return Math.abs(newSpacing - oldSpacing) <= PET_LOCK_MATCH_DISTANCE;
    }

    private void applyConfirmedPetPair(int pairScore, long detectedAt,
            int confirmedFrames, boolean switched) {
        float alpha = sensitivity == EyeFocusSettings.SENS_LOW ? 0.24f
                : (sensitivity == EyeFocusSettings.SENS_HIGH ? 0.58f : 0.40f);
        Point filteredLeft = leftEyeFilter.update(copyPoint(petLockedLeft), detectedAt, alpha);
        Point filteredRight = rightEyeFilter.update(copyPoint(petLockedRight), detectedAt, alpha);
        if (filteredLeft == null || filteredRight == null) return;

        currentFaceCenter = null;
        petFaceFallbackActive = false;
        leftEyePoint = filteredLeft;
        rightEyePoint = filteredRight;
        leftEyeForSharpness = copyPoint(filteredLeft);
        rightEyeForSharpness = copyPoint(filteredRight);
        Point selected = selectPetEye();
        if (selected == null) return;

        currentEye = copyPoint(selected);
        lastEyeSeenAt = detectedAt;
        if (!halfPressMagnificationEnabled || halfShutterHeld) {
            updateEyeMagnification(currentEye);
        }
        updateEyeOverlay();
        if (detectedAt - lastPetStatusAt > 900L) {
            lastPetStatusAt = detectedAt;
            updateStatus("PET eye pair locked - " + EyeFocusSettings.eyeLabel(eyeSelection));
        }
        if (AppLog.isLoggingEnabled() && detectedAt - lastPetPairLogAt > 2000L) {
            lastPetPairLogAt = detectedAt;
            AppLog.writeEvent(this, "Stable PET eye pair confirmed after " + confirmedFrames
                    + " frames: left=" + filteredLeft + " right=" + filteredRight
                    + " selected=" + currentEye + " pairScore=" + pairScore
                    + (switched ? " switched=true" : " switched=false"));
        }
    }

    private boolean petPairIsContinuous(Point left, Point right) {
        int leftDx = left.x - petCandidateLeft.x;
        int leftDy = left.y - petCandidateLeft.y;
        int rightDx = right.x - petCandidateRight.x;
        int rightDy = right.y - petCandidateRight.y;
        if (leftDx * leftDx + leftDy * leftDy > 180 * 180) return false;
        if (rightDx * rightDx + rightDy * rightDy > 180 * 180) return false;
        int oldSpacing = petCandidateRight.x - petCandidateLeft.x;
        int newSpacing = right.x - left.x;
        return Math.abs(newSpacing - oldSpacing) <= 180;
    }

    private static Point blendPoint(Point previous, Point current, float amount) {
        return new Point(
                Math.round(previous.x * (1.0f - amount) + current.x * amount),
                Math.round(previous.y * (1.0f - amount) + current.y * amount));
    }

    private Point selectPetEye() {
        Point left = leftEyePoint;
        Point right = rightEyePoint;
        if (eyeSelection == EyeFocusSettings.EYE_LEFT) return left != null ? left : right;
        if (eyeSelection == EyeFocusSettings.EYE_RIGHT) return right != null ? right : left;
        if (left == null) return right;
        if (right == null) return left;

        long leftDistance = (long) left.x * left.x + (long) left.y * left.y;
        long rightDistance = (long) right.x * right.x + (long) right.y * right.y;
        if (autoSelectedLeft) {
            if (rightDistance + 3600L < leftDistance) autoSelectedLeft = false;
        } else if (leftDistance + 3600L < rightDistance) {
            autoSelectedLeft = true;
        }
        return autoSelectedLeft ? left : right;
    }

    private void resetPetCandidate() {
        petCandidateLeft = null;
        petCandidateRight = null;
        petCandidateFrames = 0;
        lastPetCandidateAt = 0L;
    }

    private void stopSonyPreviewReader() {
        stopSonyPreviewReader(null);
    }

    /**
     * Requests shutdown without blocking the UI/camera thread. The sequence is
     * stopped and released on the same worker that opened and read it. Callbacks
     * are delivered on the main thread only after native sequence resources close.
     */
    private void stopSonyPreviewReader(final Runnable onStopped) {
        previewSequenceActive = false;
        final HandlerThread worker;
        final Handler workerHandler;
        synchronized (previewSequenceLock) {
            worker = previewSequenceThread;
            workerHandler = previewSequenceHandler;
            if (onStopped != null) previewSequenceStopCallbacks.add(onStopped);
            if (worker == null || workerHandler == null) {
                if (onStopped != null) previewSequenceStopCallbacks.remove(onStopped);
                if (onStopped != null) handler.post(onStopped);
                return;
            }
            if (previewSequenceStopping) return;
            previewSequenceStopping = true;
        }

        workerHandler.removeCallbacksAndMessages(null);
        boolean queued = workerHandler.post(new Runnable() {
            public void run() {
                CameraSequence sequence = cameraSequence;
                cameraSequence = null;
                releaseCameraSequence(sequence);
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                        "CameraSequence reader stopped and released asynchronously");
                finishPreviewSequenceWorker(worker);
            }
        });
        if (!queued) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Could not queue CameraSequence cleanup on its owner thread");
            if (!worker.isAlive()) {
                CameraSequence sequence = cameraSequence;
                cameraSequence = null;
                releaseCameraSequence(sequence);
                finishPreviewSequenceWorker(worker);
            }
        }
    }

    private static String hexByte(byte value) {
        String text = Integer.toHexString(value & 0xff).toUpperCase(java.util.Locale.US);
        return text.length() == 1 ? "0" + text : text;
    }

    private boolean subjectLockExpired(long now) {
        if (eyeLossHoldSeconds == 0) return false;
        long lastSeen = Math.max(lockedSubjectLastSeenAt, lastEyeSeenAt);
        return lastSeen > 0L && now - lastSeen > eyeLossHoldSeconds * 1000L;
    }

    private void processFaces(FaceInfo[] faces) {
        if (!resumed || cameraMenuOpen || cameraEx == null || capturing || shutterSequenceActive
                || detectionMode != EyeFocusSettings.DETECT_HUMAN) return;
        long now = SystemClock.uptimeMillis();

        if (faces == null || faces.length == 0) {
            if (subjectLockEnabled && lockedSubjectFaceId >= 0
                    && !subjectLockExpired(now)) return;
            if (lockedSubjectFaceId >= 0) {
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Subject lock released: locked face no longer detected");
                lockedSubjectFaceId = -1;
                lockedSubjectLastSeenAt = 0L;
            }
            return;
        }

        FaceInfo best = null;
        FaceInfo previous = null;
        FaceInfo locked = null;
        long bestArea = -1;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < faces.length; i++) {
            FaceInfo face = faces[i];
            if (face == null) continue;
            long area = 0;
            if (face.rect != null) {
                area = (long) Math.max(0, face.rect.width()) * (long) Math.max(0, face.rect.height());
            }
            if (lastTrackedFaceId >= 0 && face.id == lastTrackedFaceId) previous = face;
            if (subjectLockEnabled && lockedSubjectFaceId >= 0
                    && face.id == lockedSubjectFaceId) locked = face;
            if (best == null || face.score > bestScore || (face.score == bestScore && area > bestArea)) {
                best = face;
                bestScore = face.score;
                bestArea = area;
            }
        }

        if (subjectLockEnabled && lockedSubjectFaceId >= 0) {
            if (locked != null) {
                // An explicitly locked subject wins even if another face scores higher.
                best = locked;
                lockedSubjectLastSeenAt = now;
            } else if (!subjectLockExpired(now)) {
                // Do not jump to a different person during the configured hold interval.
                return;
            } else {
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Subject lock expired after "
                        + eyeLossHoldSeconds + "s; acquiring the strongest available face");
                lockedSubjectFaceId = -1;
                lockedSubjectLastSeenAt = 0L;
            }
        }

        // Without an active subject lock, retain the previous subject through small
        // confidence fluctuations, as before this optional feature was introduced.
        if (best != null && (!subjectLockEnabled || lockedSubjectFaceId < 0)
                && previous != null && now - lastTrackedFaceAt < 900L
                && previous.score >= bestScore - 12) {
            best = previous;
        }
        if (best == null) return;

        if (subjectLockEnabled && lockedSubjectFaceId < 0 && best.id >= 0) {
            lockedSubjectFaceId = best.id;
            lockedSubjectLastSeenAt = now;
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Subject lock acquired: FaceInfo id=" + lockedSubjectFaceId);
        }

        lastTrackedFaceId = best.id;
        lastTrackedFaceAt = now;
        currentFaceCenter = null;
        if (best.rect != null && best.rect.width() > 0 && best.rect.height() > 0) {
            currentFaceCenter = normalizePoint(new Point(best.rect.centerX(), best.rect.centerY()));
        }

        Point rawLeft = normalizePoint(best.leftEye);
        Point rawRight = normalizePoint(best.rightEye);
        float alpha = sensitivity == EyeFocusSettings.SENS_LOW ? 0.24f
                : (sensitivity == EyeFocusSettings.SENS_HIGH ? 0.58f : 0.40f);
        Point filteredLeft = leftEyeFilter.update(rawLeft, now, alpha);
        Point filteredRight = rightEyeFilter.update(rawRight, now, alpha);
        leftEyePoint = filteredLeft;
        rightEyePoint = filteredRight;
        // Keep sharpness sampling at the same filtered eye anchors used by the UI.
        leftEyeForSharpness = copyPoint(filteredLeft);
        rightEyeForSharpness = copyPoint(filteredRight);
        Point eye = selectEye(best);
        if (eye == null) {
            // A face can remain detected after its eye points disappear (blink,
            // profile turn, partial occlusion). Never keep drawing the previous eye.
            currentEye = null;
            leftEyeForSharpness = null;
            rightEyeForSharpness = null;
            smoothedMagnificationEye = null;
            leftSharpness.reset();
            rightSharpness.reset();
            Point fallbackTarget = currentMagnificationTarget(now);
            if ((!halfPressMagnificationEnabled || halfShutterHeld) && fallbackTarget != null) {
                updateEyeMagnification(fallbackTarget);
                updateStatus("Face detected - using face centre until eye points return");
            } else {
                updateStatus("Face found, but eye coordinates are unavailable");
            }
            updateEyeOverlay();
            if (now - lastEyeLogAt > 2000L) {
                lastEyeLogAt = now;
                if (AppLog.isLoggingEnabled()) AppLog.write(this, "Face has no usable eye points. id=" + best.id
                        + " score=" + best.score + " rect=" + best.rect
                        + " leftEye=" + best.leftEye + " rightEye=" + best.rightEye);
            }
            return;
        }

        currentEye = new Point(eye.x, eye.y);
        if (!halfPressMagnificationEnabled || halfShutterHeld) {
            updateEyeMagnification(currentEye);
        }
        lastEyeSeenAt = now;
        updateEyeOverlay();
        if (Math.abs(eye.x - lastEyeX) > 80 || Math.abs(eye.y - lastEyeY) > 80
                || lastEyeX == Integer.MIN_VALUE || lastEyeY == Integer.MIN_VALUE) {
            lastEyeX = eye.x;
            lastEyeY = eye.y;
            if (AppLog.isLoggingEnabled() && now - lastEyeLogAt > 1500L) {
                lastEyeLogAt = now;
                String pose = best.faceAngle == null ? "unknown"
                        : "angle=" + best.faceAngle.angle + ",yaw=" + best.faceAngle.yaw;
                if (AppLog.isLoggingEnabled()) AppLog.write(this, "Eye tracking raw=("
                        + (rawLeft == null ? "null" : rawLeft.x + "," + rawLeft.y) + ";"
                        + (rawRight == null ? "null" : rawRight.x + "," + rawRight.y) + ")"
                        + " filtered=(" + eye.x + "," + eye.y + ")"
                        + " faceId=" + best.id + " score=" + best.score
                        + " subjectLock=" + (subjectLockEnabled ? lockedSubjectFaceId : -1)
                        + " rect=" + best.rect + " pose={" + pose + "}"
                        + " preview=" + previewWidth + "x" + previewHeight);
            }
        }
    }

    /**
     * Prefer an actual eye landmark. When Sony omits both eye points, use the
     * centre of the most recently detected face for native zoom only. This does
     * not draw a fake eye marker and expires quickly if face detection is lost.
     */
    private Point currentMagnificationTarget(long now) {
        if (currentEye != null) return currentEye;
        if (currentFaceCenter != null && lastTrackedFaceAt > 0L
                && now - lastTrackedFaceAt <= FACE_CENTER_TARGET_MAX_AGE_MS) {
            return currentFaceCenter;
        }
        return null;
    }

    private Point selectEye(FaceInfo face) {
        Point left = leftEyePoint;
        Point right = rightEyePoint;

        if (eyeSelection == EyeFocusSettings.EYE_LEFT) {
            return left != null ? left : right;
        }
        if (eyeSelection == EyeFocusSettings.EYE_RIGHT) {
            return right != null ? right : left;
        }
        if (left == null) return right;
        if (right == null) return left;

        // AUTO prefers the eye nearer frame centre, but requires a clear margin
        // before switching sides so tiny coordinate noise cannot alternate eyes.
        long leftDistance = (long) left.x * left.x + (long) left.y * left.y;
        long rightDistance = (long) right.x * right.x + (long) right.y * right.y;
        if (autoSelectedLeft) {
            if (rightDistance + 3600L < leftDistance) autoSelectedLeft = false;
        } else if (leftDistance + 3600L < rightDistance) {
            autoSelectedLeft = true;
        }
        return autoSelectedLeft ? left : right;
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

    private void capture() {
        if (cameraEx == null || normalCamera == null || capturing || !previewStarted) return;
        if (detectionMode == EyeFocusSettings.DETECT_HUMAN && subjectLockEnabled && eyeLossHoldSeconds == 0) {
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Unlimited subject lock released by shutter; reacquiring subject after capture");
            resetEyeTrackingFilters();
            currentEye = null;
            leftEyePoint = rightEyePoint = null;
            leftEyeForSharpness = rightEyeForSharpness = null;
            lastEyeSeenAt = 0L;
            leftSharpness.reset();
            rightSharpness.reset();
        }
        capturing = true;
        final int captureId = ++captureRequestSequence;
        if (previewSequenceRestart != null) {
            handler.removeCallbacks(previewSequenceRestart);
            previewSequenceRestart = null;
        }
        handler.removeCallbacks(previewSequenceFallback);
        stopSonyPreviewReader(new Runnable() {
            public void run() {
                startCaptureAfterPreviewReaderStopped(captureId);
            }
        });
    }

    private void startCaptureAfterPreviewReaderStopped(final int captureId) {
        if (captureId != captureRequestSequence || !capturing
                || cameraEx == null || normalCamera == null) return;
        logExposureState("capture start");
        if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordCaptureStarted(SystemClock.uptimeMillis());
        try {
            if (faceDetectionStarted) {
                cameraEx.stopFaceDetection();
                faceDetectionStarted = false;
            }
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.write(this, "stopFaceDetection before capture: " + error);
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
                    if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordPreviewRestored(SystemClock.uptimeMillis());
                    if (shutterSequenceActive) {
                        nextCaptureAllowedAt = SystemClock.uptimeMillis()
                                + SHUTTER_PREVIEW_SETTLE_MS;
                        if (AppLog.isLoggingEnabled()) AppLog.write(LiveViewActivity.this,
                                "Preview started; next shutter request blocked for "
                                + SHUTTER_PREVIEW_SETTLE_MS + "ms to allow A7 preview pipeline to settle");
                    }
                    handler.removeCallbacks(previewSequenceFallback);
                    if (shutterSequenceActive) faceDetectionStarted = false;
                    if (AppLog.isLoggingEnabled()) AppLog.write(LiveViewActivity.this, shutterSequenceActive
                            ? "Preview restarted in shutter-sequence mode; eye tracking remains disabled"
                            : "Preview and face detection restarted after CameraEx shutter callback");
                    updateStatus(shutterSequenceActive
                            ? "Full frame locked - press shutter again or hold for continuous shots"
                            : "Capture complete - live view resumed");
                } catch (Throwable error) {
                    if (AppLog.isLoggingEnabled()) AppLog.writeException(LiveViewActivity.this,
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
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(LiveViewActivity.this,
                        "CameraEx shutter callback timeout after 8000ms; stopping shutter sequence and attempting preview recovery");
                shutterHeld = false;
                shutterSequenceActive = false;
                queuedShutterPresses = 0;
                try {
                    cameraEx.cancelTakePicture();
                    if (AppLog.isLoggingEnabled()) AppLog.writeWarning(LiveViewActivity.this,
                            "CameraEx capture request canceled after shutter callback timeout");
                } catch (Throwable error) {
                    if (AppLog.isLoggingEnabled()) AppLog.writeException(LiveViewActivity.this,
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
                    logExposureState("immediately before burstableTakePicture");
                    if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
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
                                    if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                                            "CameraEx shutter callback received; status=" + status);
                                    try {
                                        cameraEx.cancelTakePicture();
                                        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                                                "CameraEx capture request released after shutter callback");
                                    } catch (Throwable error) {
                                        captureSucceeded[0] = false;
                                        if (AppLog.isLoggingEnabled()) AppLog.writeException(LiveViewActivity.this,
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
                    if (AppLog.isLoggingEnabled()) AppLog.writeException(LiveViewActivity.this, "Capture request failed", error);
                    try {
                        cameraEx.cancelTakePicture();
                    } catch (Throwable cancelError) {
                        if (AppLog.isLoggingEnabled()) AppLog.writeException(LiveViewActivity.this,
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
                        if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordPreviewRestored(SystemClock.uptimeMillis());
                        if (shutterSequenceActive) {
                            nextCaptureAllowedAt = SystemClock.uptimeMillis()
                                    + SHUTTER_PREVIEW_SETTLE_MS;
                            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                                    "Preview recovery started; delaying next shutter request by "
                                    + SHUTTER_PREVIEW_SETTLE_MS + "ms");
                        }
                        resumePreviewTracking();
                    } catch (Throwable restartError) {
                        if (AppLog.isLoggingEnabled()) AppLog.writeException(LiveViewActivity.this,
                                "Preview recovery after capture request failure failed", restartError);
                    }
                }
            }
        };

        // CameraEx magnification is asynchronous on this body. Wait for the
        // native full-frame callback before asking the camera to expose a still.
        if ((magnified || magnificationRequestPending) && cameraEx != null) {
            pendingCaptureAfterMagnificationStop = takePictureRequest;
            magnificationStopTimeout = new Runnable() {
                public void run() {
                    final Runnable pendingCapture = pendingCaptureAfterMagnificationStop;
                    if (pendingCapture == null) return;
                    pendingCaptureAfterMagnificationStop = null;
                    magnificationStopTimeout = null;
                    clearMagnificationState();
                    if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                            "Magnification-off callback not received within 900ms; continuing capture fallback");
                    handler.postDelayed(pendingCapture, 150L);
                }
            };
            handler.postDelayed(magnificationStopTimeout, 900L);
            try {
                if (AppLog.isLoggingEnabled()) AppLog.write(this,
                        "Requesting native magnification stop; waiting for disabled callback before capture");
                cameraEx.stopPreviewMagnification();
            } catch (Throwable error) {
                handler.removeCallbacks(magnificationStopTimeout);
                magnificationStopTimeout = null;
                pendingCaptureAfterMagnificationStop = null;
                clearMagnificationState();
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Native magnification stop failed: continuing capture: " + error);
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
                    if (AppLog.isLoggingEnabled()) AppLog.write(LiveViewActivity.this,
                            "Deferring next shutter request; A7 preview still settling for "
                            + remaining + "ms");
                    nextShutterCapture = this;
                    handler.postDelayed(this, remaining);
                    return;
                }
                if (queuedShutterPresses > 0) {
                    queuedShutterPresses--;
                    if (AppLog.isLoggingEnabled()) AppLog.write(LiveViewActivity.this,
                            "Starting queued shutter press; remaining queued=" + queuedShutterPresses);
                    capture();
                } else if (shutterHeld) {
                    if (AppLog.isLoggingEnabled()) AppLog.write(LiveViewActivity.this,
                            "Shutter remains held; starting next continuous frame");
                    capture();
                }
            }
        };
        long remaining = nextCaptureAllowedAt - SystemClock.uptimeMillis();
        long delay = Math.max(700L, remaining);
        if (AppLog.isLoggingEnabled()) AppLog.write(this, "Next burst frame scheduled in " + delay
                + "ms (minimum preview-ready interval=" + SHUTTER_PREVIEW_SETTLE_MS + "ms)");
        handler.postDelayed(nextShutterCapture, delay);
    }

    private void requestShutterCapture() {
        // Leave native magnification state intact here. capture() waits for Sony's
        // magnification-off callback before issuing the still-image request.
        shutterSequenceActive = true;
        long remaining = nextCaptureAllowedAt - SystemClock.uptimeMillis();
        if (capturing || !previewStarted || remaining > 0L) {
            queuedShutterPresses++;
            if (AppLog.isLoggingEnabled()) AppLog.write(this, "Shutter press queued; capturing=" + capturing
                    + " previewStarted=" + previewStarted + " previewSettleRemainingMs="
                    + Math.max(0L, remaining) + " queued=" + queuedShutterPresses);
            if (!capturing && previewStarted) scheduleNextShutterCapture();
            return;
        }
        capture();
    }

    private void stopPreviewOnly() {
        handler.removeCallbacks(previewSequenceFallback);
        if (previewSequenceRestart != null) {
            handler.removeCallbacks(previewSequenceRestart);
            previewSequenceRestart = null;
        }
        stopHalfPressMagnification("Preview surface destroyed");
        final Camera previewCamera = normalCamera;
        final CameraEx previewCameraEx = cameraEx;
        stopSonyPreviewReader(new Runnable() {
            public void run() {
                if (previewCamera != null && previewCamera == normalCamera && previewStarted) {
                    try { previewCamera.setPreviewCallback(null); } catch (Throwable ignored) {}
                    try {
                        if (faceDetectionStarted && previewCameraEx != null) {
                            previewCameraEx.stopFaceDetection();
                        }
                    } catch (Throwable ignored) {}
                    try { previewCamera.stopPreview(); } catch (Throwable ignored) {}
                }
                previewStarted = false;
                faceDetectionStarted = false;
                // The new Surface may have been created before asynchronous
                // CameraSequence shutdown completed. Re-check here as well as in
                // surfaceCreated(), otherwise that early surface callback can be
                // missed and leave Live View stopped.
                if (resumed && !cameraReleasePending && !capturing
                        && !shutterSequenceActive && surfaceHolder != null
                        && surfaceHolder.getSurface() != null
                        && surfaceHolder.getSurface().isValid()) {
                    openCameraIfNeeded();
                }
            }
        });
    }

    private void releaseCamera() {
        if (cameraReleasePending) return;
        cameraReleasePending = true;
        handler.removeCallbacks(previewSequenceFallback);
        if (previewSequenceRestart != null) {
            handler.removeCallbacks(previewSequenceRestart);
            previewSequenceRestart = null;
        }
        handler.removeCallbacks(resumeNativeDirectShutterTracking);
        nativeDirectShutterEnabled = false;
        clearPendingFaceUpdates();
        captureRequestSequence++;
        if (nextShutterCapture != null) handler.removeCallbacks(nextShutterCapture);
        nextShutterCapture = null;
        nextCaptureAllowedAt = 0L;
        shutterHeld = false;
        shutterSequenceActive = false;
        queuedShutterPresses = 0;
        if (magnificationStopTimeout != null) handler.removeCallbacks(magnificationStopTimeout);
        magnificationStopTimeout = null;
        cancelMagnificationRequestTimeout();
        pendingCaptureAfterMagnificationStop = null;
        stopSonyPreviewReader(new Runnable() {
            public void run() {
                finishCameraRelease();
            }
        });
    }

    /** Releases CameraEx only after the CameraSequence worker has released its handle. */
    private void finishCameraRelease() {
        if (cameraEx != null) {
            stopHalfPressMagnification("Camera released");
            if (capturing) {
                try {
                    cameraEx.cancelTakePicture();
                } catch (Throwable error) {
                    if (AppLog.isLoggingEnabled()) AppLog.writeException(this, "CameraEx capture cancel during release failed", error);
                }
            }
            clearCaptureShutterListener();
            if (autoPictureReviewControl != null) {
                if (cameraPictureReviewTimeSaved) {
                    try {
                        autoPictureReviewControl.setPictureReviewTime(cameraPictureReviewTime);
                    } catch (Throwable error) {
                        if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Could not restore native picture review time: " + error);
                    }
                }
                try {
                    cameraEx.setAutoPictureReviewControl(null);
                } catch (Throwable error) {
                    if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Could not release native picture review control: " + error);
                }
            }
            try { cameraEx.stopFaceDetection(); } catch (Throwable ignored) {}
            try { cameraEx.stopPreviewMagnification(); } catch (Throwable ignored) {}
            try { cameraEx.setPreviewMagnificationListener(null); } catch (Throwable ignored) {}
            try { cameraEx.setFaceDetectionListener(null); } catch (Throwable ignored) {}
        }
        if (normalCamera != null) {
            try { normalCamera.setPreviewCallback(null); } catch (Throwable ignored) {}
            try { normalCamera.stopPreview(); } catch (Throwable ignored) {}
        }
        if (cameraEx != null) {
            try { cameraEx.release(); } catch (Throwable error) {
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Camera release error: " + error);
            }
        }
        cameraEx = null;
        normalCamera = null;
        autoPictureReviewControl = null;
        cameraPictureReviewTimeSaved = false;
        previewStarted = false;
        faceDetectionStarted = false;
        capturing = false;
        clearMagnificationState();
        currentEye = null;
        resetEyeTrackingFilters();
        leftEyePoint = rightEyePoint = null;
        leftSharpness.reset();
        rightSharpness.reset();
        updateEyeOverlay();
        cameraReleasePending = false;
        if (resumed && surfaceHolder != null && surfaceHolder.getSurface() != null
                && surfaceHolder.getSurface().isValid()) {
            openCameraIfNeeded();
        }
    }

    private void clearEyeOverlayTargets() {
        resetPetCandidate();
        currentEye = null;
        leftEyePoint = null;
        rightEyePoint = null;
        leftEyeForSharpness = null;
        rightEyeForSharpness = null;
        leftEyeFilter.reset();
        rightEyeFilter.reset();
        leftSharpness.reset();
        rightSharpness.reset();
        smoothedMagnificationEye = null;
        updateEyeOverlay();
    }

    private void resetEyeTrackingFilters() {
        resetPetCandidate();
        resetPetFaceCandidate();
        petLockedLeft = null;
        petLockedRight = null;
        petLockedFaceRect = null;
        petFaceImageWidth = 0;
        petFaceImageHeight = 0;
        lastPetFaceAt = 0L;
        lastPetEyePairAt = 0L;
        petFaceFallbackActive = false;
        leftEyeFilter.reset();
        rightEyeFilter.reset();
        lastTrackedFaceId = -1;
        lastTrackedFaceAt = 0L;
        autoSelectedLeft = true;
        lockedSubjectFaceId = -1;
        lockedSubjectLastSeenAt = 0L;
        currentFaceCenter = null;
        smoothedMagnificationEye = null;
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

    private void updateEyeOverlay() {
        if (eyeOverlay != null) {
            SharpnessMeter selected = selectedSharpnessMeter();
            eyeOverlay.setTargets(leftEyePoint, rightEyePoint, currentEye, magnified,
                    false, magnifierX, magnifierY, magnificationFactor,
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
    private int calculateSharpness(byte[] frame, Point eye) {
        long startedAt = SystemClock.uptimeMillis();
        int result = calculateSharpnessInternal(frame, eye);
        if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordSharpnessCalculation(SystemClock.uptimeMillis() - startedAt);
        return result;
    }

    private int calculateSharpnessInternal(byte[] frame, Point eye) {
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
        long startedAt = SystemClock.uptimeMillis();
        int result = calculateSharpnessInternal(frame, eye);
        if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordSharpnessCalculation(SystemClock.uptimeMillis() - startedAt);
        return result;
    }

    private int calculateSharpnessInternal(Bitmap frame, Point eye) {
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
        int regionWidth = right - left;
        int regionHeight = bottom - top;
        if (regionWidth < 4 || regionHeight < 4) return -1;

        int requiredPixels = regionWidth * regionHeight;
        if (sharpnessPixelBuffer.length < requiredPixels) return -1;
        // One JNI read for the small eye ROI replaces hundreds of Bitmap.getPixel calls.
        frame.getPixels(sharpnessPixelBuffer, 0, regionWidth,
                left, top, regionWidth, regionHeight);

        long energy = 0L;
        int count = 0;
        for (int y = 1; y < regionHeight - 1; y += 2) {
            int row = y * regionWidth;
            for (int x = 1; x < regionWidth - 1; x += 2) {
                int gx = luminance(sharpnessPixelBuffer[row + x + 1])
                        - luminance(sharpnessPixelBuffer[row + x - 1]);
                int gy = luminance(sharpnessPixelBuffer[row + x + regionWidth])
                        - luminance(sharpnessPixelBuffer[row + x - regionWidth]);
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
            if (AppLog.isLoggingEnabled()) AppLog.write(this, "Sharpness state changed: eye=" + eyeName
                    + " state=" + (meter.good ? "GREEN" : "AMBER")
                    + " score=" + score + " floor=" + MIN_SHARPNESS_SCORE
                    + " relativeThreshold=" + SHARP_RELATIVE_THRESHOLD);
        }
    }

    private static String scoreText(SharpnessMeter meter) {
        return meter != null && meter.available ? String.valueOf((int) meter.score) : "--";
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void updateStatus(String message) {
        lastStatusMessage = message;
        String focusText = "L " + scoreText(leftSharpness) + "  R " + scoreText(rightSharpness);
        String holdText = eyeLossHoldSeconds == 0 ? "HOLD:SHUTTER"
                : "HOLD:" + eyeLossHoldSeconds + "s";
        holdText += "  MIN SS:" + EyeFocusSettings.minAutoIsoShutterLabel(
                minimumShutterSpeedDenominator);
        String previewText = previewCallbackSeen ? "PV:ANDROID"
                : (previewSequenceFrameSeen ? "PV:SONY"
                : (previewSequenceFailed ? "PV:N/A" : "PV:WAIT"));
        final String controls = shutterSequenceActive
                ? "S2: PHOTO  |  HOLD: CONTINUOUS  |  RELEASE: STOP"
                : (halfPressMagnificationEnabled
                    ? "S1: MAGNIFY  |  PLAY: PHOTO  |  S2: CAPTURE"
                    : "PLAY: PHOTO  |  S2: CAPTURE  |  MENU: CAMERA");
        final String text = message + "\n" + focusText + "  |  " + holdText
                + "  |  " + previewText + "\n" + controls;
        if (statusView != null) statusView.setText(text);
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

    private static String formatFactor(int ratio) {
        return String.format(java.util.Locale.US, "%.1fx", ratio / 100.0);
    }

    private Integer getSelectedMagnificationLevel() {
        if (magnificationNativeLevels.length == 0 || cameraEx == null) return null;
        int target = magnificationChoice == EyeFocusSettings.MAG_2X ? 200
                : (magnificationChoice == EyeFocusSettings.MAG_4X ? 400
                : (magnificationChoice == EyeFocusSettings.MAG_5_9X ? 590 : Integer.MAX_VALUE));
        Integer selected = null;
        int smallestDifference = Integer.MAX_VALUE;
        int maximumRatio = Integer.MIN_VALUE;
        Integer maximumLevel = null;
        for (int i = 0; i < magnificationNativeLevels.length; i++) {
            int level = magnificationNativeLevels[i];
            int ratio = magnificationRatios[i];
            if (ratio > maximumRatio) {
                maximumRatio = ratio;
                maximumLevel = Integer.valueOf(level);
            }
            int difference = Math.abs(ratio - target);
            if (difference < smallestDifference) {
                smallestDifference = difference;
                selected = Integer.valueOf(level);
            }
        }
        if (magnificationChoice == EyeFocusSettings.MAG_MAX) {
            if (AppLog.isLoggingEnabled()) {
                if (AppLog.isLoggingEnabled()) AppLog.write(this, "MAX magnification selected: nativeLevel="
                        + maximumLevel + " ratio=" + maximumRatio);
            }
            return maximumLevel;
        }
        return selected;
    }

    private int ratioForLevel(int level) {
        for (int i = 0; i < magnificationNativeLevels.length; i++) {
            if (magnificationNativeLevels[i] == level) {
                return Math.max(100, magnificationRatios[i]);
            }
        }
        if (cameraEx == null) return 100;
        try {
            return Math.max(100, cameraEx.getPreviewMagnificationRatio(level));
        } catch (Throwable ignored) {
            return 200;
        }
    }

    private void updateMagnifierLimit() {
        magnifierLimit = magnificationFactor > 100
                ? Math.max(0, 1000 - (100000 / magnificationFactor)) : 0;
    }

    private void updateEyeMagnification(Point eye) {
        if ((halfPressMagnificationEnabled && !halfShutterHeld) || cameraEx == null
                || !previewStarted || capturing || shutterSequenceActive || cameraMenuOpen
                || eye == null || magnificationRequestPending) return;

        int alphaPercent = sensitivity == EyeFocusSettings.SENS_LOW ? 22
                : (sensitivity == EyeFocusSettings.SENS_HIGH ? 68 : 43);
        if (smoothedMagnificationEye == null) {
            smoothedMagnificationEye = copyPoint(eye);
        } else {
            smoothedMagnificationEye.x += Math.round((eye.x - smoothedMagnificationEye.x)
                    * (alphaPercent / 100.0f));
            smoothedMagnificationEye.y += Math.round((eye.y - smoothedMagnificationEye.y)
                    * (alphaPercent / 100.0f));
        }

        long now = SystemClock.uptimeMillis();
        if (magnified) {
            int deadband = sensitivity == EyeFocusSettings.SENS_LOW ? 34
                    : (sensitivity == EyeFocusSettings.SENS_HIGH ? 9 : 18);
            if (now - lastMagnifierUpdateAt < 100L) return;
            if (Math.abs(smoothedMagnificationEye.x - magnifierX) < deadband
                    && Math.abs(smoothedMagnificationEye.y - magnifierY) < deadband) return;
        } else if (now - lastMagnifierUpdateAt < 160L) {
            return;
        }

        Integer level = magnified ? Integer.valueOf(selectedMagnificationLevel)
                : getSelectedMagnificationLevel();
        if (level == null) {
            updateStatus("Native eye magnification is unavailable on this camera");
            return;
        }
        setMagnificationAtLevel(level.intValue(), smoothedMagnificationEye.x,
                smoothedMagnificationEye.y);
    }

    private static final long MAGNIFICATION_CALLBACK_TIMEOUT_MS = 1000L;
    private static final long MAGNIFICATION_RETRY_DELAY_MS = 120L;
    private static final int MAX_MAGNIFICATION_TIMEOUT_RETRIES = 1;

    private void cancelMagnificationRequestTimeout() {
        magnificationRequestSequence++;
        if (magnificationRequestTimeout != null) {
            handler.removeCallbacks(magnificationRequestTimeout);
            magnificationRequestTimeout = null;
        }
    }

    private void scheduleMagnificationRequestTimeout() {
        cancelMagnificationRequestTimeout();
        final int requestId = magnificationRequestSequence;
        magnificationRequestTimeout = new Runnable() {
            public void run() {
                if (requestId != magnificationRequestSequence
                        || !magnificationRequestPending) return;
                magnificationRequestTimeout = null;
                magnificationRequestPending = false;
                magnified = false;
                magnificationFactor = 100;
                selectedMagnificationLevel = -1;
                magnificationEye = null;
                lastMagnifierUpdateAt = 0L;
                smoothedMagnificationEye = null;
                boolean retryTriggerActive = resumed && previewStarted
                        && (!halfPressMagnificationEnabled || halfShutterHeld)
                        && !capturing && !shutterSequenceActive && !cameraMenuOpen;
                final boolean retryScheduled = retryTriggerActive
                        && currentMagnificationTarget(SystemClock.uptimeMillis()) != null
                        && magnificationTimeoutRetries < MAX_MAGNIFICATION_TIMEOUT_RETRIES;
                if (retryScheduled) {
                    magnificationTimeoutRetries++;
                    final int retrySequence = requestId;
                    handler.postDelayed(new Runnable() {
                        public void run() {
                            if (retrySequence != magnificationRequestSequence
                                    || magnificationRequestPending || magnified
                                    || !resumed || !previewStarted
                                    || (halfPressMagnificationEnabled && !halfShutterHeld)
                                    || capturing || shutterSequenceActive || cameraMenuOpen) return;
                            Point retryTarget = currentMagnificationTarget(SystemClock.uptimeMillis());
                            if (retryTarget == null) return;
                            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                                    "Reasserting native " + (petFaceFallbackActive ? "face-centre" : "eye")
                                    + " magnification after missing callback (one bounded retry)");
                            updateEyeMagnification(copyPoint(retryTarget));
                        }
                    }, MAGNIFICATION_RETRY_DELAY_MS);
                }
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(LiveViewActivity.this,
                        "Native magnification callback timed out after "
                        + MAGNIFICATION_CALLBACK_TIMEOUT_MS
                        + "ms; pending state cleared; bounded retry=" + retryScheduled
                        + "; possible camera zoom retained until explicit stop");
                // Do not stop on timeout: the camera may have applied the request
                // but lost its callback. Reassert at most once while the trigger and
                // a fresh eye coordinate are still available.
            }
        };
        handler.postDelayed(magnificationRequestTimeout,
                MAGNIFICATION_CALLBACK_TIMEOUT_MS);
    }

    private void setMagnificationAtLevel(int level, int x, int y) {
        if (cameraEx == null || (halfPressMagnificationEnabled && !halfShutterHeld)
                || capturing || shutterSequenceActive || cameraMenuOpen) return;
        int factor = ratioForLevel(level);
        int limit = Math.max(0, 1000 - (100000 / factor));
        int nextX = EyeFocusSettings.clamp(x, -limit, limit);
        int nextY = EyeFocusSettings.clamp(y, -limit, limit);
        try {
            long requestStartedAt = SystemClock.uptimeMillis();
            magnificationRequestStartedAt = requestStartedAt;
            cameraEx.setPreviewMagnification(level, new Pair<Integer, Integer>(
                    Integer.valueOf(nextX), Integer.valueOf(nextY)));
            long requestReturnedAt = SystemClock.uptimeMillis();
            if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordMagnificationRequest(requestReturnedAt);
            magnificationRequestPending = true;
            magnificationMayBeActive = true;
            scheduleMagnificationRequestTimeout();
            selectedMagnificationLevel = level;
            magnificationFactor = factor;
            magnifierLimit = limit;
            magnifierX = nextX;
            magnifierY = nextY;
            magnificationEye = copyPoint(smoothedMagnificationEye);
            lastMagnifierUpdateAt = SystemClock.uptimeMillis();
            if (AppLog.isLoggingEnabled()) AppLog.write(this, (halfPressMagnificationEnabled ? "Half-press" : "Automatic")
                    + (petFaceFallbackActive ? " face-centre" : " eye")
                    + " magnification request level=" + level
                    + " factor=" + factor + " center=(" + nextX + "," + nextY + ")"
                    + " apiCallMs=" + (requestReturnedAt - requestStartedAt));
        } catch (Throwable error) {
            magnificationRequestPending = false;
            magnificationRequestStartedAt = 0L;
            if (AppLog.isLoggingEnabled()) AppLog.writeException(this, "Native eye magnification request failed", error);
            updateStatus("Eye magnification failed - see diagnostics");
        }
    }

    private void clearMagnificationState() {
        cancelMagnificationRequestTimeout();
        magnified = false;
        magnificationMayBeActive = false;
        magnificationRequestPending = false;
        magnificationTimeoutRetries = 0;
        magnificationRequestStartedAt = 0L;
        magnificationFactor = 100;
        selectedMagnificationLevel = -1;
        magnifierX = 0;
        magnifierY = 0;
        magnifierLimit = 0;
        magnificationEye = null;
        lastMagnifierUpdateAt = 0L;
        smoothedMagnificationEye = null;
        updateEyeOverlay();
    }

    private void stopHalfPressMagnification(String reason) {
        if (cameraEx != null && (magnified || magnificationMayBeActive
                || magnificationRequestPending || halfShutterHeld)) {
            try {
                cameraEx.stopPreviewMagnification();
                if (AppLog.isLoggingEnabled()) AppLog.write(this, "Native preview magnification stopped: " + reason);
            } catch (Throwable error) {
                if (AppLog.isLoggingEnabled()) AppLog.writeException(this, "Could not stop native preview magnification", error);
            }
        }
        clearMagnificationState();
        if (resumed && !cameraMenuOpen && !capturing && !shutterSequenceActive) {
            updateStatus(reason);
        }
    }

    private void setHalfShutterHeld(boolean pressed, String source) {
        polledHalfShutterPressed = pressed;
        if (halfShutterHeld == pressed) return;
        halfShutterHeld = pressed;
        if (pressed) {
            magnificationTimeoutRetries = 0;
            smoothedMagnificationEye = null;
            if (AppLog.isLoggingEnabled()) AppLog.write(this, "Half-shutter press detected via " + source
                    + "; mode=" + (halfPressMagnificationEnabled ? "half-press-only" : "automatic"));
            long pressAt = SystemClock.uptimeMillis();
            Point target = currentMagnificationTarget(pressAt);
            if (halfPressMagnificationEnabled && target != null) {
                updateEyeMagnification(target);
                if (AppLog.isLoggingEnabled()) {
                    if (currentEye != null) {
                        AppLog.writeEvent(LiveViewActivity.this,
                                "S1 zoom target=eye ageMs="
                                        + Math.max(0L, pressAt - lastEyeSeenAt));
                    } else {
                        AppLog.writeEvent(LiveViewActivity.this,
                                "S1 zoom target=face-centre ageMs="
                                        + Math.max(0L, pressAt - lastTrackedFaceAt)
                                        + " faceId=" + lastTrackedFaceId);
                    }
                }
            } else if (halfPressMagnificationEnabled) {
                if (AppLog.isLoggingEnabled()) {
                    long faceAge = lastTrackedFaceAt > 0L
                            ? Math.max(0L, pressAt - lastTrackedFaceAt) : -1L;
                    AppLog.writeWarning(LiveViewActivity.this,
                            "S1 held but no fresh eye/face-centre zoom target; faceAgeMs="
                                    + faceAge + " faceId=" + lastTrackedFaceId);
                }
                updateStatus("Half-press held - waiting for face/eye detection");
            }
        } else if (halfPressMagnificationEnabled) {
            stopHalfPressMagnification("Half-shutter released - full-frame preview");
        }
    }

    private final Runnable halfPressKeyMonitor = new Runnable() {
        public void run() {
            if (!resumed || isFinishing()) return;
            // ScalarInput status can briefly be invalid or lag a delivered Android
            // key event. Use it only as a fallback when this session has not received
            // any S1 key events from Android.
            if (!androidHalfPressEventsSeen) {
                int state = readHalfShutterPollState();
                if (state == 1) {
                    if (!polledHalfShutterPressed) {
                        halfShutterPressedPollSamples++;
                        if (halfShutterPressedPollSamples >= 2) {
                            setHalfShutterHeld(true, "ScalarInput key-status polling (debounced)");
                        }
                    }
                } else {
                    halfShutterPressedPollSamples = 0;
                    if (state == 0 && polledHalfShutterPressed) {
                        setHalfShutterHeld(false, "ScalarInput key-status polling");
                    }
                }
            }
            handler.postDelayed(this, 80L);
        }
    };

    private void openPhotoViewer() {
        if (photoViewerOpening || cameraMenuOpen || capturing
                || shutterSequenceActive || shutterHeld) return;
        photoViewerOpening = true;
        photoReviewReturnPending = true;
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Opening latest captured-photo viewer from PLAY button");
        try {
            startActivity(new Intent(this, PhotoViewerActivity.class));
        } catch (Throwable error) {
            photoViewerOpening = false;
            photoReviewReturnPending = false;
            if (AppLog.isLoggingEnabled()) AppLog.writeException(this, "Could not open last-photo viewer", error);
        }
    }

    private final Runnable captureKeyMonitor = new Runnable() {
        public void run() {
            if (!resumed || isFinishing()) return;
            if (shutterHeld && !androidFullShutterEventsSeen
                    && isScalarKeyKnownReleased(ScalarInput.ISV_KEY_S2)) {
                handleShutterReleased("ScalarInput key-status polling");
            }
            if (shutterHeld && !androidFullShutterEventsSeen) {
                handler.postDelayed(this, 80L);
            }
        }
    };

    private void noteAndroidFullShutterEvent(String source) {
        if (androidFullShutterEventsSeen) return;
        androidFullShutterEventsSeen = true;
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                "Android S2 key-event stream detected; ScalarInput release polling disabled ("
                        + source + ")");
        handler.removeCallbacks(captureKeyMonitor);
    }

    private void handleShutterReleased(String source) {
        if (!shutterHeld && !shutterSequenceActive) return;
        shutterHeld = false;
        handler.removeCallbacks(captureKeyMonitor);
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Physical shutter released via " + source
                + "; ending continuous capture and returning to face tracking");
        if (nativeDirectShutterEnabled) {
            scheduleNativeDirectShutterTrackingResume();
        } else {
            shutterSequenceActive = false;
            resumePreviewTracking();
        }
    }

    private final Runnable playbackKeyMonitor = new Runnable() {
        public void run() {
            if (!resumed || isFinishing()) return;
            boolean pressed = isPlaybackKeyPressed();
            if (pressed && !polledPlaybackKeyPressed && !photoViewerOpening
                    && !cameraMenuOpen && !capturing && !shutterSequenceActive) {
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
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
                AppLog.stopSession(LiveViewActivity.this);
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

    /** Returns 1=pressed, 0=released, -1=both ScalarInput states unavailable. */
    private int readHalfShutterPollState() {
        int first = readScalarKeyState(ScalarInput.ISV_KEY_S1_1);
        int second = readScalarKeyState(ScalarInput.ISV_KEY_S1_2);
        if (first == 1 || second == 1) return 1;
        if (first >= 0 || second >= 0) return 0;
        return -1;
    }

    private int readScalarKeyState(int scalarKey) {
        try {
            KeyStatus status = ScalarInput.getKeyStatus(scalarKey);
            if (status == null || status.valid != ScalarInput.VALID) return -1;
            return status.status == ScalarInput.STATUS_ON ? 1 : 0;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private void updateAndroidHalfPressKey(KeyEvent event, boolean pressed, String source) {
        boolean firstAndroidEvent = !androidHalfPressEventsSeen;
        androidHalfPressEventsSeen = true;
        if (isKey(event, ScalarInput.ISV_KEY_S1_1, -1)) androidS1_1Down = pressed;
        if (isKey(event, ScalarInput.ISV_KEY_S1_2, -1)) androidS1_2Down = pressed;
        halfShutterPressedPollSamples = 0;
        if (firstAndroidEvent && AppLog.isLoggingEnabled()) {
            AppLog.writeEvent(this,
                    "Android S1 key-event stream detected; ScalarInput polling will no longer override it");
        }
        setHalfShutterHeld(androidS1_1Down || androidS1_2Down, source);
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

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && isKey(event, ScalarInput.ISV_KEY_S2, KeyEvent.KEYCODE_CAMERA)) {
            noteAndroidFullShutterEvent("Android key-down");
            if (nativeDirectShutterEnabled) {
                // Record the press before forwarding it, then let Activity/firmware
                // dispatch deliver the hardware S2 event to CameraEx DirectShutter.
                if (event.getRepeatCount() == 0 && !shutterHeld) {
                    beginNativeDirectShutterSequence();
                }
                return super.dispatchKeyEvent(event);
            }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (isKey(event, ScalarInput.ISV_KEY_MENU, KeyEvent.KEYCODE_MENU)
                    || isKey(event, ScalarInput.ISV_KEY_SK1, -1)
                    || isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                    || isKey(event, ScalarInput.ISV_KEY_SK2, -1)
                    || isKey(event, ScalarInput.ISV_KEY_S1_1, -1)
                    || isKey(event, ScalarInput.ISV_KEY_S1_2, -1)
                    || isKey(event, ScalarInput.ISV_KEY_S2, KeyEvent.KEYCODE_CAMERA)
                    || isPlaybackKey(event)) {
                return onKeyDown(event.getKeyCode(), event);
            }
        } else if (event.getAction() == KeyEvent.ACTION_UP
                && (isKey(event, ScalarInput.ISV_KEY_S1_1, -1)
                || isKey(event, ScalarInput.ISV_KEY_S1_2, -1))) {
            updateAndroidHalfPressKey(event, false, "Android key-up");
            return true;
        } else if (event.getAction() == KeyEvent.ACTION_UP
                && (isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1))) {
            if (cameraMenuOpen) return super.dispatchKeyEvent(event);
            return onKeyUp(event.getKeyCode(), event);
        } else if (event.getAction() == KeyEvent.ACTION_UP
                && isKey(event, ScalarInput.ISV_KEY_S2, KeyEvent.KEYCODE_CAMERA)) {
            noteAndroidFullShutterEvent("Android key-up");
            handleShutterReleased("Android key-up");
            // In native direct-shutter mode, let the camera receive the physical
            // key-up so its continuous-drive sequence terminates at the right time.
            return nativeDirectShutterEnabled ? super.dispatchKeyEvent(event) : true;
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
                    stopHalfPressMagnification("Camera menu opened");
                    if (eyeOverlay != null) eyeOverlay.setVisibility(View.INVISIBLE);
                    if (statusView != null) statusView.setVisibility(View.INVISIBLE);
                    if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Camera MENU opened; directional and camera keys pass through");
                } else {
                    if (eyeOverlay != null) eyeOverlay.setVisibility(View.VISIBLE);
                    if (statusView != null) statusView.setVisibility(View.VISIBLE);
                    updateEyeOverlay();
                    updateStatus(lastStatusMessage);
                    if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Camera MENU closed; EyeFocus controls resumed");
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
        if (isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1)) {
            if (event.getRepeatCount() == 0) {
                deletePressed = true;
                deleteLongPressed = false;
                handler.removeCallbacks(deleteLongPress);
                handler.postDelayed(deleteLongPress, LoggingSessionDialog.LONG_PRESS_MS);
            }
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_S1_1, -1)
                || isKey(event, ScalarInput.ISV_KEY_S1_2, -1)) {
            // Half-press is a temporary magnifier trigger only; never invoke autofocus.
            if (event.getRepeatCount() == 0) {
                updateAndroidHalfPressKey(event, true, "Android key-down");
            }
            return true;
        }
        if (isKey(event, ScalarInput.ISV_KEY_S2, KeyEvent.KEYCODE_CAMERA)) {
            if (nativeDirectShutterEnabled) {
                if (event.getRepeatCount() == 0 && !shutterHeld) {
                    beginNativeDirectShutterSequence();
                }
                return super.onKeyDown(keyCode, event);
            }
            if (event.getRepeatCount() == 0) {
                shutterHeld = true;
                handler.removeCallbacks(captureKeyMonitor);
                if (!androidFullShutterEventsSeen) handler.postDelayed(captureKeyMonitor, 80L);
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Shutter pressed; entering EyeFocus-managed capture sequence");
                requestShutterCapture();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                || isKey(event, ScalarInput.ISV_KEY_SK2, -1)) {
            handler.removeCallbacks(deleteLongPress);
            if (deletePressed) {
                deletePressed = false;
                boolean wasLongPress = deleteLongPressed;
                deleteLongPressed = false;
                if (wasLongPress) {
                    AppExit.resetDeleteSequence();
                } else if (AppExit.registerDeletePress()) {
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
