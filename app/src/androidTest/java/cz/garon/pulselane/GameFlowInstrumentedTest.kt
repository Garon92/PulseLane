package cz.garon.pulselane

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.AtomicFile
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.Judgement
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random

/** Uses real decoded audio and real Activity input; only run in the owned, muted AVD. */
@RunWith(AndroidJUnit4::class)
class GameFlowInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun importedSongCanPauseFinishWithMissesPersistAndRetryWithMultitouch() {
        assumeTrue("Requires scripts/emulator.sh and -e silentAudioTests true",
            InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        val repository = SongRepository(context)
        val existingIds = repository.list().map { it.id }.toSet()
        // The flow finishes a run with misses; a strict run (the default setting since it came) ends at the first miss.
        val settings = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        val hadStrict = settings.contains("strict_run")
        val strictBefore = settings.getBoolean("strict_run", true)
        check(settings.edit().putBoolean("strict_run", false).commit())
        val nonce = UUID.randomUUID()
        val source = File(context.cacheDir, "game-flow-$nonce.wav")
        var ownedSong: LibrarySong? = null
        var ownedRecordFile: File? = null
        try {
            writePulseWave(source, nonce)
            // Instrumentation tests execute off the main thread: decoding/import never blocks UI.
            val song = repository.importFile(source, "Game flow fixture $nonce")
            assertFalse("The fixture must not alias an existing user song", song.id in existingIds)
            ownedSong = song
            val chart = song.charts.getValue(Difficulty.NORMAL)
            assertTrue("Fixture produces a playable chart", chart.notes.isNotEmpty())
            assertEquals(6.0, chart.durationSeconds, 0.1)
            assertNull("Unique PCM should start without an existing record", ScoreStore(context).best(chart))
            ownedRecordFile = File(context.filesDir, "records/${ScoreStore.identity(chart)}.json")

            val intent = Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, song.id)
                .putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.NORMAL.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ui = GameTestUi(song.id)
            ActivityScenario.launch<GameActivity>(intent).use {
                // Launch may return only after the animated first run finishes. Begin the
                // measured run through real controls after launch, without rewriting clocks.
                awaitUi(ui, "launch ready for UI retry", 20_000) {
                    activityField<Any>(it, "mode").toString() in setOf("COUNTDOWN", "PLAYING", "PAUSED", "RESULTS") &&
                        it.findViewById<GameView>(R.id.game_field).let { field -> field.width > 0 && field.height > 0 }
                }
                restartThroughUi(ui)
                awaitUi(ui, "measured initial countdown", 20_000) {
                    activityField<Any>(it, "mode").toString() == "COUNTDOWN" &&
                        activityField<Long>(it, "countdownEnd") > SystemClock.uptimeMillis() + 700L
                }
                // The pre-roll tap comes 30 ms before the countdown ends, while the field takes touches before the start
                // (GameActivity.PRE_ROLL_INPUT_MS), as a thumb's would; a touch delivered seconds later with an old time is not
                // one the input clock maps.
                val countdownEnd = ui.onActivity { activityField<Long>(it, "countdownEnd") }
                SystemClock.sleep(maxOf(0L, countdownEnd - 30L - SystemClock.uptimeMillis()))
                val preRoll = ui.onActivity { activity ->
                    assertEquals("0", activity.findViewById<TextView>(R.id.game_score).text.toString())
                    sendQueuedPreRoll(activity, nonce)
                }
                // A touch waits in the input queue until the audio clock maps its time (GameActivity.pendingLaneInputs), so the stray is
                // counted after the tap returns; the judging offset stays shifted until then.
                runCatching { awaitUi(ui, "queued pre-roll judged", 5_000) { activityField<HoldGame>(it, "game").strayTapCount > preRoll.previousStrays } }
                ui.onActivity { activity -> finishQueuedPreRoll(activity, preRoll, nonce) }
                awaitPlayback(ui, "first playback")
                ui.onActivity { activity -> activity.findViewById<Button>(R.id.game_pause).performClick() }
                awaitUi(ui, "pause overlay") {
                    it.findViewById<Button>(R.id.game_resume)?.isShown == true &&
                        !it.playbackActive && !it.findViewById<GameView>(R.id.game_field).acceptsInput
                }
                SystemClock.sleep(250)
                ui.onActivity { activity ->
                    assertFalse("Paused playfield rejects touches", activity.findViewById<GameView>(R.id.game_field).acceptsInput)
                    assertFalse("Pause leaves active playback", activity.playbackActive)
                    // An interruption replaces the pause panel with one that has no resume (P5 on a loaded emulator).
                    requireNotNull(activity.findViewById<Button>(R.id.game_resume)) { "The pause panel lost its resume: ${describe(activity)}" }.performClick()
                }
                awaitPlayback(ui, "resumed playback")

                // Hold the UI just before real EOF and pause 120 ms into its tail. The native transport ends on its own
                // thread; the player adopts that end only through the main thread, which the test holds, so the completion
                // callback is still queued when the pause comes. It must not erase the paused tail.
                awaitUi(ui, "approaching native EOF") {
                    val audio = activityField<GameAudioPlayer>(it, "player")
                    audio.state == GameAudioPlayer.State.PLAYING && audio.positionSeconds() >= audio.durationSeconds - 0.5
                }
                ui.onActivity { activity ->
                    val audio = activityField<GameAudioPlayer>(activity, "player")
                    val deadline = SystemClock.elapsedRealtime() + 2_000
                    while (audio.completionUptimeMillis == 0L && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(5)
                    assertTrue("Native EOF occurs independently of the blocked UI", audio.completionUptimeMillis > 0L)
                    assertEquals("The completion callback waits behind the held UI", GameAudioPlayer.State.PLAYING, audio.state)
                    SystemClock.sleep(120)
                    activity.findViewById<Button>(R.id.game_pause).performClick()
                }
                // The silent tail's pause settles after the queued completion callback has run.
                awaitUi(ui, "pause settled in the completion tail") {
                    activityField<Long>(it, "pausedPostRoll") > 0L && it.findViewById<Button>(R.id.game_resume)?.isShown == true
                }
                ui.onActivity { activity ->
                    val pausedTail = activityField<Long>(activity, "pausedPostRoll")
                    assertTrue("Pause captures the elapsed completion tail: $pausedTail ms", pausedTail >= 100L)
                    assertEquals("Delayed completion must not end the paused run", "PAUSED", activityField<Any>(activity, "mode").toString())
                    activity.findViewById<Button>(R.id.game_resume).performClick()
                }

                // Deliberately miss every note. Missing notes must not lock or terminate play.
                awaitUi(ui, "completed results", 60_000) { it.findViewById<Button>(R.id.result_retry)?.isShown == true }
                ui.onActivity { activity ->
                    assertEquals("0", activity.findViewById<TextView>(R.id.result_score).text.toString())
                    assertEquals("DOHRÁNO", activity.findViewById<TextView>(R.id.result_medal).text.toString())
                    assertFalse(activity.findViewById<GameView>(R.id.game_field).acceptsInput)
                    assertFalse("Results are no longer live playback", activity.playbackActive)
                }
                awaitUi(ui, "persisted result") {
                    val message = it.findViewById<TextView>(R.id.result_record)?.text?.toString().orEmpty()
                    check(!message.startsWith("Rekord se nepodařilo")) { message }
                    message.isNotBlank() && !message.startsWith("Ukládám")
                }
                val record = requireNotNull(ScoreStore(context.createPackageContext(context.packageName, 0)).best(chart))
                assertEquals("Finished no-input run is saved", 0, record.score)
                assertEquals(0.0, record.accuracy, 0.0)
                assertEquals(0, record.maxCombo)

                ui.onActivity { it.findViewById<Button>(R.id.result_retry).performClick() }
                awaitUi(ui, "retry playback with a running audio clock") {
                    it.playbackActive && activityField<GameAudioPlayer>(it, "player").positionSeconds() > 0.5
                }
                ui.onActivity { activity ->
                    assertEquals("Retry starts at score zero", "0", activity.findViewById<TextView>(R.id.game_score).text.toString())
                    assertTrue(activity.findViewById<TextView>(R.id.game_combo).text.toString().contains("kombo 0"))
                    assertNull("Results overlay was replaced", activity.findViewById<Button>(R.id.result_retry))
                }
                verifyQueuedTouchesFollowEventTime(ui)
                ui.onActivity { activity ->
                    verifyRealPointerRouting(activity, activity.findViewById(R.id.game_field))
                    activity.findViewById<Button>(R.id.game_pause).performClick()
                }
                awaitUi(ui, "retry paused") {
                    it.findViewById<Button>(R.id.game_resume)?.isShown == true && !it.playbackActive
                }
            } // The actual Activity and audio transport are closed before removing their source.

            assertNotNull("Saved record survives destruction of the game Activity", ScoreStore(context).best(chart))
            assertTrue("Other library entries remain intact", repository.list().map { it.id }.containsAll(existingIds))
        } finally {
            settings.edit().apply { if (hadStrict) putBoolean("strict_run", strictBefore) else remove("strict_run") }.commit()
            ownedSong?.let { File(context.filesDir, "songs/${it.id}").deleteRecursively() }
            ownedRecordFile?.let { AtomicFile(it).delete() }
            source.delete()
        }
    }

