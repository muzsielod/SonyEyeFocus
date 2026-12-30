package com.muzsielod.sonyeyefocus;

/** Low-overhead, session-scoped measurements for the live-view pipeline. */
final class PerformanceMonitor {
    private static long faceCallbacks;
    private static long faceProcessed;
    private static long faceCoalesced;
    private static long faceFirstAt;
    private static long faceLastAt;
    private static long faceProcessTotalMs;
    private static long faceProcessMaxMs;
    private static long faceDeliveryToProcessCount;
    private static long faceDeliveryToProcessTotalMs;
    private static long faceDeliveryToProcessMaxMs;
    private static long faceDeliveryToFilterCount;
    private static long faceDeliveryToFilterTotalMs;
    private static long faceDeliveryToFilterMaxMs;
    private static long overlayDrawCount;
    private static long faceDeliveryToDrawTotalMs;
    private static long faceDeliveryToDrawMaxMs;
    private static long eyeJumpGuarded;
    private static long eyePanRecoveries;
    private static long faceSamplesWithoutFace;
    private static long faceSamplesWithoutEyes;

    private static long androidPreviewFrames;
    private static long androidPreviewFirstAt;
    private static long androidPreviewLastAt;
    private static long sonyPreviewFrames;
    private static long sonyPreviewFirstAt;
    private static long sonyPreviewLastAt;

    private static long sharpnessCalculations;
    private static long sharpnessTotalMs;
    private static long sharpnessMaxMs;

    private static long magnificationRequests;
    private static long magnificationCoalesced;
    private static long magnificationCallbacks;
    private static long magnificationLatencyTotalMs;
    private static long magnificationLatencyMaxMs;
    private static long pendingMagnificationAt;

    private static long captures;
    private static long captureRecoveryTotalMs;
    private static long captureRecoveryMaxMs;
    private static long pendingCaptureAt;

    private static long nativeDirectBursts;
    private static long nativeDirectFrames;
    private static long nativeDirectBurstTotalMs;
    private static long nativeDirectBurstMaxMs;
    private static long pendingNativeDirectStartedAt;
    private static long pendingNativeDirectFrames;
    private static long nativeDirectFrameIntervals;
    private static long nativeDirectFrameIntervalTotalMs;
    private static long pendingNativeDirectLastFrameAt;

    private PerformanceMonitor() {}

    static synchronized void reset() {
        faceCallbacks = faceProcessed = faceCoalesced = 0L;
        faceFirstAt = faceLastAt = 0L;
        faceProcessTotalMs = faceProcessMaxMs = 0L;
        faceDeliveryToProcessCount = faceDeliveryToProcessTotalMs = faceDeliveryToProcessMaxMs = 0L;
        faceDeliveryToFilterCount = faceDeliveryToFilterTotalMs = faceDeliveryToFilterMaxMs = 0L;
        overlayDrawCount = faceDeliveryToDrawTotalMs = faceDeliveryToDrawMaxMs = 0L;
        eyeJumpGuarded = eyePanRecoveries = 0L;
        faceSamplesWithoutFace = faceSamplesWithoutEyes = 0L;
        androidPreviewFrames = androidPreviewFirstAt = androidPreviewLastAt = 0L;
        sonyPreviewFrames = sonyPreviewFirstAt = sonyPreviewLastAt = 0L;
        sharpnessCalculations = sharpnessTotalMs = sharpnessMaxMs = 0L;
        magnificationRequests = magnificationCallbacks = magnificationCoalesced = 0L;
        magnificationLatencyTotalMs = magnificationLatencyMaxMs = 0L;
        pendingMagnificationAt = 0L;
        captures = captureRecoveryTotalMs = captureRecoveryMaxMs = 0L;
        captureRecoveryCount = 0L;
        pendingCaptureAt = 0L;
        nativeDirectBursts = nativeDirectFrames = 0L;
        nativeDirectBurstTotalMs = nativeDirectBurstMaxMs = 0L;
        pendingNativeDirectStartedAt = pendingNativeDirectFrames = 0L;
        nativeDirectFrameIntervals = nativeDirectFrameIntervalTotalMs = 0L;
        pendingNativeDirectLastFrameAt = 0L;
    }

    static synchronized void recordFaceCallback(long now) {
        faceCallbacks++;
        if (faceFirstAt == 0L) faceFirstAt = now;
        faceLastAt = now;
    }

    static synchronized void recordFaceCoalesced() {
        faceCoalesced++;
    }

