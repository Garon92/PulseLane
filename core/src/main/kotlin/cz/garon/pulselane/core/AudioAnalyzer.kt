package cz.garon.pulselane.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.*

/**
 * Small, dependency-free offline analysis suitable for an import worker.
 * Detects attacks, approximate tempo, and timbral/energy changes. It does not
 * classify verse/chorus semantics or promise authored-quality choreography.
 */
object AudioAnalyzer {
    const val ANALYSIS_VERSION = "onset-analysis-v31-singing"
    /** Task 4.4: the corpus median of [trackLevel] (Android PCM, 22 Nov 2026), the level the layer constants were tuned at. */
    internal const val REFERENCE_LEVEL = .385
    /**
     * Task 4.4: the level compensation stops 20 dB under [REFERENCE_LEVEL]: a quieter file keeps the layers' constants of that
     * level, so stationary noise or hiss in a nearly silent file does not become music.
     */
    private const val QUIETEST_LEVEL = .1
    /** Task 6.2: how many quarter-octave bands a tone's decay follows: its strongest partials. */
    private const val TONE_BANDS = 3
    /** Task 6.2: a tone rings while its bands keep this share of their rise. */
    internal const val DECAY_LEVEL = .25
    /** Task 4.5, chosen on the development half of the annotated set: see levelOnly. */
    private const val LEVEL_ONLY_STRENGTH = .40
    private const val LEVEL_ONLY_SIMILARITY = .99
    private const val LEVEL_ONLY_DEFINITION = .45
    private const val TARGET_SAMPLE_RATE = 11025
    private const val FRAME_SIZE = 1024
    private const val HOP_SIZE = 128
    /** Task 8.3: frames between two cancellation checks of the spectral pass, about three seconds of audio. */
    private const val CHECK_FRAMES = 256

    /**
     * Task 6.1: what an onset at [time] sounds like (see [OnsetSound]). A band's rise is the most of the three frames just
     * after the onset above the mean of four frames well before it (their windows end before it). The six bands of the
     * frames group into low (below 250 Hz), middle and high (3 kHz and up). The decay follows the tone (task 6.2): the
     * [TONE_BANDS] quarter-octave [shapes] among [toneBands] that rose most, from their peak until they fall below
     * [DECAY_LEVEL] of their rise, so a held note rings on under drums that die away in its band; a melody event looks only above the bass
     * bands and a bass event only in them, so a kick at the same moment does not take over its tone. A rise mostly in the
     * high group (a hi-hat), or none in those bands, follows that group instead. The pitch is the centre of the rise over
     * all quarter-octave bands. Null at the song's edges or when nothing rose.
     */
    internal fun onsetSound(bands: Array<DoubleArray>, shapes: Array<FloatArray>, frameSeconds: Double, time: Double,
                            toneBands: IntRange = 0 until 24): OnsetSound? {
        val i = (time / frameSeconds).roundToInt()
        if (i - 8 < 0 || i + 3 >= bands.size) return null
        val groups = arrayOf(intArrayOf(0, 1), intArrayOf(2, 3, 4), intArrayOf(5))
        val rise = DoubleArray(3)
        for ((group, members) in groups.withIndex()) for (band in members) {
            val before = (i - 8..i - 5).sumOf { bands[it][band] } / 4
            val after = (i + 1..i + 3).maxOf { bands[it][band] }
            rise[group] += max(0.0, after - before)
        }
        val total = rise.sum()
        if (!(total > 0)) return null
        fun share(value: Double) = Math.round(value / total * 100) / 100.0
        val strongest = (0..2).maxByOrNull { rise[it] }!!
        var weighted = 0.0
        var sum = 0.0
        val toneRise = DoubleArray(24)
        for (band in 0 until 24) {
            val before = (i - 8..i - 5).sumOf { shapes[it][band].toDouble() } / 4
            val r = max(0.0, (i + 1..i + 3).maxOf { shapes[it][band].toDouble() } - before)
            toneRise[band] = r
            weighted += band * r
            sum += r
        }
        val pitch = if (sum > 0) Math.round(weighted / sum * 10) / 10.0 else null
        val tone = toneBands.sortedByDescending { toneRise[it] }.take(TONE_BANDS).filter { toneRise[it] > 0 }
        val main = groups[strongest]
        fun level(frame: Int) = if (strongest == 2 || tone.isEmpty()) main.sumOf { bands[frame][it] } else tone.sumOf { shapes[frame][it].toDouble() }
        val peak = (i + 1..i + 3).maxByOrNull { level(it) }!!
        val before = (i - 8..i - 5).sumOf { level(it) } / 4
        val half = before + (level(peak) - before) * DECAY_LEVEL
        val last = min(bands.size - 1, i + (OnsetSound.MAX_DECAY / frameSeconds).toInt())
        var end = peak
        while (end < last && level(end + 1) >= half) end++
        return OnsetSound(share(rise[0]), share(rise[1]), share(rise[2]),
            min(OnsetSound.MAX_DECAY, Math.round((end - i) * frameSeconds * 100) / 100.0), pitch)
    }