    /**
     * Two touches on one tile reach the input queue later one first, as a swipe from a batch of older moves can follow a
     * newer touch. Both arrive within the game's 100 ms delivery grace. Once the audio clock maps them the queue judges by
     * event time: the touch on time takes the note, the later one on the judged tile counts as a tap outside a note.
     */
    private fun verifyQueuedTouchesFollowEventTime(ui: GameTestUi) {
        class Pick(val index: Int, val lane: Int, val audioAt: Double, val strays: Int)
        val chosen = ui.onActivity { activity ->
            val audio = activityField<GameAudioPlayer>(activity, "player")
            val judge = activityField<Double>(activity, "judgeSeconds")
            val chart = activityField<Chart>(activity, "chart")
            val now = audio.positionSeconds()
            val index = chart.notes.indices.firstOrNull { i ->
                val note = chart.notes[i]
                note.endTimeSeconds == null && note.swipe == null && note.timeSeconds + judge in (now + 0.6)..(chart.durationSeconds - 0.5)
            } ?: error("No tap note at least 0.6 s ahead in the retry")
            Pick(index, chart.notes[index].lane, chart.notes[index].timeSeconds + judge, activityField<HoldGame>(activity, "game").strayTapCount)
        }
        // The note's moment from the AudioTrack's own timestamp, read fresh: an estimate from the start of playback can be
        // 40 ms off under a heavy host load, which would blur PERFECT+ (on time) into PERFECT (the later touch).
        val onTime = uptimeAtAudio(ui, chosen.audioAt)
        val later = onTime + 45L
        while (SystemClock.uptimeMillis() < later) SystemClock.sleep(1)
        ui.onActivity { activity ->
            val game = activityField<HoldGame>(activity, "game")
            assertNull("The note waits for its touches", game.headJudgementAt(chosen.index))
            val touch = requireNotNull(activity.findViewById<GameView>(R.id.game_field).onTouchTile)
            touch(TileTouch(TouchKind.DOWN, 7, chosen.lane, chosen.index), later)
            touch(TileTouch(TouchKind.UP, 7, chosen.lane, chosen.index), later)
            touch(TileTouch(TouchKind.DOWN, 8, chosen.lane, chosen.index), onTime)
            touch(TileTouch(TouchKind.UP, 8, chosen.lane, chosen.index), onTime)
            val age = SystemClock.uptimeMillis() - onTime
            assertTrue("Both touches reach the queue within the delivery grace: $age ms", age < 100L)
            assertNull("Queued touches wait for the audio clock", game.headJudgementAt(chosen.index))
        }
        awaitUi(ui, "the queued touches judged", 5_000) {
            activityField<Map<*, *>>(it, "pendingLaneInputs").isEmpty() && activityField<HoldGame>(it, "game").headJudgementAt(chosen.index) != null
        }
        ui.onActivity { activity ->
            val game = activityField<HoldGame>(activity, "game")
            assertEquals("The touch on time takes the note although it arrived second", Judgement.PERFECT_PLUS, game.headJudgementAt(chosen.index))
            assertEquals("The later touch on the judged tile counts as a tap outside a note", chosen.strays + 1, game.strayTapCount)
        }
    }

