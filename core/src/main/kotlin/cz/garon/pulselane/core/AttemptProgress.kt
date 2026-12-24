package cz.garon.pulselane.core

import kotlin.math.max

/**
 * Task 8.2: how far an attempt got: the stage it reached (1 is the first) of [stages], and the seconds it played of the
 * chart's play window of [playSeconds].
 */
data class AttemptProgress(val stage: Int, val stages: Int, val playedSeconds: Double, val playSeconds: Double) {
    val complete: Boolean get() = playedSeconds >= playSeconds - 1e-6

    companion object {
        /** The progress of an attempt that ended at song time [time]. */
        fun of(chart: Chart, time: Double): AttemptProgress {
            val window = chart.window ?: SongWindow(0.0, chart.durationSeconds)
            val play = max(0.0, window.end - window.start)
            val stage = chart.stages.indexOfLast { time >= it.startSeconds }.coerceAtLeast(0)
            return AttemptProgress(stage + 1, max(1, chart.stages.size), (time - window.start).coerceIn(0.0, play), play)
        }

        /** The progress of an attempt that played the whole chart. */
        fun completed(chart: Chart): AttemptProgress = of(chart, chart.window?.end ?: chart.durationSeconds)
    }
}
