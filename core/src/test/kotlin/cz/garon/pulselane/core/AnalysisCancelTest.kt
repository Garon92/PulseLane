package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

/** Task 8.3: a cancel reaches into the song analysis, and asking does not change the result. */
class AnalysisCancelTest {
    @Test fun `the analysis asks often and stops when told to`() {
        val clip = DeterminismProbe.clip()
        var asked = 0
        val full = AudioAnalyzer.analyze(clip, DeterminismProbe.RATE) { asked++; false }
        // Twenty seconds: every three seconds of the spectral pass and between the steps after it.
        assertTrue("asked $asked times", asked >= 12)
        assertEquals(AnalysisJson.write(AudioAnalyzer.analyze(clip, DeterminismProbe.RATE)), AnalysisJson.write(full))
        for (stop in listOf(1, 3, asked / 2, asked)) {
            var calls = 0
            try {
                AudioAnalyzer.analyze(clip, DeterminismProbe.RATE) { ++calls >= stop }
                fail("Not cancelled at call $stop")
            } catch (expected: CancellationException) {
                assertEquals(stop, calls)
            }
        }
    }
}
