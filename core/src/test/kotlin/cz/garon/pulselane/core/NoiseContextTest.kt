package cz.garon.pulselane.core

import kotlin.math.round
import org.junit.Assert.*
import org.junit.Test

/** Known event lists distinguish musical attacks from deliberately unsupported extra detections. */
class NoiseContextTest {
    @Test fun `one or two unselected weak detections cannot remove the original musical heads`() {
        val offsets = listOf(listOf(.09), listOf(.07), listOf(.12), listOf(.07, .12))
        for (phase in listOf(0.0, .071, .183)) {
            val targets = listOf(29.15, 29.55, 30.0, 30.2, 30.4, 31.0).map { canonical(it + phase) }
            val clean = analysis(intro() + targets.map { Onset(it, .9, .75) })
            val originals = ChartGenerator.generateAll(clean)
            for (level in listOf(Difficulty.NORMAL, Difficulty.HARD, Difficulty.EXTREME)) {
                assertContains(targets, originals.getValue(level))
            }
            for (insertions in offsets) {
                val noiseTimes = insertions.map { canonical(30.0 + phase + it) }
                val noisy = addNoise(clean, noiseTimes)
                for ((difficulty, chart) in ChartGenerator.generateAll(noisy)) {
                    assertContains(headTimes(originals.getValue(difficulty)), chart)
                    if (difficulty >= Difficulty.NORMAL) assertContains(targets, chart)
                    assertTrue("The unsupported insertions are not playable attacks", headTimes(chart).intersect(noiseTimes.toSet()).isEmpty())
                    assertValid(noisy, chart)
                    assertEquals(chart.toCanonicalJson(), ChartGenerator.generate(noisy, difficulty).toCanonicalJson())
                }
            }
        }
    }

    @Test fun `dense weak background preserves the complete clear phrase at every difficulty`() {
        val targets = (0 until 6).map { canonical(30.073 + it * .2) }
        val clean = analysis(intro() + targets.map { Onset(it, .9, .75) })
        val noiseTimes = targets.dropLast(1).flatMap { time ->
            listOf(.03, .08, .13, .18).map { canonical(time + it) }
        }
        assertEquals(20, noiseTimes.size)
        val noisy = addNoise(clean, noiseTimes)
        for (difficulty in Difficulty.entries) {
            val original = ChartGenerator.generate(clean, difficulty)
            val chart = ChartGenerator.generate(noisy, difficulty)
            assertEquals("Dense weak context must preserve every original head on $difficulty",
                headTimes(original), headTimes(chart))
            if (difficulty >= Difficulty.NORMAL) assertContains(targets, chart)
            assertTrue("Background detections must not become playable attacks",
                headTimes(chart).intersect(noiseTimes.toSet()).isEmpty())
            assertValid(clean, original)
            assertValid(noisy, chart)
            assertEquals(chart.toCanonicalJson(), ChartGenerator.generate(noisy, difficulty).toCanonicalJson())
        }
    }

    @Test fun `a real softer clear tone remains in the run with noisy context and stale tempo`() {
        val targets = (0 until 6).map { canonical(30.073 + it * .2) }
        val actual = targets.mapIndexed { index, time -> Onset(time, if (index == 3) .351 else .9, .75) }
        val unknown = analysis(intro() + actual)
        val stale = unknown.copy(estimatedBpm = 120.0,
            tempo = TempoEstimate(120.0, 0.0, 2, .95, false, emptyList()))
        for (clean in listOf(unknown, stale)) {
            val noisy = addNoise(clean, listOf(30.143, 30.193))
            for (difficulty in listOf(Difficulty.NORMAL, Difficulty.HARD, Difficulty.EXTREME)) {
                val original = ChartGenerator.generate(clean, difficulty)
                val chart = ChartGenerator.generate(noisy, difficulty)
                assertContains(targets, original)
                assertContains(targets, chart)
                assertValid(noisy, chart)
            }
        }
        // An even quieter, clearly articulated middle note is genuine music.
        // Weak insertions on both sides must not classify that note as texture.
        val quietClear = analysis(intro() + targets.mapIndexed { index, time ->
            Onset(time, if (index == 3) .261 else .9, .95)
        })
        val surroundingNoise = addNoise(quietClear, listOf(30.613, 30.733))
        val chart = ChartGenerator.generate(surroundingNoise, Difficulty.EXTREME)
        assertContains(targets, chart)
        assertValid(surroundingNoise, chart)
    }

    @Test fun `weak insertions cannot break the slower repeated cells that carry swing`() {
        val prefix = (0 until 112).flatMap { i ->
            listOf(Onset(1.0 + i * .5, .9, .75), Onset(1.25 + i * .5, .5, .75))
        }
        val offbeats = mutableListOf<Double>()
        val swing = (0 until 29).flatMap { i ->
            val beat = 60.0 + i * .65
            val offbeat = canonical(beat + .65 * 2 / 3)
            offbeats += offbeat
            listOf(Onset(canonical(beat), .9, .75), Onset(offbeat, .5, .75))
        }
        val clean = analysis(prefix + swing, duration = 80.0)
        for (insertions in listOf(listOf(68.52), listOf(68.52, 68.57))) {
            val noisy = addNoise(clean, insertions)
            for (difficulty in listOf(Difficulty.NORMAL, Difficulty.HARD, Difficulty.EXTREME)) {
                val original = ChartGenerator.generate(clean, difficulty)
                val chart = ChartGenerator.generate(noisy, difficulty)
                assertTrue("The reference chart must genuinely cover the swing figure",
                    offbeats.count { it in headTimes(original) } >= 24)
                assertContains(headTimes(original), chart)
                assertTrue(headTimes(chart).intersect(insertions.toSet()).isEmpty())
                assertValid(noisy, chart)
                assertEquals(chart, ChartGenerator.generate(noisy, difficulty))
            }
        }
    }

