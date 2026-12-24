package cz.garon.pulselane.core

import kotlin.math.*

/**
 * Narrow-band positive spectral change catches bass and melodic articulations under a sustained mix. Task 4.4: [level] is
 * the song's level against the one the constants were tuned at (AudioAnalyzer.trackLevel), so a quieter file gives the
 * same layers as a louder one.
 */
internal class PhraseLayers(private val frames: Int, rate: Int, fftSize: Int, level: Double = 1.0) {
    private val compression = COMPRESSION * level
    private val softness = SOFTNESS * level
    private val binBand = IntArray(fftSize / 2 + 1) { bin ->
        val hz = bin.toDouble() * rate / fftSize
        if (hz in 45.0..2600.0) (StrictMath.log(hz / 45) / StrictMath.log(2.0) * 4).toInt() else -1
    }
    private val history = Array(5) { DoubleArray(24) }
    private val bass = DoubleArray(frames)
    private val melody = DoubleArray(frames)
    private val current = DoubleArray(24)
    /** Task 4.5: each frame's 24 quarter-octave band magnitudes, the spectral shape around an onset. */
    val shapes = Array(frames) { FloatArray(24) }
    // Task 4.5: per-bin magnitudes of the last five frames and the span of a ±60 cent vibrato around each bin.
    private val binHistory = Array(5) { DoubleArray(fftSize / 2 + 1) }
    private val currentBins = DoubleArray(fftSize / 2 + 1)
    private val vibratoSpan = IntArray(fftSize / 2 + 1) { bin -> max(1, (VIBRATO_SHARE * bin).roundToInt()) }

    fun add(bin: Int, magnitude: Double) {
        val band = binBand[bin]
        if (band >= 0) current[band] += magnitude
        currentBins[bin] = magnitude
    }

    fun finishFrame(frame: Int) {
        val previous = history[frame % history.size]
        val previousBins = binHistory[frame % binHistory.size]
        // Melody bands: only magnitude that the earlier spectrum did not already have within a vibrato's reach
        // is new (a max filter over neighbouring bins), so a held tone with vibrato does not look like new notes.
        val fresh = DoubleArray(current.size)
        for (bin in currentBins.indices) {
            val band = binBand[bin]
            if (band < BASS_BANDS) continue
            val span = vibratoSpan[bin]
            var reference = 0.0
            for (other in max(0, bin - span)..min(previousBins.lastIndex, bin + span)) reference = max(reference, previousBins[other])
            fresh[band] += max(0.0, currentBins[bin] - reference)
        }
        for (band in current.indices) shapes[frame][band] = current[band].toFloat()
        for (band in current.indices) {
            val magnitude = current[band]
            val before = if (band < BASS_BANDS) previous[band] else magnitude - fresh[band]
            // Compression makes a soft new pitch visible next to an already loud instrument.
            val rise = max(0.0, StrictMath.log((magnitude + compression) / (before + compression)))
            val weight = magnitude / (magnitude + softness)
            if (band < BASS_BANDS) bass[frame] += rise * weight else melody[frame] += rise * weight
            previous[band] = magnitude
            current[band] = 0.0
        }
        currentBins.copyInto(previousBins)
        currentBins.fill(0.0)
    }

    fun detect(step: Double, duration: Double): Pair<List<Onset>, List<Onset>> =
        peaks(bass, step, duration, BASS_STRENGTH_SCALE) to peaks(melody, step, duration, MELODY_STRENGTH_SCALE)

    /** Peaks of a layer's change signal; [strengthScale] maps their contrast to a strength in 0–1. */
    private fun peaks(signal: DoubleArray, step: Double, duration: Double, strengthScale: Double): List<Onset> {
        val radius = max(6, (.48 / step).roundToInt())
        val scratch = DoubleArray(2 * radius + 1)
        val peaks = mutableListOf<Onset>()
        for (i in 2 until signal.size - 2) {
            val value = signal[i]
            if (value < .55 || value < signal[i-1] || value <= signal[i+1] ||
                value < signal[i-2] || value <= signal[i+2]) continue
            var count = 0
            for (j in max(0, i-radius)..min(signal.lastIndex, i+radius)) {
                if (abs(j-i) > 3) scratch[count++] = signal[j]
            }
            if (count < 4) continue
            java.util.Arrays.sort(scratch, 0, count)
            val median = scratch[count / 2]
            val contrast = value - median
            if (contrast < max(.46, (scratch[count * 3 / 4] - median) * 1.8) || value < median * 1.65) continue
            // A five-hop difference peaks after the articulation; timestamp the middle of its rise.
            val time = ((i - 2) * step).coerceIn(0.0, duration)
            val onset = Onset(time, (contrast / (contrast + strengthScale)).coerceIn(0.0, 1.0))
            val last = peaks.lastOrNull()
            if (last == null || time - last.timeSeconds >= .125) peaks += onset
            else if (onset.strength > last.strength) peaks[peaks.lastIndex] = onset
        }
        return peaks
    }

