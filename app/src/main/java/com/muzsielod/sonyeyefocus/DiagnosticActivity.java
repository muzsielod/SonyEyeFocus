package com.muzsielod.sonyeyefocus;

import android.app.Activity;
import android.graphics.Color;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.util.Pair;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.view.View;
import android.widget.Toast;

import com.sony.scalar.hardware.CameraEx;
import com.sony.scalar.meta.FaceInfo;
import com.sony.scalar.sysutil.ScalarInput;

import java.util.List;

public final class DiagnosticActivity extends Activity implements SurfaceHolder.Callback {
    private static final int MAX_VISIBLE_LOG_CHARS = 24000;
    private final Handler handler = new Handler();
    private final Object faceUpdateLock = new Object();
    private final StringBuilder visibleLog = new StringBuilder();
    private FaceInfo[] latestPendingFaces;
    private boolean hasPendingFaceUpdate;
    private boolean faceProcessorQueued;
    private long faceCallbackCount;
    private long faceCoalescedCount;
    private boolean exportInProgress;

    private SurfaceView previewView;
    private SurfaceHolder surfaceHolder;
    private TextView logView;
    private TextView performanceView;

    private final Runnable performanceUpdater = new Runnable() {
        public void run() {
            if (!resumed || isFinishing()) return;
            if (performanceView != null) {
                performanceView.setText(PerformanceMonitor.summary());
            }
            handler.postDelayed(this, 1000L);
        }
    };

    private CameraEx cameraEx;
    private Camera normalCamera;
    private boolean resumed;
    private boolean previewStarted;
    private boolean magnificationTestActive;
    private long lastFaceCallbackLog;
    private long lastNoFaceLog;
    private int callbacks;
    private int facesSeen;
    private List magnificationLevels;

    private final Runnable stopMagnificationTest = new Runnable() {
        public void run() {
            if (cameraEx == null || !magnificationTestActive) return;
            try {
                cameraEx.stopPreviewMagnification();
                magnificationTestActive = false;
                log("Magnification test finished; stopPreviewMagnification accepted.");
            } catch (Throwable error) {
                magnificationTestActive = false;
                log("Magnification test stop failed: " + error);
            }
        }
    };

    private final CameraEx.PreviewMagnificationListener magnificationListener =
            new CameraEx.PreviewMagnificationListener() {
        public void onChanged(final boolean enabled, final int factor, final int level,
                              final Pair coords, CameraEx source) {
            handler.post(new Runnable() {
                public void run() {
                    log("PreviewMagnificationListener.onChanged enabled=" + enabled
                            + " factor=" + factor + " level=" + level + " coords=" + coords);
                }
            });
        }

        public void onInfoUpdated(final boolean enabled, final Pair coords, CameraEx source) {
            handler.post(new Runnable() {
                public void run() {
                    log("PreviewMagnificationListener.onInfoUpdated enabled=" + enabled
                            + " coords=" + coords);
                }
            });
        }
    };

    private final Runnable faceProcessor = new Runnable() {
        public void run() {
            final FaceInfo[] faces;
            final long callbackNumber;
            final long coalescedNumber;
            synchronized (faceUpdateLock) {
                if (!hasPendingFaceUpdate) {
                    faceProcessorQueued = false;
                    return;
                }
                faces = latestPendingFaces;
                latestPendingFaces = null;
                hasPendingFaceUpdate = false;
                faceProcessorQueued = false;
                callbackNumber = faceCallbackCount;
                coalescedNumber = faceCoalescedCount;
            }
            callbacks++;
            if (faces == null || faces.length == 0) {
                if (System.currentTimeMillis() - lastNoFaceLog > 3000L) {
                    lastNoFaceLog = System.currentTimeMillis();
                    log("Face update #" + callbacks + "/" + callbackNumber
                            + ": 0 faces; coalesced=" + coalescedNumber);
                }
                return;
            }
            facesSeen += faces.length;
            if (System.currentTimeMillis() - lastFaceCallbackLog < 900L) return;
            lastFaceCallbackLog = System.currentTimeMillis();
            log("Face update #" + callbacks + "/" + callbackNumber + ": "
                    + faces.length + " face(s); coalesced=" + coalescedNumber);
            for (int i = 0; i < faces.length; i++) {
                FaceInfo face = faces[i];
                if (face == null) continue;
                log("  face[" + i + "] id=" + face.id + " score=" + face.score
                        + " rect=" + face.rect);
                log("    leftEye=" + face.leftEye + " rightEye=" + face.rightEye);
                log("    blink(left/right)=" + face.leftEyeBlink + "/" + face.rightEyeBlink
                        + " angle=" + face.faceAngle);
            }
        }
    };

