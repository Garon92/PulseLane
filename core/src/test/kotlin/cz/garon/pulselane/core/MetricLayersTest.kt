package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

/** Task 7.1: the difficulties as metric layers of the music, without a random draw. */
class MetricLayersTest {
    private fun analysis(beats: List<Double>, division: Int = 2, confidence: Double = 1.0, onsets: List<Onset> = emptyList(),
                         duration: Double = 20.0): AudioAnalysis {
        val bpm = 60.0 / (beats.getOrElse(1) { 1.0 } - beats.getOrElse(0) { 0.0 })
        return AudioAnalysis(duration, "5d".repeat(32), 11025, bpm, onsets, emptyList(),
            tempo = TempoEstimate(bpm, 0.0, division, .9, false, emptyList()), beats = beats.map { Beat(it, confidence) })
    }

    @Test fun `a time's place is its part of a trusted beat on the song's grid`() {
        val duple = analysis((0 until 30).map { 1.0 + it * .5 })
        val grid = BeatGrid.of(duple, duple = 4, triple = 6)
        assertEquals(0, MetricLayers.place(grid, duple, 1.5))
        assertEquals("within the alignment of a beat", 0, MetricLayers.place(grid, duple, 1.52))
        assertEquals(1, MetricLayers.place(grid, duple, 1.75))
        assertEquals(2, MetricLayers.place(grid, duple, 1.625))
        assertEquals(2, MetricLayers.place(grid, duple, 1.875))
        assertEquals("between a beat and its quarter", 3, MetricLayers.place(grid, duple, 1.56))
        val triple = analysis((0 until 30).map { 1.0 + it * .6 }, division = 3)
        val sixths = BeatGrid.of(triple, duple = 4, triple = 6)
        assertEquals(0, MetricLayers.place(sixths, triple, 1.6))
        assertEquals("a third", 1, MetricLayers.place(sixths, triple, 1.8))
        assertEquals("two thirds", 1, MetricLayers.place(sixths, triple, 2.0))
        assertEquals("a sixth", 2, MetricLayers.place(sixths, triple, 1.7))
        assertEquals(3, MetricLayers.place(sixths, triple, 1.75))
        // Beats that are not trusted, or no tracked beats at all, give no place.
        val loose = analysis((0 until 30).map { 1.0 + it * .5 }, confidence = .5)
        assertNull(MetricLayers.place(BeatGrid.of(loose, duple = 4, triple = 6), loose, 1.5))
        val none = analysis(emptyList())
        assertNull(MetricLayers.place(BeatGrid.of(none, duple = 4, triple = 6), none, 1.5))
    }

    @Test fun `a repeated rhythm confirms a syncopation and moves it to the eighths`() {
        assertEquals(1, MetricLayers.layer(2, repeated = true))
        assertEquals(1, MetricLayers.layer(3, repeated = true))
        assertEquals(2, MetricLayers.layer(2, repeated = false))
        assertEquals(3, MetricLayers.layer(3, repeated = false))
        assertEquals(0, MetricLayers.layer(0, repeated = true))
        assertEquals(1, MetricLayers.layer(1, repeated = false))
        assertNull(MetricLayers.layer(null, repeated = true))
    }

    private val densities = doubleArrayOf(.39, .64, .86, .97)

    private fun pools(places: List<MetricLayers.Place>, densityOf: (Difficulty) -> Double = { densities[it.ordinal] }) =
        Difficulty.entries.associateWith { level ->
            val pool = MetricLayers.pool(places.map { it.copy(density = densityOf(level)) }, level, 8.0)
            places.indices.filter { pool[it] }.toSet()
        }

