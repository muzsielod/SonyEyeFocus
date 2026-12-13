package com.muzsielod.sonyeyefocus;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Low-resolution dog-face detector using a compact OpenCV-format Haar cascade.
 *
 * The classifier is evaluated in Java with integral images; no OpenCV native
 * library or modern Android ML runtime is required. This keeps the detector
 * compatible with the original A7's Android 2.3.7 / API 10 environment.
 */
final class DogFaceDetector {
    static final class FaceRegion {
        final Rect bounds;
        final int neighborCount;
        final int imageWidth;
        final int imageHeight;

        FaceRegion(Rect rect, int neighbors, int sourceWidth, int sourceHeight) {
            bounds = new Rect(rect);
            neighborCount = neighbors;
            imageWidth = sourceWidth;
            imageHeight = sourceHeight;
        }

        int centerX() { return bounds.centerX(); }
        int centerY() { return bounds.centerY(); }

        Point centerCameraPoint() {
            int x = clamp((int) Math.round(centerX() * 2000.0 / imageWidth - 1000.0),
                    -1000, 1000);
            int y = clamp((int) Math.round(centerY() * 2000.0 / imageHeight - 1000.0),
                    -1000, 1000);
            return new Point(x, y);
        }

        boolean containsEyeCandidate(int x, int y) {
            int w = bounds.width();
            int h = bounds.height();
            if (w <= 0 || h <= 0) return false;
            return x >= bounds.left + w / 10
                    && x <= bounds.right - w / 10
                    && y >= bounds.top + h / 12
                    && y <= bounds.top + (h * 68) / 100;
        }
    }

    private static final String MODEL_ASSET = "dog-cascade-40x40-rev2.xml";
    private static final int BASE_WIDTH = 40;
    private static final int BASE_HEIGHT = 40;
    private static final int MAX_ANALYSIS_WIDTH = 320;
    private static final int MIN_NEIGHBORS = 3;
    private static final int MAX_CLUSTERS = 80;
    private static final double SCALE_FACTOR = 1.10;

    private static final Pattern STAGE_PATTERN = Pattern.compile(
            "<_>\\s*<maxWeakCount>[^<]*</maxWeakCount>\\s*"
            + "<stageThreshold>([^<]+)</stageThreshold>\\s*"
            + "<weakClassifiers>(.*?)</weakClassifiers>\\s*</_>",
            Pattern.DOTALL);
    private static final Pattern WEAK_PATTERN = Pattern.compile(
            "<_>\\s*<internalNodes>([^<]+)</internalNodes>\\s*"
            + "<leafValues>([^<]+)</leafValues>\\s*</_>",
            Pattern.DOTALL);
    private static final Pattern FEATURE_PATTERN = Pattern.compile(
            "<_>\\s*<rects>(.*?)</rects>\\s*<tilted>0</tilted>\\s*</_>",
            Pattern.DOTALL);
    private static final Pattern RECT_PATTERN = Pattern.compile("<_>([^<]+)</_>");

    private static final class FeatureRect {
        int x;
        int y;
        int width;
        int height;
        double weight;
    }

    private static final class Feature {
        FeatureRect[] rects;
    }

    private static final class WeakClassifier {
        int featureIndex;
        double threshold;
        double leftValue;
        double rightValue;
    }

    private static final class Stage {
        double threshold;
        WeakClassifier[] weak;
    }

    private static final class ScaledRect {
        int x;
        int y;
        int width;
        int height;
        double weight;
    }

    private static final class ScaledFeature {
        ScaledRect[] rects;
    }

    private static final class ScaleData {
        int windowWidth;
        int windowHeight;
        int normOffset;
        int normWidth;
        int normHeight;
        int scanStep;
        ScaledFeature[] features;
    }

    private static final class Cluster {
        double x;
        double y;
        double width;
        double height;
        int hits;

        Cluster(int left, int top, int w, int h) {
            x = left;
            y = top;
            width = w;
            height = h;
            hits = 1;
        }

        void add(int left, int top, int w, int h) {
            double count = hits;
            x = (x * count + left) / (count + 1.0);
            y = (y * count + top) / (count + 1.0);
            width = (width * count + w) / (count + 1.0);
            height = (height * count + h) / (count + 1.0);
            hits++;
        }

