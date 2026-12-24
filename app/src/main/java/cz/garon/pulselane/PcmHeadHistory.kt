package cz.garon.pulselane

import java.util.ArrayDeque
import kotlin.math.max

/** Worker/guard-lock confined. Empirical counter uncertainty, never a speaker-latency guarantee. */
internal class PcmHeadHistory(private val rate: Int) {
    data class Observation(val epoch: Long, val frame: Long, val readBeginNanos: Long, val readEndNanos: Long,
        val uptimeMillis: Long, val writtenFrames: Long, val underrunBefore: Int, val underrunAfter: Int)
    data class Estimate(val frame: Double, val uncertaintySeconds: Double, val lowerFrame: Long, val upperFrame: Long,
        val leftNanos: Long, val rightNanos: Long)
    private val values = ArrayDeque<Observation>(256)
    val size: Int get() = values.size
    val first: Observation? get() = values.peekFirst()
    val last: Observation? get() = values.peekLast()
    fun clear() = values.clear()

    /** Returns a reason rather than silently fitting across an unobserved jump. */
    fun append(value: Observation): String? {
        if (value.frame !in 0..value.writtenFrames) return "head_outside_written"
        if (value.readEndNanos < value.readBeginNanos || value.readEndNanos - value.readBeginNanos > 25_000_000)
            return "head_read_over_25ms"
        val previous = last
        if (previous != null) {
            if (value.epoch != previous.epoch || value.frame < previous.frame) return "head_epoch_or_frame_regression"
            if (value.readBeginNanos < previous.readEndNanos) return "overlapping_head_reads"
            if (value.readBeginNanos - previous.readEndNanos > 50_000_000) return "head_observation_gap_over_50ms"
        }
        if (values.size == 256) values.removeFirst()
        values.addLast(value)
        return null
    }

    fun ready(now: Long): Boolean {
        val begin = first ?: return false
        val end = last ?: return false
        return end.readEndNanos - begin.readBeginNanos >= 2_000_000_000L &&
            now - end.readEndNanos <= 50_000_000L && end.frame > begin.frame &&
            uncertaintySeconds() <= .025
    }

    fun uncertaintySeconds(): Double {
        var previous: Observation? = null; var largestStep = 0L; var largestRead = 0L
        for (value in values) {
            previous?.let { largestStep = max(largestStep, value.frame - it.frame) }
            largestRead = max(largestRead, value.readEndNanos - value.readBeginNanos)
            previous = value
        }
        return largestStep / (2.0 * rate) + largestRead / 2_000_000_000.0
    }

    fun estimate(eventNanos: Long): Estimate? {
        var left: Observation? = null; var right: Observation? = null
        for (value in values) {
            if (value.readEndNanos <= eventNanos) left = value
            if (value.readBeginNanos >= eventNanos) { right = value; break }
        }
        val a = left ?: return null; val b = right ?: return null
        val aTime = a.readBeginNanos + (a.readEndNanos - a.readBeginNanos) / 2
        val bTime = b.readBeginNanos + (b.readEndNanos - b.readBeginNanos) / 2
        if (bTime <= aTime) return null
        val fraction = ((eventNanos - aTime).toDouble() / (bTime - aTime)).coerceIn(0.0, 1.0)
        return Estimate(a.frame + (b.frame - a.frame) * fraction,
            max(uncertaintySeconds(), (b.frame - a.frame) / (2.0 * rate) +
                values.maxOf { it.readEndNanos - it.readBeginNanos } / 2_000_000_000.0), a.frame, b.frame, aTime, bTime)
    }

}
