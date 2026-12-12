package com.muzsielod.sonyeyefocus;

import android.graphics.Bitmap;
import android.graphics.PointF;

/** Conservative paired-eye heuristic for pet faces in low-resolution preview frames. */
final class PetEyeDetector {
    private PetEyeDetector() {}

    static PointF findEyePair(Bitmap source) {
        if (source == null || source.isRecycled()) return null;
        int width = source.getWidth();
        int height = source.getHeight();
        if (width < 64 || height < 48) return null;

        int step = Math.max(1, Math.max(width / 192, height / 144));
        int gridWidth = width / step;
        int gridHeight = height / step;
        if (gridWidth < 48 || gridHeight < 32) return null;

        int[][] luminance = new int[gridHeight][gridWidth];
        int[][] contrast = new int[gridHeight][gridWidth];
        for (int y = 0; y < gridHeight; y++) {
            for (int x = 0; x < gridWidth; x++) {
                int color = source.getPixel(x * step, y * step);
                luminance[y][x] = ((((color >> 16) & 255) * 77)
                        + (((color >> 8) & 255) * 150) + ((color & 255) * 29)) >> 8;
            }
        }

        int best = 0;
        int bestX = -1;
        int bestY = -1;
        int minGap = Math.max(5, gridWidth / 24);
        int maxGap = Math.max(minGap + 1, gridWidth / 3);
        int gapStep = Math.max(1, gridWidth / 80);

        // A candidate eye must be a dark local minimum with a brighter four-point ring.
        for (int y = 4; y < gridHeight / 2; y++) {
            for (int x = 3; x < gridWidth - 3; x++) {
                int ring = (luminance[y - 2][x] + luminance[y + 2][x]
                        + luminance[y][x - 2] + luminance[y][x + 2]) / 4;
                int value = ring - luminance[y][x];
                if (luminance[y][x] < 95 && value > 12) contrast[y][x] = value;
            }
        }

        for (int y = 4; y < gridHeight / 2; y++) {
            for (int x = 3; x < gridWidth - 3; x++) {
                if (contrast[y][x] < 16) continue;
                for (int gap = minGap; gap <= maxGap; gap += gapStep) {
                    int secondX = x + gap;
                    if (secondX >= gridWidth - 3) break;
                    if (contrast[y][secondX] < 16) continue;

                    // Reject strongly dissimilar spots; real eye pairs tend to have
                    // comparable darkness and local contrast even in imperfect light.
                    if (Math.abs(luminance[y][x] - luminance[y][secondX]) > 48) continue;
                    if (Math.abs(contrast[y][x] - contrast[y][secondX]) > 52) continue;

                    int verticalDifference = Math.abs(
                            luminance[y - 2][x] + luminance[y + 2][x]
                            - luminance[y - 2][secondX] - luminance[y + 2][secondX]) / 4;
                    int score = contrast[y][x] + contrast[y][secondX]
                            + Math.max(0, 24 - verticalDifference)
                            - Math.abs((x + secondX) - gridWidth) / 5;
                    if (score > best) {
                        best = score;
                        bestX = (x + secondX) / 2;
                        bestY = y;
                    }
                }
            }
        }

        // Higher floor than the first prototype; borderline pairs are not targets.
        if (bestX < 0 || best < 64) return null;
        float normalizedX = bestX * step * 2000.0f / width - 1000.0f;
        float normalizedY = bestY * step * 2000.0f / height - 1000.0f;
        return new PointF(Math.max(-1000, Math.min(1000, normalizedX)),
                Math.max(-1000, Math.min(1000, normalizedY)));
    }
}
