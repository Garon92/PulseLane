package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class ComfortControlsTest {
    private fun map(version: String = ChartGenerator.ALGORITHM_VERSION, swipe: Swipe? = Swipe.RIGHT) =
        Chart(5.0, Difficulty.EXTREME, "c".repeat(64), version, 0, null,
            listOf(Stage(0, 0.0, 5.0)), listOf(Note(2.0, 1, 0, swipe = swipe)))

    @Test fun `swipe rewards direction without requiring tap precision from its starting contact`() {
        for (offset in listOf(-.140, -.100, .0, .100, .140)) {
            val game = HoldGame(map())
            game.down(1, 1, 2.0 + offset, game.inputSegment, 0)
            assertEquals(Judgement.PERFECT_PLUS, game.swipe(1, Swipe.RIGHT, 2.0 + offset + .40, game.inputSegment)?.judgement)
        }
        val wrong = HoldGame(map()); wrong.down(1, 1, 2.0, wrong.inputSegment, 0)
        assertEquals(Judgement.MISS, wrong.swipe(1, Swipe.LEFT, 2.02, wrong.inputSegment)?.judgement)
        val slow = HoldGame(map()); slow.down(1, 1, 2.0, slow.inputSegment, 0)
        assertEquals(Judgement.MISS, slow.swipe(1, Swipe.RIGHT, 2.451, slow.inputSegment)?.judgement)
    }

    @Test fun `tap accuracy stays strict while near misses have a small recovery margin`() {
        for ((offset, expected) in listOf(.040 to Judgement.PERFECT_PLUS, .080 to Judgement.PERFECT,
            .150 to Judgement.GREAT, .161 to Judgement.MISS)) {
            val game = HoldGame(map(swipe = null))
            assertEquals(expected, game.down(1, 1, 2.0 + offset, game.inputSegment, 0)?.judgement)
        }
    }

    @Test fun `archived v18 charts retain their existing swipe and timing score rules`() {
        val game = HoldGame(map(ChartGenerator.GROUNDED_BASS_VERSION))
        assertEquals("tile-gesture-score-v4", game.scoringVersion)
        game.down(1, 1, 1.90, game.inputSegment, 0)
        assertEquals(Judgement.GREAT, game.swipe(1, Swipe.RIGHT, 2.0, game.inputSegment)?.judgement)
    }

    @Test fun `an early tap outside its window does not hide an eligible arrow`() {
        val chart = map().copy(notes = listOf(Note(2.0, 1, 0), Note(2.01, 1, 0, swipe = Swipe.RIGHT)))
        val game = HoldGame(chart)
        game.down(1, 1, 1.79, game.inputSegment)
        assertNull(game.headJudgementAt(0))
        assertEquals(1, game.swipe(1, Swipe.RIGHT, 1.90, game.inputSegment)?.noteIndex)
        assertEquals(0, game.strayTapCount)
    }
}
