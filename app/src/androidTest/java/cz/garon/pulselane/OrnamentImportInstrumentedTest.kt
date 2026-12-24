package cz.garon.pulselane

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.HoldGame
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/** An encoded harmonic tone fixture with three nonrepeating, independently timed ornaments. */
@RunWith(AndroidJUnit4::class)
class OrnamentImportInstrumentedTest {
    @Test fun importedHarmonicOrnamentsKeepMeasuredAttacksAfterAStraightIntro() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val temporary = File(context.cacheDir, "ornament-import-${UUID.randomUUID()}")
        check(temporary.mkdir())
        try {
            val rate = 22050
            val intro = List(96) { index -> Tone(1.0 + index * .25, 262.0, .8) }
            val figures = listOf(
                listOf(30.0, 30.205, 30.386),
                listOf(33.0, 33.218, 33.387),
                listOf(36.0, 36.192, 36.403),
            )
            val ornaments = figures.flatMap { times ->
                times.mapIndexed { index, time -> Tone(time, listOf(294.0, 330.0, 370.0)[index], .8) }
            }
            val score = intro + ornaments
            val source = File(temporary, "harmonic-ornaments.wav")
            writeWave(source, rate, score)
            val repository = SongRepository(context, File(temporary, "library"))
            val song = repository.importFile(source)
            val stored = repository.get(song.id)
            val pcm = AudioDecoder.decode(source)
            assertEquals("Android decoded the full source timeline", 40.0,
                pcm.size.toDouble() / AudioDecoder.SAMPLE_RATE, 1.0 / AudioDecoder.SAMPLE_RATE)
            val rests = listOf(.1.. .9, 25.0..29.9, 30.6..32.9, 33.6..35.9, 36.6..39.9)
            for (rest in rests) {
                val start = (rest.start * AudioDecoder.SAMPLE_RATE).roundToInt()
                val end = (rest.endInclusive * AudioDecoder.SAMPLE_RATE).roundToInt()
                assertTrue("Known source rest $rest decodes to silence", (start..end).all { pcm[it] == 0f })
            }
            val analysis = AudioAnalyzer.analyze(pcm, AudioDecoder.SAMPLE_RATE)
            val candidates = analysis.onsets + analysis.percussion + analysis.bass + analysis.melody
            val detectedOrnaments = ornaments.count { tone ->
                candidates.any { abs(it.timeSeconds - tone.time) <= .040 }
            }
            assertEquals("Detector must supply all nine ornament attacks before evaluating mapper coverage",
                9, detectedOrnaments)
            val measuredMilliseconds = candidates.mapTo(hashSetOf()) { (it.timeSeconds * 1000).roundToLong() }
            val generated = ChartGenerator.generateAll(analysis)
            val explicitVariants = Difficulty.entries.associateWith { 3 }
            val alternative = ChartGenerator.generateAll(analysis, explicitVariants)
            val repeatedAlternative = ChartGenerator.generateAll(analysis, explicitVariants)
            assertEquals(Difficulty.entries.toSet(), stored.charts.keys)
            for (difficulty in Difficulty.entries) {
                val persisted = stored.charts.getValue(difficulty)
                assertEquals("$difficulty current mapper", ChartGenerator.ALGORITHM_VERSION, persisted.algorithmVersion)
                assertEquals("$difficulty independent decoded regeneration", persisted.toCanonicalJson(),
                    generated.getValue(difficulty).toCanonicalJson())
                assertEquals("$difficulty deterministic default", persisted.toCanonicalJson(),
                    ChartGenerator.generate(analysis, difficulty).toCanonicalJson())
                assertEquals("$difficulty deterministic explicit variant",
                    alternative.getValue(difficulty).toCanonicalJson(),
                    repeatedAlternative.getValue(difficulty).toCanonicalJson())
                assertEquals(3, alternative.getValue(difficulty).variant)
                for (chart in listOf(persisted, alternative.getValue(difficulty))) {
                    val label = "$difficulty / variant ${chart.variant}"
                    HoldGame.validateChart(chart)
                    assertEquals("$label stages", 5, chart.stages.size)
                    val heads = chart.notes.map { it.timeSeconds }.distinct()
                    assertTrue("$label has notes", heads.isNotEmpty())
                    assertTrue("$label all notes follow original tone attacks within 40ms",
                        heads.all { time -> score.any { abs(it.time - time) <= .040 } })
                    assertTrue("$label does not retime measured candidates",
                        heads.all { (it * 1000).roundToLong() in measuredMilliseconds })
                    assertFalse("$label does not invent heads in known rests",
                        heads.any { time -> rests.any { time in it } })
                    if (difficulty == Difficulty.HARD) {
                        val covered = ornaments.count { tone -> heads.any { abs(it - tone.time) <= .040 } }
                        assertTrue("$label preserves at least eight of nine ornament attacks: $covered/9", covered >= 8)
                        for (figure in figures) {
                            val matched = figure.map { expected -> heads.singleOrNull { abs(it - expected) <= .040 } }
                            for (index in 1..2) {
                                val before = matched[index - 1] ?: continue
                                val after = matched[index] ?: continue
                                assertTrue("$label preserves ornament spacing at ${figure[index]}",
                                    abs((after - before) - (figure[index] - figure[index - 1])) <= .040)
                            }
                        }
                        Log.i("PulseOrnament", "variant=${chart.variant} detector=$detectedOrnaments/9 mapped=$covered/9")
                    }
                }
            }
        } finally {
            assertTrue("Remove generated tone fixture and library", temporary.deleteRecursively())
        }
    }

    private data class Tone(val time: Double, val frequency: Double, val amplitude: Double)

    private fun writeWave(file: File, rate: Int, score: List<Tone>) {
        val pcm = FloatArray(40 * rate)
        val length = (.16 * rate).roundToInt()
        for (tone in score) {
            val start = (tone.time * rate).roundToInt()
            for (i in 0 until length) {
                val time = i.toDouble() / rate
                val attack = (time / .008).coerceIn(0.0, 1.0)
                val release = ((.16 - time) / .025).coerceIn(0.0, 1.0)
                val phase = 2 * PI * tone.frequency * time
                // Odd harmonics give a pitched reed-like/plucked tone, with an 8ms
                // amplitude attack and continuous decay instead of a drum transient.
                val wave = .60 * sin(phase) + .25 * sin(3 * phase) + .15 * sin(5 * phase)
                pcm[start + i] += (tone.amplitude * wave * attack * exp(-17 * time) * release).toFloat()
            }
        }
        val wav = ByteBuffer.allocate(44 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2)
            .put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(pcm.size * 2)
        for (sample in pcm) wav.putShort((sample * 32767).roundToInt().toShort())
        file.writeBytes(wav.array())
    }
}
