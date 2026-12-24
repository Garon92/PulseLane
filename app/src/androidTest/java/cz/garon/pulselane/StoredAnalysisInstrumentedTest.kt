package cz.garon.pulselane

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AnalysisStore
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Task 2.1: the analysis is saved at import and a generator-only change regenerates charts from it, without the audio. */
@RunWith(AndroidJUnit4::class)
class StoredAnalysisInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun mapperChangeRegeneratesFromStoredAnalysisWithoutDecoding() {
        val root = File(context.cacheDir, "stored-analysis-${UUID.randomUUID()}")
        try {
            val repository = SongRepository(context, root)
            val song = repository.createDemo()
            val directory = File(root, song.id)
            val stored = File(directory, AnalysisStore.FILE_NAME)
            assertTrue("Import saves the analysis next to the song", stored.isFile)
            val analysis = AnalysisStore.decode(stored.readBytes())
            assertEquals(song.originalFingerprint, analysis.fingerprint)
            assertEquals(ChartGenerator.generateAll(analysis).mapValues { it.value.toCanonicalJson() },
                song.charts.mapValues { it.value.toCanonicalJson() })

            // Pretend the saved charts came from an older mapper, and make the audio undecodable:
            // only the stored analysis can produce current charts now.
            val document = File(directory, "song.json")
            val json = JSONObject(document.readText())
            val charts = json.getJSONObject("charts")
            for (level in Difficulty.entries) charts.getJSONObject(level.name).put("algorithmVersion", "older-mapper")
            document.writeText(json.toString())
            val audio = File(directory, "audio.source")
            audio.writeBytes(ByteArray(audio.length().toInt()))

            val current = repository.ensureCurrent(repository.get(song.id))
            assertTrue(current.charts.values.all { it.algorithmVersion == ChartGenerator.ALGORITHM_VERSION })
            assertEquals(song.charts.mapValues { it.value.toCanonicalJson() }, current.charts.mapValues { it.value.toCanonicalJson() })

            repository.deleteSong(song.id)
            assertFalse("The analysis is deleted with the song", stored.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    /** Task 2.2: charts made from an older analysis are regenerated from a freshly decoded analysis. */
    @Test fun analysisVersionChangeRegeneratesFromAFreshAnalysis() {
        val root = File(context.cacheDir, "stored-analysis-${UUID.randomUUID()}")
        try {
            val repository = SongRepository(context, root)
            val song = repository.createDemo()
            val directory = File(root, song.id)
            val document = File(directory, "song.json")
            assertEquals(AudioAnalyzer.ANALYSIS_VERSION, JSONObject(document.readText()).getString("analysisVersion"))

            // Pretend the charts came from an older analysis and damage the stored one: only decoding again helps.
            document.writeText(JSONObject(document.readText()).put("analysisVersion", "onset-analysis-older").toString())
            val stored = File(directory, AnalysisStore.FILE_NAME)
            stored.writeBytes(byteArrayOf(1, 2, 3))

            val current = repository.ensureCurrent(repository.get(song.id))
            assertEquals(AudioAnalyzer.ANALYSIS_VERSION, JSONObject(document.readText()).getString("analysisVersion"))
            assertEquals(song.originalFingerprint, AnalysisStore.decode(stored.readBytes()).fingerprint)
            assertEquals(song.charts.mapValues { it.value.toCanonicalJson() }, current.charts.mapValues { it.value.toCanonicalJson() })
            // A second look finds everything current and changes nothing.
            val again = document.readText()
            repository.ensureCurrent(repository.get(song.id))
            assertEquals(again, document.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
