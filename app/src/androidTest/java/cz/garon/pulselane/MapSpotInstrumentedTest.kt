package cz.garon.pulselane

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.SpotLog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Task 3.6: "Tohle místo nesedí" marks the map spot from the pause panel, and the next tap shares the marks. */
@RunWith(AndroidJUnit4::class)
class MapSpotInstrumentedTest {
    @Test fun pauseMarksTheSpotAndSharesTheMarks() = withGameSong { context, launch ->
        val since = System.currentTimeMillis()
        val fingerprint = requireNotNull(launch.getStringExtra(GameActivity.EXTRA_SONG_ID)).replace("-", "").repeat(2)
        val file = File(context.filesDir, SpotLog.FILE_NAME)
        GameScreen(launch).use { game ->
            game.waitFor("the countdown starts") { gameMode(it) == "COUNTDOWN" }
            game.read { it.findViewById<View>(R.id.game_pause).performClick() }
            game.waitFor("the pause panel offers the link") { gameMode(it) == "PAUSED" && it.findViewById<View>(R.id.map_spot)?.isShown == true }
            game.read { it.findViewById<View>(R.id.map_spot).performClick() }
            val deadline = SystemClock.uptimeMillis() + 10_000
            var marked = runCatching { SpotLog.read(file.readText()).lastOrNull { it.playedAt >= since } }.getOrNull()
            while (marked == null && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(20)
                marked = runCatching { SpotLog.read(file.readText()).lastOrNull { it.playedAt >= since } }.getOrNull()
            }
            val spot = requireNotNull(marked) { "The spot was not written" }
            assertEquals(fingerprint, spot.fingerprint)
            assertEquals(Difficulty.NORMAL, spot.difficulty)
            assertEquals(ChartGenerator.ALGORITHM_VERSION, spot.mapperVersion)
            assertEquals("Paused in the countdown, before the song", 0, spot.songMs)
            assertNull(spot.lastJudgement)

            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val captured = AtomicReference<Intent?>()
            val monitor = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                    if (intent.action != Intent.ACTION_CHOOSER) return null
                    captured.set(intent)
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
            }
            instrumentation.addMonitor(monitor)
            try {
                game.read { it.findViewById<View>(R.id.map_spot).performClick() }
                val shareDeadline = SystemClock.uptimeMillis() + 10_000
                while (captured.get() == null && SystemClock.uptimeMillis() < shareDeadline) SystemClock.sleep(20)
            } finally { instrumentation.removeMonitor(monitor) }
            @Suppress("DEPRECATION")
            val send = requireNotNull(requireNotNull(captured.get()) { "No share sheet" }.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            val text = requireNotNull(send.getStringExtra(Intent.EXTRA_TEXT))
            assertTrue(text, fingerprint in text)
            assertFalse("No song title or path is shared", "Window" in text || "/" in text)
        }
    }
}