    static synchronized void recordFaceDeliveryToProcess(long processedAt, long deliveredAt) {
        if (deliveredAt <= 0L || processedAt < deliveredAt) return;
        long latency = processedAt - deliveredAt;
        faceDeliveryToProcessCount++;
        faceDeliveryToProcessTotalMs += latency;
        faceDeliveryToProcessMaxMs = Math.max(faceDeliveryToProcessMaxMs, latency);
    }

    static synchronized void recordFaceDeliveryToFilter(long filteredAt, long deliveredAt) {
        if (deliveredAt <= 0L || filteredAt < deliveredAt) return;
        long latency = filteredAt - deliveredAt;
        faceDeliveryToFilterCount++;
        faceDeliveryToFilterTotalMs += latency;
        faceDeliveryToFilterMaxMs = Math.max(faceDeliveryToFilterMaxMs, latency);
    }

    static synchronized void recordOverlayDraw(long drawnAt, long deliveredAt) {
        if (deliveredAt <= 0L || drawnAt < deliveredAt) return;
        long latency = drawnAt - deliveredAt;
        overlayDrawCount++;
        faceDeliveryToDrawTotalMs += latency;
        faceDeliveryToDrawMaxMs = Math.max(faceDeliveryToDrawMaxMs, latency);
    }

    static synchronized void recordFaceSampleWithoutFace() {
        faceSamplesWithoutFace++;
    }

    static synchronized void recordFaceSampleWithoutEyes() {
        faceSamplesWithoutEyes++;
    }

    static synchronized void recordEyeJumpGuarded() {
        eyeJumpGuarded++;
    }

    static synchronized void recordEyePanRecovery() {
        eyePanRecoveries++;
    }

    static synchronized void recordFaceProcessed(long durationMs) {
        faceProcessed++;
        faceProcessTotalMs += Math.max(0L, durationMs);
        faceProcessMaxMs = Math.max(faceProcessMaxMs, durationMs);
    }

    static synchronized void recordAndroidPreviewFrame(long now) {
        androidPreviewFrames++;
        if (androidPreviewFirstAt == 0L) androidPreviewFirstAt = now;
        androidPreviewLastAt = now;
    }

    static synchronized void recordSonyPreviewFrame(long now) {
        sonyPreviewFrames++;
        if (sonyPreviewFirstAt == 0L) sonyPreviewFirstAt = now;
        sonyPreviewLastAt = now;
    }

    static synchronized void recordSharpnessCalculation(long durationMs) {
        sharpnessCalculations++;
        sharpnessTotalMs += Math.max(0L, durationMs);
        sharpnessMaxMs = Math.max(sharpnessMaxMs, durationMs);
    }

    static synchronized void recordMagnificationRequest(long now) {
        magnificationRequests++;
        pendingMagnificationAt = now;
    }

    static synchronized void recordMagnificationCoalesced() {
        magnificationCoalesced++;
    }

    static synchronized void recordMagnificationCallback(long now) {
        if (pendingMagnificationAt <= 0L) return;
        long latency = Math.max(0L, now - pendingMagnificationAt);
        magnificationCallbacks++;
        magnificationLatencyTotalMs += latency;
        magnificationLatencyMaxMs = Math.max(magnificationLatencyMaxMs, latency);
        pendingMagnificationAt = 0L;
    }

    static synchronized void recordCaptureStarted(long now) {
        captures++;
        pendingCaptureAt = now;
    }

    static synchronized void recordPreviewRestored(long now) {
        if (pendingCaptureAt <= 0L) return;
        long recovery = Math.max(0L, now - pendingCaptureAt);
        captureRecoveryTotalMs += recovery;
        captureRecoveryCount++;
        captureRecoveryMaxMs = Math.max(captureRecoveryMaxMs, recovery);
        pendingCaptureAt = 0L;
    }

    static synchronized void recordNativeDirectShutterStarted(long now) {
        nativeDirectBursts++;
        pendingNativeDirectStartedAt = now;
        pendingNativeDirectFrames = 0L;
    }

    static synchronized void recordNativeDirectShutterFrame(long now) {
        nativeDirectFrames++;
        if (pendingNativeDirectLastFrameAt > 0L) {
            nativeDirectFrameIntervalTotalMs += Math.max(0L, now - pendingNativeDirectLastFrameAt);
            nativeDirectFrameIntervals++;
        }
        pendingNativeDirectLastFrameAt = now;
        pendingNativeDirectFrames++;
    }

