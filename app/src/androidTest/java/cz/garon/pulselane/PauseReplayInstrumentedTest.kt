package cz.garon.pulselane

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage as ActivityStage
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.Judgement
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.Swipe
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.PI
import kotlin.math.sin

/** Real Activity, UI touches and Android PCM clock; no synthetic clock or session replacement. */
@RunWith(AndroidJUnit4::class)
class PauseReplayInstrumentedTest {
    @Test fun latePendingHeadRemainsHittableAfterRewindAcrossThePreviousNativeWatermark() {
        check(InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true") {
            "Run only on the owned headless, no-audio emulator"
        }
        withRun("late-watermark", listOf(Note(2.0, 2, 0), Note(3.0, 1, 0), Note(4.0, 0, 0))) { run ->
            var phase = 0
            var oldEpoch = -1L
            var oldWatermark = Double.NaN
            var earlierScore = 0
            var earlierGrade: Judgement? = null
            var replayEpoch = -1L
            var rejectedId = 0L
            var scoreBeforeRejected = 0
            var judgementsBeforeRejected = 0
            var rejectedMutations = 0
            run.report.put("scope", "Real WAV/AudioTrack and UI pause/rewind/taps; pending head predates a measured committed watermark; original old epoch is rejected")
            run.drive { activity, audio, game, field ->
                run.report.put("driver_phase", phase)
                val backend = value<GuardedPcmAudioTrackPlayer?>(audio, "transport") ?: return@drive
                when (phase) {
                    0 -> if (playing(activity, audio) && audio.positionSeconds() >= 2.0) {
                        tap(field, 0)
                        phase++
                    }
                    1 -> if (playing(activity, audio) && game.headJudgementAt(0) != null && audio.positionSeconds() >= 3.15) {
                        // Observation only, under the same lock that owns the native watermark.
                        // Never set the clock, watermark, session, or a judgement from this fixture.
                        val guard = value<ReentrantLock>(backend, "guard")
                        if (!guard.tryLock()) return@drive
                        val watermark = try { value<Double>(backend, "committedWatermark") } finally { guard.unlock() }
                        val source = audio.positionSeconds()
                        assertTrue("Late-pause scheduling precondition was reached before its pending window closed", source <= 3.235)
                        if (watermark <= 3.04) return@drive
                        assertNull("The expired transport horizon has not judged this still-pending head", game.headJudgementAt(1))
                        oldWatermark = watermark
                        oldEpoch = audio.inputEpoch
                        earlierGrade = game.headJudgementAt(0)
                        assertNotEquals(Judgement.MISS, earlierGrade)
                        earlierScore = game.score
                        run.report.put("pause_source_seconds", source).put("previous_native_watermark", oldWatermark)
                            .put("original_epoch", oldEpoch).put("earlier_score", earlierScore)
                            .put("pending_head_seconds", 3.0)
                        activity.findViewById<View>(R.id.game_pause).performClick()
                        phase++
                    }
                    2 -> if (readyToResume(activity)) {
                        assertNull(game.headJudgementAt(1))
                        assertEquals(earlierScore, game.score)
                        activity.findViewById<View>(R.id.game_resume).performClick()
                        phase++
                    }
                    3 -> if (playing(activity, audio) && audio.positionSeconds() >= 2.98) {
                        val source = audio.positionSeconds()
                        assertTrue("Real replay tap must precede the old committed horizon", source < oldWatermark - .015)
                        assertTrue("The restored head is hit inside its original tight timing window", source <= 3.025)
                        assertTrue(audio.inputEpoch > oldEpoch)
                        replayEpoch = audio.inputEpoch
                        assertNull(game.headJudgementAt(1))
                        assertEquals("The earlier hit cannot be scored a second time", earlierScore, game.score)
                        assertEquals(earlierGrade, game.headJudgementAt(0))
                        assertTrue(value<Double>(activity, "scoredFrom") < 2.98)
                        run.report.put("replay_epoch", replayEpoch).put("replay_tap_source_seconds", source)
                            .put("replay_tap_uptime_ms", SystemClock.uptimeMillis())
                        tap(field, 1)
                        phase++
                    }
                    4 -> if (game.headJudgementAt(1) != null && audio.positionSeconds() >= 4.0) {
                        assertTrue("The resumed old head receives a real accurate judgement",
                            game.headJudgementAt(1) in setOf(Judgement.PERFECT_PLUS, Judgement.PERFECT))
                        assertEquals(earlierGrade, game.headJudgementAt(0))
                        tap(field, 2)
                        phase++
                    }
                    5 -> if (game.headJudgementAt(2) != null) {
                        assertEquals(3, game.judgedEndpoints)
                        assertEquals(0, game.missCount)
                        assertEquals(0, game.strayTapCount)
                        assertEquals(replayEpoch, audio.inputEpoch)
                        scoreBeforeRejected = game.score
                        judgementsBeforeRejected = game.judgedEndpoints
                        // A fresh real timestamp deliberately paired with the ORIGINAL epoch.
                        // It is outside Activity's admitted lane queue and must never reach score.
                        rejectedId = audio.requestInput(SystemClock.uptimeMillis(), oldEpoch)
                        assertTrue(rejectedId > 0L)
                        phase++
                    }
                    6 -> {
                        val outcome = audio.inputOutcome(rejectedId) ?: return@drive
                        assertEquals(oldEpoch, outcome.epoch)
                        assertEquals(GuardedPcmAudioTrackPlayer.EventStatus.OUTSIDE_SEGMENT, outcome.status)
                        assertNull(outcome.sourceSeconds)
                        assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.STALE_EVENT,
                            audio.commitInput(rejectedId) { rejectedMutations++ })
                        assertEquals(0, rejectedMutations)
                        assertEquals(scoreBeforeRejected, game.score)
                        assertEquals(judgementsBeforeRejected, game.judgedEndpoints)
                        assertFalse("Rejecting the old epoch must not invalidate the current attempt", audio.attemptInvalid)
                        run.report.put("final_judgements", JSONArray((0..2).map { game.headJudgementAt(it)?.name }))
                            .put("old_epoch_status", outcome.status.name).put("old_epoch_commit", "STALE_EVENT")
                            .put("old_epoch_mutations", rejectedMutations).put("final_score", game.score)
                        // Close the owned Activity on main before ActivityScenario's idle wait.
                        // Normal onDestroy/release clears this test-only rejected probe; it
                        // intentionally prevents natural result publication until then.
                        activity.finish()
                        run.finish()
                    }
                }
                run.report.put("driver_phase", phase)
            }
        }
    }

    @Test fun lowestPendingHeadReturnsVisiblyAndCanBeHitWithoutRejudgingEarlierHeads() {
        withRun("pending", listOf(Note(2.0, 2, 0), Note(3.0, 1, 0), Note(4.0, 0, 0), Note(5.0, 2, 0))) { run ->
            var phase = 0
            var earlierGrade: Judgement? = null
            var earlierScore = 0
            var pausedSource = 0.0
            val positions = mutableListOf<Float>()
            run.drive { activity, audio, game, field ->
                when (phase) {
                    0 -> if (playing(activity, audio) && audio.positionSeconds() >= 2.0) {
                        tap(field, 0)
                        phase++
                    }
                    1 -> if (game.headJudgementAt(0) != null && audio.positionSeconds() >= 3.035) {
                        assertNull("Lowest head must still be pending at the pause request", game.headJudgementAt(1))
                        earlierGrade = game.headJudgementAt(0)
                        assertNotEquals(Judgement.MISS, earlierGrade)
                        earlierScore = game.score
                        pausedSource = audio.positionSeconds()
                        assertTrue("Pause must actually follow the lowest head", pausedSource in 3.035..3.12)
                        activity.findViewById<View>(R.id.game_pause).performClick()
                        phase++
                    }
                    2 -> if (readyToResume(activity)) {
                        assertNull(game.headJudgementAt(1))
                        positions += centerY(field, 1)
                        activity.findViewById<View>(R.id.game_resume).performClick()
                        phase++
                    }
                    3 -> {
                        if (mode(activity) == "REWINDING") {
                            positions += centerY(field, 1)
                            assertFalse(field.acceptsInput)
                            assertTrue(game.isFrozen)
                            assertEquals(earlierScore, game.score)
                            assertNull(game.headJudgementAt(1))
                            assertNotEquals(GameAudioPlayer.State.PLAYING, audio.state)
                        } else if (mode(activity) == "COUNTDOWN") {
                            assertTrue("Reverse motion needs multiple observed frames", positions.distinct().size >= 4)
                            assertTrue("Lowest tile must visibly travel upward", positions.last() < positions.first() - field.height * .15f)
                            assertTrue("Rewind must be monotone upward", positions.zipWithNext().all { (a, b) -> b <= a + .5f })
                            run.report.put("reverse_tile_y", JSONArray(positions))
                            phase++
                        }
                    }
                    4 -> if (playing(activity, audio) && audio.positionSeconds() >= 3.0) {
                        assertTrue("Input must reopen before the lowest head", value<Double>(activity, "scoredFrom") < 2.9)
                        assertFalse(game.isFrozen)
                        assertNull(game.headJudgementAt(1))
                        assertEquals("Already judged head is never reset", earlierGrade, game.headJudgementAt(0))
                        assertEquals("Replayed earlier note cannot earn twice", earlierScore, game.score)
                        tap(field, 1)
                        phase++
                    }
                    5 -> if (game.headJudgementAt(1) != null && audio.positionSeconds() >= 4.0) {
                        assertNotEquals("Lowest resumed tile is hittable", Judgement.MISS, game.headJudgementAt(1))
                        tap(field, 2)
                        phase++
                    }
                    6 -> if (game.headJudgementAt(2) != null && audio.positionSeconds() >= 5.0) {
                        tap(field, 3)
                        phase++
                    }
                    7 -> if (game.headJudgementAt(3) != null) {
                        assertEquals(4, game.judgedEndpoints)
                        assertEquals(0, game.missCount)
                        assertEquals(0, game.strayTapCount)
                        assertEquals(earlierGrade, game.headJudgementAt(0))
                        run.report.put("pause_source_seconds", pausedSource)
                        run.report.put("final_judgements", JSONArray((0..3).map { game.headJudgementAt(it)?.name }))
                        run.finish()
                    }
                }
            }
        }
    }

    @Test fun finalPendingHeadCanRewindOutOfThePausedSilentTail() {
        withRun("final-head", listOf(Note(2.0, 2, 0), Note(6.48, 1, 0))) { run ->
            var phase = 0
            var originalCompletion = 0L
            var oldEpoch = -1L
            run.drive { activity, audio, game, field ->
                when (phase) {
                    0 -> if (playing(activity, audio) && audio.positionSeconds() >= 2.0) {
                        tap(field, 0)
                        phase++
                    }
                    1 -> if (mode(activity) == "PLAYING" && audio.state == GameAudioPlayer.State.COMPLETED && audio.positionSeconds() >= 6.51) {
                        assertTrue("Capture a genuinely pending final head", audio.positionSeconds() < 6.59)
                        assertNull(game.headJudgementAt(1))
                        originalCompletion = audio.completionUptimeMillis
                        oldEpoch = audio.inputEpoch
                        assertTrue(originalCompletion > 0L)
                        activity.findViewById<View>(R.id.game_pause).performClick()
                        phase++
                    }
                    2 -> if (readyToResume(activity)) {
                        assertTrue("Test must exercise the native paused silent tail", audio.hasSilentPostroll)
                        assertNull(game.headJudgementAt(1))
                        activity.findViewById<View>(R.id.game_resume).performClick()
                        phase++
                    }
                    3 -> if (mode(activity) == "COUNTDOWN" && audio.state == GameAudioPlayer.State.PLAYING) {
                        assertFalse("Explicit seek replaces the terminal timeline", audio.hasSilentPostroll)
                        assertTrue(audio.inputEpoch > oldEpoch)
                        assertEquals("Old completion must not end the new run", 0L, audio.completionUptimeMillis)
                        assertEquals(0L, value<Long>(activity, "endedAt"))
                        phase++
                    }
                    4 -> if (playing(activity, audio) && audio.positionSeconds() >= 6.48) {
                        assertNull(game.headJudgementAt(1))
                        tap(field, 1)
                        phase++
                    }
                    5 -> if (game.headJudgementAt(1) != null && audio.completionUptimeMillis > originalCompletion) {
                        assertNotEquals(Judgement.MISS, game.headJudgementAt(1))
                        assertEquals(2, game.judgedEndpoints)
                        assertEquals(0, game.missCount)
                        assertEquals(0, game.strayTapCount)
                        run.report.put("original_completion_uptime_ms", originalCompletion)
                            .put("replayed_completion_uptime_ms", audio.completionUptimeMillis)
                            .put("original_epoch", oldEpoch).put("replayed_epoch", audio.inputEpoch)
                            .put("final_head", game.headJudgementAt(1)?.name)
                        run.finish()
                    }
                }
            }
        }
    }

    @Test fun unfinishedArrowReturnsToItsMovingHeadAndAcceptsANewStroke() {
        withRun("arrow", listOf(Note(2.0, 2, 0), Note(3.0, 1, 0, swipe = Swipe.UP))) { run ->
            var phase = 0
            var judgedBefore = 0
            run.drive { activity, audio, game, field ->
                when (phase) {
                    0 -> if (playing(activity, audio) && audio.positionSeconds() >= 2.0) {
                        tap(field, 0)
                        phase++
                    }
                    1 -> if (game.headJudgementAt(0) != null && audio.positionSeconds() >= 3.0) {
                        down(field, 1)
                        phase++
                    }
                    2 -> if (game.ownerPointerIdAt(1) != null && audio.positionSeconds() >= 3.04) {
                        assertNull("The initial stroke is still unfinished", game.headJudgementAt(1))
                        assertTrue(value<FloatArray>(field, "touchedY")[1].isFinite())
                        judgedBefore = game.judgedEndpoints
                        activity.findViewById<View>(R.id.game_pause).performClick()
                        phase++
                    }
                    3 -> if (readyToResume(activity)) {
                        activity.findViewById<View>(R.id.game_resume).performClick()
                        phase++
                    }
                    4 -> if (mode(activity) == "REWINDING") {
                        assertNull("Pause must not finish a pending stroke as MISS", game.headJudgementAt(1))
                        assertNull(game.ownerPointerIdAt(1))
                        assertEquals(judgedBefore, game.judgedEndpoints)
                        assertTrue("The arrow must move with its chart head again", value<FloatArray>(field, "touchedY")[1].isNaN())
                        assertEquals(0f, value<FloatArray>(field, "swipeDrag")[1], 0f)
                        assertEquals(0L, value<LongArray>(field, "swipeFade")[1])
                        phase++
                    }
                    5 -> if (playing(activity, audio) && audio.positionSeconds() >= 3.0) {
                        assertNull(game.headJudgementAt(1))
                        down(field, 1)
                        phase++
                    }
                    6 -> if (game.ownerPointerIdAt(1) != null && audio.positionSeconds() >= 3.045) {
                        val (x, y) = point(field, 1)
                        val toY = y - field.height * .10f
                        dispatch(field, MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, toY, 0))
                        upAtPoint(field, x, toY)
                        phase++
                    }
                    7 -> if (game.headJudgementAt(1) != null) {
                        assertNotEquals(Judgement.MISS, game.headJudgementAt(1))
                        assertEquals(2, game.judgedEndpoints)
                        assertEquals(0, game.missCount)
                        assertEquals(0, game.strayTapCount)
                        run.report.put("pending_arrow_visuals_reset", true)
                            .put("resumed_arrow", game.headJudgementAt(1)?.name)
                        run.finish()
                    }
                }
            }
        }
    }

    @Test fun aSecondPauseDuringReverseMotionRetainsTheHoldForAFreshRegrip() {
        withRun("hold", listOf(Note(1.5, 0, 0, 4.3), Note(3.2, 2, 0), Note(5.0, 1, 0))) { run ->
            var phase = 0
            var pausedScore = 0
            var originalHead: Judgement? = null
            var firstReverseAt = 0L
            run.drive { activity, audio, game, field ->
                when (phase) {
                    0 -> if (playing(activity, audio) && audio.positionSeconds() >= 1.5) {
                        down(field, 0)
                        phase++
                    }
                    1 -> if (game.isHoldViable(0) && audio.positionSeconds() >= 2.6) {
                        originalHead = game.headJudgementAt(0)
                        pausedScore = game.score
                        activity.findViewById<View>(R.id.game_pause).performClick()
                        phase++
                    }
                    2 -> if (readyToResume(activity)) {
                        activity.findViewById<View>(R.id.game_resume).performClick()
                        firstReverseAt = SystemClock.uptimeMillis()
                        phase++
                    }
                    3 -> if (mode(activity) == "REWINDING" && SystemClock.uptimeMillis() - firstReverseAt >= 140) {
                        assertTrue(game.requiresRegrip(0))
                        activity.findViewById<View>(R.id.game_pause).performClick()
                        phase++
                    }
                    4 -> if (readyToResume(activity)) {
                        assertEquals(pausedScore, game.score)
                        assertTrue(game.isHoldViable(0))
                        assertNull(game.tailJudgementAt(0))
                        activity.findViewById<View>(R.id.game_resume).performClick()
                        phase++
                    }
                    5 -> if (mode(activity) == "COUNTDOWN" && field.acceptsInput && game.requiresRegrip(0)) {
                        // A new physical DOWN is required; the pointer from before pause
                        // must not silently carry ownership into the resumed segment.
                        assertNull(game.ownerPointerIdAt(0))
                        downAtPoint(field, laneX(field, 0, field.height * .775f), field.height * .775f)
                        assertNotNull(game.ownerPointerIdAt(0))
                        phase++
                    }
                    6 -> if (playing(activity, audio) && audio.positionSeconds() >= 3.2) {
                        assertTrue(game.isHoldViable(0))
                        assertEquals(originalHead, game.headJudgementAt(0))
                        assertEquals(pausedScore, game.score)
                        // Keep pointer 0 on the hold while another finger hits the tap.
                        pointerTap(field, 1, 0)
                        phase++
                    }
                    7 -> if (game.tailJudgementAt(0) != null && audio.positionSeconds() >= 4.4) {
                        assertEquals(Judgement.PERFECT_PLUS, game.tailJudgementAt(0))
                        upAtPoint(field, laneX(field, 0, field.height * .775f), field.height * .775f)
                        phase++
                    }
                    8 -> if (audio.positionSeconds() >= 5.0) {
                        tap(field, 2)
                        phase++
                    }
                    9 -> if (game.headJudgementAt(2) != null) {
                        assertEquals(4, game.judgedEndpoints)
                        assertEquals(0, game.missCount)
                        assertEquals(0, game.strayTapCount)
                        assertEquals(originalHead, game.headJudgementAt(0))
                        run.report.put("held_head", originalHead?.name)
                            .put("held_tail", game.tailJudgementAt(0)?.name)
                            .put("second_pause_during_reverse", true)
                        run.finish()
                    }
                }
            }
        }
    }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private var downTime = 0L

    private inner class Run(val id: String, val report: JSONObject) {
        private val handler = Handler(Looper.getMainLooper())
        private val done = CountDownLatch(1)
        private val failure = AtomicReference<Throwable?>()
        private var activity: GameActivity? = null
        private var started = false
        private val history = linkedSetOf<String>()
        @Volatile private var lastState = "not started"
        private lateinit var driver: (GameActivity, GameAudioPlayer, HoldGame, GameView) -> Unit
        private val loop = object : Runnable {
            override fun run() {
                val a = activity ?: return
                if (done.count == 0L || a.isDestroyed) return
                try {
                    val audio = value<GameAudioPlayer?>(a, "player")
                    val game = value<HoldGame?>(a, "game")
                    history += "${mode(a)}/${audio?.state}/${audio?.positionSeconds()?.let { (it * 10).toInt() }}"
                    lastState = history.last()
                    check(audio?.attemptInvalid != true && !value<Boolean>(a, "needsFreshStart")) {
                        "The actual attempt was interrupted, not a resumable pause: ${diagnostics(a, audio)}"
                    }
                    check(mode(a) !in setOf("RESULTS", "ERROR")) { "Unexpected terminal state: $history" }
                    if (audio != null && game != null) driver(a, audio, game, a.findViewById(R.id.game_field))
                    if (done.count > 0) handler.postDelayed(this, 5)
                } catch (problem: Throwable) {
                    report.put("status", "failed").put("error", problem.toString())
                        .put("diagnostics", diagnostics(a, value<GameAudioPlayer?>(a, "player")))
                    failure.set(problem)
                    // Failure is final. Let already queued native/facade error publication
                    // finish before ActivityScenario closes and destroys its diagnostics.
                    handler.postDelayed({
                        try {
                            report.put("diagnostics_after_100ms", diagnostics(a, value<GameAudioPlayer?>(a, "player")))
                        } catch (diagnosticError: Throwable) {
                            report.put("settled_diagnostic_error", diagnosticError.toString())
                        } finally { done.countDown() }
                    }, 100)
                }
            }
        }
        val lifecycle = ActivityLifecycleCallback { a, state ->
            if (a is GameActivity && a.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) == id && state == ActivityStage.RESUMED && !started) {
                activity = a
                started = true
                handler.post(loop)
            }
        }
        fun drive(action: (GameActivity, GameAudioPlayer, HoldGame, GameView) -> Unit) { driver = action }
        fun finish() { done.countDown() }
        fun await() {
            val completed = done.await(30, TimeUnit.SECONDS)
            assertTrue("Pause replay did not complete: $lastState", completed)
            failure.get()?.let { throw it }
            report.put("status", "passed")
        }
        fun cleanup() {
            handler.removeCallbacksAndMessages(null)
            activity?.let { a ->
                assertTrue("Activity worker cleanup", value<ExecutorService>(a, "worker").awaitTermination(8, TimeUnit.SECONDS))
                assertNull(a.pcmCleanupFailure)
            }
        }
    }

    private fun withRun(name: String, notes: List<Note>, arrange: (Run) -> Unit) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val hadStrict = prefs.contains("strict_run")
        val strict = prefs.getBoolean("strict_run", true)
        val hadCalibration = prefs.contains("calibration_ms")
        val calibration = prefs.getInt("calibration_ms", 0)
        val id = UUID.randomUUID().toString()
        val directory = File(context.filesDir, "songs/$id")
        check(directory.mkdirs())
        val chart = Chart(6.5, Difficulty.NORMAL, id.replace("-", "").repeat(2), ChartGenerator.ALGORITHM_VERSION, 0,
            120.0, listOf(Stage(0, 0.0, 6.5)), notes)
        val run = Run(id, JSONObject().put("scenario", name))
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        var listening = false
        try {
            writeSong(directory, id, chart)
            assertTrue(prefs.edit().putBoolean("strict_run", true).putInt("calibration_ms", 0).commit())
            arrange(run)
            monitor.addLifecycleCallback(run.lifecycle)
            listening = true
            val intent = Intent(context, GameActivity::class.java).putExtra(GameActivity.EXTRA_SONG_ID, id)
                .putExtra(GameActivity.EXTRA_DIFFICULTY, "NORMAL").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ActivityScenario.launch<GameActivity>(intent).use { run.await() }
        } finally {
            if (listening) monitor.removeLifecycleCallback(run.lifecycle)
            try { run.cleanup() } finally {
                prefs.edit().apply {
                    if (hadStrict) putBoolean("strict_run", strict) else remove("strict_run")
                    if (hadCalibration) putInt("calibration_ms", calibration) else remove("calibration_ms")
                }.commit()
                File(context.filesDir, "pause-replay-$name-report.json").writeText(run.report.toString(2))
                directory.deleteRecursively()
                File(context.filesDir, "records/${ScoreStore.identity(chart)}.json").delete()
            }
        }
    }

    private fun writeSong(directory: File, id: String, chart: Chart) {
        val rate = 22050
        val frames = (chart.durationSeconds * rate).toInt()
        val wav = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) { wav.putShort((1800 * sin(2 * PI * 220 * it / rate)).toInt().toShort()) }
        File(directory, "audio.source").writeBytes(wav.array())
        val charts = JSONObject().apply { Difficulty.entries.forEach { put(it.name, JSONObject(chart.copy(difficulty = it).toCanonicalJson())) } }
        File(directory, "song.json").writeText(JSONObject().put("schemaVersion", 2).put("id", id)
            .put("title", "Pause replay $id").put("createdAt", 1).put("charts", charts)
            .put("playback", PlaybackIndex(OutputLayout.create(rate, 1, RawPcmEncoding.S16_LE),
                frames.toLong(), PcmPreparationMode.DIRECT_KNOWN).json()).toString())
    }

    private fun playing(activity: GameActivity, audio: GameAudioPlayer) =
        mode(activity) == "PLAYING" && audio.state == GameAudioPlayer.State.PLAYING
    private fun readyToResume(activity: GameActivity): Boolean = mode(activity) == "PAUSED" &&
        value<Long>(activity, "pauseRequestId") == 0L &&
        activity.findViewById<View>(R.id.game_resume)?.let { it.isShown && it.height > 0 && it.isEnabled } == true
    private fun diagnostics(activity: GameActivity, audio: GameAudioPlayer?): JSONObject {
        fun labels(view: View): List<String> = when (view) {
            is TextView -> listOf(view.text.toString())
            is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
            else -> emptyList()
        }
        val result = JSONObject().put("mode", mode(activity)).put("player_state", audio?.state?.name)
            .put("observed_uptime_ms", SystemClock.uptimeMillis()).put("observed_nanos", System.nanoTime())
            .put("needs_fresh_start", value<Boolean>(activity, "needsFreshStart"))
            .put("pause_request_id", value<Long>(activity, "pauseRequestId"))
            .put("panel_text", JSONArray(labels(value<View>(activity, "overlay"))))
        if (audio != null) {
            result.put("audio_attempt_invalid", audio.attemptInvalid)
                .put("attempt_break", audio.attemptBreak?.code ?: JSONObject.NULL)
                .put("facade_invalid_flag", value<AtomicBoolean>(audio, "invalidAttempt").get())
                .put("facade_pending_pause", value<AtomicReference<*>>(audio, "pendingPause").get()?.toString() ?: JSONObject.NULL)
                .put("facade_pause_mapping", value<Any?>(audio, "pauseMapping")?.toString() ?: JSONObject.NULL)
                .put("facade_pending_input_ids", JSONArray(value<Set<Long>>(audio, "inputIds").toList()))
                .put("facade_pending_backend_pause", value<Long>(audio, "pendingBackendPauseId"))
                .put("facade_pending_backend_seek", value<Long>(audio, "pendingBackendSeekId"))
        }
        val backend = audio?.let { value<GuardedPcmAudioTrackPlayer?>(it, "transport") }
        if (backend != null) {
            // snapshot can still say PLAYING while fail()/interruptLocked() is already
            // disposing native state. The direct volatile values are essential evidence.
            val interruption = backend.interruption
            result.put("native_live", JSONObject().put("state", backend.state.name)
                .put("attempt_invalid", backend.attemptInvalid)
                .put("error", backend.error ?: JSONObject.NULL)
                .put("interruption", interruption?.let {
                    JSONObject().put("epoch", it.epoch).put("reason", it.reason).put("observed_nanos", it.observedNanos)
                        .put("pending_ids", JSONArray(it.pendingIds)).put("consumed_head", it.consumedHead)
                        .put("underruns", it.underruns).put("requires_restart", it.requiresRestart)
                } ?: JSONObject.NULL))
            val guard = value<ReentrantLock>(backend, "guard")
            if (guard.tryLock()) {
                try {
                    val watermark = value<Double>(backend, "committedWatermark")
                    result.put("native_guarded", JSONObject()
                        .put("committed_watermark", if (watermark.isFinite()) watermark else watermark.toString())
                        .put("health", value<Any>(backend, "health").toString())
                        .put("health_reason", value<String?>(backend, "healthReason") ?: JSONObject.NULL)
                        .put("input_ids", JSONArray(value<Map<Long, *>>(backend, "inputs").keys.toList())))
                } finally { guard.unlock() }
            } else result.put("native_guard_busy", true)
        }
        val snapshot = backend?.snapshot
        if (snapshot != null) result.put("native", JSONObject()
            .put("state", snapshot.state.name).put("epoch", snapshot.epoch)
            .put("health", snapshot.health.name).put("health_reason", snapshot.healthReason)
            .put("interruption", snapshot.interruption?.reason ?: JSONObject.NULL)
            .put("underruns", snapshot.underruns).put("last_head_gap_ns", snapshot.lastHeadGapNanos)
            .put("last_revalidation", snapshot.lastRevalidationReason)
            .put("timestamp_decision", snapshot.timestampDecision))
        return result
    }
    private fun mode(activity: GameActivity) = value<Any>(activity, "mode").toString()
    @Suppress("UNCHECKED_CAST")
    private fun <T> value(owner: Any, name: String): T = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private fun centerY(view: GameView, index: Int): Float = GameView::class.java.getDeclaredMethod("centerY", Int::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(view, index) as Float
    private fun laneX(view: GameView, lane: Int, y: Float): Float = GameView::class.java
        .getDeclaredMethod("xAt", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(view, lane + .5f, y) as Float
    private fun point(view: GameView, index: Int): Pair<Float, Float> {
        val y = centerY(view, index)
        return laneX(view, value<Chart>(view, "chart").notes[index].lane, y) to y
    }
    private fun down(view: GameView, index: Int) { val (x, y) = point(view, index); downAtPoint(view, x, y) }
    private fun tap(view: GameView, index: Int) {
        val (x, y) = point(view, index)
        downAtPoint(view, x, y)
        upAtPoint(view, x, y)
    }
    private fun downAtPoint(view: GameView, x: Float, y: Float) {
        downTime = SystemClock.uptimeMillis()
        dispatch(view, MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0))
    }
    private fun upAtPoint(view: GameView, x: Float, y: Float) =
        dispatch(view, MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0))
    private fun pointerTap(view: GameView, target: Int, heldLane: Int) {
        val (x, y) = point(view, target)
        val heldY = view.height * .775f
        val properties = Array(2) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coordinates = arrayOf(MotionEvent.PointerCoords().apply { this.x = laneX(view, heldLane, heldY); this.y = heldY; pressure = 1f; size = 1f },
            MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
        for (action in listOf(MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP)) {
            dispatch(view, MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                2, properties, coordinates, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0))
        }
    }
    private fun dispatch(view: GameView, event: MotionEvent) {
        try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
    }
}
