package com.muzsielod.sonyeyefocus;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.View;

/** Minimal eye brackets: colour is the focus estimate; the native zoom stays unobstructed. */
final class EyeFocusOverlay extends View {
    private static final int TRACKING = Color.rgb(255, 190, 45);
    private static final int SHARP = Color.rgb(0, 235, 115);
    private static final int SECONDARY = Color.rgb(155, 125, 255);
    private static final int MANUAL = Color.rgb(70, 205, 255);

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private Point leftEye;
    private Point rightEye;
    private Point selectedEye;
    private Rect faceBounds;
    private boolean magnified;
    private boolean manual;
    private boolean leftAvailable;
    private boolean leftGood;
    private boolean rightAvailable;
    private boolean rightGood;
    private boolean selectedAvailable;
    private boolean selectedGood;
    private long sampleDeliveredAt;
    private long lastMeasuredSampleDeliveredAt;

    EyeFocusOverlay(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        setWillNotDraw(false);
    }

    void setTargets(Point left, Point right, Point selected, Rect face,
                    boolean isMagnified,
                    boolean isManual, int zoomCenterX, int zoomCenterY, int zoomFactor,
                    boolean hasLeftScore, boolean leftIsSharp, float leftValue,
                    boolean hasRightScore, boolean rightIsSharp, float rightValue,
                    boolean hasSelectedScore, boolean selectedIsSharp, float selectedValue,
                    long deliveredAt) {
        // EyeFocus publishes new Point instances rather than mutating the ones
        // already handed to the overlay, so these references are safe to retain.
        // Avoid allocating three more Point objects on every face update.
        leftEye = left;
        rightEye = right;
        selectedEye = selected;
        faceBounds = face == null ? null : new Rect(face);
        magnified = isMagnified;
        manual = isManual;
        leftAvailable = hasLeftScore;
        leftGood = leftIsSharp;
        rightAvailable = hasRightScore;
        rightGood = rightIsSharp;
        selectedAvailable = hasSelectedScore;
        selectedGood = selectedIsSharp;
        sampleDeliveredAt = deliveredAt;
        invalidate();
    }

    private static boolean samePoint(Point a, Point b) {
        return a != null && b != null && Math.abs(a.x - b.x) < 2 && Math.abs(a.y - b.y) < 2;
    }

    private float mapX(int x) {
        return ((x + 1000.0f) / 2000.0f) * getWidth();
    }

    private float mapY(int y) {
        return ((y + 1000.0f) / 2000.0f) * getHeight();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final long deliveredAt = sampleDeliveredAt;
        final boolean recordSample = AppLog.isLoggingEnabled()
                && deliveredAt > 0L && deliveredAt > lastMeasuredSampleDeliveredAt;
        if (recordSample) lastMeasuredSampleDeliveredAt = deliveredAt;

        final int viewWidth = getWidth();
        final int viewHeight = getHeight();
        final long drawStartAt = SystemClock.uptimeMillis();
        final long drawStartNs = System.nanoTime();
        try {
            super.onDraw(canvas);
            drawEyeOverlay(canvas);
        } finally {
            if (recordSample) {
                long drawEndAt = SystemClock.uptimeMillis();
                long drawDurationUs = Math.max(0L, (System.nanoTime() - drawStartNs) / 1000L);
                long deliveryToDrawMs = Math.max(0L, drawEndAt - deliveredAt);
                PerformanceMonitor.recordOverlayDraw(drawEndAt, deliveredAt,
                        drawDurationUs, viewWidth, viewHeight);
                AppLog.writeEvent(getContext(),
                        "OVERLAY_DRAW deliveredUptimeMs=" + deliveredAt
                                + " drawStartUptimeMs=" + drawStartAt
                                + " drawEndUptimeMs=" + drawEndAt
                                + " deliveryToDrawMs=" + deliveryToDrawMs
                                + " onDrawDurationUs=" + drawDurationUs
                                + " overlay=" + viewWidth + "x" + viewHeight
                                + " magnified=" + magnified
                                + " hasSelectedEye=" + (selectedEye != null)
                                + " hasFaceBounds=" + (faceBounds != null));
            }
        }
    }