    /** A tap queued just before the start, kept until the queue commits it. */
    private class PreRoll(val lane: Int, val previousStrays: Int, val calibration: Double, val before: String, val earlyNotes: String)

    private fun counts(session: HoldGame) = "judged=${session.judgedEndpoints},pp=${session.perfectPlusCount},p=${session.perfectCount}," +
        "great=${session.greatCount},miss=${session.missCount},stray=${session.strayTapCount},score=${session.score}"

    private fun judgeOffset() = GameActivity::class.java.getDeclaredField("judgeSeconds").apply { isAccessible = true }

    private fun sendQueuedPreRoll(activity: GameActivity, nonce: UUID): PreRoll {
        assertTrue("The field takes the pre-roll touch", activity.findViewById<GameView>(R.id.game_field).acceptsInput)
        val field = activity.findViewById<GameView>(R.id.game_field)
        val chart = activityField<Chart>(activity, "chart")
        val session = activityField<HoldGame>(activity, "game")
        val previousStrays = session.strayTapCount
        // Task 8.11: touches are judged with the output's audio offset plus the input offset, held in judgeSeconds.
        val calibration = activityField<Double>(activity, "judgeSeconds")
        val earlyNotes = chart.notes.take(8).joinToString { "${it.timeSeconds}@${it.lane}" }
        val lane = (0..2).firstOrNull { candidate ->
            chart.notes.none { it.lane == candidate && it.timeSeconds in 0.0..0.4 }
        }
        assertNotNull("Preroll routing needs a free lane in [0,0.4s]; nonce=$nonce first=[$earlyNotes]", lane)
        val selectedLane = requireNotNull(lane)
        assertTrue("Selected lane is explicitly empty before the first possible hit window",
            chart.notes.none { it.lane == selectedLane && it.timeSeconds in 0.0..0.4 })
        val before = counts(session)
        // Select a genuinely empty chart lane: a nominally quiet source intro is not
        // an invariant of the onset detector. The tap about 30 ms before the start maps to about +0.05 s (a stray counts
        // only from 0, and a real delivery varies by a few ms), still inside the lane's empty first 0.4 s.
        judgeOffset().setDouble(activity, -0.08)
        try {
            dispatchLaneTap(activity, field, selectedLane, SystemClock.uptimeMillis())
        } catch (failure: Throwable) {
            judgeOffset().setDouble(activity, calibration)
            throw failure
        }
        return PreRoll(selectedLane, previousStrays, calibration, before, earlyNotes)
    }

