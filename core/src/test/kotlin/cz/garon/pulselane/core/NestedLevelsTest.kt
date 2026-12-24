package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

/** Task 7.1: every note time of a lighter level is in the heavier one, and a single level is the same as in the set. */
class NestedLevelsTest {
    // A minute of attacks every eighth of a second with strengths that vary like accents, bars of two seconds.
    private val analysis = AudioAnalysis(64.0, "3c".repeat(32), 11025, 120.0,
        (0 until 480).map { k -> Onset(1.0 + k * .125, listOf(.9, .3, .5, .25, .7, .3, .45, .2)[k % 8] + .002 * (k % 7)) }, emptyList(),
        beats = (0 until 128).map { Beat(1.0 + it * .5, 1.0) }, bars = (0 until 32).map { Bar(1.0 + it * 2.0, .5) })

    @Test fun `every note time of a lighter level is in the heavier one`() {
        val charts = ChartGenerator.generateAll(analysis)
        for ((light, heavy) in Difficulty.entries.zipWithNext()) {
            val heavyTimes = charts.getValue(heavy).notes.map { it.timeSeconds }.distinct().sorted()
            val lightTimes = charts.getValue(light).notes.map { it.timeSeconds }.distinct()
            assertTrue("$light has notes", lightTimes.isNotEmpty())
            val missing = lightTimes.filter { t -> heavyTimes.none { abs(it - t) <= .020 } }
            assertEquals("$light inside $heavy", emptyList<Double>(), missing)
            assertTrue("$heavy plays more than $light", heavyTimes.size > lightTimes.size)
        }
    }

    /** Mapper v27: only the heavier levels play hats; with one just before every other syllable they still keep the syllable's note. */
    @Test fun `a syllable the lighter level plays is in the heavier one beside a hat`() {
        val sung = analysis.copy(onsets = (0 until 60).map { Onset(1.0 + it, .9) }, percussion = (0 until 60).map { Onset(1.5 + it, .5) },
            singing = listOf(SungStretch(1.0, 62.0)), syllables = (0 until 60).flatMap { listOf(Onset(1.0 + it, .9), Onset(1.56 + it, .9)) })
        val times = ChartGenerator.generateAll(sung).mapValues { (_, chart) -> chart.notes.map { it.timeSeconds }.distinct().sorted() }
        assertTrue("Easy plays the syllables between the beats", times.getValue(Difficulty.EASY).count { abs(it % 1 - .56) <= .020 } > 20)
        for ((light, heavy) in Difficulty.entries.zipWithNext())
            assertEquals("$light inside $heavy", emptyList<Double>(), times.getValue(light).filter { t -> times.getValue(heavy).none { abs(it - t) <= .020 } })
    }

    @Test fun `one level alone is the same as in the whole set`() {
        val all = ChartGenerator.generateAll(analysis)
        for (level in Difficulty.entries) assertEquals(level.name, all.getValue(level), ChartGenerator.generate(analysis, level))
        // With a variant the levels below are built with that variant too.
        val variant = ChartGenerator.generateAll(analysis, Difficulty.entries.associateWith { 1 })
        assertEquals(variant.getValue(Difficulty.HARD), ChartGenerator.generate(analysis, Difficulty.HARD, variant = 1))
    }
}
