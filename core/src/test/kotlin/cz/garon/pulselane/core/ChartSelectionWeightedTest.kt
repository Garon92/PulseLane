package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Direct, hand-labelled fixtures. Profile-specific checks follow the v19 tier shift:
 * old Normal is Easy, old Hard is Normal, and old Extreme is Hard. */
class ChartSelectionWeightedTest {
    @Test fun `two near equal surrounding accents outweigh one slightly stronger middle attack`() {
        // New development example declared after visual review of one song.
        // Not an independent holdout. Normal admits all three fixed fp1 candidates;
        // endpoints are 300 ms apart and their .90 + .95 exceeds the middle .98.
        val input = fixture(Onset(1.0, .9), Onset(1.15, .98), Onset(1.3, .95))
        assertTimes(Difficulty.EASY, input, 1.0, 1.3)
    }

    @Test fun `strong later attack wins a direct conflict on three difficulties`() {
        val input = fixture(Onset(1.0, .02), Onset(1.15, 1.0))
        for (level in listOf(Difficulty.EASY, Difficulty.NORMAL)) {
            assertTimes(level, input, 1.15)
        }
        assertTimes(Difficulty.HARD, input, 1.0, 1.15)
    }

    @Test fun `additional weak normal candidate does not evict the shared easy accent`() {
        // The weaker attack is in the lower half of the phrase's salience (task 7.1): Easy admits only index 1;
        // normal admits both, but their 150 ms separation cannot fit its 230 ms gap.
        val input = fixture(Onset(1.0, .02), Onset(1.15, 1.0), fingerprint = "2".repeat(64))
        assertTimes(Difficulty.EASY, input, 1.15)
        assertTimes(Difficulty.EASY, input, 1.15)
        assertTimes(Difficulty.NORMAL, input, 1.15)
        assertTimes(Difficulty.HARD, input, 1.0, 1.15)
    }

    @Test fun `strength reversal changes the conflict winner without moving note times`() {
        assertTimes(Difficulty.EASY, fixture(Onset(1.0, .02), Onset(1.15, 1.0)), 1.15)
        assertTimes(Difficulty.EASY, fixture(Onset(1.0, 1.0), Onset(1.15, .02)), 1.0)
    }

    @Test fun `equal strength uses earlier time and keeps the uniform greedy rhythm`() {
        assertTimes(Difficulty.EASY, fixture(Onset(1.0, .5), Onset(1.15, .5)), 1.0)
        val regular = fixture(*(0 until 12).map { Onset(.5 + it * .125, .8) }.toTypedArray())
        // Hard admits every candidate in the single stage; 125 ms is too short,
        // whereas every second onset is 250 ms away and legal.
        assertTimes(Difficulty.NORMAL, regular, .5, .75, 1.0, 1.25, 1.5, 1.75)
    }

    @Test fun `a connected conflict chain can retain its two legal endpoints`() {
        // Without a trusted beat the pool takes the strongest of the phrase (task 7.1): Easy's leaves the weakest middle
        // attack out, Normal's holds all three, so there the weighted selection decides and keeps both endpoints.
        val input = fixture(Onset(1.0, .2), Onset(1.15, .1), Onset(1.3, 1.0))
        assertTimes(Difficulty.EASY, input, 1.0, 1.3)
        val easy = GeneratorTrace().also { ChartGenerator.generate(input, Difficulty.EASY, 0, it) }
        assertEquals(listOf(GeneratorTrace.Rule.KEPT, GeneratorTrace.Rule.NOT_IN_POOL, GeneratorTrace.Rule.KEPT),
            easy.decisions.map { it.rule })
        assertTimes(Difficulty.NORMAL, input, 1.0, 1.3)
        val normal = GeneratorTrace().also { ChartGenerator.generate(input, Difficulty.NORMAL, 0, it) }
        assertEquals(listOf(GeneratorTrace.Rule.KEPT, GeneratorTrace.Rule.SPACING, GeneratorTrace.Rule.KEPT),
            normal.decisions.map { it.rule })
    }

    @Test fun `the declared middle accent can replace two weak surrounding attacks`() {
        val input = fixture(Onset(1.0, .2), Onset(1.15, 1.0), Onset(1.3, .2))
        assertTimes(Difficulty.EASY, input, 1.15)
    }

    @Test fun `an isolated quiet phrase keeps its own relatively stronger attack`() {
        val input = fixture(Onset(1.0, .1), Onset(1.15, 1.0), Onset(3.0, .001), Onset(3.15, .01))
        assertTimes(Difficulty.EASY, input, 1.15, 3.15)
        // No global top-K or absolute priority threshold; positive rescaling keeps
        // the manually declared relative ordering of both independent pairs.
        assertTimes(Difficulty.EASY, input.copy(onsets = input.onsets.map { it.copy(strength = it.strength * .001) }),
            1.15, 3.15)
    }

    @Test fun `coverage and the accent rule keep the clearly stronger attack`() {
        // The coverage skeleton (v5) and, since the v19 tiers, Easy's accent rule keep the clearly stronger
        // attack whatever the pool says.
        val input = fixture(Onset(1.0, .02), Onset(1.15, 1.0), fingerprint = "0".repeat(64))
        assertTimes(Difficulty.EASY, input, 1.15)
        assertTimes(Difficulty.EASY, input, 1.15)
    }

