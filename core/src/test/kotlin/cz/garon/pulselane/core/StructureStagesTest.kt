package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Hand-declared structure examples. Runs unchanged against v5 and the isolated candidate. */
class StructureStagesTest {
    @Test fun `unequal phrase lengths use the four declared existing changes`() {
        assertStages(fixture(128.0, 16.0 to 1.0, 48.0 to 1.0, 64.0 to 1.0, 96.0 to 1.0),
            16.0, 48.0, 64.0, 96.0)
    }

    @Test fun `fallback and weak evidence preserve silence and short duration behavior`() {
        assertStages(fixture(100.0), 20.0, 40.0, 60.0, 80.0)
        assertStages(fixture(0.0))
        assertStages(fixture(3.0))
        assertStages(fixture(100.0, 12.0 to .2), 20.0, 40.0, 60.0, 80.0)
        assertStages(fixture(100.0, 10.0 to .5), 20.0, 40.0, 60.0, 80.0)
        // Unlike12/.2,14/.2 lies inside the original [13,27] window. Its score is
        // -.1, but v5 still selected14. The explicit nominal alternative now wins.
        assertStages(fixture(100.0, 14.0 to .2), 20.0, 40.0, 60.0, 80.0)
    }

    @Test fun `closer substantial changes outweigh one remote strongest candidate`() {
        assertStages(fixture(100.0, 6.0 to 1.0, 20.0 to .8, 40.0 to .8, 60.0 to .8, 80.0 to .8),
            20.0, 40.0, 60.0, 80.0)
    }

    @Test fun `joint feasibility after snapping chooses fallback instead of inventing a clamp time`() {
        val input = fixture(100.0, 27.0 to 1.0, 33.0 to 1.0, 60.0 to 1.0, 80.0 to 1.0)
            .copy(onsets = listOf(27.24, 32.76, 60.0, 80.0).map { Onset(it, 1.0) })
        //27.24→32.76 is5.52s, below the6s minimum. Equal-score alternatives each
        //use one fallback; [20,32.76] is earlier than [27.24,40]. No fabricated33.24.
        assertStages(input, 20.0, 32.76, 60.0, 80.0)
    }

    @Test fun `equal score chooses earlier boundaries independently of candidate ordering`() {
        val input = fixture(100.0, 18.0 to .5, 22.0 to .5, 40.0 to 1.0, 60.0 to 1.0, 80.0 to 1.0)
        assertStages(input, 18.0, 40.0, 60.0, 80.0)
        assertStages(input.copy(boundaryCandidates = input.boundaryCandidates.reversed()), 18.0, 40.0, 60.0, 80.0)
        assertStages(input.copy(boundaryCandidates = input.boundaryCandidates + BoundaryCandidate(18.0, .5)),
            18.0, 40.0, 60.0, 80.0)
    }

    private fun fixture(duration: Double, vararg boundaries: Pair<Double, Double>) = AudioAnalysis(
        duration, "1".repeat(64), 11025, null, emptyList(),
        boundaries.map { BoundaryCandidate(it.first, it.second) }, "fixture-analysis-unchanged",
    )

    private fun assertStages(input: AudioAnalysis, vararg expectedInternal: Double) {
        val original = input.copy(onsets = input.onsets.toList(), boundaryCandidates = input.boundaryCandidates.toList())
        val boundaries = if (input.durationSeconds == 0.0) emptyList() else listOf(0.0) + expectedInternal.toList() + input.durationSeconds
        val expected = boundaries.zipWithNext().mapIndexed { index, (start, end) -> Stage(index, start, end) }
        for (level in Difficulty.entries) {
            val chart = ChartGenerator.generate(input, level)
            // Timing is checked before any metadata; old failures cannot be only version labels.
            assertEquals("$level hand-declared stage boundaries", expected, chart.stages)
            assertEquals(chart.toCanonicalJson(), ChartGenerator.generate(input, level).toCanonicalJson())
            assertEquals(original, input)
            assertEquals("fixture-analysis-unchanged", input.analysisVersion)
            chart.stages.forEach {
                assertTrue(it.endSeconds > it.startSeconds)
                if (expected.size > 1) assertTrue(it.endSeconds - it.startSeconds >= input.durationSeconds / expected.size * .30 - 1e-9)
            }
            if (input.onsets.isEmpty()) assertTrue("No note can be invented in silence", chart.notes.isEmpty())
            val sourceTimes = input.onsets.map { kotlin.math.round(it.timeSeconds * 1000) / 1000 }.toSet()
            chart.notes.forEach { note ->
                assertTrue(note.timeSeconds in sourceTimes)
                assertTrue(note.lane in 0..2)
                assertTrue(note.timeSeconds >= chart.stages[note.stage].startSeconds && note.timeSeconds < chart.stages[note.stage].endSeconds)
            }
            chart.notes.groupBy { it.timeSeconds }.values.forEach { group ->
                assertTrue(group.size <= 2)
                assertEquals(group.size, group.map { it.lane }.distinct().size)
            }
        }
    }
}
