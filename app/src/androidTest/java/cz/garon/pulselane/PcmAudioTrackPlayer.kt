package cz.garon.pulselane

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/** Scratch transport. Owner supplies foreground/focus policy, pauses on lifecycle loss and joins release.
 * PCM frame zero is the file's append-order origin, not an asserted match to an existing chart.
 * All AudioTrack calls are serialized; disk reads never run on that thread or on the UI.
 */
internal class PcmAudioTrackPlayer(private val pcm: PcmAudioFile, private val listener: Listener) {
    enum class State { IDLE, PREPARING, READY, PLAYING, PAUSED, SEEKING, COMPLETED, ERROR, RELEASED }
    enum class ClockKind { FROZEN, WAITING, AUDIO_TIMESTAMP, PLAYBACK_HEAD }
    data class Positioned(val requestId: Long, val epoch: Long, val sourceFrame: Long)
    data class Snapshot(
        val state: State, val epoch: Long, val baseFrame: Long, val epochStartUptimeMs: Long,
        val clockKind: ClockKind, val clockTrackFrame: Long, val clockNanos: Long, val sampledNanos: Long,
        val writtenFrames: Long, val playbackHeadFrames: Long, val timestampFrame: Long?, val timestampNanos: Long?,
        val trackIdentity: Int, val firstWriteSourceFrame: Long?, val firstWritePrefixHex: String,
        val nativeBufferFrames: Int, val underruns: Int,
    )
    interface Listener {
        fun onStateChanged(state: State) {}
        /** Source cursor/native queue are ready. This is deliberately NOT presentation evidence. */
        fun onPositioned(value: Positioned) {}
        fun onCompletion(snapshot: Snapshot) {}
        fun onError(message: String) {}
    }

    init {
        require(pcm.sampleRate in 8_000..48_000 && pcm.channelCount in 1..2 && pcm.frameCount > 0)
        require(pcm.frameCount <= pcm.sampleRate.toLong() * 600) // No 32-bit head wrap in this prototype.
    }

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("Pulse PCM AudioTrack").apply { start() }
    private val worker = Handler(thread.looper)
    private val disk = Executors.newSingleThreadExecutor { task -> Thread(task, "Pulse PCM file") }
    private val released = AtomicBoolean()
    private val sequence = AtomicLong()
    private val latestPositionRequest = AtomicLong()
    private val cleanupFailure = AtomicReference<Throwable?>()
    private data class PlaybackIntent(val serial: Long, val play: Boolean)
    private val playbackIntent = AtomicReference(PlaybackIntent(0, false))
    private val playRequested: Boolean get() = playbackIntent.get().play
    private var acceptedPlay: PlaybackIntent? = null // Last play command actually handled by this worker.
    @Volatile var state = State.IDLE
        private set
    @Volatile var error: String? = null
        private set
    @Volatile var positioned: Positioned? = null
        private set
    @Volatile var snapshot = Snapshot(State.IDLE, 0, 0, 0, ClockKind.FROZEN, 0, 0, 0,
        0, 0, null, null, 0, null, "", 0, 0)
        private set

    // Audio worker owns everything below except the explicitly confined reader.
    private var track: AudioTrack? = null
    private var epoch = 0L
    private var epochStarted = 0L
    private var baseFrame = 0L
    private var cursorFrame = 0L
    private var written = 0L
    private var head = 0L
    private var lastHead32 = 0L
    private var headWrap = 0L
    private var block: ByteBuffer? = null
    private var blockFirstFrame = 0L
    private var readBusy = false
    private var readNumber = 0L
    private var pendingAck = 0L
    private var readyState = State.READY
    private var firstWriteFrame: Long? = null
    private var firstWritePrefix = ""
    private var nativeBufferFrames = 0
    private var startedNanos = 0L
    private var lastProgressNanos = 0L
    private var clockKind = ClockKind.FROZEN
    private var clockFrame = 0L
    private var clockNanos = 0L
    private var clockObservedNanos = 0L
    private var timestampFrame: Long? = null
    private var timestampNanos: Long? = null
    private var previousTimestampFrame = -1L
    private var timestampAdvances = 0
    private var lastTimestampPoll = 0L
    private var reader: PcmAudioFile.Reader? = null // Disk thread only; closed there after the last read.
    private val pump = Runnable { safely { pumpInternal() } }

    fun prepare() = enqueue { if (state == State.IDLE) resetSegment(0, 0, State.READY) }
    fun play() {
        if (released.get()) return
        val intent = newIntent(true)
        enqueue {
            if (playbackIntent.get() !== intent) return@enqueue
            acceptedPlay = intent
            when (state) {
                State.IDLE -> resetSegment(0, 0, State.READY)
                State.COMPLETED -> resetSegment(0, 0, State.READY)
                State.READY, State.PAUSED -> schedulePump()
                else -> Unit
            }
        }
    }