    @Test fun `phase boundary uses the later event gap regardless of priority order`() {
        // Duration 20 => five stages. The detected onset exactly at 4.0 fixes the
        // first boundary there. Extreme stage0 gap=.150, stage1 gap=.1425 seconds.
        // Separation .145 is legal under the existing later-event rule.
        for ((left, right) in listOf(.2 to .1, .1 to .2)) {
            val input = fixture(Onset(3.855, left), Onset(4.0, right), duration = 20.0)
            val chart = assertTimes(Difficulty.HARD, input, 3.855, 4.0)
            assertEquals(listOf(0.0, 4.0, 8.0, 12.0, 16.0), chart.stages.map { it.startSeconds })
            assertEquals(listOf(0, 1), chart.notes.map { it.stage })
        }
    }

    @Test fun `phase boundary still rejects a truly incompatible neighbor on either side`() {
        // Task 5.4: the gap follows the drive (the music's intensity capped by the stage); the second stage caps it at
        // .7, so its gap is at least .12 * (1.25 - .25 * .7) = .129 s, and .125 stays below it. Check both the left-
        // and right-neighbor paths by swapping priorities, without changing time.
        assertTimes(Difficulty.HARD,
            fixture(Onset(3.875, .2), Onset(4.0, .1), duration = 20.0), 3.875)
        assertTimes(Difficulty.HARD,
            fixture(Onset(3.875, .1), Onset(4.0, .2), duration = 20.0), 4.0)
    }

    @Test fun `spacing is checked after millisecond canonicalization at the exact boundary`() {
        assertTimes(Difficulty.EASY, fixture(Onset(1.0, .5), Onset(1.230, .5)), 1.0, 1.23)
        assertTimes(Difficulty.EASY, fixture(Onset(1.0, .5), Onset(1.229, .5)), 1.0)
        assertTimes(Difficulty.EASY, fixture(Onset(1.0, .5), Onset(1.2296, .5)), 1.0, 1.23)
        assertTimes(Difficulty.EASY, fixture(Onset(1.0, .5), Onset(1.2294, .5)), 1.0)
    }

    @Test fun `same millisecond candidates form one group and draw one lane`() {
        val sameTime = fixture(Onset(1.0, .1), Onset(1.0004, .9))
        val stronger = assertTimes(Difficulty.EASY, sameTime, 1.0)
        val tied = assertTimes(Difficulty.EASY, sameTime.copy(onsets = listOf(Onset(1.0, .5), Onset(1.0004, .5))), 1.0)
        // Task 4.8: the lane is drawn from the attack's time slot, so whichever candidate wins draws the same lane.
        assertEquals(stronger.notes.single().lane, tied.notes.single().lane)
    }

    @Test fun `density filtering and priority sorting do not renumber choreography indices`() {
        val input = fixture(Onset(1.0, .02), Onset(1.15, 1.0), fingerprint = "2".repeat(64))
        val easy = assertTimes(Difficulty.EASY, input, 1.15)
        // Task 4.8: the lane is the draw of the attack's own time slot, so filtering the other attack away
        // cannot move it; the expected lane is that draw for 1.15 s with this fingerprint.
        assertEquals(1, easy.notes.single().lane)
    }

    @Test fun `nonfinite priority cannot outrank a valid accent`() {
        for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -.5)) {
            assertTimes(Difficulty.EASY, fixture(Onset(1.0, invalid), Onset(1.15, .1)), 1.15)
        }
    }

    @Test fun `same input is deterministic and generation leaves analysis and stages intact`() {
        val input = fixture(Onset(1.0, .1), Onset(1.15, 1.0), Onset(3.0, .001), Onset(3.15, .01))
        val before = input.copy(onsets = input.onsets.toList())
        for (difficulty in Difficulty.entries) {
            val first = ChartGenerator.generate(input, difficulty)
            val second = ChartGenerator.generate(input, difficulty)
            assertEquals(first.toCanonicalJson(), second.toCanonicalJson())
            assertEquals(ChartGenerator.ALGORITHM_VERSION, first.algorithmVersion)
            assertEquals(listOf(Stage(0, 0.0, 6.0)), first.stages)
            assertEquals(before, input)
            assertEquals("fixture-analysis-unchanged", input.analysisVersion)
        }
    }

    @Test fun `empty and out of range onsets cannot create notes`() {
        for (difficulty in Difficulty.entries) {
            assertTimes(difficulty, fixture())
            assertTimes(difficulty, fixture(Onset(-.1, 1.0), Onset(6.0, 1.0), Onset(Double.NaN, 1.0)))
        }
    }

    private fun fixture(vararg onsets: Onset, fingerprint: String = "1".repeat(64), duration: Double = 6.0) =
        AudioAnalysis(duration, fingerprint, 11025, null, onsets.toList(), emptyList(), "fixture-analysis-unchanged")

    private fun assertTimes(level: Difficulty, analysis: AudioAnalysis, vararg expected: Double): Chart {
        val chart = ChartGenerator.generate(analysis, level)
        assertEquals("$level selected groups", expected.toList(), chart.notes.map { it.timeSeconds }.distinct())
        assertEquals(chart.notes.sortedWith(compareBy<Note> { it.timeSeconds }.thenBy { it.lane }), chart.notes)
        for ((time, notes) in chart.notes.groupBy { it.timeSeconds }) {
            assertTrue(time >= 0.0 && time < chart.durationSeconds)
            assertTrue(notes.size <= 2)
            assertEquals(notes.size, notes.map { it.lane }.distinct().size)
            notes.forEach { note ->
                assertTrue(note.lane in 0..2)
                val stage = chart.stages[note.stage]
                assertTrue(time >= stage.startSeconds && time < stage.endSeconds)
            }
        }
        return chart
    }
}
