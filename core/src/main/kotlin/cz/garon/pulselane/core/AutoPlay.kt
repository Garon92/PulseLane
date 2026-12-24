package cz.garon.pulselane.core

/**
 * The touches of two thumbs that play a chart perfectly (watch mode): every head on its exact
 * time, every hold released at its end, every arrow stroked right after its touch. The game's watch mode plays them, and
 * checks run them through [HoldGame] to prove that a chart needs no third thumb.
 */
object AutoPlay {
    /** At one time the lifts go first, so a thumb can leave one tile and touch the next at the same moment. */
    enum class Kind { UP, DOWN, STROKE }

    /** A touch of [finger] 0 or 1; a down touches [note] in its lane, a stroke goes in [direction]. */
    data class Touch(val time: Double, val kind: Kind, val finger: Int, val note: Int = -1, val direction: Swipe? = null)

    /** A tap lifts this soon after its touch. */
    const val TAP_SECONDS = .03
    /** An arrow is stroked this soon after its touch, well inside every scoring version's stroke time. */
    const val STROKE_SECONDS = .03

    /** The touches in time order, or null when a note finds both thumbs still on earlier tiles. */
    fun touches(chart: Chart): List<Touch>? {
        val freeAt = doubleArrayOf(Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY)
        val out = ArrayList<Touch>(chart.notes.size * 3)
        for (index in chart.notes.indices.sortedWith(compareBy({ chart.notes[it].timeSeconds }, { it }))) {
            val note = chart.notes[index]
            val time = note.timeSeconds
            // The thumb that has been free the longest takes the note.
            val finger = (0..1).filter { freeAt[it] <= time }.minByOrNull { freeAt[it] } ?: return null
            out += Touch(time, Kind.DOWN, finger, index)
            val lift = when {
                note.swipe != null -> (time + STROKE_SECONDS).also { out += Touch(it, Kind.STROKE, finger, index, note.swipe) } + .01
                note.endTimeSeconds != null -> note.endTimeSeconds
                else -> time + TAP_SECONDS
            }
            out += Touch(lift, Kind.UP, finger)
            freeAt[finger] = lift
        }
        return out.sortedWith(compareBy({ it.time }, { it.kind.ordinal }))
    }
}