        Rect rect() {
            int w = Math.max(1, (int) Math.round(width));
            int h = Math.max(1, (int) Math.round(height));
            int left = (int) Math.round(x);
            int top = (int) Math.round(y);
            return new Rect(left, top, left + w, top + h);
        }
    }

    private final ArrayList<Feature> features = new ArrayList<Feature>();
    private final ArrayList<Stage> stages = new ArrayList<Stage>();
    private final Paint resizePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private Bitmap analysisBitmap;
    private Canvas analysisCanvas;
    private int analysisWidth;
    private int analysisHeight;
    private int[] pixels = new int[0];
    private int[] gray = new int[0];
    private int[] integral = new int[0];
    private long[] squaredIntegral = new long[0];
    private ArrayList<ScaleData> scaleData = new ArrayList<ScaleData>();
    private int scaleDataWidth;
    private int scaleDataHeight;
    private boolean ready;

    DogFaceDetector(AssetManager assets) throws IOException {
        InputStream input = null;
        try {
            input = assets.open(MODEL_ASSET);
            ByteArrayOutputStream output = new ByteArrayOutputStream(262144);
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            parseModel(output.toString("UTF-8"));
            ready = !stages.isEmpty() && !features.isEmpty();
            if (!ready) throw new IOException("Dog face cascade contains no stages or features");
        } finally {
            if (input != null) {
                try { input.close(); } catch (IOException ignored) {}
            }
        }
    }

    boolean isReady() {
        return ready;
    }

    FaceRegion findFace(Bitmap source) {
        if (!ready || source == null || source.isRecycled()) return null;
        int sourceWidth = source.getWidth();
        int sourceHeight = source.getHeight();
        if (sourceWidth < 80 || sourceHeight < 80) return null;

        int targetWidth = Math.min(MAX_ANALYSIS_WIDTH, sourceWidth);
        targetWidth &= ~1;
        if (targetWidth < BASE_WIDTH) return null;
        int targetHeight = Math.max(1, (int) Math.round(
                sourceHeight * (targetWidth / (double) sourceWidth)));
        if (targetHeight < BASE_HEIGHT) return null;

        ensureAnalysisBitmap(targetWidth, targetHeight);
        analysisCanvas.drawBitmap(source, null,
                new Rect(0, 0, targetWidth, targetHeight), resizePaint);
        int pixelCount = targetWidth * targetHeight;
        if (pixels.length < pixelCount) {
            pixels = new int[pixelCount];
            gray = new int[pixelCount];
        }
        analysisBitmap.getPixels(pixels, 0, targetWidth, 0, 0,
                targetWidth, targetHeight);
        for (int i = 0; i < pixelCount; i++) {
            int color = pixels[i];
            gray[i] = ((((color >> 16) & 255) * 77)
                    + (((color >> 8) & 255) * 150)
                    + ((color & 255) * 29)) >> 8;
        }

        buildIntegralImages(targetWidth, targetHeight);
        if (scaleDataWidth != targetWidth || scaleDataHeight != targetHeight) {
            buildScaleData(targetWidth, targetHeight);
        }

        ArrayList<Cluster> clusters = new ArrayList<Cluster>();
        for (int scaleIndex = 0; scaleIndex < scaleData.size(); scaleIndex++) {
            scanScale(scaleData.get(scaleIndex), targetWidth, targetHeight, clusters);
        }

        Cluster best = null;
        for (int i = 0; i < clusters.size(); i++) {
            Cluster candidate = clusters.get(i);
            if (candidate.hits < MIN_NEIGHBORS) continue;
            if (best == null || candidate.hits > best.hits
                    || (candidate.hits == best.hits
                    && candidate.width * candidate.height > best.width * best.height)) {
                best = candidate;
            }
        }
        if (best == null) return null;

        Rect detected = best.rect();
        int left = clamp((int) Math.round(detected.left
                * (sourceWidth / (double) targetWidth)), 0, sourceWidth - 1);
        int top = clamp((int) Math.round(detected.top
                * (sourceHeight / (double) targetHeight)), 0, sourceHeight - 1);
        int right = clamp((int) Math.round(detected.right
                * (sourceWidth / (double) targetWidth)), left + 1, sourceWidth);
        int bottom = clamp((int) Math.round(detected.bottom
                * (sourceHeight / (double) targetHeight)), top + 1, sourceHeight);
        return new FaceRegion(new Rect(left, top, right, bottom), best.hits, sourceWidth, sourceHeight);
    }

