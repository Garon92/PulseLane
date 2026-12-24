package cz.garon.pulselane

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage as ActivityStage
import cz.garon.pulselane.core.*
import org.json.JSONObject
import org.junit.Assert.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sin

// Shared by the game screen tests (tasks 3.1 and 3.3).

/** All text on screen under [view], one line per text view. */
internal fun screenText(view: android.view.View): String = when (view) {
    is android.widget.TextView -> view.text.toString()
    is android.view.ViewGroup -> (0 until view.childCount).joinToString("\n") { screenText(view.getChildAt(it)) }
    else -> ""
}

/** The game's private mode, by name. */
internal fun gameMode(a: GameActivity) = GameActivity::class.java.getDeclaredField("mode").apply { isAccessible = true }.get(a).toString()

/** Where the game stands, for a wait that timed out: what the panel says and who has the focus tell a glitch of a busy host from a bug. */
internal fun gameState(a: GameActivity): String {
    fun value(name: String) = GameActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a)
    val audio = value("player") as GameAudioPlayer?
    val game = value("game") as HoldGame?
    @Suppress("UNCHECKED_CAST") val panel = value("pausePanel") as Pair<String?, Boolean>?
    return "${gameMode(a)}, music ${audio?.state} at ${audio?.positionSeconds()} s, glitch ${audio?.recoverableGlitch}, " +
        "judged ${game?.judgedEndpoints} of ${game?.totalJudgements}, panel ${panel?.first ?: "without a message"}, " +
        "on screen ${value("foreground")}, focus ${value("windowFocused")}"
}

/**
 * Opens the game without ActivityScenario: its launch waits for an idle main thread, and a quickly loaded song
 * keeps drawing from the countdown to the results. State is read on the main thread while the game runs.
 */
internal class GameScreen(launch: Intent) : java.io.Closeable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    val activity: GameActivity

    init {
        val resumed = CountDownLatch(1)
        var opened: GameActivity? = null
        val callback = ActivityLifecycleCallback { a, stage ->
            if (a is GameActivity && stage == ActivityStage.RESUMED && opened == null) { opened = a; resumed.countDown() }
        }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        monitor.addLifecycleCallback(callback)
        try {
            instrumentation.targetContext.startActivity(launch)
            check(resumed.await(20, TimeUnit.SECONDS)) { "The game screen did not open" }
        } finally { monitor.removeLifecycleCallback(callback) }
        activity = requireNotNull(opened)
    }

    fun <T> read(block: (GameActivity) -> T): T {
        val box = mutableListOf<T>()
        instrumentation.runOnMainSync { box += block(activity) }
        return box.single()
    }

    fun waitFor(what: String, millis: Long = 22_000, predicate: (GameActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + millis
        while (SystemClock.uptimeMillis() < deadline) {
            if (read(predicate)) return
            SystemClock.sleep(10)
        }
        fail("Timed out: $what (${read(::gameState)})")
    }

    override fun close() {
        instrumentation.runOnMainSync { activity.finish() }
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!read { it.isDestroyed } && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(20)
    }
}

internal fun withGameSong(block: (Context, Intent) -> Unit) {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val hadStrict = prefs.contains("strict_run")
    val oldStrict = prefs.getBoolean("strict_run", true)
    val id = UUID.randomUUID().toString()
    val folder = File(context.filesDir, "songs/$id")
    check(folder.mkdirs())
    // Nobody touches the lanes, so the strict run ends at the first note on the results screen.
    val map = Chart(8.5, Difficulty.NORMAL, id.replace("-", "").repeat(2), ChartGenerator.ALGORITHM_VERSION, 0,
        120.0, listOf(Stage(0, 0.0, 8.5)), listOf(Note(5.0, 1, 0), Note(7.0, 0, 0)))
    val launch = Intent(context, GameActivity::class.java).putExtra(GameActivity.EXTRA_SONG_ID, id)
        .putExtra(GameActivity.EXTRA_DIFFICULTY, "NORMAL").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        val rate = 22050
        val frames = (map.durationSeconds * rate).toInt()
        val wav = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) { wav.putShort((3000 * sin(it * .056)).toInt().toShort()) }
        File(folder, "audio.source").writeBytes(wav.array())
        val charts = JSONObject().apply { Difficulty.entries.forEach { put(it.name, JSONObject(map.copy(difficulty = it).toCanonicalJson())) } }
        File(folder, "song.json").writeText(JSONObject().put("schemaVersion", 2).put("id", id).put("title", "Window")
            .put("createdAt", 1).put("charts", charts)
            .put("playback", PlaybackIndex(OutputLayout.create(rate, 1, RawPcmEncoding.S16_LE),
                frames.toLong(), PcmPreparationMode.DIRECT_KNOWN).json()).toString())
        assertTrue(prefs.edit().putBoolean("strict_run", true).commit())
        block(context, launch)
    } finally {
        prefs.edit().apply { if (hadStrict) putBoolean("strict_run", oldStrict) else remove("strict_run") }.commit()
        folder.deleteRecursively()
        File(context.filesDir, "records/${ScoreStore.identity(map)}.json").delete()
    }
}
