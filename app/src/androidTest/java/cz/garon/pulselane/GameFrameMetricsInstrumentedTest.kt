package cz.garon.pulselane

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.view.Choreographer
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Judgement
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
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.sin

/** Opt-in diagnostic, not a device FPS acceptance test. No production state/clock writes. */
@RunWith(AndroidJUnit4::class)
class GameFrameMetricsInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val main = Handler(Looper.getMainLooper())
    private val songId = UUID.randomUUID().toString()
    private val activities = linkedSetOf<GameActivity>() // Owned references; accessed only on main.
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
    private var collector: Collector? = null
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

    @Test fun nativeSparseDenseFrameBaseline() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Frame measurement requires the explicitly owned silent AVD",
            args.getString("silentAudioTests") == "true" && args.getString("frameMetricsQa") == "true")
        check(Build.VERSION.SDK_INT == 35) { "This registered baseline targets API35 only" }
        val owner = requireNotNull(args.getString("frameMetricsOwnerToken"))
        require(owner.matches(Regex("[a-f0-9]{32}")))
        evidence = File(context.cacheDir, "frame-metrics-evidence-${UUID.randomUUID()}").apply { check(mkdir()) }
        report = JSONObject().put("schema_version", 2).put("owner_token", owner).put("status", "running")
            .put("measurement_complete", false).put("fixture_song_id", songId)
            .put("scope", "One instrumented API35 AVD run, manual 20s chart; no phone, physical presentation, touch-latency or FPS acceptance claim")
            .put("bounds", JSONObject().put("sample_cap_each", CAP).put("observation_ms_after_launch", 55_000)
                .put("runner_instrumentation_timeout_seconds", 120).put("collector_cleanup_ms", 5_000))
            .put("cleanup", JSONObject()).put("limitations", JSONArray(listOf(
                "Choreographer/FrameMetrics observation adds overhead; samples are not independent experiments",
                "Display refreshRate is the observed Android mode, not independently measured presentation",
                "Listener drops and unmatched observations are reported, never converted to app jank",
                "A single actual tap covers one score/HUD update, not sustained human input",
                "GC/memory counters cover the instrumented app process and the countdown/playback capture span")))
        publish(); announce()
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val hadCalibration = prefs.contains("calibration_ms")
        val oldCalibration = prefs.getInt("calibration_ms", 0)
        report.put("calibration_before", JSONObject().put("present", hadCalibration).put("value_ms", oldCalibration))
        publish()
        var settingsTouched = false
        var lifecycleRegistered = false
        var fatal: Throwable? = null
        val app = context.applicationContext as Application
        try {
            prepareFixture()
            settingsTouched = true // A failed settings action must still restore the previous value.
            setZeroCalibration()
            mainCall { app.registerActivityLifecycleCallbacks(lifecycle); lifecycleRegistered = true }
            scenario = ActivityScenario.launch(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, songId)
                .putExtra(GameActivity.EXTRA_MAP_SET_ID, "original")
                .putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.EXTREME.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            deadline = SystemClock.elapsedRealtime() + 55_000
            awaitGame("initial controls") { mode(it) in setOf("COUNTDOWN", "PLAYING", "PAUSED", "RESULTS") }
            restartThroughUi()
            awaitGame("fresh measured countdown") {
                mode(it) == "COUNTDOWN" && field<Long>(it, "countdownEnd") > SystemClock.uptimeMillis() + 1_000
            }
            // Allocate buffers before the memory baseline. All references are from the fresh UI run.
            val capture = onGame { activity ->
                check(field<Chart>(activity, "chart").toCanonicalJson() == chart.toCanonicalJson())
                check(field<Double>(activity, "calibrationSeconds") == 0.0)
                Collector(activity, requireNotNull(field<GameAudioPlayer?>(activity, "player")),
                    requireNotNull(field<HoldGame?>(activity, "game")), activity.findViewById(R.id.game_field))
            }.also { collector = it }
            report.put("memory_before", memorySnapshot())
            mainCall { capture.start() }
            awaitLatch(capture.started, "actual native playback", 10_000)
            capture.failure.get()?.let { throw it }
            report.put("native_audio", nativeSnapshot(capture.audio))
            injectKnownTap(capture)
            awaitLatch(capture.finished, "20-second native EOF", remaining())
            capture.failure.get()?.let { throw it }
            capture.stop()
            report.getJSONObject("cleanup").put("collector_closed", true)
            report.put("memory_after", memorySnapshot())
            report.put("memory_delta", memoryDelta(report.getJSONObject("memory_before"), report.getJSONObject("memory_after")))
            writeSamplesAndSummary(capture)
            val reasons = report.getJSONArray("incomplete_reasons")
            if (reasons.length() != 0) throw Inconclusive("Incomplete frame baseline: $reasons")
            report.put("measurement_complete", true).put("status", "passed")
        } catch (error: Throwable) {
            fatal = error
            report.put("status", if (error is Inconclusive) "inconclusive" else "failed")
                .put("error", "${error.javaClass.simpleName}: ${error.message}")
        } finally {
            // Cleanup has independent budgets after the measured observation deadline.
            deadline = Long.MAX_VALUE
            fun clean(name: String, action: () -> Unit) {
                try { action(); report.getJSONObject("cleanup").put(name, true) }
                catch (error: Throwable) {
                    report.getJSONObject("cleanup").put(name, false).put("${name}_error", error.toString())
                    report.put("status", "failed")
                    if (fatal == null) fatal = error
                }
            }
            clean("collector_closed") { collector?.stop() }
            clean("activities_audio_workers_closed") { closeOwnedActivities() }
            clean("lifecycle_removed") { mainCall { if (lifecycleRegistered) app.unregisterActivityLifecycleCallbacks(lifecycle) } }
            clean("calibration_restored") {
                if (settingsTouched) {
                    val editor = prefs.edit()
                    if (hadCalibration) editor.putInt("calibration_ms", oldCalibration) else editor.remove("calibration_ms")
                    check(editor.commit())
                    check(prefs.contains("calibration_ms") == hadCalibration && prefs.getInt("calibration_ms", 0) == oldCalibration)
                }
            }
            // Partial samples are safe to serialize only after both observer threads have stopped.
            if (collector?.closed == true && !report.has("samples")) clean("partial_evidence_written") {
                writeSamplesAndSummary(requireNotNull(collector))
            }
            if (report.getJSONObject("cleanup").optBoolean("activities_audio_workers_closed") &&
                report.getJSONObject("cleanup").optBoolean("collector_closed")) {
                clean("owned_records_removed") { recordFiles.forEach { AtomicFile(it).delete(); check(recordPaths(it).none(File::exists)) } }
                clean("owned_fixture_removed") {
                    fixture?.let { dir ->
                        check(dir.canonicalFile == File(context.filesDir.canonicalFile, "songs/$songId"))
                        check(dir.deleteRecursively() && !dir.exists())
                    }
                }
            }
            publish(); announce()
        }
        if (report.getString("status") != "passed") throw AssertionError(
            "${report.getString("status").uppercase()}: frame evidence ${evidence.absolutePath}", fatal)
    }

    private fun prepareFixture() {
        SongRepository(context) // Establish normal library directories without importing/analyzing.
        val fingerprint = sha(songId.toByteArray())
        val stages = List(5) { Stage(it, it * 4.0, (it + 1) * 4.0) }
        val notes = listOf(2.0, 4.0, 6.0, 8.0).mapIndexed { i, t -> Note(t, i % 3, (t / 4).toInt()) } +
            (0..32).flatMap { k ->
                val t = 10 + .25 * k
                (if (k % 4 == 0) listOf(0, 2) else listOf(k % 3)).map { Note(t, it, (t / 4).toInt()) }
            }
        val charts = Difficulty.entries.associateWith { level ->
            Chart(20.0, level, fingerprint, "frame-metrics-fixture-v1", 0, null, stages, notes)
        }
        chart = charts.getValue(Difficulty.EXTREME)
        check(chart.notes.single { it.timeSeconds == TAP_TIME }.lane == 0)
        val dir = File(context.filesDir, "songs/$songId")
        check(!dir.exists() && dir.mkdir()); fixture = dir
        charts.values.forEach { map ->
            val file = File(context.filesDir, "records/${ScoreStore.identity(map)}.json")
            check(recordPaths(file).none(File::exists)); recordFiles += file
        }
        val audio = File(dir, "audio.source")
        writeWave(audio, notes.map { it.timeSeconds }.distinct())
        val analysis = JSONObject().put("durationSeconds", 20.0).put("sampleRate", 22050)
            .put("fingerprint", fingerprint).put("estimatedBpm", JSONObject.NULL).put("analysisVersion", "manual-frame-fixture-v1")
            .put("onsets", JSONArray().apply { notes.map { it.timeSeconds }.distinct().forEach {
                put(JSONObject().put("timeSeconds", it).put("strength", 1.0))
            } }).put("boundaryCandidates", JSONArray())
        val document = File(dir, "song.json")
        document.writeText(JSONObject().put("schemaVersion", 1).put("id", songId).put("title", "Frame baseline $songId")
            .put("createdAt", System.currentTimeMillis()).put("isDemo", false).put("analysis", analysis)
            .put("charts", JSONObject().apply { charts.forEach { (level, map) -> put(level.name, JSONObject(map.toCanonicalJson())) } }).toString())
        check(SongRepository(context).get(songId, "original").charts.getValue(Difficulty.EXTREME) == chart)
        ui = GameTestUi(songId)
        report.put("fixture", JSONObject().put("audio_sha256", sha(audio.readBytes())).put("document_sha256", sha(document.readBytes()))
            .put("chart_sha256", sha(chart.toCanonicalJson().toByteArray())).put("chart", JSONObject(chart.toCanonicalJson()))
            .put("manual_timing", true).put("analyzer_used", false).put("fingerprint_scope", "UUID-derived fixture identity; not a canonical PCM hash"))
    }

    private fun setZeroCalibration() {
        // A frame probe needs zero calibration, not another library load when it is already zero.
        // The measured GameActivity's actual calibrationSeconds is independently checked below.
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (prefs.getInt("calibration_ms", 0) == 0) {
            report.put("calibration_setup", "already_zero_no_settings_activity")
            return
        }
        report.put("calibration_setup", "settings_ui")
        settingsScenario = ActivityScenario.launch(MainActivity::class.java)
        settingsScenario!!.onActivity { activity ->
            settingsWorker = field(activity, "background")
            val bar = findCalibration(activity.window.decorView) ?: error("Calibration settings control missing")
            val arguments = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 250f) }
            // Setting an unchanged SeekBar value can correctly return false. Existing zero is valid.
            if (bar.progress != 250) check(bar.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, arguments))
            check(bar.progress == 250)
        }
        // The library scan does not react to shutdownNow mid-parse. Wait for its real UI
        // acknowledgement before closing, so teardown is not racing unrelated startup work.
        val readyBy = SystemClock.elapsedRealtime() + 20_000
        var libraryIdle = false
        while (!libraryIdle && SystemClock.elapsedRealtime() < readyBy) {
            settingsScenario!!.onActivity { activity -> libraryIdle = !field<Boolean>(activity, "libraryLoading") }
            if (!libraryIdle) SystemClock.sleep(20)
        }
        check(libraryIdle) { "Settings library did not finish within the 20s preparation budget" }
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

    private fun injectKnownTap(capture: Collector) {
        // Native clock reads occur off main. Input delivery uses the real Android input queue;
        // no event is backdated to an ideal hit time and no Activity/session method is replaced.
        while (true) {
            capture.failure.get()?.let { throw it }
            remaining()
            val time = capture.audio.positionAtEventTime(SystemClock.uptimeMillis())
            if (time >= TAP_TIME - .10) break
            SystemClock.sleep(if (time < TAP_TIME - .30) 50 else 5)
        }
        val point = onGame { activity ->
            check(activity === capture.activity && activity.playbackActive && activity.hasWindowFocus())
            check(fullyVisible(capture.view) && capture.view.acceptsInput)
            check(capture.game.headJudgementAt(capture.tapIndex) == null && capture.game.score == 0 && capture.game.strayTapCount == 0)
            IntArray(2).also(capture.view::getLocationOnScreen).let {
                floatArrayOf(it[0] + capture.view.width / 6f, it[1] + capture.view.height * .8f)
            }
        }
        while (capture.audio.positionAtEventTime(SystemClock.uptimeMillis()) < TAP_TIME) {
            remaining(); SystemClock.sleep(2)
        }
        val down = SystemClock.uptimeMillis()
        val audioTime = capture.audio.positionAtEventTime(down)
        if (audioTime > TAP_TIME + .080) throw Inconclusive("Current-time tap scheduling exceeded80ms; no synthetic timestamp correction")
        check(capture.audio.state == GameAudioPlayer.State.PLAYING)
        val input = JSONObject().put("target_seconds", TAP_TIME).put("event_audio_seconds", audioTime)
            .put("down_uptime_ms", down).put("x_screen", point[0]).put("y_screen", point[1])
            .put("path", "UiAutomation.injectInputEvent(sync=false), current uptime, touchscreen DOWN/UP")
        report.put("input_dispatch", input)
        try {
            val event = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, point[0], point[1], 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { check(instrumentation.uiAutomation.injectInputEvent(event, false)) } finally { event.recycle() }
            input.put("down_accepted", true)
        } finally {
            // Release the pointer even if DOWN's Binder call reports a failure after enqueueing.
            val up = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(down, up, MotionEvent.ACTION_UP, point[0], point[1], 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { check(instrumentation.uiAutomation.injectInputEvent(event, false)); input.put("up_accepted", true).put("up_uptime_ms", up) }
            finally { event.recycle() }
        }
    }

    private inner class Collector(
        val activity: GameActivity, val audio: GameAudioPlayer, val game: HoldGame, val view: GameView,
    ) : Window.OnFrameMetricsAvailableListener, Choreographer.FrameCallback, DisplayManager.DisplayListener {
        val tapIndex = chart.notes.indexOfFirst { it.timeSeconds == TAP_TIME }
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        private val thread = HandlerThread("frame-metrics-$songId")
        private var metricsHandler: Handler? = null
        private val displayManager = context.getSystemService(DisplayManager::class.java)
        private val display = requireNotNull(view.display)
        private val choreographer = Choreographer.getInstance() // Constructed on main.
        private var sampling = false
        private var installedWindow = false
        private var installedDisplay = false
        private var observedMode = display.mode.modeId
        private var observedRate = display.refreshRate.toDouble()
        private var seenPlaying = false
        private var seenCompleted = false
        var modeChanged = false; private set
        var closed = false; private set
        var frameCount = 0; private set // Only main writes frame arrays/counters.
        var frameOverflow = 0; private set
        var metricsCount = 0; private set // Only dedicated metrics thread writes metrics arrays/counters.
        var metricsOverflow = 0; private set
        var droppedReports = 0L; private set
        val frameNs = LongArray(CAP)
        val callbackNs = LongArray(CAP)
        val audioSeconds = DoubleArray(CAP)
        val playing = BooleanArray(CAP)
        val refreshRate = DoubleArray(CAP)
        val modeIds = IntArray(CAP)
        val metrics = Array(METRIC_IDS.size) { LongArray(CAP) }
        val receivedNs = LongArray(CAP)
        val droppedSince = IntArray(CAP)
        var hit: JSONObject? = null; private set
        val environment = JSONObject().put("sdk_int", Build.VERSION.SDK_INT).put("build_fingerprint", Build.FINGERPRINT)
            .put("model", Build.MODEL).put("display_id", display.displayId).put("mode_id_start", observedMode)
            .put("refresh_rate_hz_start", observedRate).put("width", view.rootView.width).put("height", view.rootView.height)
            .put("density_dpi", context.resources.displayMetrics.densityDpi).put("hardware_accelerated", view.isHardwareAccelerated)

        fun start() {
            check(Looper.myLooper() == Looper.getMainLooper() && !sampling && !closed)
            if (mode(activity) != "COUNTDOWN" || audio.state != GameAudioPlayer.State.READY ||
                field<Long>(activity, "countdownEnd") <= SystemClock.uptimeMillis())
                throw Inconclusive("Observer setup missed the fresh countdown; no partial start is accepted")
            check(view.isHardwareAccelerated && observedRate.isFinite() && observedRate > 0)
            check(game.headJudgementAt(tapIndex) == null && game.score == 0 && game.strayTapCount == 0)
            thread.start()
            val handler = Handler(thread.looper); metricsHandler = handler
            activity.window.addOnFrameMetricsAvailableListener(this, handler); installedWindow = true
            displayManager.registerDisplayListener(this, main); installedDisplay = true
            sampling = true
            choreographer.postFrameCallback(this)
        }

        override fun onFrameMetricsAvailable(window: Window, value: FrameMetrics, dropCountSinceLastInvocation: Int) {
            // FrameMetrics is reused by Android: retain primitives only, no allocation/logging/I/O.
            droppedReports += dropCountSinceLastInvocation.toLong()
            if (metricsCount >= CAP) { metricsOverflow++; return }
            val i = metricsCount++
            for (column in METRIC_IDS.indices) metrics[column][i] = value.getMetric(METRIC_IDS[column])
            receivedNs[i] = System.nanoTime()
            droppedSince[i] = dropCountSinceLastInvocation
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!sampling) return
            try {
                val active = activity.playbackActive
                val time = audio.positionSeconds()
                if (frameCount < CAP) {
                    val i = frameCount++
                    frameNs[i] = frameTimeNanos; callbackNs[i] = System.nanoTime(); audioSeconds[i] = time
                    playing[i] = active; refreshRate[i] = observedRate; modeIds[i] = observedMode
                } else frameOverflow++
                if (active) {
                    if (!activity.hasWindowFocus()) throw Inconclusive("Game lost input focus during capture")
                    seenPlaying = true; started.countDown()
                } else if (seenPlaying && audio.state != GameAudioPlayer.State.COMPLETED) {
                    throw Inconclusive("Native playback was interrupted during capture")
                }
                if (hit == null) game.headJudgementAt(tapIndex)?.let { judgement ->
                    check(judgement != Judgement.MISS && game.strayTapCount == 0) { "The actual input did not correctly hit its known note" }
                    // Earlier unresolved groups can delay chronological score publication.
                    // Observe the application's later advance; never force a session commit.
                    if (game.score > 0) hit = JSONObject().put("note_index", tapIndex).put("note_seconds", TAP_TIME)
                        .put("observed_audio_seconds", time).put("judgement", judgement.name)
                        .put("score_before", 0).put("score_after", game.score).put("stray_before", 0).put("stray_after", game.strayTapCount)
                }
                if (seenPlaying && audio.state == GameAudioPlayer.State.COMPLETED) {
                    seenCompleted = true; sampling = false; finished.countDown(); return
                }
                choreographer.postFrameCallback(this)
            } catch (error: Throwable) {
                failure.compareAndSet(null, error); sampling = false; started.countDown(); finished.countDown()
            }
        }

        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) { if (displayId == display.displayId) modeChanged = true }
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != display.displayId) return
            val nextMode = display.mode.modeId
            val nextRate = display.refreshRate.toDouble()
            if (nextMode != observedMode || nextRate != observedRate) modeChanged = true
            observedMode = nextMode; observedRate = nextRate
        }

        fun stop() {
            if (closed) return
            val end = SystemClock.elapsedRealtime() + 5_000
            mainCall((end - SystemClock.elapsedRealtime()).coerceAtLeast(1)) {
                sampling = false; choreographer.removeFrameCallback(this)
                if (installedWindow) { activity.window.removeOnFrameMetricsAvailableListener(this); installedWindow = false }
                if (installedDisplay) { displayManager.unregisterDisplayListener(this); installedDisplay = false }
                val endMode = display.mode.modeId; val endRate = display.refreshRate.toDouble()
                if (endMode != observedMode || endRate != observedRate) modeChanged = true
                environment.put("mode_id_end", endMode).put("refresh_rate_hz_end", endRate)
                    .put("native_completed", seenCompleted).put("native_playback_observed", seenPlaying)
            }
            if (thread.isAlive) {
                thread.quitSafely()
                val left = end - SystemClock.elapsedRealtime()
                check(left > 0) { "Observer shutdown exhausted its5s budget" }
                thread.join(left)
                check(!thread.isAlive) { "FrameMetrics handler did not terminate" }
            }
            closed = true // Cross-thread reads below are now protected by main latch and Thread.join.
        }
    }

    private fun writeSamplesAndSummary(c: Collector) {
        check(c.closed)
        val frames = JSONArray()
        repeat(c.frameCount) { i -> frames.put(JSONArray(listOf(c.frameNs[i], c.callbackNs[i], c.audioSeconds[i], c.playing[i], c.refreshRate[i], c.modeIds[i]))) }
        val metricRows = JSONArray()
        repeat(c.metricsCount) { i -> metricRows.put(JSONArray().apply {
            c.metrics.forEach { put(it[i]) }; put(c.receivedNs[i]); put(c.droppedSince[i])
        }) }
        val raw = JSONObject().put("schema_version", 2).put("owner_token", report.getString("owner_token")).put("fixture_song_id", songId)
            .put("frame_columns", JSONArray(listOf("frame_time_ns", "callback_ns", "audio_seconds", "playback_active", "refresh_rate_hz", "mode_id")))
            .put("metric_columns", JSONArray(METRIC_NAMES.toList() + listOf("received_ns", "dropped_since_last")))
            .put("frames", frames).put("metrics", metricRows)
        val file = File(evidence, "samples.json")
        file.writeText(raw.toString())
        report.put("samples", JSONObject().put("file", file.name).put("bytes", file.length()).put("sha256", sha(file.readBytes())))
            .put("environment", c.environment).put("input_result", c.hit ?: JSONObject.NULL)
        val reasons = JSONArray()
        if (!c.environment.optBoolean("native_completed")) reasons.put("Native20s playback did not complete")
        if (c.hit == null) reasons.put("No correctly scored actual input")
        if (c.modeChanged) reasons.put("Display mode/refresh changed")
        if (c.frameOverflow != 0 || c.metricsOverflow != 0) reasons.put("Fixed sample capacity exceeded")
        if (c.droppedReports != 0L) reasons.put("FrameMetrics observer reports were dropped; distributions are censored")
        val frameIndex = HashMap<Long, Int>(c.frameCount)
        val ambiguousFrameTimes = HashSet<Long>()
        var duplicateFrameTimes = 0
        repeat(c.frameCount) { i -> if (frameIndex.put(c.frameNs[i], i) != null) {
            duplicateFrameTimes++; ambiguousFrameTimes += c.frameNs[i]
        } }
        val perFrame = Array(c.frameCount) { mutableListOf<Int>() }
        var unmatchedMetrics = 0
        repeat(c.metricsCount) { i ->
            val match = frameIndex[c.metrics[0][i]]
            if (match == null) unmatchedMetrics++ else perFrame[match].add(i)
        }
        if (duplicateFrameTimes != 0) reasons.put("Duplicate Choreographer timestamps prevent an unambiguous join")
        // Whole-playback diagnostics, including first-draw frames; the existing cohorts below
        // keep their original filtering. Optional missing values never remove a top-TOTAL row.
        val topCandidates = (0 until c.frameCount).filter { index ->
            c.playing[index] && c.frameNs[index] !in ambiguousFrameTimes && perFrame[index].size == 1 &&
                c.metrics[1][perFrame[index].single()] >= 0
        }.sortedWith(compareByDescending<Int> { c.metrics[1][perFrame[it].single()] }.thenBy { c.frameNs[it] })
        report.put("top_total_playback_candidate_count", topCandidates.size)
            .put("top_total_playback_frames", JSONArray().apply { topCandidates.take(10).forEach { index ->
                val row = perFrame[index].single()
                put(JSONObject().put("frame_index", index).put("metric_index", row).put("audio_seconds", c.audioSeconds[index])
                    .put("metrics", JSONObject().apply { METRIC_NAMES.indices.forEach { col -> put(METRIC_NAMES[col], c.metrics[col][row]) } })
                    .put("available", JSONObject().apply { METRIC_NAMES.indices.forEach { col -> put(METRIC_NAMES[col], c.metrics[col][row] >= 0) } }))
            } })
        report.put("observations", JSONObject().put("choreographer_frames", c.frameCount).put("frame_metrics_reports", c.metricsCount)
            .put("frame_overflow", c.frameOverflow).put("metrics_overflow", c.metricsOverflow).put("dropped_reports", c.droppedReports)
            .put("unmatched_metrics_all_phases", unmatchedMetrics).put("duplicate_choreographer_timestamps", duplicateFrameTimes)
            .put("unavailable_by_metric_all_phases", JSONObject().apply { METRIC_NAMES.indices.forEach { col ->
                put(METRIC_NAMES[col], (0 until c.metricsCount).count { c.metrics[col][it] < 0 })
            } }))
        if ((0 until c.metricsCount).any { c.metrics[0][it] < 0 }) reasons.put("Unavailable VSYNC cannot be assigned to a measured or excluded phase")
        val windows = JSONArray()
        for ((name, bounds) in listOf("sparse" to (2.0 to 8.0), "dense" to (12.0 to 18.0))) {
            val indices = (0 until c.frameCount).filter { c.playing[it] && c.audioSeconds[it] >= bounds.first && c.audioSeconds[it] < bounds.second }
            var noMatch = 0; var multiple = 0; var firstDraw = 0; var unavailable = 0
            val rows = ArrayList<Int>()
            indices.forEach { index ->
                val matches = perFrame[index]
                when {
                    matches.isEmpty() -> noMatch++
                    matches.size != 1 -> multiple++
                    c.metrics[5][matches.single()] == 1L -> firstDraw++
                    c.metrics[5][matches.single()] != 0L -> unavailable++
                    else -> rows += matches.single()
                }
            }
            val durations = JSONObject()
            for (column in 1..4) {
                val available = rows.map { c.metrics[column][it] }.filter { it >= 0 }
                unavailable += rows.size - available.size
                durations.put(METRIC_NAMES[column].removeSuffix("_ns"), percentiles(available, 1e6))
            }
            val additionalDurations = JSONObject()
            for (column in 7..10) {
                val available = rows.map { c.metrics[column][it] }.filter { it >= 0 }
                additionalDurations.put(METRIC_NAMES[column].removeSuffix("_ns"), percentiles(available, 1e6))
            }
            val totalRows = rows.filter { c.metrics[1][it] >= 0 }
            val overruns = totalRows.count { row ->
                val index = requireNotNull(frameIndex[c.metrics[0][row]])
                c.metrics[1][row] > 1e9 / c.refreshRate[index]
            }
            val deadlineRows = rows.filter { c.metrics[6][it] > 0 && c.metrics[1][it] >= 0 }
            val lateDeadlines = deadlineRows.count { c.metrics[1][it] >= c.metrics[6][it] }
            // Include intervals crossing a cohort boundary: a late callback must not hide a
            // long pause merely because its audio position has already passed the window end.
            val intervalPairs = (0 until c.frameCount - 1).map { it to it + 1 }.filter { (a, b) ->
                c.playing[a] && c.audioSeconds[a] < bounds.second && c.audioSeconds[b] > bounds.first
            }
            val intervals = intervalPairs.map { (a, b) -> c.frameNs[b] - c.frameNs[a] }.filter { it > 0 }
            val window = JSONObject().put("id", name).put("audio_range_half_open_seconds", JSONArray(listOf(bounds.first, bounds.second)))
                .put("choreographer_count", indices.size).put("retained_metrics_count", rows.size)
                .put("unmatched_choreographer", noMatch).put("ambiguous_metrics_join", multiple).put("first_draw_excluded", firstDraw)
                .put("unavailable_required_metric_values", unavailable).put("duration_ms", durations)
                .put("additional_duration_ms", additionalDurations)
                .put("unavailable_by_metric_in_joined_window", JSONObject().apply { METRIC_NAMES.indices.forEach { col ->
                    put(METRIC_NAMES[col], indices.sumOf { i -> perFrame[i].count { c.metrics[col][it] < 0 } })
                } })
                .put("choreographer_interval_ms", percentiles(intervals, 1e6))
                .put("interval_scope", "Consecutive observations whose audio-position span overlaps this window, including boundary-crossing gaps")
                .put("refresh_budget_available_count", totalRows.size)
                .put("refresh_budget_exceeded_count", overruns).put("refresh_budget_exceeded_fraction", fraction(overruns, totalRows.size))
                .put("deadline_available_count", deadlineRows.size).put("deadline_not_met_count", lateDeadlines)
                .put("deadline_not_met_fraction", fraction(lateDeadlines, deadlineRows.size))
                .put("observed_audio_first", indices.firstOrNull()?.let { c.audioSeconds[it] } ?: JSONObject.NULL)
                .put("observed_audio_last", indices.lastOrNull()?.let { c.audioSeconds[it] } ?: JSONObject.NULL)
            windows.put(window)
            // Completeness is not a speed target: even arbitrarily slow frames remain in the raw evidence.
            if (rows.isEmpty() || intervals.isEmpty() || noMatch != 0 || multiple != 0 || unavailable != 0) reasons.put("$name window lacks complete, unambiguous required observations")
        }
        report.put("windows", windows).put("incomplete_reasons", reasons)
    }

    private fun nativeSnapshot(audio: GameAudioPlayer): JSONObject {
        val handler = field<Handler>(audio, "worker")
        val done = CountDownLatch(1); val answer = AtomicReference<Result<JSONObject>>()
        val abandoned = AtomicBoolean(false)
        val command = Runnable {
            if (abandoned.get()) { done.countDown(); return@Runnable }
            try { answer.set(runCatching {
                val native = requireNotNull(field<MediaPlayer?>(audio, "player"))
                check(native.isPlaying && audio.state == GameAudioPlayer.State.PLAYING)
                val stamp = native.timestamp
                JSONObject().put("native_class", native.javaClass.name).put("is_playing", true)
                    .put("native_duration_ms", native.duration).put("native_position_ms", native.currentPosition)
                    .put("audio_timestamp_available", stamp != null).put("clock_rate", stamp?.mediaClockRate ?: JSONObject.NULL)
            }) } finally { done.countDown() }
        }
        check(handler.post(command))
        if (!done.await(minOf(3_000L, remaining()), TimeUnit.MILLISECONDS)) {
            abandoned.set(true); handler.removeCallbacks(command); throw Inconclusive("Native audio observation exceeded3s")
        }
        return requireNotNull(answer.get()).getOrThrow()
    }

    private fun memorySnapshot(): JSONObject {
        val stats = Debug.getRuntimeStats()
        val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        return JSONObject().put("elapsed_realtime_ms", SystemClock.elapsedRealtime()).put("total_pss_kib", memory.totalPss)
            .put("runtime", JSONObject().apply { GC_KEYS.forEach { put(it, stats[it]?.toLongOrNull() ?: JSONObject.NULL) } })
    }
    private fun memoryDelta(before: JSONObject, after: JSONObject) = JSONObject()
        .put("pss_kib", after.getLong("total_pss_kib") - before.getLong("total_pss_kib"))
        .put("runtime", JSONObject().apply { GC_KEYS.forEach { key ->
            val a = before.getJSONObject("runtime").opt(key); val b = after.getJSONObject("runtime").opt(key)
            put(key, if (a is Number && b is Number && b.toLong() >= a.toLong()) b.toLong() - a.toLong() else JSONObject.NULL)
        } })

    private fun percentiles(values: List<Long>, divisor: Double): JSONObject {
        val sorted = values.sorted()
        fun at(p: Double): Any = if (sorted.isEmpty()) JSONObject.NULL else sorted[(ceil(p * sorted.size).toInt() - 1).coerceAtLeast(0)] / divisor
        return JSONObject().put("n", sorted.size).put("p50", at(.50)).put("p95", at(.95)).put("p99", at(.99))
            .put("max", sorted.lastOrNull()?.let { it / divisor } ?: JSONObject.NULL)
    }
    private fun fraction(n: Int, d: Int): Any = if (d == 0) JSONObject.NULL else n.toDouble() / d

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
        (deadline - SystemClock.elapsedRealtime()).also { if (it <= 0) throw Inconclusive("55s shared observation deadline expired") }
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
    private fun publish() = File(evidence, "report.json").writeText(report.toString(2))
    private fun announce() = instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nFrame metrics evidence: ${evidence.absolutePath}\n") })
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun writeWave(file: File, pulses: List<Double>) {
        val rate = 22050; val samples = rate * 20
        val data = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(samples * 2)
        var pulse = -1
        repeat(samples) { i ->
            val time = i.toDouble() / rate
            while (pulse + 1 < pulses.size && pulses[pulse + 1] <= time) pulse++
            val age = if (pulse >= 0) time - pulses[pulse] else 1.0
            val value = if (age < .08) sin(2 * PI * 160 * age) * exp(-age * 55) * .35 else 0.0
            data.putShort((value * 32767).toInt().toShort())
        }
        file.writeBytes(data.array())
    }

    companion object {
        private const val CAP = 4096
        private const val TAP_TIME = 12.25
        private val METRIC_IDS = intArrayOf(FrameMetrics.VSYNC_TIMESTAMP, FrameMetrics.TOTAL_DURATION,
            FrameMetrics.DRAW_DURATION, FrameMetrics.LAYOUT_MEASURE_DURATION, FrameMetrics.INPUT_HANDLING_DURATION,
            FrameMetrics.FIRST_DRAW_FRAME, FrameMetrics.DEADLINE, FrameMetrics.UNKNOWN_DELAY_DURATION,
            FrameMetrics.ANIMATION_DURATION, FrameMetrics.SWAP_BUFFERS_DURATION, FrameMetrics.GPU_DURATION)
        private val METRIC_NAMES = arrayOf("vsync_ns", "total_duration_ns", "draw_duration_ns", "layout_measure_duration_ns",
            "input_handling_duration_ns", "first_draw", "deadline_ns", "unknown_delay_duration_ns", "animation_duration_ns",
            "swap_buffers_duration_ns", "gpu_duration_ns")
        private val GC_KEYS = listOf("art.gc.gc-count", "art.gc.gc-time", "art.gc.bytes-allocated", "art.gc.bytes-freed")
    }
}
