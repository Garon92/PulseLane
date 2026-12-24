package cz.garon.pulselane.core

import kotlin.math.*

/**
 * Task 5.2: the parts of a song, from its bar starts; the analysis stores them. Nothing generates charts from them yet.
 *
 * Each bar gets a harmony profile (the chroma of the tonal peaks of its beats), a sound profile (energy in [BANDS]
 * logarithmic bands from [LOW_HZ] to [HIGH_HZ], in dB) and how many events each layer of the analysis has in it. A part
 * boundary is where the harmony stops repeating the bars 4 or 8 before it, or the [WINDOW_BARS] bars before and after it
 * differ in sound or density; each change is measured against the song's strong changes of its kind (the 95th
 * percentile, at least [FLOORS], so a song without parts does not inflate its noise), and a clear change of one kind is
 * enough. One dynamic programme chooses the boundaries among the local peaks of change: a boundary gains its change
 * minus [BOUNDARY] and a part loses [misfit] for a length off the phrase grid, so parts of 8 and 16 bars come first,
 * then 4 and 12, and odd lengths only where the music clearly changes. Parts whose bars match bar by bar, aligned from
 * their starts, at least [SAME] share a label. Two equal parts in a row stay one part: nothing changes between them.
 * With fewer than [MIN_BARS] bar starts in the audible window there are no parts, and a caller keeps its old behaviour.
 */
object SongStructure {
    const val MIN_BARS = 8
    private const val WINDOW_BARS = 4
    /** A boundary needs this many bars on either side. */
    private const val EDGE_BARS = 2
    private const val BANDS = 12
    private const val LOW_HZ = 60.0
    private const val HIGH_HZ = 5400.0
    private const val FFT = 4096
    /** The change, in units of the song's strong changes, a boundary must exceed to pay for itself. */
    private const val BOUNDARY = .45
    /** Bars of two parts this alike (0..1), aligned from their starts, make them the same part. */
    private const val SAME = .85
    /** A difference of the sound profile of this many dB (RMS over the bands) halves bar similarity roughly. */
    private const val SOUND_DB = 4.0
    /** A band's level counts down to this far below its loud level in the song (silence is not infinitely different). */
    private const val FLOOR_DB = 20.0
    /** A change counts up to this many times the song's strong changes of its kind. */
    private const val CAP = 2.0
    /** A spectral peak for the harmony profile stands this far above the mean power of the bins around it. */
    private const val PEAK = 4.0
    private const val PEAK_BINS = 8
    /** The harmony of a part comes round after this many bars. */
    private val LAGS = intArrayOf(4, 8)
    private const val FULL_PAIRS = 4
    private const val PEAK_BARS = 2
    /** Change weights: harmony, sound, density. */
    private val WEIGHTS = doubleArrayOf(1.0, 1.0, .5)
    /** The least strongest change per kind: harmony (1 - cosine), sound (dB) and density (log2 events). */
    private val FLOORS = doubleArrayOf(.05, 2.0, .3)

    /** What a part of [bars] bars costs for its length: nothing on whole eight-bar phrases, a little for four, more off. */
    internal fun misfit(bars: Int): Double = when {
        bars % 8 == 0 -> 0.0
        bars % 4 == 0 -> .05
        bars % 2 == 0 -> .15
        bars == 1 -> .40
        else -> .30
    }

    /** The parts in order; labels are 0, 1, 2… in order of appearance. */
    fun split(pcm: FloatArray, rate: Int, analysis: AudioAnalysis): List<SongPart> = steps(pcm, rate, analysis)?.parts.orEmpty()

    /**
     * For the lab only, what the parts are cut from: the bar starts, the change at each bar boundary (NaN where none is
     * measured; a boundary needs more than [threshold]), the chosen boundaries as bar indices, the parts, and for each part
     * how alike its most alike earlier part is (a label is shared from [same]; 0 for the first part).
     */
    class LabTrace(val starts: List<Double>, val novelty: DoubleArray, val cuts: List<Int>, val parts: List<SongPart>, val alike: List<Double>) {
        val threshold = BOUNDARY
        val same = SAME
    }

    fun traceForLab(pcm: FloatArray, rate: Int, analysis: AudioAnalysis): LabTrace? = steps(pcm, rate, analysis)

