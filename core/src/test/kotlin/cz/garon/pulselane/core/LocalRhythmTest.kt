package cz.garon.pulselane.core

import kotlin.math.ceil
import kotlin.math.round
import org.junit.Assert.*
import org.junit.Test

/** Known musical attack times, independent of detection, tempo fitting or local-rhythm internals. */
class LocalRhythmTest {
    private data class Fixture(val analysis: AudioAnalysis, val offbeats: List<Double>)
    private val staleTempo = TempoEstimate(120.0, 0.0, 2, .95, false, emptyList())

    @Test fun `earlier straight music cannot erase a later playable swing figure`() {
        for (prefix in listOf(false, true)) for (strength in listOf(.50, .32)) {
            for (tempo in listOf(null, staleTempo)) {
                val fixture = groove(List(29) { .65 }, 2.0 / 3, strength, prefix, tempo)
                assertEquals(29, fixture.offbeats.size)
                val chart = ChartGenerator.generate(fixture.analysis, Difficulty.NORMAL)
                val recovered = recovered(chart, fixture.offbeats)
                assertTrue("prefix=$prefix weak=$strength tempo=${tempo?.bpm}: $recovered/29 swing offbeats", recovered >= 24)
                assertTrue("The whole long-short figure should remain present",
                    chart.notes.map { it.timeSeconds }.distinct().count { it >= 60.0 } >= 54)
                assertValid(fixture.analysis, chart)
                assertEquals(chart.toCanonicalJson(), ChartGenerator.generate(fixture.analysis, Difficulty.NORMAL).toCanonicalJson())
            }
        }
    }

    @Test fun `local groove adapts across shuffle ratios and tempos without snapping attacks`() {
        // Include short gaps both below and above the original 216.7 ms failure.
        // Every figure is physically playable at Hard's existing spacing limits.
        for ((beat, ratio) in listOf(.58 to .58, .62 to .70, .68 to (2.0 / 3), .70 to .62)) {
            val beats = List((18.0 / beat).toInt()) { beat }
            val fixture = groove(beats, ratio, .40, true, staleTempo, phase = .071)
            val charts = ChartGenerator.generateAll(fixture.analysis)
            val hard = charts.getValue(Difficulty.NORMAL)
            val minimum = ceil(fixture.offbeats.size * .80).toInt()
            assertTrue("beat=$beat ratio=$ratio: ${recovered(hard, fixture.offbeats)}/${fixture.offbeats.size}",
                recovered(hard, fixture.offbeats) >= minimum)
            for ((difficulty, chart) in charts) {
                assertValid(fixture.analysis, chart)
                assertEquals(chart, ChartGenerator.generate(fixture.analysis, difficulty))
            }
        }
    }

    @Test fun `accelerating and slowing swing follow actual local intervals despite stale global tempo`() {
        for (accelerating in listOf(false, true)) {
            val beats = List(28) { index -> .61 + .08 * index / 27 }.let { if (accelerating) it.reversed() else it }
            val fixture = groove(beats, 2.0 / 3, .32, true, staleTempo, phase = .053)
            val charts = ChartGenerator.generateAll(fixture.analysis)
            val hard = charts.getValue(Difficulty.NORMAL)
            assertTrue("accelerating=$accelerating: ${recovered(hard, fixture.offbeats)}/28 rubato offbeats",
                recovered(hard, fixture.offbeats) >= 23)
            for (chart in charts.values) assertValid(fixture.analysis, chart)
            assertNotEquals(hard.notes, ChartGenerator.generate(fixture.analysis, Difficulty.NORMAL, variant = 1).notes)
        }
    }

    @Test fun `an isolated weak transient does not inherit repetition from surrounding regular music`() {
        val main = (0 until 74).map { Onset(1.0 + it * .5, .9, .85) }
        // This is one isolated extra attack, not a recurring offbeat or a fill.
        val isolated = Onset(12.137, .16, .25)
        val analysis = AudioAnalysis(40.0, "73".repeat(32), 11025, 120.0,
            (main + isolated).sortedBy { it.timeSeconds }, emptyList(), tempo = staleTempo)
        for (chart in ChartGenerator.generateAll(analysis).values) {
            assertFalse("${chart.difficulty} promoted isolated texture",
                chart.notes.any { it.timeSeconds == canonical(isolated.timeSeconds) })
            assertValid(analysis, chart)
        }
    }

