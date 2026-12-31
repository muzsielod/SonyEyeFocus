package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.ImageFormat;
import android.graphics.Typeface;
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
import android.widget.LinearLayout;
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
import java.util.Locale;

public final class LiveViewActivity extends Activity implements SurfaceHolder.Callback {
    private static final long SHARPNESS_SAMPLE_INTERVAL_MS = 180L;
    // Test whether allowing S1 processing to settle avoids a lost initial Sony callback.
    private static final long HALF_PRESS_MAGNIFICATION_START_DELAY_MS = 120L;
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

    /**
     * One Euro filter in normalized face-relative coordinates. Slow motion
     * receives stronger stabilization; fast motion raises the cutoff to reduce lag.
     * A short, speed-gated prediction compensates for the time between FaceInfo
     * delivery and drawing without extrapolating stationary eyes.
     */
    private static final class EyePointFilter {
        private static final long MISSING_EYE_GRACE_MS = 300L;
        private Point filtered;
        // Prediction is kept separate so only the visual overlay consumes it.
        private Point predicted;
        private Point previousRaw;
        private Point pendingJump;
        // The slow derivative remains the One Euro filter's input. A separate,
        // faster derivative is used only for the visual prediction.
        private float velocityX;
        private float velocityY;
        private float predictionVelocityX;
        private float predictionVelocityY;
        private static final float PREDICTION_VELOCITY_CUTOFF_HZ = 4.0f;
        private static final float MAX_DISPLAY_PREDICTION_OFFSET = 150.0f;
        private float lastPredictionSeconds;
        private boolean lastPredictionApplied;
        private boolean lastPredictionCapReached;
        private boolean lastPredictionEnvelopeFallback;
        private long lastAt;
        private boolean accepted;

        synchronized Point update(Point raw, long now, float sensitivityAlpha) {
            accepted = false;
            clearPredictionDiagnostics();
            if (raw == null) {
                if (filtered == null) {
                    predicted = null;
                    return null;
                }
                pendingJump = null;
                if (now - lastAt <= MISSING_EYE_GRACE_MS) {
                    // Hold both stable and visual positions through a brief
                    // metadata gap. Never extrapolate while the eye is missing.
                    predicted = copy(filtered);
                    return copy(filtered);
                }
                // The grace period starts at the last accepted measurement.
                filtered = null;
                predicted = null;
                previousRaw = null;
                pendingJump = null;
                velocityX = velocityY = 0.0f;
                predictionVelocityX = predictionVelocityY = 0.0f;
                lastAt = 0L;
                return null;
            }

            // This filter operates in face-relative coordinates (normally
            // +/-1000, with +/-1500 allowed by the padded face gate), not
            // absolute preview coordinates. The current face rectangle is
            // applied after filtering, so the eye follows face translation/scale
            // immediately without carrying an old absolute position into it.
            if (filtered == null || previousRaw == null || lastAt == 0L) {
                accepted = true;
                filtered = copy(raw);
                previousRaw = copy(raw);
                pendingJump = null;
                velocityX = velocityY = 0.0f;
                predictionVelocityX = predictionVelocityY = 0.0f;
                lastAt = now;
                predicted = copy(filtered);
                return copy(filtered);
            }

            long elapsedMs = now - lastAt;
            if (elapsedMs <= 0L) elapsedMs = 1L;
            if (elapsedMs > 500L) {
                accepted = true;
                filtered = copy(raw);
                previousRaw = copy(raw);
                pendingJump = null;
                velocityX = velocityY = 0.0f;
                predictionVelocityX = predictionVelocityY = 0.0f;
                lastAt = now;
                predicted = copy(filtered);
                return copy(filtered);
            }
            float dt = Math.max(0.001f, Math.min(0.5f, elapsedMs / 1000.0f));
            int dx = raw.x - filtered.x;
            int dy = raw.y - filtered.y;
            double distance = Math.sqrt((double) dx * dx + (double) dy * dy);

            // Retain the existing two-sample spike guard; genuine large movements
            // are accepted once the next FaceInfo sample confirms the new location.
            double jumpLimit = Math.max(115.0, 900.0 * dt);
            if (distance > jumpLimit) {
                if (pendingJump == null
                        || Math.abs(raw.x - pendingJump.x) > 85
                        || Math.abs(raw.y - pendingJump.y) > 85) {
                    pendingJump = copy(raw);
                    // Keep the accepted position and its timestamp together.
                    // Differencing against a rejected spike causes a reverse kick.
                    velocityX *= 0.5f;
                    velocityY *= 0.5f;
                    predictionVelocityX *= 0.5f;
                    predictionVelocityY *= 0.5f;
                    predicted = predictedPoint(0.0f);
                    return copy(filtered);
                }
                accepted = true;
                filtered = copy(raw);
                previousRaw = copy(raw);
                pendingJump = null;
                velocityX = velocityY = 0.0f;
                predictionVelocityX = predictionVelocityY = 0.0f;
                lastAt = now;
                predicted = copy(filtered);
                return copy(filtered);
            }

            accepted = true;
            pendingJump = null;
            float minCutoff;
            float beta;
            if (sensitivityAlpha <= 0.25f) {
                minCutoff = 0.70f;
                beta = 0.008f;
            } else if (sensitivityAlpha >= 0.55f) {
                minCutoff = 2.00f;
                beta = 0.025f;
            } else {
                minCutoff = 1.20f;
                beta = 0.015f;
            }

            float rawVelocityX = (raw.x - previousRaw.x) / dt;
            float rawVelocityY = (raw.y - previousRaw.y) / dt;
            float derivativeAlpha = alpha(1.0f, dt);
            velocityX += derivativeAlpha * (rawVelocityX - velocityX);
            velocityY += derivativeAlpha * (rawVelocityY - velocityY);

            // Faster prediction-only derivative. The One Euro derivative above
            // remains at 1 Hz, preserving the stable filtered point behaviour.
            float predictionDerivativeAlpha = alpha(PREDICTION_VELOCITY_CUTOFF_HZ, dt);
            predictionVelocityX += predictionDerivativeAlpha
                    * (rawVelocityX - predictionVelocityX);
            predictionVelocityY += predictionDerivativeAlpha
                    * (rawVelocityY - predictionVelocityY);

            float cutoffX = minCutoff + beta * Math.abs(velocityX);
            float cutoffY = minCutoff + beta * Math.abs(velocityY);
            float alphaX = alpha(cutoffX, dt);
            float alphaY = alpha(cutoffY, dt);
            filtered.x += Math.round(alphaX * (raw.x - filtered.x));
            filtered.y += Math.round(alphaY * (raw.y - filtered.y));
            previousRaw = copy(raw);
            lastAt = now;

            double predictionSpeed = Math.sqrt(
                    (double) predictionVelocityX * predictionVelocityX
                    + (double) predictionVelocityY * predictionVelocityY);
            // Estimate the presentation lead from the actual interval between
            // processed FaceInfo samples. A busy callback stream needs less
            // prediction than a sparse one; keep a hard 72 ms ceiling.
            float sampleIntervalSeconds = Math.min(0.12f, elapsedMs / 1000.0f);
            float predictionSeconds = predictionSpeed >= 90.0
                    ? sampleIntervalSeconds * 0.6f : 0.0f;
            predicted = predictedPoint(predictionSeconds);
            return copy(filtered);
        }

        synchronized boolean acceptedSample() {
            return accepted;
        }

        synchronized Point displayPoint() {
            return copy(predicted == null ? filtered : predicted);
        }

        private void clearPredictionDiagnostics() {
            lastPredictionSeconds = 0.0f;
            lastPredictionApplied = false;
            lastPredictionCapReached = false;
            lastPredictionEnvelopeFallback = false;
        }

        synchronized String predictionVelocityText() {
            return Math.round(predictionVelocityX) + "," + Math.round(predictionVelocityY);
        }

        synchronized int predictionHorizonMs() {
            return Math.round(lastPredictionSeconds * 1000.0f);
        }

        synchronized boolean predictionApplied() {
            return lastPredictionApplied;
        }

        synchronized boolean predictionCapReached() {
            return lastPredictionCapReached;
        }

        synchronized boolean predictionEnvelopeFallback() {
            return lastPredictionEnvelopeFallback;
        }

