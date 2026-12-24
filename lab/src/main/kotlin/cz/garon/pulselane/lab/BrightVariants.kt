package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AnalysisJson
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.CanonicalPcm
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Task 4.5 experiment: onset functions for the analyzer's bright attacks on the app's 11 025 Hz PCM, each run through the
 * analyzer's own onset detector (AudioAnalyzer.detectForLab) with the high-passed attack energy at the same hop. "linear" is
 * today's bright flux (rise of |X| / frame over the bins from 1.6 kHz); "log" is SuperFlux of 24-per-octave bands centred
 * from 1.6 kHz, compressed as log10(1 + |X| / r) with r = 1, or with "level" r = the song's level relative to the analyzer's
 * reference (as PhraseLayers scales), which makes it independent of the file's gain. For each: events per second, the share
 * of clear hits above 6 kHz covered within 35 ms, the share of events within 35 ms of such a hit, and how many events stay
 * (within 12 ms) when the PCM plays at a quarter of the gain.
 */
internal object BrightVariants {
    class Variant(val name: String, val frame: Int, val hop: Int, val log: Boolean, val levelRelative: Boolean)

    val VARIANTS = listOf(
        Variant("linear 1024/128 (today)", 1024, 128, log = false, levelRelative = false),
        Variant("log 1024/128", 1024, 128, log = true, levelRelative = false),
        Variant("log level 1024/128", 1024, 128, log = true, levelRelative = true),
        Variant("log level 512/128", 512, 128, log = true, levelRelative = true),
        Variant("log level 512/64", 512, 64, log = true, levelRelative = true),
    )

    const val SPLIT_HZ = 1600.0
    /** AudioAnalyzer's reference level and floor of the level ratio (task 4.4). */
    const val REFERENCE_LEVEL = .385
    const val QUIETEST_LEVEL = .1
    const val GAIN = .25
    const val SAME = .012

    fun run(run: Path, wavs: Map<String, Path>, pcm: Path, lines: MutableList<String>) {
        val rate = CanonicalPcm.RATE
        val events = IntArray(VARIANTS.size)
        val covered = IntArray(VARIANTS.size)
        val near = IntArray(VARIANTS.size)
        val stay = IntArray(VARIANTS.size)
        val quiet = IntArray(VARIANTS.size)
        var peaks = 0
        var seconds = 0.0
        val rows = mutableListOf("song\tvariant\tevents\tpeaks\tpeaks_covered\tevents_near_peak\tevents_at_quarter_gain\tevents_kept_at_quarter_gain")
        for (song in Report.songs(run).sorted()) {
            val wav = wavs[song] ?: continue
            val duration = AnalysisJson.read(Files.readString(run.resolve(song).resolve("analysis.json"))).durationSeconds
            val samples = PcmFiles.readF32(pcm.resolve("$song.f32"), rate)
            val shift = HighBand.lag(WavReader.canonical(wav), samples).samples.toDouble() / rate
            val mono = WavReader.mono(wav)
            val reference = HighBand.peaks(HighBand.onsetFunction(mono.samples, mono.rate)).map { it + shift }.toDoubleArray()
            val softer = FloatArray(samples.size) { (samples[it] * GAIN).toFloat() }
            peaks += reference.size
            seconds += duration
            for ((index, variant) in VARIANTS.withIndex()) {
                val found = detect(samples, variant, rate, duration)
                val atQuarter = detect(softer, variant, rate, duration)
                val hit = reference.count { HighBand.nearest(found, it) <= HighBand.TOLERANCE }
                val close = found.count { HighBand.nearest(reference, it) <= HighBand.TOLERANCE }
                val kept = found.count { HighBand.nearest(atQuarter, it) <= SAME }
                events[index] += found.size; covered[index] += hit; near[index] += close; stay[index] += kept; quiet[index] += atQuarter.size
                rows += listOf(song, variant.name, found.size, reference.size, hit, close, atQuarter.size, kept).joinToString("\t")
            }
        }
        Files.write(run.resolve("hf-bright.tsv"), rows)
        lines += ""
        lines += "bright-attack onset functions through the analyzer's detector on the app's PCM: events per second, high-band hits " +
            "covered within 35 ms, events within 35 ms of a hit, events kept within 12 ms at a quarter of the gain"
        for ((index, variant) in VARIANTS.withIndex()) {
            lines += "%-24s %5.2f/s   covers %5.1f %%   near a hit %5.1f %%   kept at gain x%.2f %5.1f %% (%5.2f/s there)".format(Locale.ROOT,
                variant.name, events[index] / seconds, 100.0 * covered[index] / max(1, peaks), 100.0 * near[index] / max(1, events[index]),
                GAIN, 100.0 * stay[index] / max(1, events[index]), quiet[index] / seconds)
        }
    }

