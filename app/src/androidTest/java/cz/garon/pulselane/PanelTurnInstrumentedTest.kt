package cz.garon.pulselane

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Difficulty
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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

/**
 * The pause panel and the results are laid out for the screen's shape when they appear. Results and an interruption free
 * the orientation (task 3.1), so a phone turned during the attempt turns the results: they must be built again for the new
 * shape, with what already reached them, not the old layout squeezed into it.
 */
@RunWith(AndroidJUnit4::class)
class PanelTurnInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** A paused attempt keeps its orientation on a phone; a resized or turned window still gets a new panel. */
    @Test fun pausePanelFollowsATurnedScreen() = withFixture { ui ->
        await(ui, "a running attempt") { mode(it) in setOf("COUNTDOWN", "PLAYING") && it.findViewById<Button>(R.id.game_pause).isShown }
        ui.onActivity { it.findViewById<Button>(R.id.game_pause).performClick() }
        await(ui, "the pause panel") { mode(it) == "PAUSED" && shown(it) is PausePanel }
        var panel = ui.onActivity { shown(it)!! }
        for (orientation in listOf(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)) {
            val before = panel
            ui.onActivity { it.requestedOrientation = orientation }
            await(ui, "the pause panel built again for $orientation") {
                matches(it, orientation) && shown(it) is PausePanel && shown(it) !== before
            }
            panel = ui.onActivity { activity ->
                val action = activity.findViewById<Button>(R.id.game_resume) ?: activity.findViewById(R.id.game_restart)
                assertNotNull("The panel offers its main action", action)
                assertTrue("The main action is whole on the turned screen", whole(action))
                assertEquals("The attempt stays paused", "PAUSED", mode(activity))
                shown(activity)!!
            }
        }
        // The test ends paused: a turn forced during a pause leaves the window without focus a moment later, which pauses
        // a resumed attempt again, and a phone cannot turn a paused attempt anyway.
    }

    /** Results free the orientation (task 3.1): turning the phone on them must rebuild them for the new shape. */
    @Test fun resultsFollowATurnedScreen() = withFixture { ui ->
        // No touch: the first note is missed and the strict attempt fails into its results.
        await(ui, "the results of the failed attempt", 30_000) { mode(it) == "RESULTS" && shown(it) is RecapView }
        await(ui, "the furthest attempt line") { it.findViewById<TextView>(R.id.result_best).text.isNotEmpty() }
        var results = ui.onActivity { activity ->
            assertEquals("Portrait results stack the disc above the details", LinearLayout.VERTICAL, (shown(activity) as RecapView).orientation)
            shown(activity)!!
        }
        val record = ui.onActivity { it.findViewById<TextView>(R.id.result_record).text.toString() }
        val best = ui.onActivity { it.findViewById<TextView>(R.id.result_best).text.toString() }
        for ((orientation, layout) in listOf(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to LinearLayout.HORIZONTAL,
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to LinearLayout.VERTICAL)) {
            val before = results
            ui.onActivity { it.requestedOrientation = orientation }
            await(ui, "the results built again for $orientation") {
                matches(it, orientation) && shown(it) is RecapView && shown(it) !== before
            }
            results = ui.onActivity { activity ->
                val view = shown(activity) as RecapView
                assertEquals("The results take the turned screen's layout", layout, view.orientation)
                assertEquals("The record line stays", record, activity.findViewById<TextView>(R.id.result_record).text.toString())
                assertEquals("The furthest attempt line stays", best, activity.findViewById<TextView>(R.id.result_best).text.toString())
                for (id in listOf(R.id.result_retry, R.id.result_library)) assertTrue("Result action is whole: ${activity.resources.getResourceEntryName(id)}",
                    whole(activity.findViewById(id)))
                view
            }
        }
    }

    /** An owned imported fixture played in a strict attempt (it ends at the first missed note), removed afterwards. */
    private fun withFixture(block: (GameTestUi) -> Unit) {
        assumeTrue("Requires scripts/emulator.sh and -e silentAudioTests true",
            InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        val settings = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        val hadStrict = settings.contains("strict_run")
        val strictBefore = settings.getBoolean("strict_run", true)
        check(settings.edit().putBoolean("strict_run", true).commit())
        val nonce = UUID.randomUUID()
        val source = File(context.cacheDir, "panel-turn-$nonce.wav")
        var songId: String? = null
        try {
            writePulseWave(source, nonce)
            val song = repository.importFile(source, "Panel turn fixture $nonce")
            check(song.id !in existing) { "The fixture must not alias an existing song" }
            songId = song.id
            val intent = Intent(context, GameActivity::class.java).putExtra(GameActivity.EXTRA_SONG_ID, song.id)
                .putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.NORMAL.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ActivityScenario.launch<GameActivity>(intent).use { block(GameTestUi(song.id)) }
        } finally {
            settings.edit().apply { if (hadStrict) putBoolean("strict_run", strictBefore) else remove("strict_run") }.commit()
            songId?.let { id ->
                repository.list().firstOrNull { it.id == id }?.let { song -> ScoreStore(context).remove(song.charts.values.flatMap { ScoreStore.identities(it) }) }
                File(context.filesDir, "songs/$id").deleteRecursively()
            }
            source.delete()
        }
    }

    private fun shown(activity: GameActivity): View? {
        val overlay = activity.javaClass.getDeclaredField("overlay").apply { isAccessible = true }.get(activity) as FrameLayout
        return if (overlay.visibility == View.VISIBLE && overlay.childCount == 1) overlay.getChildAt(0) else null
    }

    private fun mode(activity: GameActivity) = field<Any>(activity, "mode").toString()

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: GameActivity, name: String): T =
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun matches(activity: GameActivity, orientation: Int) = activity.resources.configuration.orientation ==
        if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT

    /** Laid out, shown and not cut by the window. */
    private fun whole(view: View): Boolean {
        val visible = Rect()
        return view.isShown && view.width > 0 && view.height > 0 && view.getGlobalVisibleRect(visible) &&
            visible.width() == view.width && visible.height() == view.height
    }

    private fun await(ui: GameTestUi, description: String, timeoutMs: Long = 15_000, predicate: (GameActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last = ""
        // The distinct states passed on the way (mode, focus, what the overlay shows), so a stall says how it got there.
        val path = mutableListOf<String>()
        do {
            ui.onActivity { activity ->
                val step = "${mode(activity)}/${if (field<Boolean>(activity, "windowFocused")) "focus" else "nofocus"}/" +
                    "${shown(activity)?.javaClass?.simpleName}"
                if (path.lastOrNull() != step && path.size < 24) path += step
            }
            if (ui.onActivity { activity -> last = "mode=${mode(activity)} shown=${shown(activity)?.javaClass?.simpleName} " +
                    "orientation=${activity.resources.configuration.orientation} pauseRequest=${field<Long>(activity, "pauseRequestId")} " +
                    "fresh=${field<Boolean>(activity, "needsFreshStart")} resumeAfterPause=${field<Boolean>(activity, "resumeAfterPause")} " +
                    "focus=${field<Boolean>(activity, "windowFocused")} foreground=${field<Boolean>(activity, "foreground")} " +
                    "player=${field<GameAudioPlayer?>(activity, "player")?.state}"; predicate(activity) }) return
            SystemClock.sleep(20)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("The game did not reach $description within ${timeoutMs / 1000} s ($last; path ${path.joinToString(" > ")})")
    }

    /** Unique quiet pulses from 0.6 s every half second, so the map has an early first note. */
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