    /** Exact SOURCE frame. A new AudioTrack prevents accepting a timestamp from a flushed old track. */
    fun seekToFrame(frame: Long): Long = requestPosition(frame)
    fun pauseAtFrame(frame: Long): Long = requestPosition(frame)
    private fun requestPosition(frame: Long): Long {
        require(frame in 0..pcm.frameCount)
        if (released.get()) return 0
        newIntent(false)
        val id = sequence.incrementAndGet()
        latestPositionRequest.set(id)
        enqueue { if (latestPositionRequest.get() == id) resetSegment(frame, id, State.PAUSED) }
        return id
    }

    /** A later pause cancels a pending play. Worker-observed head is used; caller UI-time freeze uses pauseAtFrame. */
    fun pause() {
        if (released.get()) return
        newIntent(false)
        enqueue {
            if (state == State.PLAYING) {
                track?.pause()
                readHead()
                resetSegment((baseFrame + head).coerceAtMost(pcm.frameCount), 0, State.PAUSED)
            }
        }
    }

    fun positionSeconds(): Double = positionFrame(snapshot, System.nanoTime()) / pcm.sampleRate

    /** Caller supplies the input epoch. No historical event mapping is claimed for head-only fallback. */
    fun positionAtEventTime(eventUptimeMs: Long, expectedEpoch: Long): Double? {
        val sample = snapshot
        if (sample.epoch != expectedEpoch || sample.state != State.PLAYING ||
            sample.clockKind != ClockKind.AUDIO_TIMESTAMP || eventUptimeMs < sample.epochStartUptimeMs)
            return null
        val age = (SystemClock.uptimeMillis() - eventUptimeMs).coerceAtLeast(0).coerceAtMost(600_000)
        return positionFrame(sample, System.nanoTime() - age * 1_000_000) / pcm.sampleRate
    }

    private fun positionFrame(value: Snapshot, nanos: Long): Double {
        if (value.state != State.PLAYING || value.clockKind == ClockKind.WAITING || value.clockKind == ClockKind.FROZEN)
            return (value.baseFrame + value.clockTrackFrame).toDouble()
        // Head fallback stays coarse. Timestamp projection is capped at 100ms since observation and queued frames.
        val advance = if (value.clockKind == ClockKind.AUDIO_TIMESTAMP)
            (min(nanos, value.sampledNanos + 100_000_000L) - value.clockNanos) * pcm.sampleRate / 1_000_000_000.0 else 0.0
        return (value.baseFrame + (value.clockTrackFrame + advance).coerceIn(0.0, value.writtenFrames.toDouble()))
            .coerceIn(0.0, pcm.frameCount.toDouble())
    }