    /**
     * Why the detector leaves clear hits above 6 kHz uncovered, for today's bright flux and the level-relative SuperFlux:
     * for each hit with no detected event within 35 ms, the fate of the onset function's local maxima within 35 ms of it
     * (the one of highest contrast): no maximum at all, a gate of the detector, or passed but merged within 90 ms or moved
     * by the energy refinement. For maxima stopped by local contrast, their flux over the threshold.
     */
    fun gates(run: Path, wavs: Map<String, Path>, pcm: Path, lines: MutableList<String>) {
        val rate = CanonicalPcm.RATE
        val chosen = listOf(VARIANTS[0], VARIANTS[2])
        val reasons = chosen.map { linkedMapOf<String, Int>() }
        val contrasts = chosen.map { mutableListOf<Double>() }
        val uncovered = IntArray(chosen.size)
        var hits = 0
        for (song in Report.songs(run).sorted()) {
            val wav = wavs[song] ?: continue
            val duration = AnalysisJson.read(Files.readString(run.resolve(song).resolve("analysis.json"))).durationSeconds
            val samples = PcmFiles.readF32(pcm.resolve("$song.f32"), rate)
            val shift = HighBand.lag(WavReader.canonical(wav), samples).samples.toDouble() / rate
            val mono = WavReader.mono(wav)
            val reference = HighBand.peaks(HighBand.onsetFunction(mono.samples, mono.rate)).map { it + shift }
            hits += reference.size
            for ((index, variant) in chosen.withIndex()) {
                val (flux, energy) = onsetFunction(samples, variant, rate)
                val maxima = mutableListOf<Triple<Double, String, Double>>()
                val found = AudioAnalyzer.detectForLab(flux, energy, variant.hop.toDouble() / rate, duration) { time, gate, contrast ->
                    maxima += Triple(time, gate, contrast)
                }.map { it.timeSeconds }.sorted().toDoubleArray()
                val times = maxima.map { it.first }.toDoubleArray()
                for (hit in reference) {
                    if (HighBand.nearest(found, hit) <= HighBand.TOLERANCE) continue
                    uncovered[index]++
                    var from = java.util.Arrays.binarySearch(times, hit - HighBand.TOLERANCE).let { if (it < 0) -it - 1 else it }
                    val close = mutableListOf<Triple<Double, String, Double>>()
                    while (from < maxima.size && maxima[from].first <= hit + HighBand.TOLERANCE) close += maxima[from++]
                    val best = close.maxByOrNull { it.third }
                    val reason = when {
                        best == null -> "no maximum of the onset function"
                        close.any { it.second == "CANDIDATE_BEFORE_MERGE" } -> "passed, then merged or moved"
                        else -> best.second.lowercase().replace('_', ' ')
                    }
                    if (best != null && reason == "local contrast") contrasts[index] += best.third
                    reasons[index][reason] = (reasons[index][reason] ?: 0) + 1
                }
            }
        }
        lines += ""
        lines += "why clear hits above 6 kHz stay uncovered (of $hits): the fate of the onset function's maxima within 35 ms"
        for ((index, variant) in chosen.withIndex()) {
            lines += "%-24s uncovered %5d (%4.1f %%): ".format(Locale.ROOT, variant.name, uncovered[index], 100.0 * uncovered[index] / max(1, hits)) +
                reasons[index].entries.sortedByDescending { it.value }.joinToString(", ") { (reason, count) ->
                    "%s %.1f %%".format(Locale.ROOT, reason, 100.0 * count / max(1, uncovered[index])) }
            val sorted = contrasts[index].sorted()
            if (sorted.isNotEmpty()) lines += "%-24s stopped by local contrast at flux/threshold median %.2f, quartiles %.2f-%.2f".format(Locale.ROOT,
                "", sorted[sorted.size / 2], sorted[sorted.size / 4], sorted[sorted.size * 3 / 4])
        }
    }

    /** How a picked peak's attack energy must stand out: not at all, as the detector's weak peaks, or over the quietest frame before. */
    enum class Energy { NONE, MEDIAN, MINIMUM }