    /**
     * Task 8.3: [cancelled] is asked between the analysis's steps and every [CHECK_FRAMES] frames of its spectral pass; true
     * ends the analysis with a CancellationException. It does not change the result.
     */
    fun analyze(samples: FloatArray, sampleRate: Int, cancelled: () -> Boolean = { false }): AudioAnalysis =
        analyze(samples, sampleRate, cancelled, null)

    /**
     * For the lab only: [stages] receives the primary onsets after each step of their pipeline, then the bright attacks
     * ("highs") and the percussion layer built from them ("percussion"); the analysis is the same.
     */
    fun analyzeTraced(samples: FloatArray, sampleRate: Int, stages: (String, List<Onset>) -> Unit): AudioAnalysis =
        analyze(samples, sampleRate, { false }, stages)

    /**
     * For the lab only: the analyzer's onset detector (local contrast, silence floor, energy confirmation of weak peaks, 90 ms
     * merging) on another onset function with its attack energy, one value per frame of [frameSeconds]; no analysis changes.
     * [gates] hears every local maximum of [flux]: its time, the gate it stopped at (CANDIDATE_BEFORE_MERGE when it passed)
     * and its flux over the local-contrast threshold.
     */
    fun detectForLab(flux: DoubleArray, attackEnergy: DoubleArray, frameSeconds: Double, duration: Double,
                     gates: ((time: Double, gate: String, contrast: Double) -> Unit)? = null): List<Onset> =
        OnsetDetector.detect(flux, attackEnergy, frameSeconds, duration, trace = gates?.let { report ->
            { trace: OnsetDetector.Trace -> report(trace.sourceFrame * frameSeconds, trace.gate.name, trace.rawFlux / trace.threshold) }
        })