    private final CameraEx.FaceDetectionListener faceListener =
            new CameraEx.FaceDetectionListener() {
        public void onFaceDetected(FaceInfo[] faces, CameraEx source) {
            if (source != cameraEx || !resumed) return;
            synchronized (faceUpdateLock) {
                faceCallbackCount++;
                if (hasPendingFaceUpdate) faceCoalescedCount++;
                latestPendingFaces = faces == null ? null : (FaceInfo[]) faces.clone();
                hasPendingFaceUpdate = true;
                if (!faceProcessorQueued) {
                    faceProcessorQueued = true;
                    if (!handler.post(faceProcessor)) faceProcessorQueued = false;
                }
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

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        TextView title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(19);
        title.setPadding(12, 5, 12, 5);
        title.setText("EYEFOCUS DIAGNOSTICS  |  ILCE-7");
        root.addView(title, new LinearLayout.LayoutParams(-1, 34));

        previewView = new SurfaceView(this);
        surfaceHolder = previewView.getHolder();
        surfaceHolder.setType(SurfaceHolder.SURFACE_TYPE_PUSH_BUFFERS);
        surfaceHolder.addCallback(this);
        root.addView(previewView, new LinearLayout.LayoutParams(-1, 190));

        TextView export = new TextView(this);
        export.setTextColor(Color.WHITE);
        export.setTextSize(15);
        export.setGravity(Gravity.CENTER);
        export.setPadding(12, 8, 12, 8);
        export.setBackgroundColor(Color.rgb(35, 75, 110));
        export.setText("EXPORT LOG FILE (.TXT)");
        export.setFocusable(true);
        export.setClickable(true);
        export.setOnClickListener(new View.OnClickListener() {
            public void onClick(View view) { exportDiagnostics(); }
        });
        root.addView(export, new LinearLayout.LayoutParams(-1, 42));

        performanceView = new TextView(this);
        performanceView.setTextColor(Color.rgb(185, 215, 230));
        performanceView.setTextSize(11);
        performanceView.setPadding(12, 6, 12, 6);
        performanceView.setBackgroundColor(Color.rgb(15, 25, 32));
        performanceView.setText(PerformanceMonitor.summary());
        root.addView(performanceView, new LinearLayout.LayoutParams(-1, 112));

        ScrollView scroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextColor(Color.rgb(205, 220, 205));
        logView.setTextSize(12);
        logView.setPadding(12, 8, 12, 8);
        scroll.addView(logView);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        TextView footer = new TextView(this);
        footer.setTextColor(Color.LTGRAY);
        footer.setTextSize(12);
        footer.setPadding(12, 5, 12, 5);
        footer.setText("ENTER: flush /mnt/sdcard/SonyEye/log.txt   S2: test magnification   DELETE: return\nLive diagnostic log: " + AppLog.filePath(this));
        root.addView(footer, new LinearLayout.LayoutParams(-1, 38));

        setContentView(root);
        setVisibleLog(AppLog.readRecent(this, MAX_VISIBLE_LOG_CHARS));
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, "Diagnostic screen opened.");
        log("Diagnostic screen opened by long-pressing Delete in the main menu.");
        log("Android release=" + android.os.Build.VERSION.RELEASE
                + " SDK=" + android.os.Build.VERSION.SDK_INT
                + " model=" + android.os.Build.MODEL);
        log("App target: original Sony A7 ILCE-7 firmware 3.20.");
        log("Diagnostic log path: " + AppLog.filePath(this));
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        handler.removeCallbacks(performanceUpdater);
        handler.post(performanceUpdater);
        if (surfaceHolder != null && surfaceHolder.getSurface() != null
                && surfaceHolder.getSurface().isValid()) openCamera();
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(stopMagnificationTest);
        handler.removeCallbacks(performanceUpdater);
        handler.removeCallbacks(faceProcessor);
        synchronized (faceUpdateLock) {
            latestPendingFaces = null;
            hasPendingFaceUpdate = false;
            faceProcessorQueued = false;
        }
        releaseCamera();
        super.onPause();
    }

    public void surfaceCreated(SurfaceHolder holder) {
        surfaceHolder = holder;
        openCamera();
    }

    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceHolder = null;
        releaseCamera();
    }

