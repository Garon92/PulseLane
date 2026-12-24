package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class SpotLogTest {
    private val fingerprint = "ab".repeat(32)
    private val chart = Chart(90.0, Difficulty.EXTREME, fingerprint, "expressive-tiers-v19", 0, null,
        listOf(Stage(0, 0.0, 90.0)), listOf(Note(1.0, 0, 0)))
    private fun spot(i: Long, judgement: Judgement? = Judgement.MISS) = SpotLog.report(1_763_700_000_000 + i, chart, 12.3456, judgement)

    @Test fun `a spot keeps the map identity and song time, never a name`() {
        val made = spot(1)
        assertEquals(SpotReport(1_763_700_000_001, fingerprint, Difficulty.EXTREME, "expressive-tiers-v19", 12_346, Judgement.MISS), made)
        val rows = listOf(made, spot(2, null))
        assertEquals(rows, SpotLog.read(SpotLog.write(rows)))
        assertEquals(0, SpotLog.report(1, chart, -3.0, null).songMs)
    }

    @Test fun `the log keeps the newest spots and survives damage`() {
        var text: String? = null
        for (i in 1..105L) text = SpotLog.append(text, spot(i))
        val rows = SpotLog.read(requireNotNull(text))
        assertEquals(SpotLog.CAPACITY, rows.size)
        assertEquals(1_763_700_000_006, rows.first().playedAt)
        val damaged = SpotLog.write(listOf(spot(1), spot(2))).replaceFirst("\"MISS\"", "\"SOMEWHAT\"")
        assertEquals(listOf(1_763_700_000_002), SpotLog.read(damaged).map { it.playedAt })
        assertEquals(1, SpotLog.read(SpotLog.append("not json", spot(3))).size)
    }

    @Test fun `only a fingerprint and short codes can be stored`() {
        for (build in listOf<() -> SpotReport>(
            { SpotReport(1, "/sdcard/Music/song.mp3", Difficulty.HARD, "expressive-tiers-v19", 0, null) },
            { SpotReport(1, fingerprint, Difficulty.HARD, "My favourite song", 0, null) },
            { SpotReport(1, fingerprint, Difficulty.HARD, "expressive-tiers-v19", -5, null) },
        )) {
            try { build(); fail("Expected the spot to be refused") } catch (_: IllegalArgumentException) { /* expected */ }
        }
    }
}
