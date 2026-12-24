package cz.garon.pulselane

import android.content.Intent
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
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Actual native seek/intent checks on the PCM transport behind GameAudioPlayer (AudioTrack over the decoded file). Opt-in
 * only on the owned silent API35 AVD.
 */
@RunWith(AndroidJUnit4::class)
class GamePauseSeekInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun wavPauseThenResumeObservations() = formatPauseThenResume("pulse-fixture.wav")
    @Test fun cbrPauseThenResumeObservations() = formatPauseThenResume("pulse-fixture-cbr.mp3")
    @Test fun vbrPauseThenResumeObservations() = formatPauseThenResume("pulse-fixture-vbr.mp3")

    private fun formatPauseThenResume(asset: String) {
        requireOptIn()
        val targetArgument = InstrumentationRegistry.getArguments().getString("pauseSeekTargetMs") ?: "3123"
        check(targetArgument == "3120" || targetArgument == "3123") { "pauseSeekTargetMs must be3120 or3123" }
        val targetMs = targetArgument.toInt()
        val targetSeconds = targetMs / 1000.0
        withForeground {
            withPlayer(asset) { probe ->
                probe.audio.play()
                probe.await { probe.audio.state == GameAudioPlayer.State.PLAYING && probe.audio.positionSeconds() > 3.60 }
                val original = probe.nativeSnapshot()
                val id = probe.audio.pauseAt(targetSeconds)
                probe.await { probe.acknowledgement.get()?.requestId == id }
                val ack = requireNotNull(probe.acknowledgement.get())
                val native = probe.nativeSnapshot()
                emit("format", asset, ack, original, native, probe)
                assertEquals(targetSeconds, ack.requestedSeconds, 0.0)
                assertTrue("Seek must not skip forward for $asset", ack.actualSeconds <= targetSeconds)
                assertTrue("Seek replay is at most50ms for $asset", ack.actualSeconds >= targetSeconds - .050)
                assertEquals(GameAudioPlayer.State.PAUSED, probe.audio.state)
                assertFalse(native.getBoolean("playing"))
                assertSameSource(original, native)
                assertEquals("The transport stands on the acknowledged frame", ack.actualSeconds, native.getDouble("base_seconds"), 0.0)
                assertEquals(ack.actualSeconds, probe.audio.positionSeconds(), 0.0)
                SystemClock.sleep(100)
                assertEquals(ack.actualSeconds, probe.audio.positionSeconds(), 0.0)
                // A paused transport has no playback clock: no touch time maps to the song until it plays again.
                assertTrue("A paused transport maps no event time", probe.audio.positionAtEventTime(SystemClock.uptimeMillis()).isNaN())
                assertTrue(probe.callbacksOnMain.get())
                val samples = probe.resumeSamples()
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("stream", "\nPause seek resume samples: " + samples.put("asset", asset).put("target_ms", targetMs) + "\n")
                })
                // Completeness only: no new continuity, seek accuracy or FPS threshold is inferred.
                assertTrue("All eight post-start observations are required", samples.getBoolean("complete"))
                assertTrue("Sampling callbacks must be removed", samples.getBoolean("cleanup_complete"))
            }
        }
    }

    @Test fun newerPlaySurvivesQueuedSeekButLaterPauseCancelsIt() {
        requireOptIn()
        withForeground {
            withPlayer("pulse-fixture.wav") { probe ->
                probe.audio.play()
                probe.await { probe.playingCallbacks.get() >= 1 && probe.audio.positionSeconds() > .45 }
                val original = probe.nativeSnapshot()
                val beforeResume = probe.playingCallbacks.get()
                val firstId = withWorkerGate(probe) {
                    val id = probe.audio.pauseAt(.123)
                    probe.audio.play() // Newer than pauseAt; worker must not erase this intent.
                    id
                }
                probe.await { probe.acknowledgement.get()?.requestId == firstId &&
                    probe.audio.state == GameAudioPlayer.State.PLAYING && probe.playingCallbacks.get() > beforeResume &&
                    probe.audio.positionSeconds() > .22 }
                val first = requireNotNull(probe.acknowledgement.get())
                val resumed = probe.nativeSnapshot()
                emit("newer_play", "pulse-fixture.wav", first, original, resumed, probe)
                assertTrue(resumed.getBoolean("playing"))
                assertSameSource(original, resumed)
                assertEquals(.123, first.requestedSeconds, 0.0)
                assertTrue(first.actualSeconds >= .073 && first.actualSeconds <= .123)

                probe.await { probe.audio.positionSeconds() > .55 }
                val beforeCancelled = probe.playingCallbacks.get()
                val secondId = withWorkerGate(probe) {
                    val id = probe.audio.pauseAt(.321)
                    probe.audio.play()
                    probe.audio.pause() // Latest intent cancels start, not the seek/ACK.
                    id
                }
                probe.await { probe.acknowledgement.get()?.requestId == secondId && probe.audio.state == GameAudioPlayer.State.PAUSED }
                val second = requireNotNull(probe.acknowledgement.get())
                val stopped = probe.nativeSnapshot()
                emit("later_pause", "pulse-fixture.wav", second, original, stopped, probe)
                assertTrue(secondId > firstId)
                assertEquals(.321, second.requestedSeconds, 0.0)
                assertTrue(second.actualSeconds >= .271 && second.actualSeconds <= .321)
                assertFalse(stopped.getBoolean("playing"))
                assertSameSource(original, stopped)
                SystemClock.sleep(200)
                assertEquals("A cancelled play never published PLAYING", beforeCancelled, probe.playingCallbacks.get())
                assertEquals(GameAudioPlayer.State.PAUSED, probe.audio.state)
                assertEquals(second.actualSeconds, probe.audio.positionSeconds(), 0.0)
                assertTrue(probe.callbacksOnMain.get())
            }
        }
    }

    /** A visible owned error screen supplies foreground audio-focus eligibility, without a library scan. */
    private fun withForeground(block: () -> Unit) {
        val id = UUID.randomUUID().toString()
        var activityWorker: ExecutorService? = null
        val scenario = ActivityScenario.launch<GameActivity>(Intent(context, GameActivity::class.java)
            .putExtra(GameActivity.EXTRA_SONG_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            val ui = GameTestUi(id)
            val end = SystemClock.elapsedRealtime() + 10_000
            var focused = false
            while (!focused && SystemClock.elapsedRealtime() < end) {
                focused = ui.onActivity {
                    activityWorker = field(it, "worker")
                    it.hasWindowFocus() && field<Any>(it, "mode").toString() == "ERROR"
                }
                if (!focused) SystemClock.sleep(10)
            }
            check(focused) { "Owned foreground host did not settle" }
            block()
        } finally {
            scenario.close()
            activityWorker?.let { check(it.awaitTermination(5, TimeUnit.SECONDS)) }
        }
    }

    private fun withPlayer(asset: String, block: (Probe) -> Unit) {
        val file = File(context.cacheDir, "pause-seek-${UUID.randomUUID()}-$asset")
        var probe: Probe? = null
        try {
            instrumentation.context.assets.open(asset).use { source -> file.outputStream().use { source.copyTo(it) } }
            val created = Probe(file).also { probe = it }
            created.audio.prepare()
            created.await { created.audio.state == GameAudioPlayer.State.READY }
            block(created)
        } finally {
            probe?.let {
                it.audio.release()
                val thread = field<Thread>(it.audio, "thread")
                thread.join(5_000)
                check(!thread.isAlive) { "Owned audio worker did not terminate; retaining its file" }
            }
            check(!file.exists() || file.delete())
        }
    }

    private inner class Probe(file: File) {
        val acknowledgement = AtomicReference<GameAudioPlayer.PauseAcknowledgement?>()
        val error = AtomicReference<String?>()
        val playingCallbacks = AtomicInteger()
        val callbacksOnMain = AtomicBoolean(true)
        val audio = GameAudioPlayer(context, file, object : GameAudioPlayer.Listener {
            private fun threadCheck() { if (Looper.myLooper() != Looper.getMainLooper()) callbacksOnMain.set(false) }
            override fun onStateChanged(state: GameAudioPlayer.State) {
                threadCheck(); if (state == GameAudioPlayer.State.PLAYING) playingCallbacks.incrementAndGet()
            }
            override fun onPauseSettled(acknowledgement: GameAudioPlayer.PauseAcknowledgement) {
                threadCheck(); this@Probe.acknowledgement.set(acknowledgement)
            }
            override fun onError(message: String) { threadCheck(); error.set(message) }
            override fun onInterrupted(message: String) { threadCheck(); error.set(message) }
        })
        fun await(predicate: () -> Boolean) {
            val end = SystemClock.elapsedRealtime() + 8_000
            do {
                error.get()?.let { throw AssertionError(it) }
                if (predicate()) return
                SystemClock.sleep(5)
            } while (SystemClock.elapsedRealtime() < end)
            throw AssertionError("Native state/ACK did not settle within8s")
        }
        /**
         * Diagnostic only: sampling is posted behind play(), before any UI PLAYING wait. The PCM transport starts its
         * AudioTrack on its own thread, so the starter waits on the facade worker for that start, then plans the rows.
         */
        fun resumeSamples(): JSONObject {
            val handler = field<Handler>(audio, "worker")
            val offsets = longArrayOf(0, 10, 25, 50, 100, 200, 400, 800)
            val rows = Array(offsets.size) { AtomicReference<JSONObject?>() }
            val cancelled = AtomicBoolean(false)
            val done = CountDownLatch(offsets.size)
            val startUptime = java.util.concurrent.atomic.AtomicLong()
            val failure = AtomicReference<Throwable?>()
            val commands = offsets.mapIndexed { index, offset -> Runnable {
                try {
                    if (!cancelled.get()) {
                        val beginNanos = System.nanoTime()
                        val uptime = SystemClock.uptimeMillis()
                        val transport = requireNotNull(field<GuardedPcmAudioTrackPlayer?>(audio, "transport"))
                        val native = transport.snapshot
                        val row = JSONObject().put("planned_offset_ms", offset)
                            .put("planned_uptime_ms", startUptime.get() + offset).put("observed_uptime_ms", uptime)
                            .put("read_begin_nanos", beginNanos).put("native_state", native.state.name)
                            .put("native_epoch", native.epoch).put("clock_kind", native.clockKind.name)
                            .put("playback_head_frames", native.playbackHeadFrames).put("written_frames", native.writtenFrames)
                            .put("native_timestamp", native.timestampFrame?.let {
                                JSONObject().put("frame", it).put("nanos", native.timestampNanos ?: JSONObject.NULL)
                            } ?: JSONObject.NULL)
                            .put("track_identity", native.trackIdentity).put("transport_state", audio.state.name)
                            .put("position_seconds", audio.positionSeconds().takeIf { it.isFinite() } ?: JSONObject.NULL)
                            .put("published_timeline", audio.timeline?.let {
                                JSONObject().put("epoch", it.epoch).put("source_base_seconds", it.sourceBaseSeconds)
                                    .put("source_start_uptime_ms", it.estimatedSourceStartUptimeMillis).put("authority", it.authority.name)
                            } ?: JSONObject.NULL)
                            .put("pause_acknowledgement", audio.pauseAcknowledgement?.let {
                                JSONObject().put("request_id", it.requestId).put("requested_seconds", it.requestedSeconds)
                                    .put("actual_seconds", it.actualSeconds)
                            } ?: JSONObject.NULL).put("read_finished_nanos", System.nanoTime())
                        if (!cancelled.get()) rows[index].set(row)
                    }
                } catch (problem: Throwable) { failure.compareAndSet(null, problem) }
                finally { done.countDown() }
            } }
            val began = SystemClock.elapsedRealtime()
            val starter = object : Runnable {
                override fun run() {
                    try {
                        if (cancelled.get()) return
                        val nativeStart = audio.playbackStartUptimeMillis
                        if (nativeStart <= 0) {
                            check(SystemClock.elapsedRealtime() - began < 1_000) { "Native start boundary is unavailable" }
                            check(handler.postDelayed(this, 1))
                            return
                        }
                        startUptime.set(nativeStart)
                        commands.forEachIndexed { index, command -> check(handler.postAtTime(command, nativeStart + offsets[index])) }
                    } catch (problem: Throwable) {
                        failure.compareAndSet(null, problem)
                        repeat(offsets.size) { done.countDown() }
                    }
                }
            }
            var collected = false
            var cleanupComplete = false
            try {
                audio.play()
                check(handler.post(starter))
                collected = done.await(2, TimeUnit.SECONDS)
            } finally {
                cancelled.set(true)
                handler.removeCallbacks(starter)
                commands.forEach(handler::removeCallbacks)
                // A bounded worker fence ensures an already executing native read has finished.
                val stopped = CountDownLatch(1)
                cleanupComplete = handler.post { stopped.countDown() } && stopped.await(500, TimeUnit.MILLISECONDS)
            }
            val sampled = rows.mapNotNull { it.get() }
            return JSONObject().put("schema_version", 2).put("case", "post_start_native_diagnostic")
                .put("scope", "Eight snapshot observations of the PCM transport only; no independent presentation or gameplay proof")
                .put("planned_offsets_ms", JSONArray(offsets.toList())).put("sample_budget_ms", 2000)
                .put("cancel_fence_budget_ms", 500).put("elapsed_ms", SystemClock.elapsedRealtime() - began)
                .put("native_start_uptime_ms", startUptime.get()).put("samples", JSONArray(sampled))
                .put("error", failure.get()?.toString() ?: error.get() ?: JSONObject.NULL)
                .put("complete", collected && sampled.size == offsets.size && failure.get() == null && error.get() == null)
                .put("cleanup_complete", cleanupComplete)
        }

        /** The transport and its decoded PCM, read behind the facade's queued commands. A seek opens a new AudioTrack segment. */
        fun nativeSnapshot(): JSONObject {
            val handler = field<Handler>(audio, "worker")
            val done = CountDownLatch(1); val result = AtomicReference<Result<JSONObject>>()
            val cancelled = AtomicBoolean(false)
            val command = Runnable {
                try {
                    if (!cancelled.get()) result.set(runCatching {
                        val transport = requireNotNull(field<GuardedPcmAudioTrackPlayer?>(audio, "transport"))
                        val native = transport.snapshot
                        JSONObject().put("transport_identity", System.identityHashCode(transport))
                            .put("pcm_identity", System.identityHashCode(requireNotNull(field<Any?>(audio, "prepared"))))
                            .put("track_identity", native.trackIdentity).put("epoch", native.epoch)
                            .put("base_seconds", native.baseFrame.toDouble() / field<Int>(audio, "sampleRate"))
                            .put("playing", native.state == GuardedPcmAudioTrackPlayer.State.PLAYING)
                            .put("native_state", native.state.name).put("state", audio.state.name)
                    })
                } finally { done.countDown() }
            }
            check(handler.post(command))
            if (!done.await(3, TimeUnit.SECONDS)) {
                cancelled.set(true); handler.removeCallbacks(command); throw AssertionError("Native read timed out")
            }
            return requireNotNull(result.get()).getOrThrow()
        }
    }

    /** A seek and a resume reuse the prepared transport and its decoded PCM: nothing is decoded again. */
    private fun assertSameSource(before: JSONObject, after: JSONObject) {
        assertEquals("The same PCM transport", before.getInt("transport_identity"), after.getInt("transport_identity"))
        assertEquals("The same decoded PCM", before.getInt("pcm_identity"), after.getInt("pcm_identity"))
    }

    /** Explicit queue-delay fault injection, self-releasing within1s and always released in finally. */
    private fun <T> withWorkerGate(probe: Probe, block: () -> T): T {
        val handler = field<Handler>(probe.audio, "worker")
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val exited = CountDownLatch(1)
        val cancelled = AtomicBoolean(false); val began = AtomicBoolean(false); val explicit = AtomicBoolean(false)
        val command = Runnable {
            began.set(true)
            try {
                if (!cancelled.get()) { entered.countDown(); explicit.set(release.await(1, TimeUnit.SECONDS)) }
            } finally { entered.countDown(); exited.countDown() }
        }
        check(handler.post(command))
        try {
            check(entered.await(3, TimeUnit.SECONDS)) { "Worker gate did not enter" }
            val value = block()
            release.countDown()
            check(exited.await(3, TimeUnit.SECONDS) && explicit.get()) { "Worker gate self-released before intent sequence" }
            return value
        } finally {
            cancelled.set(true); release.countDown(); handler.removeCallbacks(command)
            if (began.get()) check(exited.await(3, TimeUnit.SECONDS))
        }
    }

    private fun emit(kind: String, asset: String, ack: GameAudioPlayer.PauseAcknowledgement,
                     original: JSONObject, current: JSONObject, probe: Probe) {
        val row = JSONObject().put("schema_version", 1).put("case", kind).put("asset", asset)
            .put("request_id", ack.requestId).put("requested_seconds", ack.requestedSeconds).put("actual_seconds", ack.actualSeconds)
            .put("difference_ms", (ack.actualSeconds - ack.requestedSeconds) * 1000)
            .put("native_before", original).put("native_after", current).put("callbacks_on_main", probe.callbacksOnMain.get())
            .put("playing_callbacks", probe.playingCallbacks.get())
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPause seek observation: $row\n") })
    }
    private fun requireOptIn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("silentAudioTests") == "true" && args.getString("pauseSeekQa") == "true")
        check(Build.VERSION.SDK_INT == 35)
    }
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
}
