package cz.garon.pulselane.core

import kotlin.math.abs

/**
 * Task 6.6, first step: one plan for the lanes and thumbs of the selected notes, in place of the comfort rules and the
 * hand pass that used to move lanes one after another. Dynamic programming over every event's options (a single note in
 * a lane, played by a thumb that reaches it: the left thumb the left and middle lane, the right thumb the middle and right
 * one; or a double hit on a pair of lanes with both thumbs) and the two events before it, with the lowest total cost of:
 * - the music's wish ([MusicLanes.Desire]): its weight for every lane away from the lane it asks for, [HELD] for the lane
 *   of a ringing held tone;
 * - comfort: [REPEAT] for a lane played again within [REUSE] s, [SAME_THUMB] for one thumb twice in a row;
 * - [DROP] for a double hit played as a single note.
 * A thumb plays again only after its recovery (a path that cannot keep this pays [BLOCKED] for it, so a plan always
 * exists; the playability pass after the gestures still repairs), and a double hit needs both thumbs recovered before and
 * after it. Ties go to the earlier option, so the plan is deterministic.
 *
 * Fourth step: a hold ([Event.holdEnd]) keeps its thumb until it ends and the release after it, and its lane until it
 * ends; the plan gives the other notes meanwhile to the other thumb and the other lanes, and prefers an edge for a hold
 * ([CENTRE_HOLD]). The state carries the option of the latest hold for this.
 *
 * Second step: every lane should carry [MIN_SHARE] to [MAX_SHARE] of the notes (a chart of at least [BALANCE_NOTES]
 * notes; fewer have no meaningful shares). A plan with a lane outside that range is
 * planned again with a price per note on the crowded lane and a discount on the thin one, each raised in proportion to how
 * far its share lies outside the range ([BALANCE_GAIN] per unit of share), for at most [BALANCE_ROUNDS] rounds, until the
 * shares fit; a lane inside the range keeps its price, and a plan that already fits is never touched. Notes that cost the
 * same move together, so a round can overshoot: the plan whose shares lie least outside the range is kept.
 */
internal object LanePlanner {
    const val REUSE = .25
    const val REPEAT = 2.0
    const val HELD = 2.0
    const val DROP = 3.0
    const val SAME_THUMB = .05
    const val MIN_SHARE = .28
    const val MAX_SHARE = .38
    const val BALANCE_GAIN = .6
    const val BALANCE_ROUNDS = 16
    const val BALANCE_NOTES = 40
    private const val BLOCKED = 1e6

    /**
     * One distinct note time: the lane the music asks for and how much it cares, a lane to leave free (-1 none), whether
     * it is a double hit with [second] as the lane it adds, and where it is a hold, when the hold ends ([holdEnd]).
     */
    class Event(val time: Double, val desired: Int, val weight: Double, val avoid: Int = -1, val chord: Boolean = false,
                val second: Int = -1, val holdEnd: Double = Double.NaN)

    /** Task 6.6: a hold in the centre is harder to read than one at an edge (as the hold pass used to prefer). */
    const val CENTRE_HOLD = .5

    // Options: a single note in lane 0 (left thumb), lane 1 (left), lane 1 (right), lane 2 (right); double hits on 0+1,
    // 1+2 and 0+2. Thumbs as bits: 1 left, 2 right.
    private val lanesOf = arrayOf(intArrayOf(0), intArrayOf(1), intArrayOf(1), intArrayOf(2), intArrayOf(0, 1), intArrayOf(1, 2), intArrayOf(0, 2))
    private val thumbsOf = intArrayOf(1, 1, 2, 2, 3, 3, 3)
    private const val OPTIONS = 7
    private const val NONE = OPTIONS

    /**
     * The lanes of each event (one, or two for a double hit), for [events] sorted by time and thumbs of [recovery] s; with
     * [balance] the lane shares are kept in range.
     */
    fun plan(events: List<Event>, recovery: Double, balance: Boolean = true): List<IntArray> {
        val bias = DoubleArray(3)
        var plan = planOnce(events, recovery, bias)
        if (!balance) return plan
        var best = plan
        var bestOutside = Double.POSITIVE_INFINITY
        for (round in 0..BALANCE_ROUNDS) {
            val counts = IntArray(3)
            for (lanes in plan) for (lane in lanes) counts[lane]++
            val total = counts.sum()
            if (total < BALANCE_NOTES) return plan
            val outside = DoubleArray(3) { lane -> (counts[lane].toDouble() / total).let { it - it.coerceIn(MIN_SHARE, MAX_SHARE) } }
            val sum = outside.sumOf { kotlin.math.abs(it) }
            if (sum < bestOutside - 1e-12) { best = plan; bestOutside = sum }
            if (sum == 0.0 || round == BALANCE_ROUNDS) break
            for (lane in 0..2) bias[lane] += BALANCE_GAIN * outside[lane]
            plan = planOnce(events, recovery, bias)
        }
        return best
    }

