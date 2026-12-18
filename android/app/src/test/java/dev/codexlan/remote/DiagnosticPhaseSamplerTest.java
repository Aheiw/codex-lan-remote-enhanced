package dev.codexlan.remote;

import org.junit.Test;
import static org.junit.Assert.*;

public class DiagnosticPhaseSamplerTest {
    @Test public void renderPhasesAreSampledWithoutThrottlingSyncMeasurements() {
        DiagnosticPhaseSampler sampler = new DiagnosticPhaseSampler();

        assertTrue(sampler.shouldRecord("render.build_rows", 0));
        assertFalse(sampler.shouldRecord("render.build_rows", 9999));
        assertTrue(sampler.shouldRecord("render.build_rows", 10000));
        assertTrue(sampler.shouldRecord("render.apply_rows", 10001));
        assertTrue(sampler.shouldRecord("sync.state_poll", 10002));
        assertTrue(sampler.shouldRecord("sync.state_poll", 10003));
    }
}
