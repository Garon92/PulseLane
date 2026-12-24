package cz.garon.pulselane.core

/**
 * Task 8.5: notes are drawn where they will be when the frame is on screen, not where they were when it was drawn. The
 * lead is the time from now to the frame's expected presentation, at most [MAX_SECONDS], because a longer guess would run
 * ahead of the audio clock's last reading. Scoring and the touch targets keep the audio time.
 */
object DisplayLead {
    const val MAX_SECONDS = .05

    /** The lead in seconds for a frame expected on screen at [shownNanos], now being [nowNanos] (both System.nanoTime). */
    fun seconds(shownNanos: Long, nowNanos: Long): Double = ((shownNanos - nowNanos) / 1e9).coerceIn(0.0, MAX_SECONDS)

    /** Without the system's estimate: the frame's time plus two refresh periods of a display at [refreshHz] (60 Hz if unknown). */
    fun shownNanos(frameTimeNanos: Long, refreshHz: Float): Long =
        frameTimeNanos + (2e9 / (if (refreshHz.isFinite() && refreshHz >= 20f) refreshHz.toDouble() else 60.0)).toLong()
}