    @Test fun `removing weak context does not connect separate pairs across a real rest`() {
        val pairs = listOf(listOf(30.0, 30.170), listOf(33.0, 33.170))
        val clean = analysis(intro() + pairs.flatten().map { Onset(it, .9, .75) })
        val noisy = addNoise(clean, listOf(30.070, 33.070))
        for (source in listOf(clean, noisy)) {
            val chart = ChartGenerator.generate(source, Difficulty.NORMAL)
            for (pair in pairs) {
                assertEquals("A separate pair is not a complete three-attack run", 1,
                    pair.count { canonical(it) in headTimes(chart) })
            }
            assertFalse(chart.notes.any { it.timeSeconds > 30.170 && it.timeSeconds < 33.0 })
            assertTrue(headTimes(chart).intersect(setOf(30.070, 33.070)).isEmpty())
            assertValid(source, chart)
        }
    }

    @Test fun `a clearly articulated intervening note is not discarded with its weak neighbours`() {
        val passage = listOf(Onset(30.0, .4, .12), Onset(30.180, .9, .95),
            Onset(30.4, .4, .12), Onset(31.0, .9, .75))
        val clean = analysis(intro() + passage)
        for (source in listOf(clean, addNoise(clean, listOf(30.070)))) {
            val chart = ChartGenerator.generate(source, Difficulty.NORMAL)
            assertContains(listOf(30.180, 31.0), chart)
            assertValid(source, chart)
            assertEquals(chart, ChartGenerator.generate(source, Difficulty.NORMAL))
        }
    }

    private fun intro() = (0 until 96).map { Onset(1.0 + it * .25, .9, .65) }

    private fun analysis(onsets: List<Onset>, duration: Double = 40.0) = AudioAnalysis(
        duration, "62".repeat(32), 11025, null, onsets.sortedBy { it.timeSeconds },
        emptyList(), "known-phrase-context-fixture")

    private fun addNoise(source: AudioAnalysis, times: List<Double>): AudioAnalysis = source.copy(
        onsets = (source.onsets + times.map { Onset(canonical(it), .15, .02) }).sortedBy { it.timeSeconds })

    private fun canonical(time: Double) = round(time * 1000) / 1000
    private fun headTimes(chart: Chart) = chart.notes.map { it.timeSeconds }.toSet()

    private fun assertContains(expected: Collection<Double>, chart: Chart) {
        val missing = expected.map(::canonical).filter { it !in headTimes(chart) }
        assertTrue("${chart.difficulty} lost existing musical heads: $missing", missing.isEmpty())
    }

    private fun assertValid(source: AudioAnalysis, chart: Chart) {
        val measured = source.onsets.map { canonical(it.timeSeconds) }.toSet()
        assertTrue("No invented or grid-snapped head", headTimes(chart).all { it in measured })
        if (source.durationSeconds == 40.0) {
            assertFalse(chart.notes.any { it.timeSeconds > 24.75 && it.timeSeconds < 29.0 })
        } else {
            assertFalse(chart.notes.any { it.timeSeconds > 56.75 && it.timeSeconds < 60.0 })
        }
        assertEquals(chart.notes.sortedWith(compareBy<Note> { it.timeSeconds }.thenBy { it.lane }), chart.notes)
        for (note in chart.notes) {
            val stage = chart.stages[note.stage]
            assertTrue(note.timeSeconds >= stage.startSeconds && note.timeSeconds < stage.endSeconds)
        }
        assertThumbFeasible(chart)
    }

    /** Exhaust the two centre-thumb choices instead of reproducing the hand planner. */
    private fun assertThumbFeasible(chart: Chart) {
        val recovery = when (chart.difficulty) {
            Difficulty.EASY -> .215
            Difficulty.NORMAL -> .190
            Difficulty.HARD, Difficulty.EXTREME -> .165
        }
        var states = setOf(Double.NEGATIVE_INFINITY to Double.NEGATIVE_INFINITY)
        val holds = mutableListOf<Note>()
        for ((time, group) in chart.notes.groupBy { it.timeSeconds }.toSortedMap()) {
            assertTrue(group.size in 1..2)
            assertEquals(group.size, group.map { it.lane }.distinct().size)
            assertTrue(group.all { it.lane in 0..2 })
            holds.removeAll { it.endTimeSeconds!! <= time }
            assertTrue("No head in an occupied lane", holds.none { held -> group.any { it.lane == held.lane } })
            val assignments = group.fold(listOf(emptyList<Int>())) { prefixes, note ->
                val thumbs = when (note.lane) { 0 -> listOf(0); 2 -> listOf(1); else -> listOf(0, 1) }
                prefixes.flatMap { prefix -> thumbs.filter { it !in prefix }.map { prefix + it } }
            }
            val next = mutableSetOf<Pair<Double, Double>>()
            for ((left, right) in states) for (assignment in assignments) {
                if (0 in assignment && time < left - 1e-9) continue
                if (1 in assignment && time < right - 1e-9) continue
                var nextLeft = left
                var nextRight = right
                for ((note, hand) in group.zip(assignment)) {
                    val available = maxOf(time + recovery, note.endTimeSeconds?.plus(.135) ?: time)
                    if (hand == 0) nextLeft = available else nextRight = available
                }
                next += nextLeft to nextRight
            }
            assertTrue("No feasible two-thumb schedule at $time (${chart.difficulty})", next.isNotEmpty())
            states = next
            holds += group.filter { it.endTimeSeconds != null }
        }
    }
}
