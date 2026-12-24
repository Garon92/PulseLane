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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.TapGame

/** One TS-backed EOF→silent-pause/resume scenario. Silent time is explicitly monotonic, not audio presentation. */
@RunWith(AndroidJUnit4::class)
class PcmSilentPostrollInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun realCurrentInputsSurviveCalibratedPostrollAndCancelledCountdown() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("silentAudioTests") == "true" && args.getString("pcmSilentQa") == "true")
        check(Build.VERSION.SDK_INT == 35)
        val owner = requireNotNull(args.getString("pcmSilentOwnerToken")); check(owner.matches(Regex("[a-f0-9]{32}")))
        val rows = JSONArray()
        val report = JSONObject().put("schema_version", 1).put("owner_token", owner).put("rows", rows)
            .put("scope", "actual nativeTS completion then explicit monotonic silent continuation; no speaker timing claim")
        var fixture: PcmAudioFile? = null; var player: GuardedPcmAudioTrackPlayer? = null
        var scenario: ActivityScenario<GameActivity>? = null; var hostWorker: ExecutorService? = null
        var playerClosed = false; var fixtureRemoved = false; var foregroundClosed = false; var failure: Throwable? = null
        val events = ConcurrentHashMap<Long, GuardedPcmAudioTrackPlayer.EventMapping>()
        val ready = ConcurrentHashMap<Long, GuardedPcmAudioTrackPlayer.SilentTimeline>()
        val acknowledgements = ConcurrentHashMap<Long, GuardedPcmAudioTrackPlayer.SilentPauseAcknowledgement>()
        val started = ConcurrentLinkedQueue<Long>(); val finished = ConcurrentLinkedQueue<Long>()
        val callbacksMain = AtomicBoolean(true); val nativeCompletions = AtomicInteger()
        try {
            val host = UUID.randomUUID().toString()
            scenario = ActivityScenario.launch<GameActivity>(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, host).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val ui = GameTestUi(host)
            await("foreground", 10_000) { ui.onActivity {
                hostWorker = field(it, "worker")
                it.hasWindowFocus() && field<Any>(it, "mode").toString() == "ERROR"
            } }
            val pcm = createFixture().also { fixture = it }
            val audio = GuardedPcmAudioTrackPlayer(pcm, object : GuardedPcmAudioTrackPlayer.Listener {
                private fun main() { if (Looper.myLooper() != Looper.getMainLooper()) callbacksMain.set(false) }
                override fun onCompletion(snapshot: GuardedPcmAudioTrackPlayer.Snapshot) { main(); nativeCompletions.incrementAndGet() }
                override fun onEventMapped(value: GuardedPcmAudioTrackPlayer.EventMapping) { main(); events[value.id] = value }
                override fun onSilentTimelineReady(value: GuardedPcmAudioTrackPlayer.SilentTimeline) { main(); ready[value.serial] = value }
                override fun onSilentStarted(value: GuardedPcmAudioTrackPlayer.SilentTimeline) { main(); started.add(value.serial) }
                override fun onSilentFinished(value: GuardedPcmAudioTrackPlayer.SilentTimeline) { main(); finished.add(value.serial) }
                override fun onSilentPauseSettled(value: GuardedPcmAudioTrackPlayer.SilentPauseAcknowledgement) {
                    main(); acknowledgements[value.requestId] = value
                }
            }).also { player = it }
            fun healthy(label: String, budget: Long = 5_000, predicate: () -> Boolean) = await(label, budget) {
                audio.error?.let { throw AssertionError(it) }
                check(!audio.attemptInvalid) { "Unexpected interruption: ${audio.interruption}" }
                check(audio.state != GuardedPcmAudioTrackPlayer.State.CLOCK_UNAVAILABLE) { "INCONCLUSIVE: native timestamp unavailable" }
                predicate()
            }
            fun ack(id: Long): GuardedPcmAudioTrackPlayer.SilentPauseAcknowledgement {
                check(id > 0); healthy("silent pause ACK", 2_000) { acknowledgements.containsKey(id) }
                return requireNotNull(acknowledgements[id])
            }
            fun timeline(serial: Long): GuardedPcmAudioTrackPlayer.SilentTimeline {
                check(serial > 0); healthy("silent timeline", 2_000) { ready.containsKey(serial) }
                return requireNotNull(ready[serial])
            }
            fun mapped(id: Long): GuardedPcmAudioTrackPlayer.EventMapping {
                healthy("event mapping", 1_000) { events.containsKey(id) }
                return requireNotNull(events[id]).also { assertEquals(GuardedPcmAudioTrackPlayer.EventStatus.MAPPED, it.status) }
            }
            val calibration = .250
            val game = TapGame(Chart(2.0, Difficulty.NORMAL, "manual-silent-last-note", "manual-silent-v1", 0, null,
                listOf(Stage(0, 0.0, 2.0)), listOf(Note(1.950, 0, 0))))
            audio.prepare(); healthy("prepared") { audio.state == GuardedPcmAudioTrackPlayer.State.READY }
            audio.play(); healthy("native source playing") { audio.state == GuardedPcmAudioTrackPlayer.State.PLAYING }
            assertEquals("TIMESTAMP_REQUIRED", audio.snapshot.timestampPolicy)
            assertEquals(GuardedPcmAudioTrackPlayer.ClockKind.AUDIO_TIMESTAMP, audio.snapshot.clockKind)
            healthy("native completed") { audio.state == GuardedPcmAudioTrackPlayer.State.COMPLETED && nativeCompletions.get() == 1 }
            val original = requireNotNull(audio.originalCompletionEvidence)
            val nativeSnapshot = audio.snapshot
            rows.put(JSONObject().put("label", "native_completed").put("epoch", original.epoch)
                .put("estimated_end_nanos", original.estimatedEndNanos).put("head_frames", nativeSnapshot.playbackHeadFrames)
                .put("written_frames", nativeSnapshot.writtenFrames).put("track_identity", nativeSnapshot.trackIdentity)
                .put("source_written_frames", nativeSnapshot.sourceWrittenFrames).put("underruns", nativeSnapshot.underruns))

            waitUntil(original.estimatedEndNanos + 80_000_000L, 1_000)
            val firstCutoffUptime = SystemClock.uptimeMillis(); val firstCutoffNanos = System.nanoTime()
            check(firstCutoffNanos - original.estimatedEndNanos in 75_000_000L..150_000_000L) {
                "INCONCLUSIVE: initial postroll pause missed its registered window"
            }
            val firstPauseId = audio.pauseSilentPostroll(firstCutoffUptime)
            assertEquals("Resume before a real ACK is explicit refusal", 0L, audio.armSilentPostroll(firstPauseId, 2.5, 3000))
            val firstAck = ack(firstPauseId)
            assertEquals(2.0 + (firstCutoffNanos - original.estimatedEndNanos) / 1_000_000_000.0, firstAck.sourceSeconds, .002)
            assertEquals(firstCutoffUptime, firstAck.cutoffUptimeMillis)
            assertTrue(firstAck.sourceSeconds in 2.075..2.151)
            assertFalse(audio.canPublishResult()); assertEquals(0, game.judgedNotes)
            rows.put(ackJson("first_frozen_tail", firstAck))

            val cancelledSerial = audio.armSilentPostroll(firstAck.requestId, 2.5, 3000)
            val cancelled = timeline(cancelledSerial)
            assertTrue(cancelled.epoch > original.epoch)
            assertEquals(GuardedPcmAudioTrackPlayer.SilentAuthority.SILENT_MONOTONIC, cancelled.authority)
            waitUntil(cancelled.armedNanos + 25_000_000L, 1_000)
            val cancelledAck = ack(audio.pauseSilentPostroll(SystemClock.uptimeMillis()))
            assertEquals("Pausing a countdown never advances its base", firstAck.sourceSeconds, cancelledAck.sourceSeconds, 0.0)
            assertFalse(started.contains(cancelledSerial))
            val activeSerial = audio.armSilentPostroll(cancelledAck.requestId, 2.5, 3000)
            val active = timeline(activeSerial)
            check(active.resumeNanos > cancelled.resumeNanos + 40_000_000L) { "INCONCLUSIVE: cancellation precondition window missing" }
            waitUntil(cancelled.resumeNanos + 20_000_000L, 4_000)
            assertFalse("Cancelled old timer must not emit START", started.contains(cancelledSerial))
            assertEquals(activeSerial, audio.silentPostroll?.serial)
            assertEquals(GuardedPcmAudioTrackPlayer.SilentStatus.COUNTDOWN, audio.silentPostroll?.status)
            assertEquals(firstAck.sourceSeconds, requireNotNull(audio.positionSeconds()), 0.0)
            var countdownMutation = 0
            assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.WAITING,
                audio.advanceWatermark(audio.activeInputEpoch, 100.0) { countdownMutation++ })
            assertEquals(0, countdownMutation)
            rows.put(timelineJson("cancelled_countdown", cancelled).put("cancel_ack", ackJson("cancel", cancelledAck))
                .put("replacement", timelineJson("active", active)).put("old_start_delivered", false))

            healthy("silent started", 1_000) { started.contains(activeSerial) }
            val targetRaw = 2.200 // Note1.950 + actual calibration+.250; independent manual chart target.
            val targetNanos = active.resumeNanos + ((targetRaw - active.sourceBaseSeconds) * 1_000_000_000L).toLong()
            check(System.nanoTime() < targetNanos - 10_000_000L) { "INCONCLUSIVE: main callback too late for planned current tap" }
            waitUntil(targetNanos, 1_000)
            val tapUptime = SystemClock.uptimeMillis(); val tapNanos = System.nanoTime()
            val inputId = audio.requestEvent(tapUptime, active.epoch)
            // Close at exactly the original current timestamp, with the accepted tap still outstanding.
            val scoringPauseId = audio.pauseSilentPostroll(tapUptime)
            val value = mapped(inputId)
            assertNull("ACK must not overtake an accepted uncommitted input", acknowledgements[scoringPauseId])
            assertEquals(targetRaw, requireNotNull(value.sourceSeconds), .010)
            var hitCalls = 0; var hitDecision = GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
            healthy("commit calibrated final note", 1_000) {
                hitDecision = audio.commitEvent(value) {
                    hitCalls++; check(game.tap(0, requireNotNull(value.sourceSeconds) - calibration) != null)
                }
                hitDecision != GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
            }
            assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED, hitDecision)
            assertEquals(1, hitCalls); assertEquals(1, game.perfectPlusCount); assertEquals(1_000_000, game.score)
            val scoredAck = ack(scoringPauseId)
            assertEquals(value.sourceSeconds!!, scoredAck.sourceSeconds, .000001)
            assertSame(original, audio.originalCompletionEvidence)
            assertEquals(nativeSnapshot.trackIdentity, audio.snapshot.trackIdentity)
            assertEquals(nativeSnapshot.writtenFrames, audio.snapshot.writtenFrames)
            assertEquals(nativeSnapshot.sourceWrittenFrames, audio.snapshot.sourceWrittenFrames)
            rows.put(JSONObject().put("label", "current_calibrated_tap_and_drain").put("event_uptime_ms", tapUptime)
                .put("event_nanos", tapNanos).put("mapped_raw_seconds", value.sourceSeconds).put("calibration_seconds", calibration)
                .put("note_seconds", 1.950).put("score", game.score).put("pause_ack", ackJson("scored", scoredAck)))

            // Finish this independent TS/silent method with the late-watermark guard that05 HEAD never reached.
            val finalSerial = audio.armSilentPostroll(scoredAck.requestId, 2.5, 0)
            val finalTimeline = timeline(finalSerial)
            healthy("direct silent continuation") { started.contains(finalSerial) }
            val retainedUptime = SystemClock.uptimeMillis(); val retainedNanos = System.nanoTime()
            check(requireNotNull(audio.positionSeconds()) < 2.350) { "INCONCLUSIVE: late-event test lost its remaining silent interval" }
            waitUntil(retainedNanos + 140_000_000L, 1_000)
            var committedSource = Double.NEGATIVE_INFINITY
            healthy("advance with full delivery grace", 1_000) {
                audio.advanceWatermark(finalTimeline.epoch, 100.0) { committedSource = it; game.advance(it - calibration) } ==
                    GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED
            }
            assertTrue(committedSource <= requireNotNull(audio.positionSeconds()) - .090)
            val retained = mapped(audio.requestEvent(retainedUptime, finalTimeline.epoch))
            assertTrue(requireNotNull(retained.sourceSeconds) < committedSource - 1e-9)
            var forbiddenMutations = 0; var lateDecision = GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
            await("late-watermark interruption", 1_000) {
                lateDecision = audio.commitEvent(retained) { forbiddenMutations++; game.tap(0, requireNotNull(retained.sourceSeconds) - calibration) }
                lateDecision != GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
            }
            assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.INTERRUPTED, lateDecision)
            assertEquals(0, forbiddenMutations); assertEquals(1_000_000, game.score); assertEquals(0, game.strayTapCount)
            assertEquals("event_older_than_committed_watermark", audio.interruption?.reason)
            assertFalse(audio.canPublishResult())
            assertSame(original, audio.originalCompletionEvidence)
            rows.put(JSONObject().put("label", "intentional_late_watermark_interruption").put("event_uptime_ms", retainedUptime)
                .put("received_after_ms", (System.nanoTime() - retainedNanos) / 1_000_000.0)
                .put("mapped_source_seconds", retained.sourceSeconds).put("committed_source_seconds", committedSource)
                .put("forbidden_mutations", forbiddenMutations).put("score", game.score).put("no_pb", !audio.canPublishResult()))
            assertTrue(callbacksMain.get()); assertEquals(1, nativeCompletions.get())
            report.put("status", "passed").put("pcm_sha256", pcm.pcmSha256).put("source_frames", pcm.frameCount)
                .put("sample_rate", RATE).put("channels", CHANNELS).put("started_serials", JSONArray(started.toList()))
                .put("finished_serials", JSONArray(finished.toList()))
        } catch (problem: Throwable) {
            failure = problem
            report.put("status", if (problem.message?.contains("INCONCLUSIVE") == true) "inconclusive" else "failed")
                .put("error", problem.toString())
            player?.let { report.put("failure_state", it.state.name).put("interruption", it.interruption?.reason ?: JSONObject.NULL)
                .put("silent", it.silentPostroll?.let { value -> timelineJson("failure", value) } ?: JSONObject.NULL) }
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
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPCM silent postroll observation: $report\n") })
        }
        failure?.let { throw it }
    }
    private fun ackJson(label: String, value: GuardedPcmAudioTrackPlayer.SilentPauseAcknowledgement) = JSONObject()
        .put("label", label).put("request_id", value.requestId).put("epoch", value.epoch)
        .put("source_seconds", value.sourceSeconds).put("cutoff_uptime_ms", value.cutoffUptimeMillis)
    private fun timelineJson(label: String, value: GuardedPcmAudioTrackPlayer.SilentTimeline) = JSONObject()
        .put("label", label).put("epoch", value.epoch).put("serial", value.serial).put("authority", value.authority.name)
        .put("source_base_seconds", value.sourceBaseSeconds).put("end_source_seconds", value.endSourceSeconds)
        .put("armed_nanos", value.armedNanos).put("resume_nanos", value.resumeNanos).put("resume_uptime_ms", value.resumeUptimeMillis)
        .put("native_epoch", value.originalNativeEpoch).put("status", value.status.name)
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