    private fun groove(beats: List<Double>, ratio: Double, strength: Double, prefix: Boolean,
                       tempo: TempoEstimate?, phase: Double = 0.0): Fixture {
        val onsets = mutableListOf<Onset>()
        if (prefix) for (i in 0 until 112) {
            onsets += Onset(1.0 + i * .5, .9, .85)
            onsets += Onset(1.25 + i * .5, strength, .85)
        }
        val offbeats = mutableListOf<Double>()
        var time = 60.0 + phase
        for (beat in beats) {
            onsets += Onset(time, .9, .85)
            val offbeat = time + beat * ratio
            onsets += Onset(offbeat, strength, .85)
            offbeats += canonical(offbeat)
            time += beat
        }
        check(onsets.last().timeSeconds < 80.0)
        return Fixture(AudioAnalysis(80.0, "34".repeat(32), 11025, tempo?.bpm,
            onsets, emptyList(), "known-local-rhythm-fixture", tempo), offbeats)
    }

    private fun canonical(time: Double): Double = round(time * 1000) / 1000

    private fun recovered(chart: Chart, times: List<Double>): Int {
        val heads = chart.notes.map { it.timeSeconds }.toSet()
        return times.count { it in heads }
    }

    private fun assertValid(analysis: AudioAnalysis, chart: Chart) {
        val measured = analysis.onsets.map { canonical(it.timeSeconds) }.toSet()
        assertTrue("No quantized or invented attacks", chart.notes.all { it.timeSeconds in measured })
        if (analysis.durationSeconds == 80.0) {
            assertTrue("No notes in the actual inter-section rest",
                chart.notes.none { it.timeSeconds > 56.75 && it.timeSeconds < 60.0 })
        }
        assertEquals(chart.notes.sortedWith(compareBy<Note> { it.timeSeconds }.thenBy { it.lane }), chart.notes)
        for (note in chart.notes) {
            val stage = chart.stages[note.stage]
            assertTrue(note.timeSeconds >= stage.startSeconds && note.timeSeconds < stage.endSeconds)
        }
        assertThumbFeasible(chart)
    }

    /** Enumerate flexible centre assignments; fixed side thumbs each recover after
     * a head and remain occupied until a hold's tail plus 135 ms. */
    private fun assertThumbFeasible(chart: Chart) {
        val recovery = when (chart.difficulty) {
            Difficulty.EASY -> .215
            Difficulty.NORMAL -> .190
            Difficulty.HARD, Difficulty.EXTREME -> .165
        }
        var states = setOf(Double.NEGATIVE_INFINITY to Double.NEGATIVE_INFINITY)
        val holds = mutableListOf<Note>()
        for ((time, group) in chart.notes.groupBy { it.timeSeconds }.toSortedMap()) {
            assertTrue(group.size in 1..2)
            assertEquals(group.size, group.map { it.lane }.distinct().size)
            assertTrue(group.all { it.lane in 0..2 })
            holds.removeAll { it.endTimeSeconds!! <= time }
            assertTrue("No new head in a held lane", holds.none { held -> group.any { it.lane == held.lane } })
            val assignments = group.fold(listOf(emptyList<Int>())) { prefixes, note ->
                val thumbs = when (note.lane) { 0 -> listOf(0); 2 -> listOf(1); else -> listOf(0, 1) }
                prefixes.flatMap { prefix -> thumbs.filter { it !in prefix }.map { prefix + it } }
            }
            val next = mutableSetOf<Pair<Double, Double>>()
            for ((left, right) in states) for (assignment in assignments) {
                if (0 in assignment && time < left - 1e-9) continue
                if (1 in assignment && time < right - 1e-9) continue
                var nextLeft = left
                var nextRight = right
                for ((note, hand) in group.zip(assignment)) {
                    val available = maxOf(time + recovery, note.endTimeSeconds?.plus(.135) ?: time)
                    if (hand == 0) nextLeft = available else nextRight = available
                }
                next += nextLeft to nextRight
            }
            assertTrue("No two-thumb assignment at $time on ${chart.difficulty}", next.isNotEmpty())
            states = next
            holds += group.filter { it.endTimeSeconds != null }
        }
    }

    /** After release F: whether a run of half beats is a figure depends on the beat, not on 225 ms (eighths at 125 BPM last 240 ms). */
    @Test fun `a run of half beats is a figure at any tempo, also with a few ms of jitter`() {
        fun run(step: Double, jitter: Double) = List(24) { Onset(1.0 + it * step + if (it % 2 == 1) jitter else 0.0, .8) }
        for (jitter in listOf(0.0, .008, -.008)) {
            val slow = run(.240, jitter)
            assertTrue("125 BPM eighths, jitter $jitter", LocalRhythm(slow, emptySet()) { .480 }.at(12).figure)
            // Without a trusted beat the old absolute limit stays: 240 ms is not a figure, 210 ms is.
            assertFalse(LocalRhythm(slow, emptySet()).at(12).figure)
            assertTrue(LocalRhythm(run(.210, jitter), emptySet()).at(12).figure)
        }
        // Quarter notes stay plain at any tempo.
        assertFalse(LocalRhythm(run(.480, 0.0), emptySet()) { .480 }.at(12).figure)
    }
}