        private Point predictedPoint(float seconds) {
            if (filtered == null) return null;
            lastPredictionSeconds = Math.max(0.0f, seconds);
            lastPredictionApplied = false;
            lastPredictionCapReached = false;
            lastPredictionEnvelopeFallback = false;
            float offsetX = predictionVelocityX * seconds;
            float offsetY = predictionVelocityY * seconds;
            double distance = Math.sqrt(offsetX * offsetX + offsetY * offsetY);
            // These are face-relative units, not full-frame preview units. The
            // final pixel lead therefore scales with the detected face width.
            if (distance > MAX_DISPLAY_PREDICTION_OFFSET) {
                lastPredictionCapReached = true;
                float scale = MAX_DISPLAY_PREDICTION_OFFSET / (float) distance;
                offsetX *= scale;
                offsetY *= scale;
            }
            // The filter works in face-relative coordinates. The input gate
            // permits a 15% face-box margin, so retain that range here instead
            // of incorrectly pinning a prediction to +/-1000.
            int predictedX = Math.round(filtered.x + offsetX);
            int predictedY = Math.round(filtered.y + offsetY);
            // Do not extrapolate beyond the 15% padded face gate. Returning the
            // last filtered point avoids a one-frame edge stall followed by a snap.
            if (predictedX < -1300 || predictedX > 1300
                    || predictedY < -1300 || predictedY > 1300) {
                lastPredictionEnvelopeFallback = true;
                return copy(filtered);
            }
            Point result = new Point(
                    EyeFocusSettings.clamp(predictedX, -1500, 1500),
                    EyeFocusSettings.clamp(predictedY, -1500, 1500));
            lastPredictionApplied = seconds > 0.0f
                    && (result.x != filtered.x || result.y != filtered.y);
            return result;
        }

        private static float alpha(float cutoff, float dt) {
            float safeCutoff = Math.max(0.01f, cutoff);
            float tau = 1.0f / (float) (2.0 * Math.PI * safeCutoff);
            return 1.0f / (1.0f + tau / dt);
        }

