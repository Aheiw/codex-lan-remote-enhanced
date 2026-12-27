package dev.codexlan.remote;

final class DiagnosticPhaseSampler {
    private static final long RENDER_SAMPLE_INTERVAL_MS = 10_000;
    private long lastBuild = -1, lastApply = -1;

    synchronized boolean shouldRecord(String phase, long nowMillis) {
        if (phase == null || !phase.startsWith("render.")) return true;
        // Reject arbitrary labels before sampling, not just when writing the log.
        boolean build = "render.build_rows".equals(phase);
        if (!build && !"render.apply_rows".equals(phase)) return false;
        long previous = build ? lastBuild : lastApply;
        if (previous >= 0 && nowMillis >= previous && nowMillis - previous < RENDER_SAMPLE_INTERVAL_MS) {
            return false;
        }
        if (build) lastBuild = nowMillis;
        else lastApply = nowMillis;
        return true;
    }
}
