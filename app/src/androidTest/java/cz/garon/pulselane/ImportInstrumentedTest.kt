package cz.garon.pulselane

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AnalysisStore
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ImportInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext

    @Test fun wavAndBothMp3ModesDecodeActualAudio() {
        listOf("pulse-fixture.wav", "pulse-fixture-cbr.mp3", "pulse-fixture-vbr.mp3").forEach { name ->
            withAsset(name) { file ->
                val pcm = AudioDecoder.decode(file)
                assertEquals("Duration for $name", 30.0, pcm.size.toDouble() / AudioDecoder.SAMPLE_RATE, 0.15)
                assertTrue("Finite PCM for $name", pcm.all { it.isFinite() && abs(it) <= 1f })
                assertTrue("Audio was decoded for $name", pcm.maxOf { abs(it) } > 0.3f)
                // The first designed event is at 0.12s, not at the beginning of the file.
                val firstEvent = pcm.indexOfFirst { abs(it) > 0.12f }.toDouble() / AudioDecoder.SAMPLE_RATE
                assertEquals("No large decoder offset for $name", 0.12, firstEvent, 0.08)
            }
        }
    }

    @Test fun encodedDrumAttacksKeepTheirTimingThroughLibraryImport() {
        for (name in listOf("pulse-fixture-cbr.mp3", "pulse-fixture-vbr.mp3")) {
            withAsset(name) { file -> withRepository { repository, _ ->
                val song = repository.importFile(file)
                val source = AudioDecoder.decode(file)
                // Align the known fixture schedule to this decoder's first audible sample.
                val first = source.indexOfFirst { abs(it) > .12f }.toDouble() / AudioDecoder.SAMPLE_RATE
                val beats = List(60) { first + it * .5 }
                val references = beats + beats.drop(24).map { it + .25 }
                for (chart in repository.get(song.id).charts.values) {
                    val taps = chart.notes.map { it.timeSeconds }.distinct()
                    assertTrue("Expected measured strikes on ${chart.difficulty}", taps.isNotEmpty())
                    assertTrue("$name / ${chart.difficulty}: chart moved away from the attacks",
                        taps.all { t -> references.any { abs(it - t) <= .040 } })
                    if (chart.difficulty == Difficulty.EXTREME)
                        assertTrue(beats.count { beat -> taps.any { abs(it - beat) <= .040 } } >= 45)
                }
            } }
        }
    }

    @Test fun actualMp3ImportKeepsAudioAnalysisAndCurrentCharts() {
        withRepository { repository, root ->
            withAsset("pulse-fixture-vbr.mp3") { file ->
                val song = repository.importUri(Uri.fromFile(file))
                assertEquals(Difficulty.entries.toSet(), song.charts.keys)
                song.charts.forEach { (_, chart) ->
                    assertEquals(5, chart.stages.size)
                    assertTrue(chart.notes.isNotEmpty())
                    assertTrue(chart.notes.all { it.lane in 0..2 && it.timeSeconds >= 0 && it.timeSeconds < chart.durationSeconds })
                }
                assertTrue(File(root, "${song.id}/audio.source").length() > 0)
                val document = JSONObject(File(root, "${song.id}/song.json").readText())
                assertFalse(document.has("analysis"))
                // Since task 2.1 the import also keeps the analysis for later mapper versions.
                assertEquals(setOf("audio.source",AnalysisStore.FILE_NAME,"song.json"),File(root,song.id).list()!!.toSet())
                assertEquals(song.originalFingerprint, AnalysisStore.decode(File(root,"${song.id}/${AnalysisStore.FILE_NAME}").readBytes()).fingerprint)
                val restored = SongRepository(context, root).list().single()
                Difficulty.entries.forEach { level -> assertEquals(song.charts.getValue(level).toCanonicalJson(), restored.charts.getValue(level).toCanonicalJson()) }
                val second = repository.importFile(file)
                assertEquals("Identical audio deduplicates", song.id, second.id)
                assertEquals(1, repository.list().size)
                assertFalse(root.listFiles().orEmpty().any { it.name.startsWith(".import-") })
            }
        }
    }

    @Test fun reimportUpdatesOldMapperAndLeavesAlreadyCurrentFileUntouched() {
        withRepository { repository, root ->
            withAsset("pulse-fixture-vbr.mp3") { file ->
                val song=repository.importFile(file)
                val map=File(root,"${song.id}/song.json")
                val old=JSONObject(map.readText()).put("schemaVersion",2)
                Difficulty.entries.forEach { old.getJSONObject("charts").getJSONObject(it.name).put("algorithmVersion","older") }
                map.writeText(old.toString())
                val updated=repository.importFile(file)
                assertEquals(song.id,updated.id)
                assertTrue(updated.charts.values.all { it.algorithmVersion==ChartGenerator.ALGORITHM_VERSION })
                assertEquals(song.charts,updated.charts)
                assertTrue(map.setLastModified(1500000000000L))
                val timestamp=map.lastModified()
                repository.ensureCurrent(repository.get(song.id))
                assertEquals(timestamp,map.lastModified())
            }
        }
    }

    @Test fun stereoWavIsDownmixedAndResampled() {
        val file = File(context.cacheDir, "stereo-${UUID.randomUUID()}.wav")
        try {
            val rate = 48000
            val frames = rate
            val pcm = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN)
            pcm.put("RIFF".toByteArray()).putInt(36 + frames * 4).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
                .put("data".toByteArray()).putInt(frames * 4)
            repeat(frames) { pcm.putShort(13107).putShort(6554) }
            file.writeBytes(pcm.array())
            val decoded = AudioDecoder.decode(file)
            assertTrue(abs(decoded.size - AudioDecoder.SAMPLE_RATE) <= 1)
            assertEquals(0.3, decoded.average(), 0.002)
        } finally { file.delete() }
    }

    @Test fun brokenAndEmptyFilesLeaveNoPartialLibraryEntry() {
        withRepository { repository, root ->
            val file = File(context.cacheDir, "broken-${UUID.randomUUID()}.mp3")
            try {
                listOf(byteArrayOf(), "this is not audio".toByteArray()).forEach { bytes ->
                    file.writeBytes(bytes)
                    var rejected: Exception? = null
                    try { repository.importFile(file) } catch (error: Exception) { rejected = error }
                    assertTrue("Invalid audio must be rejected", rejected != null)
                    // A review of 30. 11. 2026: the extractor's "Failed to instantiate extractor." reached the player.
                    val shown = FailureText.of(context, requireNotNull(rejected), R.string.import_failed)
                    val czech = if (bytes.isEmpty()) setOf("Soubor je prázdný nebo větší než 100 MB.")
                        else setOf("Tento soubor se nepodařilo otevřít jako zvuk.", "Soubor neobsahuje podporované audio.")
                    assertTrue(shown, shown in czech)
                    assertTrue(repository.list().isEmpty())
                    assertTrue(root.listFiles().orEmpty().isEmpty())
                }
            } finally { file.delete() }
        }
    }

    @Test fun cancellationDoesNotCommitPartialSong() {
        withRepository { repository, root ->
            withAsset("pulse-fixture.wav") { file ->
                try { repository.importFile(file, cancelled = { true }); fail("Import should cancel") }
                catch (_: CancellationException) { /* expected */ }
                assertTrue(root.listFiles().orEmpty().isEmpty())
            }
        }
    }

    @Test fun launchDemoGenerationAndRecreationShowPersistedSong() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitUntil(scenario) { it.findViewById<Button>(R.id.import_button).isEnabled }
            scenario.onActivity { activity -> activity.findViewById<Button>(R.id.demo_button).performClick() }
            waitUntil(scenario) { activity ->
                activity.findViewById<TextView>(R.id.selected_title).text.contains("Neon Steps")
            }
            scenario.onActivity { activity -> assertTrue(activity.findViewById<TextView>(R.id.selected_title).text.contains("Neon Steps")) }
            scenario.recreate()
            waitUntil(scenario) { it.findViewById<TextView>(R.id.selected_title).text.contains("Neon Steps") }
        }
    }

    private fun waitUntil(scenario: ActivityScenario<MainActivity>, condition: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 60_000
        do {
            var done = false
            scenario.onActivity { done = condition(it) }
            if (done) return
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail("UI did not reach the expected state within 60 seconds")
    }

    private fun withAsset(name: String, block: (File) -> Unit) {
        val file = File(context.cacheDir, "${UUID.randomUUID()}-$name")
        try {
            instrumentation.context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
            block(file)
        } finally { file.delete() }
    }

    private fun withRepository(block: (SongRepository, File) -> Unit) {
        val root = File(context.cacheDir, "test-library-${UUID.randomUUID()}")
        try { block(SongRepository(context, root), root) } finally { root.deleteRecursively() }
    }
}
