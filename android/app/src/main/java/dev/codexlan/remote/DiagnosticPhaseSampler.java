package dev.codexlan.remote;

import java.util.HashMap;
import java.util.Map;

final class DiagnosticPhaseSampler {
    private static final long RENDER_SAMPLE_INTERVAL_MS = 10_000;
    private final Map<String, Long> lastRenderSample = new HashMap<>();

    synchronized boolean shouldRecord(String phase, long nowMillis) {
        if (phase == null || !phase.startsWith("render.")) return true;
        Long previous = lastRenderSample.get(phase);
        if (previous != null && nowMillis >= previous && nowMillis - previous < RENDER_SAMPLE_INTERVAL_MS) {
            return false;
        }
        lastRenderSample.put(phase, nowMillis);
        return true;
    }
}
