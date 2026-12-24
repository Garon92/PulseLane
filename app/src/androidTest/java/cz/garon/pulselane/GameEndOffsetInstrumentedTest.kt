package cz.garon.pulselane

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.SyncOffsets
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Review of release J: the audio clock runs on after the song long enough for the largest judging offset the settings
 * hold. The end of the run is judged later by that offset and the clock stops at the end of its tail, so with the two
 * offsets of task 8.11 together above a quarter of a second the half-second tail never reached the results.
 * Plays audio, so it runs only on the project's silent AVD (-e silentAudioTests true).
 */
@RunWith(AndroidJUnit4::class)
class GameEndOffsetInstrumentedTest {
    private fun withOffsets(context: Context, entries: Map<String, Int>, block: () -> Unit) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        fun syncKeys() = prefs.all.keys.filter { it.startsWith("sync_") || it == SyncSettings.OLD_KEY }
        val before = prefs.all.filterKeys { it in syncKeys() }
        assertTrue(prefs.edit().apply { syncKeys().forEach { remove(it) }; entries.forEach { (key, value) -> putInt(key, value) } }
            .putBoolean("strict_run", false).commit())
        try { block() } finally {
            prefs.edit().apply {
                syncKeys().forEach { remove(it) }
                before.forEach { (key, value) -> if (value is Int) putInt(key, value) }
            }.commit()
        }
    }

    private fun tail(a: GameActivity): Double {
        val player = GameActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(a)
        return GameAudioPlayer::class.java.getDeclaredField("terminalTailSeconds").apply { isAccessible = true }.getDouble(player)
    }

    @Test fun theRunReachesItsResultsWithTheLargestJudgingOffset() {
        assumeTrue("Plays the game's audio on the silent AVD only", InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        withGameSong { context, launch ->
            // Nobody touches the lanes; without the strict run the attempt goes on to the end of the song.
            withOffsets(context, mapOf(SyncOffsets.AUDIO_PREFIX + SyncOffsets.SPEAKER to 250, SyncOffsets.INPUT to 250)) {
                GameScreen(launch).use { game ->
                    game.waitFor("play") { gameMode(it) == "PLAYING" }
                    game.read { a ->
                        assertEquals(.5, GameActivity::class.java.getDeclaredField("judgeSeconds").apply { isAccessible = true }.getDouble(a), 1e-9)
                        assertTrue("The tail covers the end of the run judged half a second later: ${tail(a)}", tail(a) >= .14 + .1 + .5)
                    }
                    game.waitFor("the results at the end of the song", 40_000) { gameMode(it) == "RESULTS" }
                }
            }
        }
    }

    @Test fun theTailAllowsForAnotherOutputsOffsetAndStaysHalfASecondOtherwise() = withGameSong { context, launch ->
        // The speaker plays with no offset; headphones that can take over have the largest one.
        withOffsets(context, mapOf(SyncOffsets.AUDIO_PREFIX + SyncOffsets.bluetooth("a0:b1:c2:d3:e4:f5", "Buds") to 250, SyncOffsets.INPUT to 100)) {
            GameScreen(launch).use { game ->
                game.waitFor("the countdown starts") { gameMode(it) == "COUNTDOWN" }
                assertTrue(game.read { tail(it) } >= .14 + .1 + .35)
            }
        }
        // Up to the old calibration's limit of a quarter of a second the tail is what it always was.
        withOffsets(context, mapOf(SyncOffsets.AUDIO_PREFIX + SyncOffsets.SPEAKER to 200, SyncOffsets.INPUT to 50)) {
            GameScreen(launch).use { game ->
                game.waitFor("the countdown starts") { gameMode(it) == "COUNTDOWN" }
                assertEquals(.5, game.read { tail(it) }, 1e-9)
            }
        }
    }
}