    private fun analyze(samples: FloatArray, sampleRate: Int, cancelled: () -> Boolean,
                        stages: ((String, List<Onset>) -> Unit)?): AudioAnalysis {
        require(sampleRate in 1000..384000) { "Unsupported PCM sample rate: $sampleRate" }
        fun check() { if (cancelled()) throw java.util.concurrent.CancellationException("Analysis cancelled") }
        check()
        val fingerprint = fingerprint(samples, sampleRate)
        val duration = samples.size.toDouble() / sampleRate
        if (samples.isEmpty()) return AudioAnalysis(0.0, fingerprint, sampleRate, null, emptyList(), emptyList(), ANALYSIS_VERSION)
        val rate = min(TARGET_SAMPLE_RATE, sampleRate)
        val pcm = when {
            // Faster sources go through the one canonical area average shared with the decoder and the lab.
            sampleRate > TARGET_SAMPLE_RATE -> CanonicalPcm(sampleRate, (samples.size.toLong() * rate / sampleRate + 2).toInt())
                .apply { for (sample in samples) add(clean(sample)) }.finish()
            samples.all { it in -1f..1f } -> samples
            else -> FloatArray(samples.size) { clean(samples[it]).toFloat() }
        }
        val frames = (pcm.size + HOP_SIZE - 1) / HOP_SIZE
        val layers = PhraseLayers(frames, rate, FRAME_SIZE, (trackLevel(pcm) / REFERENCE_LEVEL).coerceAtLeast(QUIETEST_LEVEL))
        val flux = DoubleArray(frames)
        val highFlux = DoubleArray(frames)
        val highEnergy = DoubleArray(frames)
        val energy = DoubleArray(frames)
        val attackEnergy = DoubleArray(frames)
        val bands = Array(frames) { DoubleArray(6) }
        val bassPowerShare = DoubleArray(frames)
        val upperPower = Array(frames) { DoubleArray(4) }
        val spectralPower = DoubleArray(frames)
        val previous = DoubleArray(FRAME_SIZE / 2 + 1)
        val real = DoubleArray(FRAME_SIZE)
        val imaginary = DoubleArray(FRAME_SIZE)
        val window = DoubleArray(FRAME_SIZE) { 0.5 - 0.5 * StrictMath.cos(2 * PI * it / (FRAME_SIZE - 1)) }
        var previousRms = 0.0
        for (frame in 0 until frames) {
            if (frame % CHECK_FRAMES == 0) check()
            // Centre windows on their timestamps; no hidden half-window latency.
            val start = frame * HOP_SIZE - FRAME_SIZE / 2
            var squareSum = 0.0
            for (j in 0 until FRAME_SIZE) {
                val value = pcm.getOrElse(start + j) { 0f }.toDouble()
                squareSum += value * value
                real[j] = value * window[j]
                imaginary[j] = 0.0
            }
            val rms = sqrt(squareSum / FRAME_SIZE)
            energy[frame] = rms
            var attackSquareSum = 0.0
            var highPower = 0.0
            val attackStart = frame * HOP_SIZE - HOP_SIZE / 2
            for (j in 0 until HOP_SIZE) {
                val value = pcm.getOrElse(attackStart + j) { 0f }.toDouble()
                attackSquareSum += value * value
                val high = value - pcm.getOrElse(attackStart + j - 1) { 0f }
                highPower += high * high
            }
            highEnergy[frame] = sqrt(highPower / HOP_SIZE)
            attackEnergy[frame] = sqrt(attackSquareSum / HOP_SIZE)
            fft(real, imaginary)
            var rise = 0.0
            var lowPower = 0.0
            var totalPower = 0.0
            for (bin in 1..FRAME_SIZE / 2) {
                val magnitude = sqrt(real[bin] * real[bin] + imaginary[bin] * imaginary[bin]) / FRAME_SIZE
                layers.add(bin, magnitude)
                val positiveFlux = max(0.0, magnitude - previous[bin])
                rise += positiveFlux
                if (bin.toDouble() * rate / FRAME_SIZE >= 1600) highFlux[frame] += positiveFlux
                previous[bin] = magnitude
                val frequency = bin.toDouble() * rate / FRAME_SIZE
                totalPower += magnitude * magnitude
                if (frequency < 300) lowPower += magnitude * magnitude
                else {
                    val upperBand = when {
                        frequency < 600 -> 0
                        frequency < 1400 -> 1
                        frequency < 3000 -> 2
                        else -> 3
                    }
                    upperPower[frame][upperBand] += magnitude * magnitude
                }
                val band = when {
                    frequency < 100 -> 0
                    frequency < 250 -> 1
                    frequency < 600 -> 2
                    frequency < 1400 -> 3
                    frequency < 3000 -> 4
                    else -> 5
                }
                bands[frame][band] += magnitude
            }
            bassPowerShare[frame] = lowPower / max(1e-15, totalPower)
            spectralPower[frame] = totalPower
            // Both spectral attacks and amplitude rises matter (including soft kick drums).
            flux[frame] = rise + max(0.0, rms - previousRms) * 2
            layers.finishFrame(frame)
            previousRms = rms
        }
        val frameSeconds = HOP_SIZE.toDouble() / rate
        check()
        // Task 4.1: onset times between frames, independent of where the frames fall.
        val fine = FineEnergy(pcm, rate, HOP_SIZE)
        val timing = AttackTiming(attackEnergy, highEnergy, bands, frameSeconds, fine)
        val continuity = BassContinuity(pcm, rate)
        fun newUpperVoice(index: Int): Boolean = (0..3).any { band ->
            val before = (max(0, index - 5)..max(0, index - 2)).map { upperPower[it][band] }.average()
            val after = (index..min(frames - 1, index + 4)).map { upperPower[it][band] }.average()
            // Even a quiet new voice matters. Only ignore numerical/FFT leakage
            // below one millionth of the whole signal's power.
            after > before * 1.5 && after > spectralPower[index] * 1e-6
        }
        fun audibleEntries(events: List<Onset>) = events.filter { event ->
            val index = (event.timeSeconds / frameSeconds).roundToInt().coerceIn(0, frames - 1)
            // Restrict waveform prediction to isolated bass-dominated passages. In a
            // full mix a quiet upper voice may enter while the bass keeps ringing.
            bassPowerShare[index] < .98 || newUpperVoice(index) || !continuity.continuesAt(event.timeSeconds)
        }
        check()
        val strikes = (InstrumentAccents.find(pcm, rate, bass = true) +
            InstrumentAccents.find(pcm, rate, bass = false)).sortedBy { it.timeSeconds }
        check()
        val broadband = OnsetDetector.detect(flux, attackEnergy, frameSeconds, duration,
            fineRise = { first, last -> fine.steepestRise(fine.level, first, last) })
        val envelope = energyEnvelope(samples, sampleRate)
        val edges = SongEdges(envelope, duration)
        val confirmed = InstrumentAccents.confirm(broadband, strikes)
        val aligned = timing.align(confirmed, rise = fine.level)
        val audible = audibleEntries(aligned)
        // Task 4.2: no near-duplicate primary onsets.
        val deduped = LayerAlignment.dedupe(audible)
        val onsets = deduped.filterNot { levelOnly(it, layers.shapes, frameSeconds) }
        if (stages != null) {
            stages("detector", broadband); stages("confirmed", confirmed); stages("aligned", aligned)
            stages("audible", audible); stages("deduped", deduped); stages("primary", onsets)
        }
        val highs = audibleEntries(timing.align(OnsetDetector.detect(highFlux, highEnergy, frameSeconds, duration,
            fineRise = { first, last -> fine.steepestRise(fine.bright, first, last) }), shortAttack = true, rise = fine.bright))
        stages?.invoke("highs", highs)
        check()
        val (bass, melody) = layers.detect(frameSeconds, duration)
        check()
        val tempo = TempoEstimator.estimate(onsets, estimateTempo(onsets))
        // Task 4.2: no near-duplicate bass or melody events either.
        val alignedBass = LayerAlignment.dedupe(audibleEntries(timing.align(bass, shortAttack = true)))
        val alignedMelody = LayerAlignment.dedupe(audibleEntries(timing.align(melody)))
        // Task 4.6: the beats come before the percussion layer, which keeps a chain of highs only on a trusted beat;
        // every bright attack (the highs, of which percussion keeps a part) supports them.
        val beats = tempo?.let { BeatTracker.trackLevel(onsets, duration, it.bpm, support = onsets + highs + alignedBass + alignedMelody) }.orEmpty()
        val percussion = InstrumentAccents.subdivisions(onsets, subdivisionAttacks(onsets, highs, tempo, beats), strikes)
        val audiblePercussion = audibleEntries(percussion)
        stages?.invoke("percussion", audiblePercussion)
        // Task 6.1: every event of every layer says what it sounds like: bands, decay and pitch.
        fun described(events: List<Onset>, tone: IntRange = 0 until 24) =
            events.map { it.copy(sound = onsetSound(bands, layers.shapes, frameSeconds, it.timeSeconds, tone)) }
        val analysis = AudioAnalysis(
            // Task 4.6: the published tempo is the typical beat's (BeatTrust), the beat level the tracked beats'.
            duration, fingerprint, sampleRate, BeatTrust.typicalBpm(beats), described(onsets),
            findBoundaries(bands, energy, frameSeconds, duration),
            ANALYSIS_VERSION, tempo, envelope,
            described(audiblePercussion), described(alignedBass, 0 until PhraseLayers.BASS_BANDS),
            described(alignedMelody, PhraseLayers.BASS_BANDS until 24), edges.window, edges.level,
            beats = beats,
        )
        check()
        // Task 5.1: the bar starts among those beats, from the harmony and the low band of the same PCM.
        val barred = analysis.copy(bars = DownbeatTracker.track(pcm, rate, analysis))
        check()
        // Task 5.2: the song's parts from those bars.
        val parted = barred.copy(parts = SongStructure.split(pcm, rate, barred))
        // Mapper v27: the network knows audio at the canonical rate only; a file sampled lower has no singing layer.
        if (rate != TARGET_SAMPLE_RATE) return parted
        val sung = Singing.of(VocalNet.released.listen(pcm, trackLevel(pcm), ::check), frameSeconds, duration)
        return parted.copy(singing = sung.stretches, syllables = sung.syllables)
    }

