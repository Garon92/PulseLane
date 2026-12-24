package cz.garon.pulselane.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StagePracticeTest {
    /** Five stages of 10 s, a note every second from 1 s, a play window that trims the first and last second. */
    private fun chart(vararg extra: Note): Chart {
        val notes = ((1 until 49).map { Note(it.toDouble(), it % 3, it / 10) } + extra).sortedWith(compareBy({ it.timeSeconds }, { it.lane }))
        return Chart(50.0, Difficulty.NORMAL, "00".repeat(32), ChartGenerator.ALGORITHM_VERSION, 0, null,
            List(5) { Stage(it, it * 10.0, (it + 1) * 10.0) }, notes, window = SongWindow(1.0, 49.0))
    }

    @Test fun aStageIsItsNotesAfterARunUpOfMusicAndNothingAfterIt() {
        val practice = requireNotNull(StagePractice.of(chart(), 2))
        assertEquals(SongWindow(17.0, 30.0), practice.window)
        assertEquals(13.0, practice.chart.durationSeconds, 1e-9)
        assertEquals((20 until 30).map { it - 17.0 }, practice.chart.notes.map { it.timeSeconds })
        assertEquals(listOf(Stage(2, 0.0, 13.0)), practice.chart.stages)
        assertNull("The game plays the practice chart as it is", practice.chart.window)
        assertEquals(emptyList<ChartInvariants.Violation>(), ChartInvariants.structure(practice.chart))
    }

    @Test fun aHoldOverTheStageEndEndsWithItOrBecomesATapWhenTooShort() {
        val practice = requireNotNull(StagePractice.of(chart(Note(29.5, 0, 2, endTimeSeconds = 31.0), Note(29.9, 1, 2, endTimeSeconds = 31.0)), 2))
        val long = practice.chart.notes.single { it.timeSeconds == 29.5 - 17.0 && it.lane == 0 }
        val short = practice.chart.notes.single { it.timeSeconds == 29.9 - 17.0 }
        assertEquals("Cut at the stage end", 13.0, requireNotNull(long.endTimeSeconds), 1e-9)
        assertNull("A tail inside its own late window would not count: a tap", short.endTimeSeconds)
        assertEquals(emptyList<ChartInvariants.Violation>(), ChartInvariants.structure(practice.chart))
    }

    @Test fun theFirstStageStartsWhereTheSongIsPlayed() {
        val practice = requireNotNull(StagePractice.of(chart(), 0))
        assertEquals(SongWindow(1.0, 10.0), practice.window)
        assertEquals(0.0, practice.chart.notes.first().timeSeconds, 1e-9)
    }

    @Test fun noSuchStageOrAnEmptyOneHasNoPractice() {
        assertNull(StagePractice.of(chart(), 7))
        val empty = chart().let { it.copy(notes = it.notes.filter { note -> note.timeSeconds < 30 || note.timeSeconds >= 40 }) }
        assertNull(StagePractice.of(empty, 3))
    }

    /** Three stages of 4 s: two taps, three taps, one hold. */
    private val threeStages = Chart(12.0, Difficulty.NORMAL, "00".repeat(32), ChartGenerator.ALGORITHM_VERSION, 0, null,
        List(3) { Stage(it, it * 4.0, (it + 1) * 4.0) },
        listOf(Note(1.0, 0, 0), Note(2.0, 1, 0), Note(5.0, 0, 1), Note(6.0, 1, 1), Note(7.0, 2, 1), Note(9.0, 0, 2, endTimeSeconds = 10.5)))

    /** Plays [chart] as the watch mode does, but leaves the notes in [skipped] untouched. */
    private fun playWithout(chart: Chart, skipped: Set<Int>): HoldGame {
        val game = HoldGame(chart)
        val idle = BooleanArray(2)
        for (touch in requireNotNull(AutoPlay.touches(chart))) {
            if (touch.kind == AutoPlay.Kind.DOWN) idle[touch.finger] = touch.note in skipped
            if (idle[touch.finger]) continue
            game.advance(touch.time - .1)
            when (touch.kind) {
                AutoPlay.Kind.DOWN -> game.down(touch.finger, chart.notes[touch.note].lane, touch.time, game.inputSegment, touch.note)
                AutoPlay.Kind.STROKE -> game.swipe(touch.finger, requireNotNull(touch.direction), touch.time, game.inputSegment)
                AutoPlay.Kind.UP -> game.up(touch.finger, touch.time, game.inputSegment)
            }
        }
        game.advance(chart.durationSeconds + 2)
        return game
    }

    @Test fun theStageWithTheMostMissesIsTheOneToPractise() {
        assertNull("No miss, nothing to practise", StagePractice.mostMissed(threeStages, playWithout(threeStages, emptySet())))
        assertEquals("The missed hold of stage 3", 2, StagePractice.mostMissed(threeStages, playWithout(threeStages, setOf(5))))
        assertEquals("A missed hold counts once: against one tap of stage 2 it is a tie, and that goes to the earlier stage", 1,
            StagePractice.mostMissed(threeStages, playWithout(threeStages, setOf(2, 5))))
        assertEquals("Two taps of stage 2 against the hold", 1, StagePractice.mostMissed(threeStages, playWithout(threeStages, setOf(2, 3, 5))))
        assertEquals("Stages by time, as the practice takes its notes", 0, StagePractice.mostMissed(threeStages, playWithout(threeStages, setOf(0))))
    }

    @Test fun theWatchModePlaysAPracticeWhole() {
        val practice = requireNotNull(StagePractice.of(chart(Note(29.5, 0, 2, endTimeSeconds = 31.0)), 2))
        val game = HoldGame(practice.chart)
        for (touch in requireNotNull(AutoPlay.touches(practice.chart))) {
            game.advance(touch.time - .1)
            when (touch.kind) {
                AutoPlay.Kind.DOWN -> game.down(touch.finger, practice.chart.notes[touch.note].lane, touch.time, game.inputSegment, touch.note)
                AutoPlay.Kind.STROKE -> game.swipe(touch.finger, requireNotNull(touch.direction), touch.time, game.inputSegment)
                AutoPlay.Kind.UP -> game.up(touch.finger, touch.time, game.inputSegment)
            }
        }
        game.advance(practice.chart.durationSeconds + 2)
        val result = game.finish()
        assertEquals(0, result.missCount)
        assertTrue(result.totalJudgements > 0)
        assertEquals(result.totalJudgements, result.perfectPlusCount)
    }
}
