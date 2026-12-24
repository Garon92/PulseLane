package cz.garon.pulselane

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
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
 * Task 8.7: a song is deleted by holding its sleeve. The main screen has no delete button; the confirmation has the
 * import's look; "Zrušit" keeps the song and "Smazat skladbu" deletes it and shows the next one. Saves
 * files/delete-panel.png; nothing is played.
 */
@RunWith(AndroidJUnit4::class)
class SongDeleteInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun holdingTheSleeveAsksBeforeTheSongIsDeleted() {
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val previousSong = prefs.getString("song", null)
        val ids = listOf("Delete test first", "Delete test second").map { song(ctx, it) }
        try {
            prefs.edit().putString("song", ids[0]).commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitDeletable(scenario, "Delete test first")
                scenario.onActivity { a ->
                    assertEquals("No delete button on the main screen", emptyList<String>(),
                        texts(a.window.decorView).filter { it.contains("Smazat") })
                    val action = a.findViewById<View>(R.id.library_list).createAccessibilityNodeInfo().actionList
                        .single { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
                    assertEquals("A screen reader offers the long press as renaming or deleting", "Přejmenovat nebo smazat skladbu", action.label)
                }

                hold(scenario)
                awaitNode("Upravit „Delete test first“")
                SystemClock.sleep(400)
                val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try { File(ctx.filesDir, "delete-panel.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                finally { bitmap.recycle() }
                click("Zrušit")
                awaitGone("Upravit „Delete test first“")
                SystemClock.sleep(300)
                assertTrue("Zrušit keeps the song", File(ctx.filesDir, "songs/${ids[0]}").isDirectory)

                scenario.onActivity { a ->
                    val options = a.findViewById<Button>(R.id.song_options)
                    assertTrue(options.isShown && options.isEnabled)
                    assertEquals(a.getString(R.string.song_panel_action), options.contentDescription)
                    assertTrue(options.performClick())
                }
                awaitNode("Upravit „Delete test first“")
                assertTrue("Opening options does not remove a song", File(ctx.filesDir, "songs/${ids[0]}").isDirectory)
                click("Smazat skladbu")
                awaitDeletable(scenario, "Delete test second")
                assertFalse("Smazat skladbu deletes it", File(ctx.filesDir, "songs/${ids[0]}").isDirectory)
                assertEquals(listOf(ids[1]), SongRepository(ctx).list().map { it.id }.filter { it in ids })
            }
        } finally {
            prefs.edit().putString("song", previousSong).commit()
            for (id in ids) if (File(ctx.filesDir, "songs/$id").isDirectory) SongRepository(ctx).deleteSong(id)
        }
    }

    /**
     * A review of 30. 11. 2026: a song kept the name its file or tags gave it. Holding the sleeve offers its name to change;
     * the new title shows at once and stays, and an empty artist leaves none rather than splitting the title at its dash.
     */
    @Test fun holdingTheSleeveRenamesTheSong() {
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val previousSong = prefs.getString("song", null)
        val id = song(ctx, "Interpret souboru - track01")
        try {
            prefs.edit().putString("song", id).commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitDeletable(scenario, "track01")
                hold(scenario)
                awaitNode("Upravit „track01“")
                scenario.onActivity { a ->
                    val panel = requireNotNull(MainActivity::class.java.getDeclaredField("deletePanel").apply { isAccessible = true }.get(a) as android.app.Dialog?)
                    assertEquals("The fields start with the shown name", "track01", panel.findViewById<EditText>(R.id.rename_title).text.toString())
                    assertEquals("Interpret souboru", panel.findViewById<EditText>(R.id.rename_artist).text.toString())
                    panel.findViewById<EditText>(R.id.rename_title).setText("Moje píseň - remix")
                    panel.findViewById<EditText>(R.id.rename_artist).setText("")
                    assertTrue(panel.findViewById<Button>(R.id.rename_confirm).performClick())
                }
                awaitDeletable(scenario, "Moje píseň - remix")
            }
            val repository = SongRepository(ctx)
            val song = repository.get(id)
            assertEquals("Moje píseň - remix", song.title)
            assertNull("No artist", song.artist)
            assertTrue(song.renamed)
            val sleeve = SleeveStore(ctx).read(song, repository.audioFile(id))
            assertEquals("The name as given, not split at its dash", "Moje píseň - remix", sleeve.title)
            assertEquals("", sleeve.artist)
        } finally {
            prefs.edit().putString("song", previousSong).commit()
            if (File(ctx.filesDir, "songs/$id").isDirectory) SongRepository(ctx).deleteSong(id)
        }
    }

