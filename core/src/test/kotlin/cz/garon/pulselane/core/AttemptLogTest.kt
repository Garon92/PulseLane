package cz.garon.pulselane.core

import cz.garon.pulselane.core.AttemptRecord.Outcome
import org.junit.Assert.*
import org.junit.Test

class AttemptLogTest {
    private val base = 1_763_700_000_000L
    private fun record(i: Long, outcome: Outcome = Outcome.COMPLETED, code: String? = null) =
        AttemptRecord(base + i, outcome, code, "PCM_16BIT", 48_000, 2, 3_840, 1, 0, 1_920, 12)

    @Test fun `records survive writing and reading`() {
        val rows = listOf(record(1), record(2, Outcome.INTERRUPTED, "P2"),
            AttemptRecord(base + 3, Outcome.LEFT, null, null, null, null, null, null, null))
        assertEquals(rows, AttemptLog.read(AttemptLog.write(rows)))
    }

    @Test fun `the ring keeps the newest thirty in order`() {
        var text: String? = null
        for (i in 1..35L) text = AttemptLog.append(text, record(i))
        val rows = AttemptLog.read(requireNotNull(text))
        assertEquals(AttemptLog.CAPACITY, rows.size)
        assertEquals((6..35L).map { base + it }, rows.map { it.playedAt })
    }

    @Test fun `a damaged row or file never loses the next attempt`() {
        val text = AttemptLog.write(listOf(record(1), record(2)))
        assertEquals(listOf(base + 2), AttemptLog.read(text.replaceFirst("\"COMPLETED\"", "\"SOMETHING\"")).map { it.playedAt })
        for (foreign in listOf("not json", "{\"schemaVersion\":2,\"attempts\":[]}", ""))
            assertEquals(listOf(base + 3), AttemptLog.read(AttemptLog.append(foreign, record(3))).map { it.playedAt })
    }

    @Test fun `only short codes and numbers can be stored`() {
        for (build in listOf<() -> AttemptRecord>(
            { AttemptRecord(1, Outcome.INTERRUPTED, "/sdcard/Music/song.mp3", null, null, null, null, null, null) },
            { AttemptRecord(1, Outcome.COMPLETED, null, "My favourite song", null, null, null, null, null) },
            { AttemptRecord(1, Outcome.COMPLETED, "P2", null, null, null, null, null, null) },
            { AttemptRecord(1, Outcome.INTERRUPTED, null, null, null, null, null, null, null) },
            { AttemptRecord(1, Outcome.COMPLETED, null, null, 0, null, null, null, null) },
            { AttemptRecord(1, Outcome.COMPLETED, null, null, null, null, null, null, null, -1, null) },
        )) {
            try { build(); fail("Expected the record to be refused") } catch (_: IllegalArgumentException) { /* expected */ }
        }
    }
}
