package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 8.2: how far the next star or medal is after a completed attempt. */
class NextGoalTest {
    @Test fun `the nearer of the next star and the next medal`() {
        // Normal: stars at 0, 10 000, 17 500, 35 000 and 47 500 points of 50 000; gold at 48 500.
        assertEquals(NextGoal(2, null, 1_000), NextGoal.of(Difficulty.NORMAL, 9_000))
        assertEquals(NextGoal(4, null, 5_000), NextGoal.of(Difficulty.NORMAL, 30_000))
        assertEquals(NextGoal(5, null, 500), NextGoal.of(Difficulty.NORMAL, 47_000))
        assertEquals(NextGoal(null, Medal.GOLD, 300), NextGoal.of(Difficulty.NORMAL, 48_200))
        assertEquals(NextGoal(null, Medal.PLATINUM, 400), NextGoal.of(Difficulty.NORMAL, 48_600))
        assertEquals(NextGoal(null, Medal.DIAMOND_PERFECT, 1), NextGoal.of(Difficulty.NORMAL, 49_999))
    }

    @Test fun `nothing is left at the maximum`() {
        for (level in Difficulty.entries) assertNull(NextGoal.of(level, level.scoreLimit))
    }

    @Test fun `every goal lies above the points and is the first reward past them`() {
        for (level in Difficulty.entries) for (points in 0 until level.scoreLimit step 997) {
            val goal = requireNotNull(NextGoal.of(level, points))
            assertTrue(goal.missing > 0)
            val target = points + goal.missing
            val rewards = level.starThresholds() + level.medalThresholds.map { it.first }
            assertEquals(rewards.filter { it > points }.min(), target)
        }
    }
}
