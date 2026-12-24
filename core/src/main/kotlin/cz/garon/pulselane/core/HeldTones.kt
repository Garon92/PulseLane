package cz.garon.pulselane.core

/**
 * Task 6.2: where the music holds a tone. An event of any layer holds one when it rings ([OnsetSound.decaySeconds]) at
 * least [MIN_RING] s before it stops or the next strong event of its own layer (at least the layer's median strength,
 * after its first [GRACE] s) sounds a new note. That time is how long it holds.
 */
internal class HeldTones private constructor(private val times: DoubleArray, private val rings: DoubleArray) {
    /** How long the longest-held tone whose event lies within [NEAR] of [time] holds, or null where none does. */
    fun ringAt(time: Double): Double? {
        var low = 0
        var high = times.size
        while (low < high) { val mid = (low + high) ushr 1; if (times[mid] < time - NEAR - 1e-9) low = mid + 1 else high = mid }
        var best: Double? = null
        var k = low
        while (k < times.size && times[k] <= time + NEAR + 1e-9) {
            if (best == null || rings[k] > best) best = rings[k]
            k++
        }
        return best
    }

    companion object {
        const val MIN_RING = .4
        const val NEAR = .03
        const val GRACE = .05

        fun of(analysis: AudioAnalysis): HeldTones {
            val found = mutableListOf<Pair<Double, Double>>()
            for (layer in listOf(analysis.onsets, analysis.percussion, analysis.bass, analysis.melody)) {
                if (layer.isEmpty()) continue
                val events = layer.sortedBy { it.timeSeconds }
                val strong = events.map { it.strength }.sorted()[events.size / 2]
                for ((k, event) in events.withIndex()) {
                    val decay = event.sound?.decaySeconds ?: continue
                    if (decay < MIN_RING) continue
                    var ring = decay
                    var m = k + 1
                    while (m < events.size && events[m].timeSeconds < event.timeSeconds + ring) {
                        val other = events[m++]
                        if (other.timeSeconds > event.timeSeconds + GRACE && other.strength >= strong) ring = other.timeSeconds - event.timeSeconds
                    }
                    if (ring >= MIN_RING) found += event.timeSeconds to ring
                }
            }
            found.sortBy { it.first }
            return HeldTones(DoubleArray(found.size) { found[it].first }, DoubleArray(found.size) { found[it].second })
        }
    }
}
