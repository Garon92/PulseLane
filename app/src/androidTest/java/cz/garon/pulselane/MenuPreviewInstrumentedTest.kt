package cz.garon.pulselane

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MenuPreviewInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun mutingLibraryMusicSurvivesRecreationAndLeavesThePlayActionEnabled() {
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val before = prefs.all["menu_muted"] as? Boolean
        try {
            prefs.edit().remove("menu_muted").commit()
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                await(screen) { player(it) != null && !it.libraryBusyForTest() }
                screen.onActivity { a ->
                    val sound = a.findViewById<Button>(R.id.preview_sound)
                    assertTrue(sound.isShown && sound.isEnabled)
                    assertEquals(a.getString(R.string.library_mute), sound.contentDescription)
                    assertTrue(sound.performClick())
                    assertNull(player(a))
                }
                screen.recreate()
                await(screen) { !it.libraryBusyForTest() }
                screen.onActivity { a ->
                    val sound = a.findViewById<Button>(R.id.preview_sound)
                    assertNull(player(a))
                    assertTrue(a.findViewById<Button>(R.id.play_button).isEnabled)
                    assertEquals(a.getString(R.string.library_unmute), sound.contentDescription)
                    assertTrue(sound.performClick())
                }
                await(screen) { player(it)?.isPlaying == true }
            }
        } finally {
            prefs.edit().apply { if (before == null) remove("menu_muted") else putBoolean("menu_muted", before) }.commit()
        }
    }

    @Test fun musicFollowsTheVisibleSleeveAcrossImportBrowseResumeAndDeletion() {
        val ctx = instrumentation.targetContext
        val repo = SongRepository(ctx)
        val before = repo.list().mapTo(mutableSetOf()) { it.id }
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val previousSong = prefs.getString("song", null)
        val previousLevel = prefs.getString("level", null)
        val folder = File(ctx.cacheDir,java.util.UUID.randomUUID().toString()).apply { check(mkdir()) }
        val wav = File(folder,"Test Artist - A song with a deliberately long title that wraps onto a second line in the library.wav")
        val mp3 = File(folder,"Echo.mp3")
        try {
            SongRepository.writeDemo(wav)
            instrumentation.context.assets.open("pulse-fixture-vbr.mp3").use { input -> mp3.outputStream().use(input::copyTo) }
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                await(screen) { it.findViewById<Button>(R.id.play_button).isEnabled }
                if (before.isEmpty()) {
                    awaitAudio(screen, 64000)
                    screen.onActivity { a ->
                        assertFalse(a.findViewById<Button>(R.id.import_button).isShown)
                        assertTrue(a.findViewById<Button>(R.id.demo_button).isShown)
                    }
                }
                import(screen, wav)
                awaitAudio(screen, 24000)
                var positions = emptyList<Int>()
                if (before.isEmpty()) {
                    await(screen) { a -> a.findViewById<TextView>(R.id.selected_title).let {
                        it.text.startsWith("A song with") && it.lineCount == 2 && !it.isLayoutRequested
                    } }
                    screen.onActivity { a -> positions = layoutBounds(a) }
                }
                val firstId = requireNotNull(prefs.getString("song",null))
                import(screen, mp3)
                val second = awaitAudio(screen, 30000)
                var initialPosition = 0
                screen.onActivity { a ->
                    if (before.isEmpty()) {
                        assertEquals(1, a.findViewById<TextView>(R.id.selected_title).lineCount)
                        assertEquals("The title, sleeve and controls must stay in place",positions,layoutBounds(a))
                    }
                    initialPosition = second.currentPosition
                    assertTrue(initialPosition > 1000)
                    // Since task 8.1 a difficulty's button reads its name over its stars.
                    assertTrue(levelButton(a.window.decorView, "Hard")!!.performClick())
                    assertSame(second, player(a))
                }
                // Let the real excerpt loop back once, keeping the same player/selection.
                var furthest = initialPosition
                await(screen, 18500) { a ->
                    val p = player(a)
                    val at = if (p === second && p.isPlaying) p.currentPosition else -1
                    if (at >= 0) furthest = maxOf(furthest, at)
                    at >= 0 && furthest - at > 9000
                }
                val order = repo.list().map { it.id }
                val current = order.indexOf(prefs.getString("song",null))
                val target = order.indexOf(firstId)
                assertTrue(current >= 0 && target >= 0 && current != target)
                for (step in 1..kotlin.math.abs(target-current)) {
                    val direction = if (target > current) 1 else -1
                    screen.onActivity { swipe(it,R.id.selected_title,direction) }
                    await(screen) { prefs.getString("song",null) == order[current + step*direction] }
                }
                awaitAudio(screen, 24000)
                val back = if (current < target) -1 else 1
                screen.onActivity { swipe(it,R.id.play_button,back) }
                await(screen) { prefs.getString("song",null) == order[target+back] }
                screen.onActivity { swipe(it,R.id.library_list,-back) }
                awaitAudio(screen, 24000)
                screen.moveToState(Lifecycle.State.CREATED)
                screen.onActivity { assertNull(player(it)) }
                screen.moveToState(Lifecycle.State.RESUMED)
                awaitAudio(screen, 24000)
                screen.recreate()
                awaitAudio(screen, 24000)

                if (before.isEmpty()) {
                    deleteSelected(screen)
                    awaitAudio(screen, 30000)
                    deleteSelected(screen)
                    awaitAudio(screen, 64000)
                    assertTrue(repo.list().isEmpty())
                }
            }
        } finally {
            repo.list().filter { it.id !in before }.forEach { repo.deleteSong(it.id) }
            prefs.edit().putString("song",previousSong).putString("level",previousLevel).commit()
            folder.deleteRecursively()
        }
    }

    // Task 8.7: the title block keeps the space of two title lines and the artist, so a shorter title centres inside it
    // while the block, the sleeve and the controls stay where they are.
    private fun layoutBounds(a: MainActivity): List<Int> =
        listOf(a.findViewById<View>(R.id.library_list), a.findViewById<View>(R.id.selected_title).parent as View,
            a.findViewById<View>(R.id.play_button)).flatMap { v ->
            val location = IntArray(2)
            v.getLocationInWindow(location)
            listOf(location[1],v.height)
        }

    private fun swipe(a: MainActivity, id: Int, direction: Int) {
        val view = a.findViewById<View>(id)
        val origin = IntArray(2)
        view.getLocationInWindow(origin)
        val width = a.window.decorView.width
        val startX = width * if (direction > 0) .75f else .25f
        val y = origin[1] + view.height*.5f
        val time = SystemClock.uptimeMillis()
        for ((step, action) in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP).withIndex()) {
            val event = MotionEvent.obtain(time, time+step*65, action, startX - direction*step*width*.23f, y, 0)
            try { a.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    private fun import(screen: ActivityScenario<MainActivity>, file: File) = screen.onActivity { a ->
        val result = MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Intent::class.java)
        result.isAccessible = true
        result.invoke(a, 10, Activity.RESULT_OK, Intent().setData(Uri.fromFile(file)))
    }

    private fun deleteSelected(screen: ActivityScenario<MainActivity>) {
        // Task 8.7: deleting starts by holding the sleeve; the confirmation's button reads "Smazat skladbu".
        screen.onActivity { assertTrue(it.findViewById<View>(R.id.library_list).performLongClick()) }
        val deadline = SystemClock.uptimeMillis() + 3500
        do {
            val positive = instrumentation.uiAutomation.rootInActiveWindow
                ?.findAccessibilityNodeInfosByText("Smazat skladbu")?.firstOrNull { it.className == "android.widget.Button" && it.text.toString() == "Smazat skladbu" }
            if (positive?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            SystemClock.sleep(60)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Delete confirmation did not appear")
    }

    private fun levelButton(view: View, name: String): View? {
        if (view is Button && view.text.toString().startsWith("$name\n")) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) levelButton(view.getChildAt(i), name)?.let { return it }
        return null
    }

    private fun find(view: View, label: String): View? {
        if ((view as? TextView)?.text == label || view.contentDescription == label) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i),label)?.let { return it }
        return null
    }

    private fun player(a: MainActivity): MediaPlayer? {
        val music = MainActivity::class.java.getDeclaredField("music").apply { isAccessible = true }.get(a)
        return ScreenMusic::class.java.getDeclaredField("player").apply { isAccessible = true }.get(music) as? MediaPlayer
    }

    private fun awaitAudio(screen: ActivityScenario<MainActivity>, duration: Int): MediaPlayer {
        var match: MediaPlayer? = null
        await(screen) { a ->
            val p = player(a)
            if (p != null && runCatching { p.isPlaying && kotlin.math.abs(p.duration-duration) < 300 }.getOrDefault(false)) match = p
            match != null
        }
        return requireNotNull(match)
    }

    private fun await(screen: ActivityScenario<MainActivity>, timeout: Long = 30000, condition: (MainActivity)->Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeout
        do {
            var ready = false
            screen.onActivity { ready = condition(it) }
            if (ready) return
            SystemClock.sleep(65)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out waiting for menu preview")
    }
}
