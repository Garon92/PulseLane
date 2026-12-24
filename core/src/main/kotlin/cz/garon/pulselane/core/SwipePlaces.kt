package cz.garon.pulselane.core

import kotlin.math.abs

/**
 * Task 6.3: where the music asks for a swipe, and which way. Easy swipes on the last strong note of each part of the song,
 * Normal on the last strong note of each phrase (see [PhraseRests]; without bars the song is one phrase), Hard and Extreme
 * also at the end of a glide (three melody events within [GLIDE] s moving the same way) and on an isolated accent (a note
 * in the strongest quarter of the chart with no note within [ALONE] s either side). A strong note is one at least as
 * strong as the median of its phrase's notes; only the notes that may take a swipe count (single taps, not on a held
 * tone). The way is up where the melody rises into the note (or the glide rises), down where it falls, stays or lands.
 */
internal object SwipePlaces {
    const val GLIDE = .5
    const val ALONE = .35
    private const val NEAR = .03

    /** The way the melody goes into [time]: up where it rises into an event there, down otherwise. */
    fun wayAt(analysis: AudioAnalysis, time: Double): Swipe {
        val melody = analysis.melody.filter { it.sound?.pitch != null }.sortedBy { it.timeSeconds }
        val m = melody.indices.minByOrNull { abs(melody[it].timeSeconds - time) }?.takeIf { abs(melody[it].timeSeconds - time) <= NEAR } ?: -1
        return if (m > 0 && melody[m].sound!!.move(melody[m - 1].sound) == PitchMove.UP) Swipe.UP else Swipe.DOWN
    }

    /** For each of [notes] (sorted), the swipe the music asks for there, or null; [free] says which notes may take one. */
    fun of(notes: List<Note>, analysis: AudioAnalysis, level: Difficulty, free: (Int) -> Boolean = { true }): Array<Swipe?> {
        val out = arrayOfNulls<Swipe>(notes.size)
        if (notes.isEmpty()) return out
        val events = (analysis.onsets + analysis.percussion + analysis.bass + analysis.melody).sortedBy { it.timeSeconds }
        val times = DoubleArray(events.size) { events[it].timeSeconds }
        fun first(time: Double): Int { var low = 0; var high = times.size; while (low < high) { val mid = (low + high) ushr 1; if (times[mid] < time) low = mid + 1 else high = mid }; return low }
        fun strength(time: Double): Double {
            var best = 0.0
            var k = first(time - NEAR)
            while (k < events.size && times[k] <= time + NEAR) { best = maxOf(best, events[k].strength); k++ }
            return best
        }
        val melody = analysis.melody.filter { it.sound?.pitch != null }.sortedBy { it.timeSeconds }
        fun melodyAt(time: Double): Int = melody.indices.minByOrNull { abs(melody[it].timeSeconds - time) }?.takeIf { abs(melody[it].timeSeconds - time) <= NEAR } ?: -1
        fun way(time: Double): Swipe {
            val m = melodyAt(time)
            return if (m > 0 && melody[m].sound!!.move(melody[m - 1].sound) == PitchMove.UP) Swipe.UP else Swipe.DOWN
        }
        val single = BooleanArray(notes.size) { i ->
            notes[i].endTimeSeconds == null && notes.getOrNull(i - 1)?.timeSeconds != notes[i].timeSeconds &&
                notes.getOrNull(i + 1)?.timeSeconds != notes[i].timeSeconds && free(i)
        }
        val strengths = DoubleArray(notes.size) { strength(notes[it].timeSeconds) }
        // The last strong note of each part (Easy) or phrase.
        val starts = if (level == Difficulty.EASY) analysis.parts.map { it.startSeconds } else PhraseRests.context(analysis)?.phrases.orEmpty()
        val bounds = listOf(Double.NEGATIVE_INFINITY) + starts.sorted() + Double.POSITIVE_INFINITY
        for (k in 0 until bounds.size - 1) {
            val inside = notes.indices.filter { notes[it].timeSeconds >= bounds[k] && notes[it].timeSeconds < bounds[k + 1] }
            if (inside.size < 3) continue
            val median = inside.map { strengths[it] }.sorted()[inside.size / 2]
            val last = inside.lastOrNull { single[it] && strengths[it] >= median } ?: continue
            out[last] = way(notes[last].timeSeconds)
        }
        if (level >= Difficulty.HARD) {
            // The end of a glide: three melody events close together moving the same way.
            for (m in 2 until melody.size) {
                if (melody[m].timeSeconds - melody[m - 2].timeSeconds > GLIDE) continue
                val a = melody[m - 1].sound!!.move(melody[m - 2].sound)
                val b = melody[m].sound!!.move(melody[m - 1].sound)
                if (a != b || a == null || a == PitchMove.SAME) continue
                val i = notes.indices.minByOrNull { abs(notes[it].timeSeconds - melody[m].timeSeconds) } ?: continue
                if (abs(notes[i].timeSeconds - melody[m].timeSeconds) <= NEAR && single[i] && out[i] == null)
                    out[i] = if (a == PitchMove.UP) Swipe.UP else Swipe.DOWN
            }
            // An isolated accent.
            val strong = strengths.sorted()[notes.size * 3 / 4]
            for (i in notes.indices) {
                if (out[i] != null || !single[i] || strengths[i] < strong) continue
                val time = notes[i].timeSeconds
                val before = notes.getOrNull(i - 1)?.timeSeconds ?: Double.NEGATIVE_INFINITY
                val after = notes.getOrNull(i + 1)?.timeSeconds ?: Double.POSITIVE_INFINITY
                if (time - before >= ALONE && after - time >= ALONE) out[i] = way(time)
            }
        }
        return out
    }
}