    private void openCamera() {
        if (!resumed || cameraEx != null || surfaceHolder == null) return;
        try {
            log("Opening CameraEx...");
            cameraEx = CameraEx.open(0, null);
            if (cameraEx == null) throw new IllegalStateException("CameraEx.open returned null");
            normalCamera = cameraEx.getNormalCamera();
            if (normalCamera == null) throw new IllegalStateException("getNormalCamera returned null");

            Camera.Parameters parameters = normalCamera.getParameters();
            Camera.Size size = parameters.getPreviewSize();
            log("Preview size=" + (size == null ? "unknown" : size.width + "x" + size.height));
            log("Focus mode=" + parameters.getFocusMode());

            CameraEx.ParametersModifier modifier = cameraEx.createParametersModifier(parameters);
            logFaceModes(modifier);
            logMagnificationLevels(modifier);

            cameraEx.setPreviewMagnificationListener(magnificationListener);
            cameraEx.setFaceDetectionListener(faceListener);
            log("FaceDetectionListener registered.");

            try {
                String mode = chooseFaceMode(modifier.getSupportedFaceDetectionModes());
                if (mode != null) {
                    modifier.setFaceDetectionMode(mode);
                    normalCamera.setParameters(parameters);
                    log("Face detection mode applied: " + mode);
                } else {
                    log("No enabled face-detection mode reported.");
                }
            } catch (Throwable error) {
                log("Face-detection mode configuration rejected; proceeding to test listener: " + error);
            }

            normalCamera.setPreviewDisplay(surfaceHolder);
            normalCamera.startPreview();
            previewStarted = true;
            log("Preview started successfully.");
            cameraEx.startFaceDetection(5);
            log("CameraEx.startFaceDetection(5) accepted. Waiting for callback...");
        } catch (Throwable error) {
            log("Camera diagnostic initialization failed: " + error);
        }
    }

    private void logFaceModes(CameraEx.ParametersModifier modifier) {
        try {
            List modes = modifier.getSupportedFaceDetectionModes();
            log("Supported face detection modes=" + modes);
            log("Current face detection mode=" + modifier.getFaceDetectionMode());
        } catch (Throwable error) {
            log("Face detection mode query failed: " + error);
        }
    }

    private void logMagnificationLevels(CameraEx.ParametersModifier modifier) {
        try {
            magnificationLevels = modifier.getSupportedPreviewMagnification();
            log("Supported native magnification levels=" + magnificationLevels);
            if (magnificationLevels != null) {
                for (int i = 0; i < magnificationLevels.size(); i++) {
                    Object item = magnificationLevels.get(i);
                    if (item instanceof Integer) {
                        int level = ((Integer) item).intValue();
                        try {
                            log("  level " + level + " => ratio "
                                    + cameraEx.getPreviewMagnificationRatio(level));
                        } catch (Throwable error) {
                            log("  ratio query failed for " + level + ": " + error);
                        }
                    }
                }
            }
        } catch (Throwable error) {
            magnificationLevels = null;
            log("Magnification level query failed: " + error);
        }
    }

    private String chooseFaceMode(List modes) {
        if (modes == null || modes.size() == 0) return null;
        if (modes.contains("auto")) return "auto";
        for (int i = 0; i < modes.size(); i++) {
            String value = String.valueOf(modes.get(i));
            if (!"off".equals(value)) return value;
        }
        return null;
    }

    private void testMagnification() {
        if (cameraEx == null || magnificationLevels == null || magnificationLevels.size() == 0) {
            log("Cannot test magnification: no levels available.");
            return;
        }
        try {
            Object item = magnificationLevels.get(0);
            if (!(item instanceof Integer)) {
                log("Magnification level has unexpected type: " + item);
                return;
            }
            int level = ((Integer) item).intValue();
            int ratio = cameraEx.getPreviewMagnificationRatio(level);
            log("Testing native magnification: level=" + level + " ratio=" + ratio);
            cameraEx.setPreviewMagnification(level, new Pair<Integer, Integer>(0, 0));
            magnificationTestActive = true;
            handler.removeCallbacks(stopMagnificationTest);
            handler.postDelayed(stopMagnificationTest, 1400L);
        } catch (Throwable error) {
            log("setPreviewMagnification test failed: " + error);
        }
    }

