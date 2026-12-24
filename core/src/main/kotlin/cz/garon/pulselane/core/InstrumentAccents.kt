package cz.garon.pulselane.core

import kotlin.math.*

/** Repeated strikes in a mix. Keep a band's audible front when the same sound recurs,
 * even if a piano, a voice, or another drum reaches its loudest point nearby. */
internal object InstrumentAccents {
    private data class Strike(val time: Double, val strength: Double, val signature: FloatArray)

    private class BandFilter(rate: Int, bass: Boolean) {
        private val upper = 1 - StrictMath.exp(-2 * PI * (if (bass) 155 else 3200) / rate)
        private val lower = 1 - StrictMath.exp(-2 * PI * (if (bass) 38 else 680) / rate)
        private var low = 0.0
        private var smooth = 0.0
        private var background = 0.0

        fun sample(input: Double): Double {
            low += upper * (input - low)
            smooth += upper * (low - smooth)
            background += lower * (smooth - background)
            return smooth - background
        }
    }

    /** Run at 4 ms independently of the longer FFT. The wave signature is aligned to the
     * first strong excursion for comparison; note time is measured from the leading edge. */
    fun find(pcm: FloatArray, rate: Int, bass: Boolean): List<Onset> {
        val hop = max(1, (rate * .004).roundToInt())
        val blocks = pcm.size / hop
        if (blocks < 40) return emptyList()
        val filter = BandFilter(rate, bass)
        val continuity = if (bass) BassContinuity(pcm, rate) else null
        val energy = DoubleArray(blocks)
        val full = DoubleArray(blocks)
        for (b in 0 until blocks) {
            var sum = 0.0
            var total = 0.0
            for (i in b * hop until (b + 1) * hop) {
                val x = pcm[i].toDouble()
                val y = filter.sample(x)
                sum += y * y
                total += x * x
            }
            energy[b] = sqrt(sum / hop)
            full[b] = sqrt(total / hop)
        }
        val rise = DoubleArray(blocks)
        for (i in 6 until blocks) rise[i] = energy[i] - (energy[i - 5] + energy[i - 4] + energy[i - 3]) / 3
        val peak = rise.maxOrNull() ?: return emptyList()
        if (peak < .0001) return emptyList()
        val stride = max(1, rate / (if (bass) 1550 else 4500))
        val signatureSize = max(16, (.055 * rate / stride).roundToInt())
        val window = FloatArray(4 * hop + signatureSize * stride)
        val peaks = mutableListOf<Strike>()
        for (i in 9 until blocks - 22) {
            val r = rise[i]
            if (r < peak * .075 || r < energy[i] * .39 || (-2..2).any { off -> rise[i + off] > r }) continue
            if (bass) {
                // Four milliseconds is shorter than a bass carrier cycle. Its RMS
                // and repeating waveform alone can falsely certify a held chord.
                // Require a rise of the longer power envelope as well; retain the
                // original short-window edge for the timestamp of real strikes.
                val before = (max(0, i - 22)..i - 3).map { energy[it] * energy[it] }.average()
                val after = (i..i + 19).sumOf { energy[it] * energy[it] } / 20
                if (after <= before * 1.8) continue
            }
            val localLevel = (max(0, i - 90)..min(blocks - 1, i + 90) step 3).maxOf { full[it] }
            if (r < localLevel * (if (bass) .095 else .085)) continue
            val baseline = (i - 8..i - 3).minOf { energy[it] }
            val edge = baseline + (energy[i] - baseline) * .22
            var start = i
            while (start > i - 8 && energy[start - 1] > edge) start--
            val time = (start + .5) * hop / rate
            if (continuity?.continuesAt(time) == true) continue
            // Re-filter just this short window. A full-length copy per band is expensive
            // on a phone importing several songs. Warm up the filter from real earlier PCM.
            val offset = i * hop
            if (offset + window.size > pcm.size) continue
            val localFilter = BandFilter(rate, bass)
            for (j in max(0, offset - rate / 16) until offset) localFilter.sample(pcm[j].toDouble())
            for (j in window.indices) window[j] = localFilter.sample(pcm[offset + j].toDouble()).toFloat()
            val strongest = (0 until 4 * hop).maxBy { abs(window[it]) }

            // A sub-band filter leaks strong sounds outside its passband. E.g., a repeated
            // sung vowel can otherwise masquerade as a kick AND a snare. Count significant
            // alternations with hysteresis so small ripples cannot turn bass into treble.
            val end = strongest + signatureSize * stride
            val threshold = .10 * abs(window[strongest])
            var sign = 0
            var crossings = 0
            for (j in strongest until end) {
                val next = when {
                    window[j] > threshold -> 1
                    window[j] < -threshold -> -1
                    else -> continue
                }
                if (sign != 0 && next != sign) crossings++
                sign = next
            }
            val hz = crossings * rate.toDouble() / (2 * (end - strongest))
            if (bass && hz !in 25.0..148.0 || !bass && hz < 560.0) continue
            val shape = FloatArray(signatureSize) { window[strongest + it * stride] }
            val norm = sqrt(shape.sumOf { it.toDouble() * it })
            if (norm <= 1e-6) continue
            for (j in shape.indices) shape[j] = (shape[j] / norm).toFloat()
            val strike = Strike(time, r / peak, shape)
            if (peaks.isEmpty() || time - peaks.last().time >= .085) peaks += strike
            else if (strike.strength > peaks.last().strength) peaks[peaks.lastIndex] = strike
        }
        val result = mutableListOf<Onset>()
        var first = 0
        for ((index,event) in peaks.withIndex()) {
            while (event.time - peaks[first].time > 12) first++
            var matches = 0
            var previousMatch = Double.NEGATIVE_INFINITY
            for (j in first until peaks.size) {
                val other = peaks[j]
                if (other.time - event.time > 12) break
                if (index == j || abs(event.time - other.time) < .17 || other.time - previousMatch < .17) continue
                var similarity = 0.0
                for (b in event.signature.indices) similarity += event.signature[b] * other.signature[b]
                if (abs(similarity) < (if (bass) .89 else .81)) continue
                previousMatch = other.time
                if (++matches >= 2) {
                    result += Onset(event.time, sqrt(event.strength), definition = .86, recurringStrike = true)
                    break
                }
            }
        }
        return result
    }

