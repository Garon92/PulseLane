package cz.garon.pulselane.core

import kotlin.math.round
import org.junit.Assert.*
import org.junit.Test

/** Hand-specified non-repeating attack times; no annotated recording is a fixture. */
class OrnamentPhrasingTest {
    private data class Figure(val start: Double, val gaps: List<Double>)

    @Test fun `hard keeps all nine attacks of three unrelated short ornaments`() {
        val figures = listOf(Figure(30.0, listOf(.205, .181)),
            Figure(33.0, listOf(.218, .169)), Figure(36.0, listOf(.192, .211)))
        for (shift in listOf(0.0, .073)) {
            val targets = figures.flatMap { times(it, shift) }
            assertEquals(9, targets.size)
            val analysis = analysis(intro() + targets.map { Onset(it, .9, .65) })
            val chart = ChartGenerator.generate(analysis, Difficulty.NORMAL)
            assertContainsEveryAttack(targets, chart)
            assertValid(analysis, chart)
            assertEquals(chart.toCanonicalJson(), ChartGenerator.generate(analysis, Difficulty.NORMAL).toCanonicalJson())
        }
    }

    @Test fun `different length figures survive gradual gain and softer articulation`() {
        val figures = listOf(Figure(29.0, listOf(.170, .225, .193)),
            Figure(32.0, listOf(.221, .178)), Figure(35.0, listOf(.205, .174, .223, .187)))
        for (shift in listOf(.037, .119)) {
            val targets = figures.flatMap { times(it, shift) }
            val ornaments = targets.mapIndexed { index, time ->
                // The rise in strength is gradual; one softer front must not make
                // the whole phrase depend on a repeated template or perfect entry.
                Onset(time, .46 + .035 * index, if (index % 3 == 1) .24 else .65)
            }
            val source = analysis(intro() + ornaments)
            val charts = ChartGenerator.generateAll(source)
            assertContainsEveryAttack(targets, charts.getValue(Difficulty.NORMAL))
            for ((difficulty, chart) in charts) {
                assertValid(source, chart)
                assertEquals(chart, ChartGenerator.generate(source, difficulty))
            }
            val variant = ChartGenerator.generate(source, Difficulty.NORMAL, variant = 2)
            assertContainsEveryAttack(targets, variant)
            assertValid(source, variant)
            assertNotEquals(charts.getValue(Difficulty.NORMAL).notes, variant.notes)
        }
    }

    @Test fun `two separate close pairs do not jointly masquerade as one contiguous run`() {
        val pairs = listOf(listOf(30.0, 30.170), listOf(33.0, 33.170))
        val source = analysis(intro() + pairs.flatten().map { Onset(it, .9, .65) })
        val chart = ChartGenerator.generate(source, Difficulty.NORMAL)
        val heads = chart.notes.map { it.timeSeconds }.toSet()
        for (pair in pairs) {
            assertEquals("A lone pair keeps Hard's ordinary spacing; the other pair is three seconds away",
                1, pair.count { canonical(it) in heads })
        }
        assertValid(source, chart)
    }

    @Test fun `weak intermittent texture between strong notes does not receive the whole run exemption`() {
        val main = listOf(29.0, 30.1, 31.4, 32.6, 34.0, 35.1, 36.5)
        val texture = main.flatMapIndexed { index, time ->
            listOf(time + .174 + .003 * (index % 3), time + .377 + .005 * (index % 2))
        }
        val source = analysis(intro() + main.map { Onset(it, .9, .75) } +
            texture.map { Onset(it, .20, .08) })
        val chart = ChartGenerator.generate(source, Difficulty.NORMAL)
        val heads = chart.notes.map { it.timeSeconds }.toSet()
        assertContainsEveryAttack(main, chart)
        for (pair in texture.chunked(2)) {
            assertTrue("Two weak changes must not become a complete three-head run with their preceding accent",
                pair.count { canonical(it) in heads } <= 1)
        }
        assertValid(source, chart)
    }

