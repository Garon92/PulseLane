package cz.garon.pulselane.core

import kotlin.math.*

/**
 * Task 5.1: the first beat of each bar among the tracked beats, assuming four beats to a bar. A beat is more likely a
 * downbeat where the harmony changes (the chroma of the four and of the two beats after it against as many before it),
 * where low-frequency energy rises (a kick drum rather than a snare), where a bass or melody note starts, and where a
 * recurring strike hits. Each kind of evidence is ranked within the song, so none dominates by its scale. Every stretch
 * of [SECTION] beats scores the four phases by the evidence their beats collect, and one path of phases through the song
 * maximises the scores minus [SWITCH] for every change (a dynamic programme), so the phase moves only where a stretch
 * shows it clearly. A bar's confidence is its stretch's relative lead of the chosen phase.
 */
object DownbeatTracker {
    const val BEATS_PER_BAR = 4
    private const val SECTION = 16
    /** Cost of a phase change between stretches, in units of a stretch's best score. */
    private const val SWITCH = .30
    /** A bass or melody note this close to a beat starts on it. */
    private const val NEAR = .060
    private const val WINDOW = 4096

    fun track(pcm: FloatArray, rate: Int, analysis: AudioAnalysis): List<Bar> {
        val beats = analysis.beats
        val n = beats.size
        if (n < 2 * BEATS_PER_BAR) return emptyList()
        val chroma = beatChroma(pcm, rate, beats)
        fun change(span: Int) = DoubleArray(n) { k ->
            if (k < span || k + span > n - 1) 0.0
            else 1 - cosine((k - span until k).map { chroma[it] }.reduce(::add), (k until k + span).map { chroma[it] }.reduce(::add))
        }
        val low = lowRise(pcm, rate, beats)
        val strikes = analysis.onsets.filter { it.recurringStrike }.sortedBy { it.timeSeconds }
        val bass = analysis.bass.sortedBy { it.timeSeconds }
        val melody = analysis.melody.sortedBy { it.timeSeconds }
        val evidence = DoubleArray(n)
        for ((values, weight) in listOf(change(4) to 1.0, change(2) to .5, low to .75,
            DoubleArray(n) { loudest(bass, beats[it].timeSeconds, NEAR) } to .75,
            DoubleArray(n) { loudest(melody, beats[it].timeSeconds, NEAR) } to .5,
            DoubleArray(n) { loudest(strikes, beats[it].timeSeconds, BeatTracker.SUPPORT) } to .25)) {
            val sorted = values.sorted()
            for (k in 0 until n) {
                // The share of the song's beats with less of this evidence; a beat without any gets nothing.
                val below = sorted.binarySearch(values[k]).let { if (it < 0) -it - 1 else firstIndex(sorted, values[k]) }
                if (values[k] > 0) evidence[k] += weight * below / n
            }
        }
        fun scores(range: IntRange) = DoubleArray(BEATS_PER_BAR) { p ->
            var sum = 0.0
            var count = 0
            for (k in range) if (k % BEATS_PER_BAR == p) { sum += evidence[k]; count++ }
            if (count == 0) 0.0 else sum / count
        }
        val ranges = (0 until n step SECTION).map { it until min(n, it + SECTION) }
        val sectionScores = ranges.map { range -> scores(range).let { s -> val best = s.max(); DoubleArray(s.size) { if (best > 0) s[it] / best else 0.0 } } }
        // Viterbi over the stretches: four states, one per phase.
        val total = Array(ranges.size) { DoubleArray(BEATS_PER_BAR) }
        val from = Array(ranges.size) { IntArray(BEATS_PER_BAR) }
        for (i in ranges.indices) for (p in 0 until BEATS_PER_BAR) {
            if (i == 0) { total[i][p] = sectionScores[i][p]; continue }
            var best = Double.NEGATIVE_INFINITY
            for (q in 0 until BEATS_PER_BAR) {
                val value = total[i - 1][q] - if (q == p) 0.0 else SWITCH
                if (value > best) { best = value; from[i][p] = q }
            }
            total[i][p] = best + sectionScores[i][p]
        }
        val phases = IntArray(ranges.size)
        phases[ranges.lastIndex] = (0 until BEATS_PER_BAR).maxByOrNull { total[ranges.lastIndex][it] }!!
        for (i in ranges.lastIndex downTo 1) phases[i - 1] = from[i][phases[i]]
        val bars = mutableListOf<Bar>()
        for ((i, range) in ranges.withIndex()) {
            val raw = scores(range)
            val chosen = phases[i]
            val other = (0 until BEATS_PER_BAR).filter { it != chosen }.maxOf { raw[it] }
            val confidence = if (raw[chosen] > 0) ((raw[chosen] - other) / raw[chosen]).coerceAtLeast(0.0) else 0.0
            for (k in range) if (k % BEATS_PER_BAR == chosen) bars += Bar(beats[k].timeSeconds, confidence)
        }
        return bars
    }

