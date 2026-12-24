package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 4.0: one two-thumb model for production and checks. */
class TwoThumbsTest {
    @Test fun `recovery belongs to the travel tier`() {
        assertEquals(listOf(.250, .215, .190, .165), Difficulty.entries.map(TwoThumbs::recovery))
        val stages = listOf(Stage(0, 0.0, 10.0))
        for (level in Difficulty.entries) {
            val shifted = Chart(10.0, level, "ab".repeat(32), ChartGenerator.ALGORITHM_VERSION, 0, null, stages, emptyList(), scrollPace = 1.0)
            assertEquals(TwoThumbs.recovery(LevelProfile.tierOf(level)), ChartInvariants.recovery(shifted), 0.0)
            assertEquals(TwoThumbs.recovery(level), ChartInvariants.recovery(shifted.copy(scrollPace = null)), 0.0)
        }
    }

    @Test fun `a thumb is free after its recovery or after the release of a held tail`() {
        assertEquals(1.19, TwoThumbs.freeAt(1.0, .19, null), 1e-12)
        assertEquals(2.0 + TwoThumbs.RELEASE_SECONDS, TwoThumbs.freeAt(1.0, .19, 2.0), 1e-12)
        assertEquals(1.19, TwoThumbs.freeAt(1.0, .19, 1.01), 1e-12)
        assertTrue(TwoThumbs.isFree(1.19, 1.19))
        assertTrue(TwoThumbs.isFree(Double.NEGATIVE_INFINITY, 0.0))
        assertFalse(TwoThumbs.isFree(1.19, 1.189))
        assertEquals(TwoThumbs.RELEASE_SECONDS, ChartInvariants.RELEASE_SECONDS, 0.0)
    }

    @Test fun `the checks use the same rule as the hand schedule`() {
        // Right thumb holds to 2.0; the left plays 1.95, so a centre head is playable only once one is free again.
        val hold = Note(1.0, 2, 0, endTimeSeconds = 2.0)
        val recovery = TwoThumbs.recovery(Difficulty.HARD)
        assertNotNull(ChartInvariants.twoThumbs(listOf(hold, Note(1.95, 0, 0), Note(1.95 + recovery - .01, 1, 0)), recovery))
        assertNull(ChartInvariants.twoThumbs(listOf(hold, Note(1.95, 0, 0), Note(1.95 + recovery, 1, 0)), recovery))
    }
}
