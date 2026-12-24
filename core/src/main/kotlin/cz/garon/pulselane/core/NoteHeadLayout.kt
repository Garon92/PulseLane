package cz.garon.pulselane.core

/** Fixed visual depths, in NoteTravel units. Does not change notes or their audio timestamps. */
object NoteHeadLayout {
    /**
     * A simultaneous row has one depth, including taps, holds and arrows. Each adjacent
     * same-lane pair reserves half of its available room for each row. Taking the smallest
     * bound over every occupied lane makes the result independent of chord lane order and
     * avoids an iterative resize cascade. Limits use the complete chart, never hit state.
     */
    fun halfSpans(notes: List<Note>, centers: DoubleArray, preferredHalfSpan: Double): DoubleArray {
        require(notes.size == centers.size)
        require(preferredHalfSpan.isFinite() && preferredHalfSpan > 0)
        val group = IntArray(notes.size)
        val limits = DoubleArray(notes.size) { preferredHalfSpan }
        var row = -1
        for (i in notes.indices) {
            require(notes[i].timeSeconds.isFinite() && notes[i].lane in 0..2 && centers[i].isFinite())
            require(i == 0 || notes[i].timeSeconds >= notes[i - 1].timeSeconds && centers[i] >= centers[i - 1])
            // Exact musical identity: nearby but distinct attacks never become a chord.
            if (i == 0 || notes[i].timeSeconds != notes[i - 1].timeSeconds) row++
            group[i] = row
        }
        val previous = IntArray(3) { -1 }
        for (i in notes.indices) {
            val lane = notes[i].lane
            val j = previous[lane]
            previous[lane] = i
            if (j < 0) continue
            // Together the two rows use at most 96% of the center-to-center distance.
            val available = (centers[i] - centers[j]) * .48
            limits[group[i]] = minOf(limits[group[i]], available)
            limits[group[j]] = minOf(limits[group[j]], available)
        }
        return DoubleArray(notes.size) { limits[group[it]] }
    }
}