    private fun resetSegment(frame: Long, requestId: Long, ready: State) {
        worker.removeCallbacks(pump)
        disposeTrack()
        epoch++
        epochStarted = SystemClock.uptimeMillis()
        baseFrame = frame; cursorFrame = frame; written = 0; head = 0; lastHead32 = 0; headWrap = 0
        block = null; firstWriteFrame = null; firstWritePrefix = ""
        pendingAck = requestId; readyState = ready; positioned = null
        startedNanos = 0; clockKind = ClockKind.FROZEN; clockFrame = 0; clockNanos = System.nanoTime()
        clockObservedNanos = clockNanos
        timestampFrame = null; timestampNanos = null; previousTimestampFrame = -1; timestampAdvances = 0
        lastTimestampPoll = 0; nativeBufferFrames = 0
        changeState(if (ready == State.READY) State.PREPARING else State.SEEKING)
        if (frame == pcm.frameCount) { finishPositioning(); return }
        val channelMask = if (pcm.channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minimum = AudioTrack.getMinBufferSize(pcm.sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "AudioTrack format has no valid minimum buffer" }
        val bytes = maxOf(minimum * 2, pcm.sampleRate / 10 * pcm.bytesPerFrame)
        check(bytes <= 2 * pcm.sampleRate * pcm.bytesPerFrame) { "Native buffer exceeds two-second limit" }
        track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(pcm.sampleRate).setChannelMask(channelMask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(bytes).build().also {
                check(it.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack initialization failed" }
                nativeBufferFrames = it.bufferSizeInFrames
            }
        requestRead()
    }

    private fun requestRead() {
        if (readBusy || block != null || cursorFrame >= pcm.frameCount || state == State.ERROR || released.get()) return
        readBusy = true
        val request = ++readNumber; val generation = epoch; val sourceFrame = cursorFrame
        val timeout = Runnable { if (readBusy && readNumber == request) fail("PCM disk read exceeded3s") }
        worker.postDelayed(timeout, 3_000)
        disk.execute {
            val result = runCatching {
                val input = reader ?: pcm.openReader().also { reader = it }
                input.seekToFrame(sourceFrame)
                val bytes = ByteArray(READ_FRAMES * pcm.bytesPerFrame)
                val count = input.readFrames(bytes, READ_FRAMES)
                check(count > 0 && sourceFrame + count <= pcm.frameCount) { "Unexpected PCM EOF" }
                ByteBuffer.wrap(bytes, 0, count * pcm.bytesPerFrame)
            }
            worker.post {
                worker.removeCallbacks(timeout)
                readBusy = false
                safely {
                    if (generation == epoch) {
                        block = result.getOrThrow(); blockFirstFrame = sourceFrame
                        cursorFrame += requireNotNull(block).remaining() / pcm.bytesPerFrame
                        if (state == State.PREPARING || state == State.SEEKING) finishPositioning()
                        else schedulePump()
                    } else requestRead() // Old read is discarded; no old bytes enter the new AudioTrack.
                }
            }
        }
    }

    private fun finishPositioning() {
        changeState(readyState)
        val ack = Positioned(pendingAck, epoch, baseFrame)
        positioned = ack
        dispatch { onPositioned(ack) }
        if (playRequested) schedulePump()
    }

    private fun pumpInternal() {
        if (!playRequested || (state != State.READY && state != State.PAUSED && state != State.PLAYING)) return
        if (baseFrame == pcm.frameCount) { complete(); return }
        val native = requireNotNull(track)
        // A bounded burst; zero/short writes retain the exact unread suffix for the next iteration.
        repeat(4) {
            val data = block ?: return@repeat
            val offset = data.position()
            val requested = min(data.remaining(), maxOf(1, pcm.sampleRate / 200) * pcm.bytesPerFrame)
            val accepted = native.write(data, requested, AudioTrack.WRITE_NON_BLOCKING)
            check(accepted >= 0 && accepted <= requested && accepted % pcm.bytesPerFrame == 0) {
                "AudioTrack write failed/partial frame: $accepted"
            }
            check(data.position() == offset + accepted) { "AudioTrack buffer cursor mismatch" }
            if (accepted > 0) {
                if (firstWriteFrame == null) {
                    firstWriteFrame = blockFirstFrame + offset / pcm.bytesPerFrame
                    firstWritePrefix = hex(data.array(), offset, min(accepted, 32))
                }
                written += accepted / pcm.bytesPerFrame
                if (!data.hasRemaining()) { block = null; requestRead() }
            }
        }
        if (state != State.PLAYING && written > 0) {
            native.play()
            epochStarted = SystemClock.uptimeMillis()
            startedNanos = System.nanoTime(); lastProgressNanos = startedNanos
            clockKind = ClockKind.WAITING
            changeState(State.PLAYING)
        }
        if (state == State.PLAYING) {
            sampleClock()
            if (cursorFrame == pcm.frameCount && block == null && !readBusy && head >= pcm.frameCount - baseFrame) {
                complete(); return
            }
            check(System.nanoTime() - lastProgressNanos < 5_000_000_000L) { "Native playback made no head progress for5s" }
        }
        publish()
        schedulePump()
    }

    private fun readHead() {
        val value = requireNotNull(track).playbackHeadPosition.toLong() and 0xffffffffL
        if (value < lastHead32) {
            check(lastHead32 - value > 0x80000000L) { "Playback head regressed inside one native epoch" }
            headWrap += 0x100000000L
        }
        lastHead32 = value
        val observed = headWrap + value
        check(observed <= written) { "Native playback head exceeds submitted frames" }
        if (observed > head) lastProgressNanos = System.nanoTime()
        head = observed
    }

    private fun sampleClock() {
        val now = System.nanoTime()
        readHead()
        // Warmup polls at20ms; afterwards100ms for this short diagnostic, not a production polling policy.
        val interval = if (clockKind == ClockKind.WAITING) 20_000_000L else 100_000_000L
        if (now - lastTimestampPoll >= interval) {
            lastTimestampPoll = now
            val stamp = AudioTimestamp()
            if (requireNotNull(track).getTimestamp(stamp) && stamp.framePosition in 0..written &&
                stamp.framePosition >= previousTimestampFrame && stamp.nanoTime >= (timestampNanos ?: startedNanos) &&
                stamp.nanoTime >= startedNanos && stamp.nanoTime <= now && now - stamp.nanoTime <= 1_000_000_000L) {
                timestampFrame = stamp.framePosition; timestampNanos = stamp.nanoTime
                if (stamp.framePosition > previousTimestampFrame) timestampAdvances++
                previousTimestampFrame = stamp.framePosition
                if (clockKind == ClockKind.WAITING && timestampAdvances >= 2) clockKind = ClockKind.AUDIO_TIMESTAMP
                if (clockKind == ClockKind.AUDIO_TIMESTAMP) {
                    clockFrame = stamp.framePosition; clockNanos = stamp.nanoTime; clockObservedNanos = now
                }
            }
        }
        // Choose one authority per epoch; do not jump from head to delayed hardware timestamps mid-segment.
        if (clockKind == ClockKind.WAITING && now - startedNanos >= 500_000_000L && head > 0)
            clockKind = ClockKind.PLAYBACK_HEAD
        if (clockKind == ClockKind.PLAYBACK_HEAD) { clockFrame = head; clockNanos = now; clockObservedNanos = now }
        if (clockKind == ClockKind.AUDIO_TIMESTAMP)
            check(now - clockNanos <= 1_500_000_000L) { "Audio timestamp stopped updating" }
    }

    private fun complete() {
        // A public play may already be published while its worker command is still queued behind EOF.
        // Consume only the intent handled for this run; never erase that newer queued command.
        acceptedPlay?.let { playbackIntent.compareAndSet(it, it.copy(play = false)) }
        track?.pause()
        // Completion basis is a consumed native head, never the amount written or extrapolated clock.
        clockKind = ClockKind.FROZEN; clockFrame = pcm.frameCount - baseFrame; clockNanos = System.nanoTime()
        clockObservedNanos = clockNanos
        changeState(State.COMPLETED)
        val final = snapshot
        dispatch { onCompletion(final) }
    }

    private fun schedulePump() {
        worker.removeCallbacks(pump)
        if (playRequested && !released.get()) worker.postDelayed(pump, 5)
    }
    private fun publish() {
        snapshot = Snapshot(state, epoch, baseFrame, epochStarted, clockKind, clockFrame, clockNanos, clockObservedNanos,
            written, head, timestampFrame, timestampNanos, track?.let(System::identityHashCode) ?: 0,
            firstWriteFrame, firstWritePrefix, nativeBufferFrames, track?.underrunCount ?: 0)
    }
    private fun changeState(value: State) { state = value; publish(); dispatch { onStateChanged(value) } }
    private fun enqueue(action: () -> Unit) { if (!released.get()) worker.post { safely(action) } }
    private fun safely(action: () -> Unit) {
        if (released.get() || state == State.ERROR || state == State.RELEASED) return
        try { action() } catch (problem: Exception) { fail(problem.message ?: problem.javaClass.simpleName) }
    }
    private fun dispatch(action: Listener.() -> Unit) {
        val generation = epoch
        main.post { if (!released.get() && snapshot.epoch == generation) listener.action() }
    }
    private fun fail(message: String) {
        newIntent(false); error = message
        worker.removeCallbacks(pump)
        runCatching { disposeTrack() }.onFailure { error = "$message; release: ${it.message}" }
        changeState(State.ERROR)
        val description = requireNotNull(error)
        dispatch { onError(description) }
    }
    private fun disposeTrack() {
        val old = track; track = null
        if (old != null) try { old.pause() } finally { old.release() }
    }
    fun release() {
        if (!released.compareAndSet(false, true)) return
        newIntent(false)
        worker.post {
            try {
                worker.removeCallbacksAndMessages(null)
                disposeTrack(); state = State.RELEASED; publish()
            } catch (problem: Throwable) {
                cleanupFailure.compareAndSet(null, problem)
            } finally {
                disk.execute {
                    try { reader?.close(); reader = null }
                    catch (problem: Throwable) { cleanupFailure.compareAndSet(null, problem) }
                }
                disk.shutdown()
                thread.quitSafely()
            }
        }
    }
    /** Test/owner background thread only. Never remove the PCM file unless this returns true. */
    fun awaitReleased(timeoutMs: Long): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(timeoutMs > 0)
        val end = SystemClock.elapsedRealtime() + timeoutMs
        thread.join(timeoutMs)
        val remaining = (end - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        return !thread.isAlive && disk.awaitTermination(remaining, TimeUnit.MILLISECONDS) && cleanupFailure.get() == null
    }
    private fun hex(bytes: ByteArray, offset: Int, count: Int): String = buildString(count * 2) {
        repeat(count) { val value = bytes[offset + it].toInt() and 255; append(HEX[value ushr 4]); append(HEX[value and 15]) }
    }
    private fun newIntent(play: Boolean): PlaybackIntent = playbackIntent.updateAndGet { PlaybackIntent(it.serial + 1, play) }
    private companion object { const val READ_FRAMES = 2048; const val HEX = "0123456789abcdef" }
}
