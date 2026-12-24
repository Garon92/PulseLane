package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class DifficultyShiftTest {
    private fun source() = AudioAnalysis(40.0, "a".repeat(64), 11025, 120.0,
        List(270) { Onset(.5 + it * .14, if (it % 4 == 0) .95 else .65, .9) },
        emptyList(), "fixture", energyDb = List(800) { -15 })

    // The frozen v18 patterns of the v19 tier shift were retired with mapper v20 (task 4.8): draws now come from
    // one seed for every level and the attack's time, and GoldenChartsTest freezes the v20 output instead.

    @Test fun `new extreme adds musical work without accelerating the old extreme track`() {
        for (variant in listOf(0, 3)) {
            val all = ChartGenerator.generateAll(source(), Difficulty.entries.associateWith { variant })
            val hard = all.getValue(Difficulty.HARD)
            val extreme = all.getValue(Difficulty.EXTREME)
            assertTrue("A clear continuous fast phrase must gain playable entries", extreme.notes.size > hard.notes.size * 1.10)
            assertEquals(hard.scrollPace, extreme.scrollPace)
            val previous = NoteTravel(Difficulty.EXTREME, hard.stages, hard.notes)
            for (step in -30..400) {
                val time = step / 10.0
                assertEquals(previous.distance(time), NoteTravel.forChart(hard).distance(time), 1e-10)
                assertEquals(previous.distance(time), NoteTravel.forChart(extreme).distance(time), 1e-10)
            }
            val known = source().onsets.map { kotlin.math.round(it.timeSeconds * 1000) / 1000 }.toSet()
            assertTrue(extreme.notes.all { it.timeSeconds in known })
            HoldGame.validateChart(extreme)
            assertEquals(extreme, ChartGenerator.generate(source(), Difficulty.EXTREME, variant))
        }
    }

    @Test fun `new extreme leaves a true rest empty`() {
        val input = source().copy(onsets = source().onsets.filter { it.timeSeconds < 12 || it.timeSeconds >= 25 },
            energyDb = List(800) { if (it in 240 until 500) -96 else -15 })
        for (level in Difficulty.entries) assertTrue(ChartGenerator.generate(input, level).notes.none { it.timeSeconds in 12.0..<25.0 })
    }
}
