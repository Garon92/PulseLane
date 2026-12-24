package cz.garon.pulselane

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.TimingLog
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Review of release J: background work waits while a game is on screen (task 8.3), and the game on screen must never wait
 * for that work in turn. A map conversion keeps its song's lock while it waits; the game's own saves need no song lock,
 * and nothing waits for the game inside the library's publication lock, which the game needs.
 */
@RunWith(AndroidJUnit4::class)
class PlayGateLocksInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun aCheckInsideThePublicationLockDoesNotWaitForTheGame() {
        val outside = CountDownLatch(1)
        PlayGate.hold()
        try {
            val inside = CountDownLatch(1)
            thread { SongRepository.published { PlayGate.gated { false }() }; inside.countDown() }
            assertTrue("A check inside the publication lock answers at once", inside.await(5, TimeUnit.SECONDS))
            thread { PlayGate.gated { false }(); outside.countDown() }
            assertFalse("Outside the lock the work waits for the game", outside.await(800, TimeUnit.MILLISECONDS))
        } finally { PlayGate.release() }
        assertTrue("…and goes on when the game leaves the screen", outside.await(5, TimeUnit.SECONDS))
    }

    @Test fun theGameSavesItsTimingWhileAMapConversionOfTheSongWaitsForIt() {
        val root = File(context.cacheDir, "play-gate-${UUID.randomUUID()}")
        var held = false
        try {
            val repository = SongRepository(context, root)
            val song = repository.createDemo()
            // Charts of an older mapper: the conversion has work to do and checks whether it may go on.
            val document = File(root, "${song.id}/song.json")
            val json = JSONObject(document.readText())
            for (level in Difficulty.entries) json.getJSONObject("charts").getJSONObject(level.name).put("algorithmVersion", "older-mapper")
            document.writeText(json.toString())
            val outdated = repository.get(song.id)

            PlayGate.hold(); held = true
            val waiting = CountDownLatch(1)
            val converted = AtomicReference<Result<LibrarySong>>()
            // The gate asks its predicate while it waits: that is the conversion standing at the gate, inside its song's lock.
            val converter = thread { converted.set(runCatching { repository.ensureCurrent(outdated, PlayGate.gated { waiting.countDown(); false }) }) }
            assertTrue("The conversion reached the gate", waiting.await(30, TimeUnit.SECONDS))

            val saved = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            val record = TimingLog.record(1L, Difficulty.NORMAL, 0, listOf(.010, -.020), ChartGenerator.ALGORITHM_VERSION)
            thread { runCatching { repository.saveTiming(song.id, record) }.onFailure(failure::set); saved.countDown() }
            assertTrue("The game's timing log is saved while the conversion waits", saved.await(5, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertEquals(listOf(record), repository.timing(song.id))
            // The game reads its song and another song's work goes on too.
            val read = CountDownLatch(1)
            thread { runCatching { repository.get(song.id); repository.list() }; read.countDown() }
            assertTrue("The library is readable while the conversion waits", read.await(5, TimeUnit.SECONDS))
            assertTrue("The conversion still waits for the game", converter.isAlive && converted.get() == null)

            PlayGate.release(); held = false
            converter.join(60_000)
            val current = requireNotNull(converted.get()) { "The conversion finished after the game" }.getOrThrow()
            assertTrue(current.charts.values.all { it.algorithmVersion == ChartGenerator.ALGORITHM_VERSION })
            assertEquals("The conversion keeps the timing log", listOf(record), repository.timing(song.id))
        } finally {
            if (held) PlayGate.release()
            root.deleteRecursively()
        }
    }
}
