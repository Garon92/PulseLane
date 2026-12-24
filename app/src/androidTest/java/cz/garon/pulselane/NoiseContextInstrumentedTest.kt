package cz.garon.pulselane

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.Onset
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Random
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/** Fixed clean/noisy acoustic pair. Missing detector evidence is reported, never synthesized. */
@RunWith(AndroidJUnit4::class)
class NoiseContextInstrumentedTest {
    @Test fun importedLowRustlesDoNotEraseClearHarmonicFiguresOrBecomeNotes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runId = UUID.randomUUID().toString()
        val temporary = File(context.cacheDir, "noise-context-$runId")
        check(temporary.mkdir())
        val caseReports = JSONArray()
        val report = JSONObject().put("schema_version", 1).put("run_id", runId)
            .put("algorithm_version", ChartGenerator.ALGORITHM_VERSION).put("status", "running")
            .put("scope", "PENDING_DETECTOR_EVIDENCE").put("cases", caseReports)
            .put("limits", "Synthetic mono harmonic tones; exact silence; three fixed low rustles. " +
                "Candidate evidence alone does not establish an older mapper failure or audible music quality. " +
                "No complete thumb recovery audit is implemented in this test.")
        val reportFile = File(context.filesDir, "noise-context-report.json")
        fun saveReport() = reportFile.writeText(report.toString(2))
        saveReport()
        try {
            val intro = List(96) { Tone(1.0 + it * .25, 262.0) }
            val starts = listOf(30.0, 34.0, 37.0)
            val figures = starts.flatMap { start ->
                listOf(294.0, 330.0, 370.0, 415.0, 440.0, 494.0).mapIndexed { index, pitch ->
                    Tone(start + index * .2, pitch)
                }
            }
            val score = intro + figures
            val rustles = starts.mapIndexed { index, start ->
                Rustle(start + .1, listOf(.025, .040, .060)[index], 9151L + index)
            }
            val rests = listOf(.1.. .9, 25.0..29.9, 31.2..33.9, 35.2..36.9, 38.2..39.9)
            report.put("figure_reference_seconds", JSONArray(figures.map { it.time }))
                .put("rustles", JSONArray().apply {
                    rustles.forEach { put(JSONObject().put("time", it.time).put("amplitude", it.amplitude).put("seed", it.seed)) }
                })
            val cleanCoverage = mutableMapOf<Int, Set<Int>>()
            var cleanPrimary = emptyList<Onset>()
            for (noisy in listOf(false, true)) {
                val name = if (noisy) "noisy" else "clean"
                val source = File(temporary, "$name.wav")
                writeWave(source, score, if (noisy) rustles else emptyList())
                val caseReport = JSONObject().put("case", name).put("status", "running")
                caseReports.put(caseReport)
                saveReport()
                val repository = SongRepository(context, File(temporary, "library-$name"))
                val imported = repository.importFile(source)
                val stored = repository.get(imported.id)
                val pcm = AudioDecoder.decode(source)
                assertEquals("$name full decoded timeline", 40.0,
                    pcm.size.toDouble() / AudioDecoder.SAMPLE_RATE, 1.0 / AudioDecoder.SAMPLE_RATE)
                for (rest in rests) {
                    val from = (rest.start * AudioDecoder.SAMPLE_RATE).roundToInt()
                    val until = (rest.endInclusive * AudioDecoder.SAMPLE_RATE).roundToInt()
                    assertTrue("$name known silent rest $rest", (from..until).all { pcm[it] == 0f })
                }
                val analysis = AudioAnalyzer.analyze(pcm, AudioDecoder.SAMPLE_RATE)
                val layers = listOf("primary" to analysis.onsets, "percussion" to analysis.percussion,
                    "bass" to analysis.bass, "melody" to analysis.melody)
                val candidates = layers.flatMap { it.second }
                val detectedFigures = figures.count { tone -> candidates.any { abs(it.timeSeconds - tone.time) <= .040 } }
                val candidateEvidence = JSONArray()
                for (rustle in rustles) {
                    val nearby = JSONArray()
                    for ((layer, events) in layers) for (event in events) {
                        if (abs(event.timeSeconds - rustle.time) > .040) continue
                        val bin = (event.timeSeconds * 20).toInt()
                        val aboveFloor = analysis.playableFloorDb?.let { floor ->
                            (bin..(bin + 2).coerceAtMost(analysis.energyDb.lastIndex)).any { analysis.energyDb[it] >= floor }
                        }
                        nearby.put(JSONObject().put("layer", layer).put("time", event.timeSeconds)
                            .put("strength", event.strength).put("definition", event.definition ?: JSONObject.NULL)
                            .put("recurring_strike", event.recurringStrike)
                            .put("above_playable_energy_floor", aboveFloor ?: JSONObject.NULL))
                    }
                    candidateEvidence.put(JSONObject().put("rustle_time", rustle.time).put("nearby_candidates", nearby))
                }
                val detectedRustles = rustles.count { rustle -> candidates.any { abs(it.timeSeconds - rustle.time) <= .040 } }
                val introducedPrimary = if (!noisy) 0 else rustles.count { rustle ->
                    analysis.onsets.any { abs(it.timeSeconds - rustle.time) <= .040 } &&
                        cleanPrimary.none { abs(it.timeSeconds - rustle.time) <= .040 }
                }
                caseReport.put("source_sha256", hex(MessageDigest.getInstance("SHA-256").digest(source.readBytes())))
                    .put("pcm_fingerprint", analysis.fingerprint).put("estimated_bpm", analysis.estimatedBpm ?: JSONObject.NULL)
                    .put("detected_figure_attacks", detectedFigures).put("expected_figure_attacks", figures.size)
                    .put("detected_rustle_locations", detectedRustles).put("new_primary_rustle_locations", introducedPrimary)
                    .put("intermediate_candidate_evidence", candidateEvidence)
                if (noisy) report.put("scope", when {
                    introducedPrimary > 0 -> "NEW_PRIMARY_INTERMEDIATE_PRESENT_PATH_UNCONFIRMED"
                    detectedRustles > 0 -> "INTERMEDIATE_PRESENT_BUT_NO_NEW_PRIMARY"
                    else -> "NO_INTERMEDIATE_CANDIDATE_PROBLEM_NOT_EXERCISED"
                })
                else cleanPrimary = analysis.onsets
                saveReport()
                assertEquals("$name detector supplies all clear figure attacks", figures.size, detectedFigures)
                val measured = candidates.mapTo(hashSetOf()) { (it.timeSeconds * 1000).roundToLong() }
                val generated = ChartGenerator.generateAll(analysis)
                val variants = Difficulty.entries.associateWith { 3 }
                val alternative = ChartGenerator.generateAll(analysis, variants)
                val repeatedAlternative = ChartGenerator.generateAll(analysis, variants)
                // Retain every observed chart before any quality assertion can fail,
                // including Hard coverage if an easier map first selects a rustle.
                caseReport.put("chart_observations", JSONArray().apply {
                    for (difficulty in Difficulty.entries) {
                        for (chart in listOf(stored.charts.getValue(difficulty), alternative.getValue(difficulty))) {
                            val heads = chart.notes.map { it.timeSeconds }.distinct()
                            val covered = figures.indices.filter { index -> heads.any { abs(it - figures[index].time) <= .040 } }
                            put(JSONObject().put("difficulty", difficulty.name).put("variant", chart.variant)
                                .put("unique_heads", heads.size).put("figure_coverage", covered.size)
                                .put("covered_reference_indices", JSONArray(covered))
                                .put("heads_outside_clear_score", JSONArray(heads.filter { time -> score.none { abs(it.time - time) <= .040 } })))
                        }
                    }
                })
                val coverageReport = JSONArray()
                caseReport.put("hard_coverage", coverageReport)
                saveReport()
                assertEquals(Difficulty.entries.toSet(), stored.charts.keys)
                for (difficulty in Difficulty.entries) {
                    val persisted = stored.charts.getValue(difficulty)
                    assertEquals("$name/$difficulty current mapper", ChartGenerator.ALGORITHM_VERSION, persisted.algorithmVersion)
                    assertEquals("$name/$difficulty explicit variant", 3, alternative.getValue(difficulty).variant)
                    assertEquals("$name/$difficulty independent decoded regeneration", persisted.toCanonicalJson(),
                        generated.getValue(difficulty).toCanonicalJson())
                    assertEquals("$name/$difficulty deterministic default", persisted.toCanonicalJson(),
                        ChartGenerator.generate(analysis, difficulty).toCanonicalJson())
                    assertEquals("$name/$difficulty deterministic explicit variant",
                        alternative.getValue(difficulty).toCanonicalJson(), repeatedAlternative.getValue(difficulty).toCanonicalJson())
                    for (chart in listOf(persisted, alternative.getValue(difficulty))) {
                        val label = "$name/$difficulty/variant${chart.variant}"
                        HoldGame.validateChart(chart)
                        assertEquals("$label five stages", 5, chart.stages.size)
                        val heads = chart.notes.map { it.timeSeconds }.distinct()
                        assertTrue("$label contains real notes", heads.isNotEmpty())
                        assertTrue("$label keeps only known clear tone attacks within 40ms",
                            heads.all { time -> score.any { abs(it.time - time) <= .040 } })
                        assertTrue("$label keeps measured candidate timing", heads.all { (it * 1000).roundToLong() in measured })
                        assertFalse("$label does not invent heads in silent rests", heads.any { time -> rests.any { time in it } })
                        if (difficulty == Difficulty.HARD) {
                            val covered = figures.indices.filterTo(mutableSetOf()) { index ->
                                heads.any { abs(it - figures[index].time) <= .040 }
                            }
                            coverageReport.put(JSONObject().put("variant", chart.variant).put("covered", covered.size)
                                .put("expected", figures.size).put("covered_reference_indices", JSONArray(covered.sorted()))
                                .put("missed_reference_seconds", JSONArray(figures.indices.filter { it !in covered }.map { figures[it].time })))
                            saveReport()
                            assertTrue("$label preserves at least 17/18 clear figure attacks: ${covered.size}", covered.size >= 17)
                            if (noisy) assertTrue("$label does not erase a clear-file attack",
                                covered.containsAll(cleanCoverage.getValue(chart.variant)))
                            else cleanCoverage[chart.variant] = covered
                            Log.i("PulseNoiseContext", "$label clearAttacks=${covered.size}/${figures.size} " +
                                "detectedRustles=$detectedRustles/3 newPrimary=$introducedPrimary/3")
                        }
                    }
                }
                caseReport.put("status", "passed")
                saveReport()
            }
            report.put("status", "passed")
        } catch (error: Throwable) {
            report.put("status", "failed").put("error", "${error.javaClass.simpleName}: ${error.message}")
            throw error
        } finally {
            report.put("temporary_audio_removed", temporary.deleteRecursively())
            saveReport()
            Log.i("PulseNoiseContext", "status=${report.getString("status")} scope=${report.getString("scope")}")
        }
    }

    private data class Tone(val time: Double, val frequency: Double)
    private data class Rustle(val time: Double, val amplitude: Double, val seed: Long)
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun writeWave(file: File, score: List<Tone>, rustles: List<Rustle>) {
        val rate = 22050
        val pcm = FloatArray(40 * rate)
        for (tone in score) {
            val start = (tone.time * rate).roundToInt()
            for (i in 0 until (.16 * rate).roundToInt()) {
                val time = i.toDouble() / rate
                val attack = (time / .008).coerceIn(0.0, 1.0)
                val release = ((.16 - time) / .025).coerceIn(0.0, 1.0)
                val phase = 2 * PI * tone.frequency * time
                val wave = .60 * sin(phase) + .25 * sin(3 * phase) + .15 * sin(5 * phase)
                pcm[start + i] += (.8 * wave * attack * exp(-17 * time) * release).toFloat()
            }
        }
        for (rustle in rustles) {
            val start = (rustle.time * rate).roundToInt()
            val noise = Random(rustle.seed)
            var previous = 0.0
            for (i in 0 until (.035 * rate).roundToInt()) {
                val time = i.toDouble() / rate
                val raw = noise.nextDouble() * 2 - 1
                val high = (raw - previous) * .5
                previous = raw
                val envelope = (time / .003).coerceIn(0.0, 1.0) * ((.035 - time) / .008).coerceIn(0.0, 1.0)
                pcm[start + i] += (rustle.amplitude * high * envelope).toFloat()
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
