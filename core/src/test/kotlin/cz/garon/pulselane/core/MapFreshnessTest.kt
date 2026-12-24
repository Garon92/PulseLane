package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class MapFreshnessTest {
    private val current = List(4) { ChartGenerator.ALGORITHM_VERSION }

    @Test fun `charts are current only with the current generator and analysis`() {
        assertTrue(MapFreshness.isCurrent(current, AudioAnalyzer.ANALYSIS_VERSION))
        assertFalse(MapFreshness.isCurrent(current.dropLast(1) + "expressive-tiers-v18", AudioAnalyzer.ANALYSIS_VERSION))
        assertFalse(MapFreshness.isCurrent(current, "onset-analysis-v7"))
        assertFalse(MapFreshness.isCurrent(emptyList(), AudioAnalyzer.ANALYSIS_VERSION))
    }

    @Test fun `songs without a recorded analysis count as the analysis of their era`() {
        assertEquals(MapFreshness.UNRECORDED_ANALYSIS, MapFreshness.analysisOf(null))
        assertEquals(MapFreshness.UNRECORDED_ANALYSIS, MapFreshness.analysisOf(""))
        // Today that is the current analysis, so nothing is recomputed; after an analysis change it is stale.
        assertEquals(AudioAnalyzer.ANALYSIS_VERSION == MapFreshness.UNRECORDED_ANALYSIS, MapFreshness.isCurrent(current, null))
    }
}