    private fun finishQueuedPreRoll(activity: GameActivity, preRoll: PreRoll, nonce: UUID) {
        val field = activity.findViewById<GameView>(R.id.game_field)
        val session = activityField<HoldGame>(activity, "game")
        val location = IntArray(2).also { field.getLocationInWindow(it) }
        try {
            assertEquals("Queued pre-roll survives the transition into PLAYING; lane=${preRoll.lane} before=[${preRoll.before}] after=[${counts(session)}]",
                preRoll.previousStrays + 1, session.strayTapCount)
        } finally {
            judgeOffset().setDouble(activity, preRoll.calibration)
            instrumentation.sendStatus(2, Bundle().apply {
                putString("stream", "\nPreroll routing: nonce=$nonce noiseSeed=${nonce.mostSignificantBits xor nonce.leastSignificantBits} " +
                    "lane=${preRoll.lane} mappedTime=~0.05 first=[${preRoll.earlyNotes}] before=[${preRoll.before}] after=[${counts(session)}] " +
                    "mode=${activityField<Any>(activity, "mode")} countdownFromStart=${activityField<Boolean>(activity, "countdownFromStart")} " +
                    "acceptsInput=${field.acceptsInput} geometry=${field.width}x${field.height}@${location[0]},${location[1]}\n")
            })
        }
    }

