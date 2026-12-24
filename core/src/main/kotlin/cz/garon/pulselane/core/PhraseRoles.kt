package cz.garon.pulselane.core

import kotlin.math.abs

/**
 * Task 6.1: strike roles that keep to their phrase. A role from fixed thresholds makes one sound flip between two roles
 * when its band shares lie near a threshold. Here every event of a layer takes the role of the mean band shares of the
 * events of its phrase and layer that sound like it: whose shares differ from its own by at most [SAME_SOUND], summed
 * over the three bands, itself included. Phrases start at the analysis's phrase starts (see [PhraseRests]); without bars
 * the whole song is one phrase.
 */
object PhraseRoles {
    const val SAME_SOUND = .2

    /** The role of each of [events], one layer of [analysis]; null where an event has no sound. */
    fun of(analysis: AudioAnalysis, events: List<Onset>): List<StrikeRole?> {
        val starts = PhraseRests.context(analysis)?.phrases.orEmpty()
        val roles = arrayOfNulls<StrikeRole>(events.size)
        val phrases = events.indices.filter { events[it].sound != null }.groupBy { i -> phraseOf(starts, events[i].timeSeconds) }
        for (members in phrases.values) for (i in members) {
            val own = events[i].sound!!
            var low = 0.0
            var high = 0.0
            var count = 0
            for (j in members) {
                val other = events[j].sound!!
                if (distance(own, other) > SAME_SOUND + 1e-9) continue
                low += other.low
                high += other.high
                count++
            }
            roles[i] = StrikeRole.of(low / count, high / count)
        }
        return roles.toList()
    }

    /** How different two sounds' band shares are, summed over the three bands. */
    fun distance(a: OnsetSound, b: OnsetSound): Double = abs(a.low - b.low) + abs(a.mid - b.mid) + abs(a.high - b.high)

    /** The number of phrase starts at or before [time]: events before the first start are a phrase of their own. */
    private fun phraseOf(starts: List<Double>, time: Double): Int {
        var low = 0
        var high = starts.size
        while (low < high) { val mid = (low + high) ushr 1; if (starts[mid] <= time) low = mid + 1 else high = mid }
        return low
    }
}
