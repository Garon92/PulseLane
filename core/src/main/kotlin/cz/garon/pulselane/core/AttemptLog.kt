package cz.garon.pulselane.core

/**
 * One finished attempt in the diagnostics ring (task 3.3): how it ended and the audio output numbers, never a song
 * name, a path or audio. Text fields are short codes, so nothing else can slip in.
 */
data class AttemptRecord(
    val playedAt: Long,
    val outcome: Outcome,
    /** `AttemptBreak` code when the attempt was interrupted, else null. */
    val breakCode: String?,
    /** Output sample format, e.g. `PCM_16BIT` or `PCM_FLOAT`; null before the output was negotiated. */
    val output: String?,
    val sampleRate: Int?,
    val channels: Int?,
    val bufferFrames: Int?,
    val revalidations: Int?,
    val underruns: Int?,
    /** Fewest output frames queued ahead of the play head while the song was still being written. */
    val lowestReserveFrames: Long? = null,
    /** Longest pause between two runs of the audio writer while playing. */
    val longestWriteGapMs: Int? = null,
) {
    enum class Outcome { COMPLETED, FAILED, INTERRUPTED, ERROR, LEFT, RESTARTED }

    init {
        require(playedAt >= 0)
        require(breakCode == null || breakCode.matches(CODE)) { "Break code must be a short code" }
        require((breakCode != null) == (outcome == Outcome.INTERRUPTED)) { "Only an interrupted attempt has a break code" }
        require(output == null || output.matches(TOKEN)) { "Output must be a short format name" }
        require(sampleRate == null || sampleRate in 1..768_000)
        require(channels == null || channels in 1..8)
        require(listOf(bufferFrames, revalidations, underruns, longestWriteGapMs).all { it == null || it >= 0 })
        require(lowestReserveFrames == null || lowestReserveFrames >= 0)
    }

    private companion object {
        val CODE = Regex("[A-Z][0-9]")
        val TOKEN = Regex("[A-Z0-9_]{1,32}")
    }
}

/** The last [CAPACITY] attempts, newest last, as a small JSON file the player can share (task 3.3). */
object AttemptLog {
    const val FILE_NAME = "attempts.json"
    const val CAPACITY = 30

    /** Adds [record] to [previous] and keeps the newest [CAPACITY]; an unreadable or foreign file starts over. */
    fun append(previous: String?, record: AttemptRecord): String {
        val kept = previous?.let { text -> runCatching { read(text) }.getOrNull() }.orEmpty()
        return write((kept + record).takeLast(CAPACITY))
    }

    fun write(records: List<AttemptRecord>): String = buildString {
        append("{\"schemaVersion\":1,\"attempts\":[")
        records.forEachIndexed { i, r ->
            if (i > 0) append(',')
            append("{\"playedAt\":").append(r.playedAt)
            append(",\"outcome\":\"").append(r.outcome.name).append('"')
            append(",\"breakCode\":").append(r.breakCode?.let { "\"$it\"" } ?: "null")
            append(",\"output\":").append(r.output?.let { "\"$it\"" } ?: "null")
            for ((name, value) in listOf<Pair<String, Number?>>("sampleRate" to r.sampleRate, "channels" to r.channels,
                    "bufferFrames" to r.bufferFrames, "revalidations" to r.revalidations, "underruns" to r.underruns,
                    "lowestReserveFrames" to r.lowestReserveFrames, "longestWriteGapMs" to r.longestWriteGapMs))
                append(",\"").append(name).append("\":").append(value?.toString() ?: "null")
            append('}')
        }
        append("]}")
    }

    /** Strict per row: an unreadable row is left out instead of losing the whole log. */
    fun read(text: String): List<AttemptRecord> {
        val root = JsonValues.obj(JsonText.parse(text), "attempt log")
        require(JsonValues.int(root["schemaVersion"], "schemaVersion") == 1) { "Unsupported attempt log" }
        return JsonValues.array(root["attempts"], "attempts").mapNotNull { item ->
            runCatching {
                val row = JsonValues.obj(item, "attempt")
                fun optionalInt(name: String) = row[name]?.let { JsonValues.int(it, name) }
                fun optionalString(name: String) = row[name]?.let { JsonValues.string(it, name) }
                AttemptRecord((row["playedAt"] as? JsonNumber)?.text?.toLong() ?: throw IllegalArgumentException("playedAt"),
                    AttemptRecord.Outcome.valueOf(JsonValues.string(row["outcome"], "outcome")), optionalString("breakCode"),
                    optionalString("output"), optionalInt("sampleRate"), optionalInt("channels"), optionalInt("bufferFrames"),
                    optionalInt("revalidations"), optionalInt("underruns"),
                    row["lowestReserveFrames"]?.let { (it as? JsonNumber)?.text?.toLong() ?: throw IllegalArgumentException("lowestReserveFrames") },
                    optionalInt("longestWriteGapMs"))
            }.getOrNull()
        }
    }
}
