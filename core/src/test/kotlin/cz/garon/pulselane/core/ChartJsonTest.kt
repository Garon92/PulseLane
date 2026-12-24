package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class ChartJsonTest {
    @Test fun `generated charts read back to equal charts`() {
        val analysis = AudioAnalysis(30.0, "c".repeat(64), 11025, 120.0,
            (1 until 58).map { Onset(it * .5, if (it % 4 == 0) 1.0 else .55) }, emptyList(),
            tempo = TempoEstimate(120.0, 0.0, 2, .9, false, emptyList()), energyDb = List(600) { -20 })
        for (difficulty in Difficulty.values()) {
            val chart = ChartGenerator.generate(analysis, difficulty)
            assertEquals(chart, ChartJson.read(chart.toCanonicalJson()))
        }
    }

    @Test fun `optional window pace hold and arrow fields survive`() {
        val chart = fixture()
        val text = chart.toCanonicalJson()
        assertTrue(text.contains("\"playStart\"") && text.contains("\"scrollPace\"") &&
            text.contains("\"endTimeSeconds\"") && text.contains("\"swipe\":\"UP\""))
        assertEquals(chart, ChartJson.read(text))
        val plain = fixture().copy(window = null, scrollPace = null, estimatedBpm = null)
        assertEquals(plain, ChartJson.read(plain.toCanonicalJson()))
    }

    @Test fun `non canonical or unknown content is refused`() {
        val text = fixture().toCanonicalJson()
        val broken = listOf(
            text.replace("{\"algorithmVersion\"", "{ \"algorithmVersion\""),
            text.replace("\"variant\":0", "\"variant\":0,\"extra\":1"),
            text.replace("\"lane\":0", "\"lane\":0.0"),
            text.replace("\"swipe\":\"UP\"", "\"swipe\":\"SIDEWAYS\""),
            text.replace("\"difficulty\":\"HARD\"", "\"difficulty\":\"hard\""),
            text.replace(",\"playEnd\":9.5", ""),
            text.replace("\"durationSeconds\":10.0", "\"durationSeconds\":1E1"),
            text.dropLast(1),
        )
        for (candidate in broken) {
            assertNotEquals(text, candidate)
            try { ChartJson.read(candidate); fail("Accepted: $candidate") } catch (expected: IllegalArgumentException) {}
        }
    }

    private fun fixture() = Chart(10.0, Difficulty.HARD, "d".repeat(64), "fixture-v1", 0, 128.5,
        listOf(Stage(0, 0.0, 5.0), Stage(1, 5.0, 10.0)),
        listOf(Note(1.0, 0, 0), Note(1.0, 2, 0, endTimeSeconds = 1.75), Note(6.25, 1, 1, swipe = Swipe.UP)),
        window = SongWindow(0.5, 9.5), scrollPace = 1.0302400000000005)
}
