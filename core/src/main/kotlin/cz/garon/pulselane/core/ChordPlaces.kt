package cz.garon.pulselane.core

import kotlin.math.ceil

/**
 * Task 6.4: where a double hit belongs, instead of a draw. On the strongest accents of each phrase (see [PhraseRests];
 * without bars the song is one phrase): a note in the strongest [ACCENT] of its phrase's notes, on a trusted beat (within
 * [NEAR] of a tracked beat whose confidence is at least [BeatTrust.CONFIDENT]; a song without trusted beats has no beat
 * to miss), best where a low strike and a high one sound together (a kick with a cymbal or hi-hat: within [NEAR], an
 * event with a low share of at least [OnsetSound.LOW_ROLE] and one with a high share of at least [OnsetSound.HIGH_ROLE]),
 * then the stronger first (between equals, the one where the music is more intense). Each phrase takes at most the level's share of its notes, less where the music is quieter or
 * earlier in the song: a note adds the share times [FLOOR] plus the rest of it times its progression (the music's
 * intensity capped by its stage, as the density uses), so the stages still grow toward the end. Rounding remainders carry
 * on to the next phrase. Only from the level's first double-hit stage on, and only with room around: [BEFORE] since the
 * note before and the level's room to the note after.
 */
internal object ChordPlaces {
    const val NEAR = .035
    const val ACCENT = 1.0 / 3
    const val BEFORE = .18
    const val FLOOR = .5

    /** A selected note: its time, the strength of its attack, its stage and its progression from 0 to 1. */
    class Place(val time: Double, val strength: Double, val stage: Int, val progression: Double = 1.0)

    /**
     * The times of [places] (sorted by time) that become double hits. With [slots], a double hit also takes one of the
     * free slots of its effort window ([slotOf] its time), so the best places that still fit the effort budget are chosen.
     */
    fun of(places: List<Place>, analysis: AudioAnalysis, share: Double, fromStage: Int?, after: Double,
           slots: Map<Int, Int>? = null, slotOf: (Double) -> Int = { 0 }): Set<Double> {
        if (fromStage == null || share <= 0.0 || places.isEmpty()) return emptySet()
        val beats = analysis.beats.filter { it.confidence >= BeatTrust.CONFIDENT }.map { it.timeSeconds }.sorted()
        fun near(sorted: List<Double>, time: Double): Boolean {
            val k = sorted.binarySearch(time).let { if (it < 0) -it - 1 else it }
            return (k < sorted.size && sorted[k] - time <= NEAR) || (k > 0 && time - sorted[k - 1] <= NEAR)
        }
        fun onBeat(time: Double) = beats.isEmpty() || near(beats, time)
        val sounds = (analysis.onsets + analysis.percussion + analysis.bass + analysis.melody).filter { it.sound != null }
        val lows = sounds.filter { it.sound!!.low >= OnsetSound.LOW_ROLE }.map { it.timeSeconds }.sorted()
        val highs = sounds.filter { it.sound!!.high >= OnsetSound.HIGH_ROLE }.map { it.timeSeconds }.sorted()
        fun lowAndHigh(time: Double) = near(lows, time) && near(highs, time)
        fun room(i: Int) = (i == 0 || places[i].time - places[i - 1].time >= BEFORE - 1e-9) &&
            (i == places.lastIndex || places[i + 1].time - places[i].time >= after - 1e-9)

        val starts = PhraseRests.context(analysis)?.phrases.orEmpty()
        val bounds = listOf(Double.NEGATIVE_INFINITY) + starts + Double.POSITIVE_INFINITY
        val chosen = HashSet<Double>()
        val free = slots?.toMutableMap()
        var carry = 0.0
        var first = 0
        for (k in 0 until bounds.size - 1) {
            var end = first
            while (end < places.size && places[end].time < bounds[k + 1]) end++
            val inside = (first until end).filter { places[it].time >= bounds[k] }
            first = end
            if (inside.isEmpty()) continue
            val allowance = inside.sumOf { share * (FLOOR + (1 - FLOOR) * places[it].progression.coerceIn(0.0, 1.0)) } + carry
            var count = allowance.toInt()
            carry = allowance - count
            val strongest = inside.map { places[it].strength }.sortedDescending()
            val accent = strongest[(ceil(inside.size * ACCENT).toInt() - 1).coerceIn(0, strongest.lastIndex)]
            val ranked = inside.filter { i -> places[i].stage >= fromStage && places[i].strength >= accent && onBeat(places[i].time) && room(i) }
                .sortedWith(compareByDescending<Int> { lowAndHigh(places[it].time) }.thenByDescending { places[it].strength }
                    .thenByDescending { places[it].progression }.thenBy { places[it].time })
            for (i in ranked) {
                if (count == 0) break
                if (free != null) {
                    val key = slotOf(places[i].time)
                    val left = free[key] ?: 0
                    if (left <= 0) continue
                    free[key] = left - 1
                }
                chosen += places[i].time
                count--
            }
        }
        return chosen
    }
}
