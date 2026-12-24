package cz.garon.pulselane.core

import java.util.Locale

/**
 * The best result on a chart that a mapper update retired (task 2.3). Records belong to exact chart
 * bytes, so new charts start without records; one row per song and level is kept from the retired charts and shown
 * as "record on the previous map" until the player beats it on the new map. Old charts are still deleted.
 */
data class PreviousBest(
    val score: Int,
    val accuracyPercent: Double,
    val medal: Medal,
    val mapperVersion: String,
    val playedAt: Long,
) {
    init {
        require(score in 0..TapGame.MAX_SCORE && accuracyPercent.isFinite() && accuracyPercent in 0.0..100.0)
        require(mapperVersion.isNotBlank() && playedAt >= 0)
    }

    fun points(level: Difficulty): Int = level.points(score)

    /** Stars earned, 1-5, counted exactly like the results screen (RecapView). */
    fun stars(level: Difficulty): Int = level.starThresholds().count { points(level) >= it }

    companion object {
        const val FILE_NAME = "previous-best.json"

        /** The better of two rows: higher score, then higher accuracy. */
        fun better(a: PreviousBest?, b: PreviousBest?): PreviousBest? = when {
            a == null -> b
            b == null -> a
            b.score > a.score || (b.score == a.score && b.accuracyPercent > a.accuracyPercent) -> b
            else -> a
        }

        /** Shown while the new map has no record at least as high. */
        fun shown(previous: PreviousBest?, currentScore: Int?): PreviousBest? =
            previous?.takeIf { currentScore == null || currentScore < it.score }

        fun write(rows: Map<Difficulty, PreviousBest>): String = buildString {
            append("{\"schemaVersion\":1,\"levels\":{")
            rows.toSortedMap().entries.forEachIndexed { i, (level, row) ->
                if (i > 0) append(',')
                append('"').append(level.name).append("\":{\"score\":").append(row.score)
                append(",\"accuracyPercent\":").append(row.accuracyPercent)
                append(",\"stars\":").append(row.stars(level))
                append(",\"medal\":\"").append(row.medal.name)
                append("\",\"mapperVersion\":\"").append(row.mapperVersion.replace("\\", "\\\\").replace("\"", "\\\""))
                append("\",\"playedAt\":").append(row.playedAt).append('}')
            }
            append("}}")
        }

        /** Strict per row: an unreadable row is left out instead of failing the whole song. */
        fun read(text: String): Map<Difficulty, PreviousBest> {
            val root = JsonValues.obj(JsonText.parse(text), "previous best")
            require(JsonValues.int(root["schemaVersion"], "schemaVersion") == 1) { "Unsupported previous-best format" }
            val levels = JsonValues.obj(root["levels"], "levels")
            return Difficulty.values().mapNotNull { level ->
                val item = levels[level.name] ?: return@mapNotNull null
                runCatching {
                    val row = JsonValues.obj(item, level.name)
                    level to PreviousBest(JsonValues.int(row["score"], "score"), JsonValues.double(row["accuracyPercent"], "accuracyPercent"),
                        Medal.valueOf(JsonValues.string(row["medal"], "medal")), JsonValues.string(row["mapperVersion"], "mapperVersion"),
                        (row["playedAt"] as? JsonNumber)?.text?.toLong() ?: throw IllegalArgumentException("playedAt"))
                }.getOrNull()
            }.toMap()
        }

        /** "87,5 %" style accuracy for the owner's Czech screens. */
        fun accuracyText(row: PreviousBest): String = String.format(Locale.ROOT, "%.1f %%", row.accuracyPercent).replace('.', ',')
    }
}
