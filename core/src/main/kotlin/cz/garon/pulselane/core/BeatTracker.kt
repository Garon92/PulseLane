package cz.garon.pulselane.core

import kotlin.math.*

/**
 * Task 4.6: beats followed through the song by dynamic programming over the primary onsets (Ellis 2007, "Beat
 * tracking by dynamic programming"), so a drifting or changing tempo keeps its beats; the tempo estimate only gives
 * the expected period. The beats maximise the onset strength they land on (each attack spread by a Gaussian of a
 * 32nd of the period) minus tightness times the squared natural logarithm of interval / period for every
 * interval. A beat with an attack within
 * [SNAP] takes the attack's time, otherwise it lies between attacks at the period. Leading and trailing beats
 * without an attack within [SUPPORT] are dropped. Each beat's confidence is the share of the beats around it
 * ([CONTEXT] on each side) that have such an attack; the attacks that support beats may come from every layer. [trackLevel] also decides the metrical level from the beats.
 *
 * The tracker neither creates nor moves onsets.
 */
object BeatTracker {
    const val TIGHTNESS = 10.0
    /** An attack this close to a beat supports it. */
    const val SUPPORT = .035
    /** Resolution of the onset curve. */
    private const val STEP = .005
    /** An attack this close to a tracked beat gives it its exact time. */
    private const val SNAP = .010
    private const val CONTEXT = 4
    /** Tracked beats in one stretch whose louder half the level rule keeps. */
    private const val SECTION = 32
    /** Kept beats with an attack at least this often, so a sparse song cannot halve its tempo on empty beats. */
    private const val KEPT_ON_ATTACK = .5
    /** Passed-over beats are filler when their mean loudest attack is at most this share of the kept beats'. */
    private const val FILLER = .60
    /** At least this share of the recurring strikes (kick drums, sampled snares) must stay on the kept beats... */
    private const val STRIKES_KEPT = .50
    /** ...when the song has at least this many. */
    private const val MIN_STRIKES = 8
    /** No beat slower than this. */
    private const val MIN_BEAT_BPM = 50.0

    /**
     * Task 4.6: [track] with the metrical level decided from the tracked beats. Every second beat is the beat, and
     * the beats are tracked again at twice the period (at most twice), when in each stretch of [SECTION] beats the
     * louder half on average is kept and over the song the beats passed over are filler: their mean loudest attack
     * at most [FILLER] of the kept beats' mean, at least [STRIKES_KEPT] of the
     * recurring strikes on kept beats, and at least [KEPT_ON_ATTACK] of the kept beats on an attack. The mean, not
     * the median as in the tempo estimate: in a sparse song more than half of the passed beats are empty, so their
     * median is zero whatever the rest. The stretches keep a phase slip of the tracked beats from mixing the halves.
     * This is the only rule for the metrical level; the tempo estimate is the densest regular grid it starts from.
     * Without the strike rule a kick that the onset strength underrates would halve the tempo to the snare alone.
     */
    fun trackLevel(onsets: List<Onset>, durationSeconds: Double, bpm: Double, support: List<Onset> = onsets): List<Beat> {
        var tempo = bpm
        var beats = track(onsets, durationSeconds, tempo, support = support)
        repeat(2) {
            if (tempo / 2 < MIN_BEAT_BPM || !everySecond(onsets, beats)) return beats
            tempo /= 2
            beats = track(onsets, durationSeconds, tempo, support = support)
        }
        return beats
    }

    internal fun everySecond(onsets: List<Onset>, beats: List<Beat>): Boolean {
        if (beats.size < 2 * SECTION) return false
        val attacks = onsets.filter { it.timeSeconds.isFinite() && it.strength.isFinite() && it.strength > 0 }.sortedBy { it.timeSeconds }
        val loudest = DoubleArray(beats.size)
        val strike = DoubleArray(beats.size)
        var first = 0
        for ((index, beat) in beats.withIndex()) {
            while (first < attacks.size && attacks[first].timeSeconds < beat.timeSeconds - SUPPORT) first++
            var k = first
            while (k < attacks.size && attacks[k].timeSeconds <= beat.timeSeconds + SUPPORT) {
                loudest[index] = max(loudest[index], attacks[k].strength)
                if (attacks[k].recurringStrike) strike[index] = max(strike[index], attacks[k].strength)
                k++
            }
        }
        var kept = 0.0
        var keptCount = 0
        var keptOnAttack = 0
        var passed = 0.0
        var passedCount = 0
        var strikesKept = 0.0
        var strikesAll = 0.0
        var strikeCount = 0
        for (start in beats.indices step SECTION) {
            val section = start until min(beats.size, start + SECTION)
            val sums = DoubleArray(2)
            val counts = IntArray(2)
            for (i in section) { sums[i % 2] += loudest[i]; counts[i % 2]++ }
            val parity = if (counts[1] == 0 || sums[0] / counts[0] >= sums[1] / counts[1]) 0 else 1
            for (i in section) {
                if (i % 2 == parity) {
                    kept += loudest[i]; keptCount++; strikesKept += strike[i]
                    if (loudest[i] > 0) keptOnAttack++
                } else { passed += loudest[i]; passedCount++ }
                strikesAll += strike[i]
                if (strike[i] > 0) strikeCount++
            }
        }
        if (keptCount == 0 || passedCount == 0 || kept <= 0) return false
        if (passed / passedCount > FILLER * kept / keptCount) return false
        if (strikeCount >= MIN_STRIKES && strikesKept < STRIKES_KEPT * strikesAll) return false
        return keptOnAttack >= KEPT_ON_ATTACK * keptCount
    }

