package cz.garon.pulselane

import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Task 8.10: a recoverable audio glitch pauses the game; the attempt goes on with a new player instead of ending. */
@RunWith(AndroidJUnit4::class)
class AudioGlitchInstrumentedTest {
    private fun player(a: GameActivity) = GameActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(a) as GameAudioPlayer?
    private fun transport(p: GameAudioPlayer) = GameAudioPlayer::class.java.getDeclaredField("transport").apply { isAccessible = true }.get(p) as GuardedPcmAudioTrackPlayer
    private fun freshStart(a: GameActivity) = GameActivity::class.java.getDeclaredField("needsFreshStart").apply { isAccessible = true }.getBoolean(a)
    private fun waiting(a: GameActivity) = (GameActivity::class.java.getDeclaredField("pendingLaneInputs").apply { isAccessible = true }.get(a) as Map<*, *>).size
    /** The player's pause has asked the transport for its moment (and waits for the answer). */
    private fun pauseAsked(p: GameAudioPlayer): Boolean {
        val request = (GameAudioPlayer::class.java.getDeclaredField("pendingPause").apply { isAccessible = true }.get(p) as AtomicReference<*>).get()
            ?: return false
        return request.javaClass.getDeclaredField("captureInputId").apply { isAccessible = true }.get(request) != null
    }

    @Test fun anUnderrunMidRunPausesAndTheSameAttemptPlaysOn() = withGameSong { _, launch ->
        GameScreen(launch).use { game ->
            game.waitFor("play") { gameMode(it) == "PLAYING" }
            val before = requireNotNull(game.read { player(it) })
            game.read { transport(before).interruptForTest("native_source_underrun") }
            game.waitFor("the glitch pause, not the end of the attempt") { a ->
                val text = screenText(a.window.decorView)
                gameMode(a) == "PAUSED" && a.getString(R.string.audio_glitch) in text && "Pokus přerušen" !in text && !freshStart(a)
            }
            game.waitFor("a new player") { a -> player(a).let { it != null && it !== before } }
            assertFalse(game.read { player(it)!!.attemptInvalid })
            game.read { a -> a.findViewById<android.view.View>(R.id.game_resume).performClick() }
            // The same attempt goes on: it plays again, then the strict run ends at the first untouched note with results.
            game.waitFor("playing again", 25_000) { gameMode(it) == "PLAYING" || gameMode(it) == "RESULTS" }
            game.waitFor("the results of the same attempt", 25_000) { gameMode(it) == "RESULTS" }
        }
    }

