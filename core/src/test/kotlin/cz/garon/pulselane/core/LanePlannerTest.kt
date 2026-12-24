package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

/** Task 6.6: one plan for lanes and thumbs, checked by a separate exhaustive two-thumb feasibility oracle. */
class LanePlannerTest {
    private val recovery = mapOf(Difficulty.EASY to .250, Difficulty.NORMAL to .215, Difficulty.HARD to .190, Difficulty.EXTREME to .165)
    private fun single(time: Double, lane: Int, weight: Double = 1.0, avoid: Int = -1) = LanePlanner.Event(time, lane, weight, avoid)
    private fun notes(events: List<LanePlanner.Event>, lanes: List<IntArray>) =
        events.indices.flatMap { i -> lanes[i].sorted().map { Note(events[i].time, it, 0) } }

    @Test fun `the music's lane stays wherever a thumb is free and nothing repeats too soon`() {
        val slow = (0 until 12).map { single(1.0 + it * .5, it * 7 % 3) }
        assertEquals(slow.map { it.desired }, LanePlanner.plan(slow, .25).map { it.single() })
    }

    @Test fun `fast runs and close double hits stay playable with two thumbs on every level`() {
        val gaps = mapOf(Difficulty.EASY to .23, Difficulty.NORMAL to .18, Difficulty.HARD to .125, Difficulty.EXTREME to .105)
        for (level in Difficulty.entries) {
            val events = (0 until 48).map { i ->
                val time = 1.0 + i * gaps.getValue(level)
                LanePlanner.Event(time, i % 3, if (i % 2 == 0) 1.0 else .3, chord = i % 8 == 4, second = (i + 1) % 3)
            }
            val planned = notes(events, LanePlanner.plan(events, recovery.getValue(level)))
            assertThumbFeasible(planned, recovery.getValue(level))
            assertEquals(planned, notes(events, LanePlanner.plan(events, recovery.getValue(level))))
        }
    }

    @Test fun `a lane played again within a quarter second moves to another lane`() {
        // Kicks a fifth of a second apart, all asking for the left lane.
        val kicks = (0 until 10).map { single(1.0 + it * .2, 0) }
        val lanes = LanePlanner.plan(kicks, .19).map { it.single() }
        assertTrue(lanes.zipWithNext().none { (a, b) -> a == b })
        // Half a second apart they stay where the music wants them.
        val slow = (0 until 10).map { single(1.0 + it * .5, 0) }
        assertTrue(LanePlanner.plan(slow, .19).all { it.single() == 0 })
    }

    @Test fun `notes leave the lane of a ringing held tone free`() {
        // A hi-hat and a drum inside a held tone: the next lane costs them less than the held one.
        val events = listOf(single(1.0, 0), single(1.5, 0, weight = .3, avoid = 0), single(2.0, 2, weight = 1.0, avoid = 2))
        assertEquals(listOf(0, 1, 1), LanePlanner.plan(events, .19).map { it.single() })
    }

    @Test fun `a double hit needs both thumbs recovered before and after it`() {
        val wide = listOf(single(1.0, 1), LanePlanner.Event(1.5, 0, 1.0, chord = true, second = 2), single(2.0, 1))
        assertArrayEquals(intArrayOf(0, 2), LanePlanner.plan(wide, .19)[1].sorted().toIntArray())
        val close = listOf(single(1.0, 1), LanePlanner.Event(1.12, 0, 1.0, chord = true, second = 2), single(1.6, 1))
        assertEquals("Too close to the note before: one note", 1, LanePlanner.plan(close, .19)[1].size)
    }

    @Test fun `a thin lane gets its share from the notes that care least`() {
        // Drums ask for the sides, hi-hats and melody notes (caring a little more or less) too: the centre would stay empty.
        val events = (0 until 60).map { i -> single(1.0 + i * .5, if (i % 2 == 0) 0 else 2, weight = if (i % 3 == 0) 1.0 else .2 + .02 * (i % 20)) }
        val lanes = LanePlanner.plan(events, .19).map { it.single() }
        val centre = lanes.count { it == 1 }.toDouble() / lanes.size
        assertTrue("centre $centre", centre >= LanePlanner.MIN_SHARE && centre <= LanePlanner.MAX_SHARE)
        // Only hi-hats moved; every drum kept its side.
        assertTrue(events.indices.filter { events[it].weight == 1.0 }.all { lanes[it] == events[it].desired })
        // A plan whose lanes already share the notes is left as the music wants it.
        val even = (0 until 60).map { single(1.0 + it * .5, it % 3) }
        assertEquals(even.map { it.desired }, LanePlanner.plan(even, .19).map { it.single() })
    }

