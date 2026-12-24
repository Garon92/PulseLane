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
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** Owned silent native matrix. No Activity gameplay, chart mutation, resampling or head-clock fallback. */
@RunWith(AndroidJUnit4::class)
class PcmOutputAdapterInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private var deadline = Long.MAX_VALUE
    private fun checkpoint() = check(!Thread.currentThread().isInterrupted && SystemClock.elapsedRealtime() < deadline) {
        "PCM output matrix exceeded60s cooperative budget"
    }

    @Test fun preparedOutputMatrixPreservesFramesClockSeekAndEof() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("silentAudioTests") == "true" && args.getString("pcmOutputQa") == "true")
        check(Build.VERSION.SDK_INT == 35)
        val owner = requireNotNull(args.getString("pcmOutputOwnerToken"))
        require(owner.matches(Regex("[a-f0-9]{32}")))
        val diagnosticCase = args.getString("pcmOutputDiagnosticCase")
        require(diagnosticCase == null || diagnosticCase == "manual_s32_explicit_java_5point1_192000") {
            "Unknown explicit PCM output diagnostic case"
        }
        val selected = if (diagnosticCase == null) SPECS else SPECS.filter { it.id == diagnosticCase }
        val parent = context.cacheDir.canonicalFile
        val own = File(parent, "pcm-output-${UUID.randomUUID()}")
        check(own.mkdir())
        val cache = File(own, "cache")
        try { check(own.canonicalFile == own); check(cache.mkdir()) }
        catch (problem: Throwable) {
            // Only this newly created empty root is removable. Unexpected children remain evidence.
            runCatching { if (own.canonicalFile == own && own.list()?.isEmpty() == true) check(own.delete()) }
                .onFailure(problem::addSuppressed)
            throw problem
        }
        val wave = File(own, "compatibility-source.wav")
        val rows = JSONArray()
        val started = SystemClock.elapsedRealtime(); deadline = started + 60_000
        val report = JSONObject().put("schema_version", 1).put("owner_token", owner).put("cases", rows)
            .put("diagnostic_subset", diagnosticCase != null).put("expected_cases", selected.size)
            .put("diagnostic_case", diagnosticCase ?: JSONObject.NULL)
            .put("event_tolerance_ms", 25).put("cooperative_budget_ms", 60_000)
            .put("scope", "actual AudioTrack output configuration and timestamp events; not physical speaker latency/spatial fidelity or facade integration")
        var scenario: ActivityScenario<GameActivity>? = null
        var hostWorker: ExecutorService? = null
        var failure: Throwable? = null
        var allPlayersJoined = true; var allOwnersClosed = true; var foregroundClosed = false; var ownRemoved = false
        var mandatoryPassed = 0; var expandedPassed = 0
        fun remember(problem: Throwable) { if (failure == null) failure = problem else failure!!.addSuppressed(problem) }
        try {
            val hostId = UUID.randomUUID().toString()
            scenario = ActivityScenario.launch<GameActivity>(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, hostId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val ui = GameTestUi(hostId)
            await("foreground ERROR fixture host", 10_000) { ui.onActivity {
                hostWorker = field(it, "worker")
                it.hasWindowFocus() && field<Any>(it, "mode").toString() == "ERROR"
            } }
            for (spec in selected) {
                checkpoint()
                val row = JSONObject().put("id", spec.id).put("mandatory", spec.mandatory)
                    .put("sample_rate", spec.rate).put("channels", spec.channels)
                    .put("raw_encoding", spec.encoding.name).put("frames", spec.frames)
                    .put("preparation", if (spec.decoded) "actual MediaCodec 3ch unknown layout -> compatibility-mono-v1" else "manual prepared PCM; not a decoder-output claim")
                rows.put(row)
                var fixture: Fixture? = null; var player: GuardedPcmAudioTrackPlayer? = null
                var joined = false; var removed = false; var outcome = "failed"
                try {
                    val pcm = createFixture(spec, cache, wave).also { fixture = it }
                    row.put("prepared_owner_identity", System.identityHashCode(pcm.owner)).put("pcm_sha256", pcm.sha)
                        .put("pcm_directory", pcm.directory.name).put("layout", layoutJson(pcm.source.layout))
                    if (pcm.sourceSha != null) row.put("encoded_source_sha256", pcm.sourceSha)
                    if (spec.decoded) row.put("decoder_metadata", JSONObject(requireNotNull(pcm.playable).metadataJson))
                    row.put("reader", verifyOutputReader(pcm))
                    val events = ConcurrentHashMap<Long, GuardedPcmAudioTrackPlayer.EventMapping>()
                    val completions = AtomicInteger(); val callbacksMain = AtomicBoolean(true)
                    val listener = object : GuardedPcmAudioTrackPlayer.Listener {
                        private fun main() { if (Looper.myLooper() != Looper.getMainLooper()) callbacksMain.set(false) }
                        override fun onEventMapped(value: GuardedPcmAudioTrackPlayer.EventMapping) { main(); events[value.id] = value }
                        override fun onCompletion(snapshot: GuardedPcmAudioTrackPlayer.Snapshot) { main(); completions.incrementAndGet() }
                        override fun onPositioned(value: GuardedPcmAudioTrackPlayer.Positioned) { main() }
                    }
                    val audio = if (pcm.legacy != null) GuardedPcmAudioTrackPlayer(pcm.legacy, listener)
                        else GuardedPcmAudioTrackPlayer(requireNotNull(pcm.playable), listener)
                    player = audio
                    val probe = Probe(pcm, audio, events, completions, row)
                    audio.prepare()
                    await("initial configuration", 3_000) {
                        audio.state == GuardedPcmAudioTrackPlayer.State.READY || audio.state == GuardedPcmAudioTrackPlayer.State.ERROR
                    }
                    row.put("initial_negotiation", negotiationJson(audio.outputNegotiation))
                    if (audio.outputNegotiation.status == GuardedPcmAudioTrackPlayer.OutputNegotiationStatus.UNAVAILABLE) {
                        assertEquals(GuardedPcmAudioTrackPlayer.State.ERROR, audio.state)
                        assertTrue(audio.attemptInvalid); assertFalse(audio.canPublishResult())
                        assertEquals(0L, audio.snapshot.sourceWrittenFrames); assertEquals(0L, audio.snapshot.writtenFrames)
                        assertNull(audio.completionAnchor); assertEquals(0, completions.get())
                        row.put("native_snapshot", snapshotJson(audio.snapshot)).put("native_error", audio.error)
                        outcome = "unavailable_this_attempt"
                        if (spec.mandatory || diagnosticCase != null) error("Required output unavailable this attempt: ${spec.id}")
                    } else {
                        probe.healthy()
                        assertEquals(GuardedPcmAudioTrackPlayer.OutputNegotiationStatus.ACCEPTED, audio.outputNegotiation.status)
                        probe.exercise()
                        assertTrue(callbacksMain.get())
                        assertEquals(pcm.sha, sha(File(pcm.directory, "audio.pcm")))
                        if (pcm.sourceSha != null) assertEquals(pcm.sourceSha, sha(wave))
                        row.put("source_and_pcm_unchanged", true)
                        outcome = "passed"
                        if (spec.mandatory) mandatoryPassed++
                        if (pcm.source.layout.sourceBytesPerFrame != pcm.source.layout.outputBytesPerFrame) expandedPassed++
                    }
                } catch (problem: Throwable) {
                    remember(problem); row.put("error", problem.toString())
                    if (outcome != "unavailable_this_attempt") outcome = "failed"
                    player?.let { row.put("failure_snapshot", snapshotJson(it.snapshot)).put("failure_negotiation", negotiationJson(it.outputNegotiation)) }
                } finally {
                    try {
                        player?.release(); joined = player == null || player!!.awaitReleased(6_000)
                        check(joined) { "Player did not release/join; preserve its files" }
                    } catch (problem: Throwable) { remember(problem); outcome = "failed" }
                    allPlayersJoined = allPlayersJoined && joined
                    if (!joined) allOwnersClosed = false
                    try {
                        if (joined) {
                            fixture?.owner?.close()
                            if (fixture == null) requireNotNull(cache.listFiles()).forEach(PlayablePcmDecoder::removeOwnedDirectory)
                            removed = fixture?.directory?.exists() != true && requireNotNull(cache.listFiles()).isEmpty()
                            check(removed)
                            if (wave.exists()) { PlayablePcmDecoder.checkRegular(wave); check(wave.delete()) }
                        }
                    } catch (problem: Throwable) { allOwnersClosed = false; remember(problem); outcome = "failed" }
                    row.put("status", outcome).put("cleanup", JSONObject().put("player_joined", joined).put("prepared_removed", removed))
                }
                // A stuck native consumer ends the matrix; never touch its active owner to continue.
                if (!allPlayersJoined || !allOwnersClosed) break
            }
            assertEquals(selected.size, rows.length())
            if (diagnosticCase != null) {
                assertEquals(1, rows.length()); assertEquals(diagnosticCase, rows.getJSONObject(0).getString("id"))
                assertEquals("Diagnostic subset requires real complete playback, not UNAVAILABLE", "passed", rows.getJSONObject(0).getString("status"))
            } else {
                assertEquals(5, rows.length())
                assertEquals("Both mandatory paths must play", 2, mandatoryPassed)
                assertTrue("At least one native U8/S24 expansion case must complete, not only equal-width Float", expandedPassed >= 1)
            }
        } catch (problem: Throwable) { remember(problem) }
        finally {
            deadline = Long.MAX_VALUE
            try {
                scenario?.close(); foregroundClosed = hostWorker?.awaitTermination(5, TimeUnit.SECONDS) != false
                check(foregroundClosed)
            } catch (problem: Throwable) { remember(problem) }
            try {
                check(allPlayersJoined && allOwnersClosed) { "Unconfirmed consumer/owner cleanup: files intentionally preserved" }
                check(own.parentFile == parent && own.canonicalFile == own && cache.canonicalFile == cache)
                check(requireNotNull(own.list()).all { it in setOf("cache", wave.name) })
                requireNotNull(cache.listFiles()).forEach(PlayablePcmDecoder::removeOwnedDirectory)
                check(cache.delete())
                if (wave.exists()) { PlayablePcmDecoder.checkRegular(wave); check(wave.delete()) }
                check(own.delete()); ownRemoved = !own.exists()
            } catch (problem: Throwable) { remember(problem) }
            report.put("status", if (failure == null) "passed" else "failed").put("mandatory_passed", mandatoryPassed)
                .put("expanded_width_passed", expandedPassed).put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                .put("cleanup", JSONObject().put("all_players_joined", allPlayersJoined).put("all_owners_closed", allOwnersClosed)
                    .put("foreground_closed", foregroundClosed).put("own_removed", ownRemoved))
            failure?.let { report.put("error", it.toString()).put("suppressed", JSONArray(it.suppressed.map(Throwable::toString))) }
            val json = report.toString(); check(json.toByteArray().size < 96 * 1024) { "Unexpected unbounded matrix report" }
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPCM output adapter: $json\n") })
        }
        failure?.let { throw it }
    }

    private inner class Probe(val fixture: Fixture, val audio: GuardedPcmAudioTrackPlayer,
        val events: ConcurrentHashMap<Long, GuardedPcmAudioTrackPlayer.EventMapping>, val completions: AtomicInteger,
        val row: JSONObject) {
        private val spec = fixture.spec
        private val observations = JSONArray().also { row.put("observations", it) }
        fun healthy() {
            audio.error?.let { throw AssertionError(it) }
            check(!audio.attemptInvalid) { "Native attempt invalid: ${audio.interruption}" }
            check(audio.state != GuardedPcmAudioTrackPlayer.State.CLOCK_UNAVAILABLE) { "Timing unverified: native timestamp unavailable" }
        }
        private fun waitHealthy(label: String, predicate: () -> Boolean) = await(label, 3_000) { healthy(); predicate() }
        private fun start(base: Long): GuardedPcmAudioTrackPlayer.Timeline {
            assertNull(audio.positionSeconds())
            val serial = audio.play(); assertTrue(serial > 0)
            waitHealthy("source PLAYING") { audio.state == GuardedPcmAudioTrackPlayer.State.PLAYING }
            val timeline = requireNotNull(audio.currentTimeline()); val s = audio.snapshot
            assertEquals(base, timeline.sourceBaseFrame); assertEquals(spec.rate, timeline.sampleRate)
            assertEquals(serial, timeline.acceptedPlaySerial)
            assertEquals(GuardedPcmAudioTrackPlayer.ClockKind.AUDIO_TIMESTAMP, timeline.authority)
            assertEquals(0L, timeline.sourceFramesSubmittedAtReady)
            assertTrue(timeline.zeroFramesSubmittedAtReady > 0)
            assertEquals(timeline.firstSourceNativeFrame, s.zeroWrittenFrames)
            assertEquals(timeline.firstSourceNativeFrame, requireNotNull(s.firstSourceSubmittedNativeFrame))
            assertEquals(base, requireNotNull(s.firstWriteSourceFrame))
            assertTrue(s.firstWritePrefixHex.isNotEmpty())
            assertEquals(hex(expectedBytes(spec, base, s.firstWritePrefixHex.length / 2)), s.firstWritePrefixHex)
            assertEquals(s.epoch, audio.outputNegotiation.epoch)
            val native = readNative(audio)
            assertEquals(spec.rate, native.getInt("sample_rate")); assertEquals(spec.channels, native.getInt("channels"))
            assertEquals(fixture.source.layout.javaPositionMask, native.getInt("java_position_mask"))
            assertEquals(fixture.source.layout.outputEncoding, native.getInt("encoding"))
            observations.put(JSONObject().put("label", if (base == 0L) "source_zero_started" else "exact_seek_source_started")
                .put("timeline", timelineJson(timeline)).put("snapshot", snapshotJson(s))
                .put("negotiation", negotiationJson(audio.outputNegotiation)).put("native", native))
            return timeline
        }
        fun exercise() {
            val first = start(0)
            val initialTrack = readNative(audio).getInt("track_identity")
            // Observe real presentation progress before pausing, not only submitted bytes.
            val initialNative = captureAt(first, .20, "initial_source_progress")
            assertTrue(sourceSeconds(first, initialNative) > .15)
            audio.pause()
            waitHealthy("native pause settlement") { audio.state == GuardedPcmAudioTrackPlayer.State.PAUSED }
            val pauseSnapshot = audio.snapshot
            assertNull(audio.positionSeconds())
            val target = spec.rate.toLong() / 3 + 17
            val request = audio.seekToFrame(target); assertTrue(request > 0)
            waitHealthy("exact positioned ACK") { audio.positioned?.requestId == request && audio.state == GuardedPcmAudioTrackPlayer.State.PAUSED }
            val ack = requireNotNull(audio.positioned)
            assertEquals(target, ack.sourceFrame); assertTrue(ack.epoch > first.epoch)
            assertEquals(target, audio.snapshot.baseFrame); assertEquals(0L, audio.snapshot.sourceWrittenFrames)
            assertEquals(GuardedPcmAudioTrackPlayer.OutputNegotiationStatus.ACCEPTED, audio.outputNegotiation.status)
            val positionedNative = readNative(audio)
            assertEquals(AudioTrack.PLAYSTATE_STOPPED, positionedNative.getInt("play_state"))
            assertNotEquals(initialTrack, positionedNative.getInt("track_identity"))
            observations.put(JSONObject().put("label", "paused_and_exact_seek_ack").put("pause_snapshot", snapshotJson(pauseSnapshot))
                .put("request_id", request).put("ack_epoch", ack.epoch).put("ack_source_frame", ack.sourceFrame)
                .put("source_byte_offset", target * fixture.source.layout.sourceBytesPerFrame)
                .put("sink_byte_offset", target * fixture.source.layout.outputBytesPerFrame).put("native", positionedNative))
            val resumed = start(target)
            assertEquals(ack.epoch, resumed.epoch)
            val delayed = captureAt(resumed, target.toDouble() / spec.rate + .30, "resumed_delayed_event")
            waitUntil(delayed.getLong("event_nanos") + 80_000_000L)
            val delayedMapping = mapAndCommit(resumed, delayed)
            observations.put(JSONObject().put("label", "independent_80ms_delayed_event").put("native", delayed)
                .put("commit_completed_nanos", System.nanoTime()).put("mapping", mappingJson(delayedMapping))
                .put("expected_source_seconds", sourceSeconds(resumed, delayed))
                .put("error_ms", (requireNotNull(delayedMapping.sourceSeconds) - sourceSeconds(resumed, delayed)) * 1000))
            val duration = spec.frames.toDouble() / spec.rate
            val preEof = captureAt(resumed, duration - .12, "pre_eof")
            val expected = sourceSeconds(resumed, preEof)
            check(expected in (duration - .16)..(duration - .08)) { "INCONCLUSIVE: pre-EOF capture missed fixed window" }
            assertEquals(GuardedPcmAudioTrackPlayer.State.PLAYING, audio.state)
            observations.put(JSONObject().put("label", "independent_pre_eof_captured_while_playing").put("native", preEof)
                .put("expected_source_seconds", expected))
            waitHealthy("actual source EOF") { audio.state == GuardedPcmAudioTrackPlayer.State.COMPLETED && completions.get() == 1 }
            val terminalMapping = mapAndCommit(resumed, preEof)
            val terminal = requireNotNull(audio.completionAnchor); val final = audio.snapshot
            assertEquals(spec.frames - target, final.sourceWrittenFrames)
            assertEquals(resumed.firstSourceNativeFrame + spec.frames - target, final.writtenFrames)
            assertEquals(final.writtenFrames, terminal.endNativeFrame)
            assertTrue(terminal.observedHeadFrames >= terminal.endNativeFrame)
            assertEquals(resumed.epoch, terminal.epoch)
            assertEquals(duration, requireNotNull(audio.positionSeconds()), 0.0)
            observations.put(JSONObject().put("label", "completed_pre_eof_event_delivered").put("snapshot", snapshotJson(final))
                .put("native", readNative(audio)).put("mapping", mappingJson(terminalMapping))
                .put("error_ms", (requireNotNull(terminalMapping.sourceSeconds) - expected) * 1000)
                .put("earlier_running_reference", preEof))
            waitUntil(terminal.estimatedEndNanos + 110_000_000L)
            assertTrue(audio.canPublishResult()) // No score/record is actually created by this transport test.
            row.put("record_gate_eligible_after_healthy_eof", true)
        }
        private fun captureAt(timeline: GuardedPcmAudioTrackPlayer.Timeline, seconds: Double, phase: String): JSONObject {
            val enteredNanos = System.nanoTime()
            val captureDeadlineNanos = enteredNanos + 3_000_000_000L // One budget including every native read wait.
            val expectedTrack = audio.snapshot.trackIdentity
            val endNativeFrame = timeline.firstSourceNativeFrame + spec.frames - timeline.sourceBaseFrame
            val targetFrame = timeline.firstSourceNativeFrame + seconds * spec.rate - timeline.sourceBaseFrame
            val observation = JSONObject().put("label", "native_capture_attempt").put("phase", phase)
                .put("target_source_seconds", seconds).put("timeline_epoch", timeline.epoch)
                .put("source_base_frame", timeline.sourceBaseFrame).put("first_source_native_frame", timeline.firstSourceNativeFrame)
                .put("sample_rate", spec.rate).put("entered_nanos", enteredNanos).put("deadline_nanos", captureDeadlineNanos)
                .put("expected_track_identity", expectedTrack).put("end_native_frame", endNativeFrame)
                .put("target_native_frame", targetFrame).put("maximum_native_reads", 128).put("maximum_requested_wait_ns", 25_000_000)
                .put("trace_columns", JSONArray(listOf("read_index", "event_nanos", "timestamp_frame", "timestamp_nanos",
                    "source_seconds", "health", "next_wait_nanos")))
            observations.put(observation)
            val digest = MessageDigest.getInstance("SHA-256")
            var firstTrace: JSONArray? = null; val lastTrace = ArrayDeque<JSONArray>(3)
            var initial: JSONObject? = null; var latest: JSONObject? = null
            var latestSnapshot: GuardedPcmAudioTrackPlayer.Snapshot? = null
            var previousFrame: Long? = null; var previousNanos: Long? = null
            var attemptedReads = 0; var completedReads = 0
            var precedingTargetNanos: Long? = null
            fun recordTrace(native: JSONObject, sourceSeconds: Double?, health: String, nextWait: Long) {
                val trace = JSONArray().put(completedReads).put(native.getLong("event_nanos"))
                    .put(native.opt("timestamp_frame") ?: JSONObject.NULL).put(native.opt("timestamp_nanos") ?: JSONObject.NULL)
                    .put(sourceSeconds ?: JSONObject.NULL).put(health).put(nextWait)
                digest.update((trace.toString() + "\n").toByteArray(Charsets.UTF_8))
                if (firstTrace == null) firstTrace = trace else {
                    if (lastTrace.size == 3) lastTrace.removeFirst()
                    lastTrace.addLast(trace)
                }
            }
            try {
                while (true) {
                    checkpoint()
                    check(System.nanoTime() < captureDeadlineNanos) { "INCONCLUSIVE: capture exceeded shared3s deadline" }
                    check(attemptedReads < 128) { "INCONCLUSIVE: capture exhausted128 native reads" }
                    attemptedReads++
                    val captured = readNative(audio, captureDeadlineNanos)
                    completedReads++; latest = captured
                    val snapshot = audio.snapshot // ONE immutable observation, not atomic with the native read.
                    latestSnapshot = snapshot
                    val observedNanos = System.nanoTime()
                    observation.put("snapshot_observed_nanos", observedNanos)
                    val available = captured.getBoolean("timestamp_available")
                    val actual = if (available) sourceSeconds(timeline, captured) else null
                    val prediction = if (available) captured.getLong("timestamp_nanos") +
                        ((targetFrame - captured.getLong("timestamp_frame")) * 1_000_000_000 / spec.rate).toLong() else null
                    if (initial == null) {
                        initial = captured
                        observation.put("initial_native", captured).put("initial_source_seconds", actual ?: JSONObject.NULL)
                            .put("initial_target_nanos", prediction ?: JSONObject.NULL)
                    }
                    val accept = actual != null && actual >= seconds && snapshot.health == GuardedPcmAudioTrackPlayer.Health.VERIFIED
                    val needsWait = actual != null && !accept && actual <= seconds + .040
                    val requestedWait = if (needsWait) (requireNotNull(prediction) - observedNanos).coerceIn(1_000_000L, 25_000_000L) else 0L
                    recordTrace(captured, actual, snapshot.health.name, requestedWait)
                    observation.put("actual_source_seconds", actual ?: JSONObject.NULL)
                        .put("scheduling_error_ms", actual?.let { (it - seconds) * 1000 } ?: JSONObject.NULL)
                        .put("last_prediction_nanos", prediction ?: JSONObject.NULL)
                        .put("preceding_scheduled_target_nanos", precedingTargetNanos ?: JSONObject.NULL)
                        .put("capture_event_minus_preceding_target_ms", precedingTargetNanos?.let {
                            (captured.getLong("event_nanos") - it) / 1_000_000.0 } ?: JSONObject.NULL)
                    check(observedNanos < captureDeadlineNanos) { "INCONCLUSIVE: native read crossed shared3s deadline" }
                    healthy()
                    check(snapshot.epoch == timeline.epoch && snapshot.trackIdentity == expectedTrack &&
                        captured.getInt("track_identity") == expectedTrack) { "Native capture changed epoch or track" }
                    check(snapshot.state == GuardedPcmAudioTrackPlayer.State.PLAYING &&
                        captured.getInt("play_state") == AudioTrack.PLAYSTATE_PLAYING &&
                        captured.getLong("head_frames") < endNativeFrame) { "INCONCLUSIVE: source reached EOF/stopped before accepted capture" }
                    check(available) { "INCONCLUSIVE: capture has no native timestamp" }
                    check(snapshot.clockKind == GuardedPcmAudioTrackPlayer.ClockKind.AUDIO_TIMESTAMP &&
                        snapshot.health in setOf(GuardedPcmAudioTrackPlayer.Health.VERIFIED, GuardedPcmAudioTrackPlayer.Health.REVALIDATING)) {
                        "Native capture has no verified/revalidating timestamp authority"
                    }
                    val frame = captured.getLong("timestamp_frame"); val nanos = captured.getLong("timestamp_nanos")
                    check(frame >= 0 && nanos > 0 && (previousFrame == null || frame >= previousFrame!!) &&
                        (previousNanos == null || nanos >= previousNanos!!)) { "Native timestamp/frame moved backwards" }
                    previousFrame = frame; previousNanos = nanos // Repeated pairs are permitted.
                    val currentSource = requireNotNull(actual)
                    check(currentSource - seconds <= .040) { "INCONCLUSIVE: native capture overshot40ms window" }
                    if (accept) {
                        // The FIRST verified actual crossing is retained; no mapping/grade is used in selection.
                        check(abs(currentSource - seconds) <= .040) { "INCONCLUSIVE: native capture scheduling missed40ms window" }
                        observation.put("capture_precondition", "passed")
                        return captured // Original current event uptime from THIS actual read; never backdated.
                    }
                    val remainingNanos = captureDeadlineNanos - System.nanoTime()
                    check(remainingNanos >= 1_000_000L) { "INCONCLUSIVE: capture has no budget for another observation" }
                    val sleepMillis = minOf(requestedWait, remainingNanos) / 1_000_000L
                    check(sleepMillis in 1L..25L)
                    precedingTargetNanos = prediction
                    observation.put("wait_entered_nanos", System.nanoTime()).put("last_requested_sleep_ms", sleepMillis)
                    SystemClock.sleep(sleepMillis) // OS wake/queue latency is observed, not assumed <=25ms.
                    observation.put("actual_wake_nanos", System.nanoTime())
                }
            } catch (problem: Throwable) {
                observation.put("capture_precondition", "failed").put("error", problem.toString())
                throw problem
            } finally {
                observation.put("native_reads_attempted", attemptedReads).put("native_reads_completed", completedReads)
                    .put("trace_count", completedReads).put("trace_sha256", hex(digest.digest()))
                    .put("trace_hash_encoding", "UTF-8 JSONArray.toString plus newline, chronological completed native reads")
                    .put("trace_first", firstTrace ?: JSONObject.NULL).put("trace_last", JSONArray(lastTrace.toList()))
                    .put("finished_nanos", System.nanoTime())
                latest?.let { captured ->
                    observation.put("captured_native", captured)
                    val first = initial
                    if (first != null && first.getBoolean("timestamp_available") && captured.getBoolean("timestamp_available")) {
                        val frameDelta = captured.getLong("timestamp_frame") - first.getLong("timestamp_frame")
                        val timeDelta = captured.getLong("timestamp_nanos") - first.getLong("timestamp_nanos")
                        observation.put("anchor_frame_delta", frameDelta).put("anchor_nanos_delta", timeDelta)
                            .put("anchor_progress_minus_elapsed_ms", (frameDelta.toDouble() / spec.rate - timeDelta / 1_000_000_000.0) * 1000)
                    }
                }
                latestSnapshot?.let { snapshot -> observation.put("published_snapshot", JSONObject()
                    .put("state", snapshot.state.name).put("epoch", snapshot.epoch).put("health", snapshot.health.name)
                    .put("health_reason", snapshot.healthReason ?: JSONObject.NULL).put("kind", snapshot.clockKind.name)
                    .put("clock_frame", snapshot.clockTrackFrame).put("clock_nanos", snapshot.clockNanos)
                    .put("sampled_nanos", snapshot.sampledNanos).put("last_verified_timestamp_nanos", snapshot.lastVerifiedTimestampNanos)
                    .put("timestamp_frame", snapshot.timestampFrame ?: JSONObject.NULL).put("timestamp_nanos", snapshot.timestampNanos ?: JSONObject.NULL)
                    .put("head_frames", snapshot.playbackHeadFrames).put("written_frames", snapshot.writtenFrames)
                    .put("source_written_frames", snapshot.sourceWrittenFrames).put("underruns", snapshot.underruns)) }
            }
        }
        private fun sourceSeconds(timeline: GuardedPcmAudioTrackPlayer.Timeline, native: JSONObject) =
            (timeline.sourceBaseFrame + native.getLong("timestamp_frame") - timeline.firstSourceNativeFrame).toDouble() / spec.rate +
                (native.getLong("event_nanos") - native.getLong("timestamp_nanos")) / 1_000_000_000.0
        private fun mapAndCommit(timeline: GuardedPcmAudioTrackPlayer.Timeline, native: JSONObject): GuardedPcmAudioTrackPlayer.EventMapping {
            val requestUptime = SystemClock.uptimeMillis(); val requestNanos = System.nanoTime()
            val id = audio.requestEvent(native.getLong("event_uptime_ms"), timeline.epoch)
            observations.put(JSONObject().put("label", "actual_event_request").put("mapping_id", id).put("epoch", timeline.epoch)
                .put("request_uptime_ms", requestUptime).put("request_nanos", requestNanos).put("request_returned_nanos", System.nanoTime())
                .put("original_event_uptime_ms", native.getLong("event_uptime_ms")).put("original_event_nanos", native.getLong("event_nanos"))
                .put("actual_event_age_ns", requestNanos - native.getLong("event_nanos")))
            waitHealthy("event mapping") { events.containsKey(id) }
            val mapped = requireNotNull(events[id])
            assertEquals(GuardedPcmAudioTrackPlayer.EventStatus.MAPPED, mapped.status)
            assertEquals(sourceSeconds(timeline, native), requireNotNull(mapped.sourceSeconds), .025)
            var decision = GuardedPcmAudioTrackPlayer.CommitDecision.WAITING; var mutations = 0
            waitHealthy("commit gate") {
                decision = audio.commitEvent(mapped) { mutations++ }
                decision != GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
            }
            assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED, decision); assertEquals(1, mutations)
            return mapped
        }
    }

    private data class Spec(val id: String, val rate: Int, val channels: Int, val encoding: RawPcmEncoding,
        val rawWords: Array<IntArray>, val sinkWords: Array<IntArray>, val mandatory: Boolean = false, val decoded: Boolean = false) {
        val frames: Long get() = rate.toLong() * 2 + 17
    }
    private data class Fixture(val spec: Spec, val owner: Closeable, val directory: File, val source: PcmPlaybackSource,
        val sha: String, val legacy: PcmAudioFile? = null, val playable: PlayablePcmAudioFile? = null, val sourceSha: String? = null)

    private fun createFixture(spec: Spec, cache: File, wave: File): Fixture {
        if (spec.decoded) {
            writeCompatibilityWave(wave, spec.frames.toInt()); val sourceSha = sha(wave)
            val pcm = PlayablePcmDecoder.prepare(wave, cache) { checkpoint(); false }
            try {
                assertEquals(PcmPreparationMode.COMPATIBILITY_MONO_V1, pcm.preparationMode)
                assertEquals(RawPcmEncoding.F32_LE, pcm.encoding); assertEquals(spec.rate, pcm.sampleRate)
                assertEquals(1, pcm.channelCount); assertEquals(spec.frames, pcm.frameCount)
                val metadata = JSONObject(pcm.metadataJson)
                assertEquals("layout_not_in_verified_direct_table", metadata.getString("compatibility_reason"))
                assertFalse(metadata.getBoolean("additional_gapless_trim")); assertFalse(metadata.getBoolean("resampled"))
                assertEquals(sourceSha, metadata.getString("source_sha256"))
                val formats = metadata.getJSONArray("format_events"); assertTrue(formats.length() > 0)
                for (i in 0 until formats.length()) {
                    val format = formats.getJSONObject(i)
                    assertEquals(48000, format.getInt("sample_rate")); assertEquals(3, format.getInt("channels"))
                    assertEquals("S16_LE", format.getString("encoding"))
                }
                return Fixture(spec, pcm, pcm.directory, pcm.asPlaybackSource(), pcm.pcmSha256, playable = pcm, sourceSha = sourceSha)
            } catch (problem: Throwable) { runCatching { pcm.close() }.onFailure(problem::addSuppressed); throw problem }
        }
        val directory = File(cache, "pcm-${UUID.randomUUID()}"); check(directory.mkdir())
        try {
            val bpf = spec.channels * spec.encoding.bytesPerSample
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(File(directory, "audio.pcm")).use { output ->
                val block = ByteArray(131 * bpf); var frame = 0L
                while (frame < spec.frames) {
                    checkpoint(); val count = minOf(131L, spec.frames - frame).toInt()
                    for (i in 0 until count) for (channel in 0 until spec.channels)
                        putLe(block, i * bpf + channel * spec.encoding.bytesPerSample,
                            spec.rawWords[((frame + i) % spec.rawWords.size).toInt()][channel], spec.encoding.bytesPerSample)
                    output.write(block, 0, count * bpf); digest.update(block, 0, count * bpf); frame += count
                }
            }
            val metadata = JSONObject().put("fixture", spec.id).put("manual_prepared_pcm", true)
                .put("not_decoder_output_evidence", true).put("sample_rate", spec.rate).put("channels", spec.channels)
                .put("raw_encoding", spec.encoding.name).put("frames", spec.frames).toString()
            File(directory, "metadata.json").writeText(metadata)
            File(directory, "buffers.tsv").writeText("first_frame\tframe_count\tpresentation_time_us\tflags\n")
            val hash = hex(digest.digest())
            if (spec.encoding == RawPcmEncoding.S16_LE) {
                val pcm = PcmAudioFile(directory, spec.rate, spec.channels, spec.frames, hash, metadata)
                return Fixture(spec, pcm, directory, pcm.asPlaybackSource(), hash, legacy = pcm)
            }
            val mask = if (spec.channels == 6) SourceChannelMask(ChannelMaskDomain.JAVA_POSITION, 252) else null
            val layout = OutputLayout.create(spec.rate, spec.channels, spec.encoding, mask)
            val pcm = PlayablePcmAudioFile(directory, spec.rate, spec.channels, spec.encoding, spec.frames,
                layout, PcmPreparationMode.DIRECT_KNOWN, hash, metadata)
            return Fixture(spec, pcm, directory, pcm.asPlaybackSource(), hash, playable = pcm)
        } catch (problem: Throwable) {
            runCatching { PlayablePcmDecoder.removeOwnedDirectory(directory) }.onFailure(problem::addSuppressed); throw problem
        }
    }

    /** Independent literal sink sample bits; no converter/policy used to derive expected bytes. */
    private fun expectedBytes(spec: Spec, frame: Long, count: Int): ByteArray {
        val width = if (spec.encoding == RawPcmEncoding.S16_LE) 2 else 4
        val bpf = width * spec.channels
        return ByteArray(count) { offset ->
            val word = spec.sinkWords[((frame + offset / bpf) % spec.sinkWords.size).toInt()][offset / width % spec.channels]
            (word ushr (8 * (offset % width))).toByte()
        }
    }
    private fun verifyOutputReader(fixture: Fixture): JSONObject {
        val spec = fixture.spec; val bpf = fixture.source.layout.outputBytesPerFrame
        val digest = MessageDigest.getInstance("SHA-256"); var frames = 0L
        PcmOutputFrameReader.open(fixture.source, 131).use { reader ->
            val target = ByteArray(3 + 137 * bpf + 5)
            while (true) {
                checkpoint(); target.fill(0x55)
                val count = reader.readFrames(target, 137, 3)
                if (count == 0) { assertTrue(target.all { it == 0x55.toByte() }); break }
                assertEquals(minOf(131L, spec.frames - frames).toInt(), count)
                val expected = expectedBytes(spec, frames, count * bpf)
                assertArrayEquals(expected, target.copyOfRange(3, 3 + count * bpf))
                assertTrue(target.take(3).all { it == 0x55.toByte() })
                assertTrue(target.drop(3 + count * bpf).all { it == 0x55.toByte() })
                digest.update(target, 3, count * bpf); frames += count
            }
            assertEquals(spec.frames, frames)
            for (at in listOf(0L, 1L, spec.frames - 1, 1L)) {
                reader.seekToFrame(at); target.fill(0x55)
                assertEquals(1, reader.readFrames(target, 1, 3))
                assertArrayEquals(expectedBytes(spec, at, bpf), target.copyOfRange(3, 3 + bpf))
                assertTrue(target.take(3).all { it == 0x55.toByte() } && target.drop(3 + bpf).all { it == 0x55.toByte() })
                if (at == spec.frames - 1) assertEquals(0, reader.readFrames(target, 1))
            }
            reader.seekToFrame(spec.frames); assertEquals(0, reader.readFrames(target, 1))
        }
        assertTrue(fixture.directory.exists()) // Reader close never disposes its owner.
        assertEquals(fixture.sha, sha(File(fixture.directory, "audio.pcm")))
        return JSONObject().put("all_frames_manual_bytes_exact", true).put("frames", frames)
            .put("output_sha256", hex(digest.digest())).put("capacity_frames", 131).put("requested_frames", 137)
            .put("target_offset_bytes", 3).put("sentinels_unchanged", true).put("seek_edges_and_eof", true)
            .put("source_bytes_per_frame", fixture.source.layout.sourceBytesPerFrame).put("output_bytes_per_frame", bpf)
    }
    private fun writeCompatibilityWave(file: File, frames: Int) {
        val payload = frames * 6
        val header = ByteBuffer.allocate(68).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(60 + payload).put("WAVEfmt ".toByteArray()).putInt(40)
            .putShort(0xfffe.toShort()).putShort(3).putInt(48000).putInt(48000 * 6).putShort(6).putShort(16)
            .putShort(22).putShort(16).putInt(0).putInt(1).putShort(0).putShort(0x0010)
            .put(byteArrayOf(0x80.toByte(), 0, 0, 0xaa.toByte(), 0, 0x38, 0x9b.toByte(), 0x71)).put("data".toByteArray()).putInt(payload)
        FileOutputStream(file).use { output ->
            output.write(header.array()); val block = ByteBuffer.allocate(131 * 6).order(ByteOrder.LITTLE_ENDIAN)
            for (frame in 0 until frames) {
                if (frame % 131 == 0) checkpoint()
                for (word in COMPAT_WORDS[frame % 8]) block.putShort(word.toShort())
                if (!block.hasRemaining() || frame == frames - 1) { output.write(block.array(), 0, block.position()); block.clear() }
            }
        }
        assertEquals(68L + payload, file.length())
    }
    private fun readNative(audio: GuardedPcmAudioTrackPlayer, captureDeadlineNanos: Long? = null): JSONObject {
        checkpoint()
        val handler = field<Handler>(audio, "worker")
        val result = AtomicReference<Result<JSONObject>?>(); val done = CountDownLatch(1); val cancelled = AtomicBoolean()
        val command = Runnable { try { if (!cancelled.get()) result.set(runCatching {
            val track = requireNotNull(field<AudioTrack?>(audio, "track"))
            val begin = System.nanoTime(); val stamp = AudioTimestamp(); val available = track.getTimestamp(stamp)
            val stampReadEnd = System.nanoTime(); val uptime = SystemClock.uptimeMillis(); val eventNanos = System.nanoTime()
            JSONObject().put("read_begin_nanos", begin).put("timestamp_read_end_nanos", stampReadEnd)
                .put("event_uptime_ms", uptime).put("event_nanos", eventNanos).put("track_identity", System.identityHashCode(track))
                .put("timestamp_available", available).put("timestamp_frame", if (available) stamp.framePosition else JSONObject.NULL)
                .put("timestamp_nanos", if (available) stamp.nanoTime else JSONObject.NULL)
                .put("timestamp_signed_age_ns", if (available) eventNanos - stamp.nanoTime else JSONObject.NULL)
                .put("head_frames", track.playbackHeadPosition.toLong() and 0xffffffffL).put("play_state", track.playState)
                .put("sample_rate", track.sampleRate).put("channels", track.channelCount)
                .put("java_position_mask", track.channelConfiguration).put("encoding", track.audioFormat)
                .put("underruns", track.underrunCount).put("native_read_end_nanos", System.nanoTime())
        }) } finally { done.countDown() } }
        check(captureDeadlineNanos == null || System.nanoTime() < captureDeadlineNanos) { "INCONCLUSIVE: capture deadline expired before native read" }
        check(handler.post(command))
        try {
            val remaining = minOf(2_000_000_000L, captureDeadlineNanos?.let { it - System.nanoTime() } ?: Long.MAX_VALUE)
            check(remaining > 0 && done.await(remaining, TimeUnit.NANOSECONDS)) { "Native read timed out inside remaining capture budget" }
            return requireNotNull(result.get()).getOrThrow()
        } finally { cancelled.set(true); handler.removeCallbacks(command) }
    }
    private fun await(label: String, timeoutMs: Long, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            checkpoint(); if (predicate()) return
            check(SystemClock.elapsedRealtime() < end) { "$label timed out" }; SystemClock.sleep(5)
        }
    }
    private fun waitUntil(nanos: Long) {
        val end = SystemClock.elapsedRealtime() + 3_000
        while (System.nanoTime() < nanos) { checkpoint(); check(SystemClock.elapsedRealtime() < end); SystemClock.sleep(1) }
    }
    private fun sha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(65536)
        file.inputStream().use { input -> while (true) { checkpoint(); val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
        return hex(digest.digest())
    }
    private fun layoutJson(value: OutputLayout) = JSONObject().put("sample_rate", value.sampleRate).put("channels", value.channelCount)
        .put("source_encoding", value.sourceEncoding.name).put("source_bytes_per_frame", value.sourceBytesPerFrame)
        .put("output_encoding", value.outputEncoding).put("output_bytes_per_frame", value.outputBytesPerFrame)
        .put("java_position_mask", value.javaPositionMask).put("channel_order", value.channelOrder.name)
    private fun negotiationJson(value: GuardedPcmAudioTrackPlayer.OutputNegotiation) = JSONObject().put("epoch", value.epoch)
        .put("status", value.status.name).put("requested_rate", value.sampleRate).put("requested_channels", value.channelCount)
        .put("requested_java_mask", value.javaPositionMask).put("requested_encoding", value.encoding)
        .put("minimum_buffer_bytes", value.minimumBufferBytes ?: JSONObject.NULL).put("requested_buffer_bytes", value.requestedBufferBytes ?: JSONObject.NULL)
        .put("actual_rate", value.actualSampleRate ?: JSONObject.NULL).put("actual_channels", value.actualChannelCount ?: JSONObject.NULL)
        .put("actual_java_mask", value.actualJavaPositionMask ?: JSONObject.NULL).put("actual_encoding", value.actualEncoding ?: JSONObject.NULL)
        .put("reason", value.reason ?: JSONObject.NULL).put("exception_type", value.exceptionType ?: JSONObject.NULL)
    private fun timelineJson(value: GuardedPcmAudioTrackPlayer.Timeline) = JSONObject().put("epoch", value.epoch)
        .put("source_base_frame", value.sourceBaseFrame).put("first_source_native_frame", value.firstSourceNativeFrame)
        .put("correlation_frame", value.correlationFrame).put("correlation_nanos", value.correlationNanos)
        .put("observed_nanos", value.observedNanos).put("source_frames_submitted_at_ready", value.sourceFramesSubmittedAtReady)
        .put("zero_frames_submitted_at_ready", value.zeroFramesSubmittedAtReady).put("authority", value.authority.name)
        .put("estimated_source_start_nanos", value.estimatedSourceStartNanos).put("accepted_play_serial", value.acceptedPlaySerial)
    private fun mappingJson(value: GuardedPcmAudioTrackPlayer.EventMapping) = JSONObject().put("id", value.id).put("epoch", value.epoch)
        .put("event_uptime_ms", value.eventUptimeMs).put("status", value.status.name).put("source_seconds", value.sourceSeconds ?: JSONObject.NULL)
        .put("uncertainty_seconds", value.uncertaintySeconds ?: JSONObject.NULL).put("reason", value.reason ?: JSONObject.NULL)
    private fun snapshotJson(s: GuardedPcmAudioTrackPlayer.Snapshot) = JSONObject().put("state", s.state.name).put("epoch", s.epoch)
        .put("source_base_frame", s.baseFrame).put("kind", s.clockKind.name).put("health", s.health.name).put("health_reason", s.healthReason ?: JSONObject.NULL)
        .put("track_identity", s.trackIdentity).put("written_frames", s.writtenFrames).put("source_written_frames", s.sourceWrittenFrames)
        .put("zero_written_frames", s.zeroWrittenFrames).put("head_frames", s.playbackHeadFrames).put("native_buffer_frames", s.nativeBufferFrames)
        .put("first_source_native_frame", s.firstSourceNativeFrame ?: JSONObject.NULL).put("first_source_submitted_native_frame", s.firstSourceSubmittedNativeFrame ?: JSONObject.NULL)
        .put("first_write_source_frame", s.firstWriteSourceFrame ?: JSONObject.NULL).put("first_write_prefix_hex", s.firstWritePrefixHex)
        .put("timestamp_frame", s.timestampFrame ?: JSONObject.NULL).put("timestamp_nanos", s.timestampNanos ?: JSONObject.NULL)
        .put("raw_timestamp_frame", s.rawTimestampFrame ?: JSONObject.NULL).put("raw_timestamp_nanos", s.rawTimestampNanos ?: JSONObject.NULL)
        .put("timestamp_decision", s.timestampDecision).put("underruns", s.underruns)
        .put("completion", s.completion?.let { JSONObject().put("epoch", it.epoch).put("end_native_frame", it.endNativeFrame)
            .put("correlation_frame", it.correlationFrame).put("correlation_nanos", it.correlationNanos)
            .put("estimated_end_nanos", it.estimatedEndNanos).put("observed_head_frames", it.observedHeadFrames)
            .put("authority", it.authority.name).put("accepted_play_serial", it.acceptedPlaySerial) } ?: JSONObject.NULL)
    private fun putLe(bytes: ByteArray, offset: Int, value: Int, width: Int) {
        repeat(width) { bytes[offset + it] = (value ushr (8 * it)).toByte() }
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T

    private companion object {
        val COMPAT_WORDS = arrayOf(intArrayOf(24576, 0, 0), intArrayOf(8192, 8192, 8192), intArrayOf(16384, -16384, 0),
            intArrayOf(-24576, 0, 0), intArrayOf(12288, 12288, 0), intArrayOf(0, 0, 0), intArrayOf(-12288, -12288, 0), intArrayOf(0, 0, 24576))
        val SPECS = listOf(
            Spec("legacy_s16_mono_22050", 22050, 1, RawPcmEncoding.S16_LE,
                arrayOf(intArrayOf(0), intArrayOf(8192), intArrayOf(-8192), intArrayOf(32767), intArrayOf(-32768), intArrayOf(1), intArrayOf(-1), intArrayOf(16384)),
                arrayOf(intArrayOf(0), intArrayOf(8192), intArrayOf(-8192), intArrayOf(32767), intArrayOf(-32768), intArrayOf(1), intArrayOf(-1), intArrayOf(16384)), mandatory = true),
            Spec("decoded_unknown_3ch_compatibility_mono_f32_48000", 48000, 1, RawPcmEncoding.F32_LE, emptyArray(),
                arrayOf(intArrayOf(0x3e800000), intArrayOf(0x3e800000), intArrayOf(0), intArrayOf(0xbe800000.toInt()),
                    intArrayOf(0x3e800000), intArrayOf(0), intArrayOf(0xbe800000.toInt()), intArrayOf(0x3e800000)), mandatory = true, decoded = true),
            Spec("manual_u8_mono_8000", 8000, 1, RawPcmEncoding.U8,
                arrayOf(intArrayOf(0), intArrayOf(128), intArrayOf(255), intArrayOf(64), intArrayOf(1), intArrayOf(192), intArrayOf(127), intArrayOf(129)),
                arrayOf(intArrayOf(0xbf800000.toInt()), intArrayOf(0), intArrayOf(0x3f7e0000), intArrayOf(0xbf000000.toInt()),
                    intArrayOf(0xbf7e0000.toInt()), intArrayOf(0x3f000000), intArrayOf(0xbc000000.toInt()), intArrayOf(0x3c000000))),
            Spec("manual_s24_stereo_96000", 96000, 2, RawPcmEncoding.S24_LE,
                arrayOf(intArrayOf(-8388608, 4194304), intArrayOf(8388607, -4194304), intArrayOf(0, 1), intArrayOf(-1, 2097152)),
                arrayOf(intArrayOf(0xbf800000.toInt(), 0x3f000000), intArrayOf(0x3f7ffffe, 0xbf000000.toInt()),
                    intArrayOf(0, 0x34000000), intArrayOf(0xb4000000.toInt(), 0x3e800000))),
            Spec("manual_s32_explicit_java_5point1_192000", 192000, 6, RawPcmEncoding.S32_LE,
                arrayOf(intArrayOf(Int.MIN_VALUE, 1073741824, 536870912, -1073741824, 0, Int.MAX_VALUE),
                    intArrayOf(1, -1, 268435456, -536870912, 1610612736, -1610612736), intArrayOf(0, 0, 0, 0, 0, 0),
                    intArrayOf(2147483520, -2147483520, 134217728, -268435456, 805306368, -805306368)),
                arrayOf(intArrayOf(0xbf800000.toInt(), 0x3f000000, 0x3e800000, 0xbf000000.toInt(), 0, 0x3f800000),
                    intArrayOf(0x30000000, 0xb0000000.toInt(), 0x3e000000, 0xbe800000.toInt(), 0x3f400000, 0xbf400000.toInt()), intArrayOf(0, 0, 0, 0, 0, 0),
                    intArrayOf(0x3f7fffff, 0xbf7fffff.toInt(), 0x3d800000, 0xbe000000.toInt(), 0x3ec00000, 0xbec00000.toInt())))
        )
    }
}
