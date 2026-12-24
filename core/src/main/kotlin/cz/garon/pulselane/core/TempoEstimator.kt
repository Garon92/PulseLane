package cz.garon.pulselane.core

import kotlin.math.*

/** Refines interval votes without moving any detected onset or chart note. */
internal object TempoEstimator {
    const val MIN_USABLE_CONFIDENCE = 0.55
    private const val MIN_BPM = 40.0
    private const val MAX_BPM = 240.0
    private const val SEARCH_RADIUS = 3.0
    private const val MAX_SEARCH_ONSETS = 512
    private const val TAU = 2 * PI

    private data class Fit(val bpm: Double, val division: Int, val phase: Double, val beatCoherence: Double, val confidence: Double) {
        // A triplet grid alone cannot distinguish 120-swing from a 180 subdivision.
        // Prefer evidence at the beat frequency, then a coarser grid when evidence is similar.
        val rank: Double get() = confidence + beatCoherence * 0.08 - (division - 1) * 0.008
    }

    fun estimate(onsets: List<Onset>, initialBpm: Double?): TempoEstimate? {
        if (initialBpm == null || !initialBpm.isFinite() || initialBpm <= 0) return null
        val valid = onsets.filter { it.timeSeconds.isFinite() && it.timeSeconds >= 0 && it.strength.isFinite() && it.strength > 0 }
            .sortedBy { it.timeSeconds }
        if (valid.size < 8) return null
        val span = valid.last().timeSeconds - valid.first().timeSeconds
        if (span < 3.0) return null
        val search = sampleAcrossTime(valid)
        val evidence = evidence(valid)
        val fits = mutableListOf<Fit>()
        // Interval voting can favor a swing interval. Include its 2:3 metrical alternatives
        // as well as octaves, rather than refining a precisely wrong 3:2 tempo.
        val centers = listOf(1.0, 2.0 / 3, 3.0 / 2).flatMap { ratio ->
            listOf(0.5, 1.0, 2.0).map { octave -> initialBpm * ratio * octave }
        }.distinct()
        for (center in centers) {
            val lower = max(MIN_BPM, center - SEARCH_RADIUS)
            val upper = min(MAX_BPM, center + SEARCH_RADIUS)
            if (upper <= lower) continue
            for (division in 1..4) {
                val step = min(0.25, 15.0 / (span * division))
                val coarse = searchFrequency(search, lower, upper, step, division)
                val refined = refine(valid, max(lower, coarse - step), min(upper, coarse + step), division)
                fits += evaluate(valid, refined, division, evidence)
            }
        }
        if (fits.isEmpty()) return null
        val interpretations = completeMetricalInterpretations(valid, fits, evidence)
        val ordered = interpretations.sortedWith(compareByDescending<Fit> { it.rank }
            .thenBy { abs(it.bpm - initialBpm) }.thenBy { it.division }.thenBy { it.bpm })
        // Task 4.6: the beat level is the tracked beats' (BeatTracker.trackLevel); the estimate is the periodic fit.
        val best = ordered.first()
        val unique = mutableListOf<Fit>()
        for (fit in ordered) {
            if (unique.none { abs(it.bpm - fit.bpm) < 0.15 }) unique += fit
        }
        val alternatives = unique.filter { abs(it.bpm - best.bpm) >= 0.15 }
            .take(3).map { TempoCandidate(it.bpm, it.division, it.confidence) }
        val octaveAmbiguous = alternatives.any {
            val ratio = it.bpm / best.bpm
            (abs(ratio - 0.5) < 0.01 || abs(ratio - 2.0) < 0.02) &&
                it.confidence >= MIN_USABLE_CONFIDENCE && it.confidence >= best.confidence - 0.10
        }
        return TempoEstimate(best.bpm, best.phase, best.division, best.confidence, octaveAmbiguous, alternatives)
    }

    /** A refined grid must not lose an equivalent beat solely at a seed-search boundary. */
    private fun completeMetricalInterpretations(onsets: List<Onset>, fits: List<Fit>, evidence: Double): List<Fit> {
        val seen = mutableSetOf<Pair<Long, Int>>()
        return buildList {
            for (fit in fits) {
                // refine() already rounds BPM to five decimals; canonicalize that precision
                // after multiplying by division to deduplicate the same discovered grid.
                val frequencyKey = round(fit.bpm * fit.division * 100_000).toLong()
                val gridFrequency = frequencyKey / 100_000.0
                for (division in 1..4) {
                    val bpm = gridFrequency / division
                    if (bpm !in MIN_BPM..MAX_BPM || !seen.add(frequencyKey to division)) continue
                    add(evaluate(onsets, bpm, division, evidence))
                }
            }
        }
    }

