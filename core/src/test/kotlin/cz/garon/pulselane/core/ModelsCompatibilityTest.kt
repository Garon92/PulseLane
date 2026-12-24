package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class ModelsCompatibilityTest {
    @Test fun `legacy tap canonical bytes and score record identity are frozen`() {
        val chart = chart(Note(2.0, 0, 0), Note(3.0, 1, 0))
        val golden = """{"algorithmVersion":"legacy-fixture","fingerprint":"0000000000000000000000000000000000000000000000000000000000000000","difficulty":"NORMAL","variant":0,"durationSeconds":12.0,"estimatedBpm":null,"stages":[{"index":0,"startSeconds":0.0,"endSeconds":12.0}],"notes":[{"timeSeconds":2.0,"lane":0,"stage":0},{"timeSeconds":3.0,"lane":1,"stage":0}]}"""
        assertArrayEquals(golden.toByteArray(Charsets.UTF_8), chart.toCanonicalJson().toByteArray(Charsets.UTF_8))
        assertEquals("tap-score-v1", HoldGame.scoringVersionFor(chart))
        assertEquals("75e531cce8cd631ede606246d3651fcbe73e3ed724df5b34d9413d1699e5d125", key(chart))
        assertNull(chart.notes[0].endTimeSeconds)
    }

    @Test fun `only hold note appends its end and uses a separate scoring identity`() {
        val taps = chart(Note(2.0, 0, 0), Note(3.0, 1, 0))
        val hold = taps.copy(notes = listOf(Note(2.0, 0, 0, 4.0), Note(3.0, 1, 0)))
        assertEquals(taps.toCanonicalJson().replace("{\"timeSeconds\":2.0,\"lane\":0,\"stage\":0}",
            "{\"timeSeconds\":2.0,\"lane\":0,\"stage\":0,\"endTimeSeconds\":4.0}"), hold.toCanonicalJson())
        assertEquals("tap-hold-auto-score-v2", HoldGame.scoringVersionFor(hold))
        assertNotEquals(key(taps), key(hold))
        assertEquals(taps.toCanonicalJson(), hold.copy(notes = hold.notes.map { it.copy(endTimeSeconds = null) }).toCanonicalJson())
    }

    @Test fun `legacy session explicitly refuses holds instead of silently dropping their tail`() {
        val hold = chart(Note(2.0, 0, 0, 4.0))
        try { TapGame(hold); fail("Legacy TapGame must not accept a hold") }
        catch (error: IllegalArgumentException) { assertTrue(error.message!!.contains("hold")) }
    }

    private fun chart(vararg notes: Note) = Chart(12.0, Difficulty.NORMAL, "00".repeat(32), "legacy-fixture", 0,
        null, listOf(Stage(0, 0.0, 12.0)), notes.toList())
    // Exactly the existing ScoreStore key formula, with the proposed per-chart scoring version.
    private fun key(chart: Chart): String = MessageDigest.getInstance("SHA-256")
        .digest((HoldGame.scoringVersionFor(chart) + "\n" + chart.toCanonicalJson()).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
