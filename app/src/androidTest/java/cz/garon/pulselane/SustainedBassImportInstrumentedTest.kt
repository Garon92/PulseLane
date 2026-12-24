package cz.garon.pulselane

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.HoldGame
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/** Actual Android import: constant bass harmonics are not a sequence of separate strikes. */
@RunWith(AndroidJUnit4::class)
class SustainedBassImportInstrumentedTest {
    @Test fun steadyBassDoesNotBecomeRepeatedHeadsWhileRealKicksAndTonesRemain() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val temporary = File(context.cacheDir, "sustained-bass-${UUID.randomUUID()}")
        check(temporary.mkdir())
        val reportFile = File(context.filesDir, "sustained-bass-import-report.json")
        val report = JSONObject().put("schema_version", 1).put("status", "running")
            .put("algorithm_version", ChartGenerator.ALGORITHM_VERSION)
            .put("limits", "Synthetic mono WAV, constant 55+110Hz harmonics followed by separated attacks. " +
                "Does not establish acoustic loudness on a phone, real-song quality, or complete thumb recovery.")
        fun saveReport() = reportFile.writeText(report.toString(2))
        saveReport()
        try {
            val kicks = List(12) { 10.2 + it * .5 }
            val tones = List(8) { 18.2 + it * .65 }
            val references = kicks + tones
            val rests = listOf(8.0..10.0, 16.0..18.0, 23.0..24.9)
            val source = File(temporary, "steady-bass-then-attacks.wav")
            writeWave(source, kicks, tones)
            report.put("source_sha256", hex(MessageDigest.getInstance("SHA-256").digest(source.readBytes())))
                .put("kick_reference_seconds", JSONArray(kicks)).put("tone_reference_seconds", JSONArray(tones))
            saveReport()
            val repository = SongRepository(context, File(temporary, "library"))
            val imported = repository.importFile(source)
            val stored = repository.get(imported.id)
            val pcm = AudioDecoder.decode(source)
            assertEquals("Decoder preserves the full source duration", 25.0,
                pcm.size.toDouble() / AudioDecoder.SAMPLE_RATE, 1.0 / AudioDecoder.SAMPLE_RATE)
            for (rest in rests) {
                val from = (rest.start * AudioDecoder.SAMPLE_RATE).roundToInt()
                val to = (rest.endInclusive * AudioDecoder.SAMPLE_RATE).roundToInt()
                assertTrue("Known source rest $rest is truly silent", (from..to).all { pcm[it] == 0f })
            }
            val analysis = AudioAnalyzer.analyze(pcm, AudioDecoder.SAMPLE_RATE)
            val layers = listOf("primary" to analysis.onsets, "percussion" to analysis.percussion,
                "bass" to analysis.bass, "melody" to analysis.melody)
            val candidates = layers.flatMap { it.second }
            val measured = candidates.mapTo(hashSetOf()) { (it.timeSeconds * 1000).roundToLong() }
            val detectedKicks = kicks.count { time -> candidates.any { abs(it.timeSeconds - time) <= .040 } }
            val detectedTones = tones.count { time -> candidates.any { abs(it.timeSeconds - time) <= .040 } }
            val sustainCandidates = JSONArray().apply {
                for ((layer, events) in layers) for (event in events) {
                    if (event.timeSeconds !in .35..7.8) continue
                    put(JSONObject().put("layer", layer).put("time", event.timeSeconds)
                        .put("strength", event.strength).put("definition", event.definition ?: JSONObject.NULL)
                        .put("recurring_strike", event.recurringStrike))
                }
            }
            report.put("pcm_fingerprint", analysis.fingerprint).put("analysis_version", analysis.analysisVersion)
                .put("detected_kicks", detectedKicks).put("detected_tones", detectedTones)
                .put("sustain_candidates", sustainCandidates)
            val generated = ChartGenerator.generateAll(analysis)
            val variants = Difficulty.entries.associateWith { 3 }
            val alternative = ChartGenerator.generateAll(analysis, variants)
            val repeatedAlternative = ChartGenerator.generateAll(analysis, variants)
            // Export all observations before the first assertion so the old detector's
            // full failure remains inspectable even when Easy is the first failing map.
            val observations = JSONArray()
            for (difficulty in Difficulty.entries) {
                for (chart in listOf(stored.charts.getValue(difficulty), alternative.getValue(difficulty))) {
                    val heads = chart.notes.map { it.timeSeconds }.distinct()
                    observations.put(JSONObject().put("difficulty", difficulty.name).put("variant", chart.variant)
                        .put("sustain_head_seconds", JSONArray(heads.filter { it in .35..7.8 }))
                        .put("initial_bass_head_seconds", JSONArray(heads.filter { it in .16.. .30 }))
                        .put("kick_coverage", kicks.count { time -> heads.any { abs(it - time) <= .040 } })
                        .put("tone_coverage", tones.count { time -> heads.any { abs(it - time) <= .040 } })
                        .put("unexpected_head_seconds", JSONArray(heads.filter { time ->
                            time !in .16.. .30 && references.none { abs(it - time) <= .040 }
                        })))
                }
            }
            report.put("charts", observations)
            saveReport()
            assertEquals("Detector must retain the twelve real separated kicks", 12, detectedKicks)
            assertEquals("Detector must retain the eight harmonic tone attacks", 8, detectedTones)
            assertEquals(Difficulty.entries.toSet(), stored.charts.keys)
            for (difficulty in Difficulty.entries) {
                val persisted = stored.charts.getValue(difficulty)
                assertEquals("$difficulty current mapper", ChartGenerator.ALGORITHM_VERSION, persisted.algorithmVersion)
                assertEquals("$difficulty independent decoded regeneration", persisted.toCanonicalJson(),
                    generated.getValue(difficulty).toCanonicalJson())
                assertEquals("$difficulty deterministic default", persisted.toCanonicalJson(),
                    ChartGenerator.generate(analysis, difficulty).toCanonicalJson())
                assertEquals("$difficulty deterministic explicit variant",
                    alternative.getValue(difficulty).toCanonicalJson(), repeatedAlternative.getValue(difficulty).toCanonicalJson())
                assertEquals(3, alternative.getValue(difficulty).variant)
                for (chart in listOf(persisted, alternative.getValue(difficulty))) {
                    val label = "$difficulty / variant ${chart.variant}"
                    HoldGame.validateChart(chart)
                    assertEquals("$label five stages", 5, chart.stages.size)
                    val heads = chart.notes.map { it.timeSeconds }.distinct()
                    assertTrue("$label contains real attacks", heads.isNotEmpty())
                    assertFalse("$label constant bass is not repeated strikes: ${heads.filter { it in .35..7.8 }}",
                        heads.any { it in .35..7.8 })
                    // The physical bass envelope rises from .20 to .25s. A single
                    // onset near that rise is legitimate; interior cycles are not.
                    assertTrue("$label at most one initial bass attack", heads.count { it in .16.. .30 } <= 1)
                    assertTrue("$label all later heads follow known attacks within 40ms",
                        heads.all { time -> time in .16.. .30 || references.any { abs(it - time) <= .040 } })
                    assertTrue("$label no grid retiming", heads.all { (it * 1000).roundToLong() in measured })
                    assertFalse("$label no notes in known silence", heads.any { time -> rests.any { time in it } })
                    val kickCoverage = kicks.count { time -> heads.any { abs(it - time) <= .040 } }
                    val toneCoverage = tones.count { time -> heads.any { abs(it - time) <= .040 } }
                    if (difficulty == Difficulty.HARD) {
                        assertTrue("$label preserves real kicks: $kickCoverage/12", kickCoverage >= 9)
                        assertTrue("$label preserves pitched attacks: $toneCoverage/8", toneCoverage >= 6)
                    }
                    if (difficulty == Difficulty.EXTREME) {
                        assertTrue("$label preserves real kicks: $kickCoverage/12", kickCoverage >= 11)
                        assertTrue("$label preserves pitched attacks: $toneCoverage/8", toneCoverage >= 7)
                    }
                    Log.i("PulseSustainedBass", "$label sustainHeads=0 kicks=$kickCoverage/12 tones=$toneCoverage/8")
                }
            }
            report.put("status", "passed")
        } catch (error: Throwable) {
            report.put("status", "failed").put("error", "${error.javaClass.simpleName}: ${error.message}")
            throw error
        } finally {
            report.put("temporary_audio_removed", temporary.deleteRecursively())
            saveReport()
        }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun writeWave(file: File, kicks: List<Double>, tones: List<Double>) {
        val rate = 22050
        val pcm = FloatArray(25 * rate)
        val sustainStart = (.2 * rate).roundToInt()
        val sustainEnd = (7.8 * rate).roundToInt()
        for (index in sustainStart until sustainEnd) {
            val time = (index - sustainStart).toDouble() / rate
            val remaining = (sustainEnd - index).toDouble() / rate
            val envelope = min(time / .050, remaining / .050).coerceIn(0.0, 1.0)
            pcm[index] = (.08 * (sin(2 * PI * 55 * time) + sin(2 * PI * 110 * time)) * envelope).toFloat()
        }
        for (start in kicks) {
            val first = (start * rate).roundToInt()
            for (index in 0 until (.22 * rate).roundToInt()) {
                val time = index.toDouble() / rate
                val attack = (time / .002).coerceIn(0.0, 1.0)
                val release = ((.22 - time) / .015).coerceIn(0.0, 1.0)
                val body = .8 * sin(2 * PI * 55 * time) + .2 * sin(2 * PI * 110 * time)
                pcm[first + index] += (.6 * body * attack * exp(-22 * time) * release).toFloat()
            }
        }
        val pitches = listOf(294.0, 330.0, 370.0, 415.0, 440.0, 494.0, 440.0, 330.0)
        for ((note, start) in tones.withIndex()) {
            val first = (start * rate).roundToInt()
            for (index in 0 until (.16 * rate).roundToInt()) {
                val time = index.toDouble() / rate
                val attack = (time / .008).coerceIn(0.0, 1.0)
                val release = ((.16 - time) / .025).coerceIn(0.0, 1.0)
                val phase = 2 * PI * pitches[note] * time
                val body = .60 * sin(phase) + .25 * sin(3 * phase) + .15 * sin(5 * phase)
                pcm[first + index] += (.65 * body * attack * exp(-17 * time) * release).toFloat()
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
