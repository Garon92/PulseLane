package cz.garon.pulselane.core

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

/** Feature-domain regression for strong accents on a variable background; not musical ground truth. */
class DenseBackgroundOnsetRegressionTest {
    @Test fun `strong spectral accents survive a variable background with high local MAD`() {
        val step = .01
        val frames = 401
        // Targets are independently specified by construction, never detected from the fixture.
        val accentFrames = intArrayOf(100, 200, 300)
        val targetTimes = doubleArrayOf(1.0, 2.0, 3.0)
        val denseBackground = doubleArrayOf(.10, .30, .50, .70)
        val rms = DoubleArray(frames) { .20 }

        for (dense in listOf(false, true)) {
            val flux = DoubleArray(frames) { index ->
                if (dense) denseBackground[index % denseBackground.size] else .30
            }
            for (frame in accentFrames) flux[frame] = 1.0
            val traces = mutableListOf<OnsetDetector.Trace>()
            val onsets = OnsetDetector.detect(flux, rms, step, frames * step, traces::add)
            for (target in targetTimes) {
                val found = onsets.singleOrNull { abs(it.timeSeconds - target) < 1e-12 }
                assertNotNull("Missing constructed accent $target s (dense=$dense)", found)
                assertEquals("Global accent strength must remain unchanged", 1.0, found!!.strength, 1e-12)
            }
            if (dense) {
                // Diagnostic coverage: exercise the competing gates, without deriving target times.
                for (frame in accentFrames) {
                    val trace = traces.single { it.sourceFrame == frame }
                    assertTrue("Fixture must stress the local MAD gate", trace.threshold > trace.rawFlux)
                    assertEquals(true, trace.legacyThresholdsPass)
                    assertEquals(OnsetDetector.Gate.CANDIDATE_BEFORE_MERGE, trace.gate)
                }
            }
        }
    }
}
