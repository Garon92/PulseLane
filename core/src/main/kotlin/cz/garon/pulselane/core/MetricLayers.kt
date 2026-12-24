package cz.garon.pulselane.core

/**
 * Task 7.1: the difficulties as metric layers of the music, instead of a random draw.
 *
 * Where the beat is trusted ([BeatTrust]) an attack's layer is its place on the song's own grid ([BeatGrid] in quarters
 * of the beat, sixths in triple time, within [ChartGenerator.ALIGN]): 0 on the beat, 1 on its half (a third in triple
 * time) or a confirmed syncopation (an attack elsewhere that the rhythm repeats), 2 on a quarter (a sixth), 3 anywhere
 * else (ornaments). Without a trusted beat the layer is the attack's salience quantile among those of its phrase
 * ([UNTRUSTED]).
 *
 * A level's pool holds the layers up to its own (Easy 0, Normal 1, Hard 2, Extreme 3), taken per phrase by layer and
 * then salience up to the level's density as a share of the phrase's candidates, plus the candidates every pool keeps
 * (fills and strong accents). A lighter pool so lies inside the heavier one, and nothing is drawn by chance.
 */
internal object MetricLayers {
    /**
     * Without a trusted beat: the salience quantiles that end layers 0, 1 and 2, the shares of the trusted candidates of
     * the corpus on beats, up to halves and up to quarters (0.49, 0.77 and 0.88 on 22 Nov 2026), rounded.
     */
    private val UNTRUSTED = doubleArrayOf(.5, .75, .9)

    /** One candidate: its time, salience and density, its layer (null without a trusted beat) and whether every pool keeps it. */
    data class Place(val time: Double, val salience: Double, val density: Double, val layer: Int?, val always: Boolean)

    /**
     * The place of [time] in its trusted beat on [grid] (quarters or sixths): 0 the beat, 1 its half or a third, 2 a
     * quarter or a sixth, 3 none of them; null where the beat is not trusted.
     */
    fun place(grid: BeatGrid?, analysis: AudioAnalysis, time: Double): Int? {
        if (grid == null || BeatTrust.beatAt(analysis, time) == null) return null
        val part = grid.divisionAt(time, ChartGenerator.ALIGN) ?: return 3
        return when {
            part == 0 -> 0
            part % 2 == 0 -> 1
            else -> 2
        }
    }

    /** The layer of an attack at [place] ([place]); [repeated] when its rhythm repeats, which confirms a syncopation. */
    fun layer(place: Int?, repeated: Boolean): Int? = if (place != null && place >= 2 && repeated) 1 else place

    /** Which [places] are in the pool of [level], phrase by phrase of [window] seconds. */
    fun pool(places: List<Place>, level: Difficulty, window: Double): BooleanArray {
        val pooled = BooleanArray(places.size)
        val layers = IntArray(places.size) { places[it].layer ?: 0 }
        for (members in places.indices.groupBy { (places[it].time / window).toInt() }.values) {
            val untrusted = members.filter { places[it].layer == null }
                .sortedWith(compareByDescending<Int> { places[it].salience }.thenBy { places[it].time })
            for ((rank, i) in untrusted.withIndex()) {
                val share = rank.toDouble() / untrusted.size
                layers[i] = UNTRUSTED.indexOfFirst { share < it }.let { if (it < 0) UNTRUSTED.size else it }
            }
            val ordered = members.sortedWith(compareBy<Int> { layers[it] }.thenByDescending { places[it].salience }.thenBy { places[it].time })
            for ((rank, i) in ordered.withIndex())
                pooled[i] = places[i].always || (layers[i] <= level.ordinal && rank.toDouble() / ordered.size < places[i].density)
        }
        return pooled
    }
}
