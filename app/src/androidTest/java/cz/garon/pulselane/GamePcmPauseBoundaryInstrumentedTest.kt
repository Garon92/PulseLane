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
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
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

/** Reproduces a native queue gap, then requires the pending note to survive a real resume. */
@RunWith(AndroidJUnit4::class)
class GamePcmPauseBoundaryInstrumentedTest {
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
    private var settingsScenario: ActivityScenario<MainActivity>? = null
    private var settingsWorker: ExecutorService? = null
    private var fixture: File? = null
    private val recordFiles = mutableListOf<File>()
    private lateinit var chart: Chart
    private lateinit var ui: GameTestUi
    private lateinit var report: JSONObject
    private lateinit var evidence: File
    private var deadline = Long.MAX_VALUE
    private var gate: WorkerGate? = null
    private var resumeObserver: ResumeObserver? = null
    private val startupDiagnostics = StartupDiagnostics()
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

    @Test fun pendingNoteSurvivesPcmPauseQueueGapAndActualResumedTap() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicitly owned silent AVD only", args.getString("silentAudioTests") == "true" && args.getString("gamePcmPauseBoundaryQa") == "true")
        check(Build.VERSION.SDK_INT == 35)
        val owner = requireNotNull(args.getString("gamePcmPauseBoundaryOwnerToken"))
        require(owner.matches(Regex("[a-f0-9]{32}")))
        evidence = File(context.cacheDir, "game-pcm-pause-evidence-" + UUID.randomUUID()).apply { check(mkdir()) }
        report = JSONObject().put("schema_version", 1).put("owner_token", owner).put("status", "running")
            .put("fixture_song_id", songId).put("preconditions_proven", false)
            .put("scope", "Actual UI/PCM pause-resume and current-time touch;700ms facade worker delay, unchanged cache/backend/TapGame; new native AudioTrack is expected after exact frame seek; not hold support or natural-stall frequency")
            .put("fault_injection", JSONObject().put("kind", "facade worker latch; native PCM worker remains independent; no clock/session replacement")
                .put("target_after_ui_paused_ms", 700).put("hard_wait_limit_ms", 1000))
            .put("bounds", JSONObject().put("observation_after_launch_ms", 40_000).put("runner_timeout_seconds", 90))
            .put("cleanup", JSONObject())
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val hadCalibration = prefs.contains("calibration_ms")
        val oldCalibration = prefs.getInt("calibration_ms", 0)
        report.put("calibration_before", JSONObject().put("present", hadCalibration).put("value_ms", oldCalibration))
        publish(); announce()
        var settingsTouched = false
        var registered = false
        var fatal: Throwable? = null
        val app = context.applicationContext as Application
        try {
            prepareFixture()
            settingsTouched = true; setZeroCalibration()
            mainCall { app.registerActivityLifecycleCallbacks(lifecycle); registered = true; startupDiagnostics.start() }
            scenario = ActivityScenario.launch(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, songId).putExtra(GameActivity.EXTRA_MAP_SET_ID, "original")
                .putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.NORMAL.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            deadline = SystemClock.elapsedRealtime() + 40_000
            awaitGame("initial controls") { mode(it) in setOf("COUNTDOWN", "PLAYING", "PAUSED", "RESULTS") }
            restartThroughUi()
            awaitGame("fresh countdown") { mode(it) == "COUNTDOWN" && field<Long>(it, "countdownEnd") > SystemClock.uptimeMillis() + 1_000 }
            report.put("startup_after_fresh_countdown", mainCall { startupDiagnostics.capture("fresh_countdown") })
            val audio = onGame {
                check(field<Chart>(it, "chart") == chart && field<Double>(it, "calibrationSeconds") == 0.0)
                requireNotNull(field<GameAudioPlayer?>(it, "player"))
            }
            val measuredBackend = requireNotNull(field<GuardedPcmAudioTrackPlayer?>(audio, "transport"))
            val measuredCache = onGame { activity ->
                check(field<GameAudioPlayer?>(activity, "player") === audio)
                requireNotNull(field<PlayablePcmAudioFile?>(activity, "preparedPcm"))
            }
            val measuredSource = requireNotNull(field<PcmPlaybackSource?>(audio, "prepared"))
            check(field<PcmPlaybackSource>(measuredBackend, "pcm") === measuredSource)
            check(measuredSource.layout == measuredCache.layout && measuredSource.frameCount == measuredCache.frameCount)
            awaitGame("native playback") { it.playbackActive }
            var schedulingSource = Double.NaN
            while (true) {
                remaining()
                val preview = audio.positionAtEventTime(SystemClock.uptimeMillis())
                if (preview.isFinite() && preview >= 2.95) { schedulingSource = preview; break }
                SystemClock.sleep(5) // tryLock WAITING is a normal unavailable preview, not a timing observation.
            }
            requireScenario(schedulingSource < 3.10, "Missed pre-note gate scheduling window")
            val held = WorkerGate(audio, measuredCache).also { gate = it; it.post() }
            awaitLatch(held.entered, "audio worker entry", 3_000)
            held.error.get()?.let { throw it }
            val original = requireNotNull(held.before.get())
            report.put("gate_entry", original)
            requireScenario(original.getBoolean("native_playing") && original.getString("transport_state") == "PLAYING" &&
                original.getInt("native_position_ms") < 3300, "Gate did not intercept native playback before the target note")
            val anchor = original.optJSONObject("native_timestamp") ?: throw Inconclusive("Original native timestamp unavailable")
            requireScenario(anchor.getDouble("rate") > 0 && anchor.getLong("anchor_system_ns") >= 0 && anchor.getLong("anchor_media_us") >= 0,
                "Original native timestamp is not running")
            val request = onGame { activity ->
                requireScenario(activity.playbackActive && activity.hasWindowFocus() && mode(activity) == "PLAYING", "Game is not the pause target")
                val snapshot = gameSnapshot(activity)
                requireScenario(snapshot.getString("judgement") == "PENDING", "Target note was not pending before pause")
                val button = activity.findViewById<View>(R.id.game_pause)
                requireScenario(button.isEnabled && fullyVisible(button), "Pause control unavailable")
                snapshot.put("pause_tap", actualClick(activity, button))
            }
            report.put("pause_request", request)
            awaitGame("actual UI pause") { mode(it) == "PAUSED" }
            val paused = onGame { gameSnapshot(it).put("paused_at_uptime_ms", field<Long>(it, "pausedAt")) }
            report.put("ui_paused", paused)
            val tap = request.getJSONObject("pause_tap")
            val uiDelay = paused.getLong("paused_at_uptime_ms") - tap.getLong("event_uptime_ms")
            val projectedAtTap = anchor.getLong("anchor_media_us") / 1e6 +
                (tap.getLong("system_nanos") - anchor.getLong("anchor_system_ns")) / 1e9 * anchor.getDouble("rate")
            report.put("request_anchor_projection", JSONObject().put("source", "gate_entry.native_timestamp before pause; not a later transport epoch")
                .put("at_tap_seconds", projectedAtTap).put("ui_callback_delay_ms", uiDelay))
            requireScenario(uiDelay in 0L..100L && projectedAtTap >= 2.85 && projectedAtTap + uiDelay / 1000.0 * anchor.getDouble("rate") < NOTE_TIME,
                "Original native anchor does not establish UI pause before the note")
            val releaseTarget = paused.getLong("paused_at_uptime_ms") + 700
            val targetElapsed = SystemClock.elapsedRealtime() + releaseTarget - SystemClock.uptimeMillis()
            report.getJSONObject("fault_injection").put("target_release_uptime_ms", releaseTarget)
                .put("hard_release_elapsed_ms", held.hardReleaseElapsed)
            requireScenario(!held.finishedFlag.get() && SystemClock.uptimeMillis() < releaseTarget && targetElapsed <= held.hardReleaseElapsed,
                "Bounded gate cannot cover the registered post-pause delay")
            // A queue read can see SEEKING: only the eventual native PAUSED snapshot
            // acknowledges settlement. Keep both observations, with a separate3s bound.
            val ack = AudioRead(audio, measuredCache); ack.post()
            try {
                while (SystemClock.uptimeMillis() < releaseTarget)
                    SystemClock.sleep(minOf(10L, releaseTarget - SystemClock.uptimeMillis()).coerceAtLeast(1))
            } finally { held.release.countDown() }
            awaitLatch(held.exited, "bounded gate exit", 3_000)
            held.error.get()?.let { throw it }
            val exit = requireNotNull(held.after.get()); report.put("gate_exit", exit)
            requireScenario(exit.getBoolean("latch_released_explicitly"), "Hard self-release protected the worker, but the registered700ms operation did not complete")
            requireScenario(exit.getLong("latch_exit_elapsed_ms") - exit.getLong("latch_started_elapsed_ms") in 0L..1000L &&
                exit.getLong("latch_exit_uptime_ms") >= releaseTarget, "Observed latch wait did not satisfy the registered time bounds")
            val queued = ack.await(); report.put("pause_queue_ack", queued)
            val acknowledged = awaitPauseSettled(audio, measuredCache, queued); report.put("pause_ack", acknowledged)
            val afterAck = onGame { gameSnapshot(it) }; report.put("paused_after_ack", afterAck)
            requireScenario(exit.getBoolean("native_playing") && exit.getInt("native_position_ms") > 3540,
                "Native queue gap did not cross the note plus miss/grace boundary")
            requireScenario(acknowledged.getString("transport_state") == "PAUSED" && !acknowledged.getBoolean("native_playing") &&
                acknowledged.getJSONObject("published_clock").getDouble("rate") == 0.0, "Native pause acknowledgement missing")
            // PCM seeks intentionally replace AudioTrack; the game, cache and backend survive.
            check(field<GuardedPcmAudioTrackPlayer?>(audio, "transport") === measuredBackend)
            check(field<PcmPlaybackSource?>(audio, "prepared") === measuredSource)
            check(field<PcmPlaybackSource>(measuredBackend, "pcm") === measuredSource)
            onGame { activity -> check(field<PlayablePcmAudioFile?>(activity, "preparedPcm") === measuredCache) }
            check(original.getInt("native_track_identity") != acknowledged.getInt("native_track_identity")) { "PCM seek did not establish a fresh native track" }
            check(acknowledged.getLong("native_head_frames") == 0L) { "Positioned track must not consume source before resume" }
            val pcmAck = requireNotNull(audio.pauseAcknowledgement)
            check(abs(pcmAck.actualSeconds - pcmAck.requestedSeconds) <= 1.0 / measuredCache.sampleRate + 1e-9)
            check(abs(acknowledged.getDouble("native_source_position_seconds") - pcmAck.actualSeconds) <= 1.0 / measuredCache.sampleRate + 1e-9)
            report.put("same_cache_backend_after_seek", true).put("same_source_view_after_seek", true).put("fresh_native_track_after_seek", true)
            requireScenario(afterAck.getString("mode") == "PAUSED" &&
                afterAck.getInt("session_identity") == request.getInt("session_identity"), "Measured paused session is no longer the same")
            report.put("preconditions_proven", true)
            val pausedPreserved = afterAck.getString("judgement") == "PENDING" &&
                afterAck.getDouble("watermark_seconds") == paused.getDouble("watermark_seconds")
            report.put("paused_note_preserved", pausedPreserved); publish()
            check(pausedPreserved) { "The proven UI pause did not retain its pending note and frozen game watermark" }
            val observer = onGame { activity ->
                ResumeObserver(activity, audio, requireNotNull(field<HoldGame?>(activity, "game")), afterAck.getDouble("watermark_seconds")).also {
                    resumeObserver = it; it.start()
                    val button = activity.findViewById<View>(R.id.game_resume)
                    requireScenario(activity.hasWindowFocus() && button.isEnabled && fullyVisible(button), "Resume control unavailable")
                    report.put("resume_tap", actualClick(activity, button))
                }
            }
            val resumed = observer.await(); report.put("first_resumed_advance", resumed)
            report.put("native_after_resumed_advance", AudioRead(audio, measuredCache).also { it.post() }.await())
            val preserved = resumed.getString("judgement") == "PENDING"
            report.put("pending_note_preserved", preserved)
            check(preserved) { "Pending3.30s note became " + resumed.getString("judgement") + " after the proven native pause gap" }
            verifyActualResumedHit(audio, original, request)
            report.put("status", "passed")
        } catch (error: Throwable) {
            fatal = error
            report.put("status", if (error is Inconclusive) "inconclusive" else "failed")
                .put("error", error.javaClass.simpleName + ": " + error.message)
        } finally {
            gate?.release?.countDown() // Always before potentially blocking UI cleanup.
            deadline = Long.MAX_VALUE
            // Always take the final read-only state BEFORE cleanup changes the player/activity.
            // Diagnostics do not alter outcome/preconditions or extend any timing tolerance.
            startupDiagnostics.cancel()
            try { report.put("startup_diagnostics", mainCall { startupDiagnostics.finish() }) }
            catch (error: Throwable) {
                report.put("startup_diagnostics", startupDiagnostics.cached()
                    .put("final_snapshot_error", error.toString().take(2048)))
            }
            fun clean(name: String, block: () -> Unit) {
                try { block(); report.getJSONObject("cleanup").put(name, true) }
                catch (error: Throwable) {
                    report.getJSONObject("cleanup").put(name, false).put(name + "_error", error.toString())
                    report.put("status", "failed"); if (fatal == null) fatal = error
                }
            }
            clean("worker_gate_released") { gate?.close() }
            gate?.before?.get()?.let { report.put("gate_entry", it) }
            gate?.after?.get()?.let { report.put("gate_exit", it) }
            clean("resume_observer_removed") { mainCall { resumeObserver?.stop() } }
            clean("activities_audio_workers_closed") { closeOwnedActivities() }
            clean("lifecycle_removed") { mainCall { if (registered) app.unregisterActivityLifecycleCallbacks(lifecycle) } }
            clean("calibration_restored") {
                if (settingsTouched) {
                    val editor = prefs.edit()
                    if (hadCalibration) editor.putInt("calibration_ms", oldCalibration) else editor.remove("calibration_ms")
                    check(editor.commit())
                    check(prefs.contains("calibration_ms") == hadCalibration && prefs.getInt("calibration_ms", 0) == oldCalibration)
                }
            }
            if (report.getJSONObject("cleanup").optBoolean("activities_audio_workers_closed") && report.getJSONObject("cleanup").optBoolean("worker_gate_released")) {
                clean("owned_records_removed") { recordFiles.forEach { AtomicFile(it).delete(); check(recordPaths(it).none(File::exists)) } }
                clean("owned_fixture_removed") { fixture?.let {
                    check(it.canonicalFile == File(context.filesDir.canonicalFile, "songs/$songId")); check(it.deleteRecursively() && !it.exists())
                } }
            }
            publish(); announce()
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nGame PCM pause observation: $report\n") })
        }
        if (report.getString("status") != "passed") throw AssertionError(report.getString("status").uppercase() + ": pause evidence " + evidence.absolutePath, fatal)
    }

    /** Main-only observations: no native getter, worker fence, clock preview or production mutation. */
    private inner class StartupDiagnostics {
        private val active = AtomicBoolean()
        private val history = mutableListOf<JSONObject>()
        private var previousKey: String? = null
        private var transitions = 0
        private val lastSnapshot = AtomicReference("{}")
        private val publishedHistory = AtomicReference("[]")
        private val observer = object : Runnable {
            override fun run() {
                if (!active.get()) return
                capture("poll")
                if (active.get()) main.postDelayed(this, 100)
            }
        }
        fun start() { check(Looper.myLooper() == Looper.getMainLooper()); active.set(true); main.post(observer) }
        fun cancel() { active.set(false); main.removeCallbacks(observer) }
        fun capture(label: String): JSONObject {
            check(Looper.myLooper() == Looper.getMainLooper())
            val data = JSONObject().put("label", label).put("uptime_ms", SystemClock.uptimeMillis())
                .put("system_nanos", System.nanoTime())
            val key = JSONObject()
            fun stable(name: String, value: Any?) { data.put(name, value ?: JSONObject.NULL); key.put(name, value ?: JSONObject.NULL) }
            try {
                val activity = activities.lastOrNull { !it.isDestroyed } ?: activities.lastOrNull()
                stable("activity_identity", activity?.let(System::identityHashCode))
                if (activity != null) {
                    rememberIfOwned(activity)
                    val activityState = JSONObject().put("mode", mode(activity))
                        .put("actual_window_focus", activity.hasWindowFocus()).put("destroyed", activity.isDestroyed)
                        .put("finishing", activity.isFinishing)
                    for (name in listOf("foreground", "windowFocused", "alive", "awaitingPlay", "runNumber", "restored",
                        "needsFreshStart", "countdownFromStart", "countdownEnd", "pauseRequestId", "resumeAfterPause"))
                        activityState.put(name, diagnosticField(activity, name))
                    activityState.put("pending_lane_inputs", field<Map<*, *>>(activity, "pendingLaneInputs").size)
                    stable("activity", activityState)
                    stable("visible_overlay_text", visibleOverlayText(activity))
                    val audio = field<GameAudioPlayer?>(activity, "player")
                    stable("facade_identity", audio?.let(System::identityHashCode))
                    if (audio != null) {
                        val facade = JSONObject().put("state", audio.state.name).put("attempt_invalid", audio.attemptInvalid)
                            .put("timeline", audio.timeline?.toString() ?: JSONObject.NULL)
                            .put("pause_ack", audio.pauseAcknowledgement?.toString() ?: JSONObject.NULL)
                        // Immutable intent values / individual primitive reads only. Cross-worker
                        // diagnostic reads are not a transactional native-state proof.
                        for (name in listOf("playIntent", "pendingPause"))
                            facade.put(name, field<AtomicReference<*>>(audio, name).get()?.toString() ?: JSONObject.NULL)
                        for (name in listOf("appliedPlaySerial", "issuedPlay", "pausedWhenReady", "pendingBackendPauseId",
                            "pendingSilentPauseBackendId", "pendingBackendSeekId", "focusHeld", "receiverRegistered"))
                            facade.put(name, diagnosticField(audio, name))
                        stable("facade", facade)
                        val pcm = field<PlayablePcmAudioFile?>(activity, "preparedPcm")
                        val source = field<PcmPlaybackSource?>(audio, "prepared")
                        data.put("source_view_identity", source?.let(System::identityHashCode) ?: JSONObject.NULL)
                        data.put("pcm", pcm?.let { JSONObject().put("identity", System.identityHashCode(it))
                            .put("directory", it.directory.name).put("sample_rate", it.sampleRate)
                            .put("channels", it.channelCount).put("frames", it.frameCount) } ?: JSONObject.NULL)
                        val backend = field<GuardedPcmAudioTrackPlayer?>(audio, "transport")
                        stable("backend_identity", backend?.let(System::identityHashCode))
                        if (backend != null) {
                            val value = backend.snapshot // ONE immutable published snapshot, no native/guard calls.
                            val states = JSONObject().put("published_state", value.state.name).put("live_state", backend.state.name)
                                .put("epoch", value.epoch).put("health", value.health.name).put("health_reason", value.healthReason ?: JSONObject.NULL)
                                .put("clock_kind", value.clockKind.name).put("timestamp_policy", value.timestampPolicy)
                                .put("attempt_invalid", backend.attemptInvalid).put("error", backend.error ?: JSONObject.NULL)
                                .put("interruption", backend.interruption?.toString() ?: JSONObject.NULL)
                                .put("accepted_play_serial", value.acceptedPlaySerial).put("source_start_play_serial", value.sourceStartPlaySerial)
                                .put("playback_intent", field<AtomicReference<*>>(backend, "playbackIntent").get()?.toString() ?: JSONObject.NULL)
                                .put("silent_postroll", value.silentPostroll?.toString() ?: JSONObject.NULL)
                            stable("backend_states", states)
                            data.put("backend_sample", JSONObject().put("sampled_nanos", value.sampledNanos)
                                .put("base_frame", value.baseFrame).put("first_source_native_frame", value.firstSourceNativeFrame ?: JSONObject.NULL)
                                .put("head_frames", value.playbackHeadFrames).put("written_frames", value.writtenFrames)
                                .put("zero_written_frames", value.zeroWrittenFrames).put("source_written_frames", value.sourceWrittenFrames)
                                .put("underruns", value.underruns).put("native_track_identity", value.trackIdentity)
                                .put("clock_frame", value.clockTrackFrame).put("clock_nanos", value.clockNanos)
                                .put("timestamp_frame", value.timestampFrame ?: JSONObject.NULL).put("timestamp_nanos", value.timestampNanos ?: JSONObject.NULL)
                                .put("raw_timestamp_frame", value.rawTimestampFrame ?: JSONObject.NULL).put("raw_timestamp_nanos", value.rawTimestampNanos ?: JSONObject.NULL)
                                .put("raw_timestamp_observed_nanos", value.rawTimestampObservedNanos ?: JSONObject.NULL)
                                .put("timestamp_decision", value.timestampDecision).put("last_verified_timestamp_nanos", value.lastVerifiedTimestampNanos)
                                .put("revalidation_count", value.revalidationCount).put("last_head_gap_nanos", value.lastHeadGapNanos ?: JSONObject.NULL)
                                .put("last_revalidation_reason", value.lastRevalidationReason ?: JSONObject.NULL)
                                .put("last_revalidation_gap_nanos", value.lastRevalidationGapNanos ?: JSONObject.NULL)
                                .put("timeline_ready_nanos", value.timelineReadyNanos ?: JSONObject.NULL)
                                .put("playback_start_uptime_ms", value.playbackStartUptimeMillis))
                        }
                    }
                }
            } catch (error: Throwable) { stable("diagnostic_read_error", error.toString().take(2048)) }
            val nextKey = key.toString()
            if (nextKey != previousKey) {
                previousKey = nextKey; transitions++
                if (history.size < 64) history += data else history[63] = data // Preserve first63 + latest transition.
                publishedHistory.set(JSONArray(history).toString())
            }
            lastSnapshot.set(data.toString())
            return data
        }
        fun finish(): JSONObject {
            cancel()
            val finalState = capture("before_cleanup")
            return cached().put("final_snapshot", finalState).put("final_snapshot_captured", true)
                .put("semantic_transitions_observed", transitions).put("history_truncated", transitions > 64)
        }
        fun cached(): JSONObject = JSONObject().put("poll_interval_ms", 100).put("maximum_history_entries", 64)
            .put("scope", "Read-only UI + immutable published backend data; no native getters/clock queries; individual cross-worker fields are not an atomic snapshot")
            .put("observer_cancelled", !active.get()).put("final_snapshot_captured", false)
            .put("last_observed_snapshot", JSONObject(lastSnapshot.get())).put("state_change_history", JSONArray(publishedHistory.get()))
    }
    private fun diagnosticField(owner: Any, name: String): Any = try {
        val value = field<Any?>(owner, name)
        when (value) { null -> JSONObject.NULL; is Number, is Boolean, is String -> value; else -> value.toString() }
    } catch (error: Throwable) { "READ_ERROR: ${error.javaClass.simpleName}: ${error.message}".take(512) }
    private fun visibleOverlayText(activity: GameActivity): JSONArray {
        val values = mutableListOf<String>(); var inspected = 0
        fun walk(view: View) {
            if (++inspected > 128 || values.size >= 12 || !view.isShown) return
            if (view is TextView && view.getGlobalVisibleRect(Rect())) values += view.text.toString().take(256)
            if (view is ViewGroup) for (index in 0 until view.childCount) {
                if (inspected >= 128 || values.size >= 12) break
                walk(view.getChildAt(index))
            }
        }
        field<View?>(activity, "overlay")?.let(::walk)
        return JSONArray(values)
    }

    private inner class WorkerGate(val audio: GameAudioPlayer, private val pcm: PlayablePcmAudioFile) {
        val release = CountDownLatch(1); val entered = CountDownLatch(1); val exited = CountDownLatch(1)
        val before = AtomicReference<JSONObject?>(); val after = AtomicReference<JSONObject?>()
        val error = AtomicReference<Throwable?>(); val finishedFlag = AtomicBoolean(false)
        private val started = AtomicBoolean(false); private val cancelled = AtomicBoolean(false)
        private val handler = field<Handler>(audio, "worker")
        @Volatile var hardReleaseElapsed = 0L; private set
        private val command = Runnable {
            started.set(true)
            try {
                if (cancelled.get()) return@Runnable
                before.set(nativeSnapshot(audio, pcm))
                val begin = SystemClock.elapsedRealtime(); hardReleaseElapsed = begin + 1000
                entered.countDown()
                val released = release.await(1000, TimeUnit.MILLISECONDS) // Self-release if instrumentation stalls.
                val latchExit = SystemClock.elapsedRealtime()
                val latchExitUptime = SystemClock.uptimeMillis()
                after.set(nativeSnapshot(audio, pcm).put("latch_started_elapsed_ms", begin)
                    .put("latch_released_explicitly", released).put("latch_exit_elapsed_ms", latchExit).put("latch_exit_uptime_ms", latchExitUptime))
            } catch (failure: Throwable) { error.set(failure) }
            finally { finishedFlag.set(true); entered.countDown(); exited.countDown() }
        }
        fun post() { check(handler.post(command)) }
        fun close() {
            cancelled.set(true); release.countDown(); handler.removeCallbacks(command)
            if (started.get()) check(exited.await(3, TimeUnit.SECONDS)) { "Worker gate did not terminate" }
        }
    }
    private inner class AudioRead(private val audio: GameAudioPlayer, private val pcm: PlayablePcmAudioFile) {
        private val done = CountDownLatch(1); private val answer = AtomicReference<Result<JSONObject>>()
        private val cancelled = AtomicBoolean(false); private val handler = field<Handler>(audio, "worker")
        private val command = Runnable { try { if (!cancelled.get()) answer.set(runCatching { nativeSnapshot(audio, pcm) }) } finally { done.countDown() } }
        fun post() { check(handler.post(command)) }
        fun await(maximum: Long = 3000): JSONObject {
            if (!done.await(minOf(maximum, 3000L, remaining()).coerceAtLeast(1), TimeUnit.MILLISECONDS)) {
                cancelled.set(true); handler.removeCallbacks(command); throw Inconclusive("Native pause ACK read timed out")
            }
            return requireNotNull(answer.get()).getOrThrow()
        }
    }

    private fun awaitPauseSettled(audio: GameAudioPlayer, pcm: PlayablePcmAudioFile, initial: JSONObject): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val end = minOf(deadline, started + 3000)
        val wait = JSONObject().put("started_elapsed_ms", started).put("maximum_ms", 3000)
            .put("initial_state", initial.getString("transport_state"))
        report.put("pause_settlement_wait", wait)
        var current = initial
        var reads = 0
        while (current.getString("transport_state") == "SEEKING") {
            val left = end - SystemClock.elapsedRealtime()
            requireScenario(left > 0, "Asynchronous native pause did not settle within3s")
            SystemClock.sleep(minOf(10L, left))
            val budget = end - SystemClock.elapsedRealtime()
            requireScenario(budget > 0, "Asynchronous native pause did not settle within3s")
            current = AudioRead(audio, pcm).also { it.post() }.await(budget)
            reads++
        }
        wait.put("finished_elapsed_ms", SystemClock.elapsedRealtime()).put("additional_reads", reads)
        requireScenario(SystemClock.elapsedRealtime() <= end, "Native pause settlement exceeded its3s observation bound")
        return current
    }

    /** One synchronization observer, not a profiler. It waits for real game advancement. */
    private inner class ResumeObserver(val activity: GameActivity, val audio: GameAudioPlayer, val session: HoldGame, val pausedWatermark: Double) : Choreographer.FrameCallback {
        private val choreographer = Choreographer.getInstance() // Main only.
        private val done = CountDownLatch(1); private val answer = AtomicReference<Result<JSONObject>>()
        private var active = false
        fun start() { active = true; choreographer.postFrameCallback(this) }
        fun stop() { active = false; choreographer.removeFrameCallback(this) }
        override fun doFrame(frameTimeNanos: Long) {
            if (!active) return
            try {
                check(field<GameAudioPlayer?>(activity, "player") === audio && field<HoldGame?>(activity, "game") === session) { "Resume replaced the measured player/session" }
                if (mode(activity) == "ERROR") throw Inconclusive("Playback failed during resume")
                if (activity.playbackActive && field<Double>(session, "lastWatermark") > pausedWatermark) {
                    answer.set(Result.success(gameSnapshot(activity).put("frame_time_ns", frameTimeNanos)
                        .put("observation_scope", "First observed watermark increase; may follow more than one resumed game frame")))
                    stop(); done.countDown()
                } else choreographer.postFrameCallback(this)
            } catch (error: Throwable) { answer.set(Result.failure(error)); stop(); done.countDown() }
        }
        fun await(): JSONObject {
            awaitLatch(done, "first observed resumed game advancement", 8_000)
            return requireNotNull(answer.get()).getOrThrow()
        }
    }
    /** Actual AudioTrack reads on its own native worker; the delayed facade worker never impersonates it. */
    private fun nativeSnapshot(audio: GameAudioPlayer, pcm: PlayablePcmAudioFile): JSONObject {
        check(Looper.myLooper() == field<Handler>(audio, "worker").looper)
        val backend = requireNotNull(field<GuardedPcmAudioTrackPlayer?>(audio, "transport"))
        val source = requireNotNull(field<PcmPlaybackSource?>(audio, "prepared"))
        check(field<PcmPlaybackSource>(backend, "pcm") === source)
        check(source.layout == pcm.layout && source.frameCount == pcm.frameCount)
        val nativeHandler = field<Handler>(backend, "worker")
        val guard = field<ReentrantLock>(backend, "guard")
        val done = CountDownLatch(1); val result = AtomicReference<Result<JSONObject>>()
        val abandoned = AtomicBoolean(false)
        val command = Runnable {
            if (abandoned.get()) { done.countDown(); return@Runnable }
            try { result.set(runCatching { guard.withLock {
                val track = requireNotNull(field<AudioTrack?>(backend, "track"))
                val state = backend.snapshot
                val begin = System.nanoTime()
                val stamp = AudioTimestamp()
                val available = track.getTimestamp(stamp)
                val head = track.playbackHeadPosition.toLong() and 0xffffffffL
                val nativeRate = track.sampleRate
                check(nativeRate == pcm.sampleRate && track.playbackRate == pcm.sampleRate)
                val boundary = state.firstSourceNativeFrame
                val sourceAtHead = state.baseFrame.toDouble() / pcm.sampleRate +
                    (if (boundary == null) head.toDouble() else head - boundary.toDouble()) / pcm.sampleRate
                val anchor = if (available && boundary != null) JSONObject()
                    .put("track_frame", stamp.framePosition).put("anchor_system_ns", stamp.nanoTime)
                    .put("source_at_anchor_seconds", state.baseFrame.toDouble() / pcm.sampleRate +
                        (stamp.framePosition - boundary).toDouble() / pcm.sampleRate)
                    .put("anchor_media_us", ((state.baseFrame.toDouble() + stamp.framePosition - boundary) * 1_000_000 / pcm.sampleRate).toLong())
                    .put("rate", 1.0).put("scope", "Actual AudioTimestamp frame mapped by exact source base/boundary; no facade clock")
                    else JSONObject.NULL
                JSONObject().put("uptime_ms", SystemClock.uptimeMillis()).put("system_nanos", System.nanoTime())
                    .put("native_track_identity", System.identityHashCode(track)).put("backend_identity", System.identityHashCode(backend))
                    .put("cache_identity", System.identityHashCode(pcm)).put("source_view_identity", System.identityHashCode(source))
                    .put("cache_directory", pcm.directory.name)
                    .put("cache_pcm_sha256", pcm.pcmSha256).put("sample_rate_hz", pcm.sampleRate).put("cache_frames", pcm.frameCount)
                    .put("native_playing", track.playState == AudioTrack.PLAYSTATE_PLAYING)
                    .put("native_head_frames", head).put("native_source_position_seconds", sourceAtHead)
                    .put("native_position_ms", (sourceAtHead * 1000).toInt()).put("transport_state", audio.state.name)
                    .put("native_state", backend.state.name).put("native_underruns", track.underrunCount)
                    .put("native_base_frame", state.baseFrame).put("first_source_native_frame", boundary ?: JSONObject.NULL)
                    .put("timestamp_read_begin_ns", begin).put("native_timestamp", anchor)
                    .put("published_clock", clockSnapshot(audio))
                    .put("pause_acknowledgement", audio.pauseAcknowledgement?.let {
                        JSONObject().put("request_id", it.requestId).put("requested_seconds", it.requestedSeconds).put("actual_seconds", it.actualSeconds)
                    } ?: JSONObject.NULL).put("snapshot_finished_system_nanos", System.nanoTime())
            } }) } finally { done.countDown() }
        }
        check(nativeHandler.post(command))
        if (!done.await(1000, TimeUnit.MILLISECONDS)) {
            abandoned.set(true); nativeHandler.removeCallbacks(command)
            throw Inconclusive("Separate native worker read did not finish within1s")
        }
        return requireNotNull(result.get()).getOrThrow()
    }
    private fun clockSnapshot(audio: GameAudioPlayer): JSONObject {
        val backend = requireNotNull(field<GuardedPcmAudioTrackPlayer?>(audio, "transport"))
        val value = backend.snapshot // Read-only immutable diagnostic snapshot, never assigned by test.
        return JSONObject().put("epoch", value.epoch).put("native_state", value.state.name)
            .put("authority", value.clockKind.name).put("health", value.health.name)
            .put("source_base_frame", value.baseFrame).put("first_source_native_frame", value.firstSourceNativeFrame ?: JSONObject.NULL)
            .put("clock_track_frame", value.clockTrackFrame).put("clock_nanos", value.clockNanos).put("sampled_nanos", value.sampledNanos)
            .put("rate", if (value.state == GuardedPcmAudioTrackPlayer.State.PLAYING || value.state == GuardedPcmAudioTrackPlayer.State.ARMED) 1.0 else 0.0)
            .put("attempt_invalid", backend.attemptInvalid).put("state_rate_scope", "Command state only; independent native getters are separate")
    }

    /** Actual current-time pointer; clock preview only schedules the touch, never supplies its timestamp. */
    private fun verifyActualResumedHit(audio: GameAudioPlayer, beforeNative: JSONObject, request: JSONObject) {
        val end = minOf(deadline, SystemClock.elapsedRealtime() + 2000)
        while (true) {
            remaining()
            val now = audio.positionAtEventTime(SystemClock.uptimeMillis())
            if (now.isFinite() && now >= NOTE_TIME) break
            requireScenario(SystemClock.elapsedRealtime() < end, "Resumed source did not reach the known note within2s")
            SystemClock.sleep(2)
        }
        var completedDispatch: JSONObject? = null
        while (completedDispatch == null) {
            requireScenario(SystemClock.elapsedRealtime() < end, "Current resumed tap clock did not settle within the existing2s bound")
            val candidate = onGame { activity ->
            requireScenario(activity.playbackActive && activity.hasWindowFocus() && mode(activity) == "PLAYING", "Resumed game is not touchable")
            val session = requireNotNull(field<HoldGame?>(activity, "game"))
            check(System.identityHashCode(session) == request.getInt("session_identity"))
            check(field<GameAudioPlayer?>(activity, "player") === audio)
            val view = activity.findViewById<GameView>(R.id.game_field)
            requireScenario(view.acceptsInput && fullyVisible(view), "Game field unavailable for current tap")
            val p = IntArray(2).also(view::getLocationInWindow)
            val x = p[0] + field<Float>(view, "side") + field<Float>(view, "laneWidth") / 2
            val y = p[1] + field<Float>(view, "hitY")
            val eventTime = SystemClock.uptimeMillis()
            val sourceAtDispatch = audio.positionAtEventTime(eventTime)
            if (!sourceAtDispatch.isFinite()) return@onGame JSONObject().put("waiting_for_clock", true)
            requireScenario(abs(sourceAtDispatch - NOTE_TIME) <= .080,
                "Actual resumed tap missed its registered80ms dispatch window")
            check(session.headJudgementAt(0) == null) { "Proven resumed note was already judged before its real tap" }
            val result = JSONObject().put("event_uptime_ms", eventTime).put("system_nanos", System.nanoTime())
                .put("source_preview_seconds", sourceAtDispatch).put("lane", 0).put("x", x).put("y", y)
                .put("score_before", session.score).put("strays_before", session.strayTapCount)
                .put("clock_scope", "Preview organizes actual current MotionEvent; not independent latency accuracy")
            for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(eventTime, eventTime, action, x, y, 0)
                try { check(activity.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            result
            }
            if (candidate.optBoolean("waiting_for_clock", false)) SystemClock.sleep(2)
            else completedDispatch = candidate
        }
        val attempt = requireNotNull(completedDispatch)
        report.put("resumed_actual_tap", attempt); publish()
        awaitGame("resumed hit commit") { field<HoldGame?>(it, "game")?.headJudgementAt(0) != null }
        onGame { activity ->
            val session = requireNotNull(field<HoldGame?>(activity, "game"))
            val result = gameSnapshot(activity)
            report.put("after_resumed_actual_tap", result)
            check(session.headJudgementAt(0) != Judgement.MISS && session.score > attempt.getInt("score_before")) { "Actual resumed tap did not earn a hit" }
            check(session.strayTapCount == attempt.getInt("strays_before")) { "Resumed input was treated as stray" }
            check(System.identityHashCode(session) == request.getInt("session_identity"))
            val pcm = requireNotNull(field<PlayablePcmAudioFile?>(activity, "preparedPcm"))
            val source = requireNotNull(field<PcmPlaybackSource?>(audio, "prepared"))
            val backend = requireNotNull(field<GuardedPcmAudioTrackPlayer?>(audio, "transport"))
            check(field<PcmPlaybackSource>(backend, "pcm") === source)
            check(System.identityHashCode(source) == beforeNative.getInt("source_view_identity"))
            check(System.identityHashCode(pcm) == beforeNative.getInt("cache_identity") && pcm.pcmSha256 == beforeNative.getString("cache_pcm_sha256"))
            check(!audio.attemptInvalid)
        }
        report.put("actual_resumed_hit_proven", true)
    }
    private fun gameSnapshot(a: GameActivity): JSONObject {
        val game = requireNotNull(field<HoldGame?>(a, "game")); val audio = requireNotNull(field<GameAudioPlayer?>(a, "player"))
        return JSONObject().put("uptime_ms", SystemClock.uptimeMillis()).put("system_nanos", System.nanoTime())
            .put("mode", mode(a)).put("window_focus", a.hasWindowFocus()).put("session_identity", System.identityHashCode(game))
            .put("judgement", game.headJudgementAt(0)?.name ?: "PENDING").put("note_seconds", NOTE_TIME)
            .put("score", game.score).put("strays", game.strayTapCount).put("watermark_seconds", field<Double>(game, "lastWatermark"))
            .put("published_position_seconds", audio.positionSeconds()).put("transport_state", audio.state.name)
            .put("published_clock", clockSnapshot(audio))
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
    private fun prepareFixture() {
        SongRepository(context)
        val fingerprint = sha(songId.toByteArray())
        val charts = Difficulty.entries.associateWith { level -> Chart(10.0, level, fingerprint, "game-pcm-pause-fixture-v1", 0, null,
            listOf(Stage(0, 0.0, 10.0)), listOf(Note(NOTE_TIME, 0, 0), Note(4.50, 1, 0))) }
        chart = charts.getValue(Difficulty.NORMAL)
        val dir = File(context.filesDir, "songs/$songId"); check(!dir.exists() && dir.mkdir()); fixture = dir
        charts.values.forEach { value -> val file = File(context.filesDir, "records/" + ScoreStore.identity(value) + ".json")
            check(recordPaths(file).none(File::exists)); recordFiles += file }
        val audio = File(dir, "audio.source"); writeWave(audio)
        val document = File(dir, "song.json")
        document.writeText(JSONObject().put("schemaVersion", 1).put("id", songId).put("title", "PCM pause boundary $songId")
            .put("createdAt", System.currentTimeMillis()).put("isDemo", false)
            .put("charts", JSONObject().apply { charts.forEach { (level, value) -> put(level.name, JSONObject(value.toCanonicalJson())) } }).toString())
        check(SongRepository(context).get(songId, "original").charts.getValue(Difficulty.NORMAL) == chart)
        ui = GameTestUi(songId)
        report.put("fixture", JSONObject().put("chart", JSONObject(chart.toCanonicalJson())).put("audio_sha256", sha(audio.readBytes()))
            .put("document_sha256", sha(document.readBytes())).put("record_keys", JSONArray(recordFiles.map { it.name.removeSuffix(".json") })))
    }

    private fun setZeroCalibration() {
        // This pause probe needs zero calibration, not a library load when it is already zero.
        // The measured GameActivity's actual calibrationSeconds is independently checked above.
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (prefs.getInt("calibration_ms", 0) == 0) {
            report.put("calibration_setup", "already_zero_no_settings_activity")
            return
        }
        report.put("calibration_setup", "settings_ui")
        settingsScenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var settingsActivity: MainActivity
        settingsScenario!!.onActivity { activity ->
            settingsActivity = activity
            settingsWorker = field(activity, "background")
            val bar = findCalibration(activity.window.decorView) ?: error("Calibration settings control missing")
            val arguments = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 250f) }
            // Setting an unchanged SeekBar value can correctly return false. Existing zero is valid.
            if (bar.progress != 250) check(bar.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, arguments))
            check(bar.progress == 250)
        }
        // Wait for list + records to finish before shutdownNow. This scan wait has its
        // own20s budget; launch/initial UI action and ActivityScenario.close are outside it.
        val readyBy = SystemClock.elapsedRealtime() + 20_000
        var libraryIdle = false
        while (!libraryIdle && SystemClock.elapsedRealtime() < readyBy) {
            libraryIdle = mainCall((readyBy - SystemClock.elapsedRealtime()).coerceAtLeast(1)) {
                check(!settingsActivity.isDestroyed && !settingsActivity.isFinishing)
                !field<Boolean>(settingsActivity, "libraryLoading")
            }
            if (!libraryIdle) SystemClock.sleep(minOf(20L, (readyBy - SystemClock.elapsedRealtime()).coerceAtLeast(1)))
        }
        requireScenario(libraryIdle, "Settings library did not finish within the20s preparation wait")
        settingsScenario!!.close(); settingsScenario = null
        check(settingsWorker!!.awaitTermination(5, TimeUnit.SECONDS)) { "Settings worker did not terminate after its library scan" }
        check(prefs.getInt("calibration_ms", 0) == 0)
    }

    private fun findCalibration(view: View): SeekBar? {
        if (view is SeekBar && view.contentDescription?.toString() == "Kalibrace synchronizace v milisekundách") return view
        if (view is ViewGroup) repeat(view.childCount) { findCalibration(view.getChildAt(it))?.let { bar -> return bar } }
        return null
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
        settingsScenario?.close(); settingsScenario = null
        val end = SystemClock.elapsedRealtime() + 8_000
        while (!mainCall { activities.all { it.isDestroyed } }) {
            check(SystemClock.elapsedRealtime() < end) { "Owned Activity destruction timed out" }; SystemClock.sleep(10)
        }
        val owned = mainCall { workers.toList() to audioThreads.toList() }
        (owned.first + listOfNotNull(settingsWorker)).distinct().forEach {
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
        (deadline - SystemClock.elapsedRealtime()).also { if (it <= 0) throw Inconclusive("40s shared observation deadline expired") }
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


    private fun publish() { File(evidence, "report.json").writeText(report.toString(2)) }
    private fun announce() = instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nGame PCM pause evidence: " + evidence.absolutePath + "\n") })
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun writeWave(file: File) {
        val rate = 22050; val samples = rate * 10
        val data = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { i ->
            val t = i.toDouble() / rate
            val age = when { t >= 4.5 -> t - 4.5; t >= NOTE_TIME -> t - NOTE_TIME; else -> 1.0 }
            val value = if (age < .08) sin(2 * PI * 160 * age) * exp(-age * 55) * .35 else 0.0
            data.putShort((value * 32767).toInt().toShort())
        }
        file.writeBytes(data.array())
    }
    companion object { private const val NOTE_TIME = 3.30 }
}
