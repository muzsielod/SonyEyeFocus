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
    private int sensorToDisplayRotation;
    private boolean mirrorSensorCoordinates;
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

    void setSensorToDisplayTransform(int clockwiseRotation, boolean mirror) {
        int normalized = ((clockwiseRotation % 360) + 360) % 360;
        if (normalized != 0 && normalized != 90
                && normalized != 180 && normalized != 270) normalized = 0;
        sensorToDisplayRotation = normalized;
        mirrorSensorCoordinates = mirror;
        invalidate();
    }

    private Point toDisplayCoordinates(Point sensorPoint) {
        if (sensorPoint == null) return null;
        int x = mirrorSensorCoordinates ? -sensorPoint.x : sensorPoint.x;
        int y = sensorPoint.y;
        switch (sensorToDisplayRotation) {
            case 90: return new Point(-y, x);
            case 180: return new Point(-x, -y);
            case 270: return new Point(y, -x);
            default: return new Point(x, y);
        }
    }

    private Rect faceBoundsInDisplayCoordinates() {
        if (faceBounds == null) return null;
        Point[] corners = new Point[] {
                toDisplayCoordinates(new Point(faceBounds.left, faceBounds.top)),
                toDisplayCoordinates(new Point(faceBounds.right, faceBounds.top)),
                toDisplayCoordinates(new Point(faceBounds.left, faceBounds.bottom)),
                toDisplayCoordinates(new Point(faceBounds.right, faceBounds.bottom))
        };
        int left = Integer.MAX_VALUE;
        int top = Integer.MAX_VALUE;
        int right = Integer.MIN_VALUE;
        int bottom = Integer.MIN_VALUE;
        for (int i = 0; i < corners.length; i++) {
            left = Math.min(left, corners[i].x);
            top = Math.min(top, corners[i].y);
            right = Math.max(right, corners[i].x);
            bottom = Math.max(bottom, corners[i].y);
        }
        return new Rect(left, top, right, bottom);
    }

    private static boolean samePoint(Point a, Point b) {
        return a != null && b != null && Math.abs(a.x - b.x) < 3 && Math.abs(a.y - b.y) < 3;
    }

    private float mapX(int x) {
        return ((x + 1000.0f) / 2000.0f) * getWidth();
    }

    private float mapY(int y) {
        return ((y + 1000.0f) / 2000.0f) * getHeight();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (AppLog.isLoggingEnabled() && sampleDeliveredAt > lastMeasuredSampleDeliveredAt) {
            lastMeasuredSampleDeliveredAt = sampleDeliveredAt;
            PerformanceMonitor.recordOverlayDraw(SystemClock.uptimeMillis(), sampleDeliveredAt);
        }
        // During native magnification the eye marker can be misleading because the
        // camera's zoomed preview and FaceInfo coordinates do not share a stable
        // display transform on every camera orientation. Keep the zoom area clear.
        // Eye brackets are meaningful only while a valid selected face rectangle
        // is available. Never draw eye markers outside (or independently of) it.
        if (magnified || selectedEye == null || faceBounds == null
                || faceBounds.right <= faceBounds.left
                || faceBounds.bottom <= faceBounds.top) return;

        Rect displayBounds = faceBoundsInDisplayCoordinates();
        if (displayBounds == null || displayBounds.right <= displayBounds.left
                || displayBounds.bottom <= displayBounds.top) return;

        float markerSize = 21.0f * density;
        float faceLeft = mapX(displayBounds.left);
        float faceTop = mapY(displayBounds.top);
        float faceRight = mapX(displayBounds.right);
        float faceBottom = mapY(displayBounds.bottom);

        Point displaySelected = toDisplayCoordinates(selectedEye);
        Point displayLeft = toDisplayCoordinates(leftEye);
        Point displayRight = toDisplayCoordinates(rightEye);

        if (displayLeft != null && !samePoint(displayLeft, displaySelected)) {
            drawEyeInsideFace(canvas, displayLeft, markerSize, false,
                    leftAvailable, leftGood, faceLeft, faceTop, faceRight, faceBottom);
        }
        if (displayRight != null && !samePoint(displayRight, displaySelected)) {
            drawEyeInsideFace(canvas, displayRight, markerSize, false,
                    rightAvailable, rightGood, faceLeft, faceTop, faceRight, faceBottom);
        }

        boolean selectedIsLeft = samePoint(selectedEye, leftEye);
        boolean hasScore = selectedIsLeft ? leftAvailable : rightAvailable;
        boolean isSharp = selectedIsLeft ? leftGood : rightGood;
        drawEyeInsideFace(canvas, displaySelected, markerSize, true,
                selectedAvailable || hasScore, selectedGood || isSharp,
                faceLeft, faceTop, faceRight, faceBottom);
    }

    /**
     * Clamp the whole bracket, including its stroke, to the current face rectangle.
     * If the face is small in the preview, shrink the bracket rather than letting
     * it spill across the face boundary.
     */
    private void drawEyeInsideFace(Canvas canvas, Point eye, float preferredSize,
                                   boolean selected, boolean hasScore, boolean isSharp,
                                   float faceLeft, float faceTop,
                                   float faceRight, float faceBottom) {
        float stroke = (selected ? 2.2f : 1.5f) * density;
        // The centre dot also occupies space, so include its radius when
        // calculating the maximum marker footprint.
        float minimumFootprint = Math.max(stroke, 3.0f * density);
        float availableSize = Math.min(faceRight - faceLeft,
                faceBottom - faceTop) - minimumFootprint;
        if (availableSize <= 0.0f) return;

        float size = Math.min(preferredSize, availableSize);
        float inset = Math.max((size + stroke) * 0.5f, 1.5f * density);
        float minX = faceLeft + inset;
        float maxX = faceRight - inset;
        float minY = faceTop + inset;
        float maxY = faceBottom - inset;
        if (minX > maxX || minY > maxY) return;

        float x = clamp(mapX(eye.x), minX, maxX);
        float y = clamp(mapY(eye.y), minY, maxY);
        drawEye(canvas, x, y, size, selected, hasScore, isSharp);
    }

    private static float clamp(float value, float minimum, float maximum) {
        return Math.max(minimum, Math.min(maximum, value));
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
