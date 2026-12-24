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
import java.util.concurrent.atomic.AtomicReference

/** Source-frame/native-counter proof only; no speaker loopback or old-chart compatibility claim. */
@RunWith(AndroidJUnit4::class)
class PcmAudioTrackPlayerInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun exactSourceFramesPauseResumeLatestIntentAndNativeEof() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("silentAudioTests") == "true" && args.getString("pcmPlayerQa") == "true")
        check(Build.VERSION.SDK_INT == 35)
        val owner = requireNotNull(args.getString("pcmPlayerOwnerToken"))
        check(owner.matches(Regex("[a-f0-9]{32}")))
        val report = JSONObject().put("schema_version", 1).put("owner_token", owner)
            .put("scope", "exact source bytes and AudioTrack counters; no acoustic output oracle")
        val observations = JSONArray(); report.put("observations", observations)
        var player: PcmAudioTrackPlayer? = null
        var pcm: PcmAudioFile? = null
        var playerClosed = false; var fixtureRemoved = false; var foregroundClosed = false
        var scenario: ActivityScenario<GameActivity>? = null
        var hostWorker: ExecutorService? = null
        var failure: Throwable? = null
        try {
            val hostId = UUID.randomUUID().toString()
            scenario = ActivityScenario.launch<GameActivity>(Intent(context, GameActivity::class.java)
                .putExtra(GameActivity.EXTRA_SONG_ID, hostId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val ui = GameTestUi(hostId)
            await("foreground error screen", 10_000) {
                ui.onActivity {
                    hostWorker = field(it, "worker")
                    it.hasWindowFocus() && field<Any>(it, "mode").toString() == "ERROR"
                }
            }
            val fixture = createFixture().also { pcm = it }
            val completions = AtomicInteger()
            val callbacksOnMain = AtomicBoolean(true)
            val audio = PcmAudioTrackPlayer(fixture, object : PcmAudioTrackPlayer.Listener {
                override fun onStateChanged(state: PcmAudioTrackPlayer.State) {
                    if (Looper.myLooper() != Looper.getMainLooper()) callbacksOnMain.set(false)
                }
                override fun onPositioned(value: PcmAudioTrackPlayer.Positioned) {
                    if (Looper.myLooper() != Looper.getMainLooper()) callbacksOnMain.set(false)
                }
                override fun onCompletion(snapshot: PcmAudioTrackPlayer.Snapshot) {
                    if (Looper.myLooper() != Looper.getMainLooper()) callbacksOnMain.set(false)
                    completions.incrementAndGet()
                }
            }).also { player = it }
            fun waitFor(label: String, predicate: () -> Boolean) = await(label, 5_000) {
                audio.error?.let { throw AssertionError(it) }; predicate()
            }
            audio.prepare()
            waitFor("prepare") { audio.state == PcmAudioTrackPlayer.State.READY }
            val target = 23_457L // Non-millisecond/non-buffer-aligned frame, manually fixed before running.
            val firstRequest = audio.seekToFrame(target)
            waitFor("exact source seek") { audio.positioned?.requestId == firstRequest }
            val frozen = audio.snapshot
            assertEquals(target, frozen.baseFrame)
            assertEquals(0L, frozen.writtenFrames)
            assertEquals(0L, frozen.playbackHeadFrames)
            assertEquals(target.toDouble() / RATE, audio.positionSeconds(), 0.0)
            val nativeBefore = readNative(audio)
            assertEquals(0L, nativeBefore.getLong("head_frames"))
            audio.play()
            waitFor("native presentation counter advances") {
                audio.snapshot.playbackHeadFrames >= RATE / 4 && audio.snapshot.clockKind != PcmAudioTrackPlayer.ClockKind.WAITING
            }
            val running = audio.snapshot
            val nativeRunning = readNative(audio)
            assertEquals(target, requireNotNull(running.firstWriteSourceFrame))
            assertEquals(expectedPrefix(target, running.firstWritePrefixHex.length / 2), running.firstWritePrefixHex)
            assertTrue(running.playbackHeadFrames > 0)
            assertTrue(nativeRunning.getLong("head_frames") >= running.playbackHeadFrames)
            assertTrue(running.writtenFrames >= running.playbackHeadFrames)
            assertEquals(0, completions.get())
            observations.put(row("first_play", running, nativeRunning))

            val pauseRequest = audio.pauseAtFrame(target)
            waitFor("pause at exact source frame") { audio.positioned?.requestId == pauseRequest }
            val paused = audio.snapshot
            val nativePaused = readNative(audio)
            assertTrue(paused.epoch > running.epoch)
            assertNotEquals(running.trackIdentity, paused.trackIdentity)
            assertEquals(target, paused.baseFrame)
            assertEquals(0L, nativePaused.getLong("head_frames"))
            assertEquals(AudioTrack.PLAYSTATE_STOPPED, nativePaused.getInt("play_state"))
            SystemClock.sleep(100)
            assertEquals(target.toDouble() / RATE, audio.positionSeconds(), 0.0)
            assertNull(audio.positionAtEventTime(SystemClock.uptimeMillis(), running.epoch))
            observations.put(row("paused", paused, nativePaused))

            // A newer play survives asynchronous source positioning; a still later pause cancels it.
            val resumedRequest = audio.seekToFrame(34_567)
            audio.play()
            waitFor("newer play") { audio.positioned?.requestId == resumedRequest && audio.snapshot.playbackHeadFrames > RATE / 10 }
            val resumed = audio.snapshot
            assertEquals(34_567L, resumed.baseFrame)
            assertEquals(34_567L, requireNotNull(resumed.firstWriteSourceFrame))
            assertEquals(expectedPrefix(34_567, resumed.firstWritePrefixHex.length / 2), resumed.firstWritePrefixHex)
            observations.put(row("resumed", resumed, readNative(audio)))
            val cancelledRequest = withWorkerGate(audio) {
                val request = audio.seekToFrame(target)
                audio.play(); audio.pause()
                request
            }
            waitFor("later pause") { audio.positioned?.requestId == cancelledRequest && audio.state == PcmAudioTrackPlayer.State.PAUSED }
            SystemClock.sleep(100)
            assertEquals(0L, readNative(audio).getLong("head_frames"))
            assertEquals(0L, audio.snapshot.writtenFrames)

            val tail = fixture.frameCount - RATE / 3
            val tailRequest = audio.seekToFrame(tail)
            audio.play()
            waitFor("EOF from consumed native frames") { audio.state == PcmAudioTrackPlayer.State.COMPLETED && completions.get() == 1 }
            val completed = audio.snapshot
            assertEquals(tailRequest, requireNotNull(audio.positioned).requestId)
            assertEquals(tail, completed.baseFrame)
            assertEquals(fixture.frameCount - tail, completed.writtenFrames)
            assertEquals(fixture.frameCount - tail, completed.playbackHeadFrames)
            assertEquals(fixture.durationSeconds, audio.positionSeconds(), 0.0)
            assertEquals(expectedPrefix(tail, completed.firstWritePrefixHex.length / 2), completed.firstWritePrefixHex)
            assertTrue(callbacksOnMain.get())
            observations.put(row("completed", completed, readNative(audio)))

            // Deterministic EOF ordering: real native head reaches the queued tail, then a public play
            // is queued behind that worker turn, before the normal pump observes/handles EOF.
            val orderingRequest = audio.seekToFrame(tail)
            audio.play()
            waitFor("tail queued before EOF ordering gate") {
                audio.positioned?.requestId == orderingRequest && audio.state == PcmAudioTrackPlayer.State.PLAYING &&
                    audio.snapshot.writtenFrames == fixture.frameCount - tail &&
                    audio.snapshot.playbackHeadFrames < fixture.frameCount - tail
            }
            val oldEpoch = audio.snapshot.epoch
            observations.put(queuePlayBehindNativeEof(audio, fixture.frameCount - tail))
            waitFor("queued newer play survives actual EOF") {
                audio.state == PcmAudioTrackPlayer.State.PLAYING && audio.snapshot.epoch > oldEpoch &&
                    audio.snapshot.baseFrame == 0L && audio.snapshot.playbackHeadFrames >= RATE / 10
            }
            val restarted = audio.snapshot
            assertEquals(0L, requireNotNull(restarted.firstWriteSourceFrame))
            assertEquals(expectedPrefix(0, restarted.firstWritePrefixHex.length / 2), restarted.firstWritePrefixHex)
            observations.put(row("queued_play_after_eof", restarted, readNative(audio)))
            assertTrue(callbacksOnMain.get())
            report.put("status", "passed").put("pcm_sha256", fixture.pcmSha256)
                .put("frame_count", fixture.frameCount).put("rate", RATE).put("channels", CHANNELS)
        } catch (problem: Throwable) {
            failure = problem; report.put("status", "failed").put("error", problem.toString())
        } finally {
            fun cleanup(action: () -> Unit) {
                try { action() } catch (problem: Throwable) {
                    if (failure == null) failure = problem else failure!!.addSuppressed(problem)
                }
            }
            cleanup { player?.release(); playerClosed = player == null || player!!.awaitReleased(6_000); check(playerClosed) }
            cleanup { if (playerClosed) { pcm?.close(); fixtureRemoved = pcm?.directory?.exists() != true } }
            cleanup { scenario?.close(); foregroundClosed = hostWorker?.awaitTermination(5, TimeUnit.SECONDS) != false; check(foregroundClosed) }
            report.put("cleanup", JSONObject().put("player_joined", playerClosed).put("fixture_removed", fixtureRemoved)
                .put("foreground_closed", foregroundClosed))
            if (failure != null) report.put("status", "failed")
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nPCM player observation: $report\n") })
        }
        failure?.let { throw it }
    }

    private fun row(label: String, value: PcmAudioTrackPlayer.Snapshot, native: JSONObject) = JSONObject()
        .put("label", label).put("state", value.state.name).put("epoch", value.epoch).put("base_frame", value.baseFrame)
        .put("kind", value.clockKind.name).put("clock_frame", value.clockTrackFrame).put("clock_nanos", value.clockNanos)
        .put("sampled_nanos", value.sampledNanos).put("written_frames", value.writtenFrames)
        .put("head_frames", value.playbackHeadFrames).put("timestamp_frame", value.timestampFrame ?: JSONObject.NULL)
        .put("timestamp_nanos", value.timestampNanos ?: JSONObject.NULL).put("first_write_frame", value.firstWriteSourceFrame)
        .put("first_write_prefix_hex", value.firstWritePrefixHex).put("native_buffer_frames", value.nativeBufferFrames)
        .put("underruns", value.underruns).put("native", native)

    private fun readNative(audio: PcmAudioTrackPlayer): JSONObject {
        val handler = field<Handler>(audio, "worker")
        val result = AtomicReference<Result<JSONObject>?>(); val done = CountDownLatch(1); val cancelled = AtomicBoolean()
        val command = Runnable {
            try {
                if (!cancelled.get()) result.set(runCatching {
                    val track = requireNotNull(field<AudioTrack?>(audio, "track"))
                    val stamp = AudioTimestamp(); val available = track.getTimestamp(stamp)
                    JSONObject().put("observed_nanos", System.nanoTime()).put("identity", System.identityHashCode(track))
                        .put("head_frames", track.playbackHeadPosition.toLong() and 0xffffffffL).put("play_state", track.playState)
                        .put("timestamp_available", available).put("timestamp_frame", if (available) stamp.framePosition else JSONObject.NULL)
                        .put("timestamp_nanos", if (available) stamp.nanoTime else JSONObject.NULL)
                })
            } finally { done.countDown() }
        }
        check(handler.post(command))
        try { check(done.await(2, TimeUnit.SECONDS)); return requireNotNull(result.get()).getOrThrow() }
        finally { cancelled.set(true); handler.removeCallbacks(command) }
    }

    /** Scheduler fault injection, <=1s: no clock/session/native frame value is assigned by the test. */
    private fun queuePlayBehindNativeEof(audio: PcmAudioTrackPlayer, expectedHead: Long): JSONObject {
        val handler = field<Handler>(audio, "worker")
        val atEof = CountDownLatch(1); val continuePump = CountDownLatch(1); val exited = CountDownLatch(1)
        val cancelled = AtomicBoolean(); val began = AtomicBoolean()
        val result = AtomicReference<Result<JSONObject>?>()
        val publicPlayUptime = java.util.concurrent.atomic.AtomicLong()
        val command = Runnable {
            began.set(true)
            try {
                if (!cancelled.get()) result.set(runCatching {
                    val deadline = SystemClock.uptimeMillis() + 1_000
                    val native = requireNotNull(field<AudioTrack?>(audio, "track"))
                    check(audio.state == PcmAudioTrackPlayer.State.PLAYING)
                    check(audio.snapshot.writtenFrames == expectedHead)
                    var head = native.playbackHeadPosition.toLong() and 0xffffffffL
                    while (head < expectedHead && !cancelled.get() && SystemClock.uptimeMillis() < deadline) {
                        SystemClock.sleep(1)
                        head = native.playbackHeadPosition.toLong() and 0xffffffffL
                    }
                    check(head == expectedHead && !cancelled.get()) { "Native EOF precondition was not observed" }
                    val observedEof = SystemClock.uptimeMillis()
                    atEof.countDown()
                    check(continuePump.await((deadline - SystemClock.uptimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS))
                    check(!cancelled.get() && publicPlayUptime.get() >= observedEof) { "Queued play precondition missing" }
                    // Invoke the existing pump in this worker turn. It reads the actual head and decides EOF itself.
                    field<Runnable>(audio, "pump").run()
                    check(audio.state == PcmAudioTrackPlayer.State.COMPLETED)
                    JSONObject().put("label", "eof_queued_play_ordering").put("fault_injection", "bounded worker scheduling gate")
                        .put("expected_head", expectedHead).put("observed_head", head).put("eof_uptime_ms", observedEof)
                        .put("public_play_uptime_ms", publicPlayUptime.get()).put("state_after_real_pump", audio.state.name)
                })
            } finally { atEof.countDown(); exited.countDown() }
        }
        check(handler.post(command))
        try {
            check(atEof.await(2, TimeUnit.SECONDS))
            result.get()?.exceptionOrNull()?.let { throw it }
            check(exited.count > 0) { "EOF gate ended before the play request" }
            publicPlayUptime.set(SystemClock.uptimeMillis())
            audio.play() // The intent is immediate; its worker command remains behind command above.
            continuePump.countDown()
            check(exited.await(2, TimeUnit.SECONDS))
            return requireNotNull(result.get()).getOrThrow()
        } finally {
            cancelled.set(true); continuePump.countDown(); handler.removeCallbacks(command)
            if (began.get()) check(exited.await(2, TimeUnit.SECONDS))
        }
    }

    /** Explicit queue-order fault injection, at most1s, always released before player/file cleanup. */
    private fun <T> withWorkerGate(audio: PcmAudioTrackPlayer, block: () -> T): T {
        val handler = field<Handler>(audio, "worker")
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val exited = CountDownLatch(1)
        val cancelled = AtomicBoolean(); val began = AtomicBoolean(); val explicit = AtomicBoolean()
        val command = Runnable {
            began.set(true)
            try { if (!cancelled.get()) { entered.countDown(); explicit.set(release.await(1, TimeUnit.SECONDS)) } }
            finally { entered.countDown(); exited.countDown() }
        }
        check(handler.post(command))
        try {
            check(entered.await(2, TimeUnit.SECONDS))
            val value = block()
            release.countDown()
            check(exited.await(2, TimeUnit.SECONDS) && explicit.get()) { "Intent gate self-released" }
            return value
        } finally {
            cancelled.set(true); release.countDown(); handler.removeCallbacks(command)
            if (began.get()) check(exited.await(2, TimeUnit.SECONDS))
        }
    }

    private fun createFixture(): PcmAudioFile {
        val directory = File(context.cacheDir.canonicalFile, "pcm-${UUID.randomUUID()}")
        check(directory.mkdir())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(File(directory, "audio.pcm")).use { output ->
                val block = ByteArray(1024 * CHANNELS * 2)
                var frame = 0L
                while (frame < RATE * 4L) {
                    val count = minOf(1024L, RATE * 4L - frame).toInt()
                    repeat(count * CHANNELS * 2) { i -> block[i] = fixtureByte(frame, i) }
                    output.write(block, 0, count * CHANNELS * 2); digest.update(block, 0, count * CHANNELS * 2)
                    frame += count
                }
            }
            val metadata = "{\"fixture\":\"known frame code; no decoder\",\"rate\":$RATE,\"channels\":$CHANNELS}"
            File(directory, "metadata.json").writeText(metadata)
            File(directory, "buffers.tsv").writeText("first_frame\tframe_count\tpresentation_time_us\tflags\n")
            return PcmAudioFile(directory, RATE, CHANNELS, RATE * 4L, hex(digest.digest()), metadata)
        } catch (problem: Throwable) {
            directory.listFiles()?.forEach { it.delete() }; directory.delete(); throw problem
        }
    }
    private fun fixtureByte(startFrame: Long, byteIndex: Int): Byte {
        val frame = startFrame + byteIndex / (CHANNELS * 2)
        val channel = byteIndex / 2 % CHANNELS
        val value = ((frame * 17 + channel * 1009) % 12_001 - 6000).toInt()
        return (if (byteIndex % 2 == 0) value else value shr 8).toByte()
    }
    private fun expectedPrefix(frame: Long, count: Int): String {
        assertTrue("At least one whole frame must have been submitted", count >= CHANNELS * 2)
        return hex(ByteArray(count) { fixtureByte(frame, it) })
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun await(label: String, timeoutMs: Long, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) { check(SystemClock.elapsedRealtime() < end) { "$label timed out" }; SystemClock.sleep(5) }
    }
    @Suppress("UNCHECKED_CAST") private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
    private companion object { const val RATE = 22_050; const val CHANNELS = 2 }
}