    private fun dispatchLaneTap(activity: GameActivity, field: GameView, lane: Int, eventTime: Long) {
        val location = IntArray(2)
        field.getLocationInWindow(location)
        val x = location[0] + field.width * (lane + 0.5f) / 3f
        val y = location[1] + field.height * 0.8f
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(eventTime, eventTime, action, x, y, 0)
            try { assertTrue(activity.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
    }

    /** The uptime of an audio time by the transport's latest AudioTrack timestamp (not a playback-head estimate). */
    private fun uptimeAtAudio(ui: GameTestUi, seconds: Double): Long {
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        do {
            val value = ui.onActivity { activity ->
                val transport = field<GuardedPcmAudioTrackPlayer?>(activityField<GameAudioPlayer>(activity, "player"), "transport")
                val uptime = SystemClock.uptimeMillis()
                val nanos = System.nanoTime()
                val timeline = transport?.currentTimeline()
                if (timeline == null || timeline.authority != GuardedPcmAudioTrackPlayer.ClockKind.AUDIO_TIMESTAMP) Double.NaN else {
                    val sourceFrame = timeline.sourceBaseFrame + (timeline.correlationFrame - timeline.firstSourceNativeFrame)
                    uptime + (timeline.correlationNanos - nanos) / 1_000_000.0 + (seconds - sourceFrame.toDouble() / timeline.sampleRate) * 1000.0
                }
            }
            if (!value.isNaN()) return value.roundToLong()
            SystemClock.sleep(5)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("No AudioTrack timestamp for the retry")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T

    @Suppress("UNCHECKED_CAST")
    private fun <T> activityField(activity: GameActivity, name: String): T =
        GameActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun verifyRealPointerRouting(activity: GameActivity, field: GameView) {
        assertTrue("Pointer routing is tested during real playback, not countdown", activity.playbackActive)
        val received = mutableListOf<Int>()
        val original = field.onTouchTile
        field.onTouchTile = { touch, eventTime -> if (touch.kind == TouchKind.DOWN) received += touch.lane; original?.invoke(touch, eventTime) }
        try {
            val location = IntArray(2)
            field.getLocationInWindow(location)
            val x0 = location[0] + field.width / 6f
            val x2 = location[0] + field.width * 5 / 6f
            val top = location[1] + field.height * 0.2f
            val bottom = location[1] + field.height * 0.80f
            val properties = Array(2) { index -> MotionEvent.PointerProperties().apply { id = index; toolType = MotionEvent.TOOL_TYPE_FINGER } }
            val coordinates = Array(2) { MotionEvent.PointerCoords().apply { pressure = 1f; size = 0.02f } }
            var downTime = SystemClock.uptimeMillis()
            fun dispatch(action: Int, count: Int, y: Float) {
                coordinates[0].x = x0; coordinates[0].y = y
                coordinates[1].x = x2; coordinates[1].y = y
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, count,
                    properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try { assertTrue("Activity accepts touch sequence", activity.dispatchTouchEvent(event)) }
                finally { event.recycle() }
            }
            dispatch(MotionEvent.ACTION_DOWN, 1, top)
            dispatch(MotionEvent.ACTION_UP, 1, top)
            assertEquals("The scrolling-note area accepts direct tile input", listOf(0), received)
            received.clear()
            downTime = SystemClock.uptimeMillis()
            dispatch(MotionEvent.ACTION_DOWN, 1, bottom)
            dispatch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, bottom)
            dispatch(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, bottom)
            dispatch(MotionEvent.ACTION_UP, 1, bottom)
            assertEquals("Both fingers reach separate lanes exactly once", listOf(0, 2), received)
        } finally { field.onTouchTile = original }
    }

    private fun restartThroughUi(ui: GameTestUi) = ui.onActivity { activity ->
        val mode = activityField<Any>(activity, "mode").toString()
        val restart = when (mode) {
            "RESULTS" -> activity.findViewById<Button>(R.id.result_retry)
            "PAUSED" -> activity.findViewById<Button>(R.id.game_restart)
            "COUNTDOWN", "PLAYING" -> {
                val pause = activity.findViewById<Button>(R.id.game_pause)
                assertTrue("A visible enabled pause control starts the measured retry", pause.isShown && pause.isEnabled)
                assertTrue(pause.performClick())
                activity.findViewById<Button>(R.id.game_restart)
            }
            else -> error("Cannot retry from $mode")
        }
        val button = requireNotNull(restart) { "The real retry control is absent" }
        assertTrue("The real retry control is visible and enabled", button.isShown && button.isEnabled)
        assertTrue(button.performClick())
        Unit
    }

    private fun awaitPlayback(ui: GameTestUi, description: String) {
        // acceptsInput also covers the final countdown segment for negative calibration.
        awaitUi(ui, description) {
            it.playbackActive && it.findViewById<GameView>(R.id.game_field).acceptsInput
        }
    }

    private fun awaitUi(ui: GameTestUi, description: String, timeoutMs: Long = 45_000,
                        predicate: (GameActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            val done = ui.onActivity { activity ->
                val strings = mutableListOf<String>()
                collectText(activity.window.decorView, strings)
                check("Skladbu nelze spustit" !in strings) { "Game failed while awaiting $description: ${strings.joinToString(" | ")}" }
                predicate(activity)
            }
            if (done) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        val state = runCatching { ui.onActivity(::describe) }.getOrElse { "unavailable: ${it.message}" }
        fail("Game UI did not reach $description within ${timeoutMs / 1000}s ($state)")
    }

    /** What the game shows and holds, so a failure under load says where it stood (an interruption code, a countdown). */
    private fun describe(activity: GameActivity): String {
        val strings = mutableListOf<String>()
        collectText(activity.window.decorView, strings)
        val audio = activityField<GameAudioPlayer?>(activity, "player")
        return "mode=${activityField<Any>(activity, "mode")} player=${audio?.state} break=${audio?.attemptBreak} " +
            "texts=${strings.take(12).joinToString(" | ")}"
    }

    private fun collectText(view: View, strings: MutableList<String>) {
        if (view is TextView && view.isShown) strings += view.text.toString()
        if (view is ViewGroup) repeat(view.childCount) { collectText(view.getChildAt(it), strings) }
    }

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
            // Unique quiet PCM prevents deduplication into any pre-existing library entry.
            val value = pulse + noise.nextDouble(-0.0005, 0.0005)
            bytes.putShort((value * 32767).toInt().toShort())
        }
        file.writeBytes(bytes.array())
    }
}
