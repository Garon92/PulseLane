package cz.garon.pulselane.core

import kotlin.math.abs

/**
 * Task 5.5: a hole is a rest of at least [HOLE] s while the music plays (most of its 50 ms bins within
 * [PhraseRests.AUDIBLE_DB] of the song's level). Where two independent layers sound together inside it, within [TOGETHER]
 * of each other, it gets a note, so the music never runs on for [HOLE] s without one: the attacks (primary onsets, and
 * from Hard on the percussion that partly derives from them, as one layer), the bass and the melody. Notes go on the
 * latest such place before the hole would reach [HOLE] s again (the earliest after it when there is none), keep the
 * level's spacing [gap], sit on one of the place's measured events in whole milliseconds (an attack first, then bass,
 * then melody) and take a lane neither neighbour uses; never in silence, never without two layers, never in the song's
 * last [ENDING] s (a quarter of a short song). A rest into a phrase start keeps its breath: at least a beat, two on Easy
 * (the length of a rest, task 5.4), even where the hole then stays longer than [HOLE]. Such an event need
 * not be one of the level's candidates (a bass or melody note under a silent primary layer rarely is), so the result
 * names its layer and strength for the generator's trace.
 */
internal object HoleFill {
    const val HOLE = 2.0
    const val TOGETHER = .050
    /**
     * The song's last seconds (at most a quarter of its play window) stay as the generator left them: a calm ending stays
     * calm (owner, 0.17).
     */
    const val ENDING = 20.0

    /** One event a note went on: its layer's name and strength. */
    data class Source(val layer: String, val strength: Double)

    /** The notes, and the note times this pass added with the events they went on (for the generator's trace). */
    class Result(val notes: List<Note>, val added: Map<Double, Source>)

    fun apply(notes: List<Note>, analysis: AudioAnalysis, easy: Boolean, percussion: Boolean, gap: Double, stages: List<Stage>): Result {
        val context = PhraseRests.context(analysis)
        // A piece of the hole that leads into a phrase start stays a rest.
        fun breathes(a: Double, b: Double) = context == null || !PhraseRests.intoPhrase(context, a, b) ||
            b - a >= context.beat * (if (easy) 2 else 1) - 1e-9
        val window = analysis.window
        if (notes.isEmpty()) return Result(notes, emptyMap())
        val attacks = analysis.onsets.map { it to "onset" } + if (percussion) analysis.percussion.map { it to "percussion" } else emptyList()
        val layers = listOf(attacks, analysis.bass.map { it to "bass" }, analysis.melody.map { it to "melody" })
        val sources = HashMap<Double, Source>()
        for (layer in layers) for ((onset, name) in layer) sources.putIfAbsent(Math.round(onset.timeSeconds * 1000) / 1000.0, Source(name, onset.strength))
        val places = places(layers.map { layer -> layer.map { it.first.timeSeconds } })
        if (places.isEmpty()) return Result(notes, emptyMap())
        val groups = notes.groupBy { it.timeSeconds }.toSortedMap()
        val times = groups.keys.toMutableList()
        val bounds = listOf(window?.start ?: 0.0) + times + (window?.end ?: analysis.durationSeconds)
        val added = sortedMapOf<Double, Int>()
        val playEnd = window?.end ?: analysis.durationSeconds
        val ending = playEnd - minOf(ENDING, (playEnd - (window?.start ?: 0.0)) / 4)
        for (k in 0 until bounds.size - 1) {
            val start = bounds[k]
            val end = bounds[k + 1]
            if (end - start < HOLE || !audible(context, analysis, start, end)) continue
            var current = start
            while (end - current >= HOLE) {
                val usable = places.filter { it > current + gap - 1e-9 && it < end - gap + 1e-9 && it < ending &&
                    breathes(current, it) && breathes(it, end) }
                val next = usable.lastOrNull { it < current + HOLE - 1e-9 } ?: usable.firstOrNull() ?: break
                val before = (groups[current] ?: emptyList()).map { it.lane }
                val after = (groups[end] ?: emptyList()).map { it.lane }
                added[next] = listOf(1, 0, 2).firstOrNull { it !in before && it !in after } ?: 1
                current = next
            }
        }
        if (added.isEmpty()) return Result(notes, emptyMap())
        val out = (notes + added.map { (time, lane) -> Note(time, lane, stages.lastOrNull { time >= it.startSeconds }?.index ?: 0) })
            .sortedWith(compareBy({ it.timeSeconds }, { it.lane }))
        return Result(out, added.keys.associateWith { sources.getValue(it) })
    }

    /**
     * Times where at least two of the [layers] have an event within [TOGETHER] of each other, one per group: the time, in
     * whole milliseconds, of the group's event of the earliest layer (an attack, then bass, then melody).
     */
    internal fun places(layers: List<List<Double>>): List<Double> {
        val all = layers.flatMapIndexed { layer, times -> times.filter { it.isFinite() }.map { it to layer } }.sortedBy { it.first }
        val out = mutableListOf<Double>()
        var i = 0
        while (i < all.size) {
            var j = i
            while (j + 1 < all.size && abs(all[j + 1].first - all[i].first) <= TOGETHER) j++
            val group = all.subList(i, j + 1)
            if (group.map { it.second }.distinct().size >= 2) {
                out += group.sortedWith(compareBy({ it.second }, { it.first })).first().let { Math.round(it.first * 1000) / 1000.0 }
            }
            i = j + 1
        }
        return out.distinct().sorted()
    }

    private fun audible(context: PhraseRests.Context?, analysis: AudioAnalysis, start: Double, end: Double): Boolean =
        context?.audible(start, end) ?: run {
            val db = analysis.energyDb
            val loud = db.filter { it > -86 }.sorted()
            val reference = if (loud.isEmpty()) -72 else loud[(loud.size * .85).toInt()]
            val from = ((start + .15) * 20).toInt().coerceIn(0, db.size)
            val to = ((end - .05) * 20).toInt().coerceIn(from, db.size)
            to > from && (from until to).count { db[it] >= reference - PhraseRests.AUDIBLE_DB } * 2 >= to - from
        }
}
