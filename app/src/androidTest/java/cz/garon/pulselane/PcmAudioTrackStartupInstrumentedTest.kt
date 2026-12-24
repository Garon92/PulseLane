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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** One real timestamp-supported startup/late-event probe. It never replaces transport clocks or counters. */
@RunWith(AndroidJUnit4::class)
class PcmAudioTrackStartupInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun zeroPrimingSignedPrerollDelayedEventsAndPresentationEnd() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("silentAudioTests") == "true" && args.getString("pcmStartupQa") == "true")
        check(Build.VERSION.SDK_INT == 35)
        val owner = requireNotNull(args.getString("pcmStartupOwnerToken"))
        check(owner.matches(Regex("[a-f0-9]{32}")))
        val rows = JSONArray()
        val report = JSONObject().put("schema_version", 1).put("owner_token", owner).put("rows", rows)
            .put("scope", "native timestamp/source boundary and historical transport events; no speaker or UI calibration proof")
        var pcm: PcmAudioFile? = null; var audio: PrimedPcmAudioTrackPlayer? = null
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
            val fixture = createFixture().also { pcm = it }
            val firstTimeline = AtomicReference<PrimedPcmAudioTrackPlayer.Timeline?>()
            val completions = AtomicInteger(); val completionCallbackNanos = AtomicLong()
            val callbacksOnMain = AtomicBoolean(true)
            val player = PrimedPcmAudioTrackPlayer(fixture, object : PrimedPcmAudioTrackPlayer.Listener {
                private fun checkMain() { if (Looper.myLooper() != Looper.getMainLooper()) callbacksOnMain.set(false) }
                override fun onStateChanged(state: PrimedPcmAudioTrackPlayer.State) { checkMain() }
                override fun onPositioned(value: PrimedPcmAudioTrackPlayer.Positioned) { checkMain() }
                override fun onTimelineReady(value: PrimedPcmAudioTrackPlayer.Timeline) { checkMain(); firstTimeline.compareAndSet(null, value) }
                override fun onCompletion(snapshot: PrimedPcmAudioTrackPlayer.Snapshot) {
                    checkMain(); completionCallbackNanos.set(System.nanoTime()); completions.incrementAndGet()
                }
            }).also { audio = it }
            fun waitFor(label: String, budget: Long = 6_000, predicate: () -> Boolean) = await(label, budget) {
                player.error?.let { throw AssertionError(it) }
                check(player.state != PrimedPcmAudioTrackPlayer.State.CLOCK_UNAVAILABLE) { "Timestamp path unavailable; no source playback proof" }
                predicate()
            }
            player.prepare()
            waitFor("prepared") { player.state == PrimedPcmAudioTrackPlayer.State.READY }
            assertNull(player.positionSeconds())
            assertNull(player.currentTimeline())
            player.arm(3_000)
            waitFor("correlated armed timeline") { firstTimeline.get() != null && player.state == PrimedPcmAudioTrackPlayer.State.ARMED }
            val timeline = requireNotNull(firstTimeline.get())
            val armed = player.snapshot
            assertEquals(0L, timeline.sourceBaseFrame)
            assertEquals(RATE * 3L, timeline.requestedPrerollFrames)
            assertEquals(0L, timeline.sourceFramesSubmittedAtReady)
            assertTrue(timeline.zeroFramesSubmittedAtReady > 0)
            assertTrue(timeline.firstSourceNativeFrame >= timeline.zeroFramesSubmittedAtReady)
            assertEquals(0L, player.playbackStartUptimeMillis)
            assertTrue(requireNotNull(player.positionSeconds()) < 0)
            assertTrue(requireNotNull(player.prerollRemainingSeconds()) > 0)
            rows.put(snapshotRow("armed", armed).put("native", readNative(player)))

            // Schedule from an independently read native anchor, then capture a new anchor at each real event time.
            val reference = readNative(player)
            check(reference.getBoolean("timestamp_available"))
            val startNanos = reference.getLong("timestamp_nanos") +
                (timeline.firstSourceNativeFrame - reference.getLong("timestamp_frame")) * 1_000_000_000L / RATE
            waitUntil(startNanos - 200_000_000L, 4_000)
            rows.put(checkDelayedEvent(player, timeline, "negative_preroll", -0.30..-0.10))
            waitUntil(startNanos + 250_000_000L, 1_000)
            waitFor("source playback") { player.state == PrimedPcmAudioTrackPlayer.State.PLAYING }
            rows.put(checkDelayedEvent(player, timeline, "source_event", 0.10..0.45))
            val playing = player.snapshot
            assertEquals(timeline.firstSourceNativeFrame, requireNotNull(playing.firstSourceSubmittedNativeFrame))
            assertEquals(0L, requireNotNull(playing.firstWriteSourceFrame))
            assertEquals(expectedPrefix(0, playing.firstWritePrefixHex.length / 2), playing.firstWritePrefixHex)
            assertTrue(requireNotNull(playing.firstSourceWriteNanos) >= requireNotNull(playing.timelineReadyNanos))
            assertEquals(timeline.firstSourceNativeFrame, playing.zeroWrittenFrames)
            assertTrue(player.playbackStartUptimeMillis > 0)
            val actual = readNative(player)
            val nativeStart = actual.getLong("timestamp_nanos") +
                (timeline.firstSourceNativeFrame - actual.getLong("timestamp_frame")) * 1_000_000_000L / RATE
            val observedStart = actual.getLong("event_uptime_ms") + (nativeStart - actual.getLong("event_nanos")) / 1_000_000
            assertTrue("Source-start uptime is native-correlated", abs(player.playbackStartUptimeMillis - observedStart) <= 25)
            rows.put(snapshotRow("source_playing", playing).put("native", actual))

            waitFor("presentation-tail completion", 4_000) { player.state == PrimedPcmAudioTrackPlayer.State.COMPLETED && completions.get() == 1 }
            val finished = player.snapshot
            val terminal = requireNotNull(finished.completion)
            assertEquals(timeline.firstSourceNativeFrame + fixture.frameCount, finished.writtenFrames)
            assertEquals(fixture.frameCount, finished.sourceWrittenFrames)
            assertEquals(finished.writtenFrames, finished.playbackHeadFrames)
            assertEquals(finished.writtenFrames, terminal.endNativeFrame)
            assertTrue(completionCallbackNanos.get() >= terminal.estimatedEndNanos)
            assertEquals(fixture.durationSeconds, requireNotNull(player.positionSeconds()), 0.0)
            val late = requireNotNull(player.positionAtEventTime(terminal.estimatedEndUptimeMs - 80, timeline.epoch))
            assertEquals("Terminal mapping preserves an80ms-old event", fixture.durationSeconds - .080, late, .005)
            rows.put(snapshotRow("completed", finished).put("native", readNative(player))
                .put("callback_nanos", completionCallbackNanos.get()).put("terminal_event_seconds", late))

            // Actual cancellation during zero-only priming/arming, then direct play with no extra3s countdown.
            player.arm(3_000)
            waitFor("new zero-only segment") { player.state == PrimedPcmAudioTrackPlayer.State.PRIMING || player.state == PrimedPcmAudioTrackPlayer.State.ARMED }
            val cancelledEpoch = player.snapshot.epoch
            assertEquals(0L, player.snapshot.sourceWrittenFrames)
            val pause = player.pauseAtFrame(1_234)
            waitFor("paused priming") { player.positioned?.requestId == pause && player.state == PrimedPcmAudioTrackPlayer.State.PAUSED }
            assertNull(player.positionSeconds())
            assertNull(player.positionAtEventTime(SystemClock.uptimeMillis(), cancelledEpoch))
            player.play()
            waitFor("direct play after priming") { player.state == PrimedPcmAudioTrackPlayer.State.PLAYING && player.snapshot.sourceWrittenFrames > 0 }
            val direct = player.snapshot
            assertEquals(0L, direct.requestedPrerollFrames)
            assertEquals(1_234L, requireNotNull(direct.firstWriteSourceFrame))
            assertEquals(expectedPrefix(1_234, direct.firstWritePrefixHex.length / 2), direct.firstWritePrefixHex)
            assertTrue(callbacksOnMain.get())
            rows.put(snapshotRow("direct_after_pause", direct).put("native", readNative(player)))
            report.put("status", "passed").put("pcm_sha256", fixture.pcmSha256)
                .put("source_frames", fixture.frameCount).put("sample_rate", RATE).put("channels", CHANNELS)
                .put("event_tolerance_ms", 25).put("source_start_tolerance_ms", 25)
        } catch (problem: Throwable) {
            failure = problem; report.put("status", "failed").put("error", problem.toString())
            audio?.let { rows.put(snapshotRow("failure_state", it.snapshot)) }
        } finally {
            fun cleanup(action: () -> Unit) { try { action() } catch (problem: Throwable) {
                if (failure == null) failure = problem else failure!!.addSuppressed(problem)
            } }
            cleanup { audio?.release(); playerClosed = audio == null || audio!!.awaitReleased(6_000); check(playerClosed) }
            cleanup { if (playerClosed) { pcm?.close(); fixtureRemoved = pcm?.directory?.exists() != true } }
            cleanup { scenario?.close(); foregroundClosed = hostWorker?.awaitTermination(5, TimeUnit.SECONDS) != false; check(foregroundClosed) }
            report.put("cleanup", JSONObject().put("player_joined", playerClosed).put("fixture_removed", fixtureRemoved)
                .put("foreground_closed", foregroundClosed))
            if (failure != null) report.put("status", "failed")
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPCM startup observation: $report\n") })
        }
        failure?.let { throw it }
    }

    private fun checkDelayedEvent(player: PrimedPcmAudioTrackPlayer, timeline: PrimedPcmAudioTrackPlayer.Timeline,
                                  label: String, phase: ClosedFloatingPointRange<Double>): JSONObject {
        val native = readNative(player)
        check(native.getBoolean("timestamp_available"))
        val eventNanos = native.getLong("event_nanos")
        val expected = (timeline.sourceBaseFrame + native.getLong("timestamp_frame") - timeline.firstSourceNativeFrame).toDouble() / RATE +
            (eventNanos - native.getLong("timestamp_nanos")) / 1_000_000_000.0
        assertTrue("Known event is in its intended phase", expected in phase)
        waitUntil(eventNanos + 80_000_000L, 1_000)
        val actual = requireNotNull(player.positionAtEventTime(native.getLong("event_uptime_ms"), timeline.epoch))
        val delivered = System.nanoTime()
        val current = requireNotNull(player.positionSeconds())
        assertEquals("Event mapping uses original uptime, not delivery time", expected, actual, .025)
        assertTrue("Current position must advance beyond the delayed event", current - actual >= .050)
        return JSONObject().put("label", label).put("native_event", native).put("expected_source_seconds", expected)
            .put("mapped_source_seconds", actual).put("delivery_nanos", delivered).put("current_source_seconds", current)
            .put("error_ms", (actual - expected) * 1000).put("snapshot", snapshotRow(label, player.snapshot))
    }

    private fun snapshotRow(label: String, value: PrimedPcmAudioTrackPlayer.Snapshot) = JSONObject()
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
        .put("completion", value.completion?.let { JSONObject().put("epoch", it.epoch).put("correlation_frame", it.correlationFrame)
            .put("correlation_nanos", it.correlationNanos).put("end_native_frame", it.endNativeFrame)
            .put("estimated_end_nanos", it.estimatedEndNanos).put("estimated_end_uptime_ms", it.estimatedEndUptimeMs)
            .put("observed_head_frames", it.observedHeadFrames).put("captured_nanos", it.capturedNanos) } ?: JSONObject.NULL)

    private fun readNative(player: PrimedPcmAudioTrackPlayer): JSONObject {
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
    private fun createFixture(): PcmAudioFile {
        val directory = File(context.cacheDir.canonicalFile, "pcm-${UUID.randomUUID()}")
        check(directory.mkdir())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(File(directory, "audio.pcm")).use { output ->
                val block = ByteArray(1024 * CHANNELS * 2)
                var frame = 0L
                while (frame < RATE * 2L) {
                    val count = minOf(1024L, RATE * 2L - frame).toInt()
                    repeat(count * CHANNELS * 2) { i -> block[i] = fixtureByte(frame, i) }
                    output.write(block, 0, count * CHANNELS * 2); digest.update(block, 0, count * CHANNELS * 2); frame += count
                }
            }
            val metadata = "{\"fixture\":\"known frame code; no decoder\",\"rate\":$RATE,\"channels\":$CHANNELS}"
            File(directory, "metadata.json").writeText(metadata)
            File(directory, "buffers.tsv").writeText("first_frame\tframe_count\tpresentation_time_us\tflags\n")
            return PcmAudioFile(directory, RATE, CHANNELS, RATE * 2L, hex(digest.digest()), metadata)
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
