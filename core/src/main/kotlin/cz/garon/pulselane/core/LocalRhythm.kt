package cz.garon.pulselane.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Measured local phrasing: recurring cells retain uneven grooves, while
 * contiguous articulated attacks support one-off ornaments. Neither path
 * creates timestamps or substitutes a global or local beat grid. */
internal class LocalRhythm(private val attacks: List<Onset>, private val secondary: Set<Onset>,
                           private val beatAt: (Double) -> Double? = { null }) {
    data class Context(val recurring: Boolean, val figure: Boolean, val run: Boolean)

    private val contextPositions = IntArray(attacks.size) { -1 }
    private val contextAttacks = phraseContext()

    fun at(index: Int): Context {
        val original = measure(attacks, index)
        val position = contextPositions[index]
        if (position < 0 || contextAttacks.size == attacks.size) return original
        val supported = measure(contextAttacks, position)
        // A weak event can be a real part of a groove. Never revoke evidence
        // from the complete sequence just because the second view omits it.
        return Context(original.recurring || supported.recurring,
            original.figure || supported.figure, original.run || supported.run)
    }

    /** Keep quiet clear attacks, loud soft fronts and confirmed muffled strikes.
     * Only a simultaneously weak AND poorly defined event is absent from this
     * additional view. It remains an ordinary candidate at its original index.
     * Local peak contrast is gain-invariant and cannot borrow from a distant chorus. */
    private fun phraseContext(): List<Onset> {
        val valid = attacks.indices.filter {
            attacks[it].timeSeconds.isFinite() && attacks[it].strength.isFinite() && attacks[it].strength > 0
        }
        val peaks = java.util.ArrayDeque<Int>()
        val result = ArrayList<Onset>(valid.size)
        var right = 0
        for (index in valid) {
            val onset = attacks[index]
            while (right < valid.size && attacks[valid[right]].timeSeconds <= onset.timeSeconds + .46) {
                val next = valid[right++]
                while (peaks.isNotEmpty() && attacks[peaks.peekLast()].strength <= attacks[next].strength) peaks.removeLast()
                peaks.addLast(next)
            }
            while (peaks.isNotEmpty() && attacks[peaks.peekFirst()].timeSeconds < onset.timeSeconds - .46) peaks.removeFirst()
            val peak = attacks[peaks.peekFirst()].strength
            if (onset.strength >= peak * .35 || articulation(onset) >= .30) {
                contextPositions[index] = result.size
                result += onset
            }
        }
        return result
    }

    private fun measure(attacks: List<Onset>, index: Int): Context {
        val run = articulatedRun(attacks, index)
        for (size in 2..4) {
            if (index < size || index + size >= attacks.size) continue
            val before = attacks[index].timeSeconds - attacks[index - size].timeSeconds
            val after = attacks[index + size].timeSeconds - attacks[index].timeSeconds
            if (before !in .24..1.6 || after !in .24..1.6) continue
            val scale = after / before
            if (scale !in .80..1.25) continue
            // The same metrical role must exist on both sides in the same layer.
            // Nearby repeated loud kicks must not certify an isolated weak event.
            val anchors = listOf(attacks[index - size], attacks[index], attacks[index + size])
            val loudest = anchors.maxOf { it.strength }
            if (!loudest.isFinite() || loudest <= 0 || anchors.any {
                    !it.strength.isFinite() || it.strength < loudest * .5 || (it in secondary) != (attacks[index] in secondary)
                }) continue
            var shortest = Double.POSITIVE_INFINITY
            var longest = 0.0
            var matches = true
            for (offset in 0 until size) {
                val a = attacks[index - size + offset]
                val b = attacks[index + offset]
                val left = attacks[index - size + offset + 1].timeSeconds - a.timeSeconds
                val right = attacks[index + offset + 1].timeSeconds - b.timeSeconds
                if (left !in .065.. .9 || right !in .065.. .9 || (a in secondary) != (b in secondary) ||
                    abs(right - left * scale) > max(.012, min(.035, left * scale * .08))) {
                    matches = false
                    break
                }
                shortest = min(shortest, min(left, right))
                longest = max(longest, max(left, right))
            }
            if (matches) {
                // After release F: a run of half beats is a figure at any tempo (eighths at 125 BPM last 240 ms); faster runs as before.
                val limit = beatAt(attacks[index].timeSeconds)?.let { max(.225, .55 * it) } ?: .225
                val figure = shortest <= limit || (shortest <= .30 && longest >= shortest * 1.28)
                return Context(recurring = true, figure = figure, run = run)
            }
        }
        return Context(recurring = false, figure = false, run = run)
    }

    /** A run must contain this attack and two consecutive short intervals.
     * Separated close pairs cannot borrow one another's evidence across a rest.
     * Relative acoustic support permits a softer legato note within a clear phrase,
     * while a strong spectral fluctuation alone does not certify a whole fast run. */
    private fun articulatedRun(attacks: List<Onset>, index: Int): Boolean {
        for (start in (index - 2).coerceAtLeast(0)..min(index, attacks.size - 3)) {
            val notes = attacks.subList(start, start + 3)
            if (notes.zipWithNext().any { (a, b) ->
                    val gap = b.timeSeconds - a.timeSeconds
                    !gap.isFinite() || gap < .085 - 1e-9 || gap > .230 + 1e-9
                }) continue
            val peak = notes.maxOf { it.strength }
            if (!peak.isFinite() || peak <= 0 || notes.any { !it.strength.isFinite() || it.strength <= 0 }) continue
            val support = notes.map { it.strength / peak * articulation(it) }
            if (support.min() >= .18 && support.average() >= .30) return true
        }
        return false
    }

    companion object {
        /** A spacing hint, not an audibility probability or an onset rejection rule.
         * Confirmed waveform recurrence is independent evidence for muffled strikes. */
        fun articulation(onset: Onset): Double {
            val raw = onset.definition
            val definition = when {
                raw == null -> .5
                !raw.isFinite() -> 0.0
                else -> raw.coerceIn(0.0, 1.0)
            }
            return .1 + .9 * if (onset.recurringStrike) max(.68, definition) else definition
        }
    }

}
