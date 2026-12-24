package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.AudioAnalysis
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.CanonicalPcm
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Chapter 4 target "clear hits above 6 kHz covered by a primary or percussion event" (v19 47 %, target 80 %), measured the
 * way the takeover probe did (`.local/takeover-2026-11-21/harness/dsp/src/hf.py`). The app analyses 11 025 Hz PCM, so the
 * band comes from the decoded corpus WAV at its own rate: a SuperFlux onset function (a log filterbank of 24 bands per
 * octave from 30 Hz to 17 kHz on 2 048-point Hann frames at 200 per second; each band's rise over the maximum of it and its
 * two neighbours [mu] frames back) summed over the bands centred at 6 kHz or more, then the probe's peak picking with delta
 * 0.35. A peak is covered when a primary onset, a percussion event or (last column) an event of any layer of the run's
 * analysis lies within 35 ms. With --pcm the WAV's times move onto the run's PCM by the lag of the best cross-correlation of
 * the two canonical signals, since the device's decoder may start the song a little earlier or later.
 */
internal object HighBand {
    const val SPLIT_HZ = 6000.0
    const val FPS = 200.0
    const val FRAME = 2048
    const val BANDS_PER_OCTAVE = 24
    const val LOWEST_HZ = 30.0
    const val HIGHEST_HZ = 17000.0
    const val DELTA = .35
    const val TOLERANCE = .035
    const val MAX_LAG_SECONDS = .1
    const val LAG_EXCERPT_SECONDS = 20.0

    /** One triangular band by FFT bin: rising from [low] to 1 at [centre], falling to [high]. */
    class Band(val low: Int, val centre: Int, val high: Int) {
        fun weight(bin: Int): Double = when {
            bin < low || bin > high -> 0.0
            bin <= centre -> (bin - low).toDouble() / (centre - low)
            else -> 1.0 - (bin - centre).toDouble() / (high - centre)
        }
    }

    /** High-band peaks of a song and how many of them no event of the given layers covers. */
    class Coverage(val peaks: Int, val noPrimary: Int, val noPrimaryOrPercussion: Int, val noLayer: Int)