    /**
     * A review of 24. 11. 2026: a touch still waiting for the audio clock when the glitch came was answered "interrupted"
     * before the glitch itself was reported, and that answer ended the attempt (V4 or V5) instead of the glitch's pause.
     */
    @Test fun aTouchWaitingForTheClockAtTheGlitchDoesNotEndTheAttempt() = withGameSong { _, launch ->
        GameScreen(launch).use { game ->
            game.waitFor("play") { gameMode(it) == "PLAYING" }
            val before = requireNotNull(game.read { player(it) })
            game.read { a ->
                // One step of the main thread: the touch is admitted and cannot be judged before the transport ends.
                val field = a.findViewById<android.view.View>(R.id.game_field)
                val now = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, field.width * .5f, field.height * .775f, 0)
                down.source = InputDevice.SOURCE_TOUCHSCREEN
                try { assertTrue(field.dispatchTouchEvent(down)) } finally { down.recycle() }
                assertEquals("The touch waits for the clock", 1, waiting(a))
                transport(before).interruptForTest("native_source_underrun")
            }
            game.waitFor("the glitch pause, not the end of the attempt") { a ->
                val text = screenText(a.window.decorView)
                assertFalse("The waiting touch ended the attempt", "Pokus přerušen" in text)
                gameMode(a) == "PAUSED" && a.getString(R.string.audio_glitch) in text && !freshStart(a)
            }
            game.waitFor("a new player") { a -> player(a).let { it != null && it !== before } }
            assertFalse(game.read { player(it)!!.attemptInvalid })
            assertEquals("The touch went with the old transport", 0, game.read { waiting(it) })
            game.read { a -> a.findViewById<android.view.View>(R.id.game_resume).performClick() }
            game.waitFor("the same attempt plays on", 25_000) { gameMode(it) == "PLAYING" || gameMode(it) == "RESULTS" }
        }
    }

    /**
     * A review of 30. 11. 2026: a glitch in the silent lead-in of the opening countdown stored a negative time to return to;
     * pausing in the countdown after "Pokračovat" then asked the player to seek before the song and the app crashed.
     */
    @Test fun aGlitchInTheOpeningCountdownThenAPauseDoesNotCrash() = withGameSong { _, launch ->
        GameScreen(launch).use { game ->
            game.waitFor("the opening countdown with the track armed") { a ->
                gameMode(a) == "COUNTDOWN" && player(a)?.state == GameAudioPlayer.State.ARMED && (player(a)?.positionSeconds() ?: 0.0) < -0.3
            }
            val before = requireNotNull(game.read { player(it) })
            game.read { transport(before).interruptForTest("native_source_underrun") }
            game.waitFor("the glitch pause") { a -> gameMode(a) == "PAUSED" && a.getString(R.string.audio_glitch) in screenText(a.window.decorView) }
            game.waitFor("a new player") { a -> player(a).let { it != null && it !== before } }
            game.read { a -> a.findViewById<android.view.View>(R.id.game_resume).performClick() }
            game.waitFor("the countdown again") { gameMode(it) == "COUNTDOWN" }
            game.read { a -> a.findViewById<android.view.View>(R.id.game_pause).performClick() }
            game.waitFor("a pause in that countdown, not a crash") { a -> gameMode(a) == "PAUSED" && a.findViewById<android.view.View>(R.id.game_resume) != null }
        }
    }

    /** Watch mode promises a perfect run: after a glitch its panel offers a new watch, not "Pokračovat" with broken holds. */
    @Test fun aGlitchWhileWatchingStartsTheWatchAgain() = withGameSong { _, launch ->
        GameScreen(Intent(launch).putExtra(GameActivity.EXTRA_WATCH, true)).use { game ->
            game.waitFor("watched play") { gameMode(it) == "PLAYING" }
            val before = requireNotNull(game.read { player(it) })
            game.read { transport(before).interruptForTest("native_source_underrun") }
            game.waitFor("the glitch pause offering a new watch") { a ->
                gameMode(a) == "PAUSED" && freshStart(a) && a.getString(R.string.pause_new_attempt) in screenText(a.window.decorView)
            }
            game.waitFor("a new player") { a -> player(a).let { it != null && it !== before } }
            game.read { a -> a.findViewById<android.view.View>(R.id.game_resume).performClick() }
            game.waitFor("the watch from the start", 25_000) { a -> gameMode(a) == "COUNTDOWN" || gameMode(a) == "PLAYING" }
            assertFalse("A new watch, not the interrupted one", game.read { freshStart(it) })
        }
    }

    /**
     * A review of 30. 11. 2026: a glitch while a pause was still being placed (unplugged earbuds pause the game just as the
     * output changes) answered the pause's clock request "interrupted" before the glitch itself was reported, and that
     * answer ended the attempt (P6 or P7) instead of the glitch's pause.
     */
    @Test fun aGlitchWhileAPauseIsPlacedDoesNotEndTheAttempt() = withGameSong { _, launch ->
        GameScreen(launch).use { game ->
            game.waitFor("play") { gameMode(it) == "PLAYING" }
            val before = requireNotNull(game.read { player(it) })
            val backend = transport(before)
            // Hold the native worker, so the pause's request for its moment waits in its queue, and let the glitch come first.
            val worker = GuardedPcmAudioTrackPlayer::class.java.getDeclaredField("worker").apply { isAccessible = true }.get(backend) as Handler
            val held = CountDownLatch(1)
            check(worker.post { held.await(2, TimeUnit.SECONDS) })
            try {
                game.read { a -> a.findViewById<android.view.View>(R.id.game_pause).performClick() }
                game.waitFor("the pause's request for its moment", 200) { pauseAsked(before) }
                backend.interruptForTest("native_source_underrun", ahead = true)
            } finally { held.countDown() }
            game.waitFor("the glitch pause, not the end of the attempt") { a ->
                val text = screenText(a.window.decorView)
                assertFalse("The pause's answer ended the attempt", "Pokus přerušen" in text)
                gameMode(a) == "PAUSED" && a.getString(R.string.audio_glitch) in text && !freshStart(a)
            }
            game.waitFor("a new player") { a -> player(a).let { it != null && it !== before } }
            assertFalse(game.read { player(it)!!.attemptInvalid })
            game.read { a -> a.findViewById<android.view.View>(R.id.game_resume).performClick() }
            game.waitFor("the same attempt plays on", 25_000) { gameMode(it) == "PLAYING" || gameMode(it) == "RESULTS" }
        }
    }

    @Test fun aRealFailureStillEndsTheAttempt() = withGameSong { _, launch ->
        GameScreen(launch).use { game ->
            game.waitFor("play") { gameMode(it) == "PLAYING" }
            val before = requireNotNull(game.read { player(it) })
            game.read { transport(before).interruptForTest("hit_mutation_failed") }
            game.waitFor("the interruption panel") { a -> gameMode(a) == "PAUSED" && "Pokus přerušen" in screenText(a.window.decorView) && freshStart(a) }
            assertSame(before, game.read { player(it) })
        }
    }
}
