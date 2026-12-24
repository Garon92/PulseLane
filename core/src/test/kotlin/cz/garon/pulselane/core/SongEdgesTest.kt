package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class SongEdgesTest {
    @Test fun nearSilentPulsesDoNotTurnIntoTilesOrProlongPlayback() {
        val rate = 11025
        val duration = 35
        val pcm = FloatArray(rate * duration)
        fun strike(time: Double, gain: Double) {
            for (i in 0 until rate / 5) {
                val t = i.toDouble() / rate
                pcm[(time * rate).roundToInt() + i] += (gain * sin(2 * PI * 75 * t) * exp(-24 * t)).toFloat()
            }
        }
        for (i in 1..68) {
            val time = i * .5
            val gain = when {
                time in 4.0..9.0 || time in 14.0..28.0 -> .8
                time == 11.5 -> .095 // an intentional soft solo in a break
                else -> .0008
            }
            strike(time, gain)
        }
        val a = AudioAnalyzer.analyze(pcm, rate)
        val bounds = requireNotNull(a.window)
        assertTrue(bounds.start in 3.55..3.85)
        assertTrue(bounds.end in 28.45..28.80)
        assertTrue(a.onsets.any { abs(it.timeSeconds - 11.5) < .04 })
        for (chart in ChartGenerator.generateAll(a).values) {
            assertFalse(chart.notes.any { it.timeSeconds in 9.4..11.4 || it.timeSeconds in 11.9..13.8 })
            assertTrue(chart.notes.all { it.timeSeconds in 3.95..28.1 })
            val projected = bounds.project(chart)
            assertEquals(5, projected.stages.size)
            assertEquals(projected.durationSeconds, projected.stages.last().endSeconds, 1e-8)
            for ((original, played) in chart.notes.zip(projected.notes))
                assertEquals(original.timeSeconds, played.timeSeconds + bounds.start, 1e-9)
            assertTrue(projected.stages.all { it.endSeconds > it.startSeconds })
        }
        assertNull(SongEdges(List(200) { -42 }, 10.0).window)
        assertNull(SongEdges(List(200) { -96 }, 10.0).window)
    }

    @Test fun holdsEndInsideThePlayWindow() {
        // Loud to the end of the file, but the play window closes at 9 s. The last stage runs to the end of the file,
        // so only the window can stop a hold there (release B had one 0.32 s past it in one song). Every onset is a held
        // tone of 1.5 s (task 6.2), cut short by the next strong one.
        val onsets = (1..17).map { Onset(it * .5, if (it % 2 == 0) .9 else .6, sound = OnsetSound(.2, .7, .1, 1.5, 10.0)) }
        val analysis = AudioAnalysis(10.0, "7".repeat(64), 11025, 120.0, onsets, emptyList(), energyDb = List(200) { -12 },
            window = SongWindow(0.0, 9.0), beats = (0..20).map { Beat(it * .5, 1.0) })
        var holds = 0
        for (variant in 0 until 12) for (level in Difficulty.entries) {
            val chart = ChartGenerator.generate(analysis, level, variant)
            holds += chart.notes.count { it.endTimeSeconds != null }
            assertTrue("$level/$variant", chart.notes.all { (it.endTimeSeconds ?: it.timeSeconds) <= 9.0 + 1e-9 })
        }
        assertTrue("Holds were made", holds > 0)
    }
}
