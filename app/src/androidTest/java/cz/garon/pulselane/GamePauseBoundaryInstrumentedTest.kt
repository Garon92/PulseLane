package cz.garon.pulselane

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.media.MediaPlayer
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
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.HoldGame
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
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Reproduces a native queue gap, then requires the pending note to survive a real resume. */
@RunWith(AndroidJUnit4::class)
class GamePauseBoundaryInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val main = Handler(Looper.getMainLooper())
    private val songId = UUID.randomUUID().toString()
    private val activities = linkedSetOf<GameActivity>() // Main thread only.
    private val workers = linkedSetOf<ExecutorService>()
    private val audioThreads = linkedSetOf<Thread>()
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

    @Test fun pendingNoteSurvivesNativePauseQueueGap() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicitly owned silent AVD only", args.getString("silentAudioTests") == "true" && args.getString("pauseBoundaryQa") == "true")
        check(Build.VERSION.SDK_INT == 35)
        val owner = requireNotNull(args.getString("pauseBoundaryOwnerToken"))
        require(owner.matches(Regex("[a-f0-9]{32}")))
        evidence = File(context.cacheDir, "pause-boundary-evidence-" + UUID.randomUUID()).apply { check(mkdir()) }
        report = JSONObject().put("schema_version", 1).put("owner_token", owner).put("status", "running")
            .put("fixture_song_id", songId).put("preconditions_proven", false)
            .put("scope", "Actual UI/native pause-resume; explicit worker queue-delay fault injection, not hold support or natural-stall frequency")
            .put("fault_injection", JSONObject().put("kind", "audio worker latch; no clock/session replacement")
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
            mainCall { app.registerActivityLifecycleCallbacks(lifecycle); registered = true }
            scenario = ActivityScenario.launch(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, songId).putExtra(GameActivity.EXTRA_MAP_SET_ID, "original")
                .putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.NORMAL.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            deadline = SystemClock.elapsedRealtime() + 40_000
            awaitGame("initial controls") { mode(it) in setOf("COUNTDOWN", "PLAYING", "PAUSED", "RESULTS") }
            restartThroughUi()
            awaitGame("fresh countdown") { mode(it) == "COUNTDOWN" && field<Long>(it, "countdownEnd") > SystemClock.uptimeMillis() + 1_000 }
            val audio = onGame {
                check(field<Chart>(it, "chart") == chart && field<Double>(it, "calibrationSeconds") == 0.0)
                requireNotNull(field<GameAudioPlayer?>(it, "player"))
            }
            awaitGame("native playback") { it.playbackActive }
            while (audio.positionAtEventTime(SystemClock.uptimeMillis()) < 2.95) { remaining(); SystemClock.sleep(5) }
            requireScenario(audio.positionAtEventTime(SystemClock.uptimeMillis()) < 3.10, "Missed pre-note gate scheduling window")
            val held = WorkerGate(audio).also { gate = it; it.post() }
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
            val ack = AudioRead(audio); ack.post()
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
            val acknowledged = awaitPauseSettled(audio, queued); report.put("pause_ack", acknowledged)
            val afterAck = onGame { gameSnapshot(it) }; report.put("paused_after_ack", afterAck)
            requireScenario(exit.getBoolean("native_playing") && exit.getInt("native_position_ms") > 3540,
                "Native queue gap did not cross the note plus miss/grace boundary")
            requireScenario(acknowledged.getString("transport_state") == "PAUSED" && !acknowledged.getBoolean("native_playing") &&
                acknowledged.getJSONObject("published_clock").getDouble("rate") == 0.0, "Native pause acknowledgement missing")
            requireScenario(original.getInt("native_player_identity") == acknowledged.getInt("native_player_identity"), "Native player was replaced")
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
            report.put("native_after_resumed_advance", AudioRead(audio).also { it.post() }.await())
            val preserved = resumed.getString("judgement") == "PENDING"
            report.put("pending_note_preserved", preserved)
            check(preserved) { "Pending3.30s note became " + resumed.getString("judgement") + " after the proven native pause gap" }
            report.put("status", "passed")
        } catch (error: Throwable) {
            fatal = error
            report.put("status", if (error is Inconclusive) "inconclusive" else "failed")
                .put("error", error.javaClass.simpleName + ": " + error.message)
        } finally {
            gate?.release?.countDown() // Always before potentially blocking UI cleanup.
            deadline = Long.MAX_VALUE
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
        }
        if (report.getString("status") != "passed") throw AssertionError(report.getString("status").uppercase() + ": pause evidence " + evidence.absolutePath, fatal)
    }

    private inner class WorkerGate(val audio: GameAudioPlayer) {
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
                before.set(nativeSnapshot(audio))
                val begin = SystemClock.elapsedRealtime(); hardReleaseElapsed = begin + 1000
                entered.countDown()
                val released = release.await(1000, TimeUnit.MILLISECONDS) // Self-release if instrumentation stalls.
                val latchExit = SystemClock.elapsedRealtime()
                val latchExitUptime = SystemClock.uptimeMillis()
                after.set(nativeSnapshot(audio).put("latch_started_elapsed_ms", begin)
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
    private inner class AudioRead(private val audio: GameAudioPlayer) {
        private val done = CountDownLatch(1); private val answer = AtomicReference<Result<JSONObject>>()
        private val cancelled = AtomicBoolean(false); private val handler = field<Handler>(audio, "worker")
        private val command = Runnable { try { if (!cancelled.get()) answer.set(runCatching { nativeSnapshot(audio) }) } finally { done.countDown() } }
        fun post() { check(handler.post(command)) }
        fun await(maximum: Long = 3000): JSONObject {
            if (!done.await(minOf(maximum, 3000L, remaining()).coerceAtLeast(1), TimeUnit.MILLISECONDS)) {
                cancelled.set(true); handler.removeCallbacks(command); throw Inconclusive("Native pause ACK read timed out")
            }
            return requireNotNull(answer.get()).getOrThrow()
        }
    }

    private fun awaitPauseSettled(audio: GameAudioPlayer, initial: JSONObject): JSONObject {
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
            current = AudioRead(audio).also { it.post() }.await(budget)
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
    private fun nativeSnapshot(audio: GameAudioPlayer): JSONObject {
        check(Looper.myLooper() == field<Handler>(audio, "worker").looper)
        val media = requireNotNull(field<MediaPlayer?>(audio, "player"))
        val begin = System.nanoTime(); val stamp = media.timestamp
        return JSONObject().put("uptime_ms", SystemClock.uptimeMillis()).put("system_nanos", System.nanoTime())
            .put("native_player_identity", System.identityHashCode(media)).put("native_playing", media.isPlaying)
            .put("native_position_ms", media.currentPosition).put("transport_state", audio.state.name)
            .put("timestamp_read_begin_ns", begin).put("native_timestamp", stamp?.let {
                JSONObject().put("anchor_media_us", it.anchorMediaTimeUs).put("anchor_system_ns", it.anchorSystemNanoTime).put("rate", it.mediaClockRate)
            } ?: JSONObject.NULL).put("published_clock", clockSnapshot(audio))
            .put("pause_acknowledgement", audio.pauseAcknowledgement?.let {
                JSONObject().put("request_id", it.requestId).put("requested_seconds", it.requestedSeconds).put("actual_seconds", it.actualSeconds)
            } ?: JSONObject.NULL).put("snapshot_finished_system_nanos", System.nanoTime())
    }
    private fun clockSnapshot(audio: GameAudioPlayer): JSONObject {
        val clock = field<Any>(audio, "clock") // One immutable reference, preserved as phase-specific evidence.
        return JSONObject().put("epoch", field<Long>(clock, "epoch")).put("media_seconds", field<Double>(clock, "mediaSeconds"))
            .put("system_nanos", field<Long>(clock, "systemNanos")).put("sampled_nanos", field<Long>(clock, "sampledNanos"))
            .put("rate", field<Double>(clock, "rate"))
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
        val charts = Difficulty.entries.associateWith { level -> Chart(10.0, level, fingerprint, "pause-boundary-fixture-v1", 0, null,
            listOf(Stage(0, 0.0, 10.0)), listOf(Note(NOTE_TIME, 0, 0), Note(4.50, 1, 0))) }
        chart = charts.getValue(Difficulty.NORMAL)
        val dir = File(context.filesDir, "songs/$songId"); check(!dir.exists() && dir.mkdir()); fixture = dir
        charts.values.forEach { value -> val file = File(context.filesDir, "records/" + ScoreStore.identity(value) + ".json")
            check(recordPaths(file).none(File::exists)); recordFiles += file }
        val audio = File(dir, "audio.source"); writeWave(audio)
        val document = File(dir, "song.json")
        document.writeText(JSONObject().put("schemaVersion", 1).put("id", songId).put("title", "Pause boundary $songId")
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
    }
    private fun rememberIfOwned(a: Activity) {
        if (a !is GameActivity || a.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) != songId) return
        activities += a; workers += field<ExecutorService>(a, "worker")
        field<GameAudioPlayer?>(a, "player")?.let { audioThreads += field<Thread>(it, "thread") }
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
    private fun announce() = instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPause boundary evidence: " + evidence.absolutePath + "\n") })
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
