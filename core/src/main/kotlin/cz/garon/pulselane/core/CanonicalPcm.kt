package cz.garon.pulselane.core

import kotlin.math.min

/**
 * The conversion of decoded audio to canonical analysis PCM: 11 025 Hz mono floats.
 *
 * The caller mixes every source frame to one mono value in [-1, 1] (each channel divided by the
 * channel count, added in channel order) and passes it to [add]. Frames are area-averaged into
 * output samples as a stream, so a decoder may feed partial buffers. The arithmetic is the song
 * identity: the PCM fingerprint, record keys and saved charts all depend on it, so it must not
 * change.
 */
class CanonicalPcm(sourceRate: Int, private val maxSamples: Int = RATE * MAX_SECONDS) {
    private val interval: Double
    private var output = FloatArray(min(maxSamples, RATE * 30))
    private var count = 0
    private var sum = 0.0
    private var weight = 0.0

    init {
        require(sourceRate in 1000..384000) { "Unsupported source sample rate $sourceRate" }
        require(maxSamples > 0)
        interval = sourceRate.toDouble() / RATE
    }

    /** Number of canonical samples emitted so far. */
    val size: Int get() = count

    fun add(mono: Double) {
        var remaining = 1.0
        while (remaining > 1e-9) {
            val take = min(remaining, interval - weight)
            sum += mono * take
            weight += take
            remaining -= take
            if (weight >= interval - 1e-9) {
                emit((sum / weight).toFloat())
                sum = 0.0
                weight = 0.0
            }
        }
    }

    /** Emits the partial last sample, if any, and returns all samples. */
    fun finish(): FloatArray {
        // Floating point residue must not turn an exactly maximal file into an oversized one.
        if (weight > 1e-9 && count < maxSamples) emit((sum / weight).toFloat())
        sum = 0.0
        weight = 0.0
        return output.copyOf(count)
    }

    private fun emit(value: Float) {
        require(count < maxSamples) { "Audio is longer than $maxSamples canonical samples" }
        if (count == output.size) output = output.copyOf(min(output.size.toLong() * 2, maxSamples.toLong()).toInt())
        output[count++] = value
    }

    companion object {
        const val RATE = 11025
        const val MAX_SECONDS = 600
    }
}
