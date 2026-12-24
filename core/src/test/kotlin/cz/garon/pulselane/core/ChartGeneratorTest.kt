package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class ChartGeneratorTest {
    @Test fun `known 120 BPM pulse train has aligned attacks and estimated tempo`() {
        val rate = 11025
        val times = (0 until 54).map { 1.0 + it * 0.5 }
        val analysis = AudioAnalyzer.analyze(pulses(30.0, rate, times), rate)
        assertEquals(120.0, analysis.estimatedBpm!!, 3.0)
        assertTrue("Missing attacks: ${analysis.onsets.size}", analysis.onsets.size >= times.size - 2)
        val errors = times.map { target -> analysis.onsets.minOf { abs(it.timeSeconds - target) } }
        assertTrue("Worst attack offset ${errors.max()}", errors.max() < 0.035)
    }

    @Test fun `same PCM difficulty and variant produce byte identical charts`() {
        val samples = pulses(24.0, 11025, (0 until 80).map { 1.0 + it * 0.25 })
        val first = AudioAnalyzer.analyze(samples, 11025)
        val second = AudioAnalyzer.analyze(samples.copyOf(), 11025)
        for (difficulty in Difficulty.entries) {
            assertEquals(
                ChartGenerator.generate(first, difficulty).toCanonicalJson(),
                ChartGenerator.generate(second, difficulty).toCanonicalJson(),
            )
        }
        assertNotEquals(
            ChartGenerator.generate(first, Difficulty.EXTREME, 0).notes,
            ChartGenerator.generate(first, Difficulty.EXTREME, 1).notes,
        )
    }

    @Test fun `full length charts have five contiguous ordered stages`() {
        val analysis = regularAnalysis()
        val chart = ChartGenerator.generate(analysis, Difficulty.NORMAL)
        assertEquals(5, chart.stages.size)
        assertEquals(0.0, chart.stages.first().startSeconds, 0.0)
        assertEquals(analysis.durationSeconds, chart.stages.last().endSeconds, 0.0)
        for ((index, stage) in chart.stages.withIndex()) {
            assertEquals(index, stage.index)
            assertTrue(stage.endSeconds > stage.startSeconds)
            if (index > 0) assertEquals(chart.stages[index - 1].endSeconds, stage.startSeconds, 0.0)
        }
    }

    @Test fun `frequency transition attracts a stage boundary`() {
        val rate = 11025
        val duration = 40.0
        val pcm = FloatArray((rate * duration).toInt()) { index ->
            val t = index.toDouble() / rate
            val frequency = if (t < 9.2) 90.0 else 1800.0
            (0.3 * sin(2 * PI * frequency * t)).toFloat()
        }
        val analysis = AudioAnalyzer.analyze(pcm, rate)
        assertTrue(analysis.boundaryCandidates.any { abs(it.timeSeconds - 9.2) < 0.3 })
        val chart = ChartGenerator.generate(analysis, Difficulty.NORMAL)
        assertEquals(9.2, chart.stages[1].startSeconds, 0.4)
    }

    @Test fun `difficulty and stage progression increase density on a regular rhythm`() {
        val charts = Difficulty.entries.map { ChartGenerator.generate(regularAnalysis(), it) }
        assertTrue("Counts ${charts.map { it.notes.size }}", charts.zipWithNext().all { (a, b) -> b.notes.size > a.notes.size })
        for (chart in charts) {
            val first = chart.notes.count { it.stage == 0 }
            val last = chart.notes.count { it.stage == 4 }
            assertTrue("${chart.difficulty}: first=$first last=$last", last > first)
        }
    }

    @Test fun `every difficulty remains playable with two fingers and no duplicate lanes`() {
        for (difficulty in Difficulty.entries) {
            val chart = ChartGenerator.generate(regularAnalysis(), difficulty)
            assertEquals(chart.notes.sortedWith(compareBy<Note> { it.timeSeconds }.thenBy { it.lane }), chart.notes)
            for ((time, group) in chart.notes.groupBy { it.timeSeconds }) {
                assertTrue(group.size <= 2)
                assertEquals(group.size, group.map { it.lane }.distinct().size)
                assertTrue(time >= 0.0 && time < chart.durationSeconds)
                assertTrue(group.all { it.lane in 0..2 && it.stage in 0..4 })
                assertTrue(group.all {
                    val stage = chart.stages[it.stage]
                    it.timeSeconds >= stage.startSeconds && it.timeSeconds < stage.endSeconds
                })
            }
            for (lane in 0..2) {
                val laneNotes = chart.notes.filter { it.lane == lane }
                assertTrue(laneNotes.zipWithNext().all { (a, b) -> b.timeSeconds - a.timeSeconds >= 0.119 })
            }
        }
    }

    @Test fun `a repeated part plays the lanes of its first occurrence`() {
        // Task 5.3 (a chorus recognisable by its motif, not a random change of lanes). Bars of two seconds from
        // 0.5 s; parts A, B and A again of eight bars each, the rest one part of its own.
        val bars = (0 until 49).map { Bar(.5 + it * 2.0, .5) }
        val parts = listOf(SongPart(.5, 16.5, 8, 0), SongPart(16.5, 32.5, 8, 1), SongPart(32.5, 48.5, 8, 0), SongPart(48.5, 96.5, 24, 2))
        val analysis = regularAnalysis().copy(bars = bars, parts = parts)
        for (level in listOf(Difficulty.NORMAL, Difficulty.HARD, Difficulty.EXTREME)) {
            val chart = ChartGenerator.generate(analysis, level)
            val lanes = chart.notes.groupBy { it.timeSeconds }.mapValues { (_, group) -> group.map { it.lane }.sorted() }
            val first = lanes.filterKeys { it >= .5 && it < 16.5 }
            val pairs = first.keys.mapNotNull { t -> lanes[t + 32.0]?.let { first.getValue(t) to it } }
            assertTrue("$level: ${pairs.size} of ${first.size} note times repeat", pairs.size >= first.size * .8)
            // The second occurrence keeps the lanes; its first escalation step may add a lane for a double hit.
            val same = pairs.count { (a, b) -> a == b || b.containsAll(a) }
            assertTrue("$level: $same of ${pairs.size} repeated note times keep their lanes", same >= pairs.size * .9)
            if (level >= Difficulty.HARD) assertTrue("$level: no double hit added on a first beat",
                pairs.any { (a, b) -> b.size > a.size })
            // The repeat plays the first occurrence's note times, not more.
            val later = lanes.keys.filter { it >= 32.5 && it < 48.5 }
            val extra = later.count { t -> lanes[t - 32.0] == null }
            assertTrue("$level: $extra of ${later.size} note times of the repeat are not in the first occurrence", extra <= later.size * .1)
            assertEquals(chart.toCanonicalJson(), ChartGenerator.generate(analysis, level).toCanonicalJson())
        }
    }

    @Test fun `silence empty and very short input stay safe without invented notes`() {
        for (pcm in listOf(floatArrayOf(), FloatArray(11025 * 25), FloatArray(30), floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY))) {
            val analysis = AudioAnalyzer.analyze(pcm, 11025)
            assertTrue(analysis.onsets.isEmpty())
            assertNull(analysis.estimatedBpm)
            for (difficulty in Difficulty.entries) {
                val chart = ChartGenerator.generate(analysis, difficulty)
                assertTrue(chart.notes.isEmpty())
                assertTrue(chart.stages.all { it.endSeconds > it.startSeconds })
            }
        }
    }

    @Test fun `fingerprint changes with PCM and sample rate`() {
        val pcm = FloatArray(1000) { if (it == 500) 0.5f else 0f }
        val original = AudioAnalyzer.analyze(pcm, 11025).fingerprint
        pcm[500] = 0.6f
        assertNotEquals(original, AudioAnalyzer.analyze(pcm, 11025).fingerprint)
        pcm[500] = 0.5f
        assertNotEquals(original, AudioAnalyzer.analyze(pcm, 22050).fingerprint)
    }

    private fun regularAnalysis() = AudioAnalysis(
        durationSeconds = 100.0,
        fingerprint = "1a".repeat(32),
        sampleRate = 11025,
        estimatedBpm = 120.0,
        onsets = (0 until 792).map { Onset(0.5 + it * 0.125, 0.8) },
        boundaryCandidates = emptyList(),
    )

    private fun pulses(duration: Double, rate: Int, times: List<Double>): FloatArray {
        val samples = FloatArray((duration * rate).toInt())
        for (time in times) {
            val start = (time * rate).roundToInt()
            for (j in 0 until (0.045 * rate).toInt()) {
                if (start + j !in samples.indices) break
                val t = j.toDouble() / rate
                samples[start + j] += (0.8 * exp(-t * 70) * cos(2 * PI * 160 * t)).toFloat()
            }
        }
        return samples
    }
}
