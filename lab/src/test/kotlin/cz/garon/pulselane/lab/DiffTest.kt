package cz.garon.pulselane.lab

import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.Swipe
import org.junit.Assert.*
import org.junit.Test

class DiffTest {
    @Test fun `identical charts share every time and lane`() {
        val chart = chart(Note(1.0, 0, 0), Note(1.0, 2, 0), Note(2.0, 1, 0, endTimeSeconds = 2.5))
        val same = ChartComparison.of(chart, chart.copy())
        assertTrue(same.identical)
        assertEquals(1.0, same.timeJaccard, 0.0)
        assertEquals(1.0, same.laneAgreement, 0.0)
        assertEquals(1, same.holdsA)
    }

    @Test fun `moved notes and changed lanes are counted exactly`() {
        val a = chart(Note(1.0, 0, 0), Note(1.0, 2, 0), Note(2.0, 1, 0), Note(3.0, 1, 0))
        // 1.0 chord kept with one lane changed, 2.0 moved by 10 ms, 3.0 kept, 4.0 added as an arrow.
        val b = chart(Note(1.0, 0, 0), Note(1.0, 1, 0), Note(2.01, 1, 0), Note(3.0, 1, 0), Note(4.0, 2, 0, swipe = Swipe.UP))
        val c = ChartComparison.of(a, b)
        assertFalse(c.identical)
        assertEquals(3, c.sharedTimes)
        assertEquals(2, c.sameLanes)
        assertEquals(3.0 / (4 + 5 - 3), c.timeJaccard, 1e-12)
        assertEquals(2.0 / 3, c.laneAgreement, 1e-12)
        assertEquals(0 to 1, c.swipesA to c.swipesB)
    }

    @Test fun `saved metrics tables are read back and compared`() {
        val folder = java.nio.file.Files.createTempDirectory("lab-diff")
        try {
            val rows = listOf(Metrics.Row("song-a", "easy", "notes", 100.0), Metrics.Row("song-a", "easy", "nps_mean", 1.5),
                Metrics.Row("song-a", "easy", "play_s", 66.0))
            val a = folder.resolve("a.tsv")
            java.nio.file.Files.write(a, listOf("# baseline", "song\tlevel\tmetric\tvalue") + rows.map { "${it.song}\t${it.level}\t${it.metric}\t${it.value}" })
            assertEquals(rows, Metrics.readTsv(a))
            val b = folder.resolve("b.tsv")
            java.nio.file.Files.writeString(b, java.nio.file.Files.readString(a))
            assertEquals(0, Diff.run(Options(listOf(a.toString(), b.toString()))))
            java.nio.file.Files.writeString(b, java.nio.file.Files.readString(a).replace("\t100.0", "\t101.0"))
            assertEquals(1, Diff.run(Options(listOf(a.toString(), b.toString()))))
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    @Test fun `empty charts compare as identical in time`() {
        val empty = chart()
        assertEquals(1.0, ChartComparison.of(empty, empty).timeJaccard, 0.0)
    }

    private fun chart(vararg notes: Note) = Chart(5.0, Difficulty.NORMAL, "0".repeat(64), "fixture", 0, null,
        listOf(Stage(0, 0.0, 5.0)), notes.toList())
}
