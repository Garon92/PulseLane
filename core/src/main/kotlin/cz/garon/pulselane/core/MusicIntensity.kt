package cz.garon.pulselane.core

import kotlin.math.*

/**
 * Task 5.4: how intense the music is around a time, 0..1 within the song: the mean of two ranks among the song's points
 * every [STEP] s of the play window, the rate of distinct events of all layers and the mean loudness, each over [WINDOW]
 * s around the point. Ties share their rank, so music that never changes is 0.5 throughout. A play window shorter than
 * [MIN_SECONDS] has no passages to compare, and no intensity (null).
 */
internal class MusicIntensity private constructor(private val start: Double, private val values: DoubleArray) {
    fun at(time: Double): Double? =
        if (values.isEmpty()) null else values[((time - start) / STEP).roundToInt().coerceIn(0, values.lastIndex)]

    companion object {
        const val WINDOW = 8.0
        const val STEP = 1.0
        const val MIN_SECONDS = 2 * WINDOW

        fun of(analysis: AudioAnalysis): MusicIntensity {
            val windowStart = analysis.window?.start ?: 0.0
            val windowEnd = analysis.window?.end ?: analysis.durationSeconds
            if (windowEnd - windowStart < MIN_SECONDS) return MusicIntensity(windowStart, DoubleArray(0))
            val count = floor((windowEnd - windowStart) / STEP).toInt() + 1
            val events = (analysis.onsets + analysis.percussion + analysis.bass + analysis.melody)
                .filter { it.timeSeconds.isFinite() }.map { round(it.timeSeconds * 1000) / 1000 }.distinct().sorted()
            val energy = analysis.energyDb
            val rates = DoubleArray(count)
            val power = DoubleArray(count)
            for (k in 0 until count) {
                val center = windowStart + k * STEP
                val from = max(windowStart, center - WINDOW / 2)
                val to = max(from + 1e-9, min(windowEnd, center + WINDOW / 2))
                rates[k] = (lowerBound(events, to) - lowerBound(events, from)) / (to - from)
                val first = (from * 20).toInt().coerceIn(0, energy.size)
                val last = (to * 20).toInt().coerceIn(first, energy.size)
                power[k] = if (last > first) (first until last).sumOf { StrictMath.pow(10.0, energy[it] / 10.0) } / (last - first) else 0.0
            }
            val a = ranks(rates)
            val b = ranks(power)
            return MusicIntensity(windowStart, DoubleArray(count) { (a[it] + b[it]) / 2 })
        }

        /** Ranks scaled to 0..1, ties sharing the mean of their ranks. */
        internal fun ranks(values: DoubleArray): DoubleArray {
            val order = values.indices.sortedBy { values[it] }
            val out = DoubleArray(values.size)
            var i = 0
            while (i < order.size) {
                var j = i
                while (j + 1 < order.size && values[order[j + 1]] == values[order[i]]) j++
                val rank = (i + j) / 2.0 / max(1, values.size - 1)
                for (k in i..j) out[order[k]] = rank
                i = j + 1
            }
            return out
        }

        private fun lowerBound(sorted: List<Double>, value: Double): Int {
            var low = 0
            var high = sorted.size
            while (low < high) { val mid = (low + high) ushr 1; if (sorted[mid] < value) low = mid + 1 else high = mid }
            return low
        }
    }
}