    private fun steps(pcm: FloatArray, rate: Int, analysis: AudioAnalysis): LabTrace? {
        val all = analysis.bars.map { it.timeSeconds }.sorted()
        if (all.size < MIN_BARS) return null
        val barLength = all.zipWithNext { a, b -> b - a }.sorted().let { it[it.size / 2] }
        // Only bars that mostly lie in the audible window: a bar of the silence around the song is no part of it.
        val window = analysis.window
        val starts = if (window == null) all else all.filter { it >= window.start - barLength / 2 && it + barLength / 2 <= window.end }
        val n = starts.size
        if (n < MIN_BARS) return null
        val ends = DoubleArray(n) { if (it + 1 < n) starts[it + 1] else starts[it] + barLength }
        val profiles = Profiles.of(pcm, rate, analysis, starts, ends)
        val novelty = novelty(profiles, n)
        val cuts = boundaries(novelty, n)
        val bounds = listOf(0) + cuts + n
        val (labels, alike) = labels(bounds, profiles)
        val parts = bounds.zipWithNext().mapIndexed { i, (a, b) -> SongPart(starts[a], if (b < n) starts[b] else ends[n - 1], b - a, labels[i]) }
        return LabTrace(starts, novelty, cuts, parts, alike)
    }

    /** Per bar: chroma (unit length), band levels in dB and log2 of 1 + the events of each layer. */
    internal class Profiles(val chroma: Array<DoubleArray>, val sound: Array<DoubleArray>, val density: Array<DoubleArray>) {
        /** How alike two bars are, 0..1: half harmony (cosine of chroma), half sound. */
        fun similarity(i: Int, j: Int): Double {
            val harmony = cosine(chroma[i], chroma[j])
            val difference = soundDifference(sound[i], sound[j])
            return .5 * harmony + .5 * StrictMath.exp(-.5 * (difference / SOUND_DB) * (difference / SOUND_DB))
        }

        companion object {
            fun of(pcm: FloatArray, rate: Int, analysis: AudioAnalysis, starts: List<Double>, ends: DoubleArray): Profiles {
                val n = starts.size
                val beats = analysis.beats.map { it.timeSeconds }.sorted()
                val (beatChroma, beatBands) = beatSpectra(pcm, rate, beats)
                val chroma = Array(n) { DoubleArray(12) }
                val inside = List(n) { i -> beats.indices.filter { beats[it] >= starts[i] && beats[it] < ends[i] && it + 1 < beats.size } }
                // A band's level counts down to [FLOOR_DB] below its loud level in the song (its 90th percentile over the
                // beats of the bars), so a band that comes or goes is a clear change, not an unbounded one.
                val used = inside.flatten().distinct()
                val floors = DoubleArray(BANDS) { b ->
                    val levels = used.map { beatBands[it][b] }.sorted()
                    if (levels.isEmpty()) 0.0 else levels[min(levels.lastIndex, (levels.size * .9).toInt())] - FLOOR_DB
                }
                val sound = Array(n) { DoubleArray(BANDS) { floors[it] } }
                for (i in 0 until n) {
                    for (k in inside[i]) for (c in 0 until 12) chroma[i][c] += beatChroma[k][c]
                    normalize(chroma[i])
                    if (inside[i].isNotEmpty()) for (b in 0 until BANDS) sound[i][b] = inside[i].sumOf { max(beatBands[it][b], floors[b]) } / inside[i].size
                }
                val layers = listOf(analysis.onsets, analysis.percussion, analysis.bass, analysis.melody).map { layer -> layer.map { it.timeSeconds }.sorted() }
                val density = Array(n) { i ->
                    DoubleArray(layers.size) { l ->
                        val count = lowerBound(layers[l], ends[i]) - lowerBound(layers[l], starts[i])
                        StrictMath.log(1.0 + count) / StrictMath.log(2.0)
                    }
                }
                return Profiles(chroma, sound, density)
            }
        }
    }