    @Test fun `each level adds the next layer of the beat and the lighter pool lies inside the heavier`() {
        // Eight beats, halves, quarters and ornaments in one phrase; inside a layer the strength falls with time.
        val places = (0 until 32).map { k -> MetricLayers.Place(k * .2, 1.0 - k % 8 * .05, 0.0, k / 8, always = false) }
        val pools = pools(places)
        fun layers(level: Difficulty) = pools.getValue(level).map { places[it].layer }.toSet()
        assertEquals(setOf(0), layers(Difficulty.EASY))
        assertEquals(8, pools.getValue(Difficulty.EASY).size)
        assertEquals(setOf(0, 1), layers(Difficulty.NORMAL))
        assertEquals(16, pools.getValue(Difficulty.NORMAL).size)
        assertEquals(setOf(0, 1, 2), layers(Difficulty.HARD))
        assertEquals(24, pools.getValue(Difficulty.HARD).size)
        assertEquals(32, pools.getValue(Difficulty.EXTREME).size)
        for ((light, heavy) in Difficulty.entries.zipWithNext())
            assertTrue("$light inside $heavy", pools.getValue(heavy).containsAll(pools.getValue(light)))
        // A lower density stops inside a layer at its strongest attacks; what every pool keeps stays in all of them.
        val thin = MetricLayers.pool(places.map { it.copy(density = .40) }, Difficulty.NORMAL, 8.0)
        assertEquals((0 until 13).toList(), places.indices.filter { thin[it] })
        val kept = places.mapIndexed { k, p -> if (k == 31) p.copy(always = true) else p }
        assertTrue(MetricLayers.pool(kept.map { it.copy(density = .39) }, Difficulty.EASY, 8.0)[31])
        // Nothing is drawn: the same places give the same pool.
        assertEquals(pools, pools(places))
    }

    @Test fun `without a trusted beat each phrase keeps its strongest attacks, nested by level`() {
        // Twenty attacks in each of two phrases, the second phrase much quieter; the strengths are shuffled in time.
        val order = listOf(7, 2, 15, 11, 0, 19, 4, 9, 13, 1, 17, 6, 10, 3, 18, 8, 14, 5, 12, 16)
        val places = (0 until 40).map { k ->
            val phrase = k / 20
            MetricLayers.Place(phrase * 8.0 + (k % 20) * .4, (if (phrase == 0) 1.0 else .1) * (1.0 - order[k % 20] * .04), 0.0, null, false)
        }
        val pools = pools(places)
        for ((level, size) in Difficulty.entries.zip(listOf(8, 13, 18, 20))) for (phrase in 0..1) {
            val members = (phrase * 20 until phrase * 20 + 20)
            val pool = members.filter { it in pools.getValue(level) }
            assertEquals("$level phrase $phrase", size, pool.size)
            val strongest = members.sortedByDescending { places[it].salience }.take(size)
            assertEquals("$level phrase $phrase keeps its strongest", strongest.toSet(), pool.toSet())
        }
        for ((light, heavy) in Difficulty.entries.zipWithNext())
            assertTrue("$light inside $heavy", pools.getValue(heavy).containsAll(pools.getValue(light)))
    }

    @Test fun `on a trusted grid Easy plays the beats, Normal adds the halves and Hard the quarters`() {
        // A minute at 60 BPM: strong beats, medium halves and weaker quarters, each a little different in strength.
        val onsets = (0 until 240).map { k ->
            val strength = when (k % 4) { 0 -> .9; 2 -> .5; else -> .3 } + .003 * (k % 5)
            Onset(2.0 + k * .25, strength)
        }
        val song = analysis((0 until 64).map { 1.0 + it * 1.0 }, onsets = onsets, duration = 64.0)
        val charts = ChartGenerator.generateAll(song)
        fun places(level: Difficulty) = charts.getValue(level).notes.map { it.timeSeconds }.distinct().map { t ->
            val part = (t - 2.0) / .25
            assertTrue("$level note $t on an attack", abs(part - Math.round(part)) < 1e-6)
            Math.round(part).toInt() % 4
        }
        assertEquals("Easy plays beats only", setOf(0), places(Difficulty.EASY).toSet())
        assertEquals("Normal plays beats and halves", setOf(0, 2), places(Difficulty.NORMAL).toSet())
        assertTrue("Hard adds quarters", places(Difficulty.HARD).any { it == 1 || it == 3 })
        // Variants change the arrangement, not the note times.
        val variant = ChartGenerator.generate(song, Difficulty.NORMAL, variant = 1)
        assertEquals(charts.getValue(Difficulty.NORMAL).notes.map { it.timeSeconds }.distinct(), variant.notes.map { it.timeSeconds }.distinct())
    }
}