    /** [samples] to add to a time of the WAV's canonical PCM to land on the other PCM, and the correlation there. */
    class Lag(val samples: Int, val correlation: Double)

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("hf needs one run")
        val run = if ('/' in name) Path.of(name) else Path.of(options.value("--runs", ".local/lab/runs")).resolve(name)
        require(Files.isRegularFile(run.resolve(RunWriter.MARKER))) { "$run is not a lab run" }
        val wavs = Corpus.songs(Path.of(options.value("--wav", ".local/corpus-host-wav"))).toMap()
        val pcm = options.value("--pcm", "").takeIf { it.isNotEmpty() }?.let { Path.of(it) }
        val rows = mutableListOf("song\tseconds\tpeaks\tpeaks_per_s\tlag_ms\tlag_correlation\tno_primary\tno_primary_percussion\tno_layer")
        val lines = mutableListOf(
            "clear hits above ${(SPLIT_HZ / 1000).toInt()} kHz (SuperFlux peaks of the bands centred at or above it, delta $DELTA, from the " +
                "decoded WAV at its own rate) without an event of the run's analysis within ±${(TOLERANCE * 1000).toInt()} ms" +
                (pcm?.let { "; WAV times moved onto the PCM in $it by the cross-correlation lag" } ?: ""),
            "%-22s %8s %6s %8s | %-16s | %-20s | %-16s".format("song", "HF peaks", "/s", "lag ms", "no primary", "no primary or perc.", "no layer"))
        var peaks = 0
        var noPrimary = 0
        var noBoth = 0
        var noLayer = 0
        var seconds = 0.0
        for (song in Report.songs(run).sorted()) {
            val wav = wavs[song]
            if (wav == null) { lines += "$song: no decoded WAV, skipped"; continue }
            val analysis = AnalysisJson.read(Files.readString(run.resolve(song).resolve("analysis.json")))
            val lag = pcm?.let { lag(WavReader.canonical(wav), PcmFiles.readF32(it.resolve("$song.f32"), CanonicalPcm.RATE)) }
                ?: Lag(0, 1.0)
            val mono = WavReader.mono(wav)
            val found = peaks(onsetFunction(mono.samples, mono.rate))
            val coverage = coverage(found, analysis, lag.samples.toDouble() / CanonicalPcm.RATE)
            val duration = analysis.durationSeconds
            peaks += coverage.peaks; noPrimary += coverage.noPrimary; noBoth += coverage.noPrimaryOrPercussion
            noLayer += coverage.noLayer; seconds += duration
            val lagMs = lag.samples * 1000.0 / CanonicalPcm.RATE
            rows += listOf(song, "%.2f".format(Locale.ROOT, duration), coverage.peaks, "%.3f".format(Locale.ROOT, coverage.peaks / duration),
                "%.2f".format(Locale.ROOT, lagMs), "%.4f".format(Locale.ROOT, lag.correlation), coverage.noPrimary,
                coverage.noPrimaryOrPercussion, coverage.noLayer).joinToString("\t")
            lines += "%-22s %8d %6.2f %8.2f | %-16s | %-20s | %-16s".format(Locale.ROOT, song, coverage.peaks, coverage.peaks / duration, lagMs,
                share(coverage.noPrimary, coverage.peaks), share(coverage.noPrimaryOrPercussion, coverage.peaks), share(coverage.noLayer, coverage.peaks))
        }
        if (options.flag("--detectors")) {
            require(pcm != null) { "--detectors needs --pcm, the run's PCM" }
            detectors(run, wavs, pcm, lines)
        }
        if (options.flag("--bright")) {
            require(pcm != null) { "--bright needs --pcm, the run's PCM" }
            BrightVariants.run(run, wavs, pcm, lines)
        }
        if (options.flag("--gates")) {
            require(pcm != null) { "--gates needs --pcm, the run's PCM" }
            BrightVariants.gates(run, wavs, pcm, lines)
        }
        if (options.flag("--picking")) {
            require(pcm != null) { "--picking needs --pcm, the run's PCM" }
            BrightVariants.picking(run, wavs, pcm, lines)
        }
        require(peaks > 0) { "No high-band peaks in $run" }
        lines += "TOTAL HF peaks $peaks (%.2f/s): covered by a primary onset %.1f %%, by a primary or percussion event %.1f %%, by any layer %.1f %%".format(
            Locale.ROOT, peaks / seconds, 100.0 * (peaks - noPrimary) / peaks, 100.0 * (peaks - noBoth) / peaks, 100.0 * (peaks - noLayer) / peaks)
        Files.write(run.resolve("hf.tsv"), rows)
        Files.write(run.resolve("hf-summary.txt"), lines)
        lines.forEach(::println)
        return 0
    }

    /**
     * Which detector on the app's own PCM finds the high-band hits: the run's primary onsets and percussion, the analyzer's
     * bright attacks before the percussion layer keeps a part of them ("highs"), and SuperFlux on the 11 025 Hz PCM over
     * the bands from 1.6 kHz (the app's bright band) or over every band, as the probe's hf2.py did. For each: events per
     * second, the share of high-band peaks it covers within 35 ms, and the share of its events within 35 ms of such a peak.
     */
    private fun detectors(run: Path, wavs: Map<String, Path>, pcm: Path, lines: MutableList<String>) {
        val names = listOf("primary", "percussion", "primary+percussion", "highs", "primary+highs",
            "SF11 >=1.6k d.35", "SF11 >=1.6k d.5", "SF11 all d.5")
        val events = IntArray(names.size)
        val covered = IntArray(names.size)
        val near = IntArray(names.size)
        var peaks = 0
        var seconds = 0.0
        val rows = mutableListOf("song\tdetector\tevents\tpeaks\tpeaks_covered\tevents_near_peak")
        for (song in Report.songs(run).sorted()) {
            val wav = wavs[song] ?: continue
            val analysis = AnalysisJson.read(Files.readString(run.resolve(song).resolve("analysis.json")))
            val samples = PcmFiles.readF32(pcm.resolve("$song.f32"), CanonicalPcm.RATE)
            val shift = lag(WavReader.canonical(wav), samples).samples.toDouble() / CanonicalPcm.RATE
            val mono = WavReader.mono(wav)
            val reference = peaks(onsetFunction(mono.samples, mono.rate)).map { it + shift }.toDoubleArray()
            var highs = DoubleArray(0)
            AudioAnalyzer.analyzeTraced(samples, CanonicalPcm.RATE) { stage, found ->
                if (stage == "highs") highs = found.map { it.timeSeconds }.sorted().toDoubleArray()
            }
            fun times(list: List<cz.garon.pulselane.core.Onset>) = list.map { it.timeSeconds }.sorted().toDoubleArray()
            val primary = times(analysis.onsets)
            val percussion = times(analysis.percussion)
            val bright = onsetFunction(samples, CanonicalPcm.RATE, APP_FRAME, APP_BRIGHT_HZ)
            val full = onsetFunction(samples, CanonicalPcm.RATE, APP_FRAME, 0.0)
            val found = listOf(primary, percussion, (primary + percussion).sortedArray(), highs, (primary + highs).sortedArray(),
                peaks(bright, delta = .35).toDoubleArray(), peaks(bright, delta = .5).toDoubleArray(), peaks(full, delta = .5).toDoubleArray())
            peaks += reference.size
            seconds += analysis.durationSeconds
            for ((index, detector) in found.withIndex()) {
                val hit = reference.count { nearest(detector, it) <= TOLERANCE }
                val close = detector.count { nearest(reference, it) <= TOLERANCE }
                events[index] += detector.size; covered[index] += hit; near[index] += close
                rows += listOf(song, names[index], detector.size, reference.size, hit, close).joinToString("\t")
            }
        }
        Files.write(run.resolve("hf-detectors.tsv"), rows)
        lines += ""
        lines += "detectors on the app's 11 025 Hz PCM: events per second, high-band peaks covered within 35 ms, events within 35 ms of a peak"
        for ((index, name) in names.withIndex()) {
            lines += "%-20s %6.2f/s   covers %5.1f %%   near a peak %5.1f %%".format(Locale.ROOT, name, events[index] / seconds,
                100.0 * covered[index] / max(1, peaks), 100.0 * near[index] / max(1, events[index]))
        }
    }

    /** The probe's 46 ms SuperFlux frame at 11 025 Hz, and the app's bright band (AudioAnalyzer's high flux from 1.6 kHz). */
    const val APP_FRAME = 512
    const val APP_BRIGHT_HZ = 1600.0

    private fun share(count: Int, total: Int) = "%5d (%4.1f%%)".format(Locale.ROOT, count, 100.0 * count / max(1, total))

    /** The probe's log_filterbank: bands between consecutive distinct rounded bins of a 24-per-octave frequency ladder. */
    fun bands(frame: Int, rate: Int): List<Band> {
        val top = min(HIGHEST_HZ, rate / 2.0 * .98)
        val steps = (ln(top / LOWEST_HZ) / ln(2.0) * BANDS_PER_OCTAVE).toInt()
        val bins = (0..steps).map { Math.rint(LOWEST_HZ * 2.0.pow(it.toDouble() / BANDS_PER_OCTAVE) * frame / rate).toInt() }
            .distinct().sorted().filter { it in 1..frame / 2 }
        return (0 until bins.size - 2).map { Band(bins[it], bins[it + 1], bins[it + 2]) }
    }

    /**
     * The SuperFlux onset function summed over the bands centred at [split] Hz or more (0: every band), one value per
     * frame at [FPS]; [frame] 512 at 11 025 Hz is the probe's 46 ms frame on the app's PCM.
     */
    fun onsetFunction(samples: FloatArray, rate: Int, frame: Int = FRAME, split: Double = SPLIT_HZ): DoubleArray {
        val size = frame
        val hop = rate / FPS
        val frames = ceil(samples.size / hop).toInt()
        val window = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * it / (size - 1)) }
        val bands = bands(size, rate)
        val high = bands.indices.filter { bands[it].centre.toDouble() * rate / size >= split }
        if (high.isEmpty()) return DoubleArray(frames)
        val used = (high.first() - 1).coerceAtLeast(0)..(high.last() + 1).coerceAtMost(bands.size - 1)
        val half = window.indexOfFirst { it > .5 * window.max() }
        val mu = max(1, Math.rint((size / 2 - half) / hop).toInt())
        val firstBin = bands[used.first].low
        val lastBin = bands[used.last].high
        val weights = used.map { b -> DoubleArray(bands[b].high - bands[b].low + 1) { bands[b].weight(bands[b].low + it) } }
        val spectrum = Array(frames) { DoubleArray(used.count()) }
        val fft = Fft(size)
        val real = DoubleArray(size)
        val imaginary = DoubleArray(size)
        val magnitude = DoubleArray(lastBin - firstBin + 1)
        for (frame in 0 until frames) {
            val start = Math.rint(frame * hop).toInt() - size / 2
            for (i in 0 until size) {
                val source = start + i
                real[i] = if (source >= 0 && source < samples.size) samples[source] * window[i] else 0.0
                imaginary[i] = 0.0
            }
            fft.transform(real, imaginary)
            for (bin in firstBin..lastBin) magnitude[bin - firstBin] = sqrt(real[bin] * real[bin] + imaginary[bin] * imaginary[bin])
            for ((index, weight) in weights.withIndex()) {
                val from = bands[used.first + index].low - firstBin
                var sum = 0.0
                for (i in weight.indices) sum += weight[i] * magnitude[from + i]
                spectrum[frame][index] = log10(1.0 + sum)
            }
        }
        val offset = used.first
        val result = DoubleArray(frames)
        for (frame in mu until frames) {
            val before = spectrum[frame - mu]
            var total = 0.0
            for (band in high) {
                val i = band - offset
                val reference = max(before[max(i - 1, 0)], max(before[i], before[min(i + 1, before.size - 1)]))
                total += max(0.0, spectrum[frame][i] - reference)
            }
            result[frame] = total
        }
        return result
    }

    /** The probe's peak picking: a local maximum over ±30 ms that beats the mean of −100..+70 ms by [delta], 30 ms apart. */
    fun peaks(values: DoubleArray, fps: Double = FPS, delta: Double = DELTA): List<Double> {
        val n = values.size
        val preMax = Math.rint(.03 * fps).toInt()
        val postMax = Math.rint(.03 * fps).toInt()
        val preAverage = Math.rint(.10 * fps).toInt()
        val postAverage = Math.rint(.07 * fps).toInt()
        val sums = DoubleArray(n + 1)
        for (i in 0 until n) sums[i + 1] = sums[i] + values[i]
        val out = mutableListOf<Double>()
        var last = -1e9
        for (i in 0 until n) {
            var top = Double.NEGATIVE_INFINITY
            for (j in max(0, i - preMax) until min(n, i + postMax + 1)) top = max(top, values[j])
            if (values[i] < top) continue
            val from = max(0, i - preAverage)
            val to = min(n, i + postAverage + 1)
            if (values[i] < (sums[to] - sums[from]) / (to - from) + delta) continue
            val time = i / fps
            if (time - last <= .03) continue
            out += time
            last = time
        }
        return out
    }

    /** How many [peaks] (WAV time; [shift] seconds later on the run's PCM) lack an event of each set of layers. */
    fun coverage(peaks: List<Double>, analysis: AudioAnalysis, shift: Double): Coverage {
        fun times(vararg layers: List<cz.garon.pulselane.core.Onset>) = layers.flatMap { layer -> layer.map { it.timeSeconds } }.sorted().toDoubleArray()
        val primary = times(analysis.onsets)
        val both = times(analysis.onsets, analysis.percussion)
        val any = times(analysis.onsets, analysis.percussion, analysis.bass, analysis.melody)
        fun missing(events: DoubleArray) = peaks.count { nearest(events, it + shift) > TOLERANCE }
        return Coverage(peaks.size, missing(primary), missing(both), missing(any))
    }

    /** Distance from [time] to the nearest of [sorted], or infinity when there is none. */
    fun nearest(sorted: DoubleArray, time: Double): Double {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (sorted[middle] < time) low = middle + 1 else high = middle
        }
        var best = Double.POSITIVE_INFINITY
        if (low < sorted.size) best = abs(sorted[low] - time)
        if (low > 0) best = min(best, abs(sorted[low - 1] - time))
        return best
    }

    /** The lag (in samples of [rate]) that best moves [wav] onto [other]: positive when [other] plays the same sound later. */
    fun lag(wav: FloatArray, other: FloatArray, rate: Int = CanonicalPcm.RATE): Lag {
        val reach = (MAX_LAG_SECONDS * rate).toInt()
        val shorter = min(wav.size, other.size)
        val length = min((LAG_EXCERPT_SECONDS * rate).toInt(), shorter - 2 * reach)
        require(length > 0) { "Too little audio to align" }
        val start = (shorter - length) / 2
        var best = 0
        var bestSum = Double.NEGATIVE_INFINITY
        for (lag in -reach..reach) {
            var sum = 0.0
            for (i in start until start + length) sum += wav[i].toDouble() * other[i + lag]
            if (sum > bestSum) { bestSum = sum; best = lag }
        }
        var own = 0.0
        var theirs = 0.0
        for (i in start until start + length) {
            own += wav[i].toDouble() * wav[i]
            theirs += other[i + best].toDouble() * other[i + best]
        }
        return Lag(best, if (own > 0 && theirs > 0) bestSum / sqrt(own * theirs) else 0.0)
    }

    /** In-place radix-2 complex FFT with precomputed twiddles. */
    class Fft(private val size: Int) {
        init { require(size >= 2 && size and (size - 1) == 0) { "FFT size must be a power of two" } }

        private val cosines = DoubleArray(size / 2) { cos(2 * PI * it / size) }
        private val sines = DoubleArray(size / 2) { -sin(2 * PI * it / size) }
        private val reversed = IntArray(size).also { table ->
            val bits = Integer.numberOfTrailingZeros(size)
            for (i in 0 until size) table[i] = Integer.reverse(i) ushr (32 - bits)
        }

        fun transform(real: DoubleArray, imaginary: DoubleArray) {
            for (i in 0 until size) {
                val j = reversed[i]
                if (j > i) {
                    val r = real[i]; real[i] = real[j]; real[j] = r
                    val m = imaginary[i]; imaginary[i] = imaginary[j]; imaginary[j] = m
                }
            }
            var length = 2
            while (length <= size) {
                val halfLength = length / 2
                val step = size / length
                var start = 0
                while (start < size) {
                    for (k in 0 until halfLength) {
                        val c = cosines[k * step]
                        val s = sines[k * step]
                        val a = start + k
                        val b = a + halfLength
                        val tr = real[b] * c - imaginary[b] * s
                        val ti = real[b] * s + imaginary[b] * c
                        real[b] = real[a] - tr; imaginary[b] = imaginary[a] - ti
                        real[a] += tr; imaginary[a] += ti
                    }
                    start += length
                }
                length *= 2
            }
        }
    }
}