    private void drawEyeOverlay(Canvas canvas) {
        // During native magnification the eye marker can be misleading because the
        // camera's zoomed preview and FaceInfo coordinates do not share a stable
        // display transform on every camera orientation. Keep the zoom area clear.
        // Eye brackets are meaningful only while a valid selected face rectangle
        // is available. Never draw eye markers outside (or independently of) it.
        if (magnified || selectedEye == null || faceBounds == null
                || faceBounds.right <= faceBounds.left
                || faceBounds.bottom <= faceBounds.top) return;

        // Sony supplies the face rectangle and eye landmarks together in
        // FaceInfo. Keep their axes unchanged: an Android CameraInfo rotation
        // can disagree with the CameraEx preview path and swap the eyes
        // vertically relative to the camera's native face-detection frame.
        // faceBounds is the same 15% padded rectangle used by the point gate.
        float faceLeft = mapX(faceBounds.left);
        float faceTop = mapY(faceBounds.top);
        float faceRight = mapX(faceBounds.right);
        float faceBottom = mapY(faceBounds.bottom);

        float markerSize = 21.0f * density;
        float availableSize = Math.min(faceRight - faceLeft,
                faceBottom - faceTop) - 3.0f * density;
        if (availableSize <= 0.0f) return;
        markerSize = quantizeMarkerSize(
                Math.min(markerSize, Math.max(9.0f * density, availableSize)));

        // Use the exact padded gate rectangle for clipping. Marker centres remain
        // anchored to Sony's filtered eye coordinates; no edge translation occurs.
        int saveCount = canvas.save();
        canvas.clipRect(faceLeft, faceTop, faceRight, faceBottom);
        try {
            if (leftEye != null && !samePoint(leftEye, selectedEye)) {
                drawEyeNearFaceEdge(canvas, leftEye, markerSize, false,
                        leftAvailable, leftGood, faceLeft, faceTop, faceRight, faceBottom);
            }
            if (rightEye != null && !samePoint(rightEye, selectedEye)) {
                drawEyeNearFaceEdge(canvas, rightEye, markerSize, false,
                        rightAvailable, rightGood, faceLeft, faceTop, faceRight, faceBottom);
            }

            boolean selectedIsLeft = samePoint(selectedEye, leftEye);
            boolean hasScore = selectedIsLeft ? leftAvailable : rightAvailable;
            boolean isSharp = selectedIsLeft ? leftGood : rightGood;
            drawEyeNearFaceEdge(canvas, selectedEye, markerSize, true,
                    selectedAvailable || hasScore, selectedGood || isSharp,
                    faceLeft, faceTop, faceRight, faceBottom);
        } finally {
            canvas.restoreToCount(saveCount);
        }
    }

    /**
     * Preserve the measured eye centre while shrinking the bracket near the clip
     * boundary. A 9 dp floor keeps the marker legible; any remaining overflow is
     * clipped by the shared padded face envelope.
     */
    private void drawEyeNearFaceEdge(Canvas canvas, Point eye, float preferredSize,
                                     boolean selected, boolean hasScore, boolean isSharp,
                                     float faceLeft, float faceTop,
                                     float faceRight, float faceBottom) {
        if (eye == null) return;
        float x = mapX(eye.x);
        float y = mapY(eye.y);
        if (x < faceLeft || x > faceRight || y < faceTop || y > faceBottom) return;

        float stroke = (selected ? 2.2f : 1.5f) * density;
        float footprint = Math.max(stroke, 3.0f * density);
        float availableHalf = Math.min(Math.min(x - faceLeft, faceRight - x),
                Math.min(y - faceTop, faceBottom - y));
        float fitSize = availableHalf * 2.0f - footprint;
        float minimumSize = 9.0f * density;
        float size = Math.min(preferredSize, Math.max(minimumSize, fitSize));
        size = quantizeMarkerSize(size);
        drawEye(canvas, x, y, size, selected, hasScore, isSharp);
    }

    private float quantizeMarkerSize(float size) {
        // Quantising both the base size and edge fit prevents rectangle jitter
        // from turning into one-pixel bracket breathing. Floor to stay within
        // the current raw padded clip envelope.
        float quantum = 2.0f * density;
        return Math.max(9.0f * density,
                (float) Math.floor(size / quantum) * quantum);
    }

    private void drawEye(Canvas canvas, float x, float y, float size,
                         boolean selected, boolean hasScore, boolean isSharp) {
        int color;
        if (manual && selected) {
            color = MANUAL;
        } else if (hasScore && isSharp) {
            color = SHARP;
        } else if (selected || hasScore) {
            color = TRACKING;
        } else {
            color = SECONDARY;
        }

        float half = size * 0.5f;
        float corner = size * 0.27f;
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth((selected ? 2.2f : 1.5f) * density);
        paint.setAlpha(selected ? 245 : 210);

        canvas.drawLine(x - half, y - half, x - half + corner, y - half, paint);
        canvas.drawLine(x - half, y - half, x - half, y - half + corner, paint);
        canvas.drawLine(x + half, y - half, x + half - corner, y - half, paint);
        canvas.drawLine(x + half, y - half, x + half, y - half + corner, paint);
        canvas.drawLine(x - half, y + half, x - half + corner, y + half, paint);
        canvas.drawLine(x - half, y + half, x - half, y + half - corner, paint);
        canvas.drawLine(x + half, y + half, x + half - corner, y + half, paint);
        canvas.drawLine(x + half, y + half, x + half, y + half - corner, paint);

        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(245);
        canvas.drawCircle(x, y, 1.5f * density, paint);
    }
}
