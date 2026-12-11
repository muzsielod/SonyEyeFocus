package com.muzsielod.sonyeyefocus;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Typeface;
import android.view.View;

/** Draws an eye target over the camera-owned preview without replacing the preview surface. */
final class EyeFocusOverlay extends View {
    private static final int TRACKING = Color.rgb(255, 190, 45);
    private static final int SHARP = Color.rgb(0, 235, 115);
    private static final int SECONDARY = Color.rgb(70, 190, 255);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    private Point leftEye;
    private Point rightEye;
    private Point selectedEye;
    private boolean magnified;
    private boolean manual;
    private boolean sharpnessAvailable;
    private boolean sharpnessGood;
    private float sharpnessScore;

    EyeFocusOverlay(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        setWillNotDraw(false);
    }

    void setTargets(Point left, Point right, Point selected, boolean isMagnified,
                    boolean isManual, boolean hasSharpness, boolean isSharp, float score) {
        leftEye = copy(left);
        rightEye = copy(right);
        selectedEye = copy(selected);
        magnified = isMagnified;
        manual = isManual;
        sharpnessAvailable = hasSharpness;
        sharpnessGood = isSharp;
        sharpnessScore = score;
        invalidate();
    }

    private static Point copy(Point point) {
        return point == null ? null : new Point(point.x, point.y);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (selectedEye == null) return;

        if (magnified) {
            drawEye(canvas, getWidth() * 0.5f, getHeight() * 0.5f,
                    56.0f * density, true);
            return;
        }

        if (leftEye != null && !samePoint(leftEye, selectedEye)) {
            drawEye(canvas, mapX(leftEye.x), mapY(leftEye.y),
                    27.0f * density, false);
        }
        if (rightEye != null && !samePoint(rightEye, selectedEye)) {
            drawEye(canvas, mapX(rightEye.x), mapY(rightEye.y),
                    27.0f * density, false);
        }
        drawEye(canvas, mapX(selectedEye.x), mapY(selectedEye.y),
                42.0f * density, true);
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

    private void drawEye(Canvas canvas, float x, float y, float size, boolean selected) {
        int color;
        if (!selected) {
            color = SECONDARY;
        } else if (manual) {
            color = Color.CYAN;
        } else {
            color = sharpnessAvailable && sharpnessGood ? SHARP : TRACKING;
        }

        float half = size * 0.5f;
        float corner = size * 0.24f;
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth((selected ? 2.8f : 1.8f) * density);
        paint.setAlpha(selected ? 245 : 170);

        // Four corner brackets remain clear over both the full frame and magnified preview.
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
        canvas.drawCircle(x, y, 2.2f * density, paint);

        if (selected) {
            String label = manual ? "MANUAL"
                    : (!sharpnessAvailable ? "EYE" : (sharpnessGood ? "SHARP" : "ADJUST"));
            paint.setTextSize(11.0f * density);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setAlpha(245);
            float labelWidth = paint.measureText(label);
            float labelX = Math.max(3.0f, Math.min(getWidth() - labelWidth - 3.0f, x - labelWidth * 0.5f));
            float labelY = Math.max(14.0f * density, y - half - 5.0f * density);
            canvas.drawText(label, labelX, labelY, paint);
            if (sharpnessAvailable && !manual) {
                String score = String.valueOf((int) sharpnessScore);
                paint.setTextSize(9.0f * density);
                paint.setTypeface(Typeface.DEFAULT);
                float scoreWidth = paint.measureText(score);
                float scoreX = Math.max(3.0f, Math.min(getWidth() - scoreWidth - 3.0f,
                        x - scoreWidth * 0.5f));
                canvas.drawText(score, scoreX,
                        Math.min(getHeight() - 3.0f, y + half + 12.0f * density), paint);
            }
        }
    }
}
