package com.muzsielod.sonyeyefocus;

import android.graphics.Bitmap;
import android.graphics.Point;

/** Conservative paired-pupil heuristic for the explicitly selected PET mode. */
final class PetEyeDetector {
    static final class EyePair {
        final Point leftEye;
        final Point rightEye;
        final int score;

        EyePair(Point left, Point right, int confidence) {
            leftEye = left;
            rightEye = right;
            score = confidence;
        }
    }

    private static final int MAX_GRID_WIDTH = 192;
    private static final int MAX_GRID_HEIGHT = 144;
    private static final int MAX_CANDIDATES = 80;

    private int[] gray = new int[0];
    private int[] response = new int[0];
    private int[] centerLuma = new int[0];
    private int[] rowPixels = new int[0];
    private final int[] candidateX = new int[MAX_CANDIDATES];
    private final int[] candidateY = new int[MAX_CANDIDATES];
    private final int[] candidateScore = new int[MAX_CANDIDATES];
    private final int[] candidateCenter = new int[MAX_CANDIDATES];
    private int candidateCount;

    EyePair findEyePair(Bitmap source, DogFaceDetector.FaceRegion face) {
        if (source == null || source.isRecycled() || face == null) return null;
        final int width = source.getWidth();
        final int height = source.getHeight();
        if (width < 96 || height < 64) return null;

        int step = Math.max(1, Math.max(
                (width + MAX_GRID_WIDTH - 1) / MAX_GRID_WIDTH,
                (height + MAX_GRID_HEIGHT - 1) / MAX_GRID_HEIGHT));
        final int gridWidth = width / step;
        final int gridHeight = height / step;
        if (gridWidth < 48 || gridHeight < 32) return null;

        int gridSize = gridWidth * gridHeight;
        if (gray.length < gridSize) {
            gray = new int[gridSize];
            response = new int[gridSize];
            centerLuma = new int[gridSize];
        }
        if (rowPixels.length < width) rowPixels = new int[width];

        // Reuse a single row buffer: no full-resolution pixel bitmap or per-frame allocation.
        for (int y = 0; y < gridHeight; y++) {
            source.getPixels(rowPixels, 0, width, 0, y * step, width, 1);
            int row = y * gridWidth;
            for (int x = 0; x < gridWidth; x++) {
                int color = rowPixels[x * step];
                gray[row + x] = (((color >> 16) & 255) * 77
                        + ((color >> 8) & 255) * 150
                        + (color & 255) * 29) >> 8;
            }
        }

        for (int i = 0; i < gridSize; i++) {
            response[i] = 0;
            centerLuma[i] = 255;
        }

        // A candidate has a dark compact centre and a brighter surrounding ring.
        for (int y = 4; y < gridHeight - 4; y++) {
            int row = y * gridWidth;
            for (int x = 4; x < gridWidth - 4; x++) {
                int center = (gray[row + x]
                        + gray[row + x - 1] + gray[row + x + 1]
                        + gray[row - gridWidth + x]
                        + gray[row - gridWidth + x - 1] + gray[row - gridWidth + x + 1]
                        + gray[row + gridWidth + x]
                        + gray[row + gridWidth + x - 1] + gray[row + gridWidth + x + 1]) / 9;
                int ring = (
                        gray[(y - 3) * gridWidth + x - 3]
                        + gray[(y - 3) * gridWidth + x]
                        + gray[(y - 3) * gridWidth + x + 3]
                        + gray[y * gridWidth + x - 3]
                        + gray[y * gridWidth + x + 3]
                        + gray[(y + 3) * gridWidth + x - 3]
                        + gray[(y + 3) * gridWidth + x]
                        + gray[(y + 3) * gridWidth + x + 3]) / 8;
                int contrast = ring - center;
                if (center > 125 || ring < 100 || contrast < 24) continue;
                int score = contrast * 2 + (ring - 100) / 3 - center / 10;
                int index = row + x;
                response[index] = score;
                centerLuma[index] = center;
            }
        }

        candidateCount = 0;
        for (int y = 6; y < gridHeight - 6; y++) {
            int row = y * gridWidth;
            for (int x = 6; x < gridWidth - 6; x++) {
                int index = row + x;
                int score = response[index];
                if (score < 40) continue;
                boolean maximum = true;
                for (int dy = -2; dy <= 2 && maximum; dy++) {
                    int neighborRow = (y + dy) * gridWidth;
                    for (int dx = -2; dx <= 2; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int neighborIndex = neighborRow + x + dx;
                        int other = response[neighborIndex];
                        if (other > score || (other == score && neighborIndex < index)) {
                            maximum = false;
                            break;
                        }
                    }
                }
                if (maximum) {
                    int pixelX = x * step + step / 2;
                    int pixelY = y * step + step / 2;
                    // Search for eye-like points only inside the upper dog-face ROI.
                    if (face.containsEyeCandidate(pixelX, pixelY)) {
                        insertCandidate(x, y, score, centerLuma[index]);
                    }
                }
            }
        }

        if (candidateCount < 2) return null;
        int bestScore = 0;
        int bestLeft = -1;
        int bestRight = -1;
        // Reject very close pairs: these were a recurring source of false matches
        // in the first on-camera tests (small texture details / screen pixels).
        int faceGridWidth = Math.max(1, face.bounds.width() / step);
        int minSeparation = Math.max(4, faceGridWidth / 5);
        int maxSeparation = Math.max(minSeparation + 1, (faceGridWidth * 3) / 4);

        for (int i = 0; i < candidateCount; i++) {
            for (int j = i + 1; j < candidateCount; j++) {
                int dx = Math.abs(candidateX[i] - candidateX[j]);
                if (dx < minSeparation || dx > maxSeparation) continue;
                int dy = Math.abs(candidateY[i] - candidateY[j]);
                if (dy > Math.max(2, dx / 6)) continue;
                int scoreDifference = Math.abs(candidateScore[i] - candidateScore[j]);
                if (scoreDifference > 38) continue;
                int brightnessDifference = Math.abs(candidateCenter[i] - candidateCenter[j]);
                if (brightnessDifference > 48) continue;

                int pairScore = candidateScore[i] + candidateScore[j]
                        - dy * 4 - scoreDifference / 2 - brightnessDifference / 2;
                if (pairScore > bestScore) {
                    bestScore = pairScore;
                    bestLeft = candidateX[i] < candidateX[j] ? i : j;
                    bestRight = candidateX[i] < candidateX[j] ? j : i;
                }
            }
        }
        if (bestLeft < 0 || bestScore < 92) return null;

        int leftX = Math.min(width - 1, candidateX[bestLeft] * step + step / 2);
        int leftY = Math.min(height - 1, candidateY[bestLeft] * step + step / 2);
        int rightX = Math.min(width - 1, candidateX[bestRight] * step + step / 2);
        int rightY = Math.min(height - 1, candidateY[bestRight] * step + step / 2);
        return new EyePair(
                new Point(toCameraCoordinate(leftX, width), toCameraCoordinate(leftY, height)),
                new Point(toCameraCoordinate(rightX, width), toCameraCoordinate(rightY, height)),
                bestScore);
    }

    private void insertCandidate(int x, int y, int score, int center) {
        int position = candidateCount;
        if (position == MAX_CANDIDATES) {
            if (score <= candidateScore[position - 1]) return;
            position--;
        } else {
            candidateCount++;
        }
        while (position > 0 && candidateScore[position - 1] < score) {
            candidateX[position] = candidateX[position - 1];
            candidateY[position] = candidateY[position - 1];
            candidateScore[position] = candidateScore[position - 1];
            candidateCenter[position] = candidateCenter[position - 1];
            position--;
        }
        candidateX[position] = x;
        candidateY[position] = y;
        candidateScore[position] = score;
        candidateCenter[position] = center;
    }

    private static int toCameraCoordinate(int pixel, int dimension) {
        return EyeFocusSettings.clamp(
                (int) Math.round(pixel * 2000.0 / dimension - 1000.0), -1000, 1000);
    }
}