    static synchronized void recordNativeDirectShutterStopped(long now) {
        if (pendingNativeDirectStartedAt <= 0L) return;
        long duration = Math.max(0L, now - pendingNativeDirectStartedAt);
        nativeDirectBurstTotalMs += duration;
        nativeDirectBurstMaxMs = Math.max(nativeDirectBurstMaxMs, duration);
        pendingNativeDirectStartedAt = 0L;
        pendingNativeDirectFrames = 0L;
        pendingNativeDirectLastFrameAt = 0L;
    }

    static synchronized String summary() {
        StringBuilder text = new StringBuilder();
        text.append("LAST LIVE VIEW PERFORMANCE (session averages)\n");
        text.append("Face callbacks: ").append(faceCallbacks)
                .append(" (").append(rate(faceCallbacks, faceFirstAt, faceLastAt))
                .append("/s), processed ").append(faceProcessed)
                .append(", coalesced ").append(faceCoalesced)
                .append("; process avg/max ").append(avg(faceProcessTotalMs, faceProcessed))
                .append("/").append(faceProcessMaxMs).append(" ms\n")
                .append("Face delivery->process avg/max ")
                .append(avg(faceDeliveryToProcessTotalMs, faceDeliveryToProcessCount)).append("/")
                .append(faceDeliveryToProcessMaxMs).append(" ms; delivery->filter avg/max ")
                .append(avg(faceDeliveryToFilterTotalMs, faceDeliveryToFilterCount)).append("/")
                .append(faceDeliveryToFilterMaxMs).append(" ms; delivery->draw avg/max ")
                .append(avg(faceDeliveryToDrawTotalMs, overlayDrawCount)).append("/")
                .append(faceDeliveryToDrawMaxMs).append(" ms (draw samples ").append(overlayDrawCount).append(")\n");
        text.append("Detector gaps: ").append(faceSamplesWithoutFace)
                .append(" no-face callbacks, ").append(faceSamplesWithoutEyes)
                .append(" face callbacks without eye landmarks\n");
        text.append("Eye motion guard: ").append(eyeJumpGuarded)
                .append(" large jumps held, ").append(eyePanRecoveries)
                .append(" coherent-pan recoveries\n");
        text.append("Preview frames: Android ").append(androidPreviewFrames)
                .append(" (").append(rate(androidPreviewFrames, androidPreviewFirstAt,
                        androidPreviewLastAt)).append("/s), Sony ")
                .append(sonyPreviewFrames).append(" (")
                .append(rate(sonyPreviewFrames, sonyPreviewFirstAt, sonyPreviewLastAt))
                .append("/s)\n");
        text.append("Sharpness calculations: ").append(sharpnessCalculations)
                .append("; avg/max ").append(avg(sharpnessTotalMs, sharpnessCalculations))
                .append("/").append(sharpnessMaxMs).append(" ms\n");
        text.append("Magnification: ").append(magnificationRequests).append(" requests, ")
                .append(magnificationCallbacks).append(" callbacks, ")
                .append(magnificationCoalesced).append(" target updates coalesced; latency avg/max ")
                .append(avg(magnificationLatencyTotalMs, magnificationCallbacks)).append("/")
                .append(magnificationLatencyMaxMs).append(" ms\n");
        text.append("Capture recovery: ").append(captures).append(" captures; preview restore avg/max ")
                .append(avg(captureRecoveryTotalMs, capturesWithRecovery())).append("/")
                .append(captureRecoveryMaxMs).append(" ms");
        if (pendingCaptureAt > 0L) text.append(" (pending)");
        text.append("\nNative direct shutter: ").append(nativeDirectBursts)
                .append(" bursts, ").append(nativeDirectFrames).append(" frames; duration avg/max ")
                .append(avg(nativeDirectBurstTotalMs,
                        nativeDirectBursts - (pendingNativeDirectStartedAt > 0L ? 1L : 0L)))
                .append("/").append(nativeDirectBurstMaxMs).append(" ms; average frame interval ")
                .append(avg(nativeDirectFrameIntervalTotalMs, nativeDirectFrameIntervals))
                .append(" ms");
        if (pendingNativeDirectStartedAt > 0L) text.append(" (burst active, ")
                .append(pendingNativeDirectFrames).append(" frames)");
        return text.toString();
    }

    private static long capturesWithRecovery() {
        // Each completed recovery increments this count through the separate field below.
        return captureRecoveryCount;
    }

    private static long captureRecoveryCount;

    private static long avg(long total, long count) {
        return count <= 0L ? 0L : total / count;
    }

    private static String rate(long count, long first, long last) {
        if (count <= 1L || first <= 0L || last <= first) return "0.0";
        return String.format(java.util.Locale.US, "%.1f",
                (count - 1L) * 1000.0 / (last - first));
    }
}
