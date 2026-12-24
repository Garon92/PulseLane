package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AudioAnalysis
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Onset
import cz.garon.pulselane.core.Stage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChecksTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `crowded start counts only notes without two layer support`() {
        val times = listOf(.2, .7, 1.2, 1.7, 2.2, 2.7, 3.2)
        val chart = chart(Difficulty.EXTREME, 60.0, times)
        // Three notes have both a primary onset and a bass event; four have a primary onset only.
        val supported = analysis(60.0, onsets = times, bass = times.take(3).map { it + .01 })
        val first = Checks.crowdedStart(chart, supported).first()
        assertTrue(first.detail, first.passed)
        assertTrue(first.detail.contains("4 without"))
        val crowded = Checks.crowdedStart(chart, analysis(60.0, onsets = times)).first()
        assertFalse(crowded.passed)
    }

    @Test fun `calm edges refuse filler only starts and a busy ending`() {
        val chart = chart(Difficulty.EASY, 60.0, listOf(5.0, 12.0) + List(6) { 45.0 + it })
        val analysis = analysis(60.0, onsets = listOf(12.0) + List(6) { 45.0 + it }, melody = listOf(5.0))
        val (start, end) = Checks.calmEdges(Difficulty.EASY, chart, analysis)
        assertFalse(start.passed)
        assertTrue(start.detail.contains("5.00"))
        assertFalse(end.passed)
        val calm = Checks.calmEdges(Difficulty.EASY, chart(Difficulty.EASY, 60.0, listOf(12.0, 45.0)), analysis)
        assertTrue(calm.all { it.passed })
    }

    @Test fun `the reported songs come from a local file and are optional`() {
        assertTrue(Checks.songs(folder.root.toPath().resolve("missing.properties")).isEmpty)
        val file = folder.newFile("checks.properties").apply { writeText("crowded-start=one\ncalm-edges=two\n") }
        val songs = Checks.songs(file.toPath())
        assertEquals(listOf("one", "two"), listOf(songs.getProperty("crowded-start"), songs.getProperty("calm-edges")))
        val skipped = Checks.check(folder.newFolder("run").toPath(), songs)
        assertTrue(skipped.toString(), skipped.isNotEmpty() && skipped.all { it.skipped })
    }

    @Test fun `notes over a silent stretch are below the floor`() {
        val energy = List(1200) { if (it in 200..260) -90 else -20 }
        val analysis = analysis(60.0, onsets = listOf(1.0, 12.0), energy = energy, floor = -60)
        assertEquals(listOf(12.0), Checks.belowFloor(chart(Difficulty.HARD, 60.0, listOf(1.0, 12.0)), analysis))
    }

    private fun chart(level: Difficulty, seconds: Double, times: List<Double>) = Chart(seconds, level, "0".repeat(64), "fixture", 0, null,
        listOf(Stage(0, 0.0, seconds)), times.map { Note(it, 0, 0) })

    private fun analysis(seconds: Double, onsets: List<Double>, bass: List<Double> = emptyList(), melody: List<Double> = emptyList(),
                         energy: List<Int> = List((seconds * 20).toInt()) { -20 }, floor: Int = -60) =
        AudioAnalysis(seconds, "0".repeat(64), 11025, null, onsets.map { Onset(it, .5) }, emptyList(), energyDb = energy,
            bass = bass.map { Onset(it, .5) }, melody = melody.map { Onset(it, .5) }, playableFloorDb = floor)
}
