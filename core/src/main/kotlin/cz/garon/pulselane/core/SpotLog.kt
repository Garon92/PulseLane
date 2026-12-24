package cz.garon.pulselane.core

import kotlin.math.roundToInt

/**
 * "Tohle místo nesedí": a spot in a map the player marked from the pause panel or the results (task 3.6). It holds
 * the song's audio fingerprint, never its name or path, so the report can be matched to the lab corpus only.
 */
data class SpotReport(
    val playedAt: Long,
    val fingerprint: String,
    val difficulty: Difficulty,
    val mapperVersion: String,
    /** Song time on the lanes when the player marked it, in ms. */
    val songMs: Int,
    /** The last judgement before the mark, e.g. MISS, or null when nothing was judged yet. */
    val lastJudgement: Judgement?,
) {
    init {
        require(playedAt >= 0 && fingerprint.matches(FINGERPRINT) && mapperVersion.matches(VERSION))
        require(songMs in 0..SpotLog.MAX_SONG_MS)
    }

    private companion object {
        val FINGERPRINT = Regex("[a-f0-9]{64}")
        val VERSION = Regex("[a-z0-9.-]{1,64}")
    }
}

/** The last [CAPACITY] marked spots, newest last, kept in the app's files and shared as text (task 3.6). */
object SpotLog {
    const val FILE_NAME = "map-spots.json"
    const val CAPACITY = 100
    const val MAX_SONG_MS = 3_600_000

    fun report(playedAt: Long, chart: Chart, songSeconds: Double, lastJudgement: Judgement?) = SpotReport(playedAt,
        chart.fingerprint, chart.difficulty, chart.algorithmVersion,
        (songSeconds.takeIf { it.isFinite() } ?: 0.0).times(1000).roundToInt().coerceIn(0, MAX_SONG_MS), lastJudgement)

    /** Adds [report] and keeps the newest [CAPACITY]; an unreadable or foreign file starts over. */
    fun append(previous: String?, report: SpotReport): String =
        write((previous?.let { runCatching { read(it) }.getOrNull() }.orEmpty() + report).takeLast(CAPACITY))

    fun write(reports: List<SpotReport>): String = buildString {
        append("{\"schemaVersion\":1,\"spots\":[")
        reports.forEachIndexed { i, r ->
            if (i > 0) append(',')
            append("{\"playedAt\":").append(r.playedAt).append(",\"fingerprint\":\"").append(r.fingerprint)
            append("\",\"difficulty\":\"").append(r.difficulty.name).append("\",\"mapperVersion\":\"").append(r.mapperVersion)
            append("\",\"songMs\":").append(r.songMs).append(",\"lastJudgement\":")
            append(r.lastJudgement?.let { "\"${it.name}\"" } ?: "null").append('}')
        }
        append("]}")
    }

    /** Strict per row: an unreadable row is left out instead of losing the rest. */
    fun read(text: String): List<SpotReport> {
        val root = JsonValues.obj(JsonText.parse(text), "spot log")
        require(JsonValues.int(root["schemaVersion"], "schemaVersion") == 1) { "Unsupported spot log" }
        return JsonValues.array(root["spots"], "spots").mapNotNull { item ->
            runCatching {
                val row = JsonValues.obj(item, "spot")
                SpotReport((row["playedAt"] as? JsonNumber)?.text?.toLong() ?: throw IllegalArgumentException("playedAt"),
                    JsonValues.string(row["fingerprint"], "fingerprint"),
                    Difficulty.valueOf(JsonValues.string(row["difficulty"], "difficulty")),
                    JsonValues.string(row["mapperVersion"], "mapperVersion"), JsonValues.int(row["songMs"], "songMs"),
                    row["lastJudgement"]?.let { Judgement.valueOf(JsonValues.string(it, "lastJudgement")) })
            }.getOrNull()
        }
    }
}
