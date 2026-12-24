package cz.garon.pulselane

import android.content.Intent
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.TapGame

/** Isolated actual AudioTrack probes. FORCE_UNAVAILABLE skips only transport getTimestamp, never native head. */
@RunWith(AndroidJUnit4::class)
class PcmAudioTrackGuardedInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun independentPreEofEventRemainsMappableAfterCompletion() = runProbe("independent_pre_eof",
        GuardedPcmAudioTrackPlayer.TimestampPolicy.AUTO, 3) {
        start()
        assertEquals(GuardedPcmAudioTrackPlayer.ClockKind.AUDIO_TIMESTAMP, player.snapshot.clockKind)
        // Direct policy regression: a75ms observation gap with >100ms ACTUAL queued reserve.
        // Hold the native guard as well; this is explicit fault injection, not synthetic head/clock data.
        val worker = field<Handler>(player, "worker"); val guard = field<ReentrantLock>(player, "guard")
        val entered = CountDownLatch(1); val releaseGate = CountDownLatch(1); val exited = CountDownLatch(1)
        val began = AtomicLong(); val ended = AtomicLong(); val hardRelease = AtomicBoolean()
        val gateError = AtomicReference<Throwable?>(); val beforeNative = AtomicReference<JSONObject?>()
        val before = player.snapshot
        val gate = Runnable { guard.withLock {
            try {
                val native = requireNotNull(field<AudioTrack?>(player, "track"))
                val head = native.playbackHeadPosition.toLong() and 0xffffffffL
                val written = field<Long>(player, "written")
                val now = System.nanoTime()
                val verified = field<Long>(player, "lastVerifiedTimestampNanos")
                val reserveMs = (written - head) * 1000.0 / RATE
                beforeNative.set(JSONObject().put("observed_nanos", now).put("head_frames", head)
                    .put("written_frames", written).put("queued_reserve_ms", reserveMs)
                    .put("underruns", native.underrunCount).put("last_verified_timestamp_nanos", verified))
                check(reserveMs > 100.0 && now - verified < 100_000_000L) {
                    "INCONCLUSIVE:75ms policy gate lacks >100ms queued reserve or current timestamp"
                }
                began.set(System.nanoTime()); entered.countDown()
                if (!releaseGate.await(150, TimeUnit.MILLISECONDS)) hardRelease.set(true)
            } catch (problem: Throwable) { gateError.set(problem); entered.countDown() }
            finally { ended.set(System.nanoTime()); exited.countDown() }
        } }
        try {
            check(worker.post(gate)); check(entered.await(2, TimeUnit.SECONDS))
            gateError.get()?.let { throw it }
            waitUntil(began.get() + 75_000_000L, 1_000)
        } finally {
            releaseGate.countDown(); worker.removeCallbacks(gate)
            check(exited.await(2, TimeUnit.SECONDS))
        }
        gateError.get()?.let { throw it }
        rows.put(JSONObject().put("label", "timestamp_75ms_policy_gate").put("native_before", beforeNative.get())
            .put("begin_nanos", began.get()).put("end_nanos", ended.get()).put("hard_release", hardRelease.get())
            .put("fault_injection", "actual audio worker/native guard75ms target;150ms self-release; head/clock unchanged"))
        check(!hardRelease.get() && ended.get() - began.get() in 70_000_000L..100_000_000L) {
            "INCONCLUSIVE:75ms policy target missed its70..100ms observation band"
        }
        waitHealthy("timestamp recovered after observed gap", 1_000) {
            player.snapshot.health == GuardedPcmAudioTrackPlayer.Health.VERIFIED &&
                player.snapshot.revalidationCount > before.revalidationCount &&
                (player.snapshot.lastRevalidationGapNanos ?: 0) > 50_000_000L
        }
        val recovered = player.snapshot
        assertEquals(requireNotNull(beforeNative.get()).getInt("underruns"), recovered.underruns)
        assertTrue(recovered.lastVerifiedTimestampNanos > ended.get())
        assertEquals(GuardedPcmAudioTrackPlayer.ClockKind.AUDIO_TIMESTAMP, recovered.clockKind)
        rows.put(snapshotRow("timestamp_revalidated_without_underrun", recovered).put("native", readNative(player)))
        val native = captureAt(2.85)
        val expected = sourceSeconds(native)
        check(expected in 2.81..2.90) { "INCONCLUSIVE: pre-EOF capture missed registered window" }
        assertEquals(GuardedPcmAudioTrackPlayer.State.PLAYING, player.state)
        rows.put(JSONObject().put("label", "captured_while_playing").put("native", native).put("expected", expected))
        val acceptedNoOp = player.play()
        readNative(player) // FIFO fence: the real no-op play command is accepted before completion.
        waitHealthy("completed", 3_000) { player.state == GuardedPcmAudioTrackPlayer.State.COMPLETED && completions.get() == 1 }
        // The expected value comes ONLY from the earlier running native anchor, not the final completion anchor.
        val mapped = mapping(native)
        assertEquals(expected, requireNotNull(mapped.sourceSeconds), .025)
        val game = game(3.0, listOf(Note(2.85, 0, 0)))
        assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED,
            commit(mapped) { check(game.tap(0, requireNotNull(mapped.sourceSeconds)) != null) })
        assertEquals(1, game.judgedNotes)
        assertTrue(game.score > 0)
        val terminal = requireNotNull(player.completionAnchor)
        assertEquals(acceptedNoOp, terminal.acceptedPlaySerial)
        assertEquals(timeline.acceptedPlaySerial, player.snapshot.sourceStartPlaySerial)
        val independentlyEstimatedEnd = native.getLong("timestamp_nanos") +
            (timeline.firstSourceNativeFrame + fixture.frameCount - native.getLong("timestamp_frame")) * 1_000_000_000L / RATE
        rows.put(snapshotRow("completed", player.snapshot).put("earlier_native", native)
            .put("mapped", mappingJson(mapped)).put("error_ms", (requireNotNull(mapped.sourceSeconds) - expected) * 1000)
            .put("independent_expected_end_nanos", independentlyEstimatedEnd)
            .put("final_minus_earlier_end_ms", (terminal.estimatedEndNanos - independentlyEstimatedEnd) / 1_000_000.0)
            .put("score", game.score))
        waitUntil(terminal.estimatedEndNanos + 110_000_000L, 1_000)
        assertTrue(player.canPublishResult())
        waitUntil(terminal.estimatedEndNanos + 650_000_000L, 1_000)
        var finalWatermark = 0.0
        waitHealthy("delayed terminal advance", 1_000) {
            player.advanceWatermark(timeline.epoch, 100.0) { finalWatermark = it; game.advance(it) } == GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED
        }
        assertEquals(3.5, finalWatermark, .000001)
        rows.put(JSONObject().put("label", "delayed_terminal_advance").put("source_seconds", finalWatermark))
    }

    @Test fun forcedNativeHeadMapsFreshAndEightyMsDelayedEvents() = runProbe("forced_head_events",
        GuardedPcmAudioTrackPlayer.TimestampPolicy.FORCE_UNAVAILABLE_FOR_TEST, 3) {
        start()
        assertEquals(GuardedPcmAudioTrackPlayer.ClockKind.PLAYBACK_HEAD, player.snapshot.clockKind)
        assertEquals("forced_unavailable_for_test", player.snapshot.timestampDecision)
        assertNull(player.snapshot.timestampFrame)
        assertTrue(player.snapshot.headObservationCount >= 150)
        assertTrue(requireNotNull(player.snapshot.uncertaintySeconds) <= .025)
        val game = game(3.0, listOf(Note(.4, 0, 0), Note(.7, 1, 0)))
        var firstNative: JSONObject? = null
        for ((index, time) in listOf(.4, .7).withIndex()) {
            val native = captureAt(time)
            if (index == 0) firstNative = native
            val expected = sourceSeconds(native)
            check(abs(expected - time) <= .030) { "INCONCLUSIVE: independent event scheduling missed window" }
            val delivery = if (index == 0) 0L else 80_000_000L
            waitUntil(native.getLong("event_nanos") + delivery, 1_000)
            val requested = System.nanoTime()
            val mapped = mapping(native)
            val delivered = System.nanoTime()
            assertEquals("Same25ms transport tolerance as timestamp path", expected, requireNotNull(mapped.sourceSeconds), .025)
            assertTrue(requireNotNull(mapped.uncertaintySeconds) <= .025)
            assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED,
                commit(mapped) { check(game.tap(index, requireNotNull(mapped.sourceSeconds)) != null) })
            rows.put(snapshotRow("head_event_$index", player.snapshot).put("native_reference", native)
                .put("mapped", mappingJson(mapped)).put("expected", expected).put("request_nanos", requested)
                .put("mapped_delivery_nanos", delivered).put("intentional_delivery_delay_ns", delivery)
                .put("error_ms", (requireNotNull(mapped.sourceSeconds) - expected) * 1000).put("score", game.score))
        }
        assertEquals(2, game.judgedNotes)
        assertTrue(game.score > 0)
        var advanced = Double.NEGATIVE_INFINITY
        waitHealthy("advance available", 1_000) {
            player.advanceWatermark(timeline.epoch, 100.0) { advanced = it; game.advance(it) } == GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED
        }
        assertTrue("Advance remains behind the render estimate", advanced <= requireNotNull(player.positionSeconds()) - .070)
        rows.put(JSONObject().put("label", "advance_grace").put("safe_source_seconds", advanced)
            .put("current_render_seconds", player.positionSeconds()).put("judged", game.judgedNotes))
        // Retention500ms does not authorize a hit earlier than the actual committed watermark.
        val oldNative = requireNotNull(firstNative)
        check(System.nanoTime() - oldNative.getLong("event_nanos") < 500_000_000L) { "INCONCLUSIVE: old event exceeds retention" }
        val late = mapping(oldNative)
        assertTrue(requireNotNull(late.sourceSeconds) < advanced - 1e-9)
        val scoreBefore = game.score; val judgedBefore = game.judgedNotes; val straysBefore = game.strayTapCount
        var mutationCalls = 0; var decision = GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
        await("late watermark guard", 1_000) {
            decision = player.commitEvent(late) { mutationCalls++; game.tap(0, requireNotNull(late.sourceSeconds)) }
            decision != GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
        }
        assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.INTERRUPTED, decision)
        assertEquals(0, mutationCalls)
        assertEquals(scoreBefore, game.score); assertEquals(judgedBefore, game.judgedNotes); assertEquals(straysBefore, game.strayTapCount)
        assertEquals("event_older_than_committed_watermark", player.interruption?.reason)
        assertTrue(player.attemptInvalid); assertFalse(player.canPublishResult())
        rows.put(snapshotRow("intentional_late_watermark_interruption", player.snapshot).put("retained_mapping", mappingJson(late))
            .put("committed_source_watermark", advanced).put("mutation_calls", mutationCalls)
            .put("score_before", scoreBefore).put("score_after", game.score).put("strays_before", straysBefore).put("strays_after", game.strayTapCount))
    }

    @Test fun actualWriterStarvationInterruptsWithoutFurtherScoreOrRecord() = runProbe("actual_underrun_fence",
        GuardedPcmAudioTrackPlayer.TimestampPolicy.AUTO, 4) {
        start()
        val game = game(4.0, listOf(Note(.4, 0, 0), Note(1.2, 1, 0)))
        val first = mapping(captureAt(.4))
        assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED,
            commit(first) { check(game.tap(0, requireNotNull(first.sourceSeconds)) != null) })
        assertEquals(1, game.judgedNotes)
        val beforeScore = game.score
        // A real mapped event remains uncommitted when native health is lost, not a manufactured clock.
        val pending = mapping(readNative(player))
        val worker = field<Handler>(player, "worker")
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val exited = CountDownLatch(1)
        val began = AtomicLong(); val ended = AtomicLong(); val hardReleased = AtomicBoolean()
        val nativeGuard = field<ReentrantLock>(player, "guard")
        val before = player.snapshot
        // Starve 300 ms longer than the whole native queue holds; the queue is about half a second since task 3.4.
        val holdMs = before.nativeBufferFrames * 1000L / RATE + 300
        check(before.sourceWrittenFrames < fixture.frameCount && holdMs <= 1_500) {
            "INCONCLUSIVE:${holdMs}ms starvation cannot establish a drained source queue"
        }
        val gate = Runnable {
            nativeGuard.withLock {
                began.set(System.nanoTime()); entered.countDown()
                try { if (!release.await(holdMs + 300, TimeUnit.MILLISECONDS)) hardReleased.set(true) }
                finally { ended.set(System.nanoTime()); exited.countDown() }
            }
        }
        try {
            check(worker.post(gate)); check(entered.await(2, TimeUnit.SECONDS))
            waitUntil(began.get() + 250_000_000L, 1_000)
            var mutations = 0
            val callStart = System.nanoTime()
            assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.WAITING,
                player.commitEvent(pending) { mutations++; game.tap(1, 1.2) })
            assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.WAITING,
                player.advanceWatermark(timeline.epoch, 4.0) { mutations++; game.advance(it) })
            val ingress = player.requestEvent(SystemClock.uptimeMillis(), timeline.epoch)
            assertEquals("Both UI APIs returned while the native guard is STILL held", 1L, exited.count)
            rows.put(JSONObject().put("label", "guard_busy_ui_calls").put("calls_begin_nanos", callStart)
                .put("calls_end_nanos", System.nanoTime()).put("queued_ingress_id", ingress).put("gate_still_held", true))
            assertEquals(0, mutations)
            assertEquals(beforeScore, game.score)
            assertEquals(1, game.judgedNotes)
            assertFalse(player.canPublishResult())
            waitUntil(began.get() + holdMs * 1_000_000L, holdMs + 300)
        } finally {
            release.countDown(); worker.removeCallbacks(gate)
            check(exited.await(2, TimeUnit.SECONDS)) { "Fault injection gate failed to exit" }
        }
        check(!hardReleased.get()) { "INCONCLUSIVE: test missed ${holdMs}ms target; safety release used" }
        await("native interruption acknowledgement", 2_000) { interruptions.get() != null }
        val interruption = requireNotNull(interruptions.get())
        rows.put(snapshotRow("interrupted", player.snapshot).put("before", snapshotRow("before_gate", before))
            .put("gate_start_nanos", began.get()).put("gate_end_nanos", ended.get()).put("hard_release", hardReleased.get())
            .put("fault_injection", "audio worker holds actual native guard ${holdMs}ms target/+300ms hard release; native head not replaced")
            .put("score_before", beforeScore).put("score_after", game.score).put("judged_after", game.judgedNotes))
        assertTrue("Native counter must establish ACTUAL source starvation", interruption.underruns > before.underruns)
        // Task 8.10: starvation ends this transport, but it is a recoverable glitch, not a failed attempt.
        assertFalse(interruption.requiresRestart)
        assertTrue(player.attemptInvalid)
        assertEquals(GuardedPcmAudioTrackPlayer.State.INTERRUPTED, player.state)
        assertTrue(player.snapshot.sourceWrittenFrames < fixture.frameCount)
        assertFalse(player.canPublishResult())
        assertEquals(0L, player.play())
        await("interrupted commit gate", 1_000) {
            player.commitEvent(pending) { error("Must not commit after interruption") } == GuardedPcmAudioTrackPlayer.CommitDecision.INTERRUPTED
        }
        // A native-guard holder must also never make public release wait synchronously.
        val releaseEntered = CountDownLatch(1); val releaseGate = CountDownLatch(1); val releaseExited = CountDownLatch(1)
        val closingGate = Runnable { nativeGuard.withLock {
            releaseEntered.countDown()
            try { releaseGate.await(1, TimeUnit.SECONDS) } finally { releaseExited.countDown() }
        } }
        try {
            check(worker.post(closingGate)); check(releaseEntered.await(2, TimeUnit.SECONDS))
            val beginRelease = System.nanoTime()
            player.release()
            assertEquals("release returned before the native guard was released", 1L, releaseExited.count)
            rows.put(JSONObject().put("label", "nonblocking_release").put("begin_nanos", beginRelease)
                .put("returned_nanos", System.nanoTime()).put("gate_still_held", true))
        } finally {
            releaseGate.countDown(); worker.removeCallbacks(closingGate)
            check(releaseExited.await(2, TimeUnit.SECONDS))
        }
    }

    private inner class Probe(val fixture: PcmAudioFile, val player: GuardedPcmAudioTrackPlayer,
        val events: ConcurrentHashMap<Long, GuardedPcmAudioTrackPlayer.EventMapping>,
        val completions: AtomicInteger, val interruptions: AtomicReference<GuardedPcmAudioTrackPlayer.Interruption?>,
        val rows: JSONArray) {
        lateinit var timeline: GuardedPcmAudioTrackPlayer.Timeline
        fun start() {
            player.prepare()
            waitHealthy("ready") { player.state == GuardedPcmAudioTrackPlayer.State.READY }
            assertNull(player.positionSeconds())
            val serial = player.play()
            waitHealthy("source playing", 7_000) { player.state == GuardedPcmAudioTrackPlayer.State.PLAYING }
            timeline = requireNotNull(player.currentTimeline())
            assertEquals(serial, timeline.acceptedPlaySerial)
            assertEquals(0L, timeline.sourceFramesSubmittedAtReady)
            assertEquals(timeline.firstSourceNativeFrame, player.snapshot.zeroWrittenFrames)
            // Before the timeline is ready only a short silent lead is queued, never the whole buffer (task 3.4).
            assertTrue("Silent lead ${timeline.firstSourceNativeFrame - timeline.correlationFrame} frames",
                timeline.firstSourceNativeFrame - timeline.correlationFrame <= RATE * 15L / 100)
            assertEquals(timeline.firstSourceNativeFrame, player.snapshot.firstSourceSubmittedNativeFrame)
            assertEquals(expectedPrefix(0, player.snapshot.firstWritePrefixHex.length / 2), player.snapshot.firstWritePrefixHex)
            rows.put(snapshotRow("source_started", player.snapshot).put("native", readNative(player)))
        }
        fun waitHealthy(label: String, timeout: Long = 5_000, predicate: () -> Boolean) = await(label, timeout) {
            player.error?.let { throw AssertionError(it) }
            check(!player.attemptInvalid) { "Interrupted: ${player.interruption}" }
            check(player.state != GuardedPcmAudioTrackPlayer.State.CLOCK_UNAVAILABLE) { "INCONCLUSIVE: no stable native clock" }
            predicate()
        }
        fun sourceSeconds(native: JSONObject): Double {
            check(native.getBoolean("timestamp_available")) { "INCONCLUSIVE: independent native timestamp missing" }
            return (timeline.sourceBaseFrame + native.getLong("timestamp_frame") - timeline.firstSourceNativeFrame).toDouble() / RATE +
                (native.getLong("event_nanos") - native.getLong("timestamp_nanos")) / 1_000_000_000.0
        }
        fun captureAt(seconds: Double): JSONObject {
            val anchor = readNative(player)
            check(anchor.getBoolean("timestamp_available")) { "INCONCLUSIVE: reference timestamp unavailable" }
            val target = anchor.getLong("timestamp_nanos") +
                ((timeline.firstSourceNativeFrame + seconds * RATE - anchor.getLong("timestamp_frame")) * 1_000_000_000 / RATE).toLong()
            waitUntil(target, 4_000)
            return readNative(player)
        }
        fun commit(value: GuardedPcmAudioTrackPlayer.EventMapping, mutation: () -> Unit): GuardedPcmAudioTrackPlayer.CommitDecision {
            var result = GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
            waitHealthy("short commit guard contention", 1_000) {
                result = player.commitEvent(value, mutation)
                result != GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
            }
            return result
        }
        fun mapping(native: JSONObject): GuardedPcmAudioTrackPlayer.EventMapping {
            val id = player.requestEvent(native.getLong("event_uptime_ms"), timeline.epoch)
            waitHealthy("event outcome", 1_000) { events.containsKey(id) }
            return requireNotNull(events[id]).also { assertEquals(GuardedPcmAudioTrackPlayer.EventStatus.MAPPED, it.status) }
        }
    }

    private fun runProbe(label: String, policy: GuardedPcmAudioTrackPlayer.TimestampPolicy, seconds: Int,
                         action: Probe.() -> Unit) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("silentAudioTests") == "true" && args.getString("pcmGuardedQa") == "true")
        check(Build.VERSION.SDK_INT == 35)
        val owner = requireNotNull(args.getString("pcmGuardedOwnerToken"))
        check(owner.matches(Regex("[a-f0-9]{32}")))
        val rows = JSONArray()
        val report = JSONObject().put("schema_version", 1).put("owner_token", owner).put("case", label).put("rows", rows)
            .put("scope", "native clock/event/commit gate; no physical speaker latency, UI or phone performance proof")
        var fixture: PcmAudioFile? = null; var player: GuardedPcmAudioTrackPlayer? = null
        var scenario: ActivityScenario<GameActivity>? = null; var hostWorker: ExecutorService? = null
        var playerClosed = false; var fixtureRemoved = false; var foregroundClosed = false
        var failure: Throwable? = null
        try {
            val host = UUID.randomUUID().toString()
            scenario = ActivityScenario.launch<GameActivity>(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, host).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val ui = GameTestUi(host)
            await("foreground", 10_000) { ui.onActivity {
                hostWorker = field(it, "worker")
                it.hasWindowFocus() && field<Any>(it, "mode").toString() == "ERROR"
            } }
            val pcm = createFixture(seconds).also { fixture = it }
            val events = ConcurrentHashMap<Long, GuardedPcmAudioTrackPlayer.EventMapping>()
            val completions = AtomicInteger()
            val interruptions = AtomicReference<GuardedPcmAudioTrackPlayer.Interruption?>()
            val callbacksMain = AtomicBoolean(true)
            val audio = GuardedPcmAudioTrackPlayer(pcm, object : GuardedPcmAudioTrackPlayer.Listener {
                private fun checkMain() { if (Looper.myLooper() != Looper.getMainLooper()) callbacksMain.set(false) }
                override fun onEventMapped(value: GuardedPcmAudioTrackPlayer.EventMapping) { checkMain(); events[value.id] = value }
                override fun onCompletion(snapshot: GuardedPcmAudioTrackPlayer.Snapshot) { checkMain(); completions.incrementAndGet() }
                override fun onInterrupted(value: GuardedPcmAudioTrackPlayer.Interruption) { checkMain(); interruptions.set(value) }
            }, policy).also { player = it }
            Probe(pcm, audio, events, completions, interruptions, rows).action()
            assertTrue(callbacksMain.get())
            report.put("status", "passed").put("pcm_sha256", pcm.pcmSha256).put("sample_rate", RATE)
                .put("channels", CHANNELS).put("source_frames", pcm.frameCount).put("event_tolerance_ms", 25)
        } catch (problem: Throwable) {
            failure = problem
            report.put("status", if (problem.message?.contains("INCONCLUSIVE") == true) "inconclusive" else "failed")
                .put("error", problem.toString())
            player?.let { rows.put(snapshotRow("failure_state", it.snapshot)) }
        } finally {
            fun cleanup(action: () -> Unit) { try { action() } catch (problem: Throwable) {
                if (failure == null) failure = problem else failure!!.addSuppressed(problem)
            } }
            cleanup { player?.release(); playerClosed = player == null || player!!.awaitReleased(6_000); check(playerClosed) }
            cleanup { if (playerClosed) { fixture?.close(); fixtureRemoved = fixture?.directory?.exists() != true } }
            cleanup { scenario?.close(); foregroundClosed = hostWorker?.awaitTermination(5, TimeUnit.SECONDS) != false; check(foregroundClosed) }
            report.put("cleanup", JSONObject().put("player_joined", playerClosed).put("fixture_removed", fixtureRemoved)
                .put("foreground_closed", foregroundClosed))
            if (failure != null && report.optString("status") == "passed") report.put("status", "failed")
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPCM guarded observation: $report\n") })
        }
        failure?.let { throw it }
    }
    private fun game(duration: Double, notes: List<Note>) = TapGame(Chart(duration, Difficulty.NORMAL, "manual-guarded-pcm",
        "manual-guarded-pcm-v1", 0, null, listOf(Stage(0, 0.0, duration)), notes))
    private fun mappingJson(value: GuardedPcmAudioTrackPlayer.EventMapping) = JSONObject().put("id", value.id)
        .put("epoch", value.epoch).put("event_uptime_ms", value.eventUptimeMs).put("status", value.status.name)
        .put("source_seconds", value.sourceSeconds ?: JSONObject.NULL).put("uncertainty_seconds", value.uncertaintySeconds ?: JSONObject.NULL)
        .put("reason", value.reason ?: JSONObject.NULL)
    private fun snapshotRow(label: String, value: GuardedPcmAudioTrackPlayer.Snapshot) = JSONObject()
        .put("label", label).put("state", value.state.name).put("epoch", value.epoch).put("source_base_frame", value.baseFrame)
        .put("first_source_native_frame", value.firstSourceNativeFrame ?: JSONObject.NULL)
        .put("first_source_submitted_native_frame", value.firstSourceSubmittedNativeFrame ?: JSONObject.NULL)
        .put("kind", value.clockKind.name).put("clock_frame", value.clockTrackFrame).put("clock_nanos", value.clockNanos)
        .put("clock_observed_nanos", value.sampledNanos).put("written_frames", value.writtenFrames)
        .put("source_written_frames", value.sourceWrittenFrames).put("zero_written_frames", value.zeroWrittenFrames)
        .put("zero_frames_at_timeline_ready", value.zeroFramesAtTimelineReady ?: JSONObject.NULL)
        .put("source_frames_at_timeline_ready", value.sourceFramesAtTimelineReady ?: JSONObject.NULL)
        .put("head_frames", value.playbackHeadFrames).put("timestamp_frame", value.timestampFrame ?: JSONObject.NULL)
        .put("timestamp_nanos", value.timestampNanos ?: JSONObject.NULL).put("raw_timestamp_frame", value.rawTimestampFrame ?: JSONObject.NULL)
        .put("raw_timestamp_nanos", value.rawTimestampNanos ?: JSONObject.NULL)
        .put("raw_timestamp_observed_nanos", value.rawTimestampObservedNanos ?: JSONObject.NULL)
        .put("raw_timestamp_signed_age_ns", if (value.rawTimestampObservedNanos != null && value.rawTimestampNanos != null)
            value.rawTimestampObservedNanos - value.rawTimestampNanos else JSONObject.NULL)
        .put("timestamp_decision", value.timestampDecision).put("first_write_frame", value.firstWriteSourceFrame ?: JSONObject.NULL)
        .put("first_write_prefix_hex", value.firstWritePrefixHex).put("timeline_ready_nanos", value.timelineReadyNanos ?: JSONObject.NULL)
        .put("first_source_write_nanos", value.firstSourceWriteNanos ?: JSONObject.NULL)
        .put("playback_start_uptime_ms", value.playbackStartUptimeMillis).put("requested_preroll_frames", value.requestedPrerollFrames)
        .put("native_buffer_frames", value.nativeBufferFrames).put("underruns", value.underruns)
        .put("health", value.health.name).put("health_reason", value.healthReason ?: JSONObject.NULL)
        .put("last_verified_timestamp_nanos", value.lastVerifiedTimestampNanos).put("revalidation_count", value.revalidationCount)
        .put("last_head_gap_nanos", value.lastHeadGapNanos ?: JSONObject.NULL)
        .put("last_revalidation_reason", value.lastRevalidationReason ?: JSONObject.NULL)
        .put("last_revalidation_gap_nanos", value.lastRevalidationGapNanos ?: JSONObject.NULL)
        .put("last_revalidation_observation", value.lastRevalidationObservation?.let(::headJson) ?: JSONObject.NULL)
        .put("last_head_observation", value.lastHeadObservation?.let(::headJson) ?: JSONObject.NULL)
        .put("head_observation_count", value.headObservationCount).put("head_empirical_uncertainty_seconds", value.uncertaintySeconds ?: JSONObject.NULL)
        .put("accepted_play_serial", value.acceptedPlaySerial).put("source_start_play_serial", value.sourceStartPlaySerial).put("timestamp_policy", value.timestampPolicy)
        .put("interruption", value.interruption?.let { JSONObject().put("reason", it.reason).put("requires_restart", it.requiresRestart)
            .put("observed_nanos", it.observedNanos).put("pending_ids", JSONArray(it.pendingIds)).put("consumed_head", it.consumedHead)
            .put("underruns", it.underruns) } ?: JSONObject.NULL)
        .put("completion", value.completion?.let { JSONObject().put("epoch", it.epoch).put("correlation_frame", it.correlationFrame)
            .put("correlation_nanos", it.correlationNanos).put("end_native_frame", it.endNativeFrame)
            .put("estimated_end_nanos", it.estimatedEndNanos).put("estimated_end_uptime_ms", it.estimatedEndUptimeMs)
            .put("observed_head_frames", it.observedHeadFrames).put("captured_nanos", it.capturedNanos) } ?: JSONObject.NULL)

    private fun headJson(value: PcmHeadHistory.Observation) = JSONObject().put("epoch", value.epoch).put("frame", value.frame)
        .put("read_begin_nanos", value.readBeginNanos).put("read_end_nanos", value.readEndNanos)
        .put("uptime_ms", value.uptimeMillis).put("written_frames", value.writtenFrames)
        .put("underrun_before", value.underrunBefore).put("underrun_after", value.underrunAfter)

    private fun readNative(player: GuardedPcmAudioTrackPlayer): JSONObject {
        val handler = field<Handler>(player, "worker")
        val result = AtomicReference<Result<JSONObject>?>(); val done = CountDownLatch(1); val cancelled = AtomicBoolean()
        val command = Runnable { try { if (!cancelled.get()) result.set(runCatching {
            val track = requireNotNull(field<AudioTrack?>(player, "track"))
            val stamp = AudioTimestamp(); val available = track.getTimestamp(stamp)
            val eventUptime = SystemClock.uptimeMillis(); val eventNanos = System.nanoTime()
            JSONObject().put("event_uptime_ms", eventUptime).put("event_nanos", eventNanos)
                .put("identity", System.identityHashCode(track)).put("head_frames", track.playbackHeadPosition.toLong() and 0xffffffffL)
                .put("play_state", track.playState).put("timestamp_available", available)
                .put("timestamp_frame", if (available) stamp.framePosition else JSONObject.NULL)
                .put("timestamp_nanos", if (available) stamp.nanoTime else JSONObject.NULL)
                .put("signed_timestamp_age_ns", if (available) eventNanos - stamp.nanoTime else JSONObject.NULL)
        }) } finally { done.countDown() } }
        check(handler.post(command))
        try { check(done.await(2, TimeUnit.SECONDS)); return requireNotNull(result.get()).getOrThrow() }
        finally { cancelled.set(true); handler.removeCallbacks(command) }
    }
    private fun createFixture(seconds: Int): PcmAudioFile {
        val directory = File(context.cacheDir.canonicalFile, "pcm-${UUID.randomUUID()}")
        check(directory.mkdir())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(File(directory, "audio.pcm")).use { output ->
                val block = ByteArray(1024 * CHANNELS * 2)
                var frame = 0L
                while (frame < RATE.toLong() * seconds) {
                    val count = minOf(1024L, RATE.toLong() * seconds - frame).toInt()
                    repeat(count * CHANNELS * 2) { i -> block[i] = fixtureByte(frame, i) }
                    output.write(block, 0, count * CHANNELS * 2); digest.update(block, 0, count * CHANNELS * 2); frame += count
                }
            }
            val metadata = "{\"fixture\":\"known frame code; no decoder\",\"rate\":$RATE,\"channels\":$CHANNELS}"
            File(directory, "metadata.json").writeText(metadata)
            File(directory, "buffers.tsv").writeText("first_frame\tframe_count\tpresentation_time_us\tflags\n")
            return PcmAudioFile(directory, RATE, CHANNELS, RATE.toLong() * seconds, hex(digest.digest()), metadata)
        } catch (problem: Throwable) { directory.listFiles()?.forEach { it.delete() }; directory.delete(); throw problem }
    }
    private fun fixtureByte(startFrame: Long, byteIndex: Int): Byte {
        val frame = startFrame + byteIndex / (CHANNELS * 2); val channel = byteIndex / 2 % CHANNELS
        val value = ((frame * 17 + channel * 1009) % 12_001 - 6000).toInt()
        return (if (byteIndex % 2 == 0) value else value shr 8).toByte()
    }
    private fun expectedPrefix(frame: Long, count: Int): String {
        assertTrue(count >= CHANNELS * 2); return hex(ByteArray(count) { fixtureByte(frame, it) })
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun await(label: String, timeoutMs: Long, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) { check(SystemClock.elapsedRealtime() < end) { "$label timed out" }; SystemClock.sleep(5) }
    }
    private fun waitUntil(nanos: Long, timeoutMs: Long) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (System.nanoTime() < nanos) { check(SystemClock.elapsedRealtime() < end) { "Scheduled event timed out" }; SystemClock.sleep(1) }
    }
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private companion object { const val RATE = 22_050; const val CHANNELS = 2 }
}