    /**
     * For the lab only: [analysis] with the singing of other [curves] (the voice of every frame, then its syllable starts),
     * so a song can be judged by a network that did not learn from it.
     */
    fun withCurvesForLab(analysis: AudioAnalysis, curves: FloatArray): AudioAnalysis {
        val frames = curves.size / 2
        val sung = Singing.of(VocalNet.Curves(curves.copyOfRange(0, frames), curves.copyOfRange(frames, 2 * frames)),
            HOP_SIZE.toDouble() / TARGET_SAMPLE_RATE, analysis.durationSeconds)
        return analysis.copy(singing = sung.stretches, syllables = sung.syllables)
    }

    /** For the lab only: the released network's curves of a song, the voice of every frame, then its syllable starts. */
    fun curvesForLab(pcm: FloatArray): FloatArray =
        VocalNet.released.listen(pcm, trackLevel(pcm)).let { it.voice + it.start }

    /**
     * Task 4.5: a weak onset (below [LEVEL_ONLY_STRENGTH], not a recurring strike) that rises little above what
     * sounded before (definition below [LEVEL_ONLY_DEFINITION]) and whose spectral shape three frames later matches
     * the shape three frames earlier (cosine above [LEVEL_ONLY_SIMILARITY] over the 24 quarter-octave bands) changed
     * only the level, like a tremolo on a held tone. A repeated note of the same sound keeps its onset: it rises
     * well above the decay of the previous one.
     */
    private fun levelOnly(onset: Onset, shapes: Array<FloatArray>, step: Double): Boolean {
        if (onset.recurringStrike || onset.strength >= LEVEL_ONLY_STRENGTH) return false
        if ((onset.definition ?: 1.0) >= LEVEL_ONLY_DEFINITION) return false
        val frame = (onset.timeSeconds / step).roundToInt()
        val before = shapes.getOrNull(frame - 3) ?: return false
        val after = shapes.getOrNull(frame + 3) ?: return false
        var dot = 0.0
        var a = 0.0
        var b = 0.0
        for (i in before.indices) {
            dot += before[i].toDouble() * after[i]
            a += before[i].toDouble() * before[i]
            b += after[i].toDouble() * after[i]
        }
        return a > 0 && b > 0 && dot / sqrt(a * b) > LEVEL_ONLY_SIMILARITY
    }

