package cz.garon.pulselane

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.Chart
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
import kotlin.math.sin

/** Original WAV score, encoded then decoded/imported by Android; no supplied tempo estimate. */
@RunWith(AndroidJUnit4::class)
class LocalRhythmInstrumentedTest {
    @Test fun importedTempoChangeKeepsLateSwingAndSilenceAcrossDeterministicVariants() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val temporary = File(context.cacheDir, "local-rhythm-${UUID.randomUUID()}")
        check(temporary.mkdir())
        try {
            val rate = 22050
            val duration = 64.0
            val intro = List(96) { Strike(.12 + it * .25, if (it % 2 == 0) .9 else .5) }
            val swing = (0 until 48).flatMap { beat ->
                val time = 30.12 + beat * .65
                listOf(Strike(time, .9), Strike(time + .65 * 2.0 / 3.0, .5))
            }
            val score = intro + swing
            val audio = File(temporary, "straight-then-swing.wav")
            writeWave(audio, rate, duration, score)
            val repository = SongRepository(context, File(temporary, "library"))
            val imported = repository.importFile(audio)
            val restored = repository.get(imported.id)
            val pcm = AudioDecoder.decode(audio)
            assertEquals("Android decoded the complete WAV", duration,
                pcm.size.toDouble() / AudioDecoder.SAMPLE_RATE, 1.0 / AudioDecoder.SAMPLE_RATE)
            assertTrue("Decoded interlude is actually silent",
                pcm.sliceArray((24.1 * AudioDecoder.SAMPLE_RATE).toInt() until
                    (29.9 * AudioDecoder.SAMPLE_RATE).toInt()).all { it == 0f })
            val analysis = AudioAnalyzer.analyze(pcm, AudioDecoder.SAMPLE_RATE)
            val lateSwing = swing.drop(48)
            val lateOffbeats = lateSwing.filterIndexed { index, _ -> index % 2 == 1 }
            val detected = analysis.onsets + analysis.percussion + analysis.bass + analysis.melody
            val detectedOffbeats = lateOffbeats.count { strike ->
                detected.any { abs(it.timeSeconds - strike.time) <= .040 }
            }
            assertTrue("Detector supplies late swing offbeats $detectedOffbeats/${lateOffbeats.size}",
                detectedOffbeats >= 22)
            // Both rhythms deliberately share a timbre. The mapper must infer local
            // timing from audio instead of receiving the fixture's .5/.65 beat lengths.
            val generated = ChartGenerator.generateAll(analysis)
            assertEquals(Difficulty.entries.toSet(), restored.charts.keys)
            val variants = Difficulty.entries.associateWith { 3 }
            val alternative = ChartGenerator.generateAll(analysis, variants)
            val repeatedAlternative = ChartGenerator.generateAll(analysis, variants)
            for (difficulty in Difficulty.entries) {
                val chart = restored.charts.getValue(difficulty)
                assertEquals("$difficulty current mapper", ChartGenerator.ALGORITHM_VERSION, chart.algorithmVersion)
                assertEquals("$difficulty independent decode and generation", chart.toCanonicalJson(),
                    generated.getValue(difficulty).toCanonicalJson())
                assertEquals("$difficulty deterministic default", chart.toCanonicalJson(),
                    ChartGenerator.generate(analysis, difficulty).toCanonicalJson())
                assertEquals("$difficulty deterministic explicit variant",
                    alternative.getValue(difficulty).toCanonicalJson(),
                    repeatedAlternative.getValue(difficulty).toCanonicalJson())
                assertEquals(3, alternative.getValue(difficulty).variant)
                for (candidate in listOf(chart, alternative.getValue(difficulty))) {
                    val label = "$difficulty / variant ${candidate.variant}"
                    HoldGame.validateChart(candidate)
                    assertEquals("$label five stages", 5, candidate.stages.size)
                    val heads = candidate.notes.map { it.timeSeconds }.distinct()
                    assertTrue("$label nonempty", heads.isNotEmpty())
                    assertTrue("$label heads follow known audio attacks within 40ms",
                        heads.all { time -> score.any { abs(it.time - time) <= .040 } })
                    assertFalse("$label no invented notes during the silent interlude",
                        heads.any { it in 24.1..29.9 })
                    if (difficulty == Difficulty.HARD) assertLateSwing(candidate, lateSwing)
                }
            }
            Log.i("PulseLocalRhythm", "decodedRate=${AudioDecoder.SAMPLE_RATE} " +
                "estimatedBpm=${analysis.estimatedBpm} tempoConfidence=${analysis.tempo?.confidence} " +
                "detectedOnsets=${analysis.onsets.size}")
        } finally {
            assertTrue("Remove generated WAV and test library", temporary.deleteRecursively())
        }
    }

    private fun assertLateSwing(chart: Chart, tail: List<Strike>) {
        val heads = chart.notes.map { it.timeSeconds }.distinct()
        val covered = tail.count { strike -> heads.any { abs(it - strike.time) <= .040 } }
        val offbeats = tail.filterIndexed { index, _ -> index % 2 == 1 }
        val offbeatsCovered = offbeats.count { strike -> heads.any { abs(it - strike.time) <= .040 } }
        // 24 complete swing beats -> 48 independently known attacks. Requiring
        // 36 total plus 18 offbeats requires the long-short swing figure itself.
        assertTrue("Hard variant ${chart.variant}: late swing coverage $covered/${tail.size}",
            covered * 4 >= tail.size * 3)
        assertTrue("Hard variant ${chart.variant}: late swing offbeats $offbeatsCovered/${offbeats.size}",
            offbeatsCovered * 4 >= offbeats.size * 3)
        Log.i("PulseLocalRhythm", "variant=${chart.variant} lateSwing=$covered/${tail.size} " +
            "offbeats=$offbeatsCovered/${offbeats.size}")
    }

    private data class Strike(val time: Double, val amplitude: Double)

    private fun writeWave(file: File, rate: Int, duration: Double, score: List<Strike>) {
        val pcm = FloatArray((duration * rate).roundToInt())
        val length = (.15 * rate).roundToInt()
        for (strike in score) {
            val start = (strike.time * rate).roundToInt()
            for (i in 0 until length) {
                val time = i.toDouble() / rate
                val endFade = ((.15 - time) / .01).coerceIn(0.0, 1.0)
                val wave = (.8 * sin(2 * PI * 110 * time) + .2 * sin(2 * PI * 2400 * time)) *
                    exp(-32 * time) * endFade
                pcm[start + i] += (strike.amplitude * wave).toFloat()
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
