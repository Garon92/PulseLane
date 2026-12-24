package cz.garon.pulselane

import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/** Watch mode starts from the library: a square button with an eye beside "Hrát" opens the selected map, watched. */
@RunWith(AndroidJUnit4::class)
class WatchButtonInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun theEyeBesidePlayOpensTheSelectedMapWatched() {
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        val nonce = UUID.randomUUID()
        val source = File(context.cacheDir, "watch-button-$nonce.wav")
        var songId: String? = null
        try {
            writePulseWave(source, nonce)
            val song = repository.importFile(source, "Watch button fixture $nonce")
            check(song.id !in existing) { "The fixture must not alias an existing song" }
            songId = song.id
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitMain(scenario, "the library") { it.findViewById<View>(R.id.watch_button)?.isShown == true }
                // Move the carousel to the fixture with its real arrow, as a player would.
                repeat(repository.list().size) {
                    val selected = onMain(scenario) { field<LibrarySong?>(it, "selected")?.id }
                    if (selected == song.id) return@repeat
                    onMain(scenario) { activity -> visibleNamed(activity.window.decorView, activity.getString(R.string.library_next))?.performClick() }
                    SystemClock.sleep(300)
                }
                awaitMain(scenario, "the fixture selected") { field<LibrarySong?>(it, "selected")?.id == song.id }
                onMain(scenario) { activity ->
                    val watch = activity.findViewById<Button>(R.id.watch_button)
                    val play = activity.findViewById<Button>(R.id.play_button)
                    assertEquals(activity.getString(R.string.library_watch), watch.contentDescription)
                    assertTrue("The watch button is on and whole", watch.isEnabled && whole(watch))
                    val density = activity.resources.displayMetrics.density
                    assertTrue("Task 8.7: at least 48 dp", watch.width >= 48 * density - .5f && watch.height >= 48 * density - .5f)
                    assertEquals("As tall as Hrát, beside it", play.height, watch.height)
                    assertTrue("Right of Hrát", watch.left > play.right)
                }
                // Landscape puts the details beside the sleeves: the button stays whole beside Hrát there too.
                onMain(scenario) { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                awaitMain(scenario, "the landscape library") {
                    it.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
                        it.findViewById<View>(R.id.watch_button)?.let { watch -> watch.isShown && watch.width > 0 } == true
                }
                SystemClock.sleep(300)
                onMain(scenario) { activity ->
                    val watch = activity.findViewById<Button>(R.id.watch_button)
                    val play = activity.findViewById<Button>(R.id.play_button)
                    val density = activity.resources.displayMetrics.density
                    assertTrue("Landscape: on and whole", watch.isEnabled && whole(watch) && whole(play))
                    assertTrue("Landscape: at least 48 dp", watch.width >= 48 * density - .5f && watch.height >= 48 * density - .5f)
                    watch.performClick()
                }
                val game = awaitGame(song.id)
                assertTrue("The game was opened watched", game.intent.getBooleanExtra(GameActivity.EXTRA_WATCH, false))
                instrumentation.runOnMainSync { game.finish() }
            }
        } finally {
            songId?.let { id ->
                repository.list().firstOrNull { it.id == id }?.let { song -> ScoreStore(context).remove(song.charts.values.flatMap { ScoreStore.identities(it) }) }
                File(context.filesDir, "songs/$id").deleteRecursively()
            }
            source.delete()
        }
    }

    private fun visibleNamed(view: View, name: String): View? {
        if (view.isShown && view.contentDescription?.toString() == name) return view
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) visibleNamed(view.getChildAt(i), name)?.let { return it }
        return null
    }

    private fun whole(view: View): Boolean {
        val visible = Rect()
        return view.isShown && view.getGlobalVisibleRect(visible) && visible.width() == view.width && visible.height() == view.height
    }

    private fun <T> onMain(scenario: ActivityScenario<MainActivity>, action: (MainActivity) -> T): T {
        var value: Result<T>? = null
        scenario.onActivity { value = runCatching { action(it) } }
        return requireNotNull(value).getOrThrow()
    }

    private fun awaitMain(scenario: ActivityScenario<MainActivity>, description: String, predicate: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (onMain(scenario) { field<Boolean>(it, "loadedOnce") && predicate(it) }) return
            SystemClock.sleep(50)
        }
        error("The library did not show $description")
    }

    private fun awaitGame(songId: String): GameActivity {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var found: GameActivity? = null
            instrumentation.runOnMainSync {
                found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<GameActivity>()
                    .singleOrNull { it.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) == songId }
            }
            found?.let { return it }
            SystemClock.sleep(50)
        }
        error("The watched game did not open")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: MainActivity, name: String): T =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    /** Unique quiet pulses from 0.6 s every half second. */
    private fun writePulseWave(file: File, nonce: UUID) {
        val rate = 22050
        val frames = rate * 6
        val bytes = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        val noise = Random(nonce.mostSignificantBits xor nonce.leastSignificantBits)
        repeat(frames) { index ->
            val t = index.toDouble() / rate
            val phase = (t - 0.6) % 0.5
            val pulse = if (t >= 0.6) sin(2 * PI * 90 * phase) * exp(-phase * 32) * 0.7 else 0.0
            bytes.putShort(((pulse + noise.nextDouble(-0.0005, 0.0005)) * 32767).toInt().toShort())
        }
        file.writeBytes(bytes.array())
    }
}