    private void ensureAnalysisBitmap(int width, int height) {
        if (analysisBitmap != null && !analysisBitmap.isRecycled()
                && analysisWidth == width && analysisHeight == height) return;
        if (analysisBitmap != null && !analysisBitmap.isRecycled()) analysisBitmap.recycle();
        analysisWidth = width;
        analysisHeight = height;
        analysisBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
        analysisCanvas = new Canvas(analysisBitmap);
        scaleDataWidth = 0;
        scaleDataHeight = 0;
    }

    private void parseModel(String xml) throws IOException {
        int stageStart = xml.indexOf("<stages>");
        int stageEnd = xml.indexOf("</stages>");
        int featureStart = xml.indexOf("<features>");
        int featureEnd = xml.indexOf("</features>");
        if (stageStart < 0 || stageEnd <= stageStart
                || featureStart < 0 || featureEnd <= featureStart) {
            throw new IOException("Invalid OpenCV Haar cascade XML");
        }

        String stageXml = xml.substring(stageStart + 8, stageEnd);
        Matcher stageMatcher = STAGE_PATTERN.matcher(stageXml);
        while (stageMatcher.find()) {
            Stage stage = new Stage();
            stage.threshold = parseDouble(stageMatcher.group(1));
            String weakXml = stageMatcher.group(2);
            Matcher weakMatcher = WEAK_PATTERN.matcher(weakXml);
            ArrayList<WeakClassifier> weak = new ArrayList<WeakClassifier>();
            while (weakMatcher.find()) {
                double[] nodes = parseNumbers(weakMatcher.group(1));
                double[] leaves = parseNumbers(weakMatcher.group(2));
                // This compact model uses one-node (stump) weak classifiers only.
                if (nodes.length != 4 || leaves.length != 2
                        || (int) nodes[0] != 0 || (int) nodes[1] != -1) {
                    throw new IOException("Unsupported node layout in dog face cascade");
                }
                WeakClassifier item = new WeakClassifier();
                item.featureIndex = (int) nodes[2];
                item.threshold = nodes[3];
                item.leftValue = leaves[0];
                item.rightValue = leaves[1];
                weak.add(item);
            }
            if (weak.isEmpty()) throw new IOException("Dog face cascade stage has no weak classifiers");
            stage.weak = weak.toArray(new WeakClassifier[weak.size()]);
            stages.add(stage);
        }

        String featureXml = xml.substring(featureStart + 10, featureEnd);
        Matcher featureMatcher = FEATURE_PATTERN.matcher(featureXml);
        while (featureMatcher.find()) {
            Matcher rectMatcher = RECT_PATTERN.matcher(featureMatcher.group(1));
            ArrayList<FeatureRect> rects = new ArrayList<FeatureRect>();
            while (rectMatcher.find()) {
                double[] values = parseNumbers(rectMatcher.group(1));
                if (values.length != 5) throw new IOException("Invalid rectangle in dog face cascade");
                FeatureRect rect = new FeatureRect();
                rect.x = (int) values[0];
                rect.y = (int) values[1];
                rect.width = (int) values[2];
                rect.height = (int) values[3];
                rect.weight = values[4];
                rects.add(rect);
            }
            if (rects.size() < 2 || rects.size() > 3) {
                throw new IOException("Unsupported Haar feature rectangle count");
            }
            Feature feature = new Feature();
            feature.rects = rects.toArray(new FeatureRect[rects.size()]);
            features.add(feature);
        }

        if (stages.size() != 20 || features.isEmpty()) {
            throw new IOException("Unexpected dog face cascade layout: stages="
                    + stages.size() + " features=" + features.size());
        }
        for (int i = 0; i < stages.size(); i++) {
            WeakClassifier[] weak = stages.get(i).weak;
            for (int j = 0; j < weak.length; j++) {
                if (weak[j].featureIndex < 0 || weak[j].featureIndex >= features.size()) {
                    throw new IOException("Dog face cascade references an invalid feature");
                }
            }
        }
    }

