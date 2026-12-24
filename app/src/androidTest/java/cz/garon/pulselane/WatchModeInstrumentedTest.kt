package cz.garon.pulselane

import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.HoldGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
 * Watch mode: the game plays a map itself with two thumbs, so the map can be judged without
 * playing. Every note is hit PERFECT+, a player's touch changes nothing, and no record is saved.
 */
@RunWith(AndroidJUnit4::class)
class WatchModeInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun theGamePlaysTheMapItselfAndSavesNothing() {
        assumeTrue("Requires scripts/emulator.sh and -e silentAudioTests true",
            InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        val nonce = UUID.randomUUID()
        val source = File(context.cacheDir, "watch-$nonce.wav")
        var songId: String? = null
        try {
            writePulseWave(source, nonce)
            val song = repository.importFile(source, "Watch fixture $nonce")
            check(song.id !in existing) { "The fixture must not alias an existing song" }
            songId = song.id
            val chart = song.charts.getValue(Difficulty.NORMAL)
            assertNull("A unique fixture starts without a record", ScoreStore(context).best(chart))
            val ui = GameTestUi(song.id)
            val intent = Intent(context, GameActivity::class.java).putExtra(GameActivity.EXTRA_SONG_ID, song.id)
                .putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.NORMAL.name).putExtra(GameActivity.EXTRA_WATCH, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ActivityScenario.launch<GameActivity>(intent).use {
                await(ui, "watched play") { mode(it) == "PLAYING" && game(it).judgedEndpoints > 0 }
                // A player's touch in watch mode is no input: no tap outside a note, no hit.
                ui.onActivity { activity ->
                    val view = activity.findViewById<GameView>(R.id.game_field)
                    val origin = IntArray(2).also(view::getLocationInWindow)
                    val now = SystemClock.uptimeMillis()
                    for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(now, now, action, origin[0] + view.width / 6f, origin[1] + view.height * .5f, 0)
                        try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                }
                await(ui, "the results of the watched map", 30_000) { mode(it) == "RESULTS" }
                await(ui, "the results' note that nothing is saved") {
                    it.findViewById<TextView>(R.id.result_record)?.text?.toString() == it.getString(R.string.watch_not_saved)
                }
                ui.onActivity { activity ->
                    val game = game(activity)
                    assertEquals("No note missed", 0, game.missCount)
                    assertEquals("The player's touch changed nothing", 0, game.strayTapCount)
                    assertEquals("Every endpoint judged", game.totalJudgements, game.judgedEndpoints)
                    assertEquals("Every endpoint PERFECT+", game.totalJudgements, game.perfectPlusCount)
                }
            }
            assertNull("Watching saves no record", ScoreStore(context).best(chart))
            assertTrue("The map had notes to watch", chart.notes.isNotEmpty())
        } finally {
            songId?.let { id ->
                repository.list().firstOrNull { it.id == id }?.let { song -> ScoreStore(context).remove(song.charts.values.flatMap { ScoreStore.identities(it) }) }
                File(context.filesDir, "songs/$id").deleteRecursively()
            }
            source.delete()
        }
    }

    private fun mode(activity: GameActivity) = field<Any>(activity, "mode").toString()
    private fun game(activity: GameActivity) = field<HoldGame>(activity, "game")

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: GameActivity, name: String): T =
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun await(ui: GameTestUi, description: String, timeoutMs: Long = 15_000, predicate: (GameActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last = ""
        do {
            if (ui.onActivity { activity -> last = "mode=${mode(activity)}"; predicate(activity) }) return
            SystemClock.sleep(20)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("The game did not reach $description within ${timeoutMs / 1000} s ($last)")
    }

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