    /**
     * The change at every bar boundary b (between bars b - 1 and b): harmony ([harmonyChange]), sound (RMS dB
     * difference of the mean band levels) and density (RMS difference of the mean event counts) between the
     * [WINDOW_BARS] bars before and after, each as a share of the song's strong changes (up to [CAP]), then combined. NaN
     * where a side has fewer than [EDGE_BARS] bars.
     */
    internal fun novelty(profiles: Profiles, n: Int): DoubleArray {
        val candidates = (EDGE_BARS..n - EDGE_BARS).toList()
        if (candidates.isEmpty()) return DoubleArray(n + 1) { Double.NaN }
        fun mean(rows: Array<DoubleArray>, range: IntRange) = DoubleArray(rows[0].size) { c -> range.sumOf { rows[it][c] } / (range.last - range.first + 1) }
        val changes = candidates.map { b ->
            val before = max(0, b - WINDOW_BARS) until b
            val after = b until min(n, b + WINDOW_BARS)
            val harmony = harmonyChange(profiles, n, b)
            val x = mean(profiles.density, before)
            val y = mean(profiles.density, after)
            val density = sqrt(x.indices.sumOf { (x[it] - y[it]) * (x[it] - y[it]) } / x.size)
            doubleArrayOf(harmony, soundDifference(mean(profiles.sound, before), mean(profiles.sound, after)), density)
        }
        val scales = DoubleArray(WEIGHTS.size) { kind ->
            val sorted = changes.map { it[kind] }.sorted()
            max(sorted[min(sorted.lastIndex, (sorted.size * .95).toInt())], FLOORS[kind])
        }
        val out = DoubleArray(n + 1) { Double.NaN }
        val total = WEIGHTS.sum()
        for ((index, b) in candidates.withIndex()) {
            // A clear change of one kind is a boundary too (new chords over the same band, a new band over the same
            // chords): half the strongest kind, half the weighted mean.
            var mean = 0.0
            var strongest = 0.0
            for (kind in WEIGHTS.indices) {
                val value = min(CAP, changes[index][kind] / scales[kind])
                mean += WEIGHTS[kind] * value / total
                strongest = max(strongest, value)
            }
            out[b] = (strongest + mean) / 2
        }
        return out
    }

    /**
     * How much the harmony stops repeating at bar boundary b: one minus the chroma similarity of the pairs of bars [LAGS]
     * apart that straddle b, for the better of the lags. Inside a part whose chords come round every 4 or 8 bars the
     * pairs match; at a boundary every pair joins two parts, one bar off it one pair in four does not, so the change is
     * largest exactly there. Near the ends of the song fewer pairs straddle b, and the change is scaled down to the share
     * of [FULL_PAIRS] pairs it rests on.
     */
    private fun harmonyChange(profiles: Profiles, n: Int, b: Int): Double {
        var best = 0.0
        var support = 0
        for (lag in LAGS) {
            val pairs = (b - lag until b).filter { it >= 0 && it + lag < n }
            if (pairs.size < EDGE_BARS) continue
            best = max(best, pairs.sumOf { cosine(profiles.chroma[it], profiles.chroma[it + lag]) } / pairs.size)
            support = max(support, pairs.size)
        }
        return (1 - best) * min(1.0, support.toDouble() / FULL_PAIRS)
    }

    /**
     * The boundaries (bar indices, ascending) of the best path: boundary changes minus [BOUNDARY], minus the parts'
     * [misfit]. Only the strongest change within [PEAK_BARS] bars can be a boundary, since a change spreads over the
     * windows of its neighbours.
     */
    internal fun boundaries(novelty: DoubleArray, n: Int): List<Int> {
        val best = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
        val from = IntArray(n + 1) { -1 }
        best[0] = 0.0
        fun peak(p: Int): Boolean = (p - PEAK_BARS..p + PEAK_BARS).all { q ->
            q == p || q !in novelty.indices || novelty[q].isNaN() || (if (q < p) novelty[q] < novelty[p] else novelty[q] <= novelty[p])
        }
        for (p in 1..n) {
            val gain = if (p == n) 0.0 else novelty[p].takeIf { !it.isNaN() && peak(p) }?.let { it - BOUNDARY } ?: continue
            for (q in 0 until p) {
                if (best[q] == Double.NEGATIVE_INFINITY) continue
                val value = best[q] - misfit(p - q) + gain
                if (value > best[p]) { best[p] = value; from[p] = q }
            }
        }
        val cuts = mutableListOf<Int>()
        var p = from[n]
        while (p > 0) { cuts += p; p = from[p] }
        return cuts.reversed()
    }

    /**
     * Labels in order of appearance: a part takes the label of the most alike earlier part if that reaches [SAME]. Also, per
     * part, how alike its most alike earlier part is (0 for the first).
     */
    internal fun labels(bounds: List<Int>, profiles: Profiles): Pair<List<Int>, List<Double>> {
        val labels = mutableListOf<Int>()
        val closest = mutableListOf<Double>()
        var next = 0
        for (m in 0 until bounds.size - 1) {
            var bestLabel = -1
            var best = SAME
            var most = 0.0
            for (p in 0 until m) {
                val length = min(bounds[m + 1] - bounds[m], bounds[p + 1] - bounds[p])
                val alike = (0 until length).sumOf { profiles.similarity(bounds[m] + it, bounds[p] + it) } / length
                most = max(most, alike)
                if (alike >= best) { best = alike; bestLabel = labels[p] }
            }
            labels += if (bestLabel >= 0) bestLabel else next++
            closest += most
        }
        return labels to closest
    }

