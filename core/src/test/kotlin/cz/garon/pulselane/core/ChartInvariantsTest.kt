package cz.garon.pulselane.core

import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class ChartInvariantsTest {
    @Test fun `structure accepts and rejects exactly what the previous validateChart did`() {
        val random = Random(20261121L)
        var rejected = 0
        repeat(20_000) {
            val chart = randomChart(random)
            val legacy = runCatching { legacyValidate(chart) }.isFailure
            val now = ChartInvariants.structure(chart).isNotEmpty()
            assertEquals("Chart $chart", legacy, now)
            if (now) rejected++
        }
        assertTrue("Both outcomes must be exercised ($rejected rejected)", rejected in 2_000..18_000)
    }

    @Test fun `generated charts keep every promise of the generator`() {
        val analysis = AudioAnalysis(64.0, "d".repeat(64), 11025, 120.0,
            (0 until 240).map { Onset(2.0 + it * .25, if (it % 4 == 0) .9 else .4, if (it % 8 == 0) .9 else null) },
            emptyList(), AudioAnalyzer.ANALYSIS_VERSION, TempoEstimate(120.0, 0.0, 2, .9, false, emptyList()),
            List(1280) { -14 }, percussion = (0 until 120).map { Onset(2.125 + it * .5, .2) },
            bass = (0 until 60).map { Onset(2.0 + it, .6) }, melody = (0 until 80).map { Onset(2.0 + it * .75, .5) })
        for (level in Difficulty.values()) {
            val chart = ChartGenerator.generate(analysis, level)
            assertEquals("$level", emptyList<ChartInvariants.Violation>(), ChartInvariants.all(chart, analysis))
        }
    }

    @Test fun `stages spacing and events are reported with their place`() {
        val stages = List(5) { Stage(it, it * 2.0, it * 2.0 + 2) }
        val good = chart(Difficulty.EASY, listOf(Note(1.0, 0, 0), Note(3.0, 1, 1)), stages)
        assertEquals(emptyList<ChartInvariants.Violation>(), ChartInvariants.stages(good) + ChartInvariants.spacing(good))
        val gap = chart(Difficulty.EASY, listOf(Note(1.0, 0, 0), Note(1.1, 2, 0)), stages)
        assertEquals(listOf("spacing"), ChartInvariants.spacing(gap).map { it.rule })
        val wrongStage = chart(Difficulty.EASY, listOf(Note(3.0, 0, 0)), stages)
        assertEquals(listOf("note stage"), ChartInvariants.stages(wrongStage).map { it.rule })
        val hole = chart(Difficulty.EASY, listOf(Note(1.0, 0, 0)), stages.mapIndexed { i, s -> if (i == 2) s.copy(startSeconds = 4.5) else s })
        assertTrue(ChartInvariants.stages(hole).any { it.rule == "stages" })
        val analysis = AudioAnalysis(10.0, "0".repeat(64), 11025, null, listOf(Onset(1.0, .5)), emptyList())
        assertEquals(listOf(3.0), ChartInvariants.onEvents(good, analysis).map { it.timeSeconds })
    }

    @Test fun `hold phrases keep the held lane free and cue a centre hold`() {
        val stages = listOf(Stage(0, 0.0, 10.0))
        val blocked = chart(Difficulty.NORMAL, listOf(Note(1.0, 0, 0, endTimeSeconds = 2.0), Note(1.5, 0, 0)), stages)
        assertTrue(ChartInvariants.holdPhrases(blocked).any { it.detail.contains("blocks") })
        val uncued = chart(Difficulty.NORMAL, listOf(Note(1.0, 1, 0, endTimeSeconds = 2.0)), stages)
        assertTrue(ChartInvariants.holdPhrases(uncued).any { it.detail.contains("cue") })
        val cued = chart(Difficulty.NORMAL, listOf(Note(1.0, 1, 0, endTimeSeconds = 2.0), Note(1.3, 0, 0), Note(1.6, 0, 0)), stages)
        assertEquals(emptyList<ChartInvariants.Violation>(), ChartInvariants.holdPhrases(cued))
    }

    @Test fun `two thumbs need recovery and cannot play three lanes at once`() {
        // Lane 0 twice in 100 ms needs the left thumb twice.
        assertNotNull(ChartInvariants.twoThumbs(listOf(Note(1.0, 0, 0), Note(1.1, 0, 0)), .165))
        // Alternating sides at the same speed is fine; the centre can go to whichever thumb is free.
        assertNull(ChartInvariants.twoThumbs(listOf(Note(1.0, 0, 0), Note(1.1, 2, 0), Note(1.2, 1, 0), Note(1.3, 2, 0)), .165))
        // A chord occupies both thumbs, so a centre head right after it has no thumb.
        assertNotNull(ChartInvariants.twoThumbs(listOf(Note(1.0, 0, 0), Note(1.0, 2, 0), Note(1.1, 1, 0)), .165))
        // The left thumb holds until 2 s and is busy until 2.135 s; the right one just played at 1.95 s.
        assertNotNull(ChartInvariants.twoThumbs(listOf(Note(1.0, 0, 0, endTimeSeconds = 2.0), Note(1.95, 2, 0), Note(2.05, 1, 0)), .190))
        assertNull(ChartInvariants.twoThumbs(listOf(Note(1.0, 0, 0, endTimeSeconds = 2.0), Note(1.95, 2, 0), Note(2.2, 1, 0)), .190))
    }

    private fun chart(level: Difficulty, notes: List<Note>, stages: List<Stage>) =
        Chart(stages.last().endSeconds, level, "0".repeat(64), "fixture", 0, null, stages, notes)

    private fun randomChart(random: Random): Chart {
        val duration = listOf(10.0, 30.0, -1.0, Double.NaN)[if (random.nextInt(20) == 0) 2 + random.nextInt(2) else random.nextInt(2)]
        val notes = mutableListOf<Note>()
        var t = random.nextDouble() * .5
        repeat(random.nextInt(25)) {
            if (random.nextInt(5) != 0) t += .05 + random.nextDouble() * 1.2
            val time = if (random.nextInt(40) == 0) t - 3 else t
            val lane = if (random.nextInt(30) == 0) 3 else random.nextInt(3)
            val hold = if (random.nextInt(4) == 0) time + .05 + random.nextDouble() * 2.5 else null
            val swipe = if (random.nextInt(5) == 0) Swipe.values()[random.nextInt(4)] else null
            notes += Note(time, lane, 0, hold, if (hold != null && random.nextInt(8) != 0) null else swipe)
        }
        val pace = listOf(null, null, 1.0, 1.03, 1.2)[random.nextInt(5)]
        val safeDuration = if (duration.isFinite() && duration > 0) duration else 10.0
        return Chart(duration, Difficulty.HARD, "0".repeat(64), "random", 0, null, listOf(Stage(0, 0.0, safeDuration)), notes, scrollPace = pace)
    }

    /** HoldGame.validateChart as it was before ChartInvariants (v0.19.1), kept verbatim as the reference. */
    private fun legacyValidate(chart: Chart) {
        require(chart.durationSeconds.isFinite() && chart.durationSeconds >= 0)
        require(chart.scrollPace == null || chart.scrollPace.isFinite() && chart.scrollPace in .94..1.06)
        val holdEnd = DoubleArray(3) { -Double.MAX_VALUE }
        var index = 0
        while (index < chart.notes.size) {
            val time = chart.notes[index].timeSeconds
            require(time.isFinite() && time >= 0 && time < chart.durationSeconds)
            require(index == 0 || time >= chart.notes[index - 1].timeSeconds)
            var end = index
            var lanes = 0
            val activeHolds = holdEnd.count { it > time }
            while (end < chart.notes.size && chart.notes[end].timeSeconds == time) {
                val note = chart.notes[end++]
                require(note.endTimeSeconds == null || note.swipe == null)
                require(note.lane in 0..2 && lanes and (1 shl note.lane) == 0)
                require(holdEnd[note.lane] <= time) { "A held lane cannot contain another head" }
                lanes = lanes or (1 shl note.lane)
                note.endTimeSeconds?.let { tail ->
                    require(tail.isFinite() && tail - time > TapGame.MISS_WINDOW_SECONDS + 1e-9 && tail <= chart.durationSeconds)
                    holdEnd[note.lane] = tail
                }
            }
            require(activeHolds + end - index <= 2) { "Chart requires more than two simultaneous contacts" }
            index = end
        }
    }
}
