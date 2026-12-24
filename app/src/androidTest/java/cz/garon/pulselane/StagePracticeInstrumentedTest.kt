package cz.garon.pulselane

import android.content.Intent
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.SongWindow
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.StagePractice
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
 * Practice of one stage: a failed attempt's results offer the stage it ended in, a completed
 * run's the stage with the most misses; the practice plays that stage alone after a run-up, without strict mode, and
 * saves nothing.
 */
@RunWith(AndroidJUnit4::class)
class StagePracticeInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun aFailedAttemptOffersItsStageAndThePracticePlaysThatStageAlone() = withFixture { songId, chart ->
        val ui = GameTestUi(songId)
        ActivityScenario.launch<GameActivity>(game(songId)).use {
            // No touch in a strict attempt: the first note is missed and the attempt fails in stage 1.
            await(ui, "the failed attempt's results", 30_000) { mode(it) == "RESULTS" && it.findViewById<Button>(R.id.result_practice)?.isShown == true }
            ui.onActivity { activity ->
                val practice = activity.findViewById<Button>(R.id.result_practice)
                assertEquals(activity.getString(R.string.result_practice, "1"), practice.text.toString())
                practice.performClick()
            }
            await(ui, "the practice of stage 1") { it.intent.getIntExtra(GameActivity.EXTRA_PRACTICE_STAGE, -1) == 0 && field<Chart?>(it, "chart") != null }
            ui.onActivity { activity ->
                val expected = requireNotNull(StagePractice.of(chart, 0))
                assertEquals("The practice plays the stage's notes", expected.chart.notes, field<Chart>(activity, "chart").notes)
                assertEquals("…of the recording's stretch from the run-up to the stage end", expected.window,
                    activity.javaClass.getDeclaredMethod("getPlayWindow").apply { isAccessible = true }.invoke(activity) as SongWindow)
                assertFalse("A practice does not end at the first miss", field<Boolean>(activity, "strict"))
                activity.finish()
            }
        }
    }

    /** Strict mode is off by default (0.29.2): a completed run with misses offers a practice too, of its worst stage. */
    @Test fun aCompletedRunWithMissesOffersTheStageWithTheMost() = withFixture(strict = false) { songId, _ ->
        val ui = GameTestUi(songId)
        ActivityScenario.launch<GameActivity>(game(songId)).use {
            // No touch: two misses in every stage, and the first of the tie is offered.
            await(ui, "the completed run's results", 45_000) { mode(it) == "RESULTS" && it.findViewById<Button>(R.id.result_practice)?.isShown == true }
            ui.onActivity { activity ->
                assertFalse("Strict mode off", field<Boolean>(activity, "strict"))
                val practice = activity.findViewById<Button>(R.id.result_practice)
                val upright = activity.resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
                assertEquals(activity.getString(if (upright) R.string.result_practice_misses else R.string.result_practice, "1"), practice.text.toString())
                practice.performClick()
            }
            await(ui, "the practice of stage 1") { it.intent.getIntExtra(GameActivity.EXTRA_PRACTICE_STAGE, -1) == 0 && field<Chart?>(it, "chart") != null }
            ui.onActivity { it.finish() }
        }
    }

    @Test fun aPracticeRunSavesNothing() = withFixture { songId, chart ->
        val ui = GameTestUi(songId)
        ActivityScenario.launch<GameActivity>(game(songId).putExtra(GameActivity.EXTRA_PRACTICE_STAGE, 2)).use {
            // The top bar shows the song's stages at the practised one (not "1 of 1"), already in the run-up of music before it.
            await(ui, "play with the ring shown") { mode(it) == "PLAYING" && it.findViewById<android.view.View>(R.id.game_stage).contentDescription != it.getString(R.string.stage) }
            ui.onActivity { activity ->
                val ring = activity.findViewById<android.view.View>(R.id.game_stage).contentDescription
                val position = requireNotNull(field<GameAudioPlayer?>(activity, "player")).positionSeconds()
                if (position < StagePractice.RUN_UP_SECONDS - .2) assertEquals("In the run-up at $position s", activity.getString(R.string.stage_of, "3", "5"), ring)
            }
            await(ui, "the ring at stage 3 of 5") { it.findViewById<android.view.View>(R.id.game_stage).contentDescription == it.getString(R.string.stage_of, "3", "5") }
            // Without touches every note of stage 3 is missed, yet the practice plays to its end.
            await(ui, "the practice's results", 30_000) { mode(it) == "RESULTS" }
            await(ui, "the note that nothing is saved") {
                it.findViewById<TextView>(R.id.result_record)?.text?.toString() == it.getString(R.string.practice_not_saved, "3")
            }
        }
        assertNull("A practice saves no record", ScoreStore(context).best(chart))
    }

    private fun game(songId: String) = Intent(context, GameActivity::class.java).putExtra(GameActivity.EXTRA_SONG_ID, songId)
        .putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.NORMAL.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** An owned 20 s fixture whose Normal map has five stages of 4 s with two notes each; strict mode as asked, restored after. */
    private fun withFixture(strict: Boolean = true, block: (String, Chart) -> Unit) {
        assumeTrue("Requires scripts/emulator.sh and -e silentAudioTests true",
            InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        val settings = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        val hadStrict = settings.contains("strict_run")
        val strictBefore = settings.getBoolean("strict_run", true)
        check(settings.edit().putBoolean("strict_run", strict).commit())
        val nonce = UUID.randomUUID()
        val source = File(context.cacheDir, "practice-$nonce.wav")
        var songId: String? = null
        var chart: Chart? = null
        try {
            writePulseWave(source, nonce)
            val song = repository.importFile(source, "Practice fixture $nonce")
            check(song.id !in existing) { "The fixture must not alias an existing song" }
            songId = song.id
            val fixture = song.charts.getValue(Difficulty.NORMAL).copy(algorithmVersion = ChartGenerator.ALGORITHM_VERSION, estimatedBpm = null,
                window = null, stages = List(5) { Stage(it, it * 4.0, (it + 1) * 4.0) },
                notes = List(5) { listOf(Note(it * 4.0 + 1.0, it % 3, it), Note(it * 4.0 + 2.0, (it + 1) % 3, it)) }.flatten())
            chart = fixture
            val documentFile = File(context.filesDir, "songs/${song.id}/song.json")
            val document = JSONObject(documentFile.readText())
            document.getJSONObject("charts").put(Difficulty.NORMAL.name, JSONObject(fixture.toCanonicalJson()))
            documentFile.writeText(document.toString())
            block(song.id, fixture)
        } finally {
            settings.edit().apply { if (hadStrict) putBoolean("strict_run", strictBefore) else remove("strict_run") }.commit()
            songId?.let { id ->
                repository.list().firstOrNull { it.id == id }?.let { song -> ScoreStore(context).remove(song.charts.values.flatMap { ScoreStore.identities(it) }) }
                chart?.let { ScoreStore(context).remove(ScoreStore.identities(it)) }
                File(context.filesDir, "songs/$id").deleteRecursively()
            }
            source.delete()
        }
    }

    private fun mode(activity: GameActivity) = field<Any>(activity, "mode").toString()

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: GameActivity, name: String): T =
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun await(ui: GameTestUi, description: String, timeoutMs: Long = 15_000, predicate: (GameActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last = ""
        do {
            val reached = runCatching { ui.onActivity { activity -> last = gameState(activity); predicate(activity) } }.getOrDefault(false)
            if (reached) return
            SystemClock.sleep(20)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("The game did not reach $description within ${timeoutMs / 1000} s ($last)")
    }

    /** Unique quiet pulses every half second for 20 s. */
    private fun writePulseWave(file: File, nonce: UUID) {
        val rate = 22050
        val frames = rate * 20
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
