package cz.garon.pulselane.core

import kotlin.math.sqrt

/**
 * Task 4.1: the analyzer's attack envelopes on a fine, overlapping grid, so that an onset time does not depend
 * on where the 128-sample analysis frames happen to fall. Each value is the RMS over the same 128-sample window
 * as the frame envelopes (centred on its own time), evaluated every [FINE_HOP] samples; frame f of the coarse
 * envelope is fine index f × [PER_FRAME]. [level] is the plain RMS, [bright] the RMS of the first difference
 * (the analyzer's high-band attack energy).
 */
internal class FineEnergy(pcm: FloatArray, rate: Int, frameHop: Int) {
    val step: Double = FINE_HOP.toDouble() / rate
    val perFrame: Int = frameHop / FINE_HOP
    val level: DoubleArray
    val bright: DoubleArray

    init {
        require(frameHop % FINE_HOP == 0 && frameHop >= FINE_HOP)
        val frames = (pcm.size + frameHop - 1) / frameHop
        val size = (frames - 1) * perFrame + 1
        fun sample(i: Int) = if (i in pcm.indices) pcm[i].toDouble() else 0.0
        // Sums over 16-sample blocks, then each window adds its blocks in order. A window's value depends only on
        // the samples it covers (no running total), so the same sound gives the same envelope wherever it is.
        val first = -frameHop / 2
        val blocks = (size - 1) + perFrame
        val squares = DoubleArray(blocks)
        val differences = DoubleArray(blocks)
        for (b in 0 until blocks) {
            var square = 0.0
            var difference = 0.0
            for (n in first + b * FINE_HOP until first + (b + 1) * FINE_HOP) {
                val value = sample(n)
                val high = value - sample(n - 1)
                square += value * value
                difference += high * high
            }
            squares[b] = square
            differences[b] = difference
        }
        level = DoubleArray(size)
        bright = DoubleArray(size)
        for (k in 0 until size) {
            var square = 0.0
            var difference = 0.0
            for (b in k until k + perFrame) { square += squares[b]; difference += differences[b] }
            level[k] = sqrt(square / frameHop)
            bright[k] = sqrt(difference / frameHop)
        }
    }

    /**
     * The time of the steepest rise of [signal] over one frame within coarse frames [firstFrame]..[lastFrame],
     * between fine points, or null when nothing rises. The rise at a point is its value minus the value one frame
     * earlier, as for the coarse refinement; a parabola through the peak and its neighbours places it between
     * fine points.
     */
    fun steepestRise(signal: DoubleArray, firstFrame: Int, lastFrame: Int): Double? {
        val from = maxOf(perFrame, firstFrame * perFrame)
        val to = minOf(signal.lastIndex, lastFrame * perFrame)
        var best = -1
        var bestRise = 0.0
        for (k in from..to) {
            val rise = signal[k] - signal[k - perFrame]
            if (rise > bestRise) { bestRise = rise; best = k }
        }
        if (best < 0) return null
        fun rise(k: Int) = if (k - perFrame >= 0 && k <= signal.lastIndex) signal[k] - signal[k - perFrame] else Double.NaN
        val before = rise(best - 1)
        val after = rise(best + 1)
        val curvature = before - 2 * bestRise + after
        val offset = if (before.isFinite() && after.isFinite() && curvature < 0) (.5 * (before - after) / curvature).coerceIn(-.5, .5) else 0.0
        return (best + offset) * step
    }

    /**
     * When [signal] rose above [threshold] around coarse frame [frame], interpolated linearly between the fine
     * points around the crossing; null when it does not cross within a frame and a half of it. The search starts
     * at the frame and follows the signal back while it is above the threshold (or forward while it is below), so
     * a coarse entry one frame off still finds the same crossing.
     */
    fun crossing(signal: DoubleArray, threshold: Double, frame: Int): Double? {
        val center = frame * perFrame
        if (center !in 1..signal.lastIndex) return null
        val reach = perFrame + perFrame / 2
        var k = center
        if (signal[k] > threshold) {
            while (k > 1 && center - k < reach && signal[k - 1] > threshold) k--
            if (signal[k - 1] > threshold) return null
        } else {
            while (k < signal.lastIndex && k - center < reach && signal[k] <= threshold) k++
            if (signal[k] <= threshold) return null
        }
        val fraction = (threshold - signal[k - 1]) / (signal[k] - signal[k - 1])
        return (k - 1 + fraction) * step
    }

    /** A local rise of a fine envelope's power: the quietest point before it and the loudest after it. */
    class Rise(val valley: Int, val prePower: Double, val peak: Int, val postPower: Double)

    /**
     * The rise of [signal]'s power (RMS²) around [time]: the minimum within [beforeFrames] frames before it and the
     * maximum within [afterFrames] frames after it; null unless the power at least doubles.
     */
    fun riseAround(signal: DoubleArray, time: Double, beforeFrames: Double = 2.0, afterFrames: Double = 1.5): Rise? {
        val at = (time / step).toInt().coerceIn(0, signal.lastIndex)
        val from = maxOf(0, at - (beforeFrames * perFrame).toInt())
        val to = minOf(signal.lastIndex, at + (afterFrames * perFrame).toInt())
        var valley = at
        for (k in from..at) if (signal[k] * signal[k] < signal[valley] * signal[valley]) valley = k
        var peak = at
        for (k in valley..to) if (signal[k] * signal[k] > signal[peak] * signal[peak]) peak = k
        val pre = signal[valley] * signal[valley]
        val post = signal[peak] * signal[peak]
        return if (peak > valley && post >= 2 * pre && post > 0) Rise(valley, pre, peak, post) else null
    }

    /** When the power within [rise] first reaches its pre level plus [fraction] of the rise, interpolated. */
    fun powerFraction(signal: DoubleArray, rise: Rise, fraction: Double): Double? {
        val target = rise.prePower + fraction * (rise.postPower - rise.prePower)
        for (k in rise.valley + 1..rise.peak) {
            val now = signal[k] * signal[k]
            val before = signal[k - 1] * signal[k - 1]
            if (now >= target && before < target) return (k - 1 + (target - before) / (now - before)) * step
        }
        return null
    }

    companion object {
        /** 16 samples, 1.45 ms at 11 025 Hz. */
        const val FINE_HOP = 16
    }
}