    /**
     * Peak picking for the level-relative SuperFlux: the probe's rule with a gain [delta], a peak at least [ratio] times the mean
     * around it, and an energy confirmation; [factor] is the MINIMUM confirmation's rise over the quietest frame of 30–180 ms before.
     */
    class Picking(val delta: Double, val ratio: Double, val energy: Energy, val factor: Double = 0.0, val share: Double = 0.0) {
        val name = "d %.2f x%.1f %s%s".format(Locale.ROOT, delta, ratio, when (energy) {
            Energy.NONE -> ""; Energy.MEDIAN -> "median "; Energy.MINIMUM -> "min x%.1f ".format(Locale.ROOT, factor) },
            if (share > 0) "rising %.2f".format(Locale.ROOT, share) else "")
    }

    /** A bright band counts as rising at a frame when its log magnitude beats the reference by more than this. */
    const val RISE_EPSILON = .02

    val PICKINGS = listOf(.25, .35).flatMap { d ->
        listOf(0.0, .35, .45, .55, .65).map { share -> Picking(d, 1.0, Energy.NONE, share = share) } +
            Picking(d, 1.0, Energy.MINIMUM, 1.3, share = .45)
    }

    /** One onset function with the attack energy and the share of bright bands rising at each frame (log variants). */
    data class Bright(val flux: DoubleArray, val energy: DoubleArray, val share: DoubleArray)

    /**
     * The probe's peak picking on the level-relative SuperFlux (1 024-point frames, hop 128): a maximum over ±30 ms that beats the
     * mean of −100..+70 ms by delta and by the ratio, 30 ms apart; then the detector's silence floor (high-passed RMS near the peak
     * above 3e-5) with an energy confirmation: the detector's for weak peaks (an energy rise near the peak, then the attack's RMS
     * above 1.15 times the median, and 4 sigma above it, of the 30–180 ms before) or the attack's RMS a factor over the quietest
     * frame of those 30–180 ms. Coverage of the clear hits above 6 kHz and events kept at a quarter of the gain on the corpus,
     * and events in 30 s of white noise at −40 and −18 dBFS, digital silence and a steady 440 Hz tone.
     */
    fun picking(run: Path, wavs: Map<String, Path>, pcm: Path, lines: MutableList<String>) {
        val rate = CanonicalPcm.RATE
        val variant = VARIANTS[2]
        val events = IntArray(PICKINGS.size)
        val covered = IntArray(PICKINGS.size)
        val near = IntArray(PICKINGS.size)
        val stay = IntArray(PICKINGS.size)
        var hits = 0
        var seconds = 0.0
        for (song in Report.songs(run).sorted()) {
            val wav = wavs[song] ?: continue
            val duration = AnalysisJson.read(Files.readString(run.resolve(song).resolve("analysis.json"))).durationSeconds
            val samples = PcmFiles.readF32(pcm.resolve("$song.f32"), rate)
            val shift = HighBand.lag(WavReader.canonical(wav), samples).samples.toDouble() / rate
            val mono = WavReader.mono(wav)
            val reference = HighBand.peaks(HighBand.onsetFunction(mono.samples, mono.rate)).map { it + shift }.toDoubleArray()
            hits += reference.size
            seconds += duration
            val loud = onsetFunction(samples, variant, rate)
            val softer = onsetFunction(FloatArray(samples.size) { (samples[it] * GAIN).toFloat() }, variant, rate)
            for ((index, picking) in PICKINGS.withIndex()) {
                val found = pick(loud, variant.hop.toDouble() / rate, picking)
                val soft = pick(softer, variant.hop.toDouble() / rate, picking)
                events[index] += found.size
                covered[index] += reference.count { HighBand.nearest(found, it) <= HighBand.TOLERANCE }
                near[index] += found.count { HighBand.nearest(reference, it) <= HighBand.TOLERANCE }
                stay[index] += found.count { HighBand.nearest(soft, it) <= SAME }
            }
        }
        val random = java.util.Random(5)
        val length = 30 * rate
        val tests = listOf(
            "noise -40 dBFS" to FloatArray(length) { (.01 * random.nextGaussian()).toFloat() },
            "noise -18 dBFS" to FloatArray(length) { (.126 * random.nextGaussian()).toFloat() },
            "silence" to FloatArray(length),
            "tone 440 Hz" to FloatArray(length) { i -> val t = i.toDouble() / rate
                (.3 * (if (t < .3) .5 - .5 * cos(PI * t / .3) else 1.0) * kotlin.math.sin(2 * PI * 440 * t)).toFloat() },
        )
        val quiet = tests.map { (_, signal) -> onsetFunction(signal, variant, rate) }
        lines += ""
        lines += "peak picking on the level-relative SuperFlux ${variant.name}: events per second, high-band hits covered within 35 ms, " +
            "events near a hit, events kept at gain x$GAIN; events in 30 s of ${tests.joinToString(" / ") { it.first }}"
        for ((index, picking) in PICKINGS.withIndex()) {
            val falses = quiet.map { pick(it, variant.hop.toDouble() / rate, picking).size }
            lines += "%-24s %5.2f/s   covers %5.1f %%   near a hit %5.1f %%   kept %5.1f %%   false %s".format(Locale.ROOT, picking.name,
                events[index] / seconds, 100.0 * covered[index] / max(1, hits), 100.0 * near[index] / max(1, events[index]),
                100.0 * stay[index] / max(1, events[index]), falses.joinToString(" / "))
        }
    }

