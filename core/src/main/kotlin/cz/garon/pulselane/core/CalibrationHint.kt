package cz.garon.pulselane.core

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * After a run, suggests a sync calibration from the signed timing errors of taps and hold starts (task 3.5).
 * A positive error is a late touch. The game judges audio time minus the calibration, so raising the calibration
 * by the median error centres the player's typical touch; arrows and hold ends are left out by the caller.
 */
object CalibrationHint {
    /** Fewer touches say too little about a habit. */
    const val MIN_SAMPLES = 24
    /** Within this the player is already centred; the judgement windows are much wider. */
    const val DEAD_ZONE_MS = 10
    /** The settings slider range. */
    const val LIMIT_MS = 250

    data class Suggestion(val medianMs: Int, val calibrationMs: Int) {
        /** The line on the results screen. */
        val text: String get() =
            "Hraješ průměrně o ${abs(medianMs)} ms ${if (medianMs > 0) "později" else "dříve"}. Posunout hodnocení dotyků?"
    }

    /** Null when there are too few touches, the median is already centred, or the slider cannot move further. */
    fun suggest(errorsSeconds: List<Double>, currentMs: Int): Suggestion? {
        val sorted = errorsSeconds.filter { it.isFinite() }.sorted()
        if (sorted.size < MIN_SAMPLES) return null
        val middle = sorted.size / 2
        val median = if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
        val medianMs = (median * 1000).roundToInt()
        if (abs(medianMs) <= DEAD_ZONE_MS) return null
        val next = (currentMs + medianMs).coerceIn(-LIMIT_MS, LIMIT_MS)
        return if (next == currentMs) null else Suggestion(medianMs, next)
    }
}
