package cz.garon.pulselane

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.ChartInvariants
import cz.garon.pulselane.core.AudioAnalysis
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Optional, local-only corpus. The runner supplies audio through run-as, never APK assets. */
@RunWith(AndroidJUnit4::class)
class LocalCorpusInstrumentedTest {
    @Test fun importsAndValidatesEveryLocalSong() {
        assumeTrue("Run scripts/verify-corpus.sh to provide the local audio corpus",
            InstrumentationRegistry.getArguments().getString("localCorpus") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // External app-specific test staging also works with the signed, non-debuggable APK.
        val staging = if (InstrumentationRegistry.getArguments().getString("externalCorpus") == "true")
            requireNotNull(context.getExternalFilesDir(null)) else context.filesDir
        val sourceRoot = File(staging, "local-corpus")
        val manifest = JSONObject(File(sourceRoot, "manifest.json").readText())
        val tracks = manifest.getJSONArray("tracks")
        assertTrue("Corpus must contain tracks", tracks.length() > 0)
        val repository = SongRepository(context)
        val results = JSONArray()
        val report = JSONObject().put("schema_version", 2)
            .put("algorithm_version", ChartGenerator.ALGORITHM_VERSION)
            .put("analysis_version", AudioAnalyzer.ANALYSIS_VERSION)
            .put("expected_tracks", tracks.length()).put("status", "running")
            .put("tracks", results)
        val reportFile = File(staging, "local-corpus-report.json")
        val songData = File(staging, "local-corpus-results").apply { mkdirs() }
        // Task 1.9: the canonical PCM this device decoded, for charts on the computer (`lab android`).
        val exportPcm = InstrumentationRegistry.getArguments().getString("corpusPcm") == "true"
        report.put("pcm_export", exportPcm)
        val failures = mutableListOf<String>()
        val importedIds = mutableSetOf<String>()
        fun saveReport() { reportFile.writeText(report.toString(2)) }
        saveReport()

        for (index in 0 until tracks.length()) {
            val track = tracks.getJSONObject(index)
            val filename = track.getString("device_filename")
            require(filename.matches(Regex("[0-9]+\\.mp3")))
            val audio = File(sourceRoot, filename)
            val result = JSONObject().put("id", track.getString("id"))
                .put("filename", track.getString("filename"))
                .put("spotify_url", track.optString("spotify_url"))
                .put("status", "running")
            results.put(result)
            saveReport()
            try {
                assertEquals("Staged file SHA-256", track.getString("sha256"), sha256(audio))
                val artists = track.getJSONArray("artists")
                val title = (0 until artists.length()).joinToString(", ") { artists.getString(it) } +
                    " - " + track.getString("title")
                val trackId = track.getString("id")
                require(trackId.matches(Regex("[a-z0-9-]+")))

                // Decode independently before import so existing matching audio can be
                // snapshotted without assuming that its encoded bytes equal this source.
                val verificationStart = SystemClock.elapsedRealtime()
                val pcmFile = if (exportPcm) File(songData, "$trackId.f32") else null
                val analysis = independentlyAnalyze(audio, title, track.getDouble("duration_seconds"), pcmFile)
                pcmFile?.let { result.put("pcm", JSONObject().put("file", it.name).put("rate", AudioDecoder.SAMPLE_RATE)
                    .put("samples", it.length() / 4).put("sha256", sha256(it))) }
                val libraryRoot = File(context.filesDir, "songs")
                val before = repository.list().associate { existing ->
                    existing.id to SavedSongSnapshot(
                        File(libraryRoot, "${existing.id}/song.json").readBytes(),
                        existing.charts.mapValues { it.value.toCanonicalJson() },
                        existing.charts.mapValues { ScoreStore.identity(it.value) },
                        if (existing.charts.values.all { it.fingerprint == analysis.fingerprint })
                            sha256(repository.audioFile(existing.id)) else null,
                    )
                }
                val matchingIds = before.filterValues { it.audioSha256 != null }.keys
                val preImportVerificationMs = SystemClock.elapsedRealtime() - verificationStart
                val start = SystemClock.elapsedRealtime()
                val song = repository.importFile(audio, title)
                result.put("import_ms", SystemClock.elapsedRealtime() - start)
                    .put("library_id", song.id)
                val postImportVerificationStart = SystemClock.elapsedRealtime()
                val previous = before[song.id]
                result.put("import_disposition", if (previous == null) "created" else "reused")
                if (matchingIds.isNotEmpty()) {
                    assertTrue("Existing canonical PCM must reuse a saved library ID", song.id in matchingIds)
                } else {
                    assertNull("Unrelated library song must not be reused", previous)
                }
                val documentBytes = File(libraryRoot, "${song.id}/song.json").readBytes()
                File(songData, "$trackId.json").writeBytes(documentBytes)
                val document = JSONObject(documentBytes.toString(Charsets.UTF_8))
                assertTrue("Distinct corpus files should produce distinct library songs", importedIds.add(song.id))
                assertEquals(Difficulty.entries.toSet(), song.charts.keys)

                val savedAudioSha256 = sha256(repository.audioFile(song.id))
                val persisted = SongRepository(context).get(song.id)
                if (previous != null) {
                    assertArrayEquals("Reimport preserves the entire saved document", previous.documentBytes, documentBytes)
                    assertEquals("Reimport preserves saved chart bytes", previous.canonicalCharts,
                        song.charts.mapValues { it.value.toCanonicalJson() })
                    assertEquals("Reimport preserves record identities", previous.recordIdentities,
                        song.charts.mapValues { ScoreStore.identity(it.value) })
                    assertEquals("Reimport preserves saved audio bytes", previous.audioSha256, savedAudioSha256)
                } else {
                    assertEquals("New import preserves original bytes", track.getString("sha256"), savedAudioSha256)
                }

                val savedCharts = JSONObject()
                val currentCharts = JSONObject()
                val currentChartDocuments = JSONObject()
                Difficulty.entries.forEach { difficulty ->
                    val chart = song.charts.getValue(difficulty)
                    validateChart(chart)
                    assertEquals("Saved difficulty", difficulty, chart.difficulty)
                    assertEquals("Saved canonical PCM for $title / $difficulty", analysis.fingerprint, chart.fingerprint)
                    assertEquals("Saved duration for $title / $difficulty", analysis.durationSeconds,
                        chart.durationSeconds, 1.0 / AudioDecoder.SAMPLE_RATE)
                    assertEquals("Persistence for $title / $difficulty", chart.toCanonicalJson(),
                        persisted.charts.getValue(difficulty).toCanonicalJson())
                    assertEquals("Stored mapper after opening the library", ChartGenerator.ALGORITHM_VERSION, chart.algorithmVersion)
                    // Task 4.7: a note lies on a measured event, or on the beat grid next to one (ChartInvariants.onEvents).
                    val unmeasured = ChartInvariants.onEvents(chart, analysis)
                    assertTrue("Saved tile without a measured attack for $title / $difficulty: ${unmeasured.take(3)}", unmeasured.isEmpty())
                    val fresh = ChartGenerator.generate(analysis, difficulty)
                    validateChart(fresh)
                    assertEquals("Current difficulty", difficulty, fresh.difficulty)
                    assertEquals("Current version", ChartGenerator.ALGORITHM_VERSION, fresh.algorithmVersion)
                    assertEquals("Current canonical PCM", analysis.fingerprint, fresh.fingerprint)
                    assertEquals("Current duration", analysis.durationSeconds, fresh.durationSeconds, 0.0)
                    val freshCanonical = fresh.toCanonicalJson()
                    assertEquals("Current determinism for $title / $difficulty", freshCanonical,
                        ChartGenerator.generate(analysis, difficulty).toCanonicalJson())
                    if (previous == null) {
                        assertEquals("Independent regeneration of new import for $title / $difficulty",
                            freshCanonical, chart.toCanonicalJson())
                    }
                    savedCharts.put(difficulty.name.lowercase(), chartSummary(chart)
                        .put("matches_current", chart.toCanonicalJson() == freshCanonical))
                    currentCharts.put(difficulty.name.lowercase(), chartSummary(fresh))
                    currentChartDocuments.put(difficulty.name, JSONObject(freshCanonical))
                }
                val currentAnalysis = JSONObject().put("analysis_version", analysis.analysisVersion)
                    .put("duration_seconds", analysis.durationSeconds)
                    .put("estimated_bpm", analysis.estimatedBpm ?: JSONObject.NULL)
                    .put("pcm_fingerprint", analysis.fingerprint)
                    .put("detected_onsets", analysis.onsets.size)
                    .put("boundary_candidates", analysis.boundaryCandidates.size)
                File(songData, "$trackId.current.json").writeText(JSONObject()
                    .put("schema_version", 1).put("source", "independent_decode_and_generation")
                    .put("analysis", currentAnalysis).put("charts", currentChartDocuments).toString(2))
                val playback = requireNotNull(PlaybackIndex.parse(document.getJSONObject("playback").toString()))
                assertEquals(3, document.getInt("schemaVersion"))
                assertTrue("Compact song metadata", !document.has("analysis"))
                result.put("verification_ms", preImportVerificationMs + SystemClock.elapsedRealtime() - postImportVerificationStart)
                    .put("saved", JSONObject().put("document", "$trackId.json")
                        .put("document_sha256", digest(documentBytes)).put("audio_sha256", savedAudioSha256)
                        .put("preservation_verified", previous != null)
                        .put("playback_gain", playback.gain)
                        .put("charts", savedCharts))
                    .put("current", JSONObject().put("document", "$trackId.current.json")
                        .put("algorithm_version", ChartGenerator.ALGORITHM_VERSION)
                        .put("analysis", currentAnalysis).put("charts", currentCharts))
                    .put("status", "passed")
            } catch (error: Throwable) {
                if (error is VirtualMachineError || error is ThreadDeath) throw error
                val message = "${track.getString("id")}: ${error.javaClass.simpleName}: ${error.message}"
                failures += message
                result.put("status", "failed").put("error", message)
            }
            saveReport()
            instrumentation.sendStatus(2, Bundle().apply {
                putString("stream", "\nCorpus ${index + 1}/${tracks.length()}: ${track.getString("id")} ${result.getString("status")}\n")
            })
        }
        report.put("passed_tracks", tracks.length() - failures.size)
            .put("status", if (failures.isEmpty()) "passed" else "failed")
        saveReport()
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private data class SavedSongSnapshot(
        val documentBytes: ByteArray,
        val canonicalCharts: Map<Difficulty, String>,
        val recordIdentities: Map<Difficulty, String>,
        val audioSha256: String?,
    )

    private fun independentlyAnalyze(audio: File, title: String, expectedDuration: Double, pcmOut: File?): AudioAnalysis {
        // Keep the decoded buffer out of the caller's live stack during repository decoding.
        val pcm = AudioDecoder.decode(audio)
        assertTrue("Decoded PCM is finite", pcm.all { it.isFinite() && it in -1f..1f })
        assertEquals("Decoded duration for $title", expectedDuration,
            pcm.size.toDouble() / AudioDecoder.SAMPLE_RATE, 1.0)
        // Raw little-endian float32 mono, the exchange form `lab` reads (PcmFiles.readF32).
        pcmOut?.writeBytes(ByteBuffer.allocate(pcm.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            .apply { asFloatBuffer().put(pcm) }.array())
        return AudioAnalyzer.analyze(pcm, AudioDecoder.SAMPLE_RATE)
    }

    private fun validateChart(chart: Chart) {
        val violations = ChartInvariants.structure(chart) + ChartInvariants.stages(chart) + ChartInvariants.spacing(chart)
        assertTrue("Chart invariants: ${violations.take(5)}", violations.isEmpty())
    }

    private fun chartSummary(chart: Chart): JSONObject = JSONObject()
        .put("algorithm_version", chart.algorithmVersion)
        .put("variant", chart.variant)
        .put("duration_seconds", chart.durationSeconds)
        .put("estimated_bpm", chart.estimatedBpm ?: JSONObject.NULL)
        .put("pcm_fingerprint", chart.fingerprint)
        .put("notes", chart.notes.size)
        .put("chart_sha256", digest(chart.toCanonicalJson().toByteArray()))
        .put("record_identity", ScoreStore.identity(chart))
        .put("stages", JSONArray().apply {
            chart.stages.forEach { stage ->
                put(JSONObject().put("index", stage.index)
                    .put("start_seconds", stage.startSeconds).put("end_seconds", stage.endSeconds)
                    .put("notes", chart.notes.count { it.stage == stage.index }))
            }
        })

    private fun sha256(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return hex(hash.digest())
    }

    private fun digest(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
