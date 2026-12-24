package cz.garon.pulselane

import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Task 3.4: a short sound of another app only lowers the music; a new output is a paused game with a clear reason. */
@RunWith(AndroidJUnit4::class)
class AudioOutputInstrumentedTest {
    @Test fun duckingKeepsPlayingAndANewOutputPauses() = withGameSong { _, launch ->
        GameScreen(launch).use { game ->
            game.waitFor("the countdown starts") { gameMode(it) == "COUNTDOWN" }
            val audio = game.read { GameActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(it) as GameAudioPlayer }
            val worker = GameAudioPlayer::class.java.getDeclaredField("worker").apply { isAccessible = true }.get(audio) as Handler
            // The real focus and device callbacks run on the player's worker.
            fun onWorker(action: () -> Unit) {
                val done = CountDownLatch(1)
                check(worker.post { try { action() } finally { done.countDown() } })
                assertTrue(done.await(5, TimeUnit.SECONDS))
            }
            fun transportVolume(): Float {
                val transport = GameAudioPlayer::class.java.getDeclaredField("transport").apply { isAccessible = true }.get(audio)!!
                return transport.javaClass.getDeclaredField("volume").apply { isAccessible = true }.getFloat(transport)
            }

            onWorker { audio.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) }
            assertTrue(audio.ducked)
            assertEquals(.25f, transportVolume(), 0f)
            SystemClock.sleep(400)
            assertTrue("A short sound does not pause", game.read { gameMode(it) } in setOf("COUNTDOWN", "PLAYING"))
            onWorker { audio.onFocusChange(AudioManager.AUDIOFOCUS_GAIN) }
            assertFalse(audio.ducked)
            assertEquals(1f, transportVolume(), 0f)

            onWorker { audio.onOutputAdded("Bluetooth Testovací sluchátka") }
            game.waitFor("a new output pauses and says where the sound goes") { a ->
                gameMode(a) == "PAUSED" && "Zvuk teď jde do výstupu Bluetooth Testovací sluchátka" in screenText(a.window.decorView)
            }
        }
    }

    /**
     * Review of release J: a pause gives the audio focus up, and no gain follows an abandoned request. The duck ends with
     * the focus, or the music would stay at a quarter of its volume after the pause.
     */
    @Test fun aPauseEndsADuck() = withGameSong { _, launch ->
        GameScreen(launch).use { game ->
            game.waitFor("the countdown starts") { gameMode(it) == "COUNTDOWN" }
            val audio = game.read { GameActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(it) as GameAudioPlayer }
            val worker = GameAudioPlayer::class.java.getDeclaredField("worker").apply { isAccessible = true }.get(audio) as Handler
            fun transportVolume(): Float {
                val transport = GameAudioPlayer::class.java.getDeclaredField("transport").apply { isAccessible = true }.get(audio)!!
                return transport.javaClass.getDeclaredField("volume").apply { isAccessible = true }.getFloat(transport)
            }
            val done = CountDownLatch(1)
            check(worker.post { try { audio.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) } finally { done.countDown() } })
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(audio.ducked)
            assertEquals(.25f, transportVolume(), 0f)

            game.read { it.findViewById<android.view.View>(R.id.game_pause).performClick() }
            game.waitFor("the pause") { gameMode(it) == "PAUSED" }
            game.waitFor("the duck ends with the pause", 5_000) { !audio.ducked }
            assertEquals(1f, transportVolume(), 0f)
        }
    }
}
