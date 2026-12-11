package com.muzsielod.sonyeyefocus;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Typeface;
import android.view.View;

/** Compact eye brackets with independent live sharpness scores for both detected eyes. */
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
    private boolean magnified;
    private boolean manual;
    private int zoomCenterX;
    private int zoomCenterY;
    private int zoomFactor = 100;
    private boolean leftAvailable;
    private boolean leftGood;
    private float leftScore;
    private boolean rightAvailable;
    private boolean rightGood;
    private float rightScore;
    private boolean selectedAvailable;
    private boolean selectedGood;
    private float selectedScore;

    EyeFocusOverlay(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        setWillNotDraw(false);
    }

    void setTargets(Point left, Point right, Point selected, boolean isMagnified,
                    boolean isManual, int zoomCenterX, int zoomCenterY, int zoomFactor,
                    boolean hasLeftScore, boolean leftIsSharp, float leftValue,
                    boolean hasRightScore, boolean rightIsSharp, float rightValue,
                    boolean hasSelectedScore, boolean selectedIsSharp, float selectedValue) {
        leftEye = copy(left);
        rightEye = copy(right);
        selectedEye = copy(selected);
        magnified = isMagnified;
        manual = isManual;
        this.zoomCenterX = zoomCenterX;
        this.zoomCenterY = zoomCenterY;
        this.zoomFactor = Math.max(100, zoomFactor);
        leftAvailable = hasLeftScore;
        leftGood = leftIsSharp;
        leftScore = leftValue;
        rightAvailable = hasRightScore;
        rightGood = rightIsSharp;
        rightScore = rightValue;
        selectedAvailable = hasSelectedScore;
        selectedGood = selectedIsSharp;
        selectedScore = selectedValue;
        invalidate();
    }

    private static Point copy(Point point) {
        return point == null ? null : new Point(point.x, point.y);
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
        if (selectedEye == null) return;

        float markerSize = 21.0f * density;
        if (magnified) {
            if (leftEye != null && !samePoint(leftEye, selectedEye)) {
                drawZoomedEye(canvas, leftEye, markerSize, false, "L",
                        leftAvailable, leftGood, leftScore);
            }
            if (rightEye != null && !samePoint(rightEye, selectedEye)) {
                drawZoomedEye(canvas, rightEye, markerSize, false, "R",
                        rightAvailable, rightGood, rightScore);
            }
            boolean selectedIsLeft = samePoint(selectedEye, leftEye);
            drawZoomedEye(canvas, selectedEye, markerSize, true,
                    selectedIsLeft ? "L" : "R", selectedAvailable, selectedGood, selectedScore);
            return;
        }

        if (leftEye != null && !samePoint(leftEye, selectedEye)) {
            drawEye(canvas, mapX(leftEye.x), mapY(leftEye.y),
                    markerSize, false, "L", leftAvailable, leftGood, leftScore);
        }
        if (rightEye != null && !samePoint(rightEye, selectedEye)) {
            drawEye(canvas, mapX(rightEye.x), mapY(rightEye.y),
                    markerSize, false, "R", rightAvailable, rightGood, rightScore);
        }

        boolean selectedIsLeft = samePoint(selectedEye, leftEye);
        drawEye(canvas, mapX(selectedEye.x), mapY(selectedEye.y),
                markerSize, true, selectedIsLeft ? "L" : "R",
                selectedAvailable, selectedGood, selectedScore);
    }

    private void drawZoomedEye(Canvas canvas, Point eye, float size, boolean selected,
                               String label, boolean hasScore, boolean isSharp, float score) {
        float scale = zoomFactor / 100.0f;
        float x = getWidth() * 0.5f
                + (eye.x - zoomCenterX) * (getWidth() * scale / 2000.0f);
        float y = getHeight() * 0.5f
                + (eye.y - zoomCenterY) * (getHeight() * scale / 2000.0f);
        float margin = size * 0.5f;
        if (x < -margin || x > getWidth() + margin
                || y < -margin || y > getHeight() + margin) return;
        drawEye(canvas, x, y, size, selected, label, hasScore, isSharp, score);
    }

    private void drawEye(Canvas canvas, float x, float y, float size, boolean selected,
                         String eyeLabel, boolean hasScore, boolean isSharp, float score) {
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
        canvas.drawCircle(x, y, 1.8f * density, paint);

        String state = !hasScore ? "--" : String.valueOf((int) score);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextSize((selected ? 9.5f : 8.5f) * density);
        float labelWidth = paint.measureText(eyeLabel);
        float labelX = Math.max(2.0f, Math.min(getWidth() - labelWidth - 2.0f,
                x - labelWidth * 0.5f));
        float labelY = Math.max(11.0f * density, y - half - 3.0f * density);
        canvas.drawText(eyeLabel, labelX, labelY, paint);

        paint.setTypeface(Typeface.DEFAULT);
        paint.setTextSize((selected ? 9.5f : 8.5f) * density);
        float scoreWidth = paint.measureText(state);
        float scoreX = Math.max(2.0f, Math.min(getWidth() - scoreWidth - 2.0f,
                x - scoreWidth * 0.5f));
        float scoreY = Math.max(10.0f * density,
                Math.min(getHeight() - 3.0f * density, y + half + 10.0f * density));
        canvas.drawText(state, scoreX, scoreY, paint);
    }
}