    private fun subdivisionAttacks(main: List<Onset>, highs: List<Onset>, tempo: TempoEstimate?, beats: List<Beat>): List<Onset> {
        var right = 0
        return highs.filterIndexed { i, high ->
            val t = high.timeSeconds
            while (right < main.size && main[right].timeSeconds < t) right++
            val left = main.getOrNull(right - 1) ?: return@filterIndexed false
            val next = main.getOrNull(right) ?: return@filterIndexed false
            val before = t - left.timeSeconds
            val after = next.timeSeconds - t
            if (min(before, after) < .09 || max(before, after) > .65 || high.strength < .055) return@filterIndexed false
            val interval = before + after
            val split = minOf(abs(before - interval / 2), abs(before - interval / 3), abs(after - interval / 3))
            if (split <= min(.030, interval * .08)) return@filterIndexed true
            // In syncopated phrases a chain of upper-band transients can establish its own pulse.
            val prevHigh = highs.getOrNull(i - 1) ?: return@filterIndexed false
            val nextHigh = highs.getOrNull(i + 1) ?: return@filterIndexed false
            val pulse = (nextHigh.timeSeconds - prevHigh.timeSeconds) / 2
            pulse in .09.. .33 && abs(t - prevHigh.timeSeconds - pulse) <= .024 && BeatTrust.onPulse(beats, tempo, t)
        }
    }