    @Test fun `notes that keep a motif's lane hold it while lighter ones balance the lanes`() {
        // Every third note repeats a motif in the left lane (weight 1.5, as the generator gives motif lanes); the hi-hats
        // between them ask for the sides too.
        val events = (0 until 60).map { i ->
            if (i % 3 == 0) single(1.0 + i * .5, 0, weight = 1.5) else single(1.0 + i * .5, if (i % 2 == 0) 0 else 2, weight = .2 + .01 * (i % 20))
        }
        val lanes = LanePlanner.plan(events, .19).map { it.single() }
        assertTrue("the motif keeps its lane", events.indices.filter { it % 3 == 0 }.all { lanes[it] == 0 })
        for (lane in 0..2) assertTrue("lane $lane", lanes.count { it == lane }.toDouble() / lanes.size in LanePlanner.MIN_SHARE..LanePlanner.MAX_SHARE)
    }

    @Test fun `a hold keeps its thumb and its lane while it lasts`() {
        // A hold from 1 to 2.2 s asking for the centre, then notes every 0.3 s asking for the centre too.
        val events = listOf(LanePlanner.Event(1.0, 1, 1.0, holdEnd = 2.2)) + (1..6).map { single(1.0 + it * .3, 1, weight = .6) } +
            single(3.0, 1)
        val lanes = LanePlanner.plan(events, .19, balance = false).map { it.single() }
        // The hold goes to an edge; nothing else uses its lane or its thumb until it ends and lifts.
        val hold = lanes[0]
        assertTrue(hold != 1)
        // While the hold's thumb is busy the other thumb plays: the centre or the other edge, never the hold's lane.
        val busy = (1..6).filter { events[it].time < 2.2 + TwoThumbs.RELEASE_SECONDS }
        assertTrue(busy.isNotEmpty() && busy.all { lanes[it] == 1 || lanes[it] == 2 - hold })
    }

    @Test fun `public generator preserves recording times rests deterministic variants and thumb recovery`() {
        val times = (0 until 624).filter { it !in 220..300 }.map { 1.0 + it * .125 }
        val analysis = AudioAnalysis(80.0, "6d".repeat(32), 11025, null, times.map { Onset(it, .8) }, emptyList())
        val sourceTimes = times.toSet()
        val first = ChartGenerator.generateAll(analysis)
        for (difficulty in Difficulty.entries) {
            val chart = first.getValue(difficulty)
            assertTrue(chart.notes.isNotEmpty())
            assertTrue(chart.notes.all { it.timeSeconds in sourceTimes })
            assertTrue(chart.notes.none { it.timeSeconds in 28.5..38.5 })
            assertEquals(chart.toCanonicalJson(), ChartGenerator.generate(analysis, difficulty).toCanonicalJson())
            assertNotEquals(chart.notes, ChartGenerator.generate(analysis, difficulty, variant = 1).notes)
            assertThumbFeasible(chart.notes, recovery.getValue(difficulty))
        }
    }

    /**
     * Enumerate every possible centre-thumb choice rather than copying the planner. Edge lanes stay with their side's
     * thumb. A double hit must use different thumbs. This checks head recovery; holds have their own regressions.
     */
    private fun assertThumbFeasible(notes: List<Note>, recovery: Double) {
        var states = setOf(Double.NEGATIVE_INFINITY to Double.NEGATIVE_INFINITY)
        for ((time, group) in notes.groupBy { it.timeSeconds }.toSortedMap()) {
            assertTrue(group.size in 1..2)
            val assignments = group.fold(listOf(emptyList<Int>())) { prefixes, note ->
                val thumbs = when (note.lane) { 0 -> listOf(0); 2 -> listOf(1); else -> listOf(0, 1) }
                prefixes.flatMap { prefix -> thumbs.filter { it !in prefix }.map { prefix + it } }
            }
            val next = mutableSetOf<Pair<Double, Double>>()
            for ((left, right) in states) for (assignment in assignments) {
                if (0 in assignment && time - left < recovery - 1e-9) continue
                if (1 in assignment && time - right < recovery - 1e-9) continue
                next += (if (0 in assignment) time else left) to (if (1 in assignment) time else right)
            }
            assertTrue("No two-thumb head assignment at $time: $group", next.isNotEmpty())
            states = next
        }
    }
}
