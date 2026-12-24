package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

/** Task 4.7: note times near a measured subdivision of a trusted tracked beat move onto it. */
class AlignmentTest {
    private val beats = (0 until 80).map { Beat(1.0 + it * .5, 1.0) }

    /** Attacks on the beats and on the eighths, each eighth [offsets] (cycling) from the middle of its beat. */
    private fun onsets(offsets: List<Double>) = (0 until 80).flatMap { i ->
        val t = 1.0 + i * .5
        listOf(Onset(t, .9, .9), Onset(t + .25 + offsets[i % offsets.size], .7, .8))
    }

    private fun analysis(onsets: List<Onset>, beats: List<Beat> = this.beats) = AudioAnalysis(42.0, "ab".repeat(32), 11025, 120.0,
        onsets, emptyList(), analysisVersion = AudioAnalyzer.ANALYSIS_VERSION,
        tempo = TempoEstimate(120.0, 0.0, 2, .95, false, emptyList()), beats = beats)

    @Test fun `times near a measured subdivision move onto it and nothing else moves or appears`() {
        // Eighths played on the middle, 10 ms late or early, or 40 ms late: the middle is measured, the 10 ms ones move.
        val onsets = onsets(listOf(0.0, .010, -.010, .040))
        val song = analysis(onsets)
        val grid = BeatGrid.of(song, duple = 4, triple = 6)!!
        var moved = 0
        for (level in Difficulty.entries) {
            val chart = ChartGenerator.generate(song, level)
            for (time in chart.notes.map { it.timeSeconds }.distinct()) {
                val onset = onsets.minBy { abs(it.timeSeconds - time) }.timeSeconds
                if (abs(onset - time) < .0006) continue
                moved++
                assertTrue("$level $time moved ${1000 * (time - onset)} ms", abs(time - onset) <= ChartGenerator.ALIGN + .0006)
                assertEquals("$level $time lies on the grid", 0.0, grid.distance(time), .0006)
                assertTrue("only the 10 ms early or late eighths move: $time", abs(abs(onset - time) - .010) < .0006)
            }
            assertTrue(ChartInvariants.all(chart, song).isEmpty())
        }
        assertTrue("some 10 ms eighths are in the charts and move", moved > 0)
    }

    @Test fun `an off-beat the song plays early is measured there and stays`() {
        // Every eighth 15 ms before the middle of the beat, as a detector times hats against later-timed kicks:
        // the grid's off-beat is measured 15 ms early, so no eighth moves away from its sound.
        val onsets = onsets(listOf(-.015))
        val song = analysis(onsets)
        assertEquals(.25 - .015, BeatGrid.of(song, duple = 4, triple = 6)!!.nearest(1.24) - 1.0, .0006)
        for (level in Difficulty.entries) {
            val chart = ChartGenerator.generate(song, level)
            assertTrue(chart.notes.all { note -> onsets.any { abs(it.timeSeconds - note.timeSeconds) < .0006 } })
        }
    }

    @Test fun `untrusted beats and songs without tracked beats keep the measured times`() {
        val onsets = onsets(listOf(0.0, .010, -.010, .040))
        for (song in listOf(analysis(onsets, beats.map { it.copy(confidence = .5) }), analysis(onsets, emptyList()))) {
            for (level in Difficulty.entries) {
                val chart = ChartGenerator.generate(song, level)
                assertTrue(chart.notes.all { note -> onsets.any { abs(it.timeSeconds - note.timeSeconds) < .0006 } })
            }
        }
    }
}
