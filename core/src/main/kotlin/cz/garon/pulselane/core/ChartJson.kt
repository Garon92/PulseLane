package cz.garon.pulselane.core

/**
 * Strict inverse of [Chart.toCanonicalJson]. The parsed chart must serialize back to exactly the
 * given text, so key order, optional fields and number spelling are all checked; anything else
 * throws IllegalArgumentException. Gameplay validity is a separate check ([HoldGame.validateChart]).
 */
object ChartJson {
    fun read(text: String): Chart {
        val root = JsonValues.obj(JsonText.parse(text), "chart")
        val window = if ("playStart" in root || "playEnd" in root) {
            SongWindow(JsonValues.double(root["playStart"], "playStart"), JsonValues.double(root["playEnd"], "playEnd"))
        } else null
        val chart = Chart(
            durationSeconds = JsonValues.double(root["durationSeconds"], "durationSeconds"),
            difficulty = Difficulty.valueOf(JsonValues.string(root["difficulty"], "difficulty")),
            fingerprint = JsonValues.string(root["fingerprint"], "fingerprint"),
            algorithmVersion = JsonValues.string(root["algorithmVersion"], "algorithmVersion"),
            variant = JsonValues.int(root["variant"], "variant"),
            estimatedBpm = root["estimatedBpm"]?.let { JsonValues.double(it, "estimatedBpm") },
            stages = JsonValues.array(root["stages"], "stages").map { item ->
                val stage = JsonValues.obj(item, "stage")
                Stage(JsonValues.int(stage["index"], "stage.index"), JsonValues.double(stage["startSeconds"], "stage.startSeconds"),
                    JsonValues.double(stage["endSeconds"], "stage.endSeconds"))
            },
            notes = JsonValues.array(root["notes"], "notes").map { item ->
                val note = JsonValues.obj(item, "note")
                Note(
                    timeSeconds = JsonValues.double(note["timeSeconds"], "note.timeSeconds"),
                    lane = JsonValues.int(note["lane"], "note.lane"),
                    stage = JsonValues.int(note["stage"], "note.stage"),
                    endTimeSeconds = note["endTimeSeconds"]?.let { JsonValues.double(it, "note.endTimeSeconds") },
                    swipe = note["swipe"]?.let { Swipe.valueOf(JsonValues.string(it, "note.swipe")) },
                )
            },
            window = window,
            scrollPace = root["scrollPace"]?.let { JsonValues.double(it, "scrollPace") },
        )
        require(chart.toCanonicalJson() == text) { "Chart text is not in canonical form" }
        return chart
    }
}
