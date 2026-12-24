package cz.garon.pulselane

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Difficulty
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

@RunWith(AndroidJUnit4::class)
class SongWindowInstrumentedTest {
    @Test fun importedPaddedSongFinishesOnItsShortenedClockAndPublishesTheLibraryRecord() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val repo = SongRepository(ctx)
        val settings = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val oldStrict = settings.all["strict_run"] as? Boolean
        val file = File.createTempFile("quiet-edges-", ".wav", ctx.cacheDir)
        val existing = repo.list().mapTo(hashSetOf()) { it.id }
        var owned: String? = null
        try {
            val rate = 16000
            val frames = 15 * rate
            val samples = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
            samples.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2)
                .putShort(2).putShort(16).put("data".toByteArray()).putInt(frames * 2)
            for (i in 0 until frames) {
                val t = i.toDouble() / rate
                val age = t % .5
                val strength = if (t >= 8 && t < 11.35) 23000 else 16
                samples.putShort((strength * sin(2 * PI * 85 * age) * exp(-25 * age)).roundToInt().toShort())
            }
            file.writeBytes(samples.array())
            val song = repo.importFile(file)
            if (song.id !in existing) owned = song.id
            val chart = repo.get(song.id).charts.getValue(Difficulty.NORMAL)
            val window = requireNotNull(chart.window)
            assertTrue(window.start in 7.55..7.85 && window.end in 11.45..11.9)
            assertTrue(chart.notes.isNotEmpty())
            assertArrayEquals(file.readBytes(), repo.audioFile(song.id).readBytes())
            settings.edit().putBoolean("strict_run", false).commit()
            val intent = Intent(ctx, GameActivity::class.java).putExtra(GameActivity.EXTRA_SONG_ID, song.id)
                .putExtra(GameActivity.EXTRA_DIFFICULTY, "NORMAL").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ActivityScenario.launch<GameActivity>(intent).use { screen ->
                val mode = GameActivity::class.java.getDeclaredField("mode").apply { isAccessible = true }
                val player = GameActivity::class.java.getDeclaredField("player").apply { isAccessible = true }
                lateinit var game: GameActivity
                screen.onActivity { game = it }
                var playedAt = 0L
                var submittedFrames = -1L
                var finished = false
                val deadline = SystemClock.elapsedRealtime() + 20000
                while (!finished && SystemClock.elapsedRealtime() < deadline) {
                    instrumentation.runOnMainSync {
                        val activity = game
                        if (mode.get(activity).toString() == "PLAYING" && playedAt == 0L) {
                            val audio = player.get(activity) as GameAudioPlayer
                            assertEquals(chart.playingDuration, audio.durationSeconds, .001)
                            playedAt = audio.playbackStartUptimeMillis
                        }
                        finished = mode.get(activity).toString() == "RESULTS"
                        if (finished) {
                            val audio = player.get(activity) as GameAudioPlayer
                            val transport = GameAudioPlayer::class.java.getDeclaredField("transport").apply { isAccessible = true }
                                .get(audio) as GuardedPcmAudioTrackPlayer
                            submittedFrames = transport.snapshot.sourceWrittenFrames
                        }
                    }
                    SystemClock.sleep(40)
                }
                assertTrue("Gameplay reached recap", playedAt > 0 && finished)
                // The source length is a frame count. Wall clock includes any emulated
                // sink stalls while those frames are being presented.
                assertEquals((window.end * rate).roundToLong() - (window.start * rate).roundToLong(), submittedFrames)
                val publication = SystemClock.elapsedRealtime() + 3000
                val scores = ScoreStore(ctx)
                while (scores.best(chart) == null && SystemClock.elapsedRealtime() < publication) SystemClock.sleep(40)
                assertNotNull("Saved under the same chart identity the library opens", scores.best(chart))
            }
        } finally {
            owned?.let(repo::deleteSong)
            val edit = settings.edit()
            if (oldStrict == null) edit.remove("strict_run") else edit.putBoolean("strict_run", oldStrict)
            edit.commit()
            file.delete()
        }
    }
}
