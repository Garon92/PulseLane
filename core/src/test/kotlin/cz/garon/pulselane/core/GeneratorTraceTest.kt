package cz.garon.pulselane.core

import java.util.Random
import org.junit.Assert.*
import org.junit.Test

/** Task 1.14: the decision trace explains each attack and never changes a chart. */
class GeneratorTraceTest {
    private val analyses = (1..40).map { RandomAnalyses.make(Random(it.toLong()), it) }

    @Test fun `a chart is the same with a trace and without`() {
        for ((seed, analysis) in analyses.withIndex()) for (level in Difficulty.entries) {
            assertEquals("seed ${seed + 1} $level", ChartGenerator.generate(analysis, level).toCanonicalJson(),
                ChartGenerator.generate(analysis, level, trace = GeneratorTrace()).toCanonicalJson())
        }
    }

    @Test fun `kept attacks are exactly the chart's notes`() {
        for ((seed, analysis) in analyses.withIndex()) for (level in Difficulty.entries) {
            val trace = GeneratorTrace()
            val chart = ChartGenerator.generate(analysis, level, trace = trace)
            val kept = trace.decisions.filter { it.rule == GeneratorTrace.Rule.KEPT }
            val byTime = chart.notes.groupBy { it.timeSeconds }
            val where = "seed ${seed + 1} $level"
            assertEquals(where, kept.size, kept.map { it.timeSeconds }.toSet().size)
            assertEquals(where, byTime.keys, kept.map { it.timeSeconds }.toSet())
            for (decision in kept) {
                val notes = byTime.getValue(decision.timeSeconds)
                val expected = when {
                    notes.size > 1 -> "chord"
                    notes[0].endTimeSeconds != null -> "hold"
                    notes[0].swipe != null -> "swipe"
                    else -> "tap"
                }
                assertEquals(where, expected, decision.note)
            }
        }
    }

    @Test fun `every decision names its layer, strength and the limit it missed`() {
        val layers = setOf("onset", "percussion", "bass", "melody", "support")
        var dropped = 0
        for (analysis in analyses) for (level in Difficulty.entries) {
            val trace = GeneratorTrace()
            ChartGenerator.generate(analysis, level, trace = trace)
            for (decision in trace.decisions) {
                assertTrue(decision.layer in layers)
                assertTrue(decision.strength.isFinite())
                when (decision.rule) {
                    GeneratorTrace.Rule.OFF_GRID_WEAK, GeneratorTrace.Rule.WEAK_IN_BUSY_PHRASE ->
                        assertTrue(requireNotNull(decision.value) < requireNotNull(decision.threshold))
                    GeneratorTrace.Rule.NOT_IN_POOL, GeneratorTrace.Rule.SPACING, GeneratorTrace.Rule.EFFORT_LIMIT,
                    GeneratorTrace.Rule.ARRANGEMENT, GeneratorTrace.Rule.MOTIF, GeneratorTrace.Rule.REST_ENTRY,
                    GeneratorTrace.Rule.KEPT -> assertNotNull(decision.salience)
                    GeneratorTrace.Rule.OUTSIDE_SONG -> Unit
                }
                if (decision.rule != GeneratorTrace.Rule.KEPT) dropped++
            }
        }
        assertTrue("The random songs should exercise the dropping rules", dropped > 0)
    }

    @Test fun `easier levels drop more of the same attacks`() {
        for (analysis in analyses.take(10)) {
            val kept = Difficulty.entries.map { level ->
                GeneratorTrace().also { ChartGenerator.generate(analysis, level, trace = it) }
                    .decisions.count { it.rule == GeneratorTrace.Rule.KEPT }
            }
            assertTrue("$kept", kept.first() <= kept.last())
        }
    }

    @Test fun `a trace is for one chart`() {
        val trace = GeneratorTrace()
        ChartGenerator.generate(analyses.first(), Difficulty.HARD, trace = trace)
        assertFalse(trace.isEmpty)
        try { ChartGenerator.generate(analyses.first(), Difficulty.HARD, trace = trace); fail("Reused a trace") }
        catch (expected: IllegalArgumentException) {}
    }
}
