package cz.garon.pulselane.core

import java.util.Arrays
import kotlin.math.*

/** Local spectral contrast with energy confirmation for newly recovered weak attacks. */
internal object OnsetDetector {
    enum class Gate { LOCAL_CONTRAST, RMS_FLOOR, WEAK_WITHOUT_RISE, WEAK_NO_HISTORY, WEAK_ENERGY_CONTRAST, CANDIDATE_BEFORE_MERGE }

    /** Optional diagnostics; local salience never becomes the chart's accent strength. */
    data class Trace(
        val sourceFrame: Int,
        val refinedFrame: Int,
        val rawFlux: Double,
        val globalAccentStrength: Double,
        val localSalience: Double,
        val medianFlux: Double,
        val sigmaFlux: Double,
        val localScale: Double,
        val threshold: Double,
        val legacyThresholdsPass: Boolean?,
        val nearbyRmsPeak: Double?,
        val positiveEnergyRise: Double?,
        val baselineRms: Double?,
        val sigmaRms: Double?,
        val attackRms: Double?,
        val gate: Gate,
    )

    private const val FLUX_FLOOR = 1e-7
    private const val RMS_FLOOR = 3e-5
    private const val GUARD_FRAMES = 2
    private const val MERGE_SECONDS = .09
    private const val MAD_SCALE = 1.4826
    private class Statistics(var median: Double = 0.0, var sigma: Double = 0.0, var q90: Double = 0.0)
    private data class Candidate(val time: Double, val rawFlux: Double, val sourceFrame: Int)
    // Created only with explicitly enabled diagnostics. No per-maximum closure/boxed
    // mutable state is needed by the normal detector path.
    private class TraceState(
        val sourceFrame: Int, val rawFlux: Double, val accent: Double, val salience: Double,
        val median: Double, val sigma: Double, val scale: Double, val threshold: Double,
        val output: (Trace) -> Unit,
    ) {
        var refinedFrame = sourceFrame
        var legacyPass: Boolean? = null
        var rmsPeak: Double? = null
        var positiveRise: Double? = null
        var baselineRms: Double? = null
        var sigmaRms: Double? = null
        var attackRms: Double? = null
        fun emit(gate: Gate) = output(Trace(sourceFrame, refinedFrame, rawFlux, accent,
            salience, median, sigma, scale, threshold, legacyPass, rmsPeak, positiveRise,
            baselineRms, sigmaRms, attackRms, gate))
    }

