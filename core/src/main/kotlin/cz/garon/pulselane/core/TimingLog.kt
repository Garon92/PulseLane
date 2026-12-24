package cz.garon.pulselane.core

import kotlin.math.roundToInt

/**
 * Signed timing errors of one attempt's taps and hold starts in whole ms, positive is late (task 3.5), with the mapper
 * version its chart came from (release B; empty for attempts saved before it). [calibrationMs] is the whole offset touches
 * were judged with: since task 8.11 the output's audio offset plus the input offset, each within the slider's range.
 */
data class TimingRecord(val playedAt: Long, val difficulty: Difficulty, val calibrationMs: Int, val errorsMs: List<Int>,
                        val mapper: String = "") {
    init {
        require(playedAt >= 0 && calibrationMs in -2 * CalibrationHint.LIMIT_MS..2 * CalibrationHint.LIMIT_MS)
        require(errorsMs.size <= TimingLog.MAX_ERRORS && errorsMs.all { it in -TimingLog.ERROR_LIMIT_MS..TimingLog.ERROR_LIMIT_MS })
        require(mapper.all { it.isLetterOrDigit() || it == '-' || it == '.' || it == '_' }) { "Mapper version" }
    }
}

/** The last attempts of one song, kept in its folder and deleted with it (task 3.5). */
object TimingLog {
    const val FILE_NAME = "timing.json"
    const val CAPACITY = 12
    const val MAX_ERRORS = 1_500
    const val ERROR_LIMIT_MS = 1_000

    fun record(playedAt: Long, difficulty: Difficulty, calibrationMs: Int, errorsSeconds: List<Double>, mapper: String = "") =
        TimingRecord(playedAt, difficulty, calibrationMs, errorsSeconds.filter { it.isFinite() }.takeLast(MAX_ERRORS)
            .map { (it * 1000).roundToInt().coerceIn(-ERROR_LIMIT_MS, ERROR_LIMIT_MS) }, mapper)

    /** Adds [record] and keeps the newest [CAPACITY]; an unreadable or foreign file starts over. */
    fun append(previous: String?, record: TimingRecord): String =
        write((previous?.let { runCatching { read(it) }.getOrNull() }.orEmpty() + record).takeLast(CAPACITY))

    fun write(records: List<TimingRecord>): String = buildString {
        append("{\"schemaVersion\":1,\"attempts\":[")
        records.forEachIndexed { i, r ->
            if (i > 0) append(',')
            append("{\"playedAt\":").append(r.playedAt).append(",\"difficulty\":\"").append(r.difficulty.name)
            append("\",\"calibrationMs\":").append(r.calibrationMs).append(",\"errorsMs\":[")
            r.errorsMs.joinTo(this, ",")
            append("]")
            if (r.mapper.isNotEmpty()) append(",\"mapper\":\"").append(r.mapper).append('"')
            append("}")
        }
        append("]}")
    }

    /** Strict per row: an unreadable row is left out instead of losing the rest. */
    fun read(text: String): List<TimingRecord> {
        val root = JsonValues.obj(JsonText.parse(text), "timing log")
        require(JsonValues.int(root["schemaVersion"], "schemaVersion") == 1) { "Unsupported timing log" }
        return JsonValues.array(root["attempts"], "attempts").mapNotNull { item ->
            runCatching {
                val row = JsonValues.obj(item, "attempt")
                TimingRecord((row["playedAt"] as? JsonNumber)?.text?.toLong() ?: throw IllegalArgumentException("playedAt"),
                    Difficulty.valueOf(JsonValues.string(row["difficulty"], "difficulty")),
                    JsonValues.int(row["calibrationMs"], "calibrationMs"),
                    JsonValues.array(row["errorsMs"], "errorsMs", max = MAX_ERRORS).map { JsonValues.int(it, "error") },
                    row["mapper"]?.let { JsonValues.string(it, "mapper") } ?: "")
            }.getOrNull()
        }
    }

    /**
     * Errors for the calibration suggestion as if played with [calibrationMs]: the latest attempt, then earlier
     * ones newest first, until there are enough touches. An error measured with another calibration moves by the
     * difference, because the game judges audio time minus the calibration. Only attempts on charts of the latest
     * attempt's mapper count: a new mapper times its notes differently (release B moved them about 6-10 ms), so the
     * suggestion after an update comes from games on the new charts alone.
     */
    fun forSuggestion(latest: TimingRecord, earlier: List<TimingRecord>, calibrationMs: Int): List<Double> {
        val errors = mutableListOf<Double>()
        for (record in listOf(latest) + earlier.asReversed().filter { it.mapper == latest.mapper }) {
            if (errors.size >= CalibrationHint.MIN_SAMPLES) break
            errors += record.errorsMs.map { (it + record.calibrationMs - calibrationMs) / 1000.0 }
        }
        return errors
    }
}