    /** Weak background events must not turn two dominating attacks into strong evidence. */
    private fun evidence(onsets: List<Onset>): Double {
        val total = onsets.sumOf { it.strength }
        val effectiveCount = total * total / onsets.sumOf { it.strength * it.strength }
        fun quantile(fraction: Double): Double {
            var accumulated = 0.0
            for (onset in onsets) {
                accumulated += onset.strength
                if (accumulated >= total * fraction) return onset.timeSeconds
            }
            return onsets.last().timeSeconds
        }
        val supportedSpan = quantile(0.90) - quantile(0.10)
        return ((effectiveCount - 3) / 12).coerceIn(0.0, 1.0) * (supportedSpan / 8).coerceIn(0.0, 1.0)
    }

    /** Deterministic temporal sampling bounds the search, preserving a strong event per bin. */
    private fun sampleAcrossTime(onsets: List<Onset>): List<Onset> {
        if (onsets.size <= MAX_SEARCH_ONSETS) return onsets
        val first = onsets.first().timeSeconds
        val span = onsets.last().timeSeconds - first
        val buckets = arrayOfNulls<Onset>(MAX_SEARCH_ONSETS)
        for (onset in onsets) {
            val bucket = (((onset.timeSeconds - first) / span) * MAX_SEARCH_ONSETS).toInt().coerceIn(0, MAX_SEARCH_ONSETS - 1)
            if (buckets[bucket] == null || buckets[bucket]!!.strength < onset.strength) buckets[bucket] = onset
        }
        return buckets.filterNotNull()
    }

    /** Complex phase recurrence avoids trigonometric calls for every grid-search step. */
    private fun searchFrequency(onsets: List<Onset>, lower: Double, upper: Double, step: Double, division: Int): Double {
        val count = ceil((upper - lower) / step).toInt().coerceAtLeast(1)
        val actualStep = (upper - lower) / count
        val cosines = DoubleArray(onsets.size)
        val sines = DoubleArray(onsets.size)
        val rotateCos = DoubleArray(onsets.size)
        val rotateSin = DoubleArray(onsets.size)
        onsets.forEachIndexed { index, onset ->
            val angle = TAU * onset.timeSeconds * lower * division / 60
            val increment = TAU * onset.timeSeconds * actualStep * division / 60
            cosines[index] = StrictMath.cos(angle); sines[index] = StrictMath.sin(angle)
            rotateCos[index] = StrictMath.cos(increment); rotateSin[index] = StrictMath.sin(increment)
        }
        var bestBpm = lower
        var best = -1.0
        for (point in 0..count) {
            var real = 0.0; var imaginary = 0.0
            for (index in onsets.indices) {
                real += onsets[index].strength * cosines[index]
                imaginary += onsets[index].strength * sines[index]
                val next = cosines[index] * rotateCos[index] - sines[index] * rotateSin[index]
                sines[index] = sines[index] * rotateCos[index] + cosines[index] * rotateSin[index]
                cosines[index] = next
            }
            val score = real * real + imaginary * imaginary
            if (score > best) { best = score; bestBpm = lower + point * actualStep }
        }
        return bestBpm
    }

    private fun refine(onsets: List<Onset>, lower: Double, upper: Double, division: Int): Double {
        var left = lower; var right = upper
        repeat(24) {
            val first = left + (right - left) / 3
            val second = right - (right - left) / 3
            if (coherence(onsets, first, division) < coherence(onsets, second, division)) left = first else right = second
        }
        return round((left + right) / 2 * 100_000) / 100_000
    }

    private fun coherence(onsets: List<Onset>, bpm: Double, division: Int): Double {
        var real = 0.0; var imaginary = 0.0
        val frequency = TAU * bpm * division / 60
        for (onset in onsets) {
            val angle = onset.timeSeconds * frequency
            real += onset.strength * StrictMath.cos(angle)
            imaginary += onset.strength * StrictMath.sin(angle)
        }
        return real * real + imaginary * imaginary
    }

    private fun evaluate(onsets: List<Onset>, bpm: Double, division: Int, evidence: Double): Fit {
        val period = 60 / bpm / division
        var real = 0.0; var imaginary = 0.0; var totalWeight = 0.0
        for (onset in onsets) {
            val angle = TAU * onset.timeSeconds / period
            real += onset.strength * StrictMath.cos(angle); imaginary += onset.strength * StrictMath.sin(angle)
            totalWeight += onset.strength
        }
        val phase = ((StrictMath.atan2(imaginary, real) / TAU * period) % period + period) % period
        val gridCoherence = (StrictMath.hypot(real, imaginary) / totalWeight).coerceIn(0.0, 1.0)
        var supportedWeight = 0.0
        for (onset in onsets) {
            val residual = abs(onset.timeSeconds - phase - round((onset.timeSeconds - phase) / period) * period)
            if (residual <= 0.020) supportedWeight += onset.strength
        }
        val confidence = (gridCoherence * supportedWeight / totalWeight * evidence).coerceIn(0.0, 1.0)
        val beatCoherence = sqrt(coherence(onsets, bpm, 1)) / totalWeight
        return Fit(bpm, division, phase, beatCoherence.coerceIn(0.0, 1.0), confidence)
    }
}
