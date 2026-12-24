package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 8.1: stars and medals per difficulty on the library card. */
class LevelBadgeTest {
    @Test fun `no record is not played`() {
        assertEquals(LevelBadge.NOT_PLAYED, LevelBadge.of(Difficulty.NORMAL, null, null))
        assertFalse(LevelBadge.NOT_PLAYED.played)
    }

    @Test fun `stars and medal follow the results screen thresholds`() {
        // Normal: stars at 0, 20, 35, 70 and 95 % of 50 000, gold from 97 %.
        assertEquals(LevelBadge(true, 1, Medal.NONE, false), LevelBadge.of(Difficulty.NORMAL, 0, null))
        assertEquals(LevelBadge(true, 3, Medal.NONE, false), LevelBadge.of(Difficulty.NORMAL, 17_500, null))
        assertEquals(LevelBadge(true, 2, Medal.NONE, false), LevelBadge.of(Difficulty.NORMAL, 17_499, null))
        assertEquals(LevelBadge(true, 5, Medal.GOLD, false), LevelBadge.of(Difficulty.NORMAL, 48_500, null))
        assertEquals(LevelBadge(true, 5, Medal.DIAMOND_PERFECT, false), LevelBadge.of(Difficulty.NORMAL, 50_000, null))
        // Hard: stars at 0, 20, 50, 80 and 95 % of 75 000.
        assertEquals(LevelBadge(true, 3, Medal.NONE, false), LevelBadge.of(Difficulty.HARD, 45_000, null))
        for (level in Difficulty.entries) for (points in listOf(0, level.scoreLimit / 2, level.scoreLimit)) {
            val badge = LevelBadge.of(level, points, null)
            assertEquals(level.starThresholds().count { points >= it }, badge.stars)
            assertEquals(level.medalAt(points), badge.medal)
        }
    }

    @Test fun `a record on the previous map shows when the current map has none`() {
        val previous = PreviousBest(970_000, 98.0, Medal.GOLD, "content-seeds-v20", 1)
        assertEquals(LevelBadge(true, 5, Medal.GOLD, true), LevelBadge.of(Difficulty.NORMAL, null, previous))
        // A record on the current map wins, even a lower one.
        assertEquals(LevelBadge(true, 3, Medal.NONE, false), LevelBadge.of(Difficulty.NORMAL, 20_000, previous))
    }
}
