package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/**
 * Notes added after the selection (the repeated motif, a rest in a phrase, the return after a rest, a hole) keep the
 * shortest spacing the level's own selection keeps. Release C was first measured with Easy pairs 140-200 ms apart
 * that v20 never had, because these passes kept only the playability floor of the next level.
 */
class AddedNotesSpacingTest {
    @Test fun `a hole on Easy is not filled right next to a note`() {
        // Strong attacks every half second, none from 4 to 7 s. Under the silent primary layer bass and melody meet only
        // at 4.15 s, 150 ms after the last note: closer than Easy's own selection spacing, so that hole stays.
        val onsets = ((2..8) + (14..20)).map { Onset(it * .5, if (it == 8 || it == 14) 1.0 else .8) }
        val analysis = AudioAnalysis(11.0, "5".repeat(64), 11025, 120.0, onsets, emptyList(), energyDb = List(220) { -12 },
            bass = listOf(Onset(4.15, .6)), melody = listOf(Onset(4.16, .6)))
        val chart = ChartGenerator.generate(analysis, Difficulty.EASY)
        val times = chart.notes.map { it.timeSeconds }.distinct().sorted()
        assertTrue("The hole starts at the last attack: $times", 4.0 in times && times.none { it > 4.0 && it < 7.0 - 1e-9 } ||
            4.15 in times)
        assertTrue(times.toString(), times.zipWithNext().all { (a, b) -> b - a >= LevelProfile.of(Difficulty.EASY).burstGap - 1e-9 })
    }
}