        synchronized void reset() {
            filtered = null;
            predicted = null;
            previousRaw = null;
            pendingJump = null;
            velocityX = velocityY = 0.0f;
            predictionVelocityX = predictionVelocityY = 0.0f;
            clearPredictionDiagnostics();
            lastAt = 0L;
            accepted = false;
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
    private long latestPendingFaceDeliveredAt;
    private volatile long latestFaceInfoDeliveredAt;
    private boolean hasPendingFaceUpdate;
    private boolean faceProcessorQueued;

    private final Runnable faceProcessor = new Runnable() {
        public void run() {
            FaceInfo[] latest;
            long deliveredAt;
            synchronized (faceUpdateLock) {
                if (!hasPendingFaceUpdate) {
                    faceProcessorQueued = false;
                    return;
                }
                latest = latestPendingFaces;
                deliveredAt = latestPendingFaceDeliveredAt;
                latestPendingFaces = null;
                latestPendingFaceDeliveredAt = 0L;
                hasPendingFaceUpdate = false;
            }
            long startedAt = SystemClock.uptimeMillis();
            if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordFaceDeliveryToProcess(startedAt, deliveredAt);
            processFaces(latest, deliveredAt);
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

    private void queueFaceUpdate(FaceInfo[] faces, long deliveredAt) {
        synchronized (faceUpdateLock) {
            if (hasPendingFaceUpdate && AppLog.isLoggingEnabled()) PerformanceMonitor.recordFaceCoalesced();
            latestPendingFaces = faces == null ? null : (FaceInfo[]) faces.clone();
            latestPendingFaceDeliveredAt = deliveredAt;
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
            latestPendingFaceDeliveredAt = 0L;
            hasPendingFaceUpdate = false;
            faceProcessorQueued = false;
            handler.removeCallbacks(faceProcessor);
        }
    }

    private SurfaceView previewView;
    private SurfaceHolder surfaceHolder;
    private View exposureBar;
    private TextView shutterValueView;
    private TextView apertureValueView;
    private TextView exposureValueView;
    private TextView isoValueView;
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
    // Half-press-only mode waits before allowing any eye/face update to issue its first request.
    private boolean halfPressMagnificationInitialReady;
    private boolean halfPressMagnificationStartPending;
    private long halfPressMagnificationPressedAt;
    private boolean polledHalfShutterPressed;
    // Ignore a one-off stale ScalarInput "pressed" value during Live View startup.
    private int halfShutterPressedPollSamples;
    // Once Android delivers S1 key events, do not let an unsynchronised ScalarInput
    // poll override those authoritative press/release transitions.
    private boolean androidHalfPressEventsSeen;
    private final Runnable halfPressMagnificationStart = new Runnable() {
        public void run() {
            if (!halfPressMagnificationStartPending) return;
            halfPressMagnificationStartPending = false;
            if (!halfPressMagnificationEnabled || !halfShutterHeld) {
                halfPressMagnificationInitialReady = false;
                return;
            }

            // No S1-triggered or FaceInfo-triggered request is allowed before this point.
            halfPressMagnificationInitialReady = true;
            long now = SystemClock.uptimeMillis();
            long heldMs = halfPressMagnificationPressedAt > 0L
                    ? Math.max(0L, now - halfPressMagnificationPressedAt) : -1L;
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                    "S1_MAGNIFICATION_START scheduledDelayMs="
                            + HALF_PRESS_MAGNIFICATION_START_DELAY_MS
                            + " actualHeldMs=" + heldMs);

            Point target = currentMagnificationTarget(now);
            if (target == null) {
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(LiveViewActivity.this,
                        "S1_MAGNIFICATION_START no current eye/face target; waiting for FaceInfo");
                updateStatus("Half-press held - waiting for face/eye detection");
                return;
            }

            updateEyeMagnification(target);
            if (AppLog.isLoggingEnabled()) {
                if (currentEye != null) {
                    AppLog.writeEvent(LiveViewActivity.this,
                            "S1 zoom target=eye ageMs="
                                    + Math.max(0L, now - lastEyeSeenAt));
                } else {
                    AppLog.writeEvent(LiveViewActivity.this,
                            "S1 zoom target=face-centre ageMs="
                                    + Math.max(0L, now - lastTrackedFaceAt)
                                    + " faceId=" + lastTrackedFaceId);
                }
            }
        }
    };
    // As with S1, Android's physical S2 down/up events take priority over
    // ScalarInput polling once this camera session has delivered the stream.
    private boolean androidFullShutterEventsSeen;
    private boolean androidS1_1Down;
    private boolean androidS1_2Down;
    private boolean magnified;
    // A timed-out Sony callback does not prove that the camera rejected the
    // request. Preserve this uncertainty until an explicit stop or state callback.
    private boolean magnificationMayBeActive;
    private volatile boolean magnificationListenerRegistered;
    private volatile boolean magnificationRequestPending;
    private int magnificationTimeoutRetries;
    private volatile int magnificationCommandSequence;
    private volatile long magnificationRequestStartedAt;
    private volatile long magnificationRequestReturnedAt;
    private Runnable magnificationRequestTimeout;
    // Latest desired centre while one native magnification command is in flight.
    private Point pendingMagnificationTarget;
    private long pendingMagnificationTargetAt;
    private volatile int magnificationRequestSequence;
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
    private int previewSequenceEmptyFrames;
    private int previewSequenceErrors;
    private boolean cameraReleasePending;

    // Stable filtered points drive selection, sharpness and magnification.
    private volatile Point leftEyePoint;
    private volatile Point rightEyePoint;
    private volatile Point leftEyeForSharpness;
    private volatile Point rightEyeForSharpness;
    // Predicted points are presentation-only: they position visible brackets
    // slightly ahead without steering selection, sharpness or camera commands.
    private volatile Point leftEyeDisplayPoint;
    private volatile Point rightEyeDisplayPoint;
    private volatile Point currentDisplayEye;
    private Rect trackedFaceBounds;
    // Reused scratch rectangle; EyeFocusOverlay takes its one defensive copy.
    private final Rect paddedFaceBoundsScratch = new Rect();
    // Keep Sony FaceInfo rectangles and eye landmarks in their supplied
    // coordinate system throughout filtering and overlay rendering. The legacy
    // Android CameraInfo orientation is not a reliable transform contract for
    // the vendor-managed CameraEx preview on this camera.
    private final EyePointFilter leftEyeFilter = new EyePointFilter();
    private final EyePointFilter rightEyeFilter = new EyePointFilter();
    private int lastTrackedFaceId = -1;
    private long lastTrackedFaceAt;
    private boolean hasLastTrackedFaceRect;
    private int lastTrackedFaceLeft;
    private int lastTrackedFaceTop;
    private int lastTrackedFaceRight;
    private int lastTrackedFaceBottom;
    private boolean autoSelectedLeft = true;
    // Explicit side of the stable point returned by selectEye(), used to pair
    // it with the corresponding presentation-only prediction.
    private boolean selectedLeftSide = true;
    private boolean pendingAutoEyeSelectionLeft;
    private int pendingAutoEyeSelectionFrames;
    private final SharpnessMeter leftSharpness = new SharpnessMeter();
    private final SharpnessMeter rightSharpness = new SharpnessMeter();
    private long lastSharpnessSampleAt;
    private long lastSharpnessUiAt;
    private static final long EYE_OVERLAY_STALE_MS = 600L;
    // One shared tolerance envelope is used by eye-point gating and overlay clipping.
    private static final float FACE_EYE_GATE_PADDING_RATIO = 0.15f;
    // Bridge brief gaps in Sony eye metadata without keeping a stale face target indefinitely.
    private static final long FACE_CENTER_TARGET_MAX_AGE_MS = 2200L;
    private int eyeLossHoldSeconds = 4;
    private String lastStatusMessage = "Opening Sony camera...";

    private long lastEyeSeenAt;
    private long lastEyeLogAt;
    // Previous raw FaceInfo geometry for opt-in per-sample lag diagnostics.
    private long lastTrackingDiagnosticSampleAt;
    private boolean hasTrackingDiagnosticFaceBaseline;
    private int lastTrackingDiagnosticCenterX;
    private int lastTrackingDiagnosticCenterY;
    private int lastTrackingDiagnosticWidth;
    private int lastTrackingDiagnosticHeight;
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
            if (source != cameraEx || !resumed) return;
            long deliveredAt = SystemClock.uptimeMillis();
            if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordFaceCallback(deliveredAt);
            queueFaceUpdate(faces, deliveredAt);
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
            final long callbackArrivalAt = SystemClock.uptimeMillis();
            final long callbackArrivalNs = System.nanoTime();
            final int commandIdAtArrival = magnificationCommandSequence;
            final int timeoutGenerationAtArrival = magnificationRequestSequence;
            final boolean pendingAtArrival = magnificationRequestPending;
            final long requestStartedAtArrival = magnificationRequestStartedAt;
            final long requestReturnedAtArrival = magnificationRequestReturnedAt;
            final String callbackThread = Thread.currentThread().getName();
            if (AppLog.isLoggingEnabled()) {
                AppLog.writeEvent(LiveViewActivity.this,
                        "MAG_CALLBACK_ARRIVAL enabled=" + enabled
                                + " factor=" + factor + " level=" + level
                                + " coords=" + coords
                                + " commandId=" + commandIdAtArrival
                                + " timeoutGeneration=" + timeoutGenerationAtArrival
                                + " pendingAtArrival=" + pendingAtArrival
                                + " requestStartedAt=" + requestStartedAtArrival
                                + " requestReturnedAt=" + requestReturnedAtArrival
                                + " requestAgeMs=" + (requestStartedAtArrival > 0L
                                    ? Math.max(0L, callbackArrivalAt - requestStartedAtArrival) : -1L)
                                + " callbackThread=" + callbackThread
                                + " sourceIsCurrent=" + (source == cameraEx));
            }
            boolean queued = handler.post(new Runnable() {
                public void run() {
                    long dispatchAt = SystemClock.uptimeMillis();
                    long queueDelayUs = Math.max(0L, (System.nanoTime() - callbackArrivalNs) / 1000L);
                    boolean pendingAtDispatch = magnificationRequestPending;
                    int commandIdAtDispatch = magnificationCommandSequence;
                    int timeoutGenerationAtDispatch = magnificationRequestSequence;
                    if (AppLog.isLoggingEnabled()) {
                        AppLog.writeEvent(LiveViewActivity.this,
                                "MAG_CALLBACK_DISPATCH enabled=" + enabled
                                        + " commandIdAtArrival=" + commandIdAtArrival
                                        + " commandIdAtDispatch=" + commandIdAtDispatch
                                        + " timeoutGenerationAtArrival=" + timeoutGenerationAtArrival
                                        + " timeoutGenerationAtDispatch=" + timeoutGenerationAtDispatch
                                        + " pendingAtArrival=" + pendingAtArrival
                                        + " pendingAtDispatch=" + pendingAtDispatch
                                        + " callbackToHandlerUs=" + queueDelayUs
                                        + " requestAgeMs=" + (requestStartedAtArrival > 0L
                                            ? Math.max(0L, dispatchAt - requestStartedAtArrival) : -1L)
                                        + " handlerThread=" + Thread.currentThread().getName());
                    }
                    if (source != cameraEx) {
                        if (AppLog.isLoggingEnabled()) AppLog.writeWarning(LiveViewActivity.this,
                                "MAG_CALLBACK_IGNORED stale CameraEx source; commandIdAtArrival="
                                        + commandIdAtArrival);
                        return;
                    }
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
                        if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordMagnificationCallback(dispatchAt);
                    }
                    magnificationRequestPending = false;
                    magnificationTimeoutRetries = 0;
                    magnificationRequestStartedAt = 0L;
                    magnificationRequestReturnedAt = 0L;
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
                    if (enabled) flushPendingMagnificationTarget();
                    else pendingMagnificationTarget = null;
                    if (AppLog.isLoggingEnabled()) {
                        AppLog.writeEvent(LiveViewActivity.this,
                                "MAG_CALLBACK_APPLIED enabled=" + enabled
                                        + " commandIdAtArrival=" + commandIdAtArrival
                                        + " pendingAtDispatch=" + pendingAtDispatch
                                        + " effectiveCenter=(" + magnifierX + "," + magnifierY + ")");
                    }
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
                                        + " native eye magnification confirmed: level=" + level
                                        + " factor=" + factor + " center=("
                                        + magnifierX + "," + magnifierY + ")");
                        updateStatus(halfPressMagnificationEnabled
                                ? "Half-press focus assist active" : "Automatic eye tracking active");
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
            if (!queued && AppLog.isLoggingEnabled()) {
                AppLog.writeWarning(LiveViewActivity.this, "MAG_CALLBACK_DISPATCH_FAILED handler rejected callback; commandId="
                        + commandIdAtArrival + " enabled=" + enabled);
            }
        }

        public void onInfoUpdated(boolean enabled, Pair coords, CameraEx source) {
            if (AppLog.isLoggingEnabled()) {
                long callbackAt = SystemClock.uptimeMillis();
                AppLog.writeEvent(LiveViewActivity.this,
                        "MAG_INFO_UPDATED enabled=" + enabled + " coords=" + coords
                                + " commandId=" + magnificationCommandSequence
                                + " timeoutGeneration=" + magnificationRequestSequence
                                + " pending=" + magnificationRequestPending
                                + " requestAgeMs=" + (magnificationRequestStartedAt > 0L
                                    ? Math.max(0L, callbackAt - magnificationRequestStartedAt) : -1L)
                                + " callbackThread=" + Thread.currentThread().getName()
                                + " sourceIsCurrent=" + (source == cameraEx));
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
        eyeLossHoldSeconds = EyeFocusSettings.eyeLossHoldSeconds(this);
        subjectLockEnabled = EyeFocusSettings.subjectLock(this);
        lockedSubjectFaceId = -1;
        lockedSubjectLastSeenAt = 0L;
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Detection backend: Sony CameraEx human face detection only");

        // Keep the live image and eye overlay in their own region. The exposure
        // strip occupies a separate opaque black row below the preview, so no text
        // or translucent panel covers the scene being framed.
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        FrameLayout previewFrame = new FrameLayout(this);
        previewView = new SurfaceView(this);
        surfaceHolder = previewView.getHolder();
        surfaceHolder.setType(SurfaceHolder.SURFACE_TYPE_PUSH_BUFFERS);
        surfaceHolder.addCallback(this);
        previewFrame.addView(previewView,
                new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        eyeOverlay = new EyeFocusOverlay(this);
        eyeOverlay.setClickable(false);
        previewFrame.addView(eyeOverlay,
                new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        root.addView(previewFrame, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        exposureBar = createExposureBar();
        root.addView(exposureBar, new LinearLayout.LayoutParams(-1, dp(27)));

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
        halfPressMagnificationInitialReady = false;
        halfPressMagnificationStartPending = false;
        halfPressMagnificationPressedAt = 0L;
        polledHalfShutterPressed = false;
        halfShutterPressedPollSamples = 0;
        smoothedMagnificationEye = null;
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                "S1 startup state initialized as released; fallback press requires two consecutive pressed polls");
        if (eyeOverlay != null) eyeOverlay.setVisibility(View.VISIBLE);
        if (exposureBar != null) exposureBar.setVisibility(View.VISIBLE);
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
        cancelPendingHalfPressMagnificationStart("activity pause");
        halfPressMagnificationInitialReady = false;
        halfPressMagnificationPressedAt = 0L;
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
            registerExposureListeners();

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
            setupFaceDetection(parameters);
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

        if (subjectLockEnabled && eyeLossHoldSeconds == 0) {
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
            magnificationListenerRegistered = true;
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                    "PreviewMagnificationListener registered before native magnification setup");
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
            try {
                cameraEx.startFaceDetection(5);
                faceDetectionStarted = true;
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "CameraEx.startFaceDetection(5) requested");
            } catch (Throwable error) {
                faceDetectionStarted = false;
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "CameraEx face detection start failed: " + error);
            }
            updateExposureInfo();
            handler.removeCallbacks(previewSequenceFallback);
            if (previewLumaSupported) {
                handler.postDelayed(previewSequenceFallback, 1600L);
            } else {
                startSonyPreviewReader();
            }
            updateStatus(halfPressMagnificationEnabled
                    ? "Live view - full frame; half-press to magnify"
                    : "Live view - automatic eye magnification waiting for an eye");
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
        if (!faceDetectionStarted) {
            try {
                cameraEx.startFaceDetection(5);
                faceDetectionStarted = true;
            } catch (Throwable error) {
                faceDetectionStarted = false;
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Face detection restart after shutter release failed: " + error);
            }
        }

        updateExposureInfo();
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
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this, "Shutter listener cleanup failed: " + error);
        }
    }

    /**
     * Sony cameras may not invoke Android Camera.PreviewCallback at all.
     * CameraSequence is the Sony-specific pull-based preview path documented by
     * OpenMemories. It is started only as a fallback so the working native preview
     * and face tracking are not changed when the Android callback is available.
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
                            updateStatus(lastStatusMessage);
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

    private float faceRectIoU(FaceInfo face) {
        if (face == null || face.rect == null || !hasLastTrackedFaceRect) return 0.0f;
        int left = Math.max(lastTrackedFaceLeft, face.rect.left);
        int top = Math.max(lastTrackedFaceTop, face.rect.top);
        int right = Math.min(lastTrackedFaceRight, face.rect.right);
        int bottom = Math.min(lastTrackedFaceBottom, face.rect.bottom);
        long intersection = (long) Math.max(0, right - left)
                * (long) Math.max(0, bottom - top);
        long previousArea = (long) Math.max(0, lastTrackedFaceRight - lastTrackedFaceLeft)
                * (long) Math.max(0, lastTrackedFaceBottom - lastTrackedFaceTop);
        long currentArea = (long) Math.max(0, face.rect.right - face.rect.left)
                * (long) Math.max(0, face.rect.bottom - face.rect.top);
        long union = previousArea + currentArea - intersection;
        return union > 0L ? intersection / (float) union : 0.0f;
    }

    private void processFaces(FaceInfo[] faces, long deliveredAt) {
        if (!resumed || cameraMenuOpen || cameraEx == null || capturing || shutterSequenceActive) return;
        long now = SystemClock.uptimeMillis();
        latestFaceInfoDeliveredAt = deliveredAt > 0L ? deliveredAt : now;

        if (faces == null || faces.length == 0 || now - lastTrackedFaceAt > 300L) {
            pendingAutoEyeSelectionFrames = 0;
        }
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
        FaceInfo associated = null;
        float bestAssociationIoU = 0.0f;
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
            if (hasLastTrackedFaceRect && face.rect != null) {
                float overlap = faceRectIoU(face);
                if (overlap > bestAssociationIoU) {
                    bestAssociationIoU = overlap;
                    associated = face;
                }
            }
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
            } else if (associated != null && bestAssociationIoU >= 0.25f) {
                // Sony face IDs can churn; retain the geometrically continuous subject.
                best = associated;
                if (best.id >= 0) lockedSubjectFaceId = best.id;
                lockedSubjectLastSeenAt = now;
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                        "Subject lock retained by face-rectangle IoU=" + bestAssociationIoU
                                + " after FaceInfo ID change; new id=" + best.id);
            } else if (!subjectLockExpired(now)) {
                // Do not jump to a different person during the configured hold interval.
                pendingAutoEyeSelectionFrames = 0;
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
        } else if (best != null && (!subjectLockEnabled || lockedSubjectFaceId < 0)
                && previous == null && associated != null && bestAssociationIoU >= 0.25f
                && now - lastTrackedFaceAt < 1200L) {
            // Prefer the face overlapping the previous subject when Sony changes IDs.
            best = associated;
        }
        if (best == null) {
            pendingAutoEyeSelectionFrames = 0;
            return;
        }

        if (subjectLockEnabled && lockedSubjectFaceId < 0 && best.id >= 0) {
            lockedSubjectFaceId = best.id;
            lockedSubjectLastSeenAt = now;
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Subject lock acquired: FaceInfo id=" + lockedSubjectFaceId);
        }

        // Known-ID changes use the face-association boundary. If either ID is
        // unknown (including consecutive -1 samples), use a stricter geometry
        // threshold so a fast-moving continuous face is less likely to reset.
        boolean idChanged = lastTrackedFaceId >= 0 && best.id >= 0
                && best.id != lastTrackedFaceId;
        boolean idUnavailable = lastTrackedFaceId < 0 || best.id < 0;
        float previousFaceIoU = hasLastTrackedFaceRect ? faceRectIoU(best) : 0.0f;
        float subjectResetIoUThreshold = idUnavailable ? 0.15f : 0.25f;
        boolean subjectReplaced = (idChanged || idUnavailable)
                && hasLastTrackedFaceRect
                && previousFaceIoU < subjectResetIoUThreshold;
        if (subjectReplaced) {
            leftEyeFilter.reset();
            rightEyeFilter.reset();
            leftEyePoint = rightEyePoint = null;
            leftEyeDisplayPoint = rightEyeDisplayPoint = null;
            currentEye = currentDisplayEye = null;
            leftEyeForSharpness = rightEyeForSharpness = null;
            leftSharpness.reset();
            rightSharpness.reset();
            autoSelectedLeft = true;
            selectedLeftSide = true;
            pendingAutoEyeSelectionLeft = false;
            pendingAutoEyeSelectionFrames = 0;
            smoothedMagnificationEye = null;
            lastEyeSeenAt = 0L;
            lastEyeX = lastEyeY = Integer.MIN_VALUE;
            lastTrackingDiagnosticSampleAt = 0L;
            hasTrackingDiagnosticFaceBaseline = false;
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                    "Eye filters reset after subject identity discontinuity: oldId="
                            + lastTrackedFaceId + " newId=" + best.id
                            + " IoU=" + previousFaceIoU
                            + " resetThreshold=" + subjectResetIoUThreshold);
        }
        lastTrackedFaceId = best.id;
        lastTrackedFaceAt = now;
        if (best.rect != null && best.rect.right > best.rect.left
                && best.rect.bottom > best.rect.top) {
            hasLastTrackedFaceRect = true;
            lastTrackedFaceLeft = best.rect.left;
            lastTrackedFaceTop = best.rect.top;
            lastTrackedFaceRight = best.rect.right;
            lastTrackedFaceBottom = best.rect.bottom;
        } else {
            hasLastTrackedFaceRect = false;
        }
        trackedFaceBounds = normalizeFaceBounds(best.rect);
        currentFaceCenter = null;
        if (trackedFaceBounds != null) {
            currentFaceCenter = new Point(trackedFaceBounds.centerX(),
                    trackedFaceBounds.centerY());
        }

        // Smooth each eye relative to the moving face rectangle. This removes
        // the absolute-coordinate lag that used to leave filtered eyes behind
        // while the face box translated or changed size.
        // Do not snap real eye landmarks to the current face-box edge. Use a
        // loose 15% padded gate to reject unrelated points, then preserve the
        // original point through face-relative filtering.
        Point sonyLeft = normalizePoint(best.leftEye);
        Point sonyRight = normalizePoint(best.rightEye);
        Point rawLeft = gatePointToFace(sonyLeft, trackedFaceBounds);
        Point rawRight = gatePointToFace(sonyRight, trackedFaceBounds);
        Point relativeLeft = toFaceRelative(rawLeft, trackedFaceBounds);
        Point relativeRight = toFaceRelative(rawRight, trackedFaceBounds);
        // Keep ungated Sony-relative offsets for opt-in vendor-lag diagnostics.
        Point diagnosticRelativeLeft = toFaceRelative(sonyLeft, trackedFaceBounds);
        Point diagnosticRelativeRight = toFaceRelative(sonyRight, trackedFaceBounds);
        float alpha = sensitivity == EyeFocusSettings.SENS_LOW ? 0.24f
                : (sensitivity == EyeFocusSettings.SENS_HIGH ? 0.58f : 0.40f);
        Point filteredLeft = fromFaceRelative(
                leftEyeFilter.update(relativeLeft, now, alpha), trackedFaceBounds);
        Point filteredRight = fromFaceRelative(
                rightEyeFilter.update(relativeRight, now, alpha), trackedFaceBounds);
        Point displayLeft = fromFaceRelative(leftEyeFilter.displayPoint(), trackedFaceBounds);
        Point displayRight = fromFaceRelative(rightEyeFilter.displayPoint(), trackedFaceBounds);
        if (AppLog.isLoggingEnabled()) {
            PerformanceMonitor.recordFaceDeliveryToFilter(SystemClock.uptimeMillis(), latestFaceInfoDeliveredAt);
        }
        leftEyePoint = filteredLeft;
        rightEyePoint = filteredRight;
        leftEyeDisplayPoint = displayLeft;
        rightEyeDisplayPoint = displayRight;
        // Sharpness always samples stable, non-predicted eye positions.
        leftEyeForSharpness = copyPoint(filteredLeft);
        rightEyeForSharpness = copyPoint(filteredRight);
        Point eye = selectEye(leftEyeFilter.acceptedSample() && rightEyeFilter.acceptedSample());
        if (eye == null) {
            // A face can remain detected after its eye points disappear (blink,
            // profile turn, partial occlusion). Never keep drawing the previous eye.
            currentEye = null;
            currentDisplayEye = null;
            leftEyeForSharpness = null;
            rightEyeForSharpness = null;
            smoothedMagnificationEye = null;
            leftSharpness.reset();
            rightSharpness.reset();
            logTrackingSample(now, best.id, sonyLeft, sonyRight,
                    rawLeft, rawRight, diagnosticRelativeLeft, diagnosticRelativeRight,
                    relativeLeft, relativeRight, filteredLeft, filteredRight,
                    displayLeft, displayRight, null);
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
        // The explicit selected-side flag pairs the stable selection with
        // its corresponding presentation-only prediction.
        currentDisplayEye = selectedLeftSide ? displayLeft : displayRight;
        logTrackingSample(now, best.id, sonyLeft, sonyRight,
                rawLeft, rawRight, diagnosticRelativeLeft, diagnosticRelativeRight,
                relativeLeft, relativeRight, filteredLeft, filteredRight,
                displayLeft, displayRight, currentEye);
        if (!halfPressMagnificationEnabled || halfShutterHeld) {
            updateEyeMagnification(currentEye);
        }
        if (leftEyeFilter.acceptedSample() || rightEyeFilter.acceptedSample()) {
            lastEyeSeenAt = now;
        }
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

    private Point freshMagnificationTarget(long now) {
        if (currentEye != null && lastEyeSeenAt > 0L && now - lastEyeSeenAt <= 350L) {
            return currentEye;
        }
        if (currentFaceCenter != null && lastTrackedFaceAt > 0L
                && now - lastTrackedFaceAt <= 350L) {
            return currentFaceCenter;
        }
        return null;
    }

    private Point selectEye(boolean bothFresh) {
        Point left = leftEyePoint;
        Point right = rightEyePoint;

        if (eyeSelection == EyeFocusSettings.EYE_LEFT) {
            selectedLeftSide = left != null;
            return left != null ? left : right;
        }
        if (eyeSelection == EyeFocusSettings.EYE_RIGHT) {
            selectedLeftSide = right == null;
            return right != null ? right : left;
        }
        if (!bothFresh) {
            pendingAutoEyeSelectionFrames = 0;
            selectedLeftSide = left != null && (right == null || autoSelectedLeft);
            return selectedLeftSide ? left : right;
        }
        // AUTO prefers the eye nearer frame centre, but requires a clear margin
        // before switching sides so tiny coordinate noise cannot alternate eyes.
        long leftDistance = (long) left.x * left.x + (long) left.y * left.y;
        long rightDistance = (long) right.x * right.x + (long) right.y * right.y;
        boolean switchRequested = autoSelectedLeft
                ? rightDistance + 3600L < leftDistance
                : leftDistance + 3600L < rightDistance;
        if (switchRequested) {
            boolean requestedLeft = !autoSelectedLeft;
            if (pendingAutoEyeSelectionFrames > 0
                    && pendingAutoEyeSelectionLeft == requestedLeft) {
                pendingAutoEyeSelectionFrames++;
            } else {
                pendingAutoEyeSelectionLeft = requestedLeft;
                pendingAutoEyeSelectionFrames = 1;
            }
            if (pendingAutoEyeSelectionFrames >= 2) {
                autoSelectedLeft = requestedLeft;
                pendingAutoEyeSelectionFrames = 0;
            }
        } else {
            pendingAutoEyeSelectionFrames = 0;
        }
        selectedLeftSide = autoSelectedLeft;
        return selectedLeftSide ? left : right;
    }

    private Rect normalizeFaceBounds(Rect source) {
        if (source == null || source.right <= source.left || source.bottom <= source.top) {
            return null;
        }
        // Camera.Face / Sony FaceInfo rectangles use normalized sensor coordinates.
        // Unlike eye landmarks, a face rectangle is allowed to extend beyond
        // -1000..1000 at the edge of the field of view. Do not clamp or interpret
        // those valid over-range edges as preview-pixel coordinates.
        return new Rect(source);
    }

    private static Point gatePointToFace(Point point, Rect bounds) {
        if (point == null || bounds == null) return point;
        if (bounds.right <= bounds.left || bounds.bottom <= bounds.top) return null;
        // Apply the shared 15% envelope directly, without allocating a Rect for
        // each eye on every FaceInfo callback.
        int padX = Math.max(1,
                Math.round(bounds.width() * FACE_EYE_GATE_PADDING_RATIO));
        int padY = Math.max(1,
                Math.round(bounds.height() * FACE_EYE_GATE_PADDING_RATIO));
        if (point.x < bounds.left - padX || point.x > bounds.right + padX
                || point.y < bounds.top - padY || point.y > bounds.bottom + padY) return null;
        return point;
    }

    private Rect paddedFaceBoundsForOverlay() {
        Rect bounds = trackedFaceBounds;
        if (bounds == null || bounds.right <= bounds.left || bounds.bottom <= bounds.top) {
            return null;
        }
        int padX = Math.max(1,
                Math.round(bounds.width() * FACE_EYE_GATE_PADDING_RATIO));
        int padY = Math.max(1,
                Math.round(bounds.height() * FACE_EYE_GATE_PADDING_RATIO));
        paddedFaceBoundsScratch.set(bounds.left - padX, bounds.top - padY,
                bounds.right + padX, bounds.bottom + padY);
        return paddedFaceBoundsScratch;
    }

    private Point normalizePoint(Point source) {
        if (source == null) return null;
        // FaceInfo eye landmarks share Camera.Face's normalized sensor space.
        // Values outside that range are unsupported/sentinel metadata, not pixels.
        if (source.x < -1000 || source.x > 1000
                || source.y < -1000 || source.y > 1000) return null;
        return new Point(source.x, source.y);
    }

    private Point toFaceRelative(Point point, Rect bounds) {
        if (point == null) return null;
        if (bounds == null || bounds.width() <= 0 || bounds.height() <= 0) {
            return copyPoint(point);
        }
        int x = Math.round((point.x - bounds.centerX()) * 2000.0f / bounds.width());
        int y = Math.round((point.y - bounds.centerY()) * 2000.0f / bounds.height());
        // The loose input gate allows an eye to lie just beyond a tight
        // FaceInfo rectangle; preserve that offset instead of snapping it.
        return new Point(EyeFocusSettings.clamp(x, -1500, 1500),
                EyeFocusSettings.clamp(y, -1500, 1500));
    }

    private Point fromFaceRelative(Point relative, Rect bounds) {
        if (relative == null) return null;
        if (bounds == null || bounds.width() <= 0 || bounds.height() <= 0) {
            return copyPoint(relative);
        }
        int x = bounds.centerX() + Math.round(relative.x * bounds.width() / 2000.0f);
        int y = bounds.centerY() + Math.round(relative.y * bounds.height() / 2000.0f);
        return new Point(x, y);
    }

    private void capture() {
        if (cameraEx == null || normalCamera == null || capturing || !previewStarted) return;
        if (subjectLockEnabled && eyeLossHoldSeconds == 0) {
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
            magnificationListenerRegistered = false;
            try { cameraEx.setFaceDetectionListener(null); } catch (Throwable ignored) {}
            clearExposureListeners();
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
        trackedFaceBounds = null;
        currentEye = null;
        currentDisplayEye = null;
        lastTrackingDiagnosticSampleAt = 0L;
        hasTrackingDiagnosticFaceBaseline = false;
        leftEyePoint = null;
        rightEyePoint = null;
        leftEyeDisplayPoint = null;
        rightEyeDisplayPoint = null;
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
        trackedFaceBounds = null;
        leftEyeDisplayPoint = null;
        rightEyeDisplayPoint = null;
        currentDisplayEye = null;
        lastTrackingDiagnosticSampleAt = 0L;
        hasTrackingDiagnosticFaceBaseline = false;
        leftEyeFilter.reset();
        rightEyeFilter.reset();
        lastTrackedFaceId = -1;
        lastTrackedFaceAt = 0L;
        hasLastTrackedFaceRect = false;
        autoSelectedLeft = true;
        selectedLeftSide = true;
        pendingAutoEyeSelectionLeft = false;
        pendingAutoEyeSelectionFrames = 0;
        lockedSubjectFaceId = -1;
        lockedSubjectLastSeenAt = 0L;
        currentFaceCenter = null;
        smoothedMagnificationEye = null;
    }

    private static Point copyPoint(Point point) {
        return point == null ? null : new Point(point.x, point.y);
    }

    private static String pointText(Point point) {
        return point == null ? "none" : point.x + "," + point.y;
    }

    private static String pointDeltaText(Point display, Point stable) {
        if (display == null || stable == null) return "none";
        return (display.x - stable.x) + "," + (display.y - stable.y);
    }

    /**
     * Per-sample trace for offline separation of app-side lag from FaceInfo
     * metadata lag. This runs only during an explicitly enabled log session.
     */
    private void logTrackingSample(long now, int faceId,
                                   Point sonyLeft, Point sonyRight,
                                   Point acceptedLeft, Point acceptedRight,
                                   Point diagnosticRelativeLeft, Point diagnosticRelativeRight,
                                   Point acceptedRelativeLeft, Point acceptedRelativeRight,
                                   Point stableLeft, Point stableRight,
                                   Point displayLeft, Point displayRight,
                                   Point selectedEye) {
        if (!AppLog.isLoggingEnabled()) {
            lastTrackingDiagnosticSampleAt = 0L;
            hasTrackingDiagnosticFaceBaseline = false;
            return;
        }

        Rect bounds = trackedFaceBounds;
        long sampleIntervalMs = lastTrackingDiagnosticSampleAt > 0L
                ? Math.max(0L, now - lastTrackingDiagnosticSampleAt) : 0L;
        int centerX = bounds == null ? 0 : bounds.centerX();
        int centerY = bounds == null ? 0 : bounds.centerY();
        int width = bounds == null ? 0 : bounds.width();
        int height = bounds == null ? 0 : bounds.height();
        float centerVelocityX = 0.0f;
        float centerVelocityY = 0.0f;
        float widthRate = 0.0f;
        float heightRate = 0.0f;
        if (bounds != null && hasTrackingDiagnosticFaceBaseline && sampleIntervalMs > 0L) {
            float scale = 1000.0f / sampleIntervalMs;
            centerVelocityX = (centerX - lastTrackingDiagnosticCenterX) * scale;
            centerVelocityY = (centerY - lastTrackingDiagnosticCenterY) * scale;
            widthRate = (width - lastTrackingDiagnosticWidth) * scale;
            heightRate = (height - lastTrackingDiagnosticHeight) * scale;
        }

        long deliveryAgeMs = latestFaceInfoDeliveredAt > 0L
                ? Math.max(0L, now - latestFaceInfoDeliveredAt) : -1L;
        String faceText = bounds == null ? "none"
                : centerX + "," + centerY + " size=" + width + "x" + height;
        String selectedSide = selectedEye == null ? "none" : (selectedLeftSide ? "L" : "R");
        AppLog.writeEvent(this,
                "TRACK_SAMPLE sampleUptimeMs=" + now
                        + " deliveredUptimeMs=" + latestFaceInfoDeliveredAt
                        + " deliveryAgeMs=" + deliveryAgeMs
                        + " sampleIntervalMs=" + sampleIntervalMs
                        + " faceId=" + faceId
                        + " faceCenterSize=" + faceText
                        + " faceCenterVelocity=" + Math.round(centerVelocityX)
                        + "," + Math.round(centerVelocityY)
                        + " faceSizeRate=" + Math.round(widthRate)
                        + "," + Math.round(heightRate)
                        + " leftSony=" + pointText(sonyLeft)
                        + " leftGate=" + pointText(acceptedLeft)
                        + " leftRelSony=" + pointText(diagnosticRelativeLeft)
                        + " leftRelGate=" + pointText(acceptedRelativeLeft)
                        + " leftStable=" + pointText(stableLeft)
                        + " leftDisplay=" + pointText(displayLeft)
                        + " leftDisplayLead=" + pointDeltaText(displayLeft, stableLeft)
                        + " leftPredVelocity=" + leftEyeFilter.predictionVelocityText()
                        + " leftPredHorizonMs=" + leftEyeFilter.predictionHorizonMs()
                        + " leftPredApplied=" + leftEyeFilter.predictionApplied()
                        + " leftPredCapReached=" + leftEyeFilter.predictionCapReached()
                        + " leftPredEnvelopeFallback=" + leftEyeFilter.predictionEnvelopeFallback()
                        + " rightSony=" + pointText(sonyRight)
                        + " rightGate=" + pointText(acceptedRight)
                        + " rightRelSony=" + pointText(diagnosticRelativeRight)
                        + " rightRelGate=" + pointText(acceptedRelativeRight)
                        + " rightStable=" + pointText(stableRight)
                        + " rightDisplay=" + pointText(displayRight)
                        + " rightDisplayLead=" + pointDeltaText(displayRight, stableRight)
                        + " rightPredVelocity=" + rightEyeFilter.predictionVelocityText()
                        + " rightPredHorizonMs=" + rightEyeFilter.predictionHorizonMs()
                        + " rightPredApplied=" + rightEyeFilter.predictionApplied()
                        + " rightPredCapReached=" + rightEyeFilter.predictionCapReached()
                        + " rightPredEnvelopeFallback=" + rightEyeFilter.predictionEnvelopeFallback()
                        + " selected=" + selectedSide
                        + " overlay=" + (eyeOverlay == null ? 0 : eyeOverlay.getWidth())
                        + "x" + (eyeOverlay == null ? 0 : eyeOverlay.getHeight())
                        + " cameraPreview=" + previewWidth + "x" + previewHeight);

        lastTrackingDiagnosticSampleAt = now;
        if (bounds != null) {
            hasTrackingDiagnosticFaceBaseline = true;
            lastTrackingDiagnosticCenterX = centerX;
            lastTrackingDiagnosticCenterY = centerY;
            lastTrackingDiagnosticWidth = width;
            lastTrackingDiagnosticHeight = height;
        } else {
            hasTrackingDiagnosticFaceBaseline = false;
        }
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
            eyeOverlay.setTargets(leftEyeDisplayPoint, rightEyeDisplayPoint,
                    currentDisplayEye, paddedFaceBoundsForOverlay(), magnified,
                    false, magnifierX, magnifierY, magnificationFactor,
                    leftSharpness.available, leftSharpness.good, leftSharpness.score,
                    rightSharpness.available, rightSharpness.good, rightSharpness.score,
                    selected != null && selected.available,
                    selected != null && selected.good,
                    selected == null ? 0.0f : selected.score,
                    latestFaceInfoDeliveredAt);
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
        // Retain the latest operational message for diagnostics, but do not paint
        // it over the live image. The bottom strip is reserved for exposure data.
        lastStatusMessage = message;
    }

    private LinearLayout createExposureBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), 0, dp(4), 0);
        bar.setBackgroundColor(0xFF080808);

