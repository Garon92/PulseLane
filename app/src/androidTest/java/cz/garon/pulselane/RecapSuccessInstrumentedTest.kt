package cz.garon.pulselane

import android.app.Activity
import android.graphics.Bitmap
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Task 8.2: after a completed attempt the results show how far the nearest star or medal is, a new record pulses, and
 * "Další skladba" moves the library on to the next song. Saves a screenshot to files/recap-success.png; nothing is played.
 */
@RunWith(AndroidJUnit4::class)
class RecapSuccessInstrumentedTest {
    @Test fun completedAttemptShowsTheNextGoalAndTheNextSong() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val chart = Chart(90.0, Difficulty.NORMAL, "0".repeat(64), ChartGenerator.ALGORITHM_VERSION, 0, null,
            listOf(Stage(0, 0.0, 90.0)), listOf(Note(1.0, 0, 0)))
        // 964 000 of a million is 48 200 of 50 000 Normal points: five stars, 300 points short of gold.
        val result = GameResult(964_000, 96.4, 120, Medal.NONE, 100, 20, 0, 0, 0, 120, true)
        var next = 0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val recap = RecapView(activity, SongSleeve("Daybreak", "Robin Winter", 210, null), SleeveStore(activity), chart, result,
                    null, {}, {}, nextSong = { next++ })
                activity.setContentView(recap)
                recap.record.text = "NOVÝ OSOBNÍ REKORD"
                recap.celebrateRecord()
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals("Do zlata chybí 300 bodů", activity.findViewById<TextView>(R.id.result_goal).text.toString())
                val forward = activity.findViewById<Button>(R.id.result_next)
                assertEquals(MainActivity.BG, forward.currentTextColor)
                assertEquals(MainActivity.WHITE, activity.findViewById<Button>(R.id.result_retry).currentTextColor)
                assertEquals(MainActivity.WHITE, activity.findViewById<Button>(R.id.result_library).currentTextColor)
                assertNotNull(activity.findViewById<TextView>(R.id.result_record).background)
                assertEquals("Task 8.7: the stars are drawn by the app", emptyList<String>(), typedIcons(activity.window.decorView))
                assertEquals("Task 8.7: every control at least 48 dp", emptyList<String>(), smallTargets(activity.window.decorView))
                forward.performClick()
            }
            assertEquals(1, next)
            SystemClock.sleep(1600)
            val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try { File(instrumentation.targetContext.filesDir, "recap-success.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { bitmap.recycle() }
        }
        assertEquals("Do 2. hvězdy chybí 1 000 bodů", RecapView.goalLine(instrumentation.targetContext, NextGoal(2, null, 1_000)))
        assertEquals("Do dokonalého diamantu chybí 1 bod", RecapView.goalLine(instrumentation.targetContext, NextGoal(null, Medal.DIAMOND_PERFECT, 1)))
        assertEquals("Do platiny chybí 3 body", RecapView.goalLine(instrumentation.targetContext, NextGoal(null, Medal.PLATINUM, 3)))
    }

    @Test fun theLibraryMovesOnToTheNextSongWhenTheResultsAskForIt() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val previousSong = prefs.getString("song", null)
        val ids = List(2) { UUID.randomUUID().toString() }
        val titles = listOf("Next song test A", "Next song test B")
        try {
            // Two songs, the first newer, so the library lists it first.
            for ((i, id) in ids.withIndex()) {
                val dir = File(ctx.filesDir, "songs/$id").apply { check(mkdirs()) }
                SongRepository.writeDemo(File(dir, "audio.source"))
                val charts = JSONObject().apply {
                    for (d in Difficulty.entries) put(d.name, JSONObject(Chart(24.0, d, "1".repeat(64), "old", 0, 120.0,
                        listOf(Stage(0, 0.0, 24.0)), listOf(Note(1.0, 0, 0))).toCanonicalJson()))
                }
                File(dir, "song.json").writeText(JSONObject().put("schemaVersion", 2).put("id", id).put("createdAt", 4_000_000_000_000L - i)
                    .put("title", titles[i]).put("charts", charts).toString())
            }
            prefs.edit().putString("song", ids[0]).commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitTitle(scenario, titles[0])
                (ctx.applicationContext as PulseApplication).advanceAfterGame = true
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                awaitTitle(scenario, titles[1])
                assertFalse((ctx.applicationContext as PulseApplication).advanceAfterGame)
            }
        } finally {
            prefs.edit().putString("song", previousSong).commit()
            for (id in ids) if (File(ctx.filesDir, "songs/$id").isDirectory) SongRepository(ctx).deleteSong(id)
        }
    }

    private fun awaitTitle(scenario: ActivityScenario<MainActivity>, title: String) {
        var ready = false
        val deadline = SystemClock.uptimeMillis() + 40_000
        while (!ready && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { a -> ready = a.findViewById<Button>(R.id.play_button).isEnabled &&
                a.findViewById<TextView>(R.id.selected_title).text == title }
            SystemClock.sleep(25)
        }
        assertTrue("The library did not show \"$title\"", ready)
    }
}
