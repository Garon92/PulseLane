package cz.garon.pulselane.core

import kotlin.math.abs

/**
 * Which note a touch takes: at the hit line by the song time the player saw at the touch (task 8.5), elsewhere the one
 * whose face is under the finger or next to it.
 */
object TouchTarget {
    /**
     * The lowest note of [lane] among [from] until [to] that is [available] and whose head window ([window] seconds) holds
     * [time]; -1 when none. Lower heads come first, so a slightly late tap in a fast pair takes its own note instead of
     * jumping to the next, early one and leaving its own to expire.
     */
    fun inReceptor(notes: List<Note>, lane: Int, time: Double, from: Int, to: Int, available: (Int) -> Boolean, window: (Int) -> Double): Int {
        for (i in from until minOf(to, notes.size)) {
            if (notes[i].lane != lane || !available(i)) continue
            if (abs(notes[i].timeSeconds - time) <= window(i) + 1e-9) return i
        }
        return -1
    }

    /**
     * The song time a touch at [eventMillis] is judged at: the time on screen, [shownTime] since [shownAtMillis] (both
     * uptime milliseconds), moved by the touch's distance from that moment, at most [MAX_SHIFT] either way. Unknown when
     * the screen time has no moment ([shownAtMillis] NaN): then the touch takes the time on screen. Notes are drawn with
     * the audio offset alone and touches are judged with the input offset too (task 8.11), so the touch is judged
     * [inputSeconds] earlier than drawn; the receptor must pick its note by that time, or it binds a note the judge then
     * refuses and passes over one it would take.
     */
    fun songTime(shownTime: Double, shownAtMillis: Double, eventMillis: Long, inputSeconds: Double = 0.0): Double =
        (if (shownAtMillis.isNaN()) shownTime else shownTime + ((eventMillis - shownAtMillis) / 1000).coerceIn(-MAX_SHIFT, MAX_SHIFT)) - inputSeconds

    /**
     * Whether a note takes a touch [gap] away from its face (zero or less: on the face); all three lengths in the same unit.
     * On the face, with [slack] for the finger, always: the judge then grades the touch, a miss for a far too early one
     * included. Next to the face only as far as [reach], the way the face travels in [REACH_SECONDS] (to a finger below
     * it, from a finger above it), and only while the note's head window ([window] seconds) holds the touch, [error]
     * seconds from the note. So a near touch can become a hit and never a miss of a note the finger was not on, and a
     * touch farther than that from every face stays a stray: an empty lane is no hit.
     */
    fun takes(gap: Float, slack: Float, reach: Float, error: Double, window: Double): Boolean =
        gap <= slack || gap <= slack + reach && abs(error) <= window + 1e-9

    const val MAX_SHIFT = .1

    /**
     * A face takes a touch it was under at most this long ago or will be under this soon. Faces move by their own height in
     * 140 ms at the highest speed and in more than 400 ms at the lowest, so a fixed margin in dp fits only one speed; this
     * one is about 9 mm at the highest speed and 3 mm at the lowest on a large phone (the owner's report of 24. 11. 2026:
     * taps that felt on time did not count, more so at speed).
     */
    const val REACH_SECONDS = .05
}
