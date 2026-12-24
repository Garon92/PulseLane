package cz.garon.pulselane

import android.content.Context
import android.media.AudioManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.SyncOffsets
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 8.11: once the song plays, the game knows the output from its track's routing (the speaker on the silent AVD) and
 * draws notes with that output's audio offset and judges touches with it plus the shared input offset; another output's
 * offset changes nothing here.
 */
@RunWith(AndroidJUnit4::class)
class OutputCalibrationInstrumentedTest {
    /**
     * A review of 30. 11. 2026: before the track plays (a resume after a pause), the output was guessed from a fixed order
     * of the connected ones. From Android 13 it is the one the system sends game music to: the speaker on the silent AVD.
     */
    @Test fun beforeTheTrackPlaysTheOutputIsWhereTheSystemSendsGameMusic() {
        assumeTrue("Android 13 and later", Build.VERSION.SDK_INT >= 33)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(AudioManager::class.java)
        val routed = manager.getAudioDevicesForAttributes(SyncSettings.GAME_AUDIO).firstNotNullOfOrNull { SyncSettings.of(it) }
        assertEquals(SyncOffsets.SPEAKER, routed?.key)
        assertEquals(routed, SyncSettings.currentOutput(context))
    }

    @Test fun thePlayingOutputsAudioOffsetDrawsAndBothOffsetsJudge() {
        assumeTrue("Plays the game's audio on the silent AVD only", InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        withGameSong { context, launch ->
            val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            fun syncKeys() = prefs.all.keys.filter { it.startsWith("sync_") || it == SyncSettings.OLD_KEY }
            val before = prefs.all.filterKeys { it in syncKeys() }
            assertTrue(prefs.edit().apply { syncKeys().forEach { remove(it) } }
                .putInt(SyncOffsets.AUDIO_PREFIX + SyncOffsets.SPEAKER, 40)
                .putInt(SyncOffsets.AUDIO_PREFIX + SyncOffsets.bluetooth("a0:b1:c2:d3:e4:f5", "Buds"), 200)
                .putInt(SyncOffsets.INPUT, 10).commit())
            try {
                GameScreen(launch).use { game ->
                    game.waitFor("play") { gameMode(it) == "PLAYING" }
                    game.read { a ->
                        fun field(name: String) = GameActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a)
                        val player = field("player") as GameAudioPlayer
                        assertEquals("The track's own routing names the output", SyncOffsets.SPEAKER, player.routedOutput()?.key)
                        assertEquals(SyncOffsets.SPEAKER, (field("output") as SyncSettings.Output).key)
                        assertEquals("Notes are drawn with the speaker's audio offset", .040, field("drawSeconds") as Double, 1e-9)
                        assertEquals("Touches are judged with it plus the input offset", .050, field("judgeSeconds") as Double, 1e-9)
                    }
                }
            } finally {
                prefs.edit().apply {
                    syncKeys().forEach { remove(it) }
                    before.forEach { (key, value) -> if (value is Int) putInt(key, value) }
                }.commit()
            }
        }
    }
}
