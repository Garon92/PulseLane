package cz.garon.pulselane.core

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class TileGestureTest {
    private val stages = listOf(Stage(0, 0.0, 12.0))
    private fun game(vararg notes: Note) = HoldGame(Chart(12.0, Difficulty.NORMAL, "1".repeat(64),
        ChartGenerator.ALGORITHM_VERSION, 0, 120.0, stages, notes.toList()))

    @Test fun directEarlyTouchConsumesOnlyThatTileAndBreaksCombo() {
        val session = game(Note(1.0, 0, 0), Note(2.0, 0, 0), Note(3.0, 0, 0))
        session.down(1, 0, 1.0, 0, 0)
        session.up(1, 1.01, 0)
        assertEquals(1, session.combo)
        assertEquals(Judgement.MISS, session.down(1, 0, 1.5, 0, 1)?.judgement)
        assertEquals(0, session.combo)
        assertNull(session.headJudgementAt(2))
        session.up(1, 1.51, 0)
        session.down(1, 0, 3.0, 0, -1)
        assertNull(session.headJudgementAt(2))
        assertEquals(1, session.strayTapCount)
    }

    @Test fun swipeRequiresCorrectMotionFromTheSameFingerWithinItsDeadline() {
        for (direction in Swipe.entries) {
            val session = game(Note(1.0, 0, 0, swipe = direction), Note(2.0, 1, 0, swipe = direction))
            session.down(3, 0, 1.0, 0, 0)
            assertNull(session.swipe(7, direction, 1.03, 0))
            session.advance(1.145)
            assertNull(session.headJudgementAt(0))
            assertEquals(Judgement.PERFECT_PLUS, session.swipe(3, direction, 1.16, 0)?.judgement)
            session.up(3, 1.17, 0)
            session.down(3, 1, 2.0, 0, 1)
            val wrong = Swipe.entries.first { it != direction }
            assertEquals(Judgement.MISS, session.swipe(3, wrong, 2.02, 0)?.judgement)
            assertEquals(0, session.combo)
        }
    }

    @Test fun abandonedAndExpiredSwipesResolveExactlyOnce() {
        val session = game(Note(1.0, 1, 0, swipe = Swipe.UP), Note(3.0, 0, 0, swipe = Swipe.RIGHT))
        session.down(2, 1, .95, 0, 0)
        session.up(2, 1.0, 0)
        assertEquals(Judgement.MISS, session.headJudgementAt(0))
        session.down(2, 0, 3.0, 0, 1)
        session.advance(3.451)
        assertEquals(Judgement.MISS, session.headJudgementAt(1))
        assertNull(session.swipe(2, Swipe.RIGHT, 3.46, 0))
        assertEquals(2, session.finish().missCount)
    }

    /** Task 6.2: holds sit only on held tones and end when the tone stops; they may be longer than the old 1.25 s. */
    @Test fun generatedHoldsSitOnHeldTonesAndEndWhenTheyStop() {
        // Onsets every 0.55 s with gaps after 2.2 s and 8.8 s. The onset at 2.2 s rings 1.0 s, the one at 8.8 s 2.0 s, the
        // one at 4.4 s only 0.3 s, the others 0.1 s.
        fun ring(time: Double) = when { abs(time - 2.2) < 1e-9 -> 1.0; abs(time - 8.8) < 1e-9 -> 2.0; abs(time - 4.4) < 1e-9 -> .3; else -> .1 }
        val times = (1 until 32).map { it * .55 }.filter { it !in 2.3..3.5 && it !in 8.9..10.9 }
        val onsets = times.map { Onset(it, .85, sound = OnsetSound(.2, .7, .1, ring(it), 10.0)) }
        val analysis = AudioAnalysis(20.0, "a".repeat(64), 11025, 120.0, onsets, emptyList(), energyDb = List(400) { -18 })
        var long = false
        for (level in listOf(Difficulty.NORMAL, Difficulty.HARD, Difficulty.EXTREME)) {
            val chart = ChartGenerator.generate(analysis, level)
            val holds = chart.notes.filter { it.endTimeSeconds != null }
            assertTrue("$level: $holds", holds.all { abs(it.timeSeconds - 2.2) < 1e-6 || abs(it.timeSeconds - 8.8) < 1e-6 })
            assertEquals("$level", 3.2, holds.single { abs(it.timeSeconds - 2.2) < 1e-6 }.endTimeSeconds!!, 1e-6)
            holds.singleOrNull { abs(it.timeSeconds - 8.8) < 1e-6 }?.let { hold ->
                // Where the tone stops, unless its stage ends first; longer than the old rule's 1.25 s either way.
                val stageEnd = chart.stages.first { hold.timeSeconds >= it.startSeconds && hold.timeSeconds < it.endSeconds }.endSeconds
                assertEquals("$level", minOf(10.8, stageEnd), hold.endTimeSeconds!!, 1e-6)
                assertTrue("$level", hold.endTimeSeconds - hold.timeSeconds > 1.25)
                long = true
            }
        }
        assertTrue("A two-second tone becomes a two-second hold on some level", long)
        // Without the onsets' sounds nothing is a held tone.
        assertTrue(ChartGenerator.generate(analysis.copy(onsets = onsets.map { it.copy(sound = null) }), Difficulty.HARD)
            .notes.none { it.endTimeSeconds != null })
        val map = ChartGenerator.generate(analysis, Difficulty.HARD)
        val hold = map.notes.first { it.endTimeSeconds != null }
        assertTrue(map.toCanonicalJson().contains("\"endTimeSeconds\""))
        val session = HoldGame(map)
        val index = map.notes.indexOf(hold)
        session.down(0, hold.lane, hold.timeSeconds, 0, index)
        assertTrue(session.isHoldViable(index))
        session.up(0, hold.endTimeSeconds!!, 0)
        session.advance(hold.endTimeSeconds)
        assertEquals(Judgement.PERFECT_PLUS, session.tailJudgementAt(index))
    }

    @Test fun normalAdmitsShortAccentedFillsAndLetsWeakTexturePass() {
        val sparse = (1..22).map { Onset(it * .50, .8) }
        val fill = (0..8).map { Onset(12.0 + it * .16, .9) }
        val texture = (0..7).map { Onset(5.11 + it * .5, .02) }
        val a = AudioAnalysis(20.0, "8".repeat(64), 11025, 120.0, (sparse + fill + texture).sortedBy { it.timeSeconds }, emptyList())
        val map = ChartGenerator.generate(a, Difficulty.NORMAL)
        val dense = map.notes.filter { it.timeSeconds >= 12 }.map { it.timeSeconds }.distinct()
        assertTrue("Normal selects audible accents across the fill: $dense", dense.size in 4..6)
        assertTrue(dense.zipWithNext().all { (l,r) -> r-l >= .2 })
        assertTrue(map.notes.none { n -> texture.any { kotlin.math.abs(it.timeSeconds - n.timeSeconds) < .001 } })
        assertEquals(map.toCanonicalJson(), ChartGenerator.generate(a, Difficulty.NORMAL).toCanonicalJson())
    }
}