    internal companion object {
        /** At the reference level: the offset that compresses a rise, and the magnitude at which a band weighs half. */
        const val COMPRESSION = .0015
        const val SOFTNESS = .006
        /** Bands below this (45–180 Hz) form the bass layer, the rest the melody layer. */
        const val BASS_BANDS = 8
        /** A vibrato reaches about ±60 cents, 3.5 % of a partial's frequency (task 4.5). */
        const val VIBRATO_SHARE = .035
        const val BASS_STRENGTH_SCALE = 2.3
        /**
         * The vibrato filter leaves real melody changes about 40 % less contrast, so the melody scale is lower to keep
         * their strengths where the support layers' thresholds were tuned (corpus median 0.80; task 4.5).
         */
        const val MELODY_STRENGTH_SCALE = 1.4
    }
}

/** Choose one supporting layer per phrase and keep only its strongest measured articulations. */
internal object PhraseBalance {
    /** Notes per second below which a phrase takes bass or melody support, per tier; Hard and Extreme 4.4 since mapper
     * v25 (3.4 before), so Extreme does not play exactly the notes of Hard where the music offers more. */
    private val floors = doubleArrayOf(.64, 1.25, 1.85, 4.4)

    const val EFFORT_WINDOW = 8.0

    /** Sixteen typical beats of the song (task 4.6, BeatTrust), 6-11 s; 8 s without a trusted beat. */
    private fun phraseSeconds(analysis: AudioAnalysis): Double =
        BeatTrust.typicalBeat(analysis)?.let { (16 * it).coerceIn(6.0, 11.0) } ?: 8.0

    /**
     * [gates], for the lab only, hears every bass and melody event with why it is or is not support: "phrase_full" (its
     * phrase has enough main attacks), "near_main" (within 105 ms of one), "weak", "not_strongest" (beyond what the phrase
     * needs), "other_layer" (the phrase took the other layer) or "selected".
     */
    fun support(analysis: AudioAnalysis, difficulty: Difficulty, primary: List<Onset>,
                gates: ((Onset, String) -> Unit)? = null, bothLayers: (Double) -> Boolean = { false }): List<Onset> {
        if (analysis.bass.isEmpty() && analysis.melody.isEmpty()) return emptyList()
        val window = phraseSeconds(analysis)
        fun groups(events: List<Onset>) = events.groupBy { (it.timeSeconds / window).toInt() }
        val main = groups(primary)
        val layers = listOf(analysis.bass, analysis.melody).map { events ->
            // Acoustic evidence controls eligibility, not the relative priority
            // of articulations that qualify. A clear quiet front or a strong
            // pitch-only change can support a note without a whole-mix rise.
            val evidence = events.map { onset ->
                val spectral = if (onset.strength.isFinite()) onset.strength.coerceIn(0.0, 1.0) else 0.0
                if (onset.definition == null) 1.0
                    else max(spectral, LocalRhythm.articulation(onset))
            }
            repeatedFigures(events).mapIndexed { i, onset -> onset to evidence[i] }
                .groupBy { (it.first.timeSeconds / window).toInt() }
        }
        val selected = mutableListOf<Onset>()
        for (phrase in 0 until ceil(analysis.durationSeconds / window).toInt()) {
            val start = phrase * window
            val span = min(window, analysis.durationSeconds - start)
            val attacks = main[phrase].orEmpty()
            val need = ceil(span * floors[difficulty.ordinal] - attacks.size).toInt()
            if (need <= 0) { if (gates != null) for (layer in layers) for ((event, _) in layer[phrase].orEmpty()) gates(event, "phrase_full"); continue }
            val anchors = attacks.map { it.timeSeconds }
            fun separated(t: Double) = anchors.none { abs(t-it) < .105 }
            val choices = layers.map { layer ->
                val events = layer[phrase].orEmpty()
                val intervals = events.zipWithNext { a,b -> b.first.timeSeconds - a.first.timeSeconds }
                events.mapIndexedNotNull { i, (event, evidence) ->
                    if (!separated(event.timeSeconds)) { gates?.invoke(event, "near_main"); return@mapIndexedNotNull null }
                    // Repeated spacing identifies a figure even when the song's tempo estimate is unreliable.
                    val gap = intervals.getOrNull(i) ?: intervals.getOrNull(i-1)
                    val repeats = gap != null && intervals.withIndex().any { (j, other) ->
                        j != i && abs(j-i) <= 6 && abs(other-gap) < .032 && gap in .14..1.2
                    }
                    val strength = event.strength * (if (repeats) 1.22 else .88)
                    if (strength < .30 || evidence <= 0.0 || strength * evidence < .25) { gates?.invoke(event, "weak"); null }
                    else event.copy(strength = strength.coerceAtMost(1.0))
                }.sortedByDescending { it.strength }.also { ranked -> if (gates != null) for (late in ranked.drop(need)) gates(late, "not_strongest") }.take(need)
            }
            // Where [bothLayers] allows it (Extreme in the busier half of the song), a phrase mixes bass and melody: the
            // strongest eligible events of both, as many as it needs.
            val mixed = bothLayers(start + span / 2)
            val best = if (mixed) choices.flatten().sortedByDescending { it.strength }.take(need)
                else choices.maxBy { group -> group.sumOf { it.strength } }
            if (gates != null) for (group in choices) for (event in group)
                gates(event, if (best.any { it === event }) "selected" else if (mixed) "not_strongest" else "other_layer")
            selected += best
        }
        return selected
    }