    private static double[] parseNumbers(String text) {
        String[] parts = text.trim().split("\\s+");
        double[] values = new double[parts.length];
        for (int i = 0; i < parts.length; i++) values[i] = Double.parseDouble(parts[i]);
        return values;
    }

    private static double parseDouble(String text) {
        return Double.parseDouble(text.trim());
    }

    private void buildIntegralImages(int width, int height) {
        int stride = width + 1;
        int size = stride * (height + 1);
        if (integral.length < size) {
            integral = new int[size];
            squaredIntegral = new long[size];
        }
        for (int x = 0; x < stride; x++) {
            integral[x] = 0;
            squaredIntegral[x] = 0L;
        }
        for (int y = 0; y < height; y++) {
            int rowSum = 0;
            long rowSquared = 0L;
            int pixelOffset = y * width;
            int integralOffset = (y + 1) * stride;
            int previousOffset = y * stride;
            integral[integralOffset] = 0;
            squaredIntegral[integralOffset] = 0L;
            for (int x = 0; x < width; x++) {
                int value = gray[pixelOffset + x];
                rowSum += value;
                rowSquared += (long) value * value;
                integral[integralOffset + x + 1] =
                        integral[previousOffset + x + 1] + rowSum;
                squaredIntegral[integralOffset + x + 1] =
                        squaredIntegral[previousOffset + x + 1] + rowSquared;
            }
        }
    }

    private void buildScaleData(int width, int height) {
        scaleData.clear();
        double scale = 1.0;
        int lastWindow = 0;
        int minDimension = Math.min(width, height);
        while (true) {
            int windowWidth = Math.max(1, (int) Math.round(BASE_WIDTH * scale));
            int windowHeight = Math.max(1, (int) Math.round(BASE_HEIGHT * scale));
            if (windowWidth > minDimension || windowHeight > minDimension) break;
            if (windowWidth == lastWindow) {
                scale += 0.02;
                continue;
            }

            ScaleData data = new ScaleData();
            data.windowWidth = windowWidth;
            data.windowHeight = windowHeight;
            data.normOffset = Math.max(1, (int) Math.round(scale));
            data.normWidth = Math.max(1, (int) Math.round((BASE_WIDTH - 2) * scale));
            data.normHeight = Math.max(1, (int) Math.round((BASE_HEIGHT - 2) * scale));
            data.scanStep = Math.max(3, (int) Math.round(scale * 2.5));
            data.features = new ScaledFeature[features.size()];

            double normArea = (double) data.normWidth * data.normHeight;
            for (int i = 0; i < features.size(); i++) {
                Feature source = features.get(i);
                ScaledFeature scaled = new ScaledFeature();
                scaled.rects = new ScaledRect[source.rects.length];
                double otherWeightedArea = 0.0;
                int firstArea = 0;
                for (int r = 0; r < source.rects.length; r++) {
                    FeatureRect original = source.rects[r];
                    ScaledRect rect = new ScaledRect();
                    rect.x = (int) Math.round(original.x * scale);
                    rect.y = (int) Math.round(original.y * scale);
                    rect.width = Math.max(1, (int) Math.round(original.width * scale));
                    rect.height = Math.max(1, (int) Math.round(original.height * scale));
                    rect.weight = original.weight / normArea;
                    scaled.rects[r] = rect;
                    if (r == 0) firstArea = rect.width * rect.height;
                    else otherWeightedArea += rect.weight * rect.width * rect.height;
                }
                if (firstArea <= 0) throw new IllegalStateException("Invalid first Haar rectangle");
                scaled.rects[0].weight = -otherWeightedArea / firstArea;
                data.features[i] = scaled;
            }
            scaleData.add(data);
            lastWindow = windowWidth;
            scale *= SCALE_FACTOR;
        }
        scaleDataWidth = width;
        scaleDataHeight = height;
    }

