package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Five hand-declared fixture families from PROPOSAL.md; no hash or selector oracle. */
class DensityCoverageTest {
    @Test fun `silence sparse phrases and the short quiet phrase limitation`() {
        assertSelection(emptyList())
        val sparse = candidates(listOf(1.0 to .8, 20.0 to .001), density = .5, gap = .5)
        assertSelection(sparse, 1.0, 20.0)
        // This is a declared limit, not a claim to protect every g-compatible onset:
        // 600 ms fits final g=.425, but not coverage G=.425/.4=1.0625.
        val shortQuiet = candidates(listOf(1.0 to 1.0, 1.6 to .2), density = .4, gap = .425)
        assertSelection(shortQuiet, 1.0)
    }

    @Test fun `five rejected attacks cannot disappear from a regular detected passage`() {
        val input = candidates((1..7).map { it.toDouble() to .5 }, density = .5, gap = .5,
            includedTimes = setOf(1.0, 7.0))
        assertSelection(input, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0)
    }

    @Test fun `strong rejected attack ties and unlocked skeleton winner`() {
        val strong = candidates(listOf(1.0 to .02, 1.15 to 1.0), density = .5, gap = .23,
            includedTimes = setOf(1.0))
        val winner = assertSelection(strong, 1.15)
        assertEquals("Rescued attack keeps its declared original index", 18, winner.single().index)
        val tied = candidates(listOf(1.0 to .5, 1.15 to .5), density = .5, gap = .23,
            includedTimes = setOf(1.0))
        assertEquals(11, assertSelection(tied, 1.0).single().index)
        // G=.46 admits only the .98 middle into the skeleton; H contributes both
        // endpoints. Final W(g=.23) must be free to prefer .90+.95 over that anchor.
        val unlocked = candidates(listOf(1.0 to .9, 1.15 to .98, 1.3 to .95), density = .5, gap = .23,
            includedTimes = setOf(1.0, 1.3))
        assertSelection(unlocked, 1.0, 1.3)
    }

    @Test fun `coverage at a phase boundary uses the later event gap`() {
        for ((left, right) in listOf(.2 to .1, .1 to .2)) {
            val stages = listOf(Stage(0, 0.0, 4.0), Stage(1, 4.0, 8.0))
            val input = listOf(
                ChartGenerator.Candidate(11, 3.1, left, stages[0], 0.0, .425, .4, false),
                ChartGenerator.Candidate(18, 4.0, right, stages[1], .25, .40375, .4625, false),
            )
            val selected = assertSelection(input, 3.1, 4.0)
            assertEquals(listOf(0, 1), selected.map { it.stage.index })
            assertEquals(stages, selected.map { it.stage })
            assertEquals(listOf(11, 18), selected.map { it.index })
        }
    }

    @Test fun `dense burst and a following quiet attack keep declared difficulty limits`() {
        val bursts = listOf(1.0 to .5, 1.06 to .5, 1.12 to .5, 1.18 to .5)
        val withQuiet = bursts + (1.70 to .2)
        // These are the existing first-of-five-stage values, not new tuned constants.
        val densities = listOf(.4, .63, .83, 1.0)
        val gaps = listOf(.425, .2875, .2, .15)
        for (level in Difficulty.entries) {
            val fullPool = level == Difficulty.EXTREME
            val burst = candidates(bursts, densities[level.ordinal], gaps[level.ordinal],
                if (fullPool) bursts.map { it.first }.toSet() else emptySet())
            val quiet = candidates(withQuiet, densities[level.ordinal], gaps[level.ordinal],
                if (fullPool) withQuiet.map { it.first }.toSet() else emptySet())
            when (level) {
                Difficulty.EASY -> {
                    assertSelection(burst, 1.0)
                    assertSelection(quiet, 1.0) // Deliberate limitation: the short quiet phrase is still shadowed.
                }
                Difficulty.NORMAL, Difficulty.HARD -> {
                    assertSelection(burst, 1.0)
                    assertSelection(quiet, 1.0, 1.70)
                }
                Difficulty.EXTREME -> {
                    assertSelection(burst, 1.0, 1.18)
                    assertSelection(quiet, 1.0, 1.18, 1.70)
                }
            }
        }
    }

    private fun candidates(
        events: List<Pair<Double, Double>>,
        density: Double,
        gap: Double,
        includedTimes: Set<Double> = emptySet(),
    ) = events.mapIndexed { index, (time, strength) ->
        // Nonconsecutive indices make accidental renumbering visible.
        ChartGenerator.Candidate(11 + index * 7, time, strength, Stage(0, 0.0, 30.0), 0.0,
            gap, density, time in includedTimes)
    }

    private fun assertSelection(input: List<ChartGenerator.Candidate>, vararg expected: Double): List<ChartGenerator.Candidate> {
        val before = input.toList()
        val selected = ChartGenerator.selectWithDensityCoverage(input)
        assertEquals("Hand-declared final times", expected.toList(), selected.map { it.time })
        assertEquals("Repeated policy invocation is deterministic", selected, ChartGenerator.selectWithDensityCoverage(input))
        assertEquals("Input descriptors and stage values are unchanged", before, input)
        assertEquals(selected.sortedWith(compareBy<ChartGenerator.Candidate> { it.time }.thenBy { it.index }), selected)
        assertEquals(selected.size, selected.map { it.index }.distinct().size)
        selected.forEach { candidate ->
            assertTrue("Output must be an original candidate with the same index/time/stage", candidate in input)
            assertTrue(candidate.time >= candidate.stage.startSeconds && candidate.time < candidate.stage.endSeconds)
            assertTrue(candidate.strength.isFinite() && candidate.strength > 0.0)
        }
        selected.zipWithNext().forEach { (left, right) ->
            assertTrue("Final spacing belongs to the later event", right.time - left.time >= right.gap - 1e-9)
        }
        return selected
    }
}
