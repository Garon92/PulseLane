package cz.garon.pulselane

import android.content.Context
import android.content.Intent
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.SyncOffsets
import cz.garon.pulselane.core.TimingLog
import java.io.File

/** Task 3.5: the results offer the median timing error as a calibration, and one tap keeps it as the shared input offset (task 8.11). */
@RunWith(AndroidJUnit4::class)
class CalibrationHintInstrumentedTest {
    @Test fun resultsOfferTheMedianAndOneTapSavesIt() = withGameSong { context, launch ->
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        fun syncKeys() = prefs.all.keys.filter { it.startsWith("sync_") || it == SyncSettings.OLD_KEY }
        val before = prefs.all.filterKeys { it in syncKeys() }
        assertTrue(prefs.edit().apply { syncKeys().forEach { remove(it) } }.putInt(SyncSettings.OLD_KEY, 0).commit())
        try {
            GameScreen(launch).use { game ->
                game.waitFor("the countdown starts") { gameMode(it) == "COUNTDOWN" }
                // Thirty touches 30 ms late, as if played; nobody touches the lanes, so the strict run then fails.
                game.read { a ->
                    @Suppress("UNCHECKED_CAST")
                    val errors = GameActivity::class.java.getDeclaredField("timingErrors").apply { isAccessible = true }.get(a) as MutableList<Double>
                    errors.addAll(List(30) { .030 })
                }
                game.waitFor("the results offer the calibration", 40_000) { a ->
                    gameMode(a) == "RESULTS" && "Hraješ průměrně o 30 ms později. Posunout hodnocení dotyků?" in screenText(a.window.decorView) &&
                        a.findViewById<View>(R.id.map_spot)?.isShown == true
                }
                val capture = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("captureHint") == "1"
                if (capture) android.os.SystemClock.sleep(1_500) // Let the results fade in and the score tally finish.
                if (capture) game.read { a ->
                    // For looking at the results by eye: the window as drawn, kept in the app's external files.
                    val view = a.window.decorView
                    val image = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                    view.draw(android.graphics.Canvas(image))
                    java.io.File(a.getExternalFilesDir(null), "calibration-hint.png").outputStream()
                        .use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                    image.recycle()
                }
                game.read { a -> a.findViewById<View>(R.id.result_calibration_accept).performClick() }
                assertEquals("The hint moves the shared input offset", 30, prefs.getInt(SyncOffsets.INPUT, 0))
                game.read { a ->
                    fun offset(name: String) = GameActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.getDouble(a)
                    assertEquals("Touches are judged with it", .030, offset("judgeSeconds"), 1e-9)
                    assertEquals("Notes are drawn without it", 0.0, offset("drawSeconds"), 1e-9)
                    assertFalse("One tap is enough", a.findViewById<View>(R.id.result_calibration_accept).isEnabled)
                }
            }
            // The attempt's timing stays with the song for later suggestions.
            val log = File(context.filesDir, "songs/${launch.getStringExtra(GameActivity.EXTRA_SONG_ID)}/${TimingLog.FILE_NAME}")
            val deadline = android.os.SystemClock.uptimeMillis() + 10_000
            while (!log.isFile && android.os.SystemClock.uptimeMillis() < deadline) android.os.SystemClock.sleep(20)
            val saved = TimingLog.read(log.readText()).single()
            assertEquals(Difficulty.NORMAL, saved.difficulty)
            assertEquals(0, saved.calibrationMs)
            assertEquals(List(30) { 30 }, saved.errorsMs)
        } finally {
            prefs.edit().apply {
                syncKeys().forEach { remove(it) }
                before.forEach { (key, value) -> if (value is Int) putInt(key, value) }
            }.commit()
        }
    }

    /**
     * Review of release J: a watched run has no touches of the player, so its results suggest no calibration, although
     * the song's earlier attempts alone would be enough for one. Plays audio: the silent AVD only.
     */
    @Test fun aWatchedRunSuggestsNoCalibration() {
        org.junit.Assume.assumeTrue("Plays the game's audio on the silent AVD only",
            androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        withGameSong { context, launch ->
            val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            fun syncKeys() = prefs.all.keys.filter { it.startsWith("sync_") || it == SyncSettings.OLD_KEY }
            val before = prefs.all.filterKeys { it in syncKeys() }
            assertTrue(prefs.edit().apply { syncKeys().forEach { remove(it) } }.putInt(SyncSettings.OLD_KEY, 0).commit())
            try {
                // An earlier attempt on these charts: thirty touches 30 ms late, enough for a suggestion on their own.
                val earlier = TimingLog.record(1L, Difficulty.NORMAL, 0, List(30) { .030 }, cz.garon.pulselane.core.ChartGenerator.ALGORITHM_VERSION)
                File(context.filesDir, "songs/${launch.getStringExtra(GameActivity.EXTRA_SONG_ID)}/${TimingLog.FILE_NAME}")
                    .writeText(TimingLog.write(listOf(earlier)))
                assertEquals("The earlier attempt alone suggests a calibration", 30,
                    cz.garon.pulselane.core.CalibrationHint.suggest(TimingLog.forSuggestion(
                        TimingLog.record(2L, Difficulty.NORMAL, 0, emptyList(), earlier.mapper), listOf(earlier), 0), 0)?.calibrationMs)
                GameScreen(Intent(launch).putExtra(GameActivity.EXTRA_WATCH, true)).use { game ->
                    game.waitFor("the watched run's results", 40_000) { a ->
                        gameMode(a) == "RESULTS" && a.findViewById<android.widget.TextView>(R.id.result_record)?.text?.toString() == a.getString(R.string.watch_not_saved)
                    }
                    game.read { a ->
                        assertFalse("No calibration is suggested after watching", "Posunout hodnocení dotyků?" in screenText(a.window.decorView))
                        assertNull(a.findViewById<View>(R.id.result_calibration_accept))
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