    /** One picking of [flux] (with the attack energy at the same hop of [step] seconds), as sorted times of the peak frames. */
    fun pick(bright: Bright, step: Double, picking: Picking): DoubleArray {
        val flux = bright.flux
        val energy = bright.energy
        val n = flux.size
        val preMax = Math.rint(.03 / step).toInt()
        val postMax = Math.rint(.03 / step).toInt()
        val preAverage = Math.rint(.10 / step).toInt()
        val postAverage = Math.rint(.07 / step).toInt()
        val search = max(1, Math.rint(.045 / step).toInt())
        val historyFar = kotlin.math.floor(.180 / step).toInt()
        val historyNear = kotlin.math.ceil(.030 / step).toInt().coerceAtLeast(1)
        val lookAhead = kotlin.math.floor(.035 / step).toInt()
        val sums = DoubleArray(n + 1)
        for (i in 0 until n) sums[i + 1] = sums[i] + flux[i]
        val out = mutableListOf<Double>()
        var last = -1e9
        for (i in 0 until n) {
            var top = Double.NEGATIVE_INFINITY
            for (j in max(0, i - preMax) until min(n, i + postMax + 1)) top = max(top, flux[j])
            if (flux[i] < top) continue
            val from = max(0, i - preAverage)
            val to = min(n, i + postAverage + 1)
            val mean = (sums[to] - sums[from]) / (to - from)
            if (flux[i] < max(mean + picking.delta, picking.ratio * mean)) continue
            if (picking.share > 0 && bright.share[i] < picking.share) continue
            if (picking.energy != Energy.NONE) {
                var nearby = 0.0
                var refined = i
                var bestRise = 0.0
                for (j in max(0, i - search)..min(n - 1, i + search)) {
                    nearby = max(nearby, energy[j])
                    if (j == 0) continue
                    val rise = energy[j] - energy[j - 1]
                    if (rise > bestRise) { bestRise = rise; refined = j }
                }
                if (nearby <= RMS_FLOOR) continue
                if (picking.energy == Energy.MINIMUM) {
                    val first = max(0, refined - historyFar)
                    val lastHistory = refined - historyNear
                    if (lastHistory < first) continue
                    var quietest = Double.POSITIVE_INFINITY
                    for (j in first..lastHistory) quietest = min(quietest, energy[j])
                    var attack = 0.0
                    for (j in refined..min(n - 1, refined + lookAhead)) attack = max(attack, energy[j])
                    if (attack <= max(RMS_FLOOR, picking.factor * quietest)) continue
                }
                if (picking.energy == Energy.MEDIAN) {
                    if (bestRise <= 0) continue
                    val first = max(1, refined - historyFar)
                    val lastHistory = refined - historyNear
                    if (lastHistory < first) continue
                    val history = DoubleArray(lastHistory - first + 1) { energy[first + it] }.sorted()
                    val median = history[(history.size - 1) / 2]
                    val sigma = 1.4826 * history.map { abs(it - median) }.sorted()[(history.size - 1) / 2]
                    var attack = 0.0
                    for (j in refined..min(n - 1, refined + lookAhead)) attack = max(attack, energy[j])
                    if (attack <= maxOf(RMS_FLOOR, 1.15 * median, median + 4 * sigma)) continue
                }
            }
            val time = i * step
            if (time - last <= .03) continue
            out += time
            last = time
        }
        return out.toDoubleArray()
    }

    /** The detector's silence floor for the attack RMS. */
    const val RMS_FLOOR = 3e-5

    /** The detector's bright attacks for one variant, as sorted times. */
    fun detect(samples: FloatArray, variant: Variant, rate: Int, duration: Double): DoubleArray {
        val (flux, energy) = onsetFunction(samples, variant, rate)
        return AudioAnalyzer.detectForLab(flux, energy, variant.hop.toDouble() / rate, duration).map { it.timeSeconds }.sorted().toDoubleArray()
    }