    /**
     * A review of 30. 11. 2026: a second library screen (opened by sharing music over a game) deleted a song that the
     * library under the game kept showing, and playing it failed. A library coming back to the screen loads again when
     * songs were deleted, renamed or restored meanwhile.
     */
    @Test fun aSongDeletedElsewhereIsGoneWhenTheLibraryComesBack() {
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val previousSong = prefs.getString("song", null)
        val ids = listOf("Refresh test first", "Refresh test second").map { song(ctx, it) }
        @Suppress("UNCHECKED_CAST")
        fun listed(a: MainActivity) = (MainActivity::class.java.getDeclaredField("songs").apply { isAccessible = true }.get(a) as List<LibrarySong>).map { it.id }
        try {
            prefs.edit().putString("song", ids[0]).commit()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitDeletable(scenario, "Refresh test first")
                // A game, or a second library, covers this one; the other screen deletes the song.
                scenario.moveToState(Lifecycle.State.CREATED)
                SongRepository(ctx).deleteSong(ids[0])
                scenario.moveToState(Lifecycle.State.RESUMED)
                var gone = false
                val deadline = SystemClock.uptimeMillis() + 30_000
                while (!gone && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { a -> gone = ids[0] !in listed(a) && ids[1] in listed(a) }
                    if (!gone) SystemClock.sleep(50)
                }
                assertTrue("The deleted song left the library that came back", gone)
            }
        } finally {
            prefs.edit().putString("song", previousSong).commit()
            for (id in ids) if (File(ctx.filesDir, "songs/$id").isDirectory) SongRepository(ctx).deleteSong(id)
        }
    }

    /** A song with the demo audio and outdated charts; the library makes current ones before it can be deleted. */
    private fun song(ctx: Context, title: String): String {
        val id = UUID.randomUUID().toString()
        val dir = File(ctx.filesDir, "songs/$id").apply { check(mkdirs()) }
        SongRepository.writeDemo(File(dir, "audio.source"))
        val charts = JSONObject().apply {
            for (d in Difficulty.entries) put(d.name, JSONObject(Chart(24.0, d, "1".repeat(64), "old", 0, 120.0,
                listOf(Stage(0, 0.0, 24.0)), listOf(Note(1.0, 0, 0))).toCanonicalJson()))
        }
        File(dir, "song.json").writeText(JSONObject().put("schemaVersion", 2).put("id", id).put("createdAt", 1)
            .put("title", title).put("charts", charts).toString())
        return id
    }

    /** Waits until [title] is shown and its sleeve can be held to delete it (no import or conversion running). */
    private fun awaitDeletable(scenario: ActivityScenario<MainActivity>, title: String) {
        var ready = false
        val deadline = SystemClock.uptimeMillis() + 60_000
        while (!ready && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { a -> ready = a.findViewById<TextView>(R.id.selected_title).text == title &&
                a.findViewById<View>(R.id.library_list).isLongClickable }
            SystemClock.sleep(50)
        }
        assertTrue("\"$title\" did not become deletable", ready)
    }

    /** Holds a finger on the middle of the sleeve a little longer than a long press and lifts it. */
    private fun hold(scenario: ActivityScenario<MainActivity>) {
        val at = FloatArray(2)
        scenario.onActivity { a ->
            val sleeve = a.findViewById<View>(R.id.library_list)
            val origin = IntArray(2).also { sleeve.getLocationInWindow(it) }
            at[0] = origin[0] + sleeve.width / 2f; at[1] = origin[1] + sleeve.height / 2f
        }
        val start = SystemClock.uptimeMillis()
        fun send(action: Int) = scenario.onActivity { a ->
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, at[0], at[1], 0)
            try { a.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN)
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 300L)
        send(MotionEvent.ACTION_UP)
    }

    private fun node(text: String): AccessibilityNodeInfo? = instrumentation.uiAutomation.rootInActiveWindow
        ?.findAccessibilityNodeInfosByText(text)?.firstOrNull { it.text?.toString() == text }

    private fun awaitNode(text: String): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) { node(text)?.let { return it }; SystemClock.sleep(60) }
        error("\"$text\" did not appear")
    }

    private fun awaitGone(text: String) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) { if (node(text) == null) return; SystemClock.sleep(60) }
        error("\"$text\" did not go away")
    }

    private fun click(text: String) {
        val button = awaitNode(text)
        assertEquals("android.widget.Button", button.className)
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun texts(root: View): List<String> = buildList {
        if (root is TextView && root.isShown) add(root.text.toString())
        if (root is ViewGroup) for (i in 0 until root.childCount) addAll(texts(root.getChildAt(i)))
    }
}