    internal fun gridDistance(time: Double, tempo: TempoEstimate): Double {
        val step = 60.0 / tempo.bpm / tempo.gridDivision / 2
        val phase = (time - tempo.phaseSeconds) / step
        return abs(phase - round(phase)) * step
    }

    fun energyEnvelope(samples: FloatArray, rate: Int): List<Int> =
        List(((samples.size.toLong() * 20 + rate - 1) / rate).toInt()) { bin ->
            val start = (bin.toLong() * rate / 20).toInt()
            val end = min(samples.size.toLong(), (bin + 1L) * rate / 20).toInt()
            var power = 0.0
            for (i in start until end) {
                val sample = samples[i].toDouble()
                if (sample.isFinite()) power += sample * sample
            }
            (10 * StrictMath.log10(max(1e-10, power / max(1, end - start)))).roundToInt().coerceIn(-96, 0)
        }

    private fun estimateTempo(onsets: List<Onset>): Double? {
        if (onsets.size < 4) return null
        // Quantized interval votes; longer distances help when some beats are weak.
        // The 60–180 BPM ambiguity is intrinsic to simple onset-only tempo estimates.
        val votes = DoubleArray(121)
        for (i in onsets.indices) {
            for (j in i + 1..min(onsets.lastIndex, i + 5)) {
                val delta = onsets[j].timeSeconds - onsets[i].timeSeconds
                if (delta <= 0.08 || delta > 2.0) continue
                var bpm = 60 / delta
                while (bpm < 60) bpm *= 2
                while (bpm > 180) bpm /= 2
                val weight = sqrt(onsets[i].strength * onsets[j].strength) / (j - i)
                for (bin in votes.indices) {
                    val distance = abs((bin + 60) - bpm)
                    if (distance < 3.0) votes[bin] += weight * (1 - distance / 3)
                }
            }
        }
        val best = votes.indices.maxByOrNull { votes[it] } ?: return null
        return if (votes[best] > 0.0) (best + 60).toDouble() else null
    }