    /** Assign at most one acoustic front per broadband detection. Missing verified accents
     * remain available to the upper difficulties through the percussion layer. Since analysis v27 a confirmed
     * detection keeps its own time and is dated at its audible entry like any other (AttackTiming.align): moving it
     * to the strike's time made 4.8 % of the primary onsets unstable under a shift of a few samples, and mixing the
     * two timings decided figures by a few ms. */
    fun confirm(events: List<Onset>, strikes: List<Onset>): List<Onset> {
        if (strikes.isEmpty()) return events
        var first = 0
        return events.map { event ->
            while (first < strikes.size && strikes[first].timeSeconds < event.timeSeconds - .046) first++
            var best: Onset? = null
            for (j in first until strikes.size) {
                val strike = strikes[j]
                if (strike.timeSeconds > event.timeSeconds + .035) break
                if (best == null || abs(strike.timeSeconds - event.timeSeconds) < abs(best.timeSeconds - event.timeSeconds))
                    best = strike
            }
            if (best == null) event else event.copy(recurringStrike = true)
        }
    }

    fun subdivisions(main: List<Onset>, highs: List<Onset>, strikes: List<Onset>): List<Onset> {
        var first = 0
        val kept = mutableListOf<Onset>()
        for (event in (highs + strikes).sortedBy { it.timeSeconds }) {
            while (first < main.size && main[first].timeSeconds < event.timeSeconds - .085) first++
            if (first < main.size && main[first].timeSeconds <= event.timeSeconds + .085) continue
            val last = kept.lastOrNull()
            if (last == null || event.timeSeconds - last.timeSeconds >= .085) kept += event
            else if (event.strength > last.strength) kept[kept.lastIndex] = event
        }
        return kept
    }
}
