package cz.garon.pulselane

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.Judgement
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Source-only flow candidate: actual completed scoring/records, never synthetic clocks. */
@RunWith(AndroidJUnit4::class)
class GamePcmEndFlowInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val main = Handler(Looper.getMainLooper())
    private val songId = UUID.randomUUID().toString()
    private val activities = linkedSetOf<GameActivity>() // Main thread only.
    private val workers = linkedSetOf<ExecutorService>()
    private val audioThreads = linkedSetOf<Thread>()
    private val audioPlayers = linkedSetOf<GameAudioPlayer>() // Main-owned snapshots for joined PCM cleanup.
    private val cacheDirectories = linkedSetOf<File>()
    private var scenario: ActivityScenario<GameActivity>? = null
    private var fixture: File? = null
    private val recordFiles = mutableListOf<File>()
    private lateinit var chart: Chart
    private lateinit var ui: GameTestUi
    private lateinit var report: JSONObject
    private lateinit var evidence: File
    private var deadline = Long.MAX_VALUE
    private class Inconclusive(message: String) : RuntimeException(message)
    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(a: Activity, state: Bundle?) { rememberIfOwned(a) }
        override fun onActivityStarted(a: Activity) { rememberIfOwned(a) }
        override fun onActivityResumed(a: Activity) { rememberIfOwned(a) }
        override fun onActivityPaused(a: Activity) { rememberIfOwned(a) }
        override fun onActivityStopped(a: Activity) { rememberIfOwned(a) }
        override fun onActivityDestroyed(a: Activity) { rememberIfOwned(a) }
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
    }


    private data class Attempt(val audio: GameAudioPlayer, val backend: GuardedPcmAudioTrackPlayer,
        val pcm: PlayablePcmAudioFile, val source: PcmPlaybackSource, val game: HoldGame)

    @Test fun normalTailCurrentTapSavesThenRetryReusesPreparedPcm() = runCase("normal_end_save_retry") { attempt ->
        tapKnownNote(attempt, 0, "first_tap")
        tapKnownNote(attempt, 1, "native_tail_last_tap")
        val anchor = awaitNativeEof(attempt)
        awaitNano(anchor.estimatedEndNanos + 460_000_000L, 2_000)
        val terminalTouch = onGame { activity ->
            requireScenario(mode(activity) == "PLAYING" && activity.hasWindowFocus(), "Results already replaced the native tail")
            val view = activity.findViewById<GameView>(R.id.game_field)
            requireScenario(view.acceptsInput && fullyVisible(view), "Native end touch is not admitted by the last rendered field")
            val entered = System.nanoTime()
            requireScenario(entered in (anchor.estimatedEndNanos + 460_000_000L)..(anchor.estimatedEndNanos + 485_000_000L),
                "Missed the registered end-boundary main gate")
            val before = attempt.game.snapshot()
            val previousIds = field<Map<Long, *>>(activity, "pendingLaneInputs").keys.toSet()
            requireScenario(previousIds.isEmpty(), "Earlier actual hits were not drained before terminal gate")
            // Deliberate60ms frame-delivery gap only. Source clock, player state and event timestamps are untouched.
            val dispatchAt = anchor.estimatedEndNanos + 520_000_000L
            while (System.nanoTime() < dispatchAt) {
                check(System.nanoTime() - entered < 100_000_000L) { "Terminal gate exceeded100ms" }
                SystemClock.sleep(1)
            }
            requireScenario(System.nanoTime() - entered <= 100_000_000L, "Terminal gate exceeded100ms")
            val value = dispatchLane(activity, 1).put("gate_entered_nanos", entered)
                .put("native_end_nanos", anchor.estimatedEndNanos).put("snapshot_before", resultJson(before))
            val admitted = field<Map<Long, *>>(activity, "pendingLaneInputs").keys - previousIds
            requireScenario(admitted.size == 2, "Current post-end DOWN and UP did not both reach typed backend admission")
            value.put("admitted_input_ids", JSONArray(admitted.sorted())).put("game_unchanged_during_dispatch", attempt.game.snapshot() == before)
        }
        report.put("after_end_current_touch", terminalTouch)
        requireScenario(terminalTouch.getLong("system_nanos") > anchor.estimatedEndNanos + 500_000_000L,
            "The actual MotionEvent was not after the native accepted tail")
        val saved = awaitResultsAndRecord(attempt)
        check(resultJson(attempt.game.snapshot()).toString() == JSONObject(terminalTouch.getJSONObject("snapshot_before").toString())
            .put("completed", true).toString()) { "Post-end tap changed the played result" }
        report.put("saved_before_retry_sha256", sha(saved))
        onGame { activity ->
            val retry = activity.findViewById<View>(R.id.result_retry)
            requireScenario(clickIfReady(activity, retry), "Actual result retry control unavailable")
        }
        awaitGame("fresh retry countdown") { mode(it) == "COUNTDOWN" && field<Long>(it, "countdownEnd") > SystemClock.uptimeMillis() + 1_000 }
        val retry = onGame { activity ->
            val next = readAttempt(activity)
            check(next.pcm === attempt.pcm && next.pcm.directory == attempt.pcm.directory)
            check(next.pcm.pcmSha256 == attempt.pcm.pcmSha256 && next.source !== attempt.source)
            check(next.audio !== attempt.audio && next.backend !== attempt.backend && next.game !== attempt.game)
            check(next.game.score == 0 && next.game.judgedEndpoints == 0 && next.game.strayTapCount == 0)
            check(ScoreStore.identity(chart) == recordFiles.single { it.name == ScoreStore.identity(chart) + ".json" }.name.removeSuffix(".json"))
            report.put("retry", identities(next).put("same_prepared_pcm", true).put("new_source_view", true).put("new_session_facade_backend", true)
                .put("zero_score_before_notes", true))
            next
        }
        tapKnownNote(retry, 0, "retry_actual_tap")
        onGame { activity -> requireScenario(clickIfReady(activity, activity.findViewById(R.id.game_pause)), "Retry pause control unavailable") }
        awaitGame("unfinished retry paused") { mode(it) == "PAUSED" }
        check(recordFile().readBytes().contentEquals(saved)) { "Unfinished retry changed the saved record" }
        report.put("retry_record_bytes_unchanged", true)
    }

    @Test fun calibratedLastNoteAfterReplayPublishesCompletedRecord() = runCase("replay_end_save") { attempt ->
        tapKnownNote(attempt, 0, "first_tap")
        val nativeEnd = awaitNativeEof(attempt)
        awaitNano(nativeEnd.estimatedEndNanos + 90_000_000L, 2_000)
        val pause = onGame { activity ->
            requireScenario(mode(activity) == "PLAYING" && activity.hasWindowFocus(), "Native postroll was not playable")
            check(attempt.game.headJudgementAt(1) == null)
            val now = System.nanoTime()
            requireScenario(now in (nativeEnd.estimatedEndNanos + 75_000_000L)..(nativeEnd.estimatedEndNanos + 150_000_000L),
                "Missed registered native EOF pause window")
            val before = field<Double>(attempt.game, "watermark")
            val button = activity.findViewById<View>(R.id.game_pause)
            requireScenario(button.isEnabled && fullyVisible(button), "Postroll pause control unavailable")
            actualClick(activity, button).put("watermark_before", before).put("native_end_nanos", nativeEnd.estimatedEndNanos)
        }
        report.put("silent_pause_tap", pause)
        var observedPause: JSONObject? = null
        awaitGame("actual PAUSED callback before ACK") { activity ->
            if (mode(activity) != "PAUSED") false else {
                val value = JSONObject().put("observed_uptime_ms", SystemClock.uptimeMillis())
                    .put("observed_nanos", System.nanoTime()).put("paused_at_uptime_ms", field<Long>(activity, "pausedAt"))
                    .put("watermark_seconds", field<Double>(attempt.game, "watermark"))
                    .put("last_note_judgement", attempt.game.headJudgementAt(1)?.name ?: "PENDING")
                    .put("score", attempt.game.score).put("strays", attempt.game.strayTapCount)
                    .put("pause_request_id", field<Long>(activity, "pauseRequestId"))
                    .put("ack_already_published", attempt.audio.pauseAcknowledgement != null)
                    .put("facade_state", attempt.audio.state.name).put("attempt_invalid", attempt.audio.attemptInvalid)
                val delay = value.getLong("paused_at_uptime_ms") - pause.getLong("event_uptime_ms")
                value.put("ui_callback_delay_ms", delay)
                    .put("scope", "First observed PAUSED callback; pre-click watermark is diagnostic only, not the freeze boundary")
                report.put("ui_pause_observed", value); observedPause = value
                true
            }
        }
        val paused = requireNotNull(observedPause)
        requireScenario(paused.getLong("ui_callback_delay_ms") in 0L..100L, "Actual UI pause callback exceeded100ms")
        requireScenario(paused.getLong("pause_request_id") != 0L && !paused.getBoolean("ack_already_published"),
            "Initial PAUSED observation did not precede the pause ACK")
        check(!paused.getBoolean("attempt_invalid"))
        check(paused.getString("last_note_judgement") == "PENDING") { "Last note was not pending at the actual pause callback" }
        awaitGame("silent pause ACK") { mode(it) == "PAUSED" && field<Long>(it, "pauseRequestId") == 0L && attempt.audio.pauseAcknowledgement != null }
        val frozen = onGame { activity ->
            check(readAttempt(activity) == attempt)
            val ack = requireNotNull(attempt.audio.pauseAcknowledgement)
            val silent = requireNotNull(attempt.backend.silentPostroll)
            val afterAck = JSONObject().put("request_id", ack.requestId).put("source_seconds", ack.actualSeconds)
                .put("requested_seconds", ack.requestedSeconds).put("epoch", silent.epoch).put("silent_status", silent.status.name)
                .put("watermark_seconds", field<Double>(attempt.game, "watermark"))
                .put("last_note_judgement", attempt.game.headJudgementAt(1)?.name ?: "PENDING")
                .put("score", attempt.game.score).put("strays", attempt.game.strayTapCount)
                .put("paused_at_uptime_ms", field<Long>(activity, "pausedAt"))
                .put("backend_cutoff_uptime_ms", attempt.backend.silentPauseAcknowledgement?.cutoffUptimeMillis ?: JSONObject.NULL)
                .put("native_completion_retained", attempt.backend.originalCompletionEvidence === nativeEnd)
            report.put("silent_pause_ack", afterAck) // Preserve both actual values before any assertion.
            check(silent.status == GuardedPcmAudioTrackPlayer.SilentStatus.PAUSED)
            check(attempt.backend.originalCompletionEvidence === nativeEnd)
            check(afterAck.getString("last_note_judgement") == "PENDING") { "Last note changed before the pause ACK" }
            check(afterAck.getDouble("watermark_seconds") == paused.getDouble("watermark_seconds")) { "Watermark advanced after observed PAUSED and before ACK" }
            check(afterAck.getInt("score") == paused.getInt("score") && afterAck.getInt("strays") == paused.getInt("strays"))
            check(afterAck.getLong("paused_at_uptime_ms") == paused.getLong("paused_at_uptime_ms"))
            requireScenario(ack.actualSeconds in 4.075..4.150, "ACK did not preserve the actual pre-last-note source cutoff")
            val resume = activity.findViewById<View>(R.id.game_resume)
            requireScenario(resume.isEnabled && fullyVisible(resume), "Silent resume control unavailable")
            report.put("silent_resume_tap", actualClick(activity, resume))
            silent
        }
        // The final head's early window began before pause. Current UX explicitly
        // rewinds its source, rather than continuing the old silent-tail descriptor.
        awaitGame("visible reverse motion") { mode(it) == "REWINDING" }
        onGame { activity ->
            check(attempt.game.isFrozen && !activity.findViewById<GameView>(R.id.game_field).acceptsInput)
            check(attempt.game.headJudgementAt(1) == null)
            check(attempt.game.score == paused.getInt("score") && attempt.game.strayTapCount == paused.getInt("strays"))
        }
        awaitGame("new native replay segment") { activity ->
            mode(activity) == "COUNTDOWN" && attempt.audio.state == GameAudioPlayer.State.PLAYING &&
                attempt.backend.silentPostroll == null && attempt.backend.snapshot.epoch > frozen.epoch &&
                attempt.audio.positionSeconds() < 3.5
        }
        val replay = onGame { activity ->
            check(readAttempt(activity) == attempt)
            check(attempt.backend.originalCompletionEvidence == null && attempt.audio.completionUptimeMillis == 0L)
            check(attempt.game.isFrozen && !activity.findViewById<GameView>(R.id.game_field).acceptsInput)
            check(field<Double>(attempt.game, "watermark") == paused.getDouble("watermark_seconds"))
            check(attempt.game.headJudgementAt(1) == null && attempt.game.judgedEndpoints == 1)
            check(attempt.game.score == paused.getInt("score") && attempt.game.strayTapCount == paused.getInt("strays"))
            val timeline = requireNotNull(attempt.audio.timeline)
            check(timeline.epoch > frozen.epoch && timeline.sourceBaseSeconds < 3.5)
            JSONObject().put("epoch", timeline.epoch).put("source_base_seconds", timeline.sourceBaseSeconds)
                .put("original_epoch", nativeEnd.epoch).put("original_completion_replaced", true)
                .put("already_scored_head_preserved", true).put("pending_head_frozen", true)
        }
        report.put("native_replay", replay)
        val replayEnd = awaitNativeEof(attempt)
        check(replayEnd.epoch == replay.getLong("epoch") && replayEnd !== nativeEnd)
        check(replayEnd.estimatedEndNanos > nativeEnd.estimatedEndNanos)
        report.put("replayed_native_end", JSONObject().put("epoch", replayEnd.epoch)
            .put("estimated_end_nanos", replayEnd.estimatedEndNanos)
            .put("original_end_nanos", nativeEnd.estimatedEndNanos))
        tapKnownNote(attempt, 1, "replayed_last_tap")
        val actual = report.getJSONObject("replayed_last_tap")
        val independentlyMapped = chart.durationSeconds + (actual.getLong("system_nanos") - replayEnd.estimatedEndNanos) / 1_000_000_000.0
        check(abs(independentlyMapped - (3.95 + .25)) <= .080)
        actual.put("new_completion_source_seconds", independentlyMapped)
        awaitResultsAndRecord(attempt)
        check(attempt.backend.originalCompletionEvidence === replayEnd && !attempt.audio.attemptInvalid)
        report.put("calibrated_replay_successful_completion_and_record", true)
    }

    private fun runCase(name: String, exercise: (Attempt) -> Unit) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicitly owned silent AVD only", args.getString("silentAudioTests") == "true" && args.getString("gamePcmEndFlowQa") == "true")
        check(Build.VERSION.SDK_INT == 35)
        val owner = requireNotNull(args.getString("gamePcmEndFlowOwnerToken")); require(owner.matches(Regex("[a-f0-9]{32}")))
        evidence = File(context.cacheDir, "game-pcm-end-evidence-" + UUID.randomUUID()).apply { check(mkdir()) }
        report = JSONObject().put("schema_version", 1).put("owner_token", owner).put("case", name).put("status", "running")
            .put("fixture_song_id", songId).put("cleanup", JSONObject()).put("current_touch_window_ms", 80)
            .put("scope", "Actual completed game/save/retry and calibrated explicit replay after EOF; manual map; no physical speaker latency claim")
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val hadCalibration = prefs.contains("calibration_ms"); val oldCalibration = prefs.getInt("calibration_ms", 0)
        var touched = false; var registered = false; var fatal: Throwable? = null
        val app = context.applicationContext as Application
        try {
            prepareFixture(); touched = true; setPositiveCalibration()
            mainCall { app.registerActivityLifecycleCallbacks(lifecycle); registered = true }
            scenario = ActivityScenario.launch(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, songId).putExtra(GameActivity.EXTRA_MAP_SET_ID, "original")
                .putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.NORMAL.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            deadline = SystemClock.elapsedRealtime() + 45_000
            awaitGame("initial controls") { mode(it) in setOf("COUNTDOWN", "PLAYING", "PAUSED", "RESULTS") }
            restartThroughUi()
            awaitGame("fresh countdown") { mode(it) == "COUNTDOWN" && field<Long>(it, "countdownEnd") > SystemClock.uptimeMillis() + 1_000 }
            val value = onGame { activity ->
                check(field<Double>(activity, "calibrationSeconds") == .250 && field<Chart>(activity, "chart") == chart)
                readAttempt(activity)
            }
            report.put("initial_attempt", identities(value))
            exercise(value)
            report.put("status", "passed")
        } catch (error: Throwable) {
            fatal = error; report.put("status", if (error is Inconclusive) "inconclusive" else "failed")
                .put("error", error.toString())
        } finally {
            deadline = Long.MAX_VALUE
            try { report.put("before_cleanup", onGame(::finalDiagnostic)) }
            catch (error: Throwable) { report.put("final_snapshot_error", error.toString()) }
            fun clean(name: String, block: () -> Unit) {
                try { block(); report.getJSONObject("cleanup").put(name, true) }
                catch (error: Throwable) { report.getJSONObject("cleanup").put(name, false).put(name + "_error", error.toString())
                    report.put("status", "failed"); if (fatal == null) fatal = error }
            }
            clean("activities_audio_workers_closed") { closeOwnedActivities() }
            clean("lifecycle_removed") { mainCall { if (registered) app.unregisterActivityLifecycleCallbacks(lifecycle) } }
            clean("calibration_restored") { if (touched) {
                val editor = prefs.edit(); if (hadCalibration) editor.putInt("calibration_ms", oldCalibration) else editor.remove("calibration_ms")
                check(editor.commit()); check(prefs.contains("calibration_ms") == hadCalibration && prefs.getInt("calibration_ms", 0) == oldCalibration)
            } }
            if (report.getJSONObject("cleanup").optBoolean("activities_audio_workers_closed")) {
                clean("owned_records_removed") { recordFiles.forEach { AtomicFile(it).delete(); check(recordPaths(it).none(File::exists)) } }
                clean("owned_fixture_removed") { fixture?.let { check(it.canonicalFile == File(context.filesDir.canonicalFile, "songs/$songId")); check(it.deleteRecursively() && !it.exists()) } }
            }
            File(evidence, "report.json").writeText(report.toString(2))
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nGame PCM end observation: $report\n") })
        }
        if (report.getString("status") != "passed") throw AssertionError(report.getString("status").uppercase() + ": " + evidence.absolutePath, fatal)
    }

    /** Read-only final evidence; one immutable backend snapshot and individual intent observations. */
    private fun finalDiagnostic(activity: GameActivity): JSONObject {
        val value = JSONObject().put("mode", mode(activity)).put("focus", activity.hasWindowFocus())
            .put("foreground", field<Boolean>(activity, "foreground")).put("window_focused", field<Boolean>(activity, "windowFocused"))
            .put("awaiting_play", field<Boolean>(activity, "awaitingPlay")).put("countdown_end", field<Long>(activity, "countdownEnd"))
            .put("scope", "Published data only; no native/clock getter or fence. Cross-worker fields are individual nontransactional observations.")
        val audio = field<GameAudioPlayer?>(activity, "player") ?: return value.put("facade", JSONObject.NULL)
        value.put("facade_state", audio.state.name).put("attempt_invalid", audio.attemptInvalid)
            .put("facade_timeline", audio.timeline?.toString() ?: JSONObject.NULL)
            .put("facade_play_intent", field<AtomicReference<*>>(audio, "playIntent").get()?.toString() ?: JSONObject.NULL)
            .put("facade_focus_held", field<Boolean>(audio, "focusHeld"))
        val backend = field<GuardedPcmAudioTrackPlayer?>(audio, "transport") ?: return value.put("backend", JSONObject.NULL)
        val snap = backend.snapshot
        value.put("backend", JSONObject().put("state", snap.state.name).put("epoch", snap.epoch)
            .put("health", snap.health.name).put("health_reason", snap.healthReason ?: JSONObject.NULL)
            .put("clock_kind", snap.clockKind.name).put("head_frames", snap.playbackHeadFrames)
            .put("source_frames", snap.sourceWrittenFrames).put("zero_frames", snap.zeroWrittenFrames)
            .put("source_boundary", snap.firstSourceNativeFrame ?: JSONObject.NULL)
            .put("timestamp_decision", snap.timestampDecision).put("sampled_nanos", snap.sampledNanos)
            .put("last_verified_timestamp_nanos", snap.lastVerifiedTimestampNanos).put("underruns", snap.underruns)
            .put("error", backend.error ?: JSONObject.NULL).put("interruption", backend.interruption?.toString() ?: JSONObject.NULL)
            .put("silent_timeline", snap.silentPostroll?.toString() ?: JSONObject.NULL))
        return value
    }
    private fun readAttempt(activity: GameActivity): Attempt {
        val audio = requireNotNull(field<GameAudioPlayer?>(activity, "player"))
        val pcm = requireNotNull(field<PlayablePcmAudioFile?>(activity, "preparedPcm"))
        val source = requireNotNull(field<PcmPlaybackSource?>(audio, "prepared"))
        val backend = requireNotNull(field<GuardedPcmAudioTrackPlayer?>(audio, "transport"))
        check(field<PcmPlaybackSource>(backend, "pcm") === source)
        check(source.layout == pcm.layout && source.frameCount == pcm.frameCount)
        return Attempt(audio, backend, pcm, source, requireNotNull(field(activity, "game")))
    }
    private fun identities(value: Attempt) = JSONObject().put("facade", System.identityHashCode(value.audio))
        .put("backend", System.identityHashCode(value.backend)).put("cache", System.identityHashCode(value.pcm))
        .put("source_view", System.identityHashCode(value.source))
        .put("session", System.identityHashCode(value.game)).put("cache_directory", value.pcm.directory.name).put("cache_sha256", value.pcm.pcmSha256)
    private fun tapKnownNote(value: Attempt, index: Int, label: String) {
        val note = chart.notes[index]; val target = note.timeSeconds + .250
        val until = minOf(deadline, SystemClock.elapsedRealtime() + 10_000)
        var dispatch: JSONObject? = null
        while (dispatch == null) {
            requireScenario(SystemClock.elapsedRealtime() < until, "Actual current tap did not reach its known window")
            val preview = value.audio.positionAtEventTime(SystemClock.uptimeMillis())
            if (!preview.isFinite() || preview < target) { SystemClock.sleep(2); continue }
            dispatch = onGame { activity ->
                val healthyNativeTail = value.audio.state == GameAudioPlayer.State.COMPLETED &&
                    value.backend.state == GuardedPcmAudioTrackPlayer.State.COMPLETED &&
                    value.backend.snapshot.health == GuardedPcmAudioTrackPlayer.Health.TERMINAL && value.backend.completionAnchor != null
                requireScenario(mode(activity) == "PLAYING" && activity.hasWindowFocus() &&
                    field<Boolean>(activity, "foreground") && field<Boolean>(activity, "windowFocused") &&
                    (value.audio.state == GameAudioPlayer.State.PLAYING || healthyNativeTail), "Known-note input segment is not playable")
                check(readAttempt(activity) == value && !value.audio.attemptInvalid)
                check(value.game.headJudgementAt(index) == null)
                val scoreBefore = value.game.score; val straysBefore = value.game.strayTapCount
                dispatchLane(activity, note.lane, value.audio, target).put("note_index", index)
                    .put("score_before", scoreBefore).put("strays_before", straysBefore)
                    .put("scope", "Preview schedules real current touch; does not prove physical output latency")
            }.takeUnless { it.optBoolean("waiting", false) }
        }
        val actual = requireNotNull(dispatch); report.put(label, actual)
        awaitGame("known note commit") { check(!value.audio.attemptInvalid); value.game.headJudgementAt(index) != null }
        onGame {
            check(value.game.headJudgementAt(index) != Judgement.MISS && value.game.score > actual.getInt("score_before"))
            check(value.game.strayTapCount == actual.getInt("strays_before"))
            actual.put("judgement", value.game.headJudgementAt(index)?.name).put("score_after", value.game.score)
        }
    }
    private fun dispatchLane(activity: GameActivity, lane: Int, audio: GameAudioPlayer? = null, expectedSource: Double? = null): JSONObject {
        val view = activity.findViewById<GameView>(R.id.game_field)
        requireScenario(view.acceptsInput && fullyVisible(view), "Game field is not actually touchable")
        val p = IntArray(2).also(view::getLocationInWindow)
        val hitY = field<Float>(view, "hitY")
        val hitX = GameView::class.java.getDeclaredMethod("xAt", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(view, lane + .5f, hitY) as Float
        val x = p[0] + hitX
        val y = p[1] + hitY
        val eventTime = SystemClock.uptimeMillis(); val nanos = System.nanoTime()
        val preview = if (expectedSource == null) null else requireNotNull(audio).positionAtEventTime(eventTime)
        if (expectedSource != null) {
            if (preview == null || !preview.isFinite()) return JSONObject().put("waiting", true)
            requireScenario(abs(preview - expectedSource) <= .080, "Current event missed registered80ms window")
        }
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(eventTime, eventTime, action, x, y, 0)
            try { check(activity.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        return JSONObject().put("event_uptime_ms", eventTime).put("system_nanos", nanos).put("lane", lane)
            .put("source_preview_seconds", preview ?: JSONObject.NULL)
    }
    private fun awaitNativeEof(value: Attempt): GuardedPcmAudioTrackPlayer.CompletionAnchor {
        awaitGame("proven native EOF") { check(!value.audio.attemptInvalid); value.backend.state == GuardedPcmAudioTrackPlayer.State.COMPLETED &&
            value.backend.completionAnchor != null && value.audio.state == GameAudioPlayer.State.COMPLETED }
        return requireNotNull(value.backend.completionAnchor).also {
            check(value.backend.silentPostroll == null)
            report.put("native_end", JSONObject().put("epoch", it.epoch).put("estimated_end_nanos", it.estimatedEndNanos)
                .put("correlation_frame", it.correlationFrame).put("correlation_nanos", it.correlationNanos))
        }
    }
    private fun awaitNano(target: Long, maximumMs: Long) {
        val end = minOf(deadline, SystemClock.elapsedRealtime() + maximumMs)
        while (System.nanoTime() < target) {
            requireScenario(SystemClock.elapsedRealtime() < end, "Registered native-time scheduling wait expired")
            SystemClock.sleep(1)
        }
    }
    private fun awaitResultsAndRecord(value: Attempt): ByteArray {
        awaitGame("completed results and confirmed record") { activity ->
            check(!value.audio.attemptInvalid)
            mode(activity) == "RESULTS" && activity.findViewById<TextView>(R.id.result_record)?.text?.toString() == "NOVÝ OSOBNÍ REKORD"
        }
        val result = onGame { activity ->
            check(field<Map<*, *>>(activity, "pendingLaneInputs").isEmpty())
            check(field<Set<*>>(value.audio, "inputIds").isEmpty() && field<Map<*, *>>(value.audio, "inputMappings").isEmpty())
            value.game.snapshot().also { check(it.completed && it.totalNotes == 2 && it.judgedEndpoints == 2 && it.missCount == 0 && it.strayTapCount == 0 && it.maxCombo == 2) }
        }
        val record = requireNotNull(ScoreStore(context).best(chart))
        check(record.score == result.score && record.accuracy == result.accuracyPercent && record.maxCombo == result.maxCombo && record.medal == result.medal.name)
        val raw = recordFile().readBytes(); check(!File(recordFile().path + ".new").exists() && !File(recordFile().path + ".bak").exists())
        val document = JSONObject(raw.toString(Charsets.UTF_8))
        check(document.getInt("score") == result.score && document.getDouble("accuracy") == result.accuracyPercent)
        report.put("result", resultJson(result)).put("record", document).put("record_key", ScoreStore.identity(chart))
            .put("record_sha256", sha(raw)).put("both_input_queues_empty", true)
        return raw
    }
    private fun resultJson(value: cz.garon.pulselane.core.HoldGameResult) = JSONObject().put("score", value.score).put("accuracy", value.accuracyPercent)
        .put("max_combo", value.maxCombo).put("perfect_plus", value.perfectPlusCount).put("perfect", value.perfectCount)
        .put("great", value.greatCount).put("miss", value.missCount).put("strays", value.strayTapCount).put("completed", value.completed)
    private fun recordFile() = File(context.filesDir, "records/${ScoreStore.identity(chart)}.json")
    private fun prepareFixture() {
        SongRepository(context)
        val fingerprint = sha(songId.toByteArray())
        val charts = Difficulty.entries.associateWith { level -> Chart(4.0, level, fingerprint, "game-pcm-end-fixture-v1", 0, null,
            listOf(Stage(0, 0.0, 4.0)), listOf(Note(1.0, 0, 0), Note(3.95, 2, 0))) }
        chart = charts.getValue(Difficulty.NORMAL)
        val dir = File(context.filesDir, "songs/$songId"); check(!dir.exists() && dir.mkdir()); fixture = dir
        charts.values.forEach { value -> val file = File(context.filesDir, "records/${ScoreStore.identity(value)}.json")
            check(recordPaths(file).none(File::exists)); recordFiles += file }
        val audio = File(dir, "audio.source"); writeWave(audio)
        val document = File(dir, "song.json")
        document.writeText(JSONObject().put("schemaVersion", 1).put("id", songId).put("title", "PCM end flow $songId")
            .put("createdAt", System.currentTimeMillis()).put("isDemo", false)
            .put("charts", JSONObject().apply { charts.forEach { (level, value) -> put(level.name, JSONObject(value.toCanonicalJson())) } }).toString())
        check(SongRepository(context).get(songId, "original").charts.getValue(Difficulty.NORMAL) == chart)
        ui = GameTestUi(songId)
        report.put("fixture", JSONObject().put("chart", JSONObject(chart.toCanonicalJson())).put("audio_sha256", sha(audio.readBytes()))
            .put("document_sha256", sha(document.readBytes())).put("record_keys", JSONArray(recordFiles.map { it.name.removeSuffix(".json") })))
    }
    private fun actualClick(activity: GameActivity, view: View): JSONObject {
        check(activity.hasWindowFocus() && view.isEnabled && fullyVisible(view))
        val p = IntArray(2).also(view::getLocationInWindow)
        val now = SystemClock.uptimeMillis(); val nanos = System.nanoTime()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now, action, p[0] + view.width / 2f, p[1] + view.height / 2f, 0)
            try { check(activity.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        return JSONObject().put("event_uptime_ms", now).put("system_nanos", nanos).put("view_id", view.id)
    }
    private fun requireScenario(value: Boolean, message: String) { if (!value) throw Inconclusive(message) }
    private fun setPositiveCalibration() {
        // Isolate transport calibration without opening the library and migrating the
        // manual fixture. This exercises the actual .250 Activity value, not settings UI.
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        check(prefs.edit().putInt("calibration_ms", 250).commit())
        check(prefs.getInt("calibration_ms", 0) == 250)
        report.put("calibration_setup", "isolated_positive250_preference; Activity value asserted; restored in finally")
    }

    private fun restartThroughUi() {
        awaitGame("focused pause control") { activity ->
            when (mode(activity)) {
                "PAUSED", "RESULTS" -> true
                "COUNTDOWN", "PLAYING" -> clickIfReady(activity, activity.findViewById(R.id.game_pause))
                else -> false
            }
        }
        awaitGame("focused retry control") { activity ->
            val target = when (mode(activity)) {
                "PAUSED" -> activity.findViewById<View>(R.id.game_restart)
                "RESULTS" -> activity.findViewById<View>(R.id.result_retry)
                else -> null
            }
            clickIfReady(activity, target)
        }
    }

    /** Observe and dispatch in the same main-thread turn, after the window really has focus. */
    private fun clickIfReady(activity: GameActivity, target: View?): Boolean {
        if (!activity.hasWindowFocus() || target == null || !target.isEnabled || !fullyVisible(target)) return false
        click(activity, target)
        return true
    }

    private fun closeOwnedActivities() {
        mainCall { activities.forEach { rememberIfOwned(it); if (!it.isDestroyed && !it.isFinishing) it.finish() } }
        scenario?.close(); scenario = null
        val end = SystemClock.elapsedRealtime() + 8_000
        while (!mainCall { activities.all { it.isDestroyed } }) {
            check(SystemClock.elapsedRealtime() < end) { "Owned Activity destruction timed out" }; SystemClock.sleep(10)
        }
        val owned = mainCall { workers.toList() to audioThreads.toList() }
        owned.first.distinct().forEach {
            check(it.awaitTermination((end - SystemClock.elapsedRealtime()).coerceAtLeast(1), TimeUnit.MILLISECONDS))
        }
        owned.second.forEach { it.join((end - SystemClock.elapsedRealtime()).coerceAtLeast(1)); check(!it.isAlive) }
        mainCall { activities.forEach { check(it.pcmCleanupFailure == null) { "Activity PCM cleanup failed" } } }
        for (audio in mainCall { audioPlayers.toList() })
            check(audio.awaitReleased((end - SystemClock.elapsedRealtime()).coerceAtLeast(1))) { "Native/IO facade consumers not joined" }
        for (path in mainCall { cacheDirectories.toList() }) check(!path.exists()) { "Owned prepared cache remains after join" }
    }
    private fun rememberIfOwned(a: Activity) {
        if (a !is GameActivity || a.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) != songId) return
        activities += a; workers += field<ExecutorService>(a, "worker")
        field<GameAudioPlayer?>(a, "player")?.let { audio ->
            audioPlayers += audio; audioThreads += field<Thread>(audio, "thread")
        }
        field<PlayablePcmAudioFile?>(a, "preparedPcm")?.let { cacheDirectories += it.directory }
    }
    private fun <T : Any> onGame(action: (GameActivity) -> T): T {
        // GameTestUi has a5s cap: leave that entire budget within the shared deadline.
        if (remaining() < 5_000) throw Inconclusive("Insufficient observation budget for a bounded UI operation")
        return ui.onActivity { a -> rememberIfOwned(a); try { action(a) } finally { rememberIfOwned(a) } }
    }
    private fun awaitGame(label: String, condition: (GameActivity) -> Boolean) {
        val end = minOf(deadline, SystemClock.elapsedRealtime() + 10_000)
        do { if (onGame(condition)) return; SystemClock.sleep(10) } while (SystemClock.elapsedRealtime() < end)
        throw Inconclusive("$label did not settle within10s")
    }
    private fun awaitLatch(latch: CountDownLatch, label: String, maximum: Long) {
        if (!latch.await(minOf(maximum, remaining()), TimeUnit.MILLISECONDS)) throw Inconclusive("$label timed out")
    }
    private fun remaining(): Long = if (deadline == Long.MAX_VALUE) 5_000L else
        (deadline - SystemClock.elapsedRealtime()).also { if (it <= 0) throw Inconclusive("45s shared observation deadline expired") }
    private fun <T> mainCall(timeout: Long = 5_000, action: () -> T): T {
        check(Looper.myLooper() != Looper.getMainLooper())
        val done = CountDownLatch(1); val result = AtomicReference<Result<T>>()
        val abandoned = AtomicBoolean(false)
        val command = Runnable {
            if (abandoned.get()) { done.countDown(); return@Runnable }
            try { result.set(runCatching(action)) } finally { done.countDown() }
        }
        check(main.post(command))
        if (!done.await(minOf(timeout, 5_000L, remaining()), TimeUnit.MILLISECONDS)) {
            abandoned.set(true); main.removeCallbacks(command); throw Inconclusive("Bounded main operation timed out")
        }
        return requireNotNull(result.get()).getOrThrow()
    }
    private fun fullyVisible(view: View): Boolean {
        if (!view.isShown || view.width <= 0 || view.height <= 0) return false
        val rect = Rect(); if (!view.getGlobalVisibleRect(rect)) return false
        val root = IntArray(2).also(view.rootView::getLocationOnScreen); rect.offset(root[0], root[1])
        val p = IntArray(2).also(view::getLocationOnScreen)
        return rect == Rect(p[0], p[1], p[0] + view.width, p[1] + view.height)
    }
    private fun click(activity: GameActivity, view: View) {
        check(activity.hasWindowFocus() && view.isEnabled && fullyVisible(view))
        val p = IntArray(2).also(view::getLocationInWindow)
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now, action, p[0] + view.width / 2f, p[1] + view.height / 2f, 0)
            try { check(activity.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
    }
    private fun mode(a: GameActivity) = field<Any>(a, "mode").toString()
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private fun recordPaths(file: File) = listOf(file, File(file.path + ".new"), File(file.path + ".bak"))


    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun writeWave(file: File) {
        val rate = 22050; val samples = rate * 4
        val data = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { i ->
            val t = i.toDouble() / rate
            val age = when { t >= 3.95 -> t - 3.95; t >= 1.0 -> t - 1.0; else -> 1.0 }
            val value = if (age < .08) sin(2 * PI * 160 * age) * exp(-age * 55) * .35 else 0.0
            data.putShort((value * 32767).toInt().toShort())
        }
        file.writeBytes(data.array())
    }
}