        addExposureCell(bar, "SHUTTER", 0);
        addExposureDivider(bar);
        addExposureCell(bar, "APERTURE", 1);
        addExposureDivider(bar);
        addExposureCell(bar, "EV", 2);
        addExposureDivider(bar);
        addExposureCell(bar, "ISO", 3);
        return bar;
    }

    private void addExposureCell(LinearLayout bar, String label, int field) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.HORIZONTAL);
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(dp(1), 0, dp(1), 0);

        TextView title = new TextView(this);
        title.setText(label);
        title.setTextColor(0xFF929292);
        title.setTextSize(8);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setSingleLine(true);

        TextView value = new TextView(this);
        value.setText("--");
        value.setTextColor(Color.WHITE);
        value.setTextSize(12);
        value.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        value.setGravity(Gravity.CENTER_VERTICAL);
        value.setSingleLine(true);

        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(-2, -2);
        titleParams.rightMargin = dp(3);
        cell.addView(title, titleParams);
        cell.addView(value, new LinearLayout.LayoutParams(-2, -2));

        if (field == 0) shutterValueView = value;
        else if (field == 1) apertureValueView = value;
        else if (field == 2) exposureValueView = value;
        else isoValueView = value;

        bar.addView(cell, new LinearLayout.LayoutParams(0, -1, 1.0f));
    }

    private void addExposureDivider(LinearLayout bar) {
        View divider = new View(this);
        divider.setBackgroundColor(0xFF303030);
        bar.addView(divider, new LinearLayout.LayoutParams(dp(1), dp(18)));
    }

    private void registerExposureListeners() {
        if (cameraEx == null) return;
        final CameraEx source = cameraEx;

        try {
            source.setApertureChangeListener(new CameraEx.ApertureChangeListener() {
                public void onApertureChange(final CameraEx.ApertureInfo info, CameraEx camera) {
                    if (camera != source || info == null) return;
                    final int aperture = info.currentAperture;
                    handler.post(new Runnable() {
                        public void run() {
                            if (source == cameraEx && apertureValueView != null) {
                                apertureValueView.setText(formatAperture(aperture));
                            }
                        }
                    });
                }
            });
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this,
                    "Aperture change listener unavailable: " + error);
        }

        try {
            source.setShutterSpeedChangeListener(new CameraEx.ShutterSpeedChangeListener() {
                public void onShutterSpeedChange(final CameraEx.ShutterSpeedInfo info, CameraEx camera) {
                    if (camera != source || info == null) return;
                    final Pair<Integer, Integer> speed = new Pair<Integer, Integer>(
                            Integer.valueOf(info.currentShutterSpeed_n),
                            Integer.valueOf(info.currentShutterSpeed_d));
                    handler.post(new Runnable() {
                        public void run() {
                            if (source == cameraEx && shutterValueView != null) {
                                shutterValueView.setText(formatShutterSpeed(speed));
                            }
                        }
                    });
                }
            });
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this,
                    "Shutter-speed change listener unavailable: " + error);
        }

        try {
            source.setAutoISOSensitivityListener(new CameraEx.AutoISOSensitivityListener() {
                public void onChanged(final int iso, CameraEx camera) {
                    if (camera != source) return;
                    handler.post(new Runnable() {
                        public void run() {
                            if (source == cameraEx && isoValueView != null) {
                                isoValueView.setText(formatIso(iso));
                            }
                        }
                    });
                }
            });
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this,
                    "Auto ISO change listener unavailable: " + error);
        }

        // This listener also catches manual ISO changes and refreshes EV compensation
        // from the parameters object supplied by Sony, without another getParameters call.
        try {
            source.setSettingChangedListener(new CameraEx.SettingChangedListener() {
                public void onChanged(final int[] types, final Camera.Parameters parameters,
                                      CameraEx camera) {
                    if (camera != source || parameters == null) return;
                    boolean isoChanged = false;
                    if (types != null) {
                        for (int i = 0; i < types.length; i++) {
                            if (types[i] == CameraEx.SettingChangedListener.TYPE_ISO_SENSITIVITY) {
                                isoChanged = true;
                                break;
                            }
                        }
                    }
                    final String compensation = formatExposureCompensation(parameters);
                    final String iso = isoChanged ? readIso(source, parameters) : null;
                    handler.post(new Runnable() {
                        public void run() {
                            if (source != cameraEx) return;
                            if (exposureValueView != null) exposureValueView.setText(compensation);
                            if (iso != null && isoValueView != null) isoValueView.setText(iso);
                        }
                    });
                }
            });
        } catch (Throwable error) {
            if (AppLog.isLoggingEnabled()) AppLog.writeWarning(this,
                    "Camera setting change listener unavailable: " + error);
        }
    }

    private void clearExposureListeners() {
        if (cameraEx == null) return;
        try { cameraEx.setApertureChangeListener(null); } catch (Throwable ignored) {}
        try { cameraEx.setShutterSpeedChangeListener(null); } catch (Throwable ignored) {}
        try { cameraEx.setAutoISOSensitivityListener(null); } catch (Throwable ignored) {}
        try { cameraEx.setSettingChangedListener(null); } catch (Throwable ignored) {}
    }

    private static String readIso(CameraEx source, Camera.Parameters parameters) {
        try {
            CameraEx.ParametersModifier modifier = source.createParametersModifier(parameters);
            return formatIso(modifier.getISOSensitivity());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String formatIso(int iso) {
        return iso > 0 && iso < 100000 ? String.valueOf(iso) : "AUTO";
    }

    private static String formatExposureCompensation(Camera.Parameters parameters) {
        if (parameters == null) return "--";
        try {
            float step = parameters.getExposureCompensationStep();
            if (step <= 0.0f) return "--";
            float ev = parameters.getExposureCompensation() * step;
            return Math.abs(ev) < 0.05f ? "±0.0" : String.format(Locale.US, "%+.1f", ev);
        } catch (Throwable ignored) {
            return "--";
        }
    }

    private void updateExposureInfo() {
        if (normalCamera == null || cameraEx == null) return;

        Camera.Parameters parameters;
        try {
            parameters = normalCamera.getParameters();
        } catch (Throwable ignored) {
            return;
        }

        CameraEx.ParametersModifier modifier;
        try {
            modifier = cameraEx.createParametersModifier(parameters);
        } catch (Throwable ignored) {
            return;
        }

        try {
            Pair<Integer, Integer> speed = modifier.getShutterSpeed();
            if (shutterValueView != null) shutterValueView.setText(formatShutterSpeed(speed));
        } catch (Throwable ignored) {}

        try {
            int aperture = modifier.getAperture();
            if (apertureValueView != null) apertureValueView.setText(formatAperture(aperture));
        } catch (Throwable ignored) {}

        try {
            int iso = modifier.getISOSensitivity();
            if (isoValueView != null) isoValueView.setText(formatIso(iso));
        } catch (Throwable ignored) {}

        if (exposureValueView != null) {
            exposureValueView.setText(formatExposureCompensation(parameters));
        }
    }

    private static String formatShutterSpeed(Pair<Integer, Integer> speed) {
        if (speed == null || speed.first == null || speed.second == null) return "--";
        int numerator = speed.first.intValue();
        int denominator = speed.second.intValue();
        if (numerator <= 0 || denominator <= 0) return "--";
        if (denominator == 1) return numerator + "\"";
        if (numerator == 1) return "1/" + denominator;
        return numerator + "/" + denominator;
    }

    private static String formatAperture(int aperture) {
        if (aperture <= 0) return "--";
        if (aperture % 100 == 0) return "f/" + (aperture / 100);
        return String.format(Locale.US, "f/%.1f", aperture / 100.0);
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
        if ((halfPressMagnificationEnabled
                && (!halfShutterHeld || !halfPressMagnificationInitialReady)) || cameraEx == null
                || !previewStarted || capturing || shutterSequenceActive || cameraMenuOpen
                || eye == null) return;

        // EyePointFilter already applies sensitivity-adaptive smoothing and prediction.
        // Do not add a second fixed-alpha filter here; it would reintroduce tracking lag.
        smoothedMagnificationEye = copyPoint(eye);

        if (magnificationRequestPending) {
            pendingMagnificationTarget = copyPoint(smoothedMagnificationEye);
            pendingMagnificationTargetAt = SystemClock.uptimeMillis();
            if (AppLog.isLoggingEnabled()) PerformanceMonitor.recordMagnificationCoalesced();
            return;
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

    /**
     * Re-issue only the newest target after Sony acknowledges the in-flight
     * request. Intermediate FaceInfo positions are deliberately discarded.
     */
    private void flushPendingMagnificationTarget() {
        Point target = pendingMagnificationTarget;
        long targetAt = pendingMagnificationTargetAt;
        pendingMagnificationTarget = null;
        pendingMagnificationTargetAt = 0L;
        long now = SystemClock.uptimeMillis();
        if (target != null && (targetAt <= 0L || now - targetAt > 350L)) {
            // Never chase a target that became stale while Sony was processing a command.
            target = copyPoint(freshMagnificationTarget(now));
        }
        if (target == null || !magnified || cameraEx == null || !previewStarted
                || capturing || shutterSequenceActive || cameraMenuOpen
                || (halfPressMagnificationEnabled
                && (!halfShutterHeld || !halfPressMagnificationInitialReady))
                || selectedMagnificationLevel < 0) return;

        int deadband = sensitivity == EyeFocusSettings.SENS_LOW ? 34
                : (sensitivity == EyeFocusSettings.SENS_HIGH ? 9 : 18);
        if (Math.abs(target.x - magnifierX) < deadband
                && Math.abs(target.y - magnifierY) < deadband) return;

        smoothedMagnificationEye = copyPoint(target);
        setMagnificationAtLevel(selectedMagnificationLevel, target.x, target.y);
    }

    // AUTO retains the original watchdog; HALF-PRESS ONLY gets a faster recovery experiment.
    private static final long AUTO_MAGNIFICATION_CALLBACK_TIMEOUT_MS = 1000L;
    private static final long HALF_PRESS_ONLY_MAGNIFICATION_CALLBACK_TIMEOUT_MS = 300L;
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
        final int commandId = magnificationCommandSequence;
        final long requestStartedAt = magnificationRequestStartedAt;
        final boolean halfPressOnlyRequest = halfPressMagnificationEnabled;
        final long callbackTimeoutMs = halfPressOnlyRequest
                ? HALF_PRESS_ONLY_MAGNIFICATION_CALLBACK_TIMEOUT_MS
                : AUTO_MAGNIFICATION_CALLBACK_TIMEOUT_MS;
        final String magnificationMode = halfPressOnlyRequest ? "HALF_PRESS_ONLY" : "AUTO";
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
                        && freshMagnificationTarget(SystemClock.uptimeMillis()) != null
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
                            long retryNow = SystemClock.uptimeMillis();
                            Point retryTarget = pendingMagnificationTarget != null
                                    && pendingMagnificationTargetAt > 0L
                                    && retryNow - pendingMagnificationTargetAt <= 350L
                                    ? copyPoint(pendingMagnificationTarget)
                                    : freshMagnificationTarget(retryNow);
                            pendingMagnificationTarget = null;
                            pendingMagnificationTargetAt = 0L;
                            if (retryTarget == null) return;
                            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                                    "Reasserting native eye magnification after missing callback (one bounded retry)");
                            updateEyeMagnification(copyPoint(retryTarget));
                        }
                    }, MAGNIFICATION_RETRY_DELAY_MS);
                }
                if (AppLog.isLoggingEnabled()) AppLog.writeWarning(LiveViewActivity.this,
                        "Native magnification callback timed out after "
                        + callbackTimeoutMs
                        + "ms; mode=" + magnificationMode
                        + " retryDelayMs=" + MAGNIFICATION_RETRY_DELAY_MS
                        + " commandId=" + commandId
                        + " timeoutGeneration=" + requestId
                        + " requestAgeMs=" + (requestStartedAt > 0L
                            ? Math.max(0L, SystemClock.uptimeMillis() - requestStartedAt) : -1L)
                        + " listenerRegistered=" + magnificationListenerRegistered
                        + " pending state cleared; bounded retry=" + retryScheduled
                        + "; possible camera zoom retained until explicit stop");
                // Do not stop on timeout: the camera may have applied the request
                // but lost its callback. Reassert at most once while the trigger and
                // a fresh eye coordinate are still available.
            }
        };
        handler.postDelayed(magnificationRequestTimeout, callbackTimeoutMs);
    }

    private void setMagnificationAtLevel(int level, int x, int y) {
        if (cameraEx == null || (halfPressMagnificationEnabled && !halfShutterHeld)
                || capturing || shutterSequenceActive || cameraMenuOpen) return;
        pendingMagnificationTarget = null;
        pendingMagnificationTargetAt = 0L;
        int factor = ratioForLevel(level);
        int limit = Math.max(0, 1000 - (100000 / factor));
        int nextX = EyeFocusSettings.clamp(x, -limit, limit);
        int nextY = EyeFocusSettings.clamp(y, -limit, limit);
        try {
            int commandId = ++magnificationCommandSequence;
            long requestStartedAt = SystemClock.uptimeMillis();
            magnificationRequestStartedAt = requestStartedAt;
            magnificationRequestReturnedAt = 0L;
            if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                    "MAG_REQUEST_BEGIN commandId=" + commandId
                            + " level=" + level + " factor=" + factor
                            + " center=(" + nextX + "," + nextY + ")"
                            + " listenerRegistered=" + magnificationListenerRegistered
                            + " thread=" + Thread.currentThread().getName());
            cameraEx.setPreviewMagnification(level, new Pair<Integer, Integer>(
                    Integer.valueOf(nextX), Integer.valueOf(nextY)));
            long requestReturnedAt = SystemClock.uptimeMillis();
            magnificationRequestReturnedAt = requestReturnedAt;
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
                    + " eye magnification request level=" + level
                    + " factor=" + factor + " center=(" + nextX + "," + nextY + ")"
                    + " commandId=" + commandId
                    + " apiCallMs=" + (requestReturnedAt - requestStartedAt)
                    + " requestReturnedAt=" + requestReturnedAt
                    + " listenerRegistered=" + magnificationListenerRegistered);
        } catch (Throwable error) {
            magnificationRequestPending = false;
            magnificationRequestStartedAt = 0L;
            magnificationRequestReturnedAt = 0L;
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
        magnificationRequestReturnedAt = 0L;
        magnificationFactor = 100;
        selectedMagnificationLevel = -1;
        magnifierX = 0;
        magnifierY = 0;
        magnifierLimit = 0;
        magnificationEye = null;
        pendingMagnificationTarget = null;
        pendingMagnificationTargetAt = 0L;
        lastMagnifierUpdateAt = 0L;
        smoothedMagnificationEye = null;
        updateEyeOverlay();
    }

    private void cancelPendingHalfPressMagnificationStart(String reason) {
        if (!halfPressMagnificationStartPending) return;
        if (handler != null) handler.removeCallbacks(halfPressMagnificationStart);
        halfPressMagnificationStartPending = false;
        halfPressMagnificationInitialReady = false;
        long heldMs = halfPressMagnificationPressedAt > 0L
                ? Math.max(0L, SystemClock.uptimeMillis() - halfPressMagnificationPressedAt) : -1L;
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this,
                "S1_MAGNIFICATION_CANCELLED reason=" + reason + " heldMs=" + heldMs);
    }

    private void stopHalfPressMagnification(String reason) {
        cancelPendingHalfPressMagnificationStart("stop: " + reason);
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
            halfPressMagnificationInitialReady = !halfPressMagnificationEnabled;
            halfPressMagnificationPressedAt = pressAt;
            if (halfPressMagnificationEnabled) {
                handler.removeCallbacks(halfPressMagnificationStart);
                halfPressMagnificationStartPending = true;
                handler.postDelayed(halfPressMagnificationStart,
                        HALF_PRESS_MAGNIFICATION_START_DELAY_MS);
                if (AppLog.isLoggingEnabled()) AppLog.writeEvent(LiveViewActivity.this,
                        "S1_MAGNIFICATION_DEFERRED delayMs="
                                + HALF_PRESS_MAGNIFICATION_START_DELAY_MS + " source=" + source);
            }
        } else {
            cancelPendingHalfPressMagnificationStart("S1 released");
            halfPressMagnificationInitialReady = false;
            halfPressMagnificationPressedAt = 0L;
            if (halfPressMagnificationEnabled) {
                stopHalfPressMagnification("Half-shutter released - full-frame preview");
            }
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
                try {
                    AppLog.stopSession(LiveViewActivity.this);
                } catch (Throwable ignored) {
                    // A diagnostic flush failure must not cancel an explicit exit request.
                }
                exitConfirmed = true;
                AppExit.exitApplication(LiveViewActivity.this);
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
                && !isKey(event, ScalarInput.ISV_KEY_DELETE, -1)
                && !isKey(event, ScalarInput.ISV_KEY_SK2, -1)) {
            AppExit.resetDeleteSequence();
        }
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
                    if (exposureBar != null) exposureBar.setVisibility(View.INVISIBLE);
                    if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Camera MENU opened; directional and camera keys pass through");
                } else {
                    if (eyeOverlay != null) eyeOverlay.setVisibility(View.VISIBLE);
                    if (exposureBar != null) exposureBar.setVisibility(View.VISIBLE);
                    updateEyeOverlay();
                    updateExposureInfo();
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
                    if (AppLog.isLoggingEnabled()) {
                        AppLog.writeEvent(this,
                                "Single short DELETE press in Live View; returning to application settings. A second press within one second still confirms exit.");
                    }
                    // Return to the application settings immediately. The first
                    // press timestamp is process-wide, so a quick second DELETE
                    // is still recognized by MainActivity after it resumes.
                    finish();
                }
            }
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }
}