    private fun planOnce(events: List<Event>, recovery: Double, bias: DoubleArray): List<IntArray> {
        val n = events.size
        if (n == 0) return emptyList()
        val size = OPTIONS + 1
        fun allowed(i: Int, o: Int): Boolean {
            if (!events[i].holdEnd.isNaN()) return o < 4
            if (o < 4) return true
            if (!events[i].chord) return false
            val before = if (i > 0) events[i].time - events[i - 1].time else Double.POSITIVE_INFINITY
            val after = if (i + 1 < n) events[i + 1].time - events[i].time else Double.POSITIVE_INFINITY
            return before >= recovery - 1e-9 && after >= recovery - 1e-9
        }
        fun own(i: Int, o: Int): Double {
            val e = events[i]
            val lanes = lanesOf[o]
            var cost = if (e.avoid in lanes) HELD else 0.0
            for (lane in lanes) cost += bias[lane]
            if (!e.holdEnd.isNaN() && lanes[0] == 1) cost += CENTRE_HOLD
            cost += if (o < 4) e.weight * abs(lanes[0] - e.desired) + (if (e.chord) DROP else 0.0) else {
                val wanted = setOf(e.desired, e.second)
                when {
                    lanes.toSet() == wanted -> 0.0
                    e.desired in lanes -> e.weight * .5
                    else -> e.weight
                }
            }
            return cost
        }
        // The state after an event: the options at it and at the event before, and the option at the latest hold so far
        // (only tracked when the song has holds).
        val holds = events.any { !it.holdEnd.isNaN() }
        val hs = if (holds) size else 1
        val latestHold = IntArray(n) { -1 }
        for (i in 1 until n) latestHold[i] = if (!events[i - 1].holdEnd.isNaN()) i - 1 else latestHold[i - 1]
        val inf = Double.POSITIVE_INFINITY
        var cost = Array(size) { Array(OPTIONS) { DoubleArray(hs) { inf } } }
        val back = Array(n) { Array(OPTIONS) { Array(OPTIONS) { IntArray(hs) { -1 } } } }
        for (o in 0 until OPTIONS) if (allowed(0, o)) {
            val h = if (holds && !events[0].holdEnd.isNaN()) o else if (holds) NONE else 0
            cost[NONE][o][h] = own(0, o)
        }
        for (i in 1 until n) {
            val next = Array(OPTIONS) { Array(OPTIONS) { DoubleArray(hs) { inf } } }
            val time = events[i].time
            val near = time - events[i - 1].time
            val far = if (i >= 2) time - events[i - 2].time else inf
            val holder = latestHold[i]
            val holdEnd = if (holder >= 0) events[holder].holdEnd else Double.NEGATIVE_INFINITY
            val thumbBusy = time < holdEnd + TwoThumbs.RELEASE_SECONDS - 1e-9
            val laneBusy = time < holdEnd - 1e-9
            val startsHold = holds && !events[i].holdEnd.isNaN()
            for (a in 0 until size) for (b in 0 until OPTIONS) for (h in 0 until hs) {
                val base = cost[a][b][h]
                if (base == inf) continue
                for (c in 0 until OPTIONS) {
                    if (!allowed(i, c)) continue
                    var total = base + own(i, c)
                    if (near < recovery - 1e-9 && thumbsOf[b] and thumbsOf[c] != 0) total += BLOCKED
                    if (a < OPTIONS && far < recovery - 1e-9 && thumbsOf[a] and thumbsOf[c] != 0) total += BLOCKED
                    if (holds && h < OPTIONS && thumbBusy) {
                        if (thumbsOf[h] and thumbsOf[c] != 0) total += BLOCKED
                        if (laneBusy && lanesOf[h][0] in lanesOf[c]) total += BLOCKED
                    }
                    if (near < REUSE - 1e-9) for (lane in lanesOf[c]) if (lane in lanesOf[b]) total += REPEAT
                    if (a < OPTIONS && far < REUSE - 1e-9) for (lane in lanesOf[c]) if (lane in lanesOf[a]) total += REPEAT
                    if (thumbsOf[b] == thumbsOf[c] && thumbsOf[c] != 3) total += SAME_THUMB
                    val nextHold = if (startsHold) c else h
                    if (total < next[b][c][nextHold]) { next[b][c][nextHold] = total; back[i][b][c][nextHold] = a * hs + h }
                }
            }
            cost = Array(size) { a -> if (a < OPTIONS) next[a] else Array(OPTIONS) { DoubleArray(hs) { inf } } }
        }
        var bestA = -1
        var bestB = -1
        var bestH = -1
        for (a in 0 until size) for (b in 0 until OPTIONS) for (h in 0 until hs)
            if (cost[a][b][h] < inf && (bestA < 0 || cost[a][b][h] < cost[bestA][bestB][bestH])) { bestA = a; bestB = b; bestH = h }
        val chosen = IntArray(n)
        chosen[n - 1] = bestB
        if (n >= 2) chosen[n - 2] = bestA
        var h = bestH
        for (i in n - 1 downTo 2) {
            val previous = back[i][chosen[i - 1]][chosen[i]][h]
            chosen[i - 2] = previous / hs
            h = previous % hs
        }
        return chosen.map { lanesOf[it] }
    }
}