    private void scanScale(ScaleData scale, int width, int height,
                           ArrayList<Cluster> clusters) {
        int stride = width + 1;
        int lastX = width - scale.windowWidth;
        int lastY = height - scale.windowHeight;
        if (lastX < 0 || lastY < 0) return;

        int normWidth = scale.normWidth;
        int normHeight = scale.normHeight;
        int normOffset = scale.normOffset;
        int normArea = normWidth * normHeight;

        for (int y = 0; y <= lastY; y += scale.scanStep) {
            for (int x = 0; x <= lastX; x += scale.scanStep) {
                int nx = x + normOffset;
                int ny = y + normOffset;
                int right = nx + normWidth;
                int bottom = ny + normHeight;
                int a = ny * stride + nx;
                int b = ny * stride + right;
                int c = bottom * stride + nx;
                int d = bottom * stride + right;
                double sum = integral[d] - integral[b] - integral[c] + integral[a];
                double mean = sum / normArea;
                double squareSum = squaredIntegral[d] - squaredIntegral[b]
                        - squaredIntegral[c] + squaredIntegral[a];
                double variance = squareSum / normArea - mean * mean;
                double norm = variance >= 0.0 ? Math.sqrt(variance) : 1.0;

                boolean accepted = true;
                for (int stageIndex = 0; stageIndex < stages.size(); stageIndex++) {
                    Stage stage = stages.get(stageIndex);
                    double stageSum = 0.0;
                    for (int weakIndex = 0; weakIndex < stage.weak.length; weakIndex++) {
                        WeakClassifier weak = stage.weak[weakIndex];
                        ScaledFeature feature = scale.features[weak.featureIndex];
                        double featureSum = 0.0;
                        for (int rectIndex = 0; rectIndex < feature.rects.length; rectIndex++) {
                            ScaledRect rect = feature.rects[rectIndex];
                            int rx = x + rect.x;
                            int ry = y + rect.y;
                            int rRight = rx + rect.width;
                            int rBottom = ry + rect.height;
                            int r0 = ry * stride + rx;
                            int r1 = ry * stride + rRight;
                            int r2 = rBottom * stride + rx;
                            int r3 = rBottom * stride + rRight;
                            long rectSum = (long) integral[r3] - integral[r1]
                                    - integral[r2] + integral[r0];
                            featureSum += rectSum * rect.weight;
                        }
                        stageSum += featureSum < weak.threshold * norm
                                ? weak.leftValue : weak.rightValue;
                    }
                    if (stageSum < stage.threshold) {
                        accepted = false;
                        break;
                    }
                }
                if (accepted) {
                    addDetection(clusters, x, y,
                            scale.windowWidth, scale.windowHeight);
                }
            }
        }
    }

    private static void addDetection(ArrayList<Cluster> clusters,
                                     int x, int y, int width, int height) {
        int area = width * height;
        for (int i = 0; i < clusters.size(); i++) {
            Cluster existing = clusters.get(i);
            Rect r = existing.rect();
            int left = Math.max(r.left, x);
            int top = Math.max(r.top, y);
            int right = Math.min(r.right, x + width);
            int bottom = Math.min(r.bottom, y + height);
            int intersection = Math.max(0, right - left) * Math.max(0, bottom - top);
            int existingArea = Math.max(1, r.width() * r.height());
            int smallerArea = Math.min(area, existingArea);
            if (intersection >= smallerArea * 0.32) {
                existing.add(x, y, width, height);
                return;
            }
        }

        if (clusters.size() < MAX_CLUSTERS) {
            clusters.add(new Cluster(x, y, width, height));
        } else {
            int weakest = 0;
            for (int i = 1; i < clusters.size(); i++) {
                if (clusters.get(i).hits < clusters.get(weakest).hits) weakest = i;
            }
            if (clusters.get(weakest).hits <= 1) {
                clusters.set(weakest, new Cluster(x, y, width, height));
            }
        }
    }

    private static int clamp(int value, int minimum, int maximum) {
        if (value < minimum) return minimum;
        if (value > maximum) return maximum;
        return value;
    }
}
