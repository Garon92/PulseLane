package cz.garon.pulselane.core

import kotlin.math.*

// Times in the original recording. Its fingerprint and on-disk audio always cover the whole file.
data class SongWindow(val start: Double, val end: Double) {
    init { require(start.isFinite() && end.isFinite() && start >= 0.0 && end > start) }

    fun project(chart: Chart): Chart {
        require(end <= chart.durationSeconds)
        val stages = chart.stages.map { s ->
            s.copy(startSeconds = max(start, s.startSeconds) - start, endSeconds = min(end, s.endSeconds) - start)
        }
        return chart.copy(durationSeconds = end - start, stages = stages, window = null,
            notes = chart.notes.map { n -> n.copy(timeSeconds = n.timeSeconds - start,
                endTimeSeconds = n.endTimeSeconds?.let { min(it, end) - start }) })
    }
}

internal class SongEdges(private val db: List<Int>, duration: Double) {
    val level: Int
    val window: SongWindow?

    init {
        val levels = db.filter { it > -86 }.sorted()
        val reference = levels.getOrElse((levels.size * .85).toInt()) { -72 }
        level = (reference - 26).coerceIn(-87, -31)
        val audible = (reference - 35).coerceIn(-91, -40)
        fun entered(i: Int) = db[i] >= audible && (db[i] >= audible + 7 ||
            db.getOrElse(i - 1) { -96 } >= audible || db.getOrElse(i + 1) { -96 } >= audible)
        val first = db.indices.firstOrNull(::entered)
        val last = db.indices.lastOrNull(::entered)
        window = if (first == null || last == null) null else {
            val lead = first / 20.0
            val tail = (last + 1) / 20.0
            val start = if (lead >= .8) (first - 5) / 20.0 else 0.0
            val end = if (duration - tail >= 1.0) (last + 9) / 20.0 else duration
            if (start == 0.0 && end == duration) null else SongWindow(start, end)
        }
    }

}

/**
 * Detections the map may use: inside the play window and loud enough at the playable floor.
 * Quiet acoustic detections stay in the analysis; only the playable map (and lab metrics) use this floor.
 */
fun AudioAnalysis.audibleAccents(): AudioAnalysis {
    val floor = playableFloorDb ?: return this
    fun playable(onset: Onset): Boolean {
        val t = onset.timeSeconds
        if (window != null && (t < window.start || t >= window.end)) return false
        // A soft consonant or piano attack can swell just after the leading edge.
        val bin = (t * 20).toInt()
        return (bin..min(bin + 2, energyDb.lastIndex)).any { energyDb[it] >= floor }
    }
    return copy(onsets = onsets.filter(::playable), bass = bass.filter(::playable),
        melody = melody.filter(::playable), percussion = percussion.filter(::playable), syllables = syllables.filter(::playable))
}
