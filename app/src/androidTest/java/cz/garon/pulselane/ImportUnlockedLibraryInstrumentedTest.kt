package cz.garon.pulselane

import android.app.Activity
import android.os.SystemClock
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
 * Task 8.3: while an import runs the library can be browsed, played and its difficulties changed, a song the import finishes
 * shows at once, and a player who browsed keeps their song when the import ends. The import itself is simulated by
 * publishing its states; nothing is downloaded or played.
 */
@RunWith(AndroidJUnit4::class)
class ImportUnlockedLibraryInstrumentedTest {
    @Test fun browsingAndDifficultiesStayOpenDuringAnImport() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val previousSong = prefs.getString("song", null)
        val ids = List(3) { UUID.randomUUID().toString() }
        val titles = listOf("Import test A", "Import test B", "Import test C")
        val monitor = (ctx.applicationContext as PulseApplication).imports
        fun song(i: Int) {
            val dir = File(ctx.filesDir, "songs/${ids[i]}").apply { check(mkdirs()) }
            SongRepository.writeDemo(File(dir, "audio.source"))
            val charts = JSONObject().apply {
                for (d in Difficulty.entries) put(d.name, JSONObject(Chart(24.0, d, "1".repeat(64), "old", 0, 120.0,
                    listOf(Stage(0, 0.0, 24.0)), listOf(Note(1.0, 0, 0))).toCanonicalJson()))
            }
            // The newer song comes first in the library: A, B, then C on top of them when it arrives.
            File(dir, "song.json").writeText(JSONObject().put("schemaVersion", 2).put("id", ids[i]).put("createdAt", 4_000_000_000_000L - i * 10 + if (i == 2) 100 else 0)
                .put("title", titles[i]).put("charts", charts).toString())
        }
        try {
            song(0); song(1)
            prefs.edit().putString("song", ids[0]).commit()
            // An earlier import in this process must not pick the starting song (as in LibraryConversionUiInstrumentedTest).
            instrumentation.runOnMainSync { if (!monitor.state.running) monitor.publish(monitor.state.copy(songId = null, message = "")) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await(scenario, "the first song") { a -> title(a) == titles[0] && a.findViewById<Button>(R.id.play_button).isEnabled }
                val revision = monitor.state.revision
                scenario.onActivity { monitor.publish(ImportMonitor.State(running = true, message = "Importuji skladbu…", revision = revision)) }
                scenario.onActivity { a ->
                    val next = buttons(a).single { it.contentDescription == "Další skladba" }
                    assertTrue("browsing is open during the import", next.isEnabled)
                    assertTrue("difficulties are open", buttons(a).filter { it.text.startsWith("Hard\n") }.all { it.isEnabled })
                    assertTrue("play is open too: the import waits for the game", a.findViewById<Button>(R.id.play_button).isEnabled)
                    next.performClick()
                }
                await(scenario, "the second song while importing") { a -> title(a) == titles[1] }
                // The import finishes a song: it shows at once, the player stays on the second song.
                song(2)
                scenario.onActivity { monitor.publish(ImportMonitor.State(running = true, message = "Importuji další…", songId = ids[2], revision = revision)) }
                await(scenario, "the new song in the library") { a -> a.libraryTitles().contains(titles[2]) && title(a) == titles[1] }
                // The import ends: a player who browsed keeps their song.
                scenario.onActivity { monitor.publish(ImportMonitor.State(message = "Skladba je připravena ke hraní.", songId = ids[2], revision = revision + 1)) }
                SystemClock.sleep(1500)
                await(scenario, "the browsed song after the import") { a -> title(a) == titles[1] && !a.libraryBusyForTest() }
            }
        } finally {
            instrumentation.runOnMainSync { monitor.publish(ImportMonitor.State(revision = monitor.state.revision + 1)) }
            prefs.edit().putString("song", previousSong).commit()
            for (id in ids) if (File(ctx.filesDir, "songs/$id").isDirectory) SongRepository(ctx).deleteSong(id)
        }
    }

    private fun title(a: Activity) = a.findViewById<TextView>(R.id.selected_title).text.toString()

    private fun buttons(a: Activity): List<Button> {
        val out = mutableListOf<Button>()
        fun walk(view: android.view.View) {
            if (view is Button) out += view
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(a.window.decorView)
        return out
    }

    private fun await(scenario: ActivityScenario<MainActivity>, what: String, ready: (MainActivity) -> Boolean) {
        var ok = false
        val deadline = SystemClock.uptimeMillis() + 40_000
        while (!ok && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { a -> ok = ready(a) }
            if (!ok) SystemClock.sleep(50)
        }
        assertTrue("Timed out waiting for $what", ok)
    }
}