    private fun findBoundaries(
        bands: Array<DoubleArray>, energy: DoubleArray, step: Double, duration: Double,
    ): List<BoundaryCandidate> {
        if (duration < 8 || (energy.maxOrNull() ?: 0.0) < 1e-5) return emptyList()
        val radius = max(2, (1.4 / step).roundToInt())
        if (bands.size < radius * 2 + 1) return emptyList()
        val prefix = Array(7) { DoubleArray(bands.size + 1) }
        for (i in bands.indices) {
            val total = bands[i].sum() + 1e-9
            for (b in 0..5) prefix[b][i + 1] = prefix[b][i] + bands[i][b] / total
            prefix[6][i + 1] = prefix[6][i] + StrictMath.log(energy[i] + 1e-6)
        }
        val novelty = DoubleArray(bands.size)
        for (i in radius until bands.size - radius) {
            var distance = 0.0
            for (b in 0..6) {
                val left = (prefix[b][i] - prefix[b][i - radius]) / radius
                val right = (prefix[b][i + radius] - prefix[b][i]) / radius
                distance += abs(right - left) * if (b == 6) 0.12 else 1.0
            }
            novelty[i] = distance
        }
        val strongest = novelty.maxOrNull() ?: 0.0
        if (strongest < 0.02) return emptyList()
        val spacing = max(1, (1.0 / step).roundToInt())
        val selected = mutableListOf<Int>()
        for (i in novelty.indices.sortedByDescending { novelty[it] }) {
            if (novelty[i] < strongest * 0.18) break
            if (i * step < 2.0 || i * step > duration - 2.0) continue
            if (selected.none { abs(it - i) < spacing }) selected += i
            if (selected.size >= (duration / 2).toInt().coerceAtMost(200)) break
        }
        return selected.sorted().map { BoundaryCandidate(it * step, novelty[it] / strongest) }
    }

    private fun fingerprint(samples: FloatArray, rate: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(rate).putInt(samples.size)
        for (sample in samples) {
            if (buffer.remaining() < 4) { digest.update(buffer.array(), 0, buffer.position()); buffer.clear() }
            buffer.putFloat(clean(sample).toFloat())
        }
        digest.update(buffer.array(), 0, buffer.position())
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    /** Task 4.4: a song's level: the 90th percentile of the RMS of its 1 024-sample blocks, its loud parts but not its peaks. */
    internal fun trackLevel(pcm: FloatArray): Double {
        val blocks = pcm.size / FRAME_SIZE
        if (blocks == 0) return 0.0
        val rms = DoubleArray(blocks) { b ->
            var sum = 0.0
            for (j in b * FRAME_SIZE until (b + 1) * FRAME_SIZE) sum += pcm[j].toDouble() * pcm[j]
            sqrt(sum / FRAME_SIZE)
        }
        rms.sort()
        return rms[(blocks * .9).toInt().coerceAtMost(blocks - 1)]
    }

    private fun clean(value: Float): Double = if (value.isFinite()) value.toDouble().coerceIn(-1.0, 1.0) else 0.0

    internal fun fft(real: DoubleArray, imaginary: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val a = real[i]; real[i] = real[j]; real[j] = a
                val b = imaginary[i]; imaginary[i] = imaginary[j]; imaginary[j] = b
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2 * PI / length
            val rootReal = StrictMath.cos(angle)
            val rootImaginary = StrictMath.sin(angle)
            var start = 0
            while (start < n) {
                var weightReal = 1.0
                var weightImaginary = 0.0
                for (k in 0 until length / 2) {
                    val even = start + k
                    val odd = even + length / 2
                    val oddReal = real[odd] * weightReal - imaginary[odd] * weightImaginary
                    val oddImaginary = real[odd] * weightImaginary + imaginary[odd] * weightReal
                    real[odd] = real[even] - oddReal
                    imaginary[odd] = imaginary[even] - oddImaginary
                    real[even] += oddReal
                    imaginary[even] += oddImaginary
                    val next = weightReal * rootReal - weightImaginary * rootImaginary
                    weightImaginary = weightReal * rootImaginary + weightImaginary * rootReal
                    weightReal = next
                }
                start += length
            }
            length = length shl 1
        }
    }
}