    /** The pitch-class profile (12 values, unit length) of each beat interval, from one Hann-windowed FFT in its middle. */
    internal fun beatChroma(pcm: FloatArray, rate: Int, beats: List<Beat>): List<DoubleArray> {
        val window = DoubleArray(WINDOW) { 0.5 - 0.5 * StrictMath.cos(2 * PI * it / (WINDOW - 1)) }
        val classes = IntArray(WINDOW / 2) { bin ->
            val frequency = bin.toDouble() * rate / WINDOW
            if (frequency < 65 || frequency > 2000) -1
            else (round(12 * StrictMath.log(frequency / 440.0) / StrictMath.log(2.0)).toInt() % 12 + 12) % 12
        }
        val real = DoubleArray(WINDOW)
        val imaginary = DoubleArray(WINDOW)
        return List(beats.size) { k ->
            val profile = DoubleArray(12)
            if (k + 1 < beats.size) {
                val center = ((beats[k].timeSeconds + beats[k + 1].timeSeconds) / 2 * rate).toInt()
                for (i in 0 until WINDOW) {
                    val index = center - WINDOW / 2 + i
                    real[i] = if (index in pcm.indices && pcm[index].isFinite()) pcm[index] * window[i] else 0.0
                }
                imaginary.fill(0.0)
                AudioAnalyzer.fft(real, imaginary)
                for (bin in 1 until WINDOW / 2) {
                    val pc = classes[bin]
                    if (pc >= 0) profile[pc] += sqrt(sqrt(real[bin] * real[bin] + imaginary[bin] * imaginary[bin]))
                }
            }
            val norm = sqrt(profile.sumOf { it * it })
            if (norm > 0) for (i in profile.indices) profile[i] /= norm
            profile
        }
    }

    private fun add(a: DoubleArray, b: DoubleArray) = DoubleArray(a.size) { a[it] + b[it] }

    /** How much low-frequency energy (a one-pole low-pass at about 120 Hz) rises over the first 60 ms of each beat. */
    internal fun lowRise(pcm: FloatArray, rate: Int, beats: List<Beat>): DoubleArray {
        val alpha = 1 - StrictMath.exp(-2 * PI * 120.0 / rate)
        val span = (.060 * rate).toInt()
        // The running sum of the squared low-pass signal, kept only at the window edges rather than for every sample.
        val edges = beats.flatMap { beat -> (beat.timeSeconds * rate).toInt().let { listOf(it - span, it, it + span) } }
            .map { it.coerceIn(0, pcm.size) }.distinct().sorted().toIntArray()
        val sums = DoubleArray(edges.size)
        var low = 0.0
        var sum = 0.0
        var next = 0
        for (i in 0..pcm.size) {
            while (next < edges.size && edges[next] == i) sums[next++] = sum
            if (i == pcm.size) break
            low += alpha * ((if (pcm[i].isFinite()) pcm[i].toDouble() else 0.0) - low)
            sum += low * low
        }
        fun square(index: Int) = sums[edges.binarySearch(index)]
        fun rms(from: Int, to: Int): Double {
            val a = from.coerceIn(0, pcm.size)
            val b = to.coerceIn(0, pcm.size)
            return if (b > a) sqrt((square(b) - square(a)) / (b - a)) else 0.0
        }
        return DoubleArray(beats.size) { k ->
            val at = (beats[k].timeSeconds * rate).toInt()
            max(0.0, rms(at, at + span) - rms(at - span, at))
        }
    }

    private fun cosine(a: DoubleArray, b: DoubleArray): Double {
        val norm = sqrt(a.sumOf { it * it } * b.sumOf { it * it })
        return if (norm > 0) a.indices.sumOf { a[it] * b[it] } / norm else 1.0
    }

    private fun loudest(events: List<Onset>, time: Double, within: Double): Double {
        var i = events.binarySearchBy(time - within) { it.timeSeconds }.let { if (it < 0) -it - 1 else it }
        var best = 0.0
        while (i < events.size && events[i].timeSeconds <= time + within) best = max(best, events[i++].strength)
        return best
    }

    private fun firstIndex(sorted: List<Double>, value: Double): Int {
        var low = 0
        var high = sorted.size
        while (low < high) { val mid = (low + high) ushr 1; if (sorted[mid] < value) low = mid + 1 else high = mid }
        return low
    }
}
