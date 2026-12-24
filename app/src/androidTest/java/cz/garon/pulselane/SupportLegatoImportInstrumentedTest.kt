package cz.garon.pulselane

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.ChartInvariants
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
import kotlin.math.roundToInt
import kotlin.math.sin

/** Real decoder/import protection for spectral pitch changes without separate amplitude attacks. */
@RunWith(AndroidJUnit4::class)
class SupportLegatoImportInstrumentedTest {
    @Test fun measuredLegatoRemainsPlayableAndSilentEdgesStayEmpty() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "support-legato-${UUID.randomUUID()}")
        check(directory.mkdir())
        val reportFile = File(context.filesDir, "support-legato-import-report.json")
        val report = JSONObject().put("status", "running").put("schema_version", 1)
            .put("algorithm_version", ChartGenerator.ALGORITHM_VERSION)
            .put("scope", "Actual mono WAV import and decoded pitch-change protection. " +
                "Silent edges are a control; they do not prove rejection of real-song spectral padding. " +
                "Known weak auxiliary-event eligibility is covered by the independent core fixture.")
            .put("minimum_reference_coverage", JSONObject().put("HARD", 16).put("EXTREME", 20))
            .put("baseline_contract", "Byte-identical WAV and canonical PCM on frozen v18 EXTREME " +
                "retain 16/32 references in variants 0 and 3. New HARD inherits that tier; " +
                "this is a preservation check, not a claimed recall improvement.")
        fun save() = reportFile.writeText(report.toString(2))
        save()
        try {
            val references = List(32) { 8.0 + it * .25 }
            val source = File(directory, "continuous-legato.wav")
            writeWave(source)
            report.put("source_sha256", MessageDigest.getInstance("SHA-256").digest(source.readBytes())
                .joinToString("") { "%02x".format(it.toInt() and 255) })
                .put("reference_seconds", JSONArray(references))
            val repository = SongRepository(context, File(directory, "library"))
            val imported = repository.importFile(source)
            val stored = repository.get(imported.id)
            val pcm = AudioDecoder.decode(source)
            assertEquals(24.0, pcm.size.toDouble() / AudioDecoder.SAMPLE_RATE, 1.0 / AudioDecoder.SAMPLE_RATE)
            assertTrue((0 until 8 * AudioDecoder.SAMPLE_RATE).all { pcm[it] == 0f })
            assertTrue((16 * AudioDecoder.SAMPLE_RATE until pcm.size).all { pcm[it] == 0f })
            val analysis = AudioAnalyzer.analyze(pcm, AudioDecoder.SAMPLE_RATE)
            val independentlyGenerated = ChartGenerator.generateAll(analysis)
            val variants = Difficulty.entries.associateWith { 3 }
            val alternative = ChartGenerator.generateAll(analysis, variants)
            val repeatAlternative = ChartGenerator.generateAll(analysis, variants)
            val observations = JSONArray()
            for (difficulty in Difficulty.entries) {
                for (chart in listOf(stored.charts.getValue(difficulty), alternative.getValue(difficulty))) {
                    val times = chart.notes.map { it.timeSeconds }.distinct()
                    observations.put(JSONObject().put("difficulty", difficulty.name).put("variant", chart.variant)
                        .put("heads", JSONArray(times))
                        .put("coverage", references.count { time -> times.any { abs(it - time) <= .040 } }))
                }
            }
            report.put("pcm_fingerprint", analysis.fingerprint).put("analysis_version", analysis.analysisVersion)
                .put("melody_candidates", analysis.melody.size)
                .put("weak_auxiliary_candidates", (analysis.bass + analysis.melody).count {
                    it.strength < .45 && (it.definition ?: 1.0) < .40
                }).put("charts", observations)
            save()
            assertTrue("Decoder/analyzer retain the genuine pitch changes",
                analysis.melody.count { it.timeSeconds in 8.1..15.9 } >= 23)
            assertEquals(Difficulty.entries.toSet(), stored.charts.keys)
            for (difficulty in Difficulty.entries) {
                val persisted = stored.charts.getValue(difficulty)
                assertEquals("Independent decoded regeneration for $difficulty", persisted.toCanonicalJson(),
                    independentlyGenerated.getValue(difficulty).toCanonicalJson())
                assertEquals(alternative.getValue(difficulty).toCanonicalJson(),
                    repeatAlternative.getValue(difficulty).toCanonicalJson())
                for (chart in listOf(persisted, alternative.getValue(difficulty))) {
                    HoldGame.validateChart(chart)
                    val times = chart.notes.map { it.timeSeconds }.distinct()
                    assertTrue("No new notes in leading or trailing silence", times.all { it in 7.95..16.05 })
                    // Task 4.7: a head lies on a measured event, or on the beat grid next to one (the shared rule, as in
                    // LocalCorpusInstrumentedTest); the exact event times this test once required predate that alignment.
                    assertEquals("Every head is on a measured event or next to one on the beat grid", emptyList<ChartInvariants.Violation>(),
                        ChartInvariants.onEvents(chart, analysis))
                    val covered = references.count { reference -> times.any { abs(it - reference) <= .040 } }
                    if (difficulty >= Difficulty.HARD) {
                        // Frozen v18 EXTREME covers 16 references on this exact
                        // decoded WAV. Its inherited HARD tier must preserve it.
                        val minimum = if (difficulty == Difficulty.HARD) 16 else 20
                        assertTrue("$difficulty variant${chart.variant} retains the legato voice: $covered/32", covered >= minimum)
                    }
                }
            }
            report.put("status", "passed")
        } catch (error: Throwable) {
            report.put("status", "failed").put("error", "${error.javaClass.simpleName}: ${error.message}")
            throw error
        } finally {
            report.put("temporary_audio_removed", directory.deleteRecursively())
            save()
        }
    }

    private fun writeWave(file: File) {
        val rate = 22050
        val samples = 24 * rate
        val wav = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + samples * 2)
            .put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(samples * 2)
        val pitches = doubleArrayOf(220.0, 330.0, 440.0, 275.0)
        for (i in 0 until samples) {
            val time = i.toDouble() / rate
            val sample = if (time < 8 || time >= 16) 0.0 else {
                val phrase = time - 8
                val pitch = pitches[(phrase * 4).toInt() % pitches.size]
                .14 * sin(2 * PI * pitch * (phrase % .25))
            }
            wav.putShort((sample * 32767).roundToInt().toShort())
        }
        file.writeBytes(wav.array())
    }
}
