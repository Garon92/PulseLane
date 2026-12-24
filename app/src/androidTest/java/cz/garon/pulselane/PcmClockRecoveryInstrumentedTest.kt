package cz.garon.pulselane

import android.content.Intent
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.roundToLong

/** Real PCM stays queued during a delayed observation. No replaced head, timestamp, or audio clock. */
@RunWith(AndroidJUnit4::class)
class PcmClockRecoveryInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun continuousNativeAudioSurvivesDelayedClockObservation() = runCase("worker", holdNativeGuard = true)

    @Test fun uiWaitsForFreshNativeEvidenceInsteadOfInvalidatingContinuousAudio() = runCase("ui", holdNativeGuard = false)

    @Test fun unavailableTimestampHasFiniteDeadlineWithoutPermittingScore() = runCase("unavailable", holdNativeGuard = false)

    @Test fun updatedCorrelationCannotAdvancePastAnAlreadyMappedInput() = runCase("mapped-fence", holdNativeGuard = false)

    private fun runCase(label: String, holdNativeGuard: Boolean) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("silentAudioTests") == "true" && args.getString("pcmClockRecoveryQa") == "true")
        val owner = requireNotNull(args.getString("pcmClockRecoveryOwnerToken"))
        require(owner.matches(Regex("[a-f0-9]{32}")))
        val report = JSONObject().put("owner", owner).put("case", label)
            .put("scope", "native buffered continuity, not physical S23 scheduling frequency")
        var scenario: ActivityScenario<GameActivity>? = null
        var activityWorker: ExecutorService? = null
        var pcm: PcmAudioFile? = null
        var player: GuardedPcmAudioTrackPlayer? = null
        var failure: Throwable? = null
        val release = CountDownLatch(1)
        val stopped = AtomicBoolean()
        try {
            val host = UUID.randomUUID().toString()
            scenario = ActivityScenario.launch(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, host).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val ui = GameTestUi(host)
            await("foreground", 10_000) { ui.onActivity {
                activityWorker = field(it, "worker")
                it.hasWindowFocus() && field<Any>(it, "mode").toString() == "ERROR"
            } }
            val directory = File(context.cacheDir.canonicalFile, "pcm-${UUID.randomUUID()}")
            check(directory.mkdir())
            report.put("fixture_directory", directory.name)
            // Silence is intentional: the test concerns a real running sink, not onset detection.
            val bytes = ByteArray(RATE * 2 * 8)
            File(directory, "audio.pcm").writeBytes(bytes)
            File(directory, "metadata.json").writeText("{\"fixture\":\"clock-recovery\"}")
            File(directory, "buffers.tsv").writeText("first_frame\tframe_count\n0\t${RATE * 8}\n")
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
            val fixture = PcmAudioFile(directory, RATE, 1, RATE.toLong() * 8, digest, "{}")
            pcm = fixture
            val events = ConcurrentHashMap<Long, GuardedPcmAudioTrackPlayer.EventMapping>()
            val audio = GuardedPcmAudioTrackPlayer(fixture, object : GuardedPcmAudioTrackPlayer.Listener {
                override fun onEventMapped(value: GuardedPcmAudioTrackPlayer.EventMapping) { events[value.id] = value }
            }).also { player = it }
            audio.prepare()
            await("ready", 5_000) {
                check(audio.error == null) { "Prepare failed (${audio.state}): ${audio.error}" }
                audio.state == GuardedPcmAudioTrackPlayer.State.READY
            }
            audio.play()
            await("stable source playback", 5_000) {
                check(audio.error == null && !audio.attemptInvalid) { "Startup interrupted: ${audio.interruption} / ${audio.error}" }
                audio.state == GuardedPcmAudioTrackPlayer.State.PLAYING && (audio.positionSeconds() ?: 0.0) > .25
            }
            if (label == "unavailable") {
                verifyUnavailableDeadline(audio, events, report)
            } else if (label == "mapped-fence") {
                verifyMappedFence(audio, events, report)
            } else {
            val timeline = requireNotNull(audio.currentTimeline())
            val worker = field<Handler>(audio, "worker")
            val guard = field<ReentrantLock>(audio, "guard")
            val entered = CountDownLatch(1)
            val exited = CountDownLatch(1)
            val began = AtomicLong()
            val ended = AtomicLong()
            val error = AtomicReference<Throwable?>()
            val before = AtomicReference<JSONObject>()
            val after = AtomicReference<JSONObject>()
            val deadline = System.nanoTime() + 4_000_000_000L
            val probe = object : Runnable {
                override fun run() {
                    if (stopped.get()) return
                    if (holdNativeGuard) guard.lock()
                    try {
                        try {
                            check(!audio.attemptInvalid) { "Interrupted before injected gate: ${audio.interruption}" }
                            val native = requireNotNull(field<AudioTrack?>(audio, "track"))
                            val now = System.nanoTime()
                            val verified = field<Long>(audio, "lastVerifiedTimestampNanos")
                            val head = native.playbackHeadPosition.toLong() and 0xffffffffL
                            val written = field<Long>(audio, "written")
                            val reserveMs = (written - head) * 1000.0 / RATE
                            val age = now - verified
                            if (age !in 85_000_000L..100_000_000L || reserveMs < 155.0) {
                                check(now < deadline) { "INCONCLUSIVE: no current 85..100ms anchor with 155ms native reserve" }
                                worker.postDelayed(this, 2)
                                return
                            }
                            val stamp = AudioTimestamp()
                            check(native.getTimestamp(stamp)) { "INCONCLUSIVE: independent timestamp unavailable" }
                            before.set(JSONObject().put("head", head).put("written", written).put("reserve_ms", reserveMs)
                                .put("verified_nanos", verified).put("timestamp_frame", stamp.framePosition)
                                .put("timestamp_nanos", stamp.nanoTime).put("underruns", native.underrunCount))
                            began.set(System.nanoTime())
                            entered.countDown()
                            check(release.await(250, TimeUnit.MILLISECONDS)) { "INCONCLUSIVE: gate used hard safety timeout" }
                            val fresh = AudioTimestamp()
                            check(native.getTimestamp(fresh)) { "INCONCLUSIVE: native timestamp missing after gate" }
                            ended.set(System.nanoTime())
                            after.set(JSONObject().put("timestamp_frame", fresh.framePosition).put("timestamp_nanos", fresh.nanoTime)
                                .put("head", native.playbackHeadPosition.toLong() and 0xffffffffL).put("underruns", native.underrunCount))
                        } catch (problem: Throwable) { error.set(problem); entered.countDown() }
                        finally { if (began.get() != 0L || error.get() != null) exited.countDown() }
                    } finally { if (holdNativeGuard) guard.unlock() }
                }
            }
            worker.post(probe)
            var eventUptime = 0L
            var eventNanos = 0L
            var eventId = 0L
            var lateUiDecision: GuardedPcmAudioTrackPlayer.CommitDecision? = null
            var lateUiMutated = false
            var invalidAfterUi = false
            try {
                check(entered.await(5, TimeUnit.SECONDS)) { "Gate did not start" }
                error.get()?.let { throw it }
                waitUntil(began.get() + 65_000_000L)
                eventUptime = SystemClock.uptimeMillis()
                eventNanos = System.nanoTime()
                eventId = audio.requestEvent(eventUptime, timeline.epoch)
                var mutated = false
                assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.WAITING,
                    audio.advanceWatermark(timeline.epoch, 8.0) { mutated = true })
                assertFalse(mutated)
                if (!holdNativeGuard) {
                    // The native worker is delayed, but UI can acquire the real guard.
                    // Its stale-clock branch must fence mutations and ask for revalidation.
                    waitUntil(requireNotNull(before.get()).getLong("verified_nanos") + 205_000_000L)
                    lateUiDecision = audio.advanceWatermark(timeline.epoch, 8.0) { lateUiMutated = true }
                    invalidAfterUi = audio.attemptInvalid
                    report.put("ui_decision_after_200ms", lateUiDecision!!.name).put("ui_mutated", lateUiMutated)
                        .put("ui_verified_age_ms", (System.nanoTime() - requireNotNull(before.get()).getLong("verified_nanos")) / 1_000_000.0)
                    // Record native evidence after releasing the gate before asserting the
                    // expected baseline failure, so failed runs retain their real preconditions.
                }
                waitUntil(began.get() + 130_000_000L)
            } finally {
                release.countDown(); stopped.set(true); worker.removeCallbacks(probe)
                check(exited.await(2, TimeUnit.SECONDS))
            }
            error.get()?.let { throw it }
            val a = requireNotNull(before.get()); val b = requireNotNull(after.get())
            val phaseError = (b.getLong("timestamp_frame") - a.getLong("timestamp_frame")).toDouble() / RATE -
                (b.getLong("timestamp_nanos") - a.getLong("timestamp_nanos")) / 1_000_000_000.0
            report.put("before", a).put("after", b).put("gate_ms", (ended.get() - began.get()) / 1_000_000.0)
                .put("verified_age_after_ms", (ended.get() - a.getLong("verified_nanos")) / 1_000_000.0)
                .put("independent_phase_error_ms", phaseError * 1000)
            check(ended.get() - began.get() in 125_000_000L..150_000_000L) { "INCONCLUSIVE: gate duration outside 125..150ms" }
            check(ended.get() - a.getLong("verified_nanos") > 200_000_000L)
            assertEquals("Continuous native buffer must not underrun", a.getInt("underruns"), b.getInt("underruns"))
            assertTrue(b.getLong("head") > a.getLong("head"))
            assertTrue(b.getLong("timestamp_frame") > a.getLong("timestamp_frame"))
            assertTrue("Independent presentation correlation must stay continuous", abs(phaseError) < .025)
            if (!holdNativeGuard) {
                assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.WAITING, lateUiDecision)
                assertFalse(lateUiMutated)
                assertFalse("A stale observation alone must not invalidate audio", invalidAfterUi)
            }
            await("fresh clock and queued event", 1_000) {
                check(!audio.attemptInvalid) { "Healthy buffered audio rejected: ${audio.interruption}" }
                audio.snapshot.lastVerifiedTimestampNanos > ended.get() && events.containsKey(eventId)
            }
            val mapped = requireNotNull(events[eventId])
            assertEquals(GuardedPcmAudioTrackPlayer.EventStatus.MAPPED, mapped.status)
            val expected = (timeline.sourceBaseFrame + a.getLong("timestamp_frame") - timeline.firstSourceNativeFrame).toDouble() / RATE +
                (eventNanos - a.getLong("timestamp_nanos")) / 1_000_000_000.0
            assertEquals("Input keeps its original event time", expected, requireNotNull(mapped.sourceSeconds), .025)
            var mutations = 0
            var decision = GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
            await("commit after validated native recovery", 1_000) {
                decision = audio.commitEvent(mapped) { mutations++ }
                decision != GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
            }
            assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED, decision)
            assertEquals(1, mutations)
            assertFalse(audio.attemptInvalid)
            report.put("event_uptime_ms", eventUptime).put("mapped_seconds", mapped.sourceSeconds)
                .put("expected_seconds", expected).put("status", "passed")
            }
        } catch (problem: Throwable) {
            failure = problem
            report.put("status", "failed").put("error", problem.toString())
        } finally {
            stopped.set(true); release.countDown()
            fun cleanup(action: () -> Unit) { try { action() } catch (problem: Throwable) {
                if (failure == null) failure = problem else failure!!.addSuppressed(problem)
            } }
            var joined = false
            cleanup { player?.release(); joined = player?.awaitReleased(6_000) != false; check(joined) }
            cleanup { if (joined) pcm?.close() }
            cleanup { scenario?.close(); check(activityWorker?.awaitTermination(5, TimeUnit.SECONDS) != false) }
            report.put("player_joined", joined).put("fixture_removed", pcm?.directory?.exists() != true)
                .put("interruption", player?.interruption?.reason ?: JSONObject.NULL)
            if (failure != null) report.put("status", "failed")
            File(context.filesDir, "pcm-clock-recovery-$label-report.json").writeText(report.toString(2))
        }
        failure?.let { throw it }
    }

    private fun requestMapped(audio: GuardedPcmAudioTrackPlayer,
        events: Map<Long, GuardedPcmAudioTrackPlayer.EventMapping>): GuardedPcmAudioTrackPlayer.EventMapping {
        val id = audio.requestEvent(SystemClock.uptimeMillis(), audio.activeInputEpoch)
        await("real input mapping", 1_000) {
            check(!audio.attemptInvalid) { "Input interrupted before fault: ${audio.interruption}" }
            events.containsKey(id)
        }
        return requireNotNull(events[id]).also { assertEquals(GuardedPcmAudioTrackPlayer.EventStatus.MAPPED, it.status) }
    }

    private fun verifyUnavailableDeadline(audio: GuardedPcmAudioTrackPlayer,
        events: Map<Long, GuardedPcmAudioTrackPlayer.EventMapping>, report: JSONObject) {
        val mapped = requestMapped(audio, events)
        val before = onWorker(audio) {
            val native = requireNotNull(field<AudioTrack?>(audio, "track"))
            val verified = field<Long>(audio, "lastVerifiedTimestampNanos")
            // Existing explicit test policy suppresses only getTimestamp availability.
            // PCM feeding, native playback head, and real underrun counters keep running.
            audio.javaClass.getDeclaredField("timestampPolicy").apply { isAccessible = true }
                .set(audio, GuardedPcmAudioTrackPlayer.TimestampPolicy.FORCE_UNAVAILABLE_FOR_TEST)
            Pair(verified, native.underrunCount)
        }
        waitUntil(before.first + 220_000_000L)
        var mutations = 0
        val waiting = audio.commitEvent(mapped) { mutations++ }
        assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.WAITING, waiting)
        assertEquals(0, mutations)
        assertFalse(audio.attemptInvalid)
        await("bounded unavailable-clock interruption", 1_000) { audio.interruption != null }
        val stoppedAt = requireNotNull(audio.interruption)
        val elapsedMs = (stoppedAt.observedNanos - before.first) / 1_000_000.0
        val underruns = onWorker(audio) { requireNotNull(field<AudioTrack?>(audio, "track")).underrunCount }
        report.put("scope", "explicit getTimestamp-unavailable policy injection on otherwise running native PCM")
            .put("deadline_from_last_verified_ms", elapsedMs).put("reason", stoppedAt.reason)
            .put("underruns_before", before.second).put("underruns_after", underruns)
        assertEquals("timestamp_revalidation_timeout", stoppedAt.reason)
        assertTrue("Finite recovery must not restart its deadline on each poll", elapsedMs in 300.0..500.0)
        assertEquals("This case must isolate clock availability, not starve PCM", before.second, underruns)
        assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.INTERRUPTED, audio.commitEvent(mapped) { mutations++ })
        assertEquals(0, mutations)
        assertFalse(audio.canPublishResult())
        report.put("status", "passed")
    }

    private fun verifyMappedFence(audio: GuardedPcmAudioTrackPlayer,
        events: Map<Long, GuardedPcmAudioTrackPlayer.EventMapping>, report: JSONObject) {
        val mapped = requestMapped(audio, events)
        // Let the ordinary100ms advance grace pass. No watermark has been committed.
        SystemClock.sleep(150)
        onWorker(audio) {
            val inputs = field<Map<Long, Any>>(audio, "inputs")
            val inputNanos = field<Long>(requireNotNull(inputs[mapped.id]), "nanos")
            val timeline = requireNotNull(audio.currentTimeline())
            val source = requireNotNull(mapped.sourceSeconds)
            val correlations = field<java.util.ArrayDeque<Any>>(audio, "correlations")
            val type = requireNotNull(correlations.peekLast()).javaClass
            val constructor = type.getDeclaredConstructor(java.lang.Long.TYPE, java.lang.Long.TYPE, java.lang.Long.TYPE)
                .apply { isAccessible = true }
            // Explicit policy model: a newer correlation shifts source projection by20ms.
            // This is NOT presented as a measured native clock/route discontinuity.
            val frame = (timeline.firstSourceNativeFrame + (source + .020) * RATE - timeline.sourceBaseFrame).roundToLong()
            val injected = constructor.newInstance(frame, inputNanos, inputNanos)
            correlations.addLast(injected)
            try {
                var advanced = Double.NaN
                val advance = audio.advanceWatermark(mapped.epoch, 8.0) { advanced = it }
                var mutations = 0
                val commit = audio.commitEvent(mapped) { mutations++ }
                report.put("scope", "policy invariant: actual native mapping plus one explicitly injected +20ms correlation")
                    .put("mapped_source_seconds", source).put("advanced_source_seconds", advanced)
                    .put("advance_decision", advance.name).put("commit_decision", commit.name)
                assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED, advance)
                assertTrue("Advance must remain before the immutable accepted mapping", advanced <= source - 1e-9)
                assertEquals(GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED, commit)
                assertEquals(1, mutations)
                assertFalse(audio.attemptInvalid)
            } finally { correlations.remove(injected) }
        }
        report.put("status", "passed")
    }

    private fun <T> onWorker(audio: GuardedPcmAudioTrackPlayer, action: () -> T): T {
        val worker = field<Handler>(audio, "worker")
        val guard = field<ReentrantLock>(audio, "guard")
        val result = AtomicReference<Result<T>?>()
        val done = CountDownLatch(1)
        check(worker.post {
            try { result.set(runCatching { guard.withLock { action() } }) }
            finally { done.countDown() }
        })
        check(done.await(3, TimeUnit.SECONDS)) { "Native worker operation timed out" }
        return requireNotNull(result.get()).getOrThrow()
    }

    private fun await(label: String, timeoutMs: Long, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) { check(SystemClock.elapsedRealtime() < end) { "$label timed out" }; SystemClock.sleep(2) }
    }
    private fun waitUntil(nanos: Long) { while (System.nanoTime() < nanos) SystemClock.sleep(1) }
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private companion object { const val RATE = 22_050 }
}
