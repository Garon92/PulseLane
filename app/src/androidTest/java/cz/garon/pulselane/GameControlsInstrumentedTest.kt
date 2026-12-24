package cz.garon.pulselane

import android.content.Context
import android.media.AudioManager
import android.media.session.MediaSession
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage as ActivityStage
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** A review of 30. 11. 2026: the game's controls outside the lanes: pausing while loading, a headset's button, practice. */
@RunWith(AndroidJUnit4::class)
class GameControlsInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    @Suppress("UNCHECKED_CAST")
    private fun <T> field(a: GameActivity, name: String): T = GameActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a) as T

    @Before fun silentAvd() {
        assumeTrue("Plays the game's audio on the silent AVD only", InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
    }

    /**
     * A pause while the song still loaded showed a panel whose "Pokračovat" and "Od začátku" did nothing, and the panel came
     * back once the song had loaded. "Pokračovat" now goes back to loading, and the run starts when the song is ready.
     */
    @Test fun pokracovatWhileTheSongLoadsStartsTheRunOnceItHasLoaded() = withGameSong { context, launch ->
        assertTrue(context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("strict_run", false).commit())
        val seen = mutableListOf<String>()
        // Right after the first onResume, before the loaded song can reach the main thread.
        val callback = ActivityLifecycleCallback { a, stage ->
            if (a !is GameActivity || stage != ActivityStage.RESUMED || seen.isNotEmpty()) return@ActivityLifecycleCallback
            seen += "chart=${field<Any?>(a, "chart") != null}"
            a.findViewById<Button>(R.id.game_pause).performClick()
            seen += gameMode(a)
            // The window's focus arrives later; a player's tap needs it, so the test grants it as the tap comes.
            GameActivity::class.java.getDeclaredField("windowFocused").apply { isAccessible = true }.setBoolean(a, true)
            a.findViewById<View>(R.id.game_resume).performClick()
            seen += gameMode(a)
        }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        monitor.addLifecycleCallback(callback)
        try {
            GameScreen(launch).use { game ->
                monitor.removeLifecycleCallback(callback)
                assertEquals("Paused while loading, then Pokračovat", listOf("chart=false", "PAUSED", "LOADING"), seen)
                game.waitFor("the run, without another tap", 20_000) { gameMode(it) == "COUNTDOWN" || gameMode(it) == "PLAYING" }
            }
        } finally { monitor.removeLifecycleCallback(callback) }
    }

    /**
     * The play/pause button of earbuds or a headset did nothing in the game and could start another music app. It pauses
     * now, plays on from the pause, and a Bluetooth button reaches the game through its media session. The volume keys set
     * the music's volume in the game and in the library.
     */
    @Test fun theHeadsetButtonPausesAndPlaysOn() = withGameSong { context, launch ->
        assertTrue(context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("strict_run", false).commit())
        GameScreen(launch).use { game ->
            assertEquals(AudioManager.STREAM_MUSIC, game.read { it.volumeControlStream })
            game.waitFor("play") { gameMode(it) == "PLAYING" }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            game.waitFor("paused by the button") { gameMode(it) == "PAUSED" && it.findViewById<View>(R.id.game_resume)?.isShown == true }
            // A player presses again once the pause has settled, as a hand does.
            game.waitFor("the pause settled") { field<Long>(it, "pauseRequestId") == 0L }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            game.waitFor("playing on from the pause", 20_000) { gameMode(it) == "COUNTDOWN" || gameMode(it) == "PLAYING" || gameMode(it) == "REWINDING" }
            game.waitFor("play again", 20_000) { gameMode(it) == "PLAYING" }
            game.read { a -> requireNotNull(field<MediaSession?>(a, "mediaSession")).controller.transportControls.pause() }
            game.waitFor("paused through the media session") { gameMode(it) == "PAUSED" }
        }
    }

    /**
     * A pause in the silent half-second after the music ended and "Pokračovat" played a 3-second countdown over silence
     * before the results. With every note behind, the run now goes straight on.
     */
    @Test fun aResumeAfterTheMusicStartsWithoutACountdown() = withGameSong { context, launch ->
        assertTrue(context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("strict_run", false).commit())
        GameScreen(launch).use { game ->
            // Nobody touches the lanes: both notes are missed before the music ends at 8.5 s.
            // The check and the tap in one step of the main thread: the tail lasts a few hundred milliseconds.
            var paused = false
            game.waitFor("a pause in the silent tail after the music", 30_000) { a ->
                // The music has ended and the results wait for the last notes' windows: the pause makes the silent tail.
                if (!paused && gameMode(a) == "PLAYING" && field<GameAudioPlayer>(a, "player").state == GameAudioPlayer.State.COMPLETED) {
                    a.findViewById<Button>(R.id.game_pause).performClick(); paused = true
                }
                paused
            }
            game.waitFor("the pause in the tail settled") {
                gameMode(it) == "PAUSED" && field<Long>(it, "pauseRequestId") == 0L && field<GameAudioPlayer>(it, "player").hasSilentPostroll
            }
            val preroll = game.read { a ->
                a.findViewById<View>(R.id.game_resume).performClick()
                val intent = (GameAudioPlayer::class.java.getDeclaredField("playIntent").apply { isAccessible = true }
                    .get(field<GameAudioPlayer>(a, "player")) as java.util.concurrent.atomic.AtomicReference<*>).get()
                requireNotNull(intent).javaClass.getDeclaredField("prerollMillis").apply { isAccessible = true }.getInt(intent)
            }
            assertTrue("A short start, not a 3-second countdown: $preroll ms", preroll in 1..120)
            game.waitFor("the results", 15_000) { gameMode(it) == "RESULTS" }
        }
    }

    /**
     * A pause in the last milliseconds of the music lands on the recording's last frame. "Pokračovat" then played on from
     * where nothing is left to play, and the run waited for the end of the music for ever. The last bars now play again,
     * as after any pause, and the results come.
     */
    @Test fun aPauseOnTheLastFrameStillReachesTheResults() = withGameSong { context, launch ->
        assertTrue(context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("strict_run", false).commit())
        GameScreen(launch).use { game ->
            val stoppedAt = GameActivity::class.java.getDeclaredField("rewindStoppedAt").apply { isAccessible = true }
            // The check and the tap in one step of the main thread, as in the test above.
            var paused = false
            game.waitFor("both notes behind, the music still playing", 30_000) { a ->
                val audio = field<GameAudioPlayer?>(a, "player")
                if (!paused && gameMode(a) == "PLAYING" && audio?.state == GameAudioPlayer.State.PLAYING &&
                    field<cz.garon.pulselane.core.HoldGame>(a, "game").judgedEndpoints == 2) {
                    // No test can tap within the right millisecond, so the pause is told where such a tap maps.
                    stoppedAt.set(a, audio.durationSeconds)
                    a.findViewById<Button>(R.id.game_pause).performClick()
                    stoppedAt.set(a, null)
                    paused = true
                }
                paused
            }
            game.waitFor("the pause on the last frame") { a ->
                val audio = field<GameAudioPlayer>(a, "player")
                gameMode(a) == "PAUSED" && field<Long>(a, "pauseRequestId") == 0L && !audio.hasSilentPostroll &&
                    audio.positionSeconds() >= audio.durationSeconds - 1e-6
            }
            game.read { it.findViewById<View>(R.id.game_resume).performClick() }
            game.waitFor("the results", 20_000) { gameMode(it) == "RESULTS" }
        }
    }

    /** A player who keeps failing a stage can practise it straight from the pause, not only from the results. */
    @Test fun thePausePanelOffersPracticeOfItsStage() = withGameSong { context, launch ->
        assertTrue(context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("strict_run", false).commit())
        GameScreen(launch).use { game ->
            game.waitFor("play") { gameMode(it) == "PLAYING" }
            game.read { it.findViewById<Button>(R.id.game_pause).performClick() }
            game.waitFor("the pause panel") { gameMode(it) == "PAUSED" && it.findViewById<View>(R.id.pause_practice)?.isShown == true }
            game.read { a ->
                assertEquals(a.getString(R.string.result_practice, "1"), a.findViewById<Button>(R.id.pause_practice).text.toString())
                val density = a.resources.displayMetrics.density
                assertTrue("Task 8.7: at least 48 dp", a.findViewById<View>(R.id.pause_practice).height >= 48 * density - .5f)
            }
        }
    }
}