    @Test fun `regular spectral changes need audible articulation to earn dense hard spacing`() {
        val times = (0 until 65).map { canonical(1.0 + it * .2) }
        val weak = AudioAnalysis(16.0, "91".repeat(32), 11025, null,
            times.mapIndexed { index, time ->
                Onset(time, if (index % 2 == 0) .8 else .9, if (index % 2 == 0) .08 else .10)
            }, emptyList(), "regular-spectral-change-control")
        val clear = weak.copy(onsets = weak.onsets.map { it.copy(definition = .75) })
        val weakChart = ChartGenerator.generate(weak, Difficulty.NORMAL)
        val clearChart = ChartGenerator.generate(clear, Difficulty.NORMAL)
        val weakHeads = weakChart.notes.map { it.timeSeconds }.distinct().size
        val clearHeads = clearChart.notes.map { it.timeSeconds }.distinct().size
        assertTrue("Weak fronts may still receive ordinary notes", weakHeads > 0)
        assertTrue("Regular timing and large spectral changes alone must not earn the same dense figure: weak=$weakHeads clear=$clearHeads",
            clearHeads >= weakHeads + 6)
        assertTrue("Even clear attacks remain subject to the effort budget", clearHeads < times.size)
        for ((source, chart) in listOf(weak to weakChart, clear to clearChart)) {
            // Hard's maximum permitted full eight-second budget for a short track
            // is 28 heads, including second heads of simultaneous chords.
            assertTrue(chart.notes.groupBy { (it.timeSeconds / 8).toInt() }.values.all { it.size <= 28 })
            assertValid(source, chart)
            assertEquals(chart, ChartGenerator.generate(source, Difficulty.NORMAL))
        }
    }

    @Test fun `stale global tempo cannot remove a softer clear attack inside an articulated run`() {
        val targets = (0 until 6).map { canonical(30.073 + it * .2) }
        val run = targets.mapIndexed { index, time -> Onset(time, if (index == 3) .351 else .9, .75) }
        val unknown = analysis(intro() + run)
        val stale = unknown.copy(estimatedBpm = 120.0,
            tempo = TempoEstimate(120.0, 0.0, 2, .95, false, emptyList()))
        for (source in listOf(unknown, stale)) {
            val chart = ChartGenerator.generate(source, Difficulty.NORMAL)
            assertContainsEveryAttack(targets, chart)
            assertValid(source, chart)
            assertEquals(chart, ChartGenerator.generate(source, Difficulty.NORMAL))
        }
    }

    private fun intro(): List<Onset> = (0 until 96).map { Onset(1.0 + it * .25, .9, .65) }

    private fun times(figure: Figure, shift: Double): List<Double> {
        var time = figure.start + shift
        return listOf(canonical(time)) + figure.gaps.map { gap -> time += gap; canonical(time) }
    }

    private fun analysis(onsets: List<Onset>) = AudioAnalysis(40.0, "56".repeat(32), 11025, null,
        onsets.sortedBy { it.timeSeconds }, emptyList(), "known-unrepeated-ornaments")

    private fun canonical(time: Double): Double = round(time * 1000) / 1000

    private fun assertContainsEveryAttack(expected: List<Double>, chart: Chart) {
        val actual = chart.notes.map { it.timeSeconds }.toSet()
        val missing = expected.map(::canonical).filter { it !in actual }
        assertTrue("${chart.difficulty} omitted known ornament attacks: $missing", missing.isEmpty())
    }

    private fun assertValid(analysis: AudioAnalysis, chart: Chart) {
        val actual = chart.notes.map { it.timeSeconds }.toSet()
        val measured = analysis.onsets.map { canonical(it.timeSeconds) }.toSet()
        assertTrue("Every head stays on a measured attack; no grid snapping", actual.all { it in measured })
        assertTrue("The break before the ornaments stays empty", actual.none { it > 24.75 && it < 29.0 })
        assertTrue("The final silence stays empty", actual.none { it > canonical(analysis.onsets.last().timeSeconds) })
        assertEquals(chart.notes.sortedWith(compareBy<Note> { it.timeSeconds }.thenBy { it.lane }), chart.notes)
        for (note in chart.notes) {
            val stage = chart.stages[note.stage]
            assertTrue(note.timeSeconds >= stage.startSeconds && note.timeSeconds < stage.endSeconds)
        }
        assertThumbFeasible(chart)
    }

    /** Exhaust all centre-thumb choices, with real hold occupancy and lift time. */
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
            assertTrue("No head in a held lane", holds.none { held -> group.any { it.lane == held.lane } })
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
}
