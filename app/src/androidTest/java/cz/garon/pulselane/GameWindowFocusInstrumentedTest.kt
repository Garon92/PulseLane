package cz.garon.pulselane

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage as LifecycleStage
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Judgement
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.HoldGame
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/** Opt-in PCM migration of the same SystemUI focus diagnostic; never inject lifecycle/focus callbacks. */
@RunWith(AndroidJUnit4::class)
class GameWindowFocusInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val main = Handler(Looper.getMainLooper())
    private val nonce = UUID.randomUUID()
    private val events = CopyOnWriteArrayList<JSONObject>()
    private val activities = linkedSetOf<GameActivity>() // Main thread only.
    private val workers = linkedSetOf<ExecutorService>()
    private val audioThreads = linkedSetOf<Thread>()
    private val audioPlayers = linkedSetOf<GameAudioPlayer>()
    private val cacheDirectories = linkedSetOf<File>()
    private val pauseCounts = IdentityHashMap<GameActivity, Int>()
    private val listeners = IdentityHashMap<GameActivity, ViewTreeObserver.OnWindowFocusChangeListener>()
    private var current: GameActivity? = null
    private var songId: String? = null
    private var record: File? = null
    private var source: File? = null
    private lateinit var ui: GameTestUi
    private lateinit var evidence: File
    private lateinit var report: JSONObject
    private lateinit var chart: Chart
    private var scenario: ActivityScenario<GameActivity>? = null
    private val phases = JSONArray()
    private val cleanup = JSONObject()

    private class Inconclusive(message: String) : RuntimeException("INCONCLUSIVE: $message")
    private data class Observation(val activity: GameActivity, val audio: GameAudioPlayer?,
        val pcm: PlayablePcmAudioFile?, val sourceView: PcmPlaybackSource?, val json: JSONObject)

    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, state: Bundle?) {
            if (!owned(activity)) return
            val game = activity as GameActivity
            remember(game)
            val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                remember(game)
                events += event(game, "window_focus").put("focused", focused).put("counts", counts(game))
            }
            listeners[game] = listener
            game.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            events += event(game, "created")
        }
        override fun onActivityResumed(activity: Activity) {
            if (owned(activity)) {
                val game = activity as GameActivity
                current = game; remember(game); events += event(game, "resumed")
            }
        }
        override fun onActivityPaused(activity: Activity) {
            if (owned(activity)) {
                val game = activity as GameActivity
                pauseCounts[game] = (pauseCounts[game] ?: 0) + 1
                events += event(game, "paused")
            }
        }
        override fun onActivityStarted(activity: Activity) { if (owned(activity)) events += event(activity as GameActivity, "started") }
        override fun onActivityStopped(activity: Activity) { if (owned(activity)) events += event(activity as GameActivity, "stopped") }
        override fun onActivityDestroyed(activity: Activity) { if (owned(activity)) events += event(activity as GameActivity, "destroyed") }
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    }

    @Test fun notificationPanelPausesPlayingAndCountdown() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("lifecycleQa") == "true" && args.getString("silentAudioTests") == "true") {
            "Lifecycle test requires an explicitly owned silent AVD; missing opt-in is not a pass"
        }
        val owner = requireNotNull(args.getString("lifecycleOwnerToken"))
        require(owner.matches(Regex("[0-9a-f]{32}")))
        evidence = File(context.cacheDir, "lifecycle-evidence-$nonce").apply { check(mkdir()) }
        report = JSONObject().put("schema_version", 1).put("status", "running").put("owner_token", owner)
            .put("scope", "notification panel in PLAYING and COUNTDOWN on a fully prepared PCM fixture; actual lifecycle/window callbacks and AudioTrack reads; PCM source must remain unstarted during initial countdown; no production state or clock mutation; streaming-owner behavior is outside this fixture")
            .put("operation_bounds", "main reads/actions5s; audio reads3s; phase waits bounded; UiAutomation Binder/launch/close use runner whole-instrumentation timeout300s")
            .put("phases", phases).put("cleanup", cleanup)
        announce(); writeReport()
        val application = context.applicationContext as Application
        var registered = false
        var fatal: Throwable? = null
        try {
            prepareFixture()
            onMain { application.registerActivityLifecycleCallbacks(callbacks); registered = true }
            scenario = ActivityScenario.launch(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, songId)
                .putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.NORMAL.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            awaitObservation("initial game controls", 20_000) {
                it.json.getBoolean("window_focus") && it.json.getString("mode") in setOf("COUNTDOWN", "PLAYING", "PAUSED", "RESULTS")
            }
            // Launch can return after a warm-up run. Both measured phases begin by real UI retry.
            for (phase in listOf("playing", "countdown")) runPhase(phase)
            val statuses = (0 until phases.length()).map { phases.getJSONObject(it).getString("status") }
            report.put("status", when {
                "failed" in statuses -> "failed"
                "inconclusive" in statuses -> "inconclusive"
                statuses == listOf("passed", "passed") -> "passed"
                else -> "inconclusive"
            })
        } catch (error: Throwable) {
            fatal = error
            report.put("status", if (error is Inconclusive) "inconclusive" else "failed")
                .put("error", "${error.javaClass.simpleName}: ${error.message}")
        } finally {
            fun clean(name: String, block: () -> Unit) {
                try { block(); cleanup.put(name, true) }
                catch (error: Throwable) {
                    cleanup.put(name, false).put("${name}_error", "${error.javaClass.simpleName}: ${error.message}")
                    report.put("status", "failed")
                    if (fatal == null) fatal = error
                }
            }
            clean("panel_closed") { closePanel() }
            clean("activities_and_audio_closed") { closeActivities() }
            clean("callbacks_removed") {
                onMain {
                    listeners.forEach { (activity, listener) ->
                        activity.window.decorView.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(listener)
                    }
                    if (registered) application.unregisterActivityLifecycleCallbacks(callbacks)
                }
            }
            if (cleanup.optBoolean("activities_and_audio_closed")) {
                clean("owned_record_removed") {
                    record?.let { AtomicFile(it).delete(); check(listOf(it, File(it.path + ".new"), File(it.path + ".bak")).none(File::exists)) }
                }
                clean("owned_fixture_removed") {
                    songId?.let { id ->
                        val dir = File(context.filesDir, "songs/$id")
                        check(dir.canonicalFile == File(context.filesDir.canonicalFile, "songs/$id"))
                        check(dir.deleteRecursively() && !dir.exists())
                    }
                    source?.let { check(it.delete() || !it.exists()) }
                }
            }
            writeReport(); announce()
        }
        if (report.getString("status") != "passed") throw AssertionError(
            "${report.getString("status").uppercase()}: lifecycle evidence ${evidence.absolutePath}", fatal)
    }

    private fun runPhase(name: String) {
        val preconditions = JSONObject()
        val assertions = JSONObject()
        val phase = JSONObject().put("id", name).put("status", "running")
            .put("preconditions", preconditions).put("assertions", assertions)
            .put("countdown_deadline_applies", name == "countdown")
        phases.put(phase); writeReport()
        var panelRequested = false
        try {
            restartThroughUi()
            awaitObservation("fresh measured countdown", 15_000) {
                it.json.getString("mode") == "COUNTDOWN" && it.json.getLong("countdown_end") > SystemClock.uptimeMillis() + 1_500
            }
            if (name == "playing") tapKnownNote(0, report, "control_tap")
            val before = observation()
            requireScenario(before.json.getBoolean("resumed") && before.json.getBoolean("window_focus"), "Game is not the resumed input target")
            requireScenario(before.json.getString("mode") == name.uppercase(), "Measured phase was overtaken before opening panel")
            preconditions.put("requested_phase_before", true)
            val audioBefore = audioSnapshot(before)
            phase.put("before", before.json).put("audio_before", audioBefore) // Preserve actual PCM preconditions even on failure.
            if (name == "playing") requireScenario(audioBefore.getBoolean("focus_held") && audioBefore.getBoolean("native_playing"), "No active held-focus playback before panel")
            else requireScenario(audioBefore.getString("state") == "ARMED" && audioBefore.getBoolean("native_playing") &&
                audioBefore.getBoolean("source_not_started") && audioBefore.getDouble("position_seconds") <= .03,
                "Initial PCM countdown did not retain unstarted SOURCE; actual zero PCM may play")
            preconditions.put("transport_precondition", true)
            val openedAt = SystemClock.uptimeMillis()
            panelRequested = true
            requireScenario(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS), "SystemUI refused notification panel action")
            val lost = awaitObservation("real window-focus loss", 5_000) { !it.json.getBoolean("window_focus") }
            phase.put("focus_lost", lost.json)
            validatePanelState(before, lost)
            val confirmed = awaitSystemUi(before, phase)
            phase.put("panel_confirmed", confirmed.json)
            preconditions.put("systemui_active", true)
            val lossEvent = events.firstOrNull { it.getString("kind") == "window_focus" &&
                !it.getBoolean("focused") && it.getInt("activity") == before.json.getInt("activity") && it.getLong("uptime_ms") >= openedAt }
                ?: throw Inconclusive("No actual window-focus callback for the measured panel")
            phase.put("focus_loss_callback", lossEvent)
            preconditions.put("actual_focus_loss_callback", true)
            if (name == "countdown") requireScenario(lossEvent.getLong("uptime_ms") < before.json.getLong("countdown_end"), "Panel took input focus only after countdown expired")
            preconditions.put("loss_before_countdown_end", true) // Not applicable to PLAYING; see countdown_deadline_applies.

            // Observe past a short pause-settlement interval and, for COUNTDOWN, past its original end.
            val observationEnd = if (name == "countdown") before.json.getLong("countdown_end") + 900 else SystemClock.uptimeMillis() + 1_200
            var latest = lost
            val samples = JSONArray()
            do {
                latest = observation(); validatePanelState(before, latest)
                samples.put(latest.json)
                SystemClock.sleep(50)
            } while (SystemClock.uptimeMillis() < observationEnd)
            val audioAfter = audioSnapshot(latest)
            phase.put("samples", samples).put("under_panel", latest.json).put("audio_under_panel", audioAfter)
            preconditions.put("same_resumed_without_onPause", true)
            if (interruptMessage(latest.json.getString("visible_text"))) throw Inconclusive("A different audio interruption paused the game; this does not prove the window-focus branch")
            preconditions.put("no_other_audio_interruption", true)
            if (latest.json.getString("mode") != "PAUSED" || audioAfter.getString("state") != "PAUSED" ||
                audioAfter.getBoolean("native_playing") || latest.json.getBoolean("accepts_input")) {
                // Positive current-code failure needs audio still held by this player, not another interruption.
                requireScenario(audioAfter.getBoolean("focus_held") && audioAfter.getBoolean("native_playing"), "Unsettled/other transport state; not a proven hidden-playback failure")
                capturePanel(name, phase)
                throw AssertionError("Game remained playable/running beneath SystemUI in $name")
            }
            assertions.put("auto_paused", true)
            check(sameCounts(lossEvent.getJSONObject("counts"), latest.json.getJSONObject("counts"))) { "Judgements changed after input focus was lost" }
            assertions.put("counts_frozen_since_focus_loss", true)
            SystemClock.sleep(600)
            val frozen = observation(); validatePanelState(before, frozen)
            val audioFrozen = audioSnapshot(frozen)
            phase.put("frozen", frozen.json).put("audio_frozen", audioFrozen)
            check(audioFrozen.getString("state") == "PAUSED" && !audioFrozen.getBoolean("native_playing"))
            check(abs(audioAfter.getDouble("position_seconds") - audioFrozen.getDouble("position_seconds")) <= .010)
            check(sameCounts(latest.json.getJSONObject("counts"), frozen.json.getJSONObject("counts")))
            assertions.put("audio_and_counts_frozen", true)
            closePanel(); panelRequested = false
            SystemClock.sleep(600)
            val returned = observation()
            val audioReturned = audioSnapshot(returned)
            phase.put("returned", returned.json).put("audio_returned", audioReturned)
            check(returned.json.getBoolean("resumed") && returned.json.getBoolean("window_focus"))
            check(returned.json.getString("mode") == "PAUSED" && audioReturned.getString("state") == "PAUSED") { "Focus gain resumed playback without user input" }
            check(sameCounts(frozen.json.getJSONObject("counts"), returned.json.getJSONObject("counts")))
            assertions.put("no_automatic_resume", true)
            onGame { click(it, it.findViewById(R.id.game_resume)) }
            val resumed = awaitObservation("explicit user resume", 10_000) { it.json.getString("mode") == "PLAYING" && it.json.getBoolean("playback_active") }
            check(resumed.json.getInt("run_number") == before.json.getInt("run_number"))
            check(resumed.json.getInt("session") == before.json.getInt("session"))
            check(resumed.pcm === before.pcm && resumed.sourceView === before.sourceView && resumed.audio === before.audio)
            assertions.put("same_pcm_owner_and_source_view", true)
            assertions.put("same_session_explicit_resume", true)
            tapKnownNote(if (name == "playing") 1 else 0, phase, "resume_tap")
            assertions.put("resumed_input_scored", true)
            phase.put("resumed", resumed.json).put("status", "passed")
        } catch (error: Throwable) {
            phase.put("status", if (error is Inconclusive) "inconclusive" else "failed")
                .put("error", "${error.javaClass.simpleName}: ${error.message}")
            if (panelRequested) runCatching { capturePanel(name, phase) }
                .onFailure { phase.put("capture_error", "${it.javaClass.simpleName}: ${it.message}") }
        } finally {
            if (panelRequested) runCatching { closePanel() }.onFailure {
                phase.put("status", "failed").put("panel_cleanup_error", "${it.javaClass.simpleName}: ${it.message}")
            }
            writeReport()
        }
    }

    private fun validatePanelState(before: Observation, now: Observation) {
        requireScenario(now.activity === before.activity && now.json.getBoolean("resumed") && !now.json.getBoolean("window_focus"), "Panel did not preserve the same RESUMED, unfocused Activity")
        requireScenario(now.json.getInt("pause_count") == before.json.getInt("pause_count"), "Actual onPause occurred; notification-only focus hypothesis is not reproduced")
        requireScenario(now.json.getInt("run_number") == before.json.getInt("run_number"), "Run changed while the panel was open")
    }

    private fun prepareFixture() {
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        source = File(context.cacheDir, "lifecycle-source-$nonce.wav").also(::writeWave)
        val imported = repository.importFile(requireNotNull(source), "Window focus fixture $nonce")
        check(imported.id !in existing) { "Fixture is not exclusive; never edit/remove an existing song" }
        songId = imported.id
        chart = imported.charts.getValue(Difficulty.NORMAL).copy(algorithmVersion = "window-focus-fixture-v1", estimatedBpm = null, window = null,
            stages = List(5) { Stage(it, it * 4.0, (it + 1) * 4.0) },
            notes = listOf(3.0, 5.0, 7.0, 9.0, 13.0, 17.0).mapIndexed { index, t -> Note(t, index % 3, (t / 4).toInt()) })
        check(abs(chart.durationSeconds - 20.0) < .01)
        val document = File(context.filesDir, "songs/${imported.id}/song.json")
        val json = JSONObject(document.readText())
        json.getJSONObject("charts").put(Difficulty.NORMAL.name, JSONObject(chart.toCanonicalJson()))
        // Keep this existing diagnostic on its prepared-PCM ownership contract.
        // Only the exclusive fixture is changed, before GameActivity reads it.
        json.remove("playback")
        document.writeText(json.toString()) // Only the closed, exclusive fixture, before any launch.
        val candidateRecord = File(context.filesDir, "records/${ScoreStore.identity(chart)}.json")
        check(listOf(candidateRecord, File(candidateRecord.path + ".new"), File(candidateRecord.path + ".bak")).none(File::exists))
        record = candidateRecord // Adopt cleanup ownership only after all three paths are absent.
        ui = GameTestUi(imported.id)
        report.put("fixture", JSONObject().put("song_id", songId).put("record_key", ScoreStore.identity(chart))
            .put("existing_song_ids", JSONArray(existing.sorted())).put("notes", JSONObject(chart.toCanonicalJson()).getJSONArray("notes")))
        report.put("calibration_ms", context.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("calibration_ms", 0).coerceIn(-250, 250))
            .put("settings_mutated", false)
    }

    private fun tapKnownNote(index: Int, destination: JSONObject, key: String) {
        awaitObservation("native playing", 10_000) { it.json.getBoolean("playback_active") }
        val calibration = report.getInt("calibration_ms") / 1000.0
        val note = chart.notes[index]
        val deadline = SystemClock.elapsedRealtime() + 8_000
        var dispatched: JSONObject? = null
        while (dispatched == null && SystemClock.elapsedRealtime() < deadline) {
            dispatched = onGame { activity ->
                requireScenario(SystemClock.elapsedRealtime() < deadline, "Real tap main dispatch exceeded original8s bound")
                val audio = requireNotNull(field<GameAudioPlayer?>(activity, "player"))
                val now = SystemClock.uptimeMillis()
                val time = audio.positionAtEventTime(now) - calibration
                if (!time.isFinite() || time < note.timeSeconds) JSONObject().put("waiting", true) else {
                    requireScenario(time <= note.timeSeconds + .080, "Real tap scheduling missed its window; no backdated event is allowed")
                    val game = requireNotNull(field<HoldGame?>(activity, "game"))
                    check(game.headJudgementAt(index) == null) { "Known note was already judged before the actual tap" }
                    val scoreBefore = game.score
                    val strayBefore = game.strayTapCount
                    val view = activity.findViewById<GameView>(R.id.game_field)
                    check(fullyVisible(view) && view.acceptsInput)
                    val origin = IntArray(2).also(view::getLocationInWindow)
                    val hitY = field<Float>(view, "hitY")
                    val hitX = GameView::class.java.getDeclaredMethod("xAt", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(view, note.lane + .5f, hitY) as Float
                    touch(activity, origin[0] + hitX, origin[1] + hitY, now)
                    val judgement = game.headJudgementAt(index)
                    JSONObject().put("note_index", index).put("note_time_seconds", note.timeSeconds)
                        .put("event_uptime_ms", now).put("dispatch_completed_uptime_ms", SystemClock.uptimeMillis())
                        .put("song_time", time).put("judgement_at_dispatch", judgement?.name ?: JSONObject.NULL)
                        .put("score_before", scoreBefore).put("stray_before", strayBefore)
                        .put("session_identity", System.identityHashCode(game)).put("facade_identity", System.identityHashCode(audio))
                        .put("clock_scope", "Preview schedules current MotionEvent; not an independent presentation/latency reference")
                }
            }.takeUnless { it.optBoolean("waiting", false) }
            if (dispatched == null) SystemClock.sleep(5)
        }
        val tap = dispatched ?: throw Inconclusive("Native transport never reached the real control tap")
        destination.put(key, tap)
        // PCM input mapping/commit is asynchronous; do not dispatch again or extend the original8s budget.
        while (SystemClock.elapsedRealtime() < deadline) {
            val committed = onGame { activity ->
                requireScenario(SystemClock.elapsedRealtime() < deadline, "PCM hit observation exceeded original8s bound")
                val audio = requireNotNull(field<GameAudioPlayer?>(activity, "player"))
                val game = requireNotNull(field<HoldGame?>(activity, "game"))
                check(System.identityHashCode(audio) == tap.getInt("facade_identity") &&
                    System.identityHashCode(game) == tap.getInt("session_identity") && !audio.attemptInvalid)
                val judgement = game.headJudgementAt(index)
                if (judgement == null) false else {
                    tap.put("commit_observed_uptime_ms", SystemClock.uptimeMillis()).put("judgement", judgement.name)
                        .put("score_after", game.score).put("stray_after", game.strayTapCount)
                    check(judgement != Judgement.MISS && game.score > tap.getInt("score_before") &&
                        game.strayTapCount == tap.getInt("stray_before")) {
                        "Actual tap on note$index did not produce a new hit/score without a stray"
                    }
                    true
                }
            }
            if (committed) return
            SystemClock.sleep(5)
        }
        throw Inconclusive("PCM control tap did not commit within the original8s bound")
    }

    private fun restartThroughUi() {
        val state = observation().json.getString("mode")
        if (state in setOf("COUNTDOWN", "PLAYING")) onGame { click(it, it.findViewById(R.id.game_pause)) }
        awaitObservation("retry control", 5_000) { it.json.getString("mode") in setOf("PAUSED", "RESULTS") }
        onGame { activity -> click(activity, activity.findViewById(if (field<Any>(activity, "mode").toString() == "RESULTS") R.id.result_retry else R.id.game_restart)) }
    }

    private fun observation(timeoutMs: Long = 5_000L): Observation = onMain(timeoutMs) {
        val activity = current ?: throw Inconclusive("No owned resumed GameActivity has been observed")
        remember(activity)
        val audio = field<GameAudioPlayer?>(activity, "player")
        val pcm = field<PlayablePcmAudioFile?>(activity, "preparedPcm")
        val sourceView = audio?.let { field<PcmPlaybackSource?>(it, "prepared") }
        val game = field<HoldGame?>(activity, "game")
        Observation(activity, audio, pcm, sourceView, event(activity, "observation")
            .put("resumed", ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(LifecycleStage.RESUMED).contains(activity))
            .put("window_focus", activity.hasWindowFocus()).put("pause_count", pauseCounts[activity] ?: 0)
            .put("foreground", field<Boolean>(activity, "foreground")).put("counts", counts(activity))
            .put("playback_active", activity.playbackActive)
            .put("cache_owner_identity", pcm?.let(System::identityHashCode) ?: JSONObject.NULL)
            .put("source_view_identity", sourceView?.let(System::identityHashCode) ?: JSONObject.NULL)
            .put("session", game?.let(System::identityHashCode) ?: 0).put("countdown_end", field<Long>(activity, "countdownEnd"))
            .put("accepts_input", activity.findViewById<GameView>(R.id.game_field).acceptsInput)
            .put("visible_text", visibleText(activity.window.decorView)))
    }

    private fun audioSnapshot(observed: Observation): JSONObject {
        val audio = requireNotNull(observed.audio)
        val pcm = requireNotNull(observed.pcm) // Owner captured on main, never looked up from an audio worker.
        val sourceView = requireNotNull(observed.sourceView)
        val deadline = SystemClock.elapsedRealtime() + 3_000
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<JSONObject>>()
        val worker = field<Handler>(audio, "worker")
        val abandoned = AtomicBoolean()
        val command = Runnable {
            if (abandoned.get()) { done.countDown(); return@Runnable }
            try { result.set(runCatching {
                val backend = requireNotNull(field<GuardedPcmAudioTrackPlayer?>(audio, "transport"))
                check(field<PcmPlaybackSource?>(audio, "prepared") === sourceView &&
                    field<PcmPlaybackSource>(backend, "pcm") === sourceView)
                check(sourceView.layout == pcm.layout && sourceView.frameCount == pcm.frameCount)
                val focusHeld = field<Boolean>(audio, "focusHeld")
                val nativeWorker = field<Handler>(backend, "worker")
                val guard = field<ReentrantLock>(backend, "guard")
                val nativeDone = CountDownLatch(1); val nativeResult = AtomicReference<Result<JSONObject>>()
                val nativeAbandoned = AtomicBoolean()
                val nativeCommand = Runnable {
                    if (abandoned.get() || nativeAbandoned.get()) { nativeDone.countDown(); return@Runnable }
                    try { nativeResult.set(runCatching { guard.withLock {
                        val track = requireNotNull(field<AudioTrack?>(backend, "track"))
                        val snapshot = backend.snapshot // Structural frame origin only, not a clock oracle.
                        val started = System.nanoTime()
                        val timestamp = AudioTimestamp()
                        val available = track.getTimestamp(timestamp)
                        val eventNanos = System.nanoTime()
                        val head = track.playbackHeadPosition.toLong() and 0xffffffffL
                        val rate = track.sampleRate
                        check(rate == pcm.sampleRate && track.playbackRate == rate)
                        val boundary = snapshot.firstSourceNativeFrame
                        val sourceAtHead = (snapshot.baseFrame.toDouble() + head - (boundary ?: 0L)) / rate
                        val timestampSource = if (available && boundary != null)
                            (snapshot.baseFrame.toDouble() + timestamp.framePosition - boundary) / rate +
                                (eventNanos - timestamp.nanoTime) / 1_000_000_000.0 else null
                        JSONObject().put("uptime_ms", SystemClock.uptimeMillis()).put("state", audio.state.name)
                            .put("focus_held", focusHeld).put("native_playing", track.playState == AudioTrack.PLAYSTATE_PLAYING)
                            .put("native_position_ms", (sourceAtHead * 1000).toInt()).put("position_seconds", sourceAtHead)
                            .put("position_scope", "Actual AudioTrack head plus exact source base/boundary; no facade/backend time estimate")
                            .put("native_read_begin_nanos", started).put("native_read_end_nanos", System.nanoTime())
                            .put("native_head_frames", head).put("native_rate_hz", rate)
                            .put("native_track_identity", System.identityHashCode(track)).put("backend_identity", System.identityHashCode(backend))
                            .put("cache_owner_identity", System.identityHashCode(pcm)).put("cache_directory", pcm.directory.name)
                            .put("cache_pcm_sha256", pcm.pcmSha256).put("source_view_identity", System.identityHashCode(sourceView))
                            .put("native_base_frame", snapshot.baseFrame).put("first_source_native_frame", boundary ?: JSONObject.NULL)
                            .put("timestamp_available", available).put("timestamp_frame", if (available) timestamp.framePosition else JSONObject.NULL)
                            .put("timestamp_nanos", if (available) timestamp.nanoTime else JSONObject.NULL)
                            .put("timestamp_event_nanos", eventNanos).put("timestamp_source_seconds", timestampSource ?: JSONObject.NULL)
                            .put("source_not_started", snapshot.baseFrame == 0L && boundary != null && head < boundary &&
                                timestampSource != null && timestampSource < 0.0)
                            .put("backend_state", snapshot.state.name).put("backend_health", snapshot.health.name)
                            .put("backend_epoch", snapshot.epoch).put("native_underruns", track.underrunCount)
                            .put("playback_start_uptime_ms", audio.playbackStartUptimeMillis)
                    } }) } finally { nativeDone.countDown() }
                }
                check(nativeWorker.post(nativeCommand))
                try {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0 || !nativeDone.await(remaining, TimeUnit.MILLISECONDS))
                        throw Inconclusive("Native audio observation exceeded shared3s")
                    requireNotNull(nativeResult.get()).getOrThrow()
                } finally { nativeAbandoned.set(true); nativeWorker.removeCallbacks(nativeCommand) }
            }) } finally { done.countDown() }
        }
        check(worker.post(command))
        try {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0 || !done.await(remaining, TimeUnit.MILLISECONDS)) throw Inconclusive("Audio observation exceeded3s")
            return requireNotNull(result.get()).getOrThrow()
        } finally { abandoned.set(true); worker.removeCallbacks(command) }
    }

    private fun awaitObservation(description: String, timeout: Long, predicate: (Observation) -> Boolean): Observation {
        val deadline = SystemClock.elapsedRealtime() + timeout
        var last: Observation? = null
        do { last = observation(); if (predicate(last)) return last; SystemClock.sleep(10) }
        while (SystemClock.elapsedRealtime() < deadline)
        throw Inconclusive("$description not reached; last=${last?.json}")
    }

    private fun activeWindowPackage(): String {
        val node = instrumentation.uiAutomation.rootInActiveWindow
        return try { node?.packageName?.toString().orEmpty() } finally { @Suppress("DEPRECATION") node?.recycle() }
    }

    private fun awaitSystemUi(before: Observation, phase: JSONObject): Observation {
        val deadline = SystemClock.elapsedRealtime() + 3_000
        val transitions = JSONArray()
        phase.put("panel_resolution", transitions)
        do {
            val first = observation(remaining(deadline))
            val sample = JSONObject().put("before", first.json)
            transitions.put(sample)
            validatePanelState(before, first)
            val activePackage = activeWindowPackage()
            phase.put("panel_package", activePackage)
            sample.put("active_package", activePackage).put("package_read_uptime_ms", SystemClock.uptimeMillis())
            val after = observation(remaining(deadline))
            sample.put("after", after.json)
            validatePanelState(before, after)
            if (activePackage == "com.android.systemui") return after
            SystemClock.sleep(minOf(20L, remaining(deadline)))
        } while (SystemClock.elapsedRealtime() < deadline)
        throw Inconclusive("Accessibility did not confirm active SystemUI within3s while the same resumed Activity lacked focus")
    }

    private fun closePanel() {
        val activity = onMain { current }
        if (activity == null || onMain { activity.isDestroyed }) return
        val attempts = report.optJSONArray("panel_close_attempts") ?: JSONArray().also { report.put("panel_close_attempts", it) }
        val attempt = JSONObject().put("started_uptime_ms", SystemClock.uptimeMillis())
            .put("resolution_budget_ms", 3_000).put("close_budget_ms", 3_000)
            .put("back_sent", false).put("status", "waiting_for_systemui_or_game")
        val samples = JSONArray()
        attempt.put("samples", samples); attempts.put(attempt)
        var deadline = SystemClock.elapsedRealtime() + 3_000
        var backSent = false
        do {
            val before = observation(remaining(deadline))
            check(before.activity === activity) { "Owned Activity changed during panel cleanup" }
            val sample = JSONObject().put("before", before.json)
            samples.put(sample)
            val activePackage = activeWindowPackage()
            sample.put("active_package", activePackage).put("package_read_uptime_ms", SystemClock.uptimeMillis())
            val after = observation(remaining(deadline))
            sample.put("after", after.json)
            check(after.activity === activity) { "Owned Activity changed during panel cleanup" }
            val focusedBefore = before.json.getBoolean("window_focus")
            val focusedAfter = after.json.getBoolean("window_focus")
            if (focusedBefore && focusedAfter && after.json.getBoolean("resumed") && activePackage == context.packageName) {
                attempt.put("closed", true).put("status", "closed").put("back_sent", backSent).put("finished_uptime_ms", SystemClock.uptimeMillis())
                return
            }
            if (!backSent && !focusedBefore && !focusedAfter && activePackage == "com.android.systemui") {
                // Accessibility and actual input focus must agree before BACK. A stale
                // SystemUI node after app focus returns must never back out of the game.
                check(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                backSent = true
                attempt.put("back_sent", true).put("status", "waiting_for_game_focus").put("back_uptime_ms", SystemClock.uptimeMillis())
                deadline = SystemClock.elapsedRealtime() + 3_000
            }
            SystemClock.sleep(minOf(20L, remaining(deadline)))
        } while (SystemClock.elapsedRealtime() < deadline)
        throw Inconclusive("Panel cleanup stage did not settle within3s; no BACK is sent against an unidentified or focused app window")
    }

    private fun remaining(deadline: Long): Long = (deadline - SystemClock.elapsedRealtime()).also {
        if (it <= 0L) throw Inconclusive("Accessibility/focus agreement deadline expired")
    }.coerceAtMost(5_000L)

    private fun capturePanel(name: String, phase: JSONObject) {
        if (phase.has("screenshot") || activeWindowPackage() != "com.android.systemui") return
        val before = observation().json
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val file = File(evidence, "$name-panel.png")
            check(!file.exists())
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            phase.put("screenshot", JSONObject().put("file", file.name).put("width", bitmap.width).put("height", bitmap.height)
                .put("sha256", MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) })
                .put("scope", "unaltered diagnostic display; not presentation-verified UX capture").put("before", before).put("after", observation().json))
        } finally { bitmap.recycle() }
    }

    private fun closeActivities() {
        onMain { activities.forEach { remember(it); if (!it.isDestroyed && !it.isFinishing) it.finish() } }
        scenario?.close(); scenario = null
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!onMain { activities.all { it.isDestroyed } }) {
            check(SystemClock.elapsedRealtime() < deadline) { "Owned Activity destruction timed out" }; SystemClock.sleep(10)
        }
        workers.forEach { check(it.awaitTermination(5, TimeUnit.SECONDS)) }
        audioThreads.forEach { it.join(5_000); check(!it.isAlive) { "Audio transport still owns source" } }
        onMain { activities.forEach { check(it.pcmCleanupFailure == null) { "Activity PCM cleanup failed" } } }
        for (audio in onMain { audioPlayers.toList() })
            check(audio.awaitReleased(5_000)) { "Native/IO consumers did not finish cleanup" }
        for (path in onMain { cacheDirectories.toList() }) check(!path.exists()) { "Owned PCM cache remains after join" }
    }

    private fun remember(activity: GameActivity) {
        if (activities.add(activity)) workers += field<ExecutorService>(activity, "worker")
        field<GameAudioPlayer?>(activity, "player")?.let { audio ->
            audioPlayers += audio; audioThreads += field<Thread>(audio, "thread")
        }
        field<PlayablePcmAudioFile?>(activity, "preparedPcm")?.let { cacheDirectories += it.directory }
    }
    private fun owned(activity: Activity) = activity is GameActivity && songId != null && activity.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) == songId
    private fun event(activity: GameActivity, kind: String) = JSONObject().put("kind", kind).put("uptime_ms", SystemClock.uptimeMillis())
        .put("activity", System.identityHashCode(activity)).put("mode", field<Any>(activity, "mode").toString()).put("run_number", field<Int>(activity, "runNumber"))
    private fun counts(activity: GameActivity): JSONObject {
        val game = field<HoldGame?>(activity, "game")
        return JSONObject().put("score", game?.score ?: 0).put("judged", game?.judgedEndpoints ?: 0)
            .put("miss", game?.missCount ?: 0).put("stray", game?.strayTapCount ?: 0).put("combo", game?.combo ?: 0)
    }
    private fun sameCounts(a: JSONObject, b: JSONObject) = listOf("score", "judged", "miss", "stray", "combo").all { a.getInt(it) == b.getInt(it) }
    private fun interruptMessage(text: String) = listOf("Přehrávání přerušil jiný zvuk", "Zvuk právě používá jiná aplikace", "Zvukový výstup se změnil").any(text::contains)
    private fun visibleText(view: View): String = when {
        !view.isShown -> ""
        view is TextView -> view.text.toString()
        view is ViewGroup -> (0 until view.childCount).joinToString("\n") { visibleText(view.getChildAt(it)) }
        else -> ""
    }
    private fun fullyVisible(view: View): Boolean {
        if (!view.isShown || view.width <= 0 || view.height <= 0) return false
        val actual = Rect(); if (!view.getGlobalVisibleRect(actual)) return false
        val root = IntArray(2).also(view.rootView::getLocationOnScreen); actual.offset(root[0], root[1])
        val p = IntArray(2).also(view::getLocationOnScreen)
        return actual == Rect(p[0], p[1], p[0] + view.width, p[1] + view.height)
    }
    private fun click(activity: GameActivity, view: View) {
        requireScenario(activity.hasWindowFocus() && view.isEnabled && fullyVisible(view), "Requested UI control is not fully visible/focused")
        val p = IntArray(2).also(view::getLocationInWindow)
        touch(activity, p[0] + view.width / 2f, p[1] + view.height / 2f, SystemClock.uptimeMillis())
    }
    private fun touch(activity: GameActivity, x: Float, y: Float, time: Long) {
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, time, action, x, y, 0)
            try { check(activity.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
    }
    private fun <T : Any> onGame(action: (GameActivity) -> T): T = ui.onActivity { activity ->
        remember(activity); try { action(activity) } finally { remember(activity) }
    }
    private fun <T> onMain(timeoutMs: Long = 5_000L, action: () -> T): T {
        check(Looper.myLooper() != Looper.getMainLooper())
        val done = CountDownLatch(1); val result = AtomicReference<Result<T>>()
        val command = Runnable { try { result.set(runCatching(action)) } finally { done.countDown() } }
        check(main.post(command))
        if (!done.await(timeoutMs.coerceAtMost(5_000L), TimeUnit.MILLISECONDS)) {
            main.removeCallbacks(command); throw Inconclusive("Main queue observation exceeded${timeoutMs.coerceAtMost(5_000L)}ms")
        }
        return result.get().getOrThrow()
    }
    private fun requireScenario(value: Boolean, message: String) { if (!value) throw Inconclusive(message) }
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private fun writeReport() {
        report.put("events", JSONArray(events.toList()))
        val file = AtomicFile(File(evidence, "report.json")); val out = file.startWrite()
        try { out.write(report.toString(2).toByteArray()); out.fd.sync(); file.finishWrite(out) }
        catch (error: Throwable) { file.failWrite(out); throw error }
    }
    private fun announce() = instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nLifecycle evidence: ${evidence.absolutePath}\n") })
    private fun writeWave(file: File) {
        val rate = 22050; val frames = rate * 20
        val bytes = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(frames * 2)
        val random = Random(nonce.mostSignificantBits xor nonce.leastSignificantBits)
        repeat(frames) { index ->
            val time = index.toDouble() / rate; val phase = (time - 1.0) % 2.0
            val pulse = if (time >= 1.0) sin(2 * PI * 90 * phase) * exp(-phase * 32) * .7 else 0.0
            bytes.putShort(((pulse + random.nextDouble(-.0005, .0005)) * 32767).toInt().toShort())
        }
        file.writeBytes(bytes.array())
    }
}
