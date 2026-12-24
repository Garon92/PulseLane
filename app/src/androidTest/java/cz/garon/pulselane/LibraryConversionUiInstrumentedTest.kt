package cz.garon.pulselane

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Task 2.4: the library shows at once and waiting songs convert in the background, the one on screen first. */
@RunWith(AndroidJUnit4::class)
class LibraryConversionUiInstrumentedTest {
    @Test fun libraryShowsAtOnceAndOnlyWaitingSongsAreLocked() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val previous = prefs.getString("song", null)
        val ready = UUID.randomUUID().toString()
        val broken = UUID.randomUUID().toString()
        val outdated = UUID.randomUUID().toString()
        val gate = CountDownLatch(1)
        val turns = sortedMapOf<Int, String>()
        try {
            // Newest first in the library: outdated, broken, ready.
            song(ctx, ready, "Ready conversion test", 1)
            song(ctx, broken, "Broken conversion test", 2)
            song(ctx, outdated, "Outdated conversion test", 3)
            val repository = SongRepository(ctx)
            repository.ensurePlayback(repository.ensureCurrent(repository.get(ready))) { false }
            val document = File(ctx.filesDir, "songs/$broken/song.json")
            document.writeText(JSONObject(document.readText()).apply {
                getJSONObject("charts").getJSONObject(Difficulty.HARD.name).getJSONArray("notes").getJSONObject(0).put("lane", 7)
            }.toString())
            assertTrue(repository.list().single { it.id == broken }.needsRecompute)
            prefs.edit().putString("song", broken).commit()
            // An earlier import in this process must not pick the starting song.
            instrumentation.runOnMainSync {
                val imports = (ctx.applicationContext as PulseApplication).imports
                if (!imports.state.running) imports.publish(imports.state.copy(songId = null, message = ""))
            }
            MainActivity.beforeConversion = { song, turn ->
                synchronized(turns) { turns[turn] = song.id }
                gate.await(30, TimeUnit.SECONDS)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                eventually("the library is on screen while the selected broken song converts first") {
                    scenario.read { title(it) } == "Broken conversion test" && synchronized(turns) { 0 in turns }
                }
                assertEquals(broken, synchronized(turns) { turns[0] })
                scenario.onActivity { a ->
                    assertFalse("A waiting song cannot be played", play(a).isEnabled)
                    assertTrue(shown(a, "Uložené mapy byly poškozené, vyrábím nové ze zvuku…"))
                    assertFalse("Nothing is deleted while songs convert", a.findViewById<View>(R.id.library_list).isLongClickable)
                    navigation(a, "Další skladba").performClick()
                }
                eventually("the ready song plays while the others wait") {
                    scenario.read { title(it) == "Ready conversion test" && play(it).isEnabled }
                }

                gate.countDown()
                scenario.onActivity { a -> navigation(a, "Předchozí skladba").performClick() }
                eventually("the broken song becomes playable", 60) {
                    scenario.read { title(it) == "Broken conversion test" && play(it).isEnabled }
                }
                eventually("both waiting songs got current maps", 60) {
                    listOf(broken, outdated).all { id ->
                        runCatching { SongRepository(ctx).get(id) }.getOrNull()?.let { song -> !song.needsRecompute &&
                            song.charts.size == Difficulty.entries.size &&
                            song.charts.values.all { it.algorithmVersion == ChartGenerator.ALGORITHM_VERSION } } == true
                    }
                }
            }
        } finally {
            gate.countDown()
            MainActivity.beforeConversion = null
            prefs.edit().putString("song", previous).commit()
            val repository = SongRepository(ctx)
            for (id in listOf(ready, broken, outdated))
                if (File(ctx.filesDir, "songs/$id").isDirectory) runCatching { repository.deleteSong(id) }
        }
    }

    /** A song saved by an old version: demo audio and outdated charts. */
    private fun song(ctx: Context, id: String, title: String, createdAt: Long) {
        val dir = File(ctx.filesDir, "songs/$id").apply { check(mkdirs()) }
        SongRepository.writeDemo(File(dir, "audio.source"))
        val charts = JSONObject().apply {
            for (d in Difficulty.entries) put(d.name, JSONObject(Chart(24.0, d, "1".repeat(64), "old", 0, 120.0,
                listOf(Stage(0, 0.0, 24.0)), listOf(Note(1.0, 0, 0))).toCanonicalJson()))
        }
        File(dir, "song.json").writeText(JSONObject().put("schemaVersion", 2).put("id", id).put("createdAt", createdAt)
            .put("title", title).put("charts", charts).toString())
    }

    private fun eventually(what: String, seconds: Int = 15, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + seconds * 1000L
        while (!condition()) {
            assertTrue(what, SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(25)
        }
    }

    private fun <T> ActivityScenario<MainActivity>.read(block: (MainActivity) -> T): T {
        val value = mutableListOf<T>()
        onActivity { value += block(it) }
        return value.single()
    }

    private fun title(a: Activity) = a.findViewById<TextView>(R.id.selected_title).text.toString()
    private fun play(a: Activity) = a.findViewById<Button>(R.id.play_button)
    private fun navigation(a: Activity, description: String) =
        descendants(a.window.decorView).filterIsInstance<Button>().first { it.contentDescription == description }
    private fun shown(a: Activity, text: String) =
        descendants(a.window.decorView).any { it is TextView && it !is Button && it.text.toString() == text && it.isShown }
    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
    }
}
