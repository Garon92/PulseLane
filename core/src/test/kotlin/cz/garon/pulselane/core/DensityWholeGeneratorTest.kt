package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Uses only the shared public generator API, so the same class can run against frozen v4. */
class DensityWholeGeneratorTest {
    @Test fun `actual fp0 hash exclusion no longer hides the stronger easy attack`() {
        // Existing known fp0 density draws: .197724762, .806205277. In the single
        // stage Easy p=.65, old H keeps index0 and rejects index1. Do not inject H here.
        val input = AudioAnalysis(6.0, "0".repeat(64), 11025, null,
            listOf(Onset(1.0, .02), Onset(1.15, 1.0)), emptyList(), "fixture-analysis-unchanged")
        val before = input.copy(onsets = input.onsets.toList())
        val chart = ChartGenerator.generate(input, Difficulty.EASY)
        // Behavior assertion deliberately comes before version metadata: old v4 must
        // fail because its actual output is [1.0], not merely because it reports v4.
        assertEquals(listOf(1.15), chart.notes.map { it.timeSeconds }.distinct())
        assertEquals(1, chart.notes.size)
        assertEquals(listOf(Stage(0, 0.0, 6.0)), chart.stages)
        assertEquals(0, chart.notes.single().stage)
        assertTrue(chart.notes.single().lane in 0..2)
        assertEquals(ChartGenerator.ALGORITHM_VERSION, chart.algorithmVersion)
        assertEquals(chart.toCanonicalJson(), ChartGenerator.generate(input, Difficulty.EASY).toCanonicalJson())
        assertEquals(before, input)
        assertEquals("fixture-analysis-unchanged", input.analysisVersion)
    }
}
