package cz.garon.pulselane.core

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPlayTest {
    private fun chart(vararg notes: Note) = Chart(12.0, Difficulty.NORMAL, "00".repeat(32), ChartGenerator.ALGORITHM_VERSION, 0, null,
        listOf(Stage(0, 0.0, 12.0)), notes.toList())

    /** The touches through the game's own rules, its watermark trailing them as the game's frames do. */
    private fun play(chart: Chart): HoldGameResult {
        val game = HoldGame(chart)
        for (touch in requireNotNull(AutoPlay.touches(chart)) { "Not playable with two thumbs" }) {
            game.advance(touch.time - .1)
            when (touch.kind) {
                AutoPlay.Kind.DOWN -> assertNotNull("Note ${touch.note} is hit at its touch",
                    game.down(touch.finger, chart.notes[touch.note].lane, touch.time, game.inputSegment, touch.note)
                        ?: if (chart.notes[touch.note].swipe != null) Unit else null)
                AutoPlay.Kind.STROKE -> assertNotNull(game.swipe(touch.finger, requireNotNull(touch.direction), touch.time, game.inputSegment))
                AutoPlay.Kind.UP -> assertTrue(game.up(touch.finger, touch.time, game.inputSegment))
            }
        }
        game.advance(chart.durationSeconds + 2)
        return game.finish()
    }

    private fun assertPerfect(result: HoldGameResult, what: String) {
        assertEquals("$what: no miss", 0, result.missCount)
        assertEquals("$what: no tap outside a note", 0, result.strayTapCount)
        assertEquals("$what: every endpoint judged", result.totalJudgements, result.perfectPlusCount + result.perfectCount + result.greatCount)
        assertEquals("$what: every judgement PERFECT+", result.totalJudgements, result.perfectPlusCount)
        assertEquals("$what: the whole score", TapGame.MAX_SCORE, result.score)
    }

    @Test fun tapsAChordAHoldWithNotesBesideItAndAnArrowArePlayedPerfectly() {
        val chart = chart(Note(1.0, 0, 0), Note(1.5, 1, 0), Note(1.5, 2, 0), Note(2.0, 0, 0, endTimeSeconds = 3.0),
            Note(2.25, 2, 0), Note(2.5, 1, 0, swipe = Swipe.UP), Note(3.0, 2, 0), Note(3.5, 0, 0), Note(3.55, 1, 0))
        assertPerfect(play(chart), "fixture")
    }

    @Test fun aNoteThatNeedsAThirdThumbIsRefused() {
        val chart = chart(Note(1.0, 0, 0, endTimeSeconds = 3.0), Note(1.2, 1, 0, endTimeSeconds = 3.0), Note(2.0, 2, 0))
        assertNull(AutoPlay.touches(chart))
    }

    @Test fun aThumbLeavingAHoldCanTouchTheNextTileAtTheSameMoment() {
        val touches = requireNotNull(AutoPlay.touches(chart(Note(1.0, 0, 0, endTimeSeconds = 2.0), Note(1.5, 1, 0, endTimeSeconds = 2.0),
            Note(2.0, 2, 0))))
        val atTwo = touches.filter { it.time == 2.0 }
        assertEquals(listOf(AutoPlay.Kind.UP, AutoPlay.Kind.UP, AutoPlay.Kind.DOWN), atTwo.map { it.kind })
    }

    /** The generator's own maps of a beat with off-beat hats and a held bass, every level, are played whole. */
    @Test fun generatedMapsOfEveryLevelArePlayedPerfectly() {
        val rate = 11025
        val pcm = FloatArray(24 * rate)
        for (i in rate until 21 * rate) {
            val t = i.toDouble() / rate - 1
            val kick = t % .5
            val hat = (t + .25) % .5
            val bar = t % 2.0
            pcm[i] = (.6 * exp(-11 * kick) * sin(2 * PI * 96 * kick) + .012 * exp(-100 * hat) * sin(2 * PI * 3000 * hat) +
                (if (bar < 1.4) .18 * sin(2 * PI * 110 * t) else 0.0)).toFloat()
        }
        val analysis = AudioAnalyzer.analyze(pcm, rate)
        val charts = Difficulty.entries.map { ChartGenerator.generate(analysis, it) }
        assertTrue("Some level holds the bass", charts.any { chart -> chart.notes.any { it.endTimeSeconds != null } })
        assertTrue("Some level has arrows", charts.any { chart -> chart.notes.any { it.swipe != null } })
        assertTrue("Some level has chords", charts.any { chart -> chart.notes.groupBy { it.timeSeconds }.values.any { it.size > 1 } })
        for ((level, chart) in Difficulty.entries.zip(charts)) {
            assertTrue("$level has notes", chart.notes.isNotEmpty())
            assertPerfect(play(chart), "$level (${chart.notes.size} notes, ${chart.notes.count { it.endTimeSeconds != null }} holds, " +
                "${chart.notes.count { it.swipe != null }} arrows)")
        }
    }
}