    fun detect(
        flux: DoubleArray,
        attackEnergy: DoubleArray,
        step: Double,
        duration: Double,
        trace: ((Trace) -> Unit)? = null,
        /** Task 4.1: the steepest rise between two coarse frames on a fine grid, as a time; null keeps frame timing. */
        fineRise: ((firstFrame: Int, lastFrame: Int) -> Double?)? = null,
    ): List<Onset> {
        require(flux.size == attackEnergy.size)
        require(step.isFinite() && step > 0 && duration.isFinite() && duration >= 0)
        require(flux.all { it.isFinite() && it >= 0 })
        require(attackEnergy.all { it.isFinite() && it >= 0 })
        if (flux.isEmpty() || duration == 0.0) return emptyList()
        val globalPeak = flux.maxOrNull() ?: return emptyList()
        if (globalPeak <= FLUX_FLOOR) return emptyList()

        val radius = max(2, (.350 / step).roundToInt()).coerceAtMost(flux.size)
        val search = max(1, (.045 / step).roundToInt()).coerceAtMost(flux.size)
        val historyFar = floor(.180 / step).toInt().coerceAtMost(flux.size)
        val historyNear = ceil(.030 / step).toInt().coerceAtLeast(1)
        val attackLookAhead = floor(.035 / step).toInt().coerceAtMost(flux.size)
        val capacity = min(flux.size.toLong(), 2L * radius + 1).toInt()
        val scratch = DoubleArray(capacity)
        val deviations = DoubleArray(capacity)
        val fluxStats = Statistics()
        val energyStats = Statistics()
        val candidates = mutableListOf<Candidate>()

        for (i in flux.indices) {
            // Same asymmetric plateau convention as the production detector.
            if (i > 0 && flux[i] < flux[i - 1]) continue
            if (i < flux.lastIndex && flux[i] <= flux[i + 1]) continue
            val first = max(0, i - radius)
            val last = min(flux.lastIndex, i + radius)
            var count = 0
            for (j in first..last) if (abs(j - i) > GUARD_FRAMES) scratch[count++] = flux[j]
            summarize(scratch, deviations, count, fluxStats)
            // Fewer than eight available references still use their actual distribution;
            // empty references explicitly have median/MAD/q90 zero, never padded values.
            val localScale = maxOf(fluxStats.q90, fluxStats.median + 3 * fluxStats.sigma, FLUX_FLOOR)
            val threshold = max(max(1.8 * fluxStats.median, fluxStats.median + 6 * fluxStats.sigma),
                max(fluxStats.median + .10 * localScale, FLUX_FLOOR))
            val salience = max(0.0, flux[i] - fluxStats.median) / localScale
            val accent = (flux[i] / globalPeak).coerceIn(0.0, 1.0)
            var refined = i
            val debug = if (trace == null) null else TraceState(i, flux[i], accent, salience,
                fluxStats.median, fluxStats.sigma, localScale, threshold, trace)
            count = 0
            for (j in first..last) scratch[count++] = flux[j]
            Arrays.sort(scratch, 0, count)
            // Preserve the exact old upper-median rule only for this legacy gate.
            val oldMedian = scratch[count / 2]
            val oldThresholdsPass = flux[i] >= globalPeak * .025 && flux[i] > 1.8 * oldMedian + globalPeak * .018
            debug?.legacyPass = oldThresholdsPass
            // D: preserve already-strong legacy candidates; local contrast only rescues weak ones.
            if (!oldThresholdsPass && flux[i] <= threshold) { debug?.emit(Gate.LOCAL_CONTRAST); continue }

            val searchFirst = max(0, i - search)
            val searchLast = min(attackEnergy.lastIndex, i + search)
            var nearbyPeak = 0.0
            var bestRise = 0.0
            for (j in searchFirst..searchLast) {
                nearbyPeak = max(nearbyPeak, attackEnergy[j])
                // No invented prior RMS for frame zero. If no measured positive rise
                // exists, strong candidates retain spectral timing; weak candidates cannot confirm it.
                if (j == 0) continue
                val rise = attackEnergy[j] - attackEnergy[j - 1]
                if (rise > bestRise) { bestRise = rise; refined = j }
            }
            debug?.refinedFrame = refined
            debug?.rmsPeak = nearbyPeak
            debug?.positiveRise = bestRise
            if (nearbyPeak <= RMS_FLOOR) { debug?.emit(Gate.RMS_FLOOR); continue }

            if (!oldThresholdsPass) {
                if (bestRise <= 0) { debug?.emit(Gate.WEAK_WITHOUT_RISE); continue }
                // Frame zero is a half-padded RMS window, not measured pre-attack history.
                val historyFirst = max(1, refined - historyFar)
                val historyLast = refined - historyNear
                if (historyLast < historyFirst) { debug?.emit(Gate.WEAK_NO_HISTORY); continue }
                count = 0
                for (j in historyFirst..historyLast) scratch[count++] = attackEnergy[j]
                summarize(scratch, deviations, count, energyStats)
                var attackPeak = 0.0
                for (j in refined..min(attackEnergy.lastIndex, refined + attackLookAhead)) {
                    attackPeak = max(attackPeak, attackEnergy[j])
                }
                debug?.baselineRms = energyStats.median
                debug?.sigmaRms = energyStats.sigma
                debug?.attackRms = attackPeak
                val energyThreshold = maxOf(RMS_FLOOR, 1.15 * energyStats.median, energyStats.median + 4 * energyStats.sigma)
                if (attackPeak <= energyThreshold) { debug?.emit(Gate.WEAK_ENERGY_CONTRAST); continue }
            }

            // The coarse refinement still gates weak candidates; the time comes from the fine envelope when given.
            val time = ((fineRise?.invoke(searchFirst, searchLast)) ?: (refined * step)).coerceIn(0.0, max(0.0, duration - .001))
            candidates += Candidate(time, flux[i], i)
            debug?.emit(Gate.CANDIDATE_BEFORE_MERGE)
        }

        // Refinement can reorder neighboring spectral maxima; sort before 90ms merging.
        val ordered = candidates.sortedWith(compareBy<Candidate> { it.time }
            .thenByDescending { it.rawFlux }.thenBy { it.sourceFrame })
        val kept = mutableListOf<Candidate>()
        for (candidate in ordered) {
            val previous = kept.lastOrNull()
            if (previous != null && candidate.time - previous.time < MERGE_SECONDS) {
                // Equal flux keeps the earlier time, with source-frame order as final tie.
                if (candidate.rawFlux > previous.rawFlux) kept[kept.lastIndex] = candidate
            } else kept += candidate
        }
        return kept.map { Onset(it.time, (it.rawFlux / globalPeak).coerceIn(0.0, 1.0)) }
    }

    /** Lower quantiles: sorted[floor(p*(n-1))], including the median at p=.5. */
    private fun summarize(values: DoubleArray, deviations: DoubleArray, count: Int, out: Statistics) {
        if (count == 0) { out.median = 0.0; out.sigma = 0.0; out.q90 = 0.0; return }
        Arrays.sort(values, 0, count)
        out.median = values[(count - 1) / 2]
        out.q90 = values[floor(.9 * (count - 1)).toInt()]
        for (i in 0 until count) deviations[i] = abs(values[i] - out.median)
        Arrays.sort(deviations, 0, count)
        out.sigma = MAD_SCALE * deviations[(count - 1) / 2]
    }
}
