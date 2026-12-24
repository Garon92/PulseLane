package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.ceil

/** Task 7.2: a target density for every stage of every level, a cap only where the music offers more notes. */
class DensityTargetsTest {
    private fun model(level: Difficulty) = (0 until 5).map { DensityTargets.model(level, it, 5) }
    private fun targets(level: Difficulty, stages: Int = 5) = (0 until stages).map { DensityTargets.of(level, it, stages) }

    @Test fun `the model game's stages on the scale of the old phrase ceilings`() {
        assertEquals(listOf(1.0, 1.6, 2.8, 2.6, 3.4), model(Difficulty.EASY))
        assertEquals(listOf(1.9, 2.8, 3.2, 3.6, 4.1), model(Difficulty.NORMAL))
        assertEquals(4.04, DensityTargets.mean(Difficulty.HARD), 1e-9)
        for ((hard, extreme) in model(Difficulty.HARD).zip(model(Difficulty.EXTREME))) assertEquals(hard * 1.28, extreme, 1e-9)
        // The shape of the model's Extreme: 4.3, 5.4, 5.6, 5.7 and 5.6 notes per second scaled together.
        assertEquals(5.4 / 4.3, model(Difficulty.HARD)[1] / model(Difficulty.HARD)[0], 1e-9)
        assertEquals(listOf(2.28, 3.12), listOf(Difficulty.EASY, Difficulty.NORMAL).map { DensityTargets.mean(it) }.map { Math.round(it * 100) / 100.0 })
    }

    @Test fun `targets start gentler, open with the stage and never pass the mean`() {
        for (level in Difficulty.entries) {
            val mean = DensityTargets.mean(level)
            val row = targets(level)
            assertEquals(level.name, row.sorted(), row)
            assertTrue(level.name, row.all { it <= mean + 1e-9 })
            assertTrue("$level starts gentler than its mean", row.first() < mean - .1)
            assertEquals(mean, row.last(), 1e-9)
            // The first stage opens toward the mean as far as the stage lets the music drive (0.8).
            val first = DensityTargets.model(level, 0, 5)
            assertEquals(first + (mean - first) * ChartGenerator.STAGE_CAP, row.first(), 1e-9)
        }
        assertEquals(2.024, DensityTargets.of(Difficulty.EASY, 0, 5), 1e-9)
        for (stage in 0..4) {
            val row = Difficulty.entries.map { DensityTargets.of(it, stage, 5) }
            assertEquals("stage $stage", row.sorted(), row)
            assertEquals(4, row.distinct().size)
        }
    }

    @Test fun `a song with fewer stages takes the model's stages at the same place`() {
        for (level in Difficulty.entries) {
            val five = targets(level)
            assertEquals(listOf(five[0], five[2], five[4]), targets(level, 3))
            assertEquals(listOf(five[4]), targets(level, 1))
        }
    }

    @Test fun `long songs get a little less and short ones a little more`() {
        assertEquals(1.0, DensityTargets.endurance(210.0), 1e-12)
        assertEquals(.92, DensityTargets.endurance(900.0), 1e-12)
        assertEquals(1.04, DensityTargets.endurance(30.0), 1e-12)
        assertTrue(DensityTargets.forSong(Difficulty.HARD, 2, 5, 300.0) < DensityTargets.of(Difficulty.HARD, 2, 5))
    }

    /** A 96 s song with stages of about 19 s: strong attacks every half beat at 120 BPM, or only every [every] of them. */
    private fun song(every: Int) = AudioAnalysis(96.0, "7e".repeat(32), 11025, 120.0,
        (0 until 380 step every).map { Onset(.5 + it * .25, if (it % 4 == 0) .9 else .8) }, emptyList(),
        beats = (0 until 192).map { Beat(it * .5, 1.0) })

    @Test fun `every phrase stays under the target of its stage`() {
        for (level in Difficulty.entries) {
            val chart = ChartGenerator.generate(song(1), level)
            for ((phrase, notes) in chart.notes.groupBy { (it.timeSeconds / 8).toInt() }) {
                val stage = notes.minBy { it.timeSeconds }.stage
                val span = minOf(8.0, chart.durationSeconds - phrase * 8)
                val cap = ceil(span * DensityTargets.forSong(level, stage, chart.stages.size, 96.0)).toInt()
                assertTrue("$level phrase $phrase: ${notes.size} > $cap", notes.size <= cap)
            }
        }
    }

    @Test fun `music sparser than the target keeps every note`() {
        // One attack every 1.5 s is under every target, so every level plays all of them: a sparse song stays sparse.
        val sparse = song(6)
        for (level in Difficulty.entries) {
            val times = ChartGenerator.generate(sparse, level).notes.map { it.timeSeconds }.distinct()
            assertEquals(level.name, sparse.onsets.map { it.timeSeconds }, times)
        }
    }
}
