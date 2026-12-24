package cz.garon.pulselane

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.AtomicFile
import android.view.Choreographer
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage as LifecycleStage
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.Judgement
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random

/**
 * Opt-in full-display UI evidence, never a generator, latency or performance certification.
 * No production clock/session/text mutation; only an exclusively owned fixture is prepared.
 */
@RunWith(AndroidJUnit4::class)
class UiScreenshotsInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val nonce = UUID.randomUUID()
    private val title = "Úsvit nad Vltavou – zkouška dlouhého českého názvu a pěti hudebních částí"
    private lateinit var evidence: File
    private lateinit var report: JSONObject
    private lateinit var songId: String
    private lateinit var chart: Chart
    private lateinit var gameUi: GameTestUi
    private var scenario: ActivityScenario<MainActivity>? = null
    private var activeProfile: Profile? = null
    private var oldFont: String? = null
    private var haveFontSnapshot = false
    private var source: File? = null
    private val recordFiles = mutableListOf<File>()
    private val activities = linkedSetOf<Activity>()
    private val workers = linkedSetOf<ExecutorService>()
    private val transportThreads = linkedSetOf<Thread>()
    private val captures = JSONArray()
    private val captureAttempts = JSONArray()
    private var lastRejectedCapture: DisplayCapture? = null
    private val profiles = JSONArray()
    private val taps = JSONArray()
    private var cleanup = JSONObject().put("font_restored", false).put("activities_closed", false)
        .put("fixture_removed", false).put("records_removed", false)

    private data class Profile(val id: String, val orientation: Int, val fontScale: Float) {
        val name get() = if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) "landscape" else "portrait"
        val configuration get() = if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
            Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
    }

    @Test fun capturesCompleteScreensAcrossThreeProfiles() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Only the owned silent AVD runner enables UI evidence",
            args.getString("uiQa") == "true" && args.getString("silentAudioTests") == "true")
        val ownerToken = requireNotNull(args.getString("uiQaOwnerToken"))
        require(ownerToken.matches(Regex("[0-9a-f]{32}"))) { "An owned run token is required before changing guest font settings" }
        evidence = File(context.cacheDir, "ui-evidence-$nonce").apply { check(mkdirs()) }
        report = JSONObject().put("schema_version", 1).put("status", "running")
            .put("owner_token", ownerToken).put("full_display_capture", true)
            .put("scope", "actual complete Android UI; synthetic annotated fixture; not generator/performance/physical latency verification")
            .put("game_capture_scope", "real full-score HUD after the fifth/last tap; no unhit notes remain; falling notes are covered by separate calibration evidence")
            .put("operation_bounds", "main UI 5s; capture at most6 attempts with shared6s deadline for local waits; screenshot/shell Binder calls remain bounded by whole instrumentation300s in owned runner")
            .put("capture_verification", "two fresh frame commits plus exact RGB correlation of static target PixelCopy before/after and unmodified full-display screenshot; commits alone do not prove presentation")
            .put("profiles", profiles).put("captures", captures).put("capture_attempts", captureAttempts).put("taps", taps)
            .put("cleanup", cleanup).put("error", JSONObject.NULL)
        writeReport()
        announceEvidence()
        var failure: Throwable? = null
        try {
            oldFont = readFont()
            haveFontSnapshot = true
            require(oldFont == null || oldFont!!.matches(Regex("[0-9]+(?:\\.[0-9]+)?"))) { "Unexpected original font value; refusing mutation" }
            report.put("original_font_scale", oldFont ?: JSONObject.NULL)
            // Task 8.11: the judging offset belongs to the output; each profile reads the one its game uses.
            report.put("calibration_mutated", false)
            prepareFixture()
            for (profile in listOf(
                Profile("p100", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, 1f),
                Profile("l100", ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, 1f),
                Profile("p150", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, 1.5f),
            )) {
                activeProfile = profile
                setFont(profile.fontScale.toString())
                runProfile(profile)
                closeActivities()
            }
            assertEquals("Three profiles each have five real display captures", 15, captures.length())
            report.put("status", "passed")
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed").put("error", "${error.javaClass.simpleName}: ${error.message}")
            runCatching { capture("failure", optional = true) }
                .onFailure { report.put("failure_capture_error", "${it.javaClass.simpleName}: ${it.message}") }
        } finally {
            lastRejectedCapture?.bitmap?.recycle()
            lastRejectedCapture = null
            fun cleanupStep(name: String, action: () -> Unit) {
                try { action(); cleanup.put(name, true) }
                catch (error: Throwable) {
                    cleanup.put(name, false).put("${name}_error", "${error.javaClass.simpleName}: ${error.message}")
                    if (failure == null) failure = error
                    report.put("status", "failed")
                }
            }
            cleanupStep("activities_closed") { closeActivities() }
            cleanupStep("font_restored") {
                check(haveFontSnapshot) { "No original font snapshot is available" }
                setFont(oldFont)
                check(readFont() == oldFont) { "Original guest font value was not restored" }
            }
            // Never unlink a live source or race a remaining record writer.
            if (cleanup.optBoolean("activities_closed")) {
                cleanupStep("records_removed") { recordFiles.forEach { AtomicFile(it).delete(); check(!it.exists()) } }
                cleanupStep("fixture_removed") {
                    if (::songId.isInitialized) {
                        val directory = File(context.filesDir, "songs/$songId")
                        check(directory.deleteRecursively() && !directory.exists())
                    }
                    source?.let { check(it.delete() || !it.exists()) }
                }
            }
            report.put("cleanup", cleanup)
            writeReport()
            announceEvidence()
        }
        failure?.let { throw AssertionError("Full-screen UI evidence failed; see ${evidence.absolutePath}", it) }
    }

    private fun prepareFixture() {
        val repository = SongRepository(context)
        val existing = repository.list().map { it.id }.toSet()
        source = File(context.cacheDir, "ui-source-$nonce.wav").also { writeWave(it) }
        val imported = repository.importFile(requireNotNull(source), title)
        check(imported.id !in existing) { "Fixture aliases a pre-existing song; refusing edits/removal" }
        songId = imported.id
        chart = imported.charts.getValue(Difficulty.NORMAL).copy(
            // The current generator's version: the library regenerates a map of any other version from the audio.
            algorithmVersion = ChartGenerator.ALGORITHM_VERSION, estimatedBpm = null,
            stages = List(5) { Stage(it, it * 4.0, (it + 1) * 4.0) },
            notes = List(5) { Note(1.0 + it * 4.0, it % 3, it) },
        )
        assertEquals(20.0, chart.durationSeconds, 0.01)
        val documentFile = File(context.filesDir, "songs/$songId/song.json")
        val document = JSONObject(documentFile.readText())
        document.getJSONObject("charts").put(Difficulty.NORMAL.name, JSONObject(chart.toCanonicalJson()))
        documentFile.writeText(document.toString()) // Owned, closed fixture only; before any Activity launch.
        val key = ScoreStore.identity(chart)
        val record = File(context.filesDir, "records/$key.json")
        check(!record.exists()) { "Fixture record is not exclusively owned" }
        recordFiles += record
        gameUi = GameTestUi(songId)
        report.put("fixture", JSONObject().put("song_id", songId).put("record_keys", JSONArray(listOf(key)))
            .put("chart_algorithm_version", chart.algorithmVersion).put("source_owned", true)
            .put("existing_song_count", existing.size).put("existing_song_ids", JSONArray(existing.sorted())).put("title", title))
        writeReport()
    }

    private fun runProfile(profile: Profile) {
        val specification = JSONObject().put("id", profile.id).put("requested_orientation", profile.name)
            .put("requested_font_scale", profile.fontScale.toDouble()).put("verified", false)
        profiles.put(specification)
        writeReport()
        val intent = Intent(context, MainActivity::class.java).putExtra(QA_TOKEN, nonce.toString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        scenario = ActivityScenario.launch(intent)
        awaitMain("resumed library") { true }
        onMain { it.requestedOrientation = profile.orientation }
        awaitMain("loaded library in requested profile") {
            val loaded = field<Boolean>(it, "loadedOnce")
            configurationMatches(it, profile) && loaded &&
                field<List<LibrarySong>>(it, "songs").any { song -> song.id == songId }
        }
        // The library is a carousel of sleeves beside the selected song's details (one screen since 0.4.0). Its
        // arrow is the real control that moves the carousel to the fixture.
        val songCount = onMain { field<List<LibrarySong>>(it, "songs").size }
        for (step in 0 until songCount) {
            if (onMain { field<LibrarySong?>(it, "selected")?.id } == songId) break
            val before = onMain { field<LibrarySong?>(it, "selected")?.id }
            onMain { activity -> clickVisible(activity, viewDescribed(activity, activity.getString(R.string.library_next))) }
            awaitMain("carousel moved to the next song") { field<LibrarySong?>(it, "selected")?.id != before }
        }
        awaitMain("actual selected fixture after asynchronous reload") {
            field<LibrarySong?>(it, "selected")?.id == songId &&
                it.findViewById<TextView>(R.id.selected_title).text.toString() == title &&
                field<Difficulty>(it, "difficulty") == Difficulty.NORMAL &&
                fullyVisible(it.findViewById(R.id.library_list)) && fullyVisible(it.findViewById(R.id.selected_title)) &&
                fullyVisible(it.findViewById(R.id.play_button))
        }
        specification.put("verified", true)
        capture("library")
        onMain { clickVisible(it, it.findViewById(R.id.play_button)) }
        awaitGame("resumed game") { true }
        onGame { it.requestedOrientation = profile.orientation }
        awaitGame("game ready for a measured UI retry") {
            configurationMatches(it, profile) && mode(it) in setOf("COUNTDOWN", "PLAYING", "PAUSED", "RESULTS")
        }
        // As in GameFlow, launch can initially finish playback; always use real controls.
        restartGameThroughUi()
        awaitGame("fresh countdown") { mode(it) == "COUNTDOWN" && field<Long>(it, "countdownEnd") > SystemClock.uptimeMillis() + 700L }
        awaitGame("measured run in the requested profile") { configurationMatches(it, profile) }
        awaitGame("actual native playback") { it.playbackActive }
        val transport = onGame { requireNotNull(field<GameAudioPlayer?>(it, "player")) }
        // A touch is judged at its song time: the audio time minus the output's judging offset (task 8.11).
        val judge = onGame { field<Double>(it, "judgeSeconds") }
        specification.put("judge_seconds", judge)
        chart.notes.forEachIndexed { index, note ->
            val targetMedia = note.timeSeconds + judge
            val anchor = awaitAnchor(transport, targetMedia - 0.25)
            val target = anchor.uptimeAt(targetMedia)
            // A touch carries the moment it happened, as a real touch's hardware time does, and the game takes it up to
            // 100 ms after that moment (DELIVERY_GRACE_NS). A loaded test thread may deliver it late, but never past the grace.
            val touched = target + 3L
            while (SystemClock.uptimeMillis() < touched) SystemClock.sleep(1)
            onGame { activity ->
                val delivered = SystemClock.uptimeMillis()
                taps.put(JSONObject().put("profile", profile.id).put("note_index", index).put("lane", note.lane)
                    .put("target_uptime_ms", target).put("event_uptime_ms", touched).put("delivered_uptime_ms", delivered)
                    .put("delivery_delay_ms", delivered - touched))
                check(delivered - touched in 0L..90L) { "Tap delivered beyond the game's delivery grace: ${delivered - touched} ms" }
                dispatchLaneTap(activity, note.lane, touched)
            }
            // The input queue judges a touch once the audio clock maps its time.
            awaitGame("tap $index judged") { requireNotNull(field<HoldGame?>(it, "game")).headJudgementAt(index) != null }
            onGame { activity ->
                val game = requireNotNull(field<HoldGame?>(activity, "game"))
                assertEquals("A real tap earned PERFECT+", Judgement.PERFECT_PLUS, game.headJudgementAt(index))
                assertEquals(index + 1, game.perfectPlusCount)
                assertEquals(0, game.strayTapCount)
            }
        }
        // A full run is worth the difficulty's whole score scale (Normal: 50 000), shown with a space between thousands.
        val fullScore = MainActivity.points(Difficulty.NORMAL.scoreLimit)
        awaitGame("full score visibly updated") { it.findViewById<TextView>(R.id.game_score).text.toString() == fullScore }
        capture("game") // Real full-score HUD after all five taps; no unhit notes remain at this instant.
        onGame { clickVisible(it, it.findViewById(R.id.game_pause)) }
        awaitGame("paused transport and overlay") { mode(it) == "PAUSED" && !it.playbackActive && !it.findViewById<GameView>(R.id.game_field).acceptsInput }
        onGame { scrollTo(it.findViewById(R.id.game_resume)) }
        awaitGame("visible resume action") { fullyVisible(it.findViewById(R.id.game_resume)) }
        capture("pause")
        onGame { clickVisible(it, it.findViewById(R.id.game_resume)) }
        awaitGame("naturally completed results", 20_000) { mode(it) == "RESULTS" }
        // Results free the run's fixed orientation (task 3.1). A phone held sideways stays sideways; the emulator's natural
        // orientation is portrait, so the profile asks for its own again.
        onGame { it.requestedOrientation = profile.orientation }
        awaitGame("results in the requested profile") { mode(it) == "RESULTS" && configurationMatches(it, profile) }
        awaitGame("saved result") {
            val text = it.findViewById<TextView>(R.id.result_record).text.toString()
            check(!text.startsWith("Rekord se nepodařilo")) { text }
            text.isNotBlank() && !text.startsWith("Ukládám")
        }
        // The results count the score up through the stars and medals it passes (RecapView), a few seconds for a full run.
        val medal = onGame { GameActivity.medalName(it, Difficulty.NORMAL.medalAt(Difficulty.NORMAL.scoreLimit)) }
        // The last step of the count-up is the medal's pulse, which scales its badge; the screen is still once it ends.
        awaitGame("results counted up to the full score and its medal") {
            it.findViewById<TextView>(R.id.result_score).text.toString() == fullScore &&
                it.findViewById<TextView>(R.id.result_medal).let { badge -> badge.text.toString() == medal && badge.scaleX == 1f }
        }
        onGame { scrollTogether(it.findViewById(R.id.result_medal), it.findViewById(R.id.result_score)) }
        awaitGame("visible result summary") { fullyVisible(it.findViewById(R.id.result_medal)) && fullyVisible(it.findViewById(R.id.result_score)) }
        capture("results-top")
        onGame { scrollTogether(it.findViewById(R.id.result_retry), it.findViewById(R.id.result_library)) }
        awaitGame("both visible result actions") {
            fullyVisible(it.findViewById(R.id.result_retry)) && fullyVisible(it.findViewById(R.id.result_library))
        }
        capture("results-actions")
        onGame { clickVisible(it, it.findViewById(R.id.result_library)) }
        awaitMain("return preserves selected fixture") {
            field<Boolean>(it, "loadedOnce") && field<LibrarySong?>(it, "selected")?.id == songId &&
                it.findViewById<TextView>(R.id.selected_title).text.toString() == title
        }
        writeReport()
    }

    private fun restartGameThroughUi() {
        val initial = onGame { mode(it) }
        if (initial == "COUNTDOWN" || initial == "PLAYING") {
            onGame { clickVisible(it, it.findViewById(R.id.game_pause)) }
            awaitGame("pause before retry") { mode(it) == "PAUSED" || mode(it) == "RESULTS" }
        }
        // An interrupted or failed first run frees the orientation (task 3.1), and the emulator then turns to its natural
        // portrait, which a phone held sideways would not. Ask for the profile's own before the measured run locks it.
        val profile = requireNotNull(activeProfile)
        onGame { it.requestedOrientation = profile.orientation }
        awaitGame("retry control in the requested profile") { configurationMatches(it, profile) }
        val buttonId = if (onGame { mode(it) } == "RESULTS") R.id.result_retry else R.id.game_restart
        onGame { scrollTo(it.findViewById(buttonId)) }
        awaitGame("visible user retry") { fullyVisible(it.findViewById(buttonId)) }
        onGame { clickVisible(it, it.findViewById(buttonId)) }
    }

    private data class CaptureTarget(val name: String, val text: String, val windowRect: Rect, val screenRect: Rect) {
        fun json() = JSONObject().put("name", name).put("text", text)
            .put("window_rect", JSONArray(listOf(windowRect.left, windowRect.top, windowRect.right, windowRect.bottom)))
            .put("screen_rect", JSONArray(listOf(screenRect.left, screenRect.top, screenRect.right, screenRect.bottom)))
    }
    private data class CaptureState(val snapshot: JSONObject, val targets: List<CaptureTarget>, val signature: String)
    private data class DisplayCapture(val bitmap: Bitmap, val before: JSONObject, val after: JSONObject, val started: Long, val finished: Long)

    private fun capture(screen: String, optional: Boolean = false) {
        val profile = requireNotNull(activeProfile)
        if (optional) {
            // Preserve the last actual rejected display, not a fabricated replacement.
            val display = lastRejectedCapture ?: run {
                val activity = onUi { ownedResumed().also(::remember) }
                val before = onUi { snapshot(activity) }
                val started = SystemClock.uptimeMillis()
                val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                val finished = SystemClock.uptimeMillis()
                try { DisplayCapture(bitmap, before, onUi { snapshot(activity) }, started, finished) }
                catch (error: Throwable) { bitmap.recycle(); throw error }
            }
            lastRejectedCapture = null
            try { saveDisplay(display, profile, screen, false, null) } finally { display.bitmap.recycle() }
            return
        }
        val activity = onUi { ownedResumed().also(::remember) }
        val deadline = SystemClock.elapsedRealtime() + 6_000L
        for (index in 1..6) {
            remaining(deadline)
            val attempt = JSONObject().put("profile", profile.id).put("screen", screen).put("attempt", index)
                .put("started_uptime_ms", SystemClock.uptimeMillis()).put("status", "running")
            captureAttempts.put(attempt)
            writeReport()
            val references = mutableListOf<Bitmap>()
            var readable: Bitmap? = null
            try {
                // A commit means submitted, not presented. Pixel correlation below is the oracle.
                val first = awaitCommittedFrame(activity, deadline)
                val second = awaitCommittedFrame(activity, deadline)
                check(second.getLong("frame_time_nanos") > first.getLong("frame_time_nanos"))
                attempt.put("frames", JSONArray().put(first).put(second))
                val before = onUi(remaining(deadline)) { captureState(activity, screen) }
                attempt.put("before", before.snapshot).put("targets", JSONArray(before.targets.map { it.json() }))
                before.targets.forEach { references += copyWindowRegion(activity, it.windowRect, deadline) }
                val started = SystemClock.uptimeMillis()
                val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "Full-display screenshot returned null" }
                val finished = SystemClock.uptimeMillis()
                lastRejectedCapture?.bitmap?.recycle()
                lastRejectedCapture = DisplayCapture(bitmap, before.snapshot,
                    JSONObject().put("unavailable", "Post-capture snapshot has not completed"), started, finished)
                attempt.put("screenshot_started_uptime_ms", started).put("screenshot_finished_uptime_ms", finished)
                readable = requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false)) { "Display pixels are unreadable" }
                val metrics = JSONArray()
                attempt.put("roi_metrics", metrics)
                var pixelsMatch = true
                for ((targetIndex, target) in before.targets.withIndex()) {
                    val referenceAfter = copyWindowRegion(activity, target.windowRect, deadline).also { references += it }
                    val expected = rgbPixels(references[targetIndex], Rect(0, 0, target.windowRect.width(), target.windowRect.height()))
                    val confirmed = rgbPixels(referenceAfter, Rect(0, 0, target.windowRect.width(), target.windowRect.height()))
                    val actual = rgbPixels(readable, target.screenRect)
                    val stable = compareRgb(expected, confirmed)
                    val display = compareRgb(expected, actual)
                    metrics.put(JSONObject().put("name", target.name).put("reference_stability", stable).put("display_match", display))
                    pixelsMatch = pixelsMatch && stable.getLong("different_pixels") == 0L && display.getLong("different_pixels") == 0L
                }
                val after = onUi(remaining(deadline)) { captureState(activity, screen) }
                lastRejectedCapture = lastRejectedCapture!!.copy(after = after.snapshot)
                val stateStable = before.signature == after.signature
                attempt.put("after", after.snapshot).put("roi_metrics", metrics).put("state_stable", stateStable)
                    .put("status", if (stateStable && pixelsMatch) "matched" else "rejected")
                    .put("finished_uptime_ms", SystemClock.uptimeMillis())
                writeReport()
                if (stateStable && pixelsMatch) {
                    remaining(deadline)
                    val display = requireNotNull(lastRejectedCapture)
                    saveDisplay(display, profile, screen, true, index)
                    lastRejectedCapture = null
                    display.bitmap.recycle()
                    return
                }
            } catch (error: Throwable) {
                attempt.put("status", "error").put("error", "${error.javaClass.simpleName}: ${error.message}")
                    .put("finished_uptime_ms", SystemClock.uptimeMillis())
                writeReport()
                throw error
            } finally {
                references.forEach { it.recycle() }
                readable?.recycle()
            }
        }
        error("No presented $screen target pixels matched within6 attempts/6s; see capture_attempts")
    }

    private fun saveDisplay(display: DisplayCapture, profile: Profile, screen: String, verified: Boolean, attempt: Int?) {
        val file = File(evidence, if (screen == "failure") "failure.png" else "${profile.id}-$screen.png")
        file.outputStream().use { check(display.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        captures.put(JSONObject().put("file", file.name).put("profile", profile.id).put("screen", screen)
            .put("width", display.bitmap.width).put("height", display.bitmap.height)
            .put("started_uptime_ms", display.started).put("finished_uptime_ms", display.finished)
            .put("sha256", sha256(file.readBytes())).put("before", display.before).put("after", display.after)
            .put("presentation_verified", verified).put("matched_attempt", attempt ?: JSONObject.NULL))
        writeReport()
        if (screen != "failure") {
            assertTrue(verified)
            assertTrue("$screen in ${profile.id} was captured as ${display.before.getString("orientation")} " +
                "${display.before.getDouble("font_scale")} / ${display.after.getString("orientation")} ${display.after.getDouble("font_scale")}",
                configurationMatchesSnapshot(display.before, profile) && configurationMatchesSnapshot(display.after, profile))
            assertEquals(if (profile.name == "portrait") 540 else 1200, display.bitmap.width)
            assertEquals(if (profile.name == "portrait") 1200 else 540, display.bitmap.height)
            assertScreen(display.before, screen)
            assertScreen(display.after, screen)
        }
    }

    private fun captureState(activity: Activity, screen: String): CaptureState {
        check(ownedResumed() === activity) { "Capture Activity changed" }
        val snapshot = snapshot(activity)
        assertScreen(snapshot, screen)
        val namedViews: List<Pair<String, View>> = when (screen) {
            "library" -> listOf("selected_title" to activity.findViewById(R.id.selected_title), "play" to activity.findViewById(R.id.play_button))
            "game" -> listOf("score" to activity.findViewById(R.id.game_score), "pause" to activity.findViewById(R.id.game_pause))
            "pause" -> listOf("resume" to activity.findViewById(R.id.game_resume))
            "results-top" -> listOf("medal" to activity.findViewById(R.id.result_medal), "score" to activity.findViewById(R.id.result_score))
            "results-actions" -> listOf("retry" to activity.findViewById(R.id.result_retry), "library" to activity.findViewById(R.id.result_library))
            else -> error("No static target contract for $screen")
        }
        val targets = namedViews.map { (name, view) ->
            check(fullyVisible(view)) { "$screen/$name is clipped or overlaps system bars/cutout" }
            val window = IntArray(2).also(view::getLocationInWindow)
            val display = IntArray(2).also(view::getLocationOnScreen)
            CaptureTarget(name, (view as? TextView)?.text?.toString().orEmpty(),
                Rect(window[0], window[1], window[0] + view.width, window[1] + view.height),
                Rect(display[0], display[1], display[0] + view.width, display[1] + view.height))
        }
        val signature = JSONObject().put("targets", JSONArray(targets.map { it.json() }))
            .put("orientation", snapshot.getString("orientation")).put("font_scale", snapshot.getDouble("font_scale"))
            .put("safe_display_rect", snapshot.getJSONArray("safe_display_rect"))
            .put("scrolls", snapshot.getJSONArray("scrolls")).toString()
        return CaptureState(snapshot, targets, signature)
    }

    private fun awaitCommittedFrame(activity: Activity, deadline: Long): JSONObject {
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<JSONObject>>()
        var observer: ViewTreeObserver? = null
        var choreographer: Choreographer? = null
        val frameNanos = AtomicLong(0L)
        val commit = Runnable {
            result.set(runCatching { JSONObject().put("frame_time_nanos", frameNanos.get()).put("commit_uptime_ms", SystemClock.uptimeMillis()) })
            done.countDown()
        }
        val frame = Choreographer.FrameCallback { time ->
            try {
                frameNanos.set(time)
                val decor = activity.window.decorView
                observer = decor.viewTreeObserver
                observer!!.registerFrameCommitCallback(commit)
                decor.invalidate()
            } catch (error: Throwable) {
                result.set(Result.failure(error))
                done.countDown()
            }
        }
        try {
            onUi(remaining(deadline)) {
                check(activity.window.decorView.isHardwareAccelerated)
                choreographer = Choreographer.getInstance()
                choreographer!!.postFrameCallback(frame)
            }
            check(done.await(remaining(deadline).coerceAtMost(1_000L), TimeUnit.MILLISECONDS)) { "Fresh frame did not commit before deadline" }
            return result.get().getOrThrow()
        } finally {
            val cleanup = Runnable {
                choreographer?.removeFrameCallback(frame)
                observer?.takeIf { it.isAlive }?.unregisterFrameCommitCallback(commit)
            }
            val timeLeft = deadline - SystemClock.elapsedRealtime()
            if (timeLeft > 0L) onUi(timeLeft.coerceAtMost(1_000L)) { cleanup.run() }
            else mainHandler.post(cleanup) // No new blocking wait after the shared deadline.
        }
    }

    private fun copyWindowRegion(activity: Activity, bounds: Rect, deadline: Long): Bitmap {
        val bitmap = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        val lock = Any()
        var abandoned = false
        var submitted = false
        var status = PixelCopy.ERROR_UNKNOWN
        try {
            onUi(remaining(deadline)) {
                synchronized(lock) {
                    if (abandoned) return@onUi
                    submitted = true
                }
                try {
                    PixelCopy.request(activity.window, Rect(bounds), bitmap, { result ->
                        synchronized(lock) {
                            status = result
                            if (abandoned) bitmap.recycle() // Only the completed callback releases a pending target.
                            done.countDown()
                        }
                    }, mainHandler)
                } catch (error: Throwable) {
                    synchronized(lock) {
                        if (abandoned) bitmap.recycle()
                        done.countDown()
                    }
                    throw error
                }
            }
            check(done.await(remaining(deadline).coerceAtMost(1_000L), TimeUnit.MILLISECONDS)) { "PixelCopy target timed out" }
            check(status == PixelCopy.SUCCESS) { "PixelCopy failed: $status" }
            return bitmap
        } catch (error: Throwable) {
            synchronized(lock) {
                abandoned = true
                // If a request is pending, its callback owns recycling. Never recycle its live target here.
                if (!submitted || done.count == 0L) bitmap.recycle()
            }
            throw error
        }
    }

    private fun remaining(deadline: Long): Long = (deadline - SystemClock.elapsedRealtime()).also {
        check(it > 0L) { "Capture synchronization deadline exceeded" }
    }

    private fun rgbPixels(bitmap: Bitmap, bounds: Rect): IntArray {
        check(bounds.width() > 0 && bounds.height() > 0 && Rect(0, 0, bitmap.width, bitmap.height).contains(bounds))
        return IntArray(bounds.width() * bounds.height()).also { pixels ->
            bitmap.getPixels(pixels, 0, bounds.width(), bounds.left, bounds.top, bounds.width(), bounds.height())
            pixels.indices.forEach { pixels[it] = pixels[it] and 0xffffff }
        }
    }

    private fun compareRgb(reference: IntArray, actual: IntArray): JSONObject {
        check(reference.size == actual.size && reference.isNotEmpty())
        var different = 0L
        var maxDelta = 0
        var totalDelta = 0L
        for (index in reference.indices) {
            if (reference[index] != actual[index]) different++
            for (channel in 0..2) {
                val shift = channel * 8
                val delta = abs(((reference[index] shr shift) and 255) - ((actual[index] shr shift) and 255))
                maxDelta = maxOf(maxDelta, delta)
                totalDelta += delta
            }
        }
        fun hash(pixels: IntArray): String {
            val bytes = ByteBuffer.allocate(pixels.size * 4)
            pixels.forEach { bytes.putInt(it) }
            return sha256(bytes.array())
        }
        return JSONObject().put("pixels", reference.size).put("different_pixels", different).put("max_channel_delta", maxDelta)
            .put("mean_channel_delta", totalDelta.toDouble() / (reference.size * 3))
            .put("hash_encoding", "uint32 big-endian 0x00RRGGBB")
            .put("reference_rgb_sha256", hash(reference)).put("actual_rgb_sha256", hash(actual))
    }

    private fun snapshot(activity: Activity): JSONObject {
        val values = JSONArray()
        val scrolls = JSONArray()
        fun visit(view: View) {
            val visible = Rect()
            if (view is ScrollView || view.scrollX != 0 || view.scrollY != 0) {
                val position = IntArray(2).also(view::getLocationOnScreen)
                scrolls.put(JSONObject().put("id", view.id).put("class", view.javaClass.simpleName)
                    .put("x", view.scrollX).put("y", view.scrollY)
                    .put("display_rect", rect(Rect(position[0], position[1], position[0] + view.width, position[1] + view.height))))
            }
            if (view is TextView && view.isShown && view.getGlobalVisibleRect(visible)) {
                val layout = view.layout
                values.put(JSONObject().put("id", view.id).put("text", view.text.toString())
                    .put("width", view.width).put("height", view.height).put("visible", rect(visible))
                    .put("fully_visible", fullyVisible(view)).put("enabled", view.isEnabled)
                    .put("text_size_px", view.textSize.toDouble()).put("line_count", view.lineCount)
                    .put("layout_height", layout?.height ?: -1)
                    .put("content_height", view.height - view.compoundPaddingTop - view.compoundPaddingBottom)
                    .put("ellipsis_count", layout?.let { lineLayout -> (0 until lineLayout.lineCount).sumOf { lineLayout.getEllipsisCount(it) } } ?: 0))
            }
            if (view is ViewGroup) view.children().forEach(::visit)
        }
        visit(activity.window.decorView)
        val config = activity.resources.configuration
        val result = JSONObject().put("activity", activity.javaClass.simpleName).put("uptime_ms", SystemClock.uptimeMillis())
            .put("orientation", if (config.orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait")
            .put("font_scale", config.fontScale.toDouble()).put("density_dpi", activity.resources.displayMetrics.densityDpi)
            .put("window_width", activity.window.decorView.width).put("window_height", activity.window.decorView.height)
            .put("texts", values).put("scrolls", scrolls)
            .put("safe_display_rect", rect(safeDisplayRect(activity.window.decorView)))
        val insets = activity.window.decorView.rootWindowInsets
        if (insets != null) {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                result.put("system_insets", JSONArray(listOf(bars.left, bars.top, bars.right, bars.bottom)))
            } else {
                @Suppress("DEPRECATION")
                val bars = JSONArray(listOf(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom))
                result.put("system_insets", bars)
            }
        } else result.put("system_insets", JSONObject.NULL)
        if (activity is GameActivity) {
            val playfield = activity.findViewById<GameView>(R.id.game_field)
            result.put("mode", mode(activity)).put("song_id", activity.intent.getStringExtra(GameActivity.EXTRA_SONG_ID))
                .put("audio_seconds", field<GameAudioPlayer?>(activity, "player")?.positionSeconds() ?: -1.0)
                .put("playfield_width", playfield.width).put("playfield_height", playfield.height).put("accepts_input", playfield.acceptsInput)
        } else if (activity is MainActivity) {
            result.put("loaded", field<Boolean>(activity, "loadedOnce"))
                .put("selected_id", field<LibrarySong?>(activity, "selected")?.id ?: JSONObject.NULL)
                .put("song_count", field<List<LibrarySong>>(activity, "songs").size)
        }
        return result
    }

    private fun assertScreen(snapshot: JSONObject, screen: String) {
        if (screen == "library") {
            assertEquals("MainActivity", snapshot.getString("activity"))
            assertTrue(snapshot.getBoolean("loaded"))
            assertEquals(songId, snapshot.getString("selected_id"))
        } else {
            assertEquals("GameActivity", snapshot.getString("activity"))
            val expected = when (screen) { "game" -> "PLAYING"; "pause" -> "PAUSED"; else -> "RESULTS" }
            assertEquals("Captured $screen must not silently become another screen", expected, snapshot.getString("mode"))
        }
    }

    private fun configurationMatches(activity: Activity, profile: Profile) =
        activity.resources.configuration.orientation == profile.configuration &&
            abs(activity.resources.configuration.fontScale - profile.fontScale) < 0.001f

    private fun configurationMatchesSnapshot(value: JSONObject, profile: Profile) =
        value.getString("orientation") == profile.name && abs(value.getDouble("font_scale") - profile.fontScale) < 0.001

    private fun fullyVisible(view: View): Boolean {
        val visible = Rect()
        val origin = IntArray(2).also(view::getLocationOnScreen)
        val displayBounds = Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
        return view.isShown && view.width > 0 && view.height > 0 && view.getGlobalVisibleRect(visible) &&
            visible.width() >= view.width && visible.height() >= view.height && safeDisplayRect(view.rootView).contains(displayBounds)
    }

    /** Why a view counts as visible or not: its screen bounds, the part the window shows and the safe display area. */
    private fun visibility(view: View): String {
        val visible = Rect()
        val shown = view.getGlobalVisibleRect(visible)
        val origin = IntArray(2).also(view::getLocationOnScreen)
        val name = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault(view.javaClass.simpleName)
        return "$name shown=${view.isShown} size=${view.width}x${view.height} screen=(${origin[0]},${origin[1]}) " +
            "visible=$shown $visible safe=${runCatching { safeDisplayRect(view.rootView) }.getOrNull()}"
    }

    private fun safeDisplayRect(root: View): Rect {
        val position = IntArray(2).also(root::getLocationOnScreen)
        val safe = Rect(position[0], position[1], position[0] + root.width, position[1] + root.height)
        val insets = requireNotNull(root.rootWindowInsets) { "Cannot verify safe visibility without window insets" }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            safe.set(safe.left + bars.left, safe.top + bars.top, safe.right - bars.right, safe.bottom - bars.bottom)
        } else {
            val cutout = insets.displayCutout
            @Suppress("DEPRECATION")
            safe.set(safe.left + maxOf(insets.systemWindowInsetLeft, cutout?.safeInsetLeft ?: 0),
                safe.top + maxOf(insets.systemWindowInsetTop, cutout?.safeInsetTop ?: 0),
                safe.right - maxOf(insets.systemWindowInsetRight, cutout?.safeInsetRight ?: 0),
                safe.bottom - maxOf(insets.systemWindowInsetBottom, cutout?.safeInsetBottom ?: 0))
        }
        check(!safe.isEmpty) { "System insets leave no safe display area" }
        return safe
    }

    private fun scrollTo(view: View) {
        scrollTogether(view, view)
    }

    private fun scrollTogether(first: View, last: View) {
        check(first.isShown && last.isShown)
        fun scrollOf(view: View): ScrollView? {
            var ancestor = view.parent
            while (ancestor is View && ancestor !is ScrollView) ancestor = ancestor.parent
            return ancestor as? ScrollView
        }
        // The targets may sit in different groups (the results' score on the disc, its medal beside it), never in
        // different scrolling containers. A screen built to fit without scrolling (the results, checked for small
        // screens by RecapFitInstrumentedTest) must already show both whole.
        val scroll = scrollOf(first) ?: run {
            check(scrollOf(last) == null && fullyVisible(first) && fullyVisible(last)) {
                "Targets are clipped on a screen that cannot scroll: ${visibility(first)}; ${visibility(last)}"
            }
            return
        }
        check(scrollOf(last) === scroll) { "Targets scroll in different containers" }
        fun bounds(view: View): Rect {
            check(view.width > 0 && view.height > 0) { "Cannot scroll an unmeasured target" }
            val origin = IntArray(2).also(view::getLocationOnScreen)
            return Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
        }
        fun targets() = bounds(first).apply { union(bounds(last)) }
        val viewport = bounds(scroll).apply {
            left += scroll.paddingLeft; top += scroll.paddingTop
            right -= scroll.paddingRight; bottom -= scroll.paddingBottom
        }
        val visible = Rect()
        check(scroll.getGlobalVisibleRect(visible)) { "ScrollView has no visible viewport" }
        // getGlobalVisibleRect uses root coordinates; targets and insets use screen coordinates.
        val rootOrigin = IntArray(2).also(scroll.rootView::getLocationOnScreen)
        visible.offset(rootOrigin[0], rootOrigin[1])
        check(viewport.intersect(visible) && viewport.intersect(safeDisplayRect(scroll.rootView)) && !viewport.isEmpty) {
            "ScrollView has no padded viewport inside the safe display area"
        }
        val before = targets()
        check(before.width() <= viewport.width() && before.height() <= viewport.height()) {
            "Combined targets $before cannot fit the padded safe viewport $viewport"
        }
        check(before.left >= viewport.left && before.right <= viewport.right) {
            "Vertical ScrollView cannot reveal horizontally clipped targets: $before / $viewport"
        }
        val delta = when {
            before.top < viewport.top -> before.top - viewport.top
            before.bottom > viewport.bottom -> before.bottom - viewport.bottom
            else -> 0
        }
        // requestRectangleOnScreen may align against the outer ScrollView bounds and
        // leave content beneath its inset padding. Move only the required screen delta.
        scroll.scrollBy(0, delta)
        val after = targets()
        check(viewport.contains(after) && fullyVisible(first) && fullyVisible(last)) {
            "Scroll clamped before targets became fully visible: before=$before delta=$delta after=$after viewport=$viewport"
        }
    }

    private fun clickVisible(activity: Activity, view: View) {
        check(fullyVisible(view) && view.isEnabled) { "Refusing an offscreen/disabled action: ${(view as? TextView)?.text ?: view.contentDescription}" }
        val point = IntArray(2).also(view::getLocationInWindow)
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now, action, point[0] + view.width / 2f, point[1] + view.height / 2f, 0)
            try { check(activity.dispatchTouchEvent(event)) { "Visible UI action was not handled" } } finally { event.recycle() }
        }
    }

    private fun dispatchLaneTap(activity: GameActivity, lane: Int, eventTime: Long) {
        val view = activity.findViewById<GameView>(R.id.game_field)
        check(view.acceptsInput && fullyVisible(view)) { "Live playfield is not fully visible and interactive" }
        val origin = IntArray(2).also(view::getLocationInWindow)
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(eventTime, eventTime, action,
                origin[0] + view.width * (lane + 0.5f) / 3f, origin[1] + view.height * 0.8f, 0)
            try { check(activity.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
    }

    private data class Anchor(val mediaUs: Long, val nanoTime: Long, val rate: Double, val sampledNanos: Long, val uptime: Long) {
        fun now() = mediaUs / 1_000_000.0 + (sampledNanos - nanoTime) / 1_000_000_000.0 * rate
        fun uptimeAt(seconds: Double) = (uptime + (nanoTime - sampledNanos) / 1_000_000.0 +
            (seconds - mediaUs / 1_000_000.0) / rate * 1000.0).roundToLong()
    }

    /**
     * The audio clock of the game's AudioTrack transport (the game no longer plays through MediaPlayer): the source time at
     * the transport's latest correlation of a native frame with system time, only from an AudioTrack timestamp.
     */
    private fun awaitAnchor(player: GameAudioPlayer, minimum: Double): Anchor {
        val deadline = SystemClock.elapsedRealtime() + 6_000L
        do {
            val transport = field<GuardedPcmAudioTrackPlayer?>(player, "transport")
            val uptime = SystemClock.uptimeMillis()
            val nanos = System.nanoTime()
            val timeline = transport?.currentTimeline()
            if (timeline != null && timeline.authority == GuardedPcmAudioTrackPlayer.ClockKind.AUDIO_TIMESTAMP) {
                val sourceFrame = timeline.sourceBaseFrame + (timeline.correlationFrame - timeline.firstSourceNativeFrame)
                val anchor = Anchor(sourceFrame * 1_000_000L / timeline.sampleRate, timeline.correlationNanos, 1.0, nanos, uptime)
                if (anchor.now() >= minimum) return anchor
            }
            SystemClock.sleep(5)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Native clock did not reach next UI fixture tap")
    }

    /** A control known by its accessible name, such as the carousel's arrows. */
    private fun viewDescribed(activity: Activity, description: String): View {
        val found = mutableListOf<View>()
        fun visit(view: View) {
            if (view.isShown && view.contentDescription?.toString() == description) found += view
            if (view is ViewGroup) view.children().forEach(::visit)
        }
        visit(activity.window.decorView)
        return found.singleOrNull() ?: error("No single visible control named $description: ${found.size}")
    }

    private fun awaitMain(description: String, timeoutMs: Long = 20_000L, predicate: (MainActivity) -> Boolean) =
        await(description, timeoutMs) { onUi { findMain()?.let { remember(it); predicate(it) } ?: false } }

    private fun awaitGame(description: String, timeoutMs: Long = 20_000L, predicate: (GameActivity) -> Boolean) =
        await(description, timeoutMs) {
            val resumed = onUi { resumed().filterIsInstance<GameActivity>().any { it.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) == songId } }
            resumed && onGame(predicate)
        }

    private fun await(description: String, timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            if (predicate()) return
            SystemClock.sleep(10)
        } while (SystemClock.elapsedRealtime() < deadline)
        report.put("await_failure", description)
        runCatching { onUi { snapshot(ownedResumed()) } }.getOrNull()?.let { report.put("await_snapshot", it) }
        error("UI did not reach $description within ${timeoutMs}ms")
    }

    private fun <T : Any> onGame(action: (GameActivity) -> T): T = gameUi.onActivity { remember(it); action(it) }
    private fun <T> onMain(action: (MainActivity) -> T): T = onUi { action(requireNotNull(findMain()).also(::remember)) }
    private fun resumed() = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(LifecycleStage.RESUMED)
    private fun findMain() = resumed().filterIsInstance<MainActivity>().singleOrNull { it.intent.getStringExtra(QA_TOKEN) == nonce.toString() }
    private fun ownedResumed(): Activity = resumed().single {
        (it is GameActivity && ::songId.isInitialized && it.intent.getStringExtra(GameActivity.EXTRA_SONG_ID) == songId) ||
            (it is MainActivity && it.intent.getStringExtra(QA_TOKEN) == nonce.toString())
    }

    private fun <T> onUi(timeoutMs: Long = 5_000L, action: () -> T): T {
        check(Looper.myLooper() != Looper.getMainLooper())
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<T>>()
        val command = Runnable { try { result.set(runCatching(action)) } finally { done.countDown() } }
        check(mainHandler.post(command))
        if (!done.await(timeoutMs.coerceAtMost(5_000L), TimeUnit.MILLISECONDS)) {
            mainHandler.removeCallbacks(command)
            error("Bounded UI operation timed out")
        }
        return result.get().getOrThrow()
    }

    private fun remember(activity: Activity) {
        if (activities.add(activity)) workers += field<ExecutorService>(activity, if (activity is MainActivity) "background" else "worker")
        if (activity is GameActivity) field<GameAudioPlayer?>(activity, "player")?.let { transportThreads += field<Thread>(it, "thread") }
    }

    private fun closeActivities() {
        onUi {
            // Public lifecycle cleanup only, never rewrite mode, time, score or source.
            // requestedOrientation belongs to these Activity records; finishing them
            // removes it. Resetting it first could recreate an untracked MainActivity.
            activities.filterNot { it.isDestroyed }.forEach {
                if (!it.isFinishing) it.finish()
            }
        }
        scenario?.close()
        scenario = null
        await("owned Activities destroyed", 10_000) { onUi { activities.all { it.isDestroyed } } }
        workers.forEach { check(it.awaitTermination(5, TimeUnit.SECONDS)) { "Owned Activity still has background work" } }
        transportThreads.forEach { it.join(5_000); check(!it.isAlive) { "Owned audio transport is still releasing" } }
    }

    private fun readFont(): String? = shell("settings --user 0 list system").lineSequence()
        .singleOrNull { it.startsWith("font_scale=") }?.substringAfter('=')
    private fun setFont(value: String?) {
        if (value == null) shell("settings --user 0 delete system font_scale")
        else { require(value.matches(Regex("[0-9]+(?:\\.[0-9]+)?"))); shell("settings --user 0 put system font_scale $value") }
        check(readFont() == value) { "Guest font setting readback differs" }
    }
    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText().also { value -> check(value.length <= 65_536) } }

    private fun writeReport() {
        val atomic = AtomicFile(File(evidence, "report.json"))
        val stream = atomic.startWrite()
        try { stream.write(report.toString(2).toByteArray(Charsets.UTF_8)); stream.fd.sync(); atomic.finishWrite(stream) }
        catch (error: Throwable) { atomic.failWrite(stream); throw error }
    }
    private fun announceEvidence() = instrumentation.sendStatus(2, Bundle().apply {
        putString("stream", "\nUI evidence: ${evidence.absolutePath}\n")
    })
    private fun ViewGroup.children() = (0 until childCount).map(::getChildAt)
    private fun mode(activity: GameActivity) = field<Any>(activity, "mode").toString()
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private fun rect(value: Rect) = JSONArray(listOf(value.left, value.top, value.right, value.bottom))
    private fun sha256(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun writeWave(file: File) {
        val rate = 22050
        val frames = rate * 20
        val bytes = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        val random = Random(nonce.mostSignificantBits xor nonce.leastSignificantBits)
        repeat(frames) { index ->
            val time = index.toDouble() / rate
            val phase = (time - 1.0) % 4.0
            val pulse = if (time >= 1.0) sin(2 * PI * 90 * phase) * exp(-phase * 32) * 0.7 else 0.0
            bytes.putShort(((pulse + random.nextDouble(-0.0005, 0.0005)) * 32767).toInt().toShort())
        }
        file.writeBytes(bytes.array())
    }

    companion object { private const val QA_TOKEN = "ui_qa_fixture_token" }
}
