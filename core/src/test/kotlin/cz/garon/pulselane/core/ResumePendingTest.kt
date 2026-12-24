package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class ResumePendingTest {
    private fun chart(notes: List<Note>) = Chart(8.0, Difficulty.HARD, "b".repeat(64),
        ChartGenerator.ALGORITHM_VERSION, 0, 120.0, listOf(Stage(0, 0.0, 8.0)), notes)

    @Test fun `late pending lowest head becomes playable after rewind without rescoring old heads`() {
        val game = HoldGame(chart(listOf(Note(1.0, 0, 0), Note(2.0, 1, 0), Note(3.0, 2, 0))))
        game.down(1, 0, 1.0, game.inputSegment, 0); game.up(1, 1.01, game.inputSegment)
        game.advance(2.04)
        val before = game.snapshot()
        val oldSegment = game.inputSegment
        game.freezeContacts(2.09)
        val start = game.replayInputStart()
        assertTrue(start < 1.86)
        game.resumeAt(start)
        assertEquals(before, game.snapshot())
        assertNull(game.down(99, 1, 2.0, oldSegment, 1))
        assertEquals(Judgement.PERFECT_PLUS, game.down(2, 1, 2.0, game.inputSegment, 1)?.judgement)
        assertEquals(Judgement.PERFECT_PLUS, game.headJudgementAt(0))
        assertEquals(2, game.judgedEndpoints)
        game.up(2, 2.01, game.inputSegment)
        game.down(3, 2, 3.0, game.inputSegment, 2)
        assertEquals(0, game.missCount)
        assertEquals(0, game.strayTapCount)
        assertEquals(3, game.judgedEndpoints)
    }

    @Test fun `pausing an unfinished swipe restores its pending head instead of failing it`() {
        val game = HoldGame(chart(listOf(Note(2.0, 1, 0, swipe = Swipe.RIGHT), Note(3.0, 2, 0))))
        game.down(1, 1, 1.97, game.inputSegment, 0)
        game.freezeContacts(2.03)
        assertNull(game.headJudgementAt(0))
        assertEquals(0, game.missCount)
        game.resumeAt(game.replayInputStart())
        game.down(2, 1, 1.98, game.inputSegment, 0)
        assertEquals(Judgement.PERFECT_PLUS, game.swipe(2, Swipe.RIGHT, 2.04, game.inputSegment)?.judgement)
    }

    @Test fun `a paused owned stroke that crossed its head deadline can expire on replay`() {
        val game = HoldGame(chart(listOf(Note(2.0, 1, 0, swipe = Swipe.UP), Note(4.0, 2, 0))))
        game.down(1, 1, 2.0, game.inputSegment, 0)
        game.advance(2.27)
        game.freezeContacts(2.28)
        game.resumeAt(game.replayInputStart())
        game.advance(2.27)
        assertEquals(Judgement.MISS, game.headJudgementAt(0))
        assertEquals(1, game.missCount)
    }

    @Test fun `held endpoint and pending head survive a second pause during replay`() {
        val game = HoldGame(chart(listOf(Note(1.0, 0, 0, 4.0), Note(2.0, 2, 0), Note(5.0, 1, 0))))
        game.down(1, 0, 1.0, game.inputSegment, 0)
        game.advance(2.03); game.freezeContacts(2.08)
        assertTrue(game.regrip(7, 0, game.inputSegment))
        game.clearFrozenRegrips()
        assertTrue(game.regrip(8, 0, game.inputSegment))
        game.resumeAt(game.replayInputStart())
        game.down(9, 2, 2.0, game.inputSegment, 1); game.up(9, 2.01, game.inputSegment)
        assertTrue(game.move(8, true, 2.02, game.inputSegment))
        game.advance(game.holdCompletionAt(0))
        assertEquals(Judgement.PERFECT_PLUS, game.tailJudgementAt(0))
        assertEquals(0, game.missCount)
    }
}