    /**
     * For every beat but the last: the chroma of its tonal peaks (unit length) and the band levels in dB of the beat
     * interval, from one Hann-windowed FFT of [FFT] samples in its middle.
     */
    private fun beatSpectra(pcm: FloatArray, rate: Int, beats: List<Double>): Pair<List<DoubleArray>, List<DoubleArray>> {
        val window = DoubleArray(FFT) { 0.5 - 0.5 * StrictMath.cos(2 * PI * it / (FFT - 1)) }
        val pitch = IntArray(FFT / 2) { bin ->
            val frequency = bin.toDouble() * rate / FFT
            if (frequency < 65 || frequency > 2000) -1
            else (round(12 * StrictMath.log(frequency / 440.0) / StrictMath.log(2.0)).toInt() % 12 + 12) % 12
        }
        val ratio = StrictMath.log(HIGH_HZ / LOW_HZ)
        val band = IntArray(FFT / 2) { bin ->
            val frequency = bin.toDouble() * rate / FFT
            if (frequency < LOW_HZ || frequency >= HIGH_HZ) -1
            else min(BANDS - 1, (BANDS * StrictMath.log(frequency / LOW_HZ) / ratio).toInt())
        }
        val real = DoubleArray(FFT)
        val imaginary = DoubleArray(FFT)
        val power = DoubleArray(FFT / 2)
        val running = DoubleArray(FFT / 2 + 1)
        val chroma = mutableListOf<DoubleArray>()
        val bands = mutableListOf<DoubleArray>()
        for (k in beats.indices) {
            val profile = DoubleArray(12)
            val energy = DoubleArray(BANDS)
            if (k + 1 < beats.size) {
                val center = ((beats[k] + beats[k + 1]) / 2 * rate).toInt()
                for (i in 0 until FFT) {
                    val index = center - FFT / 2 + i
                    real[i] = if (index in pcm.indices && pcm[index].isFinite()) pcm[index] * window[i] else 0.0
                }
                imaginary.fill(0.0)
                AudioAnalyzer.fft(real, imaginary)
                for (bin in 0 until FFT / 2) power[bin] = real[bin] * real[bin] + imaginary[bin] * imaginary[bin]
                for (bin in 0 until FFT / 2) running[bin + 1] = running[bin] + power[bin]
                for (bin in 1 until FFT / 2 - 1) {
                    if (band[bin] >= 0) energy[band[bin]] += power[bin]
                    if (pitch[bin] < 0 || power[bin] <= power[bin - 1] || power[bin] < power[bin + 1]) continue
                    // Only tonal peaks count for the harmony, so noisy drums do not flatten it.
                    val low = max(0, bin - PEAK_BINS)
                    val high = min(FFT / 2, bin + PEAK_BINS + 1)
                    val around = (running[high] - running[low] - power[bin]) / (high - low - 1)
                    if (power[bin] >= PEAK * around) profile[pitch[bin]] += sqrt(power[bin])
                }
            }
            normalize(profile)
            chroma += profile
            bands += DoubleArray(BANDS) { 10 * StrictMath.log10(energy[it] + 1e-12) }
        }
        return chroma to bands
    }

    /** RMS over the bands of the level difference in dB. */
    private fun soundDifference(a: DoubleArray, b: DoubleArray): Double = sqrt(a.indices.sumOf { (a[it] - b[it]) * (a[it] - b[it]) } / a.size)

    private fun normalize(values: DoubleArray) {
        val norm = sqrt(values.sumOf { it * it })
        if (norm > 0) for (i in values.indices) values[i] /= norm
    }

    private fun cosine(a: DoubleArray, b: DoubleArray): Double {
        val norm = sqrt(a.sumOf { it * it } * b.sumOf { it * it })
        return if (norm > 0) a.indices.sumOf { a[it] * b[it] } / norm else 1.0
    }

    private fun lowerBound(sorted: List<Double>, value: Double): Int {
        var low = 0
        var high = sorted.size
        while (low < high) { val mid = (low + high) ushr 1; if (sorted[mid] < value) low = mid + 1 else high = mid }
        return low
    }
}
