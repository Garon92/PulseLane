package cz.garon.pulselane

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Judgement
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.SyncOffsets
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random

/**
 * Controlled native calibration regression; physical speaker latency is outside its scope.
 *
 * Fixed PCM/chart annotations are the oracle. Event uptime comes from the native AudioTrack timestamp the
 * game's PCM transport correlates (readNativeAnchor); never from GameAudioPlayer's clock helpers.
 * This tests application calibration, not physical speaker/output latency.
 * Native reference: https://developer.android.com/reference/android/media/AudioTimestamp
 * UI action: https://developer.android.com/reference/android/view/accessibility/AccessibilityNodeInfo.AccessibilityAction#ACTION_SET_PROGRESS
 */
@RunWith(AndroidJUnit4::class)
class GameCalibrationInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private lateinit var gameUi: GameTestUi

    @Test fun settingMovesVisibleNotesAndJudgesOriginalEventTimesForBothSigns() {
        assumeTrue("Only the owned -no-window -no-audio AVD may enable playback tests",
            InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
        val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        // Task 8.11: the slider sets the audio offset of the output media plays through (the speaker here); every sync
        // setting is saved, cleared for the test and restored afterwards.
        fun syncKeys() = preferences.all.keys.filter { it.startsWith("sync_") || it == SyncSettings.OLD_KEY }
        val savedSync = preferences.all.filterKeys { it in syncKeys() }
        // A strict run (the default setting since it came) would end at the fixture's first note, which the positive offset
        // lets pass; the test measures the drawing and judging of the other notes.
        val hadStrict = preferences.contains("strict_run")
        val strictBefore = preferences.getBoolean("strict_run", true)
        check(preferences.edit().apply { syncKeys().forEach { remove(it) } }.putBoolean("strict_run", false).commit())
        val repository = SongRepository(context)
        val existingIds = repository.list().map { it.id }.toSet()
        val nonce = UUID.randomUUID()
        val source = File(context.cacheDir, "calibration-$nonce.wav")
        val evidence = File(context.cacheDir, "calibration-evidence-$nonce").apply { check(mkdirs()) }
        val observations = JSONArray()
        val uiDiagnostics = JSONArray()
        val rawCaptures = JSONArray()
        val report = JSONObject().put("scope", "settings + native playback + actual view drawing + touch judgement")
            .put("physical_speaker_latency_verified", false).put("observations", observations)
            .put("ui_diagnostics", uiDiagnostics).put("raw_captures", rawCaptures)
        var ownedSongId: String? = null
        var ownedRecord: File? = null
        try {
            writeKnownWave(source, nonce)
            val imported = repository.importFile(source, "Calibration reference $nonce")
            assertFalse("Never modify an existing library item", imported.id in existingIds)
            ownedSongId = imported.id
            gameUi = GameTestUi(imported.id)
            // The current generator's version: the library makes charts of any other version again from the audio
            // (MapFreshness, task 2.2), and the game would then play another chart than this annotated one.
            val chart = imported.charts.getValue(Difficulty.NORMAL).copy(
                algorithmVersion = ChartGenerator.ALGORITHM_VERSION, estimatedBpm = null,
                stages = listOf(Stage(0, 0.0, 6.0)),
                notes = listOf(Note(0.100, 2, 0), Note(1.000, 0, 0), Note(3.000, 1, 0)),
            )
            assertEquals(6.0, chart.durationSeconds, 0.01)
            // Hand-annotated fixture chart, persisted before launch. The real Activity constructs
            // its own TapGame; no in-flight session, clock, mode or calibration field is replaced.
            val documentFile = File(context.filesDir, "songs/${imported.id}/song.json")
            val document = JSONObject(documentFile.readText())
            document.getJSONObject("charts").put(Difficulty.NORMAL.name, JSONObject(chart.toCanonicalJson()))
            documentFile.writeText(document.toString())
            ownedRecord = File(context.filesDir, "records/${ScoreStore.identity(chart)}.json")
            assertFalse("The fixture's record is exclusively owned", requireNotNull(ownedRecord).exists())

            for (offsetMs in listOf(200, -200)) {
                setCalibrationThroughSettings(offsetMs)
                val intent = Intent(context, GameActivity::class.java)
                    .putExtra(GameActivity.EXTRA_SONG_ID, imported.id)
                    .putExtra(GameActivity.EXTRA_DIFFICULTY, Difficulty.NORMAL.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ActivityScenario.launch<GameActivity>(intent).use {
                    val captured = mutableListOf<List<Picture>>()
                    try {
                        // The instrumentation launch can wait for an idle application, including
                        // the whole short fixture. Start the measured run through real UI retry
                        // after launch returns; never rewrite its session or countdown clock.
                        awaitUi("launch ready for UI retry offset=$offsetMs", uiDiagnostics) {
                            privateField<Any>(it, "mode").toString() in setOf("COUNTDOWN", "PLAYING", "PAUSED", "RESULTS") &&
                                it.findViewById<GameView>(R.id.game_field).height > 0
                        }
                        restartThroughUi(uiDiagnostics)
                        awaitUi("initial countdown offset=$offsetMs", uiDiagnostics) {
                            val end = privateField<Long>(it, "countdownEnd")
                            privateField<Any>(it, "mode").toString() == "COUNTDOWN" &&
                                privateField<Boolean>(it, "countdownFromStart") &&
                                end > SystemClock.uptimeMillis() + 700L && it.findViewById<GameView>(R.id.game_field).height > 0
                        }
                        if (offsetMs < 0) {
                            val start = onActivity { privateField<Long>(it, "countdownEnd") }
                            // Independent annotation: 0.100 s note with -200 ms lands at C - 100 ms.
                            val target = start - 100L
                            // The tap goes in right after the last picture with its original time, within the 100 ms the
                            // game gives a late touch (DELIVERY_GRACE_NS) before the note's time passes.
                            val pictures = captureTriplet(target, 2, evidence, "negative-preroll") { activity ->
                                val late = SystemClock.uptimeMillis() - target
                                assertTrue("The preroll tap stays within the game's delivery grace: $late ms", late in 30L..95L)
                                dispatchTap(activity, 2, target)
                            }
                            captured += pictures
                            awaitUi("native playback after preroll", uiDiagnostics) { it.playbackActive }
                            // The input queue judges a touch once the audio clock maps its event time.
                            awaitUi("the preroll note judged", uiDiagnostics) { privateField<HoldGame>(it, "game").headJudgementAt(0) != null }
                            onActivity { activity ->
                                assertEquals("A real annotated preroll note is hit, not counted as a stray",
                                    Judgement.PERFECT_PLUS, privateField<HoldGame>(activity, "game").headJudgementAt(0))
                            }
                        }

                        awaitUi("running native audio", uiDiagnostics) { it.playbackActive }
                        val transport = onActivity { privateField<GameAudioPlayer>(it, "player") }
                        val reference = awaitNativeAnchor(transport, minimumMediaSeconds = 0.20)
                        // Hard-coded expected targets, not chart times inferred from the player helper.
                        val targetAudioSeconds = if (offsetMs > 0) 1.200 else 0.800
                        val target = reference.uptimeAt(targetAudioSeconds)
                        assertTrue("Reference must arrive before the observation window", target - 120L > SystemClock.uptimeMillis())
                        val name = if (offsetMs > 0) "positive" else "negative"
                        // The final image is requested at target+40 ms and the tap goes in right after it. Judge the original
                        // event time, not this deliberately late delivery time, which stays within the 100 ms the game gives a
                        // late touch (DELIVERY_GRACE_NS); processing time is outside PERFECT+.
                        var delivered = 0L
                        var seen = ""
                        val pictures = captureTriplet(target, 0, evidence, name) { activity ->
                            delivered = SystemClock.uptimeMillis()
                            // What the game itself holds at the delivery: its offsets and its own position against the reference.
                            val game = privateField<GameAudioPlayer>(activity, "player")
                            seen = "draw=${privateField<Double>(activity, "drawSeconds")} judge=${privateField<Double>(activity, "judgeSeconds")} " +
                                "game_position=${game.positionSeconds()} reference_at_delivery=${(delivered - reference.uptimeAt(0.0)) / 1000.0}"
                            assertTrue("Known input is delayed, but within the game's delivery grace: ${delivered - target} ms",
                                delivered - target in 30L..95L)
                            dispatchTap(activity, 0, target)
                        }
                        captured += pictures
                        // The input queue judges the touch at its original event time once the audio clock maps it.
                        awaitUi("the 1.000 s note judged offset=$offsetMs", uiDiagnostics) { privateField<HoldGame>(it, "game").headJudgementAt(1) != null }
                        onActivity { activity ->
                            val session = privateField<HoldGame>(activity, "game")
                            val field = activity.findViewById<GameView>(R.id.game_field)
                            assertEquals("Fixed 1.000 s note must be PERFECT+ with saved $offsetMs ms calibration ($seen; feedback " +
                                "'${field.lastFeedback}', strays ${session.strayTapCount})", Judgement.PERFECT_PLUS, session.headJudgementAt(1))
                            assertTrue("Actual UI/game session awards points", session.score > 0)
                            assertEquals("PERFECT+", privateField<String>(activity.findViewById<GameView>(R.id.game_field), "judgementText"))
                        }
                        val finalReference = requireNotNull(readNativeAnchor(transport)) { "Native correlation disappeared" }
                        val referenceDrift = finalReference.uptimeAt(targetAudioSeconds) - target
                        observations.put(JSONObject().put("offset_ms", offsetMs).put("target_audio_seconds", targetAudioSeconds)
                            .put("target_uptime_ms", target).put("delivery_uptime_ms", delivered)
                            .put("native_reference", reference.json()).put("native_reference_after", finalReference.json())
                            .put("native_reference_drift_ms", referenceDrift))
                        assertTrue("Native reference must remain stable across capture/delivery; drift=${referenceDrift}ms",
                            abs(referenceDrift) <= 15L)
                        // Pixel analysis and PNG encoding wait until after the time-critical inputs.
                        captured.forEach { verifyTriplet(it, observations) }
                    } finally {
                        captured.flatten().forEach {
                            rawCaptures.put(JSONObject().put("image", it.file.name).put("lane", it.lane)
                                .put("requested_uptime_ms", it.requestedAt).put("capture_started_uptime_ms", it.startedAt)
                                .put("capture_finished_uptime_ms", it.finishedAt))
                            saveAndRecycle(it)
                        }
                    }
                }
            }
            assertTrue("Other library entries survive the test", repository.list().map { it.id }.containsAll(existingIds))
            report.put("status", "passed")
        } catch (failure: Throwable) {
            report.put("status", "failed").put("error", "${failure.javaClass.simpleName}: ${failure.message}")
            throw failure
        } finally {
            // All ActivityScenarios close before source deletion and settings restoration.
            val restore = preferences.edit()
            syncKeys().forEach { restore.remove(it) }
            savedSync.forEach { (key, value) -> restore.putInt(key, value as Int) }
            if (hadStrict) restore.putBoolean("strict_run", strictBefore) else restore.remove("strict_run")
            val restored = restore.commit()
            ownedSongId?.let { File(context.filesDir, "songs/$it").deleteRecursively() }
            ownedRecord?.let { AtomicFile(it).delete() }
            source.delete()
            if (!restored) report.put("status", "failed").put("restore_error", "Cannot restore original calibration preference")
            File(evidence, "report.json").writeText(report.toString(2))
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nCalibration evidence: ${evidence.absolutePath}\n") })
            check(restored) { "Cannot restore the original calibration setting" }
        }
    }

    /** Task 8.11: the real settings button opens the panel, whose slider sets the current output's audio offset. */
    private fun setCalibrationThroughSettings(offsetMs: Int) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val settings = findButton(activity.window.decorView, activity.getString(R.string.settings_title)) ?: error("Settings button missing")
                assertTrue(settings.performClick())
            }
            var bar: SeekBar? = null
            val deadline = SystemClock.uptimeMillis() + 3_000
            while (bar == null && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity { activity -> bar = settingsPanel(activity)?.findViewById<SeekBar>(R.id.settings_calibration)?.takeIf { it.height > 0 } }
                if (bar == null) SystemClock.sleep(50)
            }
            scenario.onActivity {
                val slider = bar ?: error("Calibration control missing")
                val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, (offsetMs + 250).toFloat()) }
                assertTrue("The real settings control accepts a user accessibility action",
                    slider.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args))
                assertEquals(offsetMs + 250, slider.progress)
            }
        }
        val saved = SyncSettings.read(context)
        assertEquals("The settings listener saved the chosen value for the speaker", offsetMs, saved.audioMs(SyncOffsets.SPEAKER))
        assertEquals("Notes are drawn with it", offsetMs / 1000.0, saved.drawSeconds(SyncOffsets.SPEAKER), 1e-9)
        assertEquals("Touches are judged with it; the input offset stays zero", offsetMs / 1000.0, saved.judgeSeconds(SyncOffsets.SPEAKER), 1e-9)
    }

    private fun settingsPanel(activity: MainActivity) =
        MainActivity::class.java.getDeclaredField("settingsPanel").apply { isAccessible = true }.get(activity) as? android.app.Dialog

    private fun findButton(view: View, description: String): Button? {
        if (view is Button && view.contentDescription?.toString() == description) return view
        if (view is ViewGroup) repeat(view.childCount) { findButton(view.getChildAt(it), description)?.let { button -> return button } }
        return null
    }

    private fun restartThroughUi(diagnostics: JSONArray) = onActivity { activity ->
        diagnostics.put(uiSnapshot(activity).put("action", "before_user_retry"))
        val mode = privateField<Any>(activity, "mode").toString()
        val restart = when (mode) {
            "RESULTS" -> activity.findViewById<Button>(R.id.result_retry)
            "PAUSED" -> activity.findViewById<Button>(R.id.game_restart)
            "COUNTDOWN", "PLAYING" -> {
                val pause = activity.findViewById<Button>(R.id.game_pause)
                assertTrue("A visible enabled pause control starts the user retry", pause.isShown && pause.isEnabled)
                assertTrue(pause.performClick())
                activity.findViewById<Button>(R.id.game_restart)
            }
            else -> error("Cannot retry from $mode")
        }
        val retry = requireNotNull(restart) { "The real retry control is absent" }
        assertTrue("The real retry control is visible and enabled", retry.isShown && retry.isEnabled)
        assertTrue(retry.performClick())
        diagnostics.put(uiSnapshot(activity).put("action", "after_user_retry"))
        Unit
    }

    private data class NativeAnchor(val mediaUs: Long, val anchorNanos: Long, val rate: Double,
                                    val sampledNanos: Long, val sampledUptime: Long) {
        fun uptimeAt(mediaSeconds: Double): Long = (sampledUptime + (anchorNanos - sampledNanos) / 1_000_000.0 +
            (mediaSeconds - mediaUs / 1_000_000.0) / rate * 1000.0).roundToLong()
        fun mediaNow(): Double = mediaUs / 1_000_000.0 + (sampledNanos - anchorNanos) / 1_000_000_000.0 * rate
        fun json() = JSONObject().put("anchor_media_us", mediaUs).put("anchor_system_nanos", anchorNanos)
            .put("rate", rate).put("sampled_system_nanos", sampledNanos).put("sampled_uptime_ms", sampledUptime)
    }

    /**
     * The audio clock of the game's AudioTrack transport (the game no longer plays through MediaPlayer): the source time at
     * the transport's latest correlation of a native frame with system time, accepted only when it comes from an
     * AudioTrack timestamp, not from a playback-head estimate. Not GameAudioPlayer's clock helpers.
     */
    private fun readNativeAnchor(audio: GameAudioPlayer): NativeAnchor? {
        val transport = privateField<GuardedPcmAudioTrackPlayer?>(audio, "transport") ?: return null
        val uptime = SystemClock.uptimeMillis()
        val nanos = System.nanoTime()
        val timeline = transport.currentTimeline() ?: return null
        if (timeline.authority != GuardedPcmAudioTrackPlayer.ClockKind.AUDIO_TIMESTAMP) return null
        val sourceFrame = timeline.sourceBaseFrame + (timeline.correlationFrame - timeline.firstSourceNativeFrame)
        return NativeAnchor(sourceFrame * 1_000_000L / timeline.sampleRate, timeline.correlationNanos, 1.0, nanos, uptime)
    }

    private fun awaitNativeAnchor(transport: GameAudioPlayer, minimumMediaSeconds: Double): NativeAnchor {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        do {
            val reference = readNativeAnchor(transport)
            if (reference != null && reference.mediaNow() >= minimumMediaSeconds) return reference
            SystemClock.sleep(5)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("No running native audio timestamp: calibration reference is unavailable")
    }

    private data class Picture(val bitmap: Bitmap, val file: File, val lane: Int, val lineHeightLimit: Int,
                               val requestedAt: Long, val startedAt: Long, val finishedAt: Long)

    /** Pictures 120 ms before [target], at it and 40 ms after; [then] runs on the UI right after the last one. */
    private fun captureTriplet(target: Long, lane: Int,
                               directory: File, name: String, then: (GameActivity) -> Unit = {}): List<Picture> {
        val pictures = mutableListOf<Picture>()
        try {
            for ((label, at) in listOf("before" to target - 120L, "on-line" to target, "after" to target + 40L)) {
                waitUptime(at)
                pictures += onActivity { activity ->
                    val field = activity.findViewById<GameView>(R.id.game_field)
                    val started = SystemClock.uptimeMillis()
                    val scale = min(1f, 360f / field.width)
                    val bitmap = Bitmap.createBitmap((field.width * scale).roundToInt(), (field.height * scale).roundToInt(), Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bitmap)
                    canvas.scale(scale, scale)
                    field.draw(canvas) // Actual current UI state; never set its time from the test.
                    val picture = Picture(bitmap, File(directory, "$name-$label.png"), lane,
                        max(4, (8 * field.resources.displayMetrics.density * scale).roundToInt()), at, started, SystemClock.uptimeMillis())
                    if (label == "after") then(activity)
                    picture
                }
            }
            return pictures
        } catch (error: Throwable) {
            pictures.forEach { saveAndRecycle(it) }
            throw error
        }
    }

    private fun verifyTriplet(pictures: List<Picture>, observations: JSONArray) {
        try {
            val positions = pictures.map { picture ->
                assertTrue("Late frame capture cannot be treated as calibrated alignment: ${picture.file.name}",
                    picture.startedAt - picture.requestedAt in 0L..50L)
                assertTrue("Drawing must fit the observation window", picture.finishedAt - picture.startedAt <= 50L)
                val width = picture.bitmap.width
                val height = picture.bitmap.height
                val pixels = IntArray(width * height)
                picture.bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                // GameView draws the hit line as a thin solid white plate across the lanes and a short note with a
                // solid white bar across its middle. Lane 1 has no visible note near either observation window, so
                // the line spans that whole lane there. In the note's lane the line is whole (wider than the bar) or
                // cut by the tile into short pieces (narrower). Detect both from pixels; do not duplicate the view's
                // y formula.
                val third = width / 3.0
                val hitLine = components(pixels, width, height, 1, Color.WHITE).filter {
                    it.width > third * 0.9 && it.height < picture.lineHeightLimit &&
                        it.centerY > height * 0.45 && it.centerY < height * 0.9
                }.maxByOrNull { it.width } ?: error("Hit line not visible in ${picture.file.name}")
                val bar = components(pixels, width, height, picture.lane, Color.WHITE).filter {
                    it.width > third * 0.35 && it.width < third * 0.8 && it.height >= 3 &&
                        it.centerY > height * 0.4 && it.centerY < height * 0.95
                }.minByOrNull { abs(it.centerY - hitLine.centerY) } ?: error("Note's centre bar not visible in ${picture.file.name}")
                observations.put(JSONObject().put("image", picture.file.name).put("requested_uptime_ms", picture.requestedAt)
                    .put("capture_started_uptime_ms", picture.startedAt).put("capture_finished_uptime_ms", picture.finishedAt)
                    .put("hit_line_y", hitLine.centerY).put("note_center_y", bar.centerY).put("height", height))
                bar.centerY - hitLine.centerY
            }
            val height = pictures[1].bitmap.height
            assertTrue("The note approaches from above the hit line", positions[0] < -2.0)
            assertTrue("At the annotated calibrated time its visible center meets the line", abs(positions[1]) <= height * 0.035)
            assertTrue("The unhit note passes below the line", positions[2] > 2.0)
        } finally { pictures.forEach { saveAndRecycle(it) } }
    }

    private data class Component(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left + 1
        val height get() = bottom - top + 1
        val centerY get() = (top + bottom) / 2.0
    }

    private fun components(pixels: IntArray, width: Int, height: Int, lane: Int, color: Int): List<Component> {
        val left = lane * width / 3
        val right = (lane + 1) * width / 3
        val marked = BooleanArray(pixels.size)
        for (y in 0 until height) for (x in left until right) {
            val actual = pixels[y * width + x]
            marked[y * width + x] = abs(Color.red(actual) - Color.red(color)) <= 10 &&
                abs(Color.green(actual) - Color.green(color)) <= 10 && abs(Color.blue(actual) - Color.blue(color)) <= 10
        }
        val queue = IntArray(pixels.size)
        val result = mutableListOf<Component>()
        for (start in marked.indices) {
            if (!marked[start]) continue
            var head = 0; var tail = 1
            queue[0] = start; marked[start] = false
            var minX = start % width; var maxX = minX; var minY = start / width; var maxY = minY
            while (head < tail) {
                val at = queue[head++]
                val x = at % width; val y = at / width
                minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
                fun take(index: Int) { if (marked[index]) { marked[index] = false; queue[tail++] = index } }
                if (x > left) take(at - 1)
                if (x + 1 < right) take(at + 1)
                if (y > 0) take(at - width)
                if (y + 1 < height) take(at + width)
            }
            result += Component(minX, minY, maxX, maxY)
        }
        return result
    }

    private fun saveAndRecycle(picture: Picture) {
        if (picture.bitmap.isRecycled) return
        try { picture.file.outputStream().use { check(picture.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { picture.bitmap.recycle() }
    }

    private fun dispatchTap(activity: GameActivity, lane: Int, time: Long) {
        val view = activity.findViewById<GameView>(R.id.game_field)
        assertTrue("The live playfield accepts the delayed event", view.acceptsInput)
        val origin = IntArray(2)
        view.getLocationInWindow(origin)
        val x = origin[0] + view.width * (lane + 0.5f) / 3f
        val y = origin[1] + view.height * 0.8f
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, time, action, x, y, 0)
            try { assertTrue(activity.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
    }

    private fun waitUptime(target: Long) {
        check(target - SystemClock.uptimeMillis() < 10_000L) { "Unexpected observation target" }
        while (SystemClock.uptimeMillis() < target) SystemClock.sleep(min(5L, target - SystemClock.uptimeMillis()).coerceAtLeast(1L))
    }

    private fun awaitUi(description: String,
                        diagnostics: JSONArray, predicate: (GameActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        var nextSnapshot = 0L
        do {
            val reached = onActivity { activity ->
                val ready = predicate(activity)
                val now = SystemClock.elapsedRealtime()
                if (ready || now >= nextSnapshot) {
                    diagnostics.put(uiSnapshot(activity).put("waiting_for", description).put("condition_met", ready))
                    nextSnapshot = now + 500L
                }
                ready
            }
            if (reached) return
            SystemClock.sleep(5)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("UI did not reach $description")
    }

    /** Read-only failure evidence; never changes clocks, mode, calibration or test expectations. */
    private fun uiSnapshot(activity: GameActivity): JSONObject {
        val field = activity.findViewById<GameView>(R.id.game_field)
        val texts = JSONArray()
        fun collect(view: View) {
            if (texts.length() >= 24 || view.visibility != View.VISIBLE) return
            if (view is TextView) texts.put(view.text.toString().take(240))
            if (view is ViewGroup) repeat(view.childCount) { collect(view.getChildAt(it)) }
        }
        collect(activity.window.decorView)
        return JSONObject().put("uptime_ms", SystemClock.uptimeMillis())
            .put("mode", privateField<Any>(activity, "mode").toString())
            .put("foreground", privateField<Boolean>(activity, "foreground"))
            .put("restored", privateField<Boolean>(activity, "restored"))
            .put("countdown_end_ms", privateField<Long>(activity, "countdownEnd"))
            .put("player_state", privateField<GameAudioPlayer?>(activity, "player")?.state?.name ?: "absent")
            .put("window_focus", activity.hasWindowFocus()).put("field_shown", field.isShown)
            .put("field_width", field.width).put("field_height", field.height)
            .put("decor_width", activity.window.decorView.width).put("decor_height", activity.window.decorView.height)
            .put("font_scale", activity.resources.configuration.fontScale.toDouble()).put("texts", texts)
    }

    private fun <T : Any> onActivity(action: (GameActivity) -> T): T = gameUi.onActivity(action)

    @Suppress("UNCHECKED_CAST")
    private fun <T> privateField(instance: Any, name: String): T =
        instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance) as T

    private fun writeKnownWave(file: File, nonce: UUID) {
        val rate = 22050
        val frames = rate * 6
        val bytes = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        val noise = Random(nonce.mostSignificantBits xor nonce.leastSignificantBits)
        val attacks = doubleArrayOf(0.100, 1.000, 3.000)
        repeat(frames) { frame ->
            val t = frame.toDouble() / rate
            var value = noise.nextDouble(-0.0001, 0.0001)
            attacks.forEach { attack ->
                val age = t - attack
                if (age in 0.0..0.18) value += 0.7 * min(1.0, age / 0.001) * sin(2 * PI * 220 * age) * exp(-age * 35)
            }
            bytes.putShort((value * 32767).roundToInt().toShort())
        }
        file.writeBytes(bytes.array())
    }
}
