package cz.garon.pulselane

import android.app.Activity
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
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
 * Task 8.1: the library card shows the stars and medal of every difficulty and "Zatím nehráno" for a difficulty without
 * a record. Saves screenshots of the card to files/library-badges-<level>.png for a look; nothing is played.
 */
@RunWith(AndroidJUnit4::class)
class LibraryBadgesInstrumentedTest {
    @Test fun theRhythmStripChangesWithTheMapAndKeepsSilentSectionsEmpty() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val strip = RhythmStrip(instrumentation.targetContext)
            strip.layout(0, 0, 400, 40)
            val stages = listOf(Stage(0, 0.0, 5.0), Stage(1, 5.0, 10.0))
            val easy = Chart(10.0, Difficulty.EASY, "1".repeat(64), "test", 0, null,
                stages, listOf(Note(1.0, 0, 0)))
            fun draw(chart: Chart): Bitmap {
                strip.bind(chart)
                return Bitmap.createBitmap(400, 40, Bitmap.Config.ARGB_8888).also { strip.draw(android.graphics.Canvas(it)) }
            }
            fun highBars(image: Bitmap, from: Int, to: Int) =
                (from until to).count { android.graphics.Color.alpha(image.getPixel(it, 7)) > 150 }
            val single = draw(easy)
            val pair = draw(easy.copy(difficulty = Difficulty.HARD, notes = easy.notes + Note(8.0, 2, 1)))
            try {
                assertTrue(highBars(single, 0, 90) > 0)
                assertEquals(0, highBars(single, 90, 400))
                assertEquals(0, highBars(pair, 90, 270))
                assertTrue(highBars(pair, 270, 400) > 0)
            } finally { single.recycle(); pair.recycle() }
        }
    }

    @Test fun everyDifficultyShowsItsStarsAndMedalOrThatItWasNotPlayed() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val id = UUID.randomUUID().toString()
        val dir = File(ctx.filesDir, "songs/$id").apply { check(mkdirs()) }
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val previousSong = prefs.getString("song", null)
        val previousLevel = prefs.getString("level", null)
        try {
            SongRepository.writeDemo(File(dir, "audio.source"))
            // Outdated charts: the library makes current ones from the audio before the song can be played.
            val charts = JSONObject().apply {
                for (d in Difficulty.entries) put(d.name, JSONObject(Chart(24.0, d, "1".repeat(64), "old", 0, 120.0,
                    listOf(Stage(0, 0.0, 24.0)), listOf(Note(1.0, 0, 0))).toCanonicalJson()))
            }
            File(dir, "song.json").writeText(JSONObject().put("schemaVersion", 2).put("id", id).put("createdAt", 1)
                .put("title", "Library badges test").put("charts", charts).toString())
            prefs.edit().putString("song", id).putString("level", Difficulty.NORMAL.name).commit()
            ActivityScenario.launch(MainActivity::class.java).use { awaitPlayable(it) }
            // Records: Normal 97.5 % (five stars and gold), Hard 60 % (three stars); Easy and Extreme stay unplayed.
            val current = SongRepository(ctx).get(id).charts
            val store = ScoreStore(ctx)
            for ((level, score) in listOf(Difficulty.NORMAL to 975_000, Difficulty.HARD to 600_000)) {
                val chart = current.getValue(level)
                assertTrue(store.save(chart, GameResult(score, score / 10_000.0, 10, level.medalAt(level.points(score)), 0, 0, 0, 0, 0,
                    chart.notes.size, true)))
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitPlayable(scenario)
                scenario.onActivity { a ->
                    val buttons = Difficulty.entries.associateWith { level -> levelButton(a, level) }
                    assertEquals("Easy, zatím nehráno", buttons.getValue(Difficulty.EASY).contentDescription)
                    assertEquals("Normal, 5 z 5 hvězd, zlato", buttons.getValue(Difficulty.NORMAL).contentDescription)
                    assertEquals("Hard, 3 z 5 hvězd", buttons.getValue(Difficulty.HARD).contentDescription)
                    assertEquals("Extreme, zatím nehráno", buttons.getValue(Difficulty.EXTREME).contentDescription)
                    assertEquals("Normal\n★★★★★ ◆", buttons.getValue(Difficulty.NORMAL).text.toString())
                    assertEquals("Hard\n★★★☆☆", buttons.getValue(Difficulty.HARD).text.toString())
                    assertEquals("Easy\n☆☆☆☆☆", buttons.getValue(Difficulty.EASY).text.toString())
                    assertTrue(best(a).startsWith("Rekord"))
                    // Task 8.7: the stars, the medal, the buttons' icons and the clock are drawn by the app, not the font.
                    assertEquals(emptyList<String>(), typedIcons(a.window.decorView))
                    assertEquals("Task 8.7: every control at least 48 dp", emptyList<String>(), smallTargets(a.window.decorView))
                }
                save(instrumentation, ctx, "normal")
                scenario.onActivity { a -> levelButton(a, Difficulty.EASY).performClick() }
                instrumentation.waitForIdleSync()
                scenario.onActivity { a -> assertEquals("Zatím nehráno", best(a)) }
                save(instrumentation, ctx, "easy")
            }
        } finally {
            prefs.edit().putString("song", previousSong).putString("level", previousLevel).commit()
            if (dir.isDirectory) SongRepository(ctx).deleteSong(id)
        }
    }

    private fun awaitPlayable(scenario: ActivityScenario<MainActivity>) {
        var ready = false
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (!ready && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { a -> ready = a.findViewById<Button>(R.id.play_button).isEnabled &&
                a.findViewById<TextView>(R.id.selected_title).text == "Library badges test" }
            SystemClock.sleep(25)
        }
        assertTrue("The test song did not become playable", ready)
    }

    private fun levelButton(activity: Activity, level: Difficulty): Button =
        descendants(activity.window.decorView).filterIsInstance<Button>().single { it.text.toString().startsWith(
            level.name.lowercase().replaceFirstChar { c -> c.uppercase() } + "\n") }

    /** The record line under the difficulties: the only text starting with "Rekord" or reading "Zatím nehráno". */
    private fun best(activity: Activity): String = descendants(activity.window.decorView).filterIsInstance<TextView>()
        .filter { it !is Button }.map { it.text.toString() }.single { it.startsWith("Rekord") || it == "Zatím nehráno" }

    private fun save(instrumentation: android.app.Instrumentation, ctx: android.content.Context, name: String) {
        SystemClock.sleep(300)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(ctx.filesDir, "library-badges-$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
    }

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
    }
}
