package cz.garon.pulselane

import androidx.test.ext.junit.runners.AndroidJUnit4
import cz.garon.pulselane.core.DeterminismProbe
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 4.9: ART gives the probe clip the same analysis and charts as the JVM, bit for bit (the fingerprint the
 * core tests pin). Pure computation: nothing is played or stored.
 */
@RunWith(AndroidJUnit4::class)
class DeterminismInstrumentedTest {
    @Test fun probeClipGivesTheJvmAnalysisAndCharts() {
        assertEquals(DeterminismProbe.EXPECTED_FINGERPRINT, DeterminismProbe.fingerprint())
    }
}
