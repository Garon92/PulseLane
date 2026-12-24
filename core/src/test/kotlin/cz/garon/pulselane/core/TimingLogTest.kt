package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class TimingLogTest {
    private val base = 1_763_700_000_000L
    private fun record(i: Long, calibrationMs: Int = 0, errorMs: Int = 30, count: Int = 10) =
        TimingRecord(base + i, Difficulty.HARD, calibrationMs, List(count) { errorMs })

    @Test fun `records survive writing and reading`() {
        val rows = listOf(record(1), TimingRecord(base + 2, Difficulty.EASY, -40, listOf(-12, 0, 7)), record(3, count = 0))
        assertEquals(rows, TimingLog.read(TimingLog.write(rows)))
    }

    @Test fun `a record keeps whole milliseconds within bounds`() {
        val made = TimingLog.record(base, Difficulty.NORMAL, 0, listOf(.0124, -.0126, 2.0, Double.NaN) + List(2_000) { .001 })
        assertEquals(TimingLog.MAX_ERRORS, made.errorsMs.size)
        assertEquals(List(TimingLog.MAX_ERRORS) { 1 }, made.errorsMs)
        assertEquals(listOf(12, -13, 1_000), TimingLog.record(base, Difficulty.NORMAL, 0, listOf(.0124, -.0126, 2.0)).errorsMs)
    }

    @Test fun `the log keeps the newest attempts and survives damage`() {
        var text: String? = null
        for (i in 1..15L) text = TimingLog.append(text, record(i))
        assertEquals((4..15L).map { base + it }, TimingLog.read(requireNotNull(text)).map { it.playedAt })
        val damaged = TimingLog.write(listOf(record(1), record(2))).replaceFirst("\"HARD\"", "\"IMPOSSIBLE\"")
        assertEquals(listOf(base + 2), TimingLog.read(damaged).map { it.playedAt })
        assertEquals(listOf(base + 3), TimingLog.read(TimingLog.append("not json", record(3))).map { it.playedAt })
    }

    @Test fun `earlier attempts fill a short latest one, moved to the current calibration`() {
        // Ten late touches now; earlier, 20 ms of calibration hid 20 of the same 30 ms habit.
        val latest = record(9, calibrationMs = 0, errorMs = 30, count = 10)
        val earlier = listOf(record(1, calibrationMs = 20, errorMs = 10, count = 20), record(5, calibrationMs = 0, errorMs = -50, count = 5))
        val errors = TimingLog.forSuggestion(latest, earlier, 0)
        assertEquals(35, errors.size) // latest 10, then the newest earlier 5, then the oldest 20
        assertEquals(30, requireNotNull(CalibrationHint.suggest(errors, 0)).medianMs)
        // A latest attempt with enough touches stands alone.
        assertEquals(30, TimingLog.forSuggestion(record(9, count = 30), earlier, 0).size)
    }

    @Test fun `only attempts on the same mapper fill the suggestion, and older files still read`() {
        // Release B: earlier attempts on the previous mapper's charts (timed about 6-10 ms differently) are left out.
        val latest = record(9, errorMs = 4, count = 10).copy(mapper = "content-seeds-v20")
        val earlier = listOf(record(1, errorMs = -6, count = 30).copy(mapper = "expressive-tiers-v19"), record(2, errorMs = -6, count = 30),
            record(5, errorMs = 4, count = 20).copy(mapper = "content-seeds-v20"))
        val errors = TimingLog.forSuggestion(latest, earlier, 0)
        assertEquals(30, errors.size)
        assertTrue(errors.all { it == .004 })
        // The mapper survives writing and reading; a row written before release B reads with an empty mapper.
        assertEquals(earlier, TimingLog.read(TimingLog.write(earlier)))
        val old = "{\"schemaVersion\":1,\"attempts\":[{\"playedAt\":7,\"difficulty\":\"EASY\",\"calibrationMs\":0,\"errorsMs\":[1,2]}]}"
        assertEquals(listOf(TimingRecord(7, Difficulty.EASY, 0, listOf(1, 2))), TimingLog.read(old))
    }
}
