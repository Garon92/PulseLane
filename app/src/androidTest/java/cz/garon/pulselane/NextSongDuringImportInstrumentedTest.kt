package cz.garon.pulselane

import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.GameResult
import cz.garon.pulselane.core.Medal
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * A review of 30. 11. 2026: "Další skladba" pressed while an import ran was lost, and moved the library on at some later
 * return instead; after the last song the record was then refreshed for the first song, not the one just played.
 */
@RunWith(AndroidJUnit4::class)
class NextSongDuringImportInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val pulse get() = context.applicationContext as PulseApplication

    @Test fun theNextSongComesDuringAnImportAndThePlayedSongKeepsItsRecord() {
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        val nonce = UUID.randomUUID()
        val sources = (0..1).map { File(context.cacheDir, "next-$nonce-$it.wav") }
        val owned = mutableListOf<String>()
        var held = false
        try {
            sources.forEach { file -> writePulses(file, UUID.randomUUID()); owned += repository.importFile(file, file.name).id.also { check(it !in existing) } }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario, "the fixtures") { a -> !field<Boolean>(a, "libraryBusy") && field<List<LibrarySong>>(a, "songs").count { it.id in owned } == 2 }
                // The carousel's last song was played and got a record.
                val last = onMain(scenario) { a ->
                    val songs = field<List<LibrarySong>>(a, "songs")
                    MainActivity::class.java.getDeclaredMethod("selectSong", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(a, songs.lastIndex)
                    songs.last()
                }
                val chart = last.charts.getValue(Difficulty.NORMAL)
                val notes = chart.notes.size
                assertTrue(ScoreStore(context).save(chart, GameResult(410_000, 91.5, notes, Medal.NONE, notes, 0, 0, 0, 0, notes, true)))
                // An import waits at the gate, as it does while a game is on screen.
                PlayGate.hold(); held = true
                ImportService.enqueueFiles(context, listOf(null))
                await(scenario, "the import in the library") { a -> field<ImportMonitor.State>(a, "importState").running }
                // Back from the results by "Další skladba".
                onMain(scenario) { a ->
                    MainActivity::class.java.getDeclaredField("returningFromGame").apply { isAccessible = true }.setBoolean(a, true)
                    pulse.advanceAfterGame = true
                }
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                await(scenario, "the first song after the last") { a -> field<Int>(a, "selection") == 0 }
                assertFalse("The request is used up", pulse.advanceAfterGame)
                await(scenario, "the played song's new record") { a ->
                    field<Map<String, Map<Difficulty, PlayRecord?>>>(a, "records")[last.id]?.get(Difficulty.NORMAL) != null
                }
            }
        } finally {
            ImportService.cancel(context)
            if (held) PlayGate.release()
            val stopped = SystemClock.uptimeMillis() + 30_000
            while (importRunning() && SystemClock.uptimeMillis() < stopped) SystemClock.sleep(100)
            pulse.advanceAfterGame = false
            repository.list().filter { it.id !in existing && it.id !in owned && it.isDemo }.forEach { repository.deleteSong(it.id) }
            for (id in owned) {
                repository.list().firstOrNull { it.id == id }?.let { song -> ScoreStore(context).remove(song.charts.values.flatMap { ScoreStore.identities(it) }) }
                File(context.filesDir, "songs/$id").deleteRecursively()
            }
            sources.forEach { it.delete() }
        }
    }

    private fun importRunning(): Boolean { var running = false; instrumentation.runOnMainSync { running = pulse.imports.state.running }; return running }

    private fun <T> onMain(scenario: ActivityScenario<MainActivity>, action: (MainActivity) -> T): T {
        var value: Result<T>? = null
        scenario.onActivity { value = runCatching { action(it) } }
        return requireNotNull(value).getOrThrow()
    }

    private fun await(scenario: ActivityScenario<MainActivity>, description: String, predicate: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (onMain(scenario) { field<Boolean>(it, "loadedOnce") && predicate(it) }) return
            SystemClock.sleep(50)
        }
        error("The library did not show $description")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: MainActivity, name: String): T =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    /** Six seconds of unique quiet pulses from 0.6 s. */
    private fun writePulses(file: File, nonce: UUID) {
        val rate = 22050
        val frames = rate * 6
        val bytes = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        val noise = Random(nonce.mostSignificantBits xor nonce.leastSignificantBits)
        repeat(frames) { index ->
            val t = index.toDouble() / rate
            val phase = (t - 0.6) % 0.5
            val pulse = if (t >= 0.6) sin(2 * PI * 90 * phase) * exp(-phase * 32) * 0.7 else 0.0
            bytes.putShort(((pulse + noise.nextDouble(-0.0005, 0.0005)) * 32767).toInt().toShort())
        }
        file.writeBytes(bytes.array())
    }
}
