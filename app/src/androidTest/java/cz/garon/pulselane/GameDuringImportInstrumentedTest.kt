package cz.garon.pulselane

import android.content.Context
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Task 8.3: a game can be played while an import runs. The import's mapping waits while the game is on screen, the
 * attempt runs to its results without the audio guards breaking it, and the import finishes once the game is closed.
 * Plays audio, so it runs only on the project's silent AVD (-e silentAudioTests true).
 */
@RunWith(AndroidJUnit4::class)
class GameDuringImportInstrumentedTest {
    @Test fun theImportWaitsForTheGameAndTheAttemptRunsThrough() {
        assumeTrue("Needs the project's silent AVD and -e silentAudioTests true",
            InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        withGameSong { context, launch ->
            // Nobody touches the lanes; without the strict run the attempt goes on to its results.
            assertTrue(context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("strict_run", false).commit())
            val monitor = (context.applicationContext as PulseApplication).imports
            fun state(): ImportMonitor.State { var s = ImportMonitor.State(); instrumentation.runOnMainSync { s = monitor.state }; return s }
            val before = state().revision
            var imported: String? = null
            try {
                GameScreen(launch).use { game ->
                    game.waitFor("the game to start") { gameMode(it) in setOf("COUNTDOWN", "PLAYING") }
                    assertTrue(PlayGate.held)
                    ImportService.enqueueFiles(context, listOf(null))
                    val started = SystemClock.uptimeMillis() + 15_000
                    while (!state().running && SystemClock.uptimeMillis() < started) SystemClock.sleep(50)
                    assertTrue("the import started", state().running)
                    SystemClock.sleep(4_000)
                    assertTrue("the import waits while the game is on screen", state().running && state().revision == before)
                    game.waitFor("the attempt's results", 40_000) { gameMode(it) == "RESULTS" }
                }
                val deadline = SystemClock.uptimeMillis() + 90_000
                while ((state().running || state().revision == before) && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
                val done = state()
                assertFalse("the import finished after the game", done.running)
                imported = done.songId
                assertNotNull("the import added the song: ${done.message}", imported)
            } finally {
                imported?.let { id -> if (File(context.filesDir, "songs/$id").isDirectory) SongRepository(context).deleteSong(id) }
            }
        }
    }
}
