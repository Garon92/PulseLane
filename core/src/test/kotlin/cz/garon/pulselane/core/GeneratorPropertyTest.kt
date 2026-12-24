package cz.garon.pulselane.core

import java.util.Random
import org.junit.Assert.*
import org.junit.Test

/**
 * Seeded property test (task 1.12): on many random but plausible analyses, the charts the app
 * would save (ChartGenerator.generateAll, as in SongRepository) keep every ChartInvariants rule.
 */
class GeneratorPropertyTest {
    @Test fun `charts of random plausible analyses keep every chart rule`() =
        everyRuleHolds { seed -> RandomAnalyses.make(Random(seed.toLong()), seed) }

    /** Mapper v27: syllables where nothing else sounds, in silent gaps and next to attacks break no rule either. */
    @Test fun `charts of random sung analyses keep every chart rule`() =
        everyRuleHolds { seed -> RandomAnalyses.sing(RandomAnalyses.make(Random(seed.toLong()), seed), Random(1000L + seed)) }

    private fun everyRuleHolds(song: (Int) -> AudioAnalysis) {
        val failures = mutableListOf<String>()
        for (seed in 1..SONGS) {
            val analysis = song(seed)
            val charts = try {
                ChartGenerator.generateAll(analysis)
            } catch (error: RuntimeException) {
                failures += "seed $seed: generator threw ${error.javaClass.simpleName}: ${error.message}"
                continue
            }
            for ((level, chart) in charts) {
                ChartInvariants.all(chart, analysis).firstOrNull()?.let { failures += "seed $seed $level: $it" }
            }
        }
        assertTrue("${failures.size} of $SONGS random songs broke a rule:\n${failures.take(20).joinToString("\n")}", failures.isEmpty())
    }

    private companion object {
        const val SONGS = 100
    }
}
