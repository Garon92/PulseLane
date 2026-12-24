package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class PreviousBestTest {
    private val gold = PreviousBest(960_000, 97.5, Medal.GOLD, "expressive-tiers-v19", 1_763_700_000_000)
    private val lower = gold.copy(score = 800_000, accuracyPercent = 90.0, medal = Medal.NONE)

    @Test fun `rows survive writing and reading`() {
        val rows = mapOf(Difficulty.HARD to gold, Difficulty.EASY to lower)
        val text = PreviousBest.write(rows)
        assertEquals(rows, PreviousBest.read(text))
        assertTrue(text.contains("\"stars\":"))
    }

    @Test fun `the better row wins and is shown until beaten`() {
        assertEquals(gold, PreviousBest.better(lower, gold))
        assertEquals(gold, PreviousBest.better(gold, null))
        assertEquals(gold, PreviousBest.better(null, gold))
        assertEquals(gold, PreviousBest.better(gold.copy(accuracyPercent = 97.0), gold))
        assertEquals(gold, PreviousBest.shown(gold, null))
        assertEquals(gold, PreviousBest.shown(gold, 959_999))
        assertNull(PreviousBest.shown(gold, 960_000))
        assertNull(PreviousBest.shown(null, 1))
    }

    @Test fun `stars follow the result screen thresholds`() {
        // Hard: 0 / 20 / 50 / 80 / 95 % of the level's points; the first star comes with any completed run.
        assertEquals(5, gold.stars(Difficulty.HARD))
        assertEquals(4, gold.copy(score = 900_000).stars(Difficulty.HARD))
        assertEquals(1, gold.copy(score = 100_000).stars(Difficulty.HARD))
    }

    @Test fun `unreadable rows are left out and foreign files refused`() {
        val text = PreviousBest.write(mapOf(Difficulty.HARD to gold, Difficulty.EASY to lower))
        assertEquals(setOf(Difficulty.HARD), PreviousBest.read(text.replace("\"score\":800000", "\"score\":-5")).keys)
        try { PreviousBest.read("{\"schemaVersion\":2,\"levels\":{}}"); fail() } catch (expected: IllegalArgumentException) {}
        assertEquals("97,5 %", PreviousBest.accuracyText(gold))
    }
}