    /** The variant's onset function and the analyzer's high-passed attack energy, one value per hop. */
    fun onsetFunction(samples: FloatArray, variant: Variant, rate: Int): Bright {
        val size = variant.frame
        val hop = variant.hop
        val frames = (samples.size + hop - 1) / hop
        val window = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * it / (size - 1)) }
        val fft = HighBand.Fft(size)
        val real = DoubleArray(size)
        val imaginary = DoubleArray(size)
        val ratio = if (variant.levelRelative) max(trackLevel(samples) / REFERENCE_LEVEL, QUIETEST_LEVEL) else 1.0
        val bands = bands(size, rate)
        val brightBands = bands.indices.filter { bands[it].centre.toDouble() * rate / size >= SPLIT_HZ }
        val firstBin = (SPLIT_HZ * size / rate).let { kotlin.math.ceil(it).toInt() }
        val mu = max(1, Math.rint((size / 2 - window.indexOfFirst { it > .5 * window.max() }).toDouble() / hop).toInt())
        val previous = DoubleArray(size / 2 + 1)
        val history = Array(mu + 1) { DoubleArray(bands.size) }
        val flux = DoubleArray(frames)
        val energy = DoubleArray(frames)
        val share = DoubleArray(frames)
        for (frame in 0 until frames) {
            val start = frame * hop - size / 2
            for (j in 0 until size) {
                val index = start + j
                real[j] = (if (index in samples.indices) samples[index].toDouble() else 0.0) * window[j]
                imaginary[j] = 0.0
            }
            var highPower = 0.0
            val attackStart = frame * hop - hop / 2
            for (j in 0 until hop) {
                val index = attackStart + j
                val value = if (index in samples.indices) samples[index].toDouble() else 0.0
                val before = if (index - 1 in samples.indices) samples[index - 1].toDouble() else 0.0
                highPower += (value - before) * (value - before)
            }
            energy[frame] = sqrt(highPower / hop)
            fft.transform(real, imaginary)
            if (!variant.log) {
                var rise = 0.0
                for (bin in 1..size / 2) {
                    val magnitude = sqrt(real[bin] * real[bin] + imaginary[bin] * imaginary[bin]) / size
                    if (bin >= firstBin) rise += max(0.0, magnitude - previous[bin])
                    previous[bin] = magnitude
                }
                flux[frame] = rise
                continue
            }
            val now = history[frame % history.size]
            for ((b, band) in bands.withIndex()) {
                var sum = 0.0
                for (bin in band.low + 1 until band.high) sum += band.weight(bin) * sqrt(real[bin] * real[bin] + imaginary[bin] * imaginary[bin])
                now[b] = log10(1.0 + sum / ratio)
            }
            if (frame < mu) continue
            val before = history[(frame - mu) % history.size]
            var total = 0.0
            var rising = 0
            for (b in brightBands) {
                val reference = max(before[max(b - 1, 0)], max(before[b], before[min(b + 1, bands.size - 1)]))
                total += max(0.0, now[b] - reference)
                if (now[b] - reference > RISE_EPSILON) rising++
            }
            flux[frame] = total
            share[frame] = rising.toDouble() / max(1, brightBands.size)
        }
        return Bright(flux, energy, share)
    }

    /** The bands of the probe's ladder that reach 1.6 kHz and above, plus the one below them as a neighbour. */
    private fun bands(size: Int, rate: Int): List<HighBand.Band> {
        val top = rate / 2.0 * .98
        val steps = (ln(top / HighBand.LOWEST_HZ) / ln(2.0) * HighBand.BANDS_PER_OCTAVE).toInt()
        val bins = (0..steps).map { Math.rint(HighBand.LOWEST_HZ * 2.0.pow(it.toDouble() / HighBand.BANDS_PER_OCTAVE) * size / rate).toInt() }
            .distinct().sorted().filter { it in 1..size / 2 }
        val all = (0 until bins.size - 2).map { HighBand.Band(bins[it], bins[it + 1], bins[it + 2]) }
        val bright = all.indexOfFirst { it.centre.toDouble() * rate / size >= SPLIT_HZ }
        return all.subList(max(0, bright - 1), all.size)
    }

    /** AudioAnalyzer.trackLevel: the 90th percentile of the RMS of the song's 1 024-sample blocks. */
    fun trackLevel(pcm: FloatArray): Double {
        val blocks = pcm.size / 1024
        if (blocks == 0) return 0.0
        val rms = DoubleArray(blocks) { b ->
            var sum = 0.0
            for (j in b * 1024 until (b + 1) * 1024) sum += pcm[j].toDouble() * pcm[j]
            sqrt(sum / 1024)
        }
        rms.sort()
        return rms[(blocks * .9).toInt().coerceAtMost(blocks - 1)]
    }
}
