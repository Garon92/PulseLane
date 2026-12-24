package cz.garon.pulselane

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AnalysisStore
import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.Difficulty
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Task 2.4: a song whose saved charts fail validation stays in the library and gets new charts from its audio. */
@RunWith(AndroidJUnit4::class)
class BrokenMapsInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun brokenChartsStayListedAndAreRecomputedFromAudio() {
        val root = File(context.cacheDir, "broken-maps-${UUID.randomUUID()}")
        try {
            val repository = SongRepository(context, root)
            val song = repository.createDemo()
            val directory = File(root, song.id)
            val document = File(directory, "song.json")
            val stored = File(directory, AnalysisStore.FILE_NAME)
            // A lane outside the board breaks the saved hard chart; the stored analysis is damaged too,
            // so only decoding the audio again can help.
            fun breakCharts() {
                val json = JSONObject(document.readText())
                json.getJSONObject("charts").getJSONObject(Difficulty.HARD.name).getJSONArray("notes").getJSONObject(0).put("lane", 7)
                document.writeText(json.toString())
                stored.writeBytes(byteArrayOf(1, 2, 3))
            }
            breakCharts()

            val listed = repository.list().single { it.id == song.id }
            assertTrue("The song stays in the library and waits for new charts", listed.needsRecompute)
            assertEquals(song.title, listed.title)
            assertTrue(listed.charts.isEmpty())
            assertNull(listed.mapError)

            val current = repository.ensureCurrent(listed)
            assertFalse(current.needsRecompute)
            assertEquals(song.charts.mapValues { it.value.toCanonicalJson() }, current.charts.mapValues { it.value.toCanonicalJson() })
            assertEquals(AudioAnalyzer.ANALYSIS_VERSION, JSONObject(document.readText()).getString("analysisVersion"))
            assertEquals(song.originalFingerprint, AnalysisStore.decode(stored.readBytes()).fingerprint)
            // A second look finds everything current and changes nothing.
            val again = document.readText()
            repository.ensureCurrent(repository.get(song.id))
            assertEquals(again, document.readText())

            // A song with broken charts can still be deleted.
            breakCharts()
            repository.deleteSong(song.id)
            assertFalse(directory.exists())
            assertTrue(repository.list().none { it.id == song.id })
        } finally {
            root.deleteRecursively()
        }
    }
}