    fun track(onsets: List<Onset>, durationSeconds: Double, bpm: Double, tightness: Double = TIGHTNESS,
              support: List<Onset> = onsets): List<Beat> {
        if (!(bpm >= 30 && bpm <= 300) || !durationSeconds.isFinite() || durationSeconds <= 0) return emptyList()
        val attacks = onsets.filter {
            it.timeSeconds.isFinite() && it.strength.isFinite() && it.strength > 0 && it.timeSeconds >= 0 && it.timeSeconds <= durationSeconds
        }.sortedBy { it.timeSeconds }
        if (attacks.size < 4) return emptyList()
        val period = 60 / bpm / STEP
        val sigma = period / 32
        val size = (durationSeconds / STEP).toInt() + 1
        val score = DoubleArray(size)
        for (attack in attacks) {
            val center = attack.timeSeconds / STEP
            for (i in max(0, ceil(center - 3 * sigma).toInt())..min(size - 1, floor(center + 3 * sigma).toInt())) {
                val d = (i - center) / sigma
                score[i] += attack.strength * StrictMath.exp(-.5 * d * d)
            }
        }
        val shortest = max(1, round(period / 2).toInt())
        val longest = max(shortest, round(2 * period).toInt())
        val cost = DoubleArray(longest + 1) { d ->
            if (d < shortest) 0.0 else StrictMath.log(d / period).let { tightness * it * it }
        }
        val total = DoubleArray(size)
        val back = IntArray(size) { -1 }
        // Chains start at the first attack worth a beat, not in the silence before it.
        val threshold = .01 * (score.maxOrNull() ?: 0.0)
        var started = false
        for (i in 0 until size) {
            if (!started) {
                total[i] = score[i]
                started = score[i] >= threshold
                continue
            }
            var best = Double.NEGATIVE_INFINITY
            var from = -1
            var j = i - shortest
            val farthest = max(0, i - longest)
            while (j >= farthest) {
                val candidate = total[j] - cost[i - j]
                if (candidate > best) { best = candidate; from = j }
                j--
            }
            total[i] = if (from < 0) score[i] else score[i] + best
            back[i] = from
        }
        // The chain ends at the best total in the last two periods.
        val tail = max(0, size - longest)
        var end = tail
        for (i in tail until size) if (total[i] > total[end]) end = i
        val bins = mutableListOf<Int>()
        var bin = end
        while (bin >= 0) { bins += bin; bin = back[bin] }
        bins.reverse()
        var first = 0
        val times = bins.map { b ->
            val time = b * STEP
            while (first < attacks.size && attacks[first].timeSeconds < time - SNAP) first++
            var nearest: Onset? = null
            var k = first
            while (k < attacks.size && attacks[k].timeSeconds <= time + SNAP) {
                if (nearest == null || attacks[k].strength > nearest.strength) nearest = attacks[k]
                k++
            }
            nearest?.timeSeconds ?: time
        }
        // Task 4.6: any layer's attack supports a beat (a sparse song's bass or melody too); only the primary onsets
        // place the beats and decide their level.
        val supports = support.map { it.timeSeconds }.filter { it.isFinite() }.sorted()
        first = 0
        val supported = times.map { time ->
            while (first < supports.size && supports[first] < time - SUPPORT) first++
            first < supports.size && supports[first] <= time + SUPPORT
        }
        val from = supported.indexOf(true)
        if (from < 0) return emptyList()
        val to = supported.lastIndexOf(true)
        return (from..to).map { index ->
            val window = max(from, index - CONTEXT)..min(to, index + CONTEXT)
            Beat(times[index], window.count { supported[it] }.toDouble() / (window.last - window.first + 1))
        }
    }
}