    private void releaseCamera() {
        if (cameraEx != null) {
            try { cameraEx.stopFaceDetection(); } catch (Throwable ignored) {}
            try { cameraEx.stopPreviewMagnification(); } catch (Throwable ignored) {}
            try { cameraEx.setFaceDetectionListener(null); } catch (Throwable ignored) {}
            try { cameraEx.setPreviewMagnificationListener(null); } catch (Throwable ignored) {}
        }
        if (normalCamera != null) {
            try { normalCamera.stopPreview(); } catch (Throwable ignored) {}
        }
        if (cameraEx != null) {
            try { cameraEx.release(); } catch (Throwable error) {
                log("Camera release failed: " + error);
            }
        }
        cameraEx = null;
        normalCamera = null;
        previewStarted = false;
        magnificationTestActive = false;
    }


    private void exportDiagnostics() {
        if (exportInProgress) {
            Toast.makeText(this, "Log export is already running", Toast.LENGTH_SHORT).show();
            return;
        }
        exportInProgress = true;
        Toast.makeText(this, "Exporting diagnostic log...", Toast.LENGTH_SHORT).show();
        final android.content.Context appContext = getApplicationContext();
        Thread exportThread = new Thread(new Runnable() {
            public void run() {
                final String result = AppLog.exportLog(appContext);
                handler.post(new Runnable() {
                    public void run() {
                        exportInProgress = false;
                        if (isFinishing()) return;
                        if (result.startsWith("EXPORT FAILED:")) {
                            Toast.makeText(DiagnosticActivity.this, result,
                                    Toast.LENGTH_LONG).show();
                            log(result);
                        } else {
                            Toast.makeText(DiagnosticActivity.this,
                                    "Log flushed to " + result, Toast.LENGTH_LONG).show();
                            log("Diagnostic log flushed and synced: " + result);
                        }
                    }
                });
            }
        }, "EyeFocusLogExport");
        exportThread.setPriority(Thread.NORM_PRIORITY - 1);
        exportThread.start();
    }

    private void setVisibleLog(String initialText) {
        visibleLog.setLength(0);
        if (initialText != null) visibleLog.append(initialText);
        trimVisibleLog();
        if (logView != null) logView.setText(visibleLog.toString());
    }

    private void appendVisibleLog(String line) {
        if (logView == null) return;
        visibleLog.append(line).append('\n');
        trimVisibleLog();
        logView.setText(visibleLog.toString());
    }

    private void trimVisibleLog() {
        if (visibleLog.length() <= MAX_VISIBLE_LOG_CHARS) return;
        int removeTo = visibleLog.length() - MAX_VISIBLE_LOG_CHARS;
        int newline = visibleLog.indexOf("\n", removeTo);
        if (newline >= 0 && newline + 1 < visibleLog.length()) removeTo = newline + 1;
        visibleLog.delete(0, removeTo);
        if (visibleLog.length() > MAX_VISIBLE_LOG_CHARS) {
            visibleLog.delete(0, visibleLog.length() - MAX_VISIBLE_LOG_CHARS);
        }
    }

    private void log(String message) {
        final String line = message;
        if (AppLog.isLoggingEnabled()) AppLog.writeEvent(this, message);
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            appendVisibleLog(line);
        } else {
            handler.post(new Runnable() {
                public void run() {
                    appendVisibleLog(line);
                }
            });
        }
    }

    private static int scan(KeyEvent event) {
        int value = event.getScanCode();
        return value == 0 ? event.getKeyCode() : value;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        int code = scan(event);
        if (code == ScalarInput.ISV_KEY_ENTER || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            if (event.getRepeatCount() == 0) exportDiagnostics();
            return true;
        }
        if (code == ScalarInput.ISV_KEY_S2 || keyCode == KeyEvent.KEYCODE_CAMERA) {
            if (event.getRepeatCount() == 0) testMagnification();
            return true;
        }
        if (code == ScalarInput.ISV_KEY_DELETE || code == ScalarInput.ISV_KEY_SK2) {
            if (event.getRepeatCount() == 0) finish();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