    /** Three successive inter-onset intervals with the same contour elsewhere in this layer.
     * Quantization is only for matching; output timestamps stay on the recording. */
    private fun repeatedFigures(events: List<Onset>): List<Onset> {
        if (events.size < 8) return events
        val matches = BooleanArray(events.size)
        val earliest = HashMap<Int, Int>()
        for (i in 0 until events.size - 3) {
            var key = 0
            var valid = true
            for (j in i..i+2) {
                val interval = events[j+1].timeSeconds - events[j].timeSeconds
                if (interval !in .14..1.2) { valid = false; break }
                key = key * 50 + (interval / .03).roundToInt()
            }
            if (!valid) continue
            // The strongest of the four attacks distinguishes different accents of the same rhythm.
            key = key * 4 + ((i..i+3).maxBy { events[it].strength } - i)
            val previous = earliest.getOrPut(key) { i }
            if (events[i].timeSeconds - events[previous].timeSeconds < 3.0 || i-previous < 4) continue
            for (j in 0..3) { matches[i+j] = true; matches[previous+j] = true }
        }
        return events.mapIndexed { i, onset ->
            if (matches[i]) onset.copy(strength = min(1.0, onset.strength * 1.20)) else onset
        }
    }

    /** Task 7.2: the most notes the [phrase] of [level] may hold: the target density of its stage ([DensityTargets]). */
    fun budget(analysis: AudioAnalysis, window: Double, phrase: Int, level: Difficulty, stage: Int, stages: Int): Int {
        val span = min(window, analysis.durationSeconds - phrase * window)
        val rate = DensityTargets.forSong(level, stage, stages, analysis.durationSeconds)
        return ceil(span * rate).toInt().coerceAtLeast(1)
    }

    /** Reserve some headroom for double hits. Short fills can spend the surrounding phrase's budget. */
    fun limit(selected: List<ChartGenerator.Candidate>, analysis: AudioAnalysis, profile: LevelProfile,
              stages: Int): List<ChartGenerator.Candidate> {
        val window = EFFORT_WINDOW
        return selected.groupBy { (it.time / window).toInt() }.flatMap { (phrase, group) ->
            val progression = group.first().progression
            val full = budget(analysis, window, phrase, profile.level, group.first().stage.index, stages)
            val reserve = if (profile.tier == Difficulty.EXTREME) (full * .10 * progression).roundToInt() else 0
            val cap = max(1, full - reserve)
            if (group.size <= cap) group else {
                val keep = group.toMutableList()
                while (keep.size > cap) {
                    // Task 7.1: a note of the lighter level is never removed.
                    val remove = (1 until keep.lastIndex).filter { !keep[it].forced }.minByOrNull { i ->
                        val left = keep[i].time - keep[i-1].time
                        val right = keep[i+1].time - keep[i].time
                        (min(left,right) + .12) * (left + right) * (.25 + keep[i].priorityStrength)
                    } ?: keep.lastIndex.takeIf { !keep[it].forced } ?: break
                    keep.removeAt(remove)
                }
                keep
            }
        }
    }
}
