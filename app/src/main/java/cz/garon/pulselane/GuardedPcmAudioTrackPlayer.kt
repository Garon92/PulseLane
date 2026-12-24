package cz.garon.pulselane

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.min
import kotlin.math.ceil
import kotlin.math.max

/** Scratch transport. Owner supplies foreground/focus policy, pauses on lifecycle loss and joins release.
 * PCM frame zero is the file's append-order origin, not an asserted match to an existing chart.
 * All AudioTrack calls are serialized; disk reads never run on that thread or on the UI.
 */
internal class GuardedPcmAudioTrackPlayer(private val pcm: PcmPlaybackSource, private val listener: Listener,
    private val timestampPolicy: TimestampPolicy = TimestampPolicy.TIMESTAMP_REQUIRED,
    private val terminalTailSeconds: Double = .5) {
    private val terminalTailNanos = (terminalTailSeconds * 1_000_000_000).toLong()
    // The old constructor remains source-compatible; ownership/cache lifetime is unchanged.
    constructor(pcm: PcmAudioFile, listener: Listener,
        timestampPolicy: TimestampPolicy = TimestampPolicy.TIMESTAMP_REQUIRED) : this(pcm.asPlaybackSource(), listener, timestampPolicy)
    constructor(pcm: PlayablePcmAudioFile, listener: Listener,
        timestampPolicy: TimestampPolicy = TimestampPolicy.TIMESTAMP_REQUIRED) : this(pcm.asPlaybackSource(), listener, timestampPolicy)

    val outputLayout: OutputLayout = pcm.layout
    private val outputBytesPerFrame = outputLayout.outputBytesPerFrame
    enum class OutputNegotiationStatus { NOT_ATTEMPTED, ACCEPTED, UNAVAILABLE, FAILED }
    data class OutputNegotiation(val epoch: Long, val status: OutputNegotiationStatus,
        val sampleRate: Int, val channelCount: Int, val javaPositionMask: Int, val encoding: Int,
        val minimumBufferBytes: Int? = null, val requestedBufferBytes: Int? = null,
        val actualSampleRate: Int? = null, val actualChannelCount: Int? = null,
        val actualJavaPositionMask: Int? = null, val actualEncoding: Int? = null,
        val reason: String? = null, val exceptionType: String? = null)
    /** Configuration result for this epoch, not a promise about physical sink format or presentation. */
    @Volatile var outputNegotiation = OutputNegotiation(0, OutputNegotiationStatus.NOT_ATTEMPTED,
        pcm.sampleRate, pcm.channelCount, outputLayout.javaPositionMask, outputLayout.outputEncoding)
        private set

    enum class TimestampPolicy { TIMESTAMP_REQUIRED, AUTO, FORCE_UNAVAILABLE_FOR_TEST }
    enum class State { IDLE, PREPARING, READY, PRIMING, ARMED, PLAYING, PAUSED, SEEKING, CLOCK_UNAVAILABLE, COMPLETED, INTERRUPTED, ERROR, RELEASED }
    enum class Health { WARMUP, VERIFIED, REVALIDATING, TERMINAL, INTERRUPTED }
    enum class ClockKind { FROZEN, WAITING, AUDIO_TIMESTAMP, PLAYBACK_HEAD }
    enum class SilentAuthority { SILENT_MONOTONIC }
    enum class SilentStatus { PAUSING, PAUSED, COUNTDOWN, RUNNING, FINISHED }
    data class SilentTimeline(val epoch: Long, val serial: Long, val sourceBaseSeconds: Double, val endSourceSeconds: Double,
        val armedNanos: Long, val resumeNanos: Long, val resumeUptimeMillis: Long, val originalNativeEpoch: Long,
        val status: SilentStatus, val authority: SilentAuthority = SilentAuthority.SILENT_MONOTONIC)
    data class SilentPauseAcknowledgement(val requestId: Long, val epoch: Long, val sourceSeconds: Double, val cutoffUptimeMillis: Long)
    data class Positioned(val requestId: Long, val epoch: Long, val sourceFrame: Long)
    data class Timeline(val epoch: Long, val sourceBaseFrame: Long, val firstSourceNativeFrame: Long,
        val sampleRate: Int, val correlationFrame: Long, val correlationNanos: Long, val observedNanos: Long,
        val requestedPrerollFrames: Long, val estimatedSourceStartNanos: Long,
        val zeroFramesSubmittedAtReady: Long, val sourceFramesSubmittedAtReady: Long,
        val authority: ClockKind, val acceptedPlaySerial: Long)
    data class CompletionAnchor(val epoch: Long, val correlationFrame: Long, val correlationNanos: Long,
        val endNativeFrame: Long, val estimatedEndNanos: Long, val estimatedEndUptimeMs: Long,
        val observedHeadFrames: Long, val capturedNanos: Long, val authority: ClockKind, val acceptedPlaySerial: Long)
    enum class EventStatus { MAPPED, AFTER_SEGMENT_END, OUTSIDE_SEGMENT, INTERRUPTED, CANCELLED_BY_POSITION_CHANGE, RELEASED }
    data class EventMapping(val id: Long, val epoch: Long, val eventUptimeMs: Long, val status: EventStatus,
        val sourceSeconds: Double?, val uncertaintySeconds: Double?, val reason: String?)
    enum class CommitDecision { COMMITTED, WAITING, STALE_EVENT, INTERRUPTED }
    /** [requiresRestart] is false for a glitch of the clock or the source (task 8.10, [RECOVERABLE_REASONS]): this transport
     * still ends, but the attempt may go on with a new one; true for a real failure of input, scoring or pause handling. */
    data class Interruption(val epoch: Long, val reason: String, val requiresRestart: Boolean,
        val observedNanos: Long, val pendingIds: List<Long>, val consumedHead: Long, val underruns: Int)
    data class Snapshot(
        val state: State, val epoch: Long, val baseFrame: Long, val epochStartUptimeMs: Long,
        val clockKind: ClockKind, val clockTrackFrame: Long, val clockNanos: Long, val sampledNanos: Long,
        val writtenFrames: Long, val playbackHeadFrames: Long, val timestampFrame: Long?, val timestampNanos: Long?,
        val trackIdentity: Int, val firstWriteSourceFrame: Long?, val firstWritePrefixHex: String,
        val nativeBufferFrames: Int, val underruns: Int,
        val firstSourceNativeFrame: Long? = null, val sourceWrittenFrames: Long = 0, val zeroWrittenFrames: Long = 0,
        val timelineReadyNanos: Long? = null, val firstSourceWriteNanos: Long? = null,
        val firstSourceSubmittedNativeFrame: Long? = null,
        val rawTimestampFrame: Long? = null, val rawTimestampNanos: Long? = null,
        val rawTimestampObservedNanos: Long? = null, val timestampDecision: String = "not_polled",
        val completion: CompletionAnchor? = null,
        val requestedPrerollFrames: Long = 0, val playbackStartUptimeMillis: Long = 0,
        val zeroFramesAtTimelineReady: Long? = null, val sourceFramesAtTimelineReady: Long? = null,
        val headObservationCount: Int = 0, val uncertaintySeconds: Double? = null,
        val timestampPolicy: String = "AUTO", val acceptedPlaySerial: Long = 0, val sourceStartPlaySerial: Long = 0,
        val interruption: Interruption? = null, val lastHeadObservation: PcmHeadHistory.Observation? = null,
        val health: Health = Health.WARMUP, val healthReason: String? = null,
        val lastVerifiedTimestampNanos: Long = 0, val revalidationCount: Int = 0, val lastHeadGapNanos: Long? = null,
        val lastRevalidationReason: String? = null, val lastRevalidationGapNanos: Long? = null,
        val lastRevalidationObservation: PcmHeadHistory.Observation? = null,
        val silentPostroll: SilentTimeline? = null,
        // Whole-attempt diagnostics (task 3.3): a new segment after a pause keeps them.
        /** Fewest frames queued ahead of the play head while source frames were still being written. */
        val lowestReserveFrames: Long? = null,
        /** Longest time between two writer runs while playing. */
        val longestWriteGapNanos: Long = 0,
        val attemptRevalidations: Int = 0, val attemptUnderruns: Int = 0,
    )
    interface Listener {
        fun onStateChanged(state: State) {}
        /** Source cursor/native queue are ready. This is deliberately NOT presentation evidence. */
        fun onPositioned(value: Positioned) {}
        fun onTimelineReady(value: Timeline) {}
        /** Prototype handoff point for a separately validated head-clock mode, not unsupported-device policy. */
        fun onClockUnavailable(snapshot: Snapshot) {}
        /** MAPPED is a preview. The sole irreversible TapGame mutation belongs inside commitEvent. */
        fun onEventMapped(value: EventMapping) {}
        fun onInterrupted(value: Interruption) {}
        fun onCompletion(snapshot: Snapshot) {}
        fun onSilentTimelineReady(value: SilentTimeline) {}
        fun onSilentStarted(value: SilentTimeline) {}
        fun onSilentFinished(value: SilentTimeline) {}
        fun onSilentPauseSettled(value: SilentPauseAcknowledgement) {}
        fun onError(message: String) {}
    }

    init {
        require(pcm.sampleRate in 8_000..192_000 && pcm.channelCount in setOf(1, 2, 6) && pcm.frameCount > 0)
        require(pcm.frameCount <= pcm.sampleRate.toLong() * 600) // No 32-bit head wrap in this prototype.
    }

    private val main = Handler(Looper.getMainLooper())
    // Audio priority: the writer must not wait behind UI or decoding work (task 3.4).
    private val thread = HandlerThread("Pulse PCM AudioTrack", android.os.Process.THREAD_PRIORITY_AUDIO).apply { start() }
    private val worker = Handler(thread.looper)
    private val disk = Executors.newSingleThreadExecutor { task -> Thread(task, "Pulse PCM file") }
    private val released = AtomicBoolean()
    private val sequence = AtomicLong()
    private val latestPositionRequest = AtomicLong()
    private val cleanupFailure = AtomicReference<Throwable?>()
    private val guard = ReentrantLock()
    // Only small collection operations; never native calls or gameplay mutations under this monitor.
    private val admission = Any()
    private val headHistory = PcmHeadHistory(pcm.sampleRate)
    private data class Correlation(val frame: Long, val nanos: Long, val observed: Long)
    private val correlations = ArrayDeque<Correlation>(64)
    private data class PendingInput(val id: Long, val epoch: Long, val uptime: Long, val nanos: Long,
        val received: Long, var mapping: EventMapping? = null)
    private val inputs = LinkedHashMap<Long, PendingInput>() // guard/worker owned
    private val outstanding = LinkedHashMap<Long, PendingInput>() // admission owned, including worker ingress
    private val inputSequence = AtomicLong()
    private data class RenderMark(val epoch: Long, val nativeFrame: Double)
    private val headRenderMark = AtomicReference(RenderMark(-1, 0.0))
    private var committedWatermark = Double.NEGATIVE_INFINITY
    private var health = Health.WARMUP
    private var healthReason: String? = null
    private var lastVerifiedTimestampNanos = 0L
    private var revalidationCount = 0
    private var lastHeadGapNanos: Long? = null
    // Whole-attempt diagnostics (task 3.3). Only observed, never used for timing or scoring.
    private var lowestReserve = Long.MAX_VALUE
    private var lastPumpNanos = 0L
    private var longestWriteGap = 0L
    private var attemptRevalidations = 0
    private var retiredUnderruns = 0
    private var lastRevalidationReason: String? = null
    private var lastRevalidationGapNanos: Long? = null
    private var lastRevalidationObservation: PcmHeadHistory.Observation? = null
    private var allSourceWrittenHealthy = false
    private var completionPlaySerial: Long? = null
    private var previousUnderruns = 0
    private var lastHeadPollNanos = 0L
    @Volatile var interruption: Interruption? = null
        private set
    @Volatile var attemptInvalid = false
        private set
    private data class PlaybackIntent(val serial: Long, val play: Boolean, val prerollFrames: Long)
    private val playbackIntent = AtomicReference(PlaybackIntent(0, false, 0))
    private val playRequested: Boolean get() = playbackIntent.get().play
    private var acceptedPlay: PlaybackIntent? = null // Last play command actually handled by this worker.
    @Volatile var state = State.IDLE
        private set
    @Volatile var error: String? = null
        private set
    @Volatile var positioned: Positioned? = null
        private set
    @Volatile var playbackStartUptimeMillis: Long = 0
        private set
    @Volatile var snapshot = Snapshot(State.IDLE, 0, 0, 0, ClockKind.FROZEN, 0, 0, 0,
        0, 0, null, null, 0, null, "", 0, 0)
        private set

    // Audio worker owns everything below except the explicitly confined reader.
    private var track: AudioTrack? = null

    /** Task 8.11: the device this player's track plays through, or null when it is not playing or already released. */
    fun routedDevice(): AudioDeviceInfo? = runCatching { track?.routedDevice }.getOrNull()
    private var epoch = 0L
    private var epochStarted = 0L
    private var baseFrame = 0L
    private var cursorFrame = 0L
    private var written = 0L
    private var sourceWritten = 0L
    private var zeroWritten = 0L
    private var firstSourceNativeFrame: Long? = null
    private var firstSourceSubmittedNativeFrame: Long? = null
    private var timelineReadyNanos: Long? = null
    private var firstSourceWriteNanos: Long? = null
    private var requestedPrerollFrames = 0L
    private var segmentPlaySerial = 0L
    private var zeroFramesAtTimelineReady: Long? = null
    private var sourceFramesAtTimelineReady: Long? = null
    private val zeros = ByteBuffer.allocate(READ_FRAMES * outputBytesPerFrame)
    private var head = 0L
    private var lastHead32 = 0L
    private var headWrap = 0L
    private var block: ByteBuffer? = null
    private var blockFirstFrame = 0L
    // Blocks read after the current one, each with its first source frame; the disk stays a few blocks ahead (task 3.4).
    private val readAhead = kotlin.collections.ArrayDeque<Pair<Long, ByteBuffer>>()
    // Before the timeline is ready only this much silence stays queued, when the track can start on it (task 3.4).
    private val silentLeadFrames = pcm.sampleRate / 10L
    private var shortStart = false
    // Lowered while another app plays a short sound (task 3.4); a new segment's track keeps it.
    @Volatile private var volume = 1f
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
    private var rawTimestampFrame: Long? = null
    private var rawTimestampNanos: Long? = null
    private var rawTimestampObservedNanos: Long? = null
    private var timestampDecision = "not_polled"
    @Volatile var completionAnchor: CompletionAnchor? = null
        private set
    @Volatile var silentPostroll: SilentTimeline? = null
        private set
    @Volatile var silentPauseAcknowledgement: SilentPauseAcknowledgement? = null
        private set
    private data class SilentPauseRequest(val id: Long, val epoch: Long, val cutoffUptimeMillis: Long,
        val cutoffNanos: Long, val receivedNanos: Long, val frozenSourceSeconds: Double)
    private val pendingSilentPause = AtomicReference<SilentPauseRequest?>()
    private var silentAcceptedIntent: PlaybackIntent? = null
    @Volatile private var silentUsesNativeTail = false // Preserve the original native event map until first tail pause is drained.
    private val silentTick = Runnable { safely { tickSilentPostroll() } }
    private val silentPausePoll = Runnable { safely { settleSilentPause() } }
    private var reader: PcmOutputFrameReader? = null // Disk thread only; closed there after the last read.
    private val pump = Runnable { safely { pumpInternal() } }
    private val pendingPoll = Runnable { safely { resolveInputs() } }
    private val clockCheck = Runnable { safely {
        if (state == State.ARMED || state == State.PLAYING) { sampleClock(force = true); publish(); resolveInputs() }
    } }

    /** Current input epoch may be silent; native completion evidence retains its original epoch. */
    val activeInputEpoch: Long get() = snapshot.epoch
    val originalCompletionEvidence: CompletionAnchor? get() = completionAnchor

    /** Close admission immediately at a real UI cutoff. ACK requires drained ids plus the100ms grace. */
    fun pauseSilentPostroll(cutoffUptimeMillis: Long = SystemClock.uptimeMillis()): Long {
        if (released.get() || attemptInvalid || state != State.COMPLETED) return 0
        val nativeEnd = completionAnchor ?: return 0
        val nowUptime = SystemClock.uptimeMillis()
        require(cutoffUptimeMillis in (nowUptime - 500)..(nowUptime + 1))
        newIntent(false)
        pendingSilentPause.get()?.let { return it.id }
        val current = silentPostroll
        val cutoffNanos = eventNanos(cutoffUptimeMillis)
        val frozen = if (current == null) (pcm.durationSeconds + (cutoffNanos - nativeEnd.estimatedEndNanos) / 1_000_000_000.0)
            .coerceIn(pcm.durationSeconds, pcm.durationSeconds + terminalTailSeconds) else silentSourceAt(current, cutoffNanos)
        val request = SilentPauseRequest(sequence.incrementAndGet(), activeInputEpoch, cutoffUptimeMillis,
            cutoffNanos, System.nanoTime(), frozen)
        while (true) {
            if (released.get() || attemptInvalid) return 0
            pendingSilentPause.get()?.let { return it.id }
            if (pendingSilentPause.compareAndSet(null, request)) break
        }
        silentPauseAcknowledgement = null
        enqueue {
            if (pendingSilentPause.get() !== request) return@enqueue
            check(state == State.COMPLETED && completionAnchor === nativeEnd)
            // A queued arm may have completed concurrently with UI admission. Rebind the SAME
            // original cutoff uptime to the actually established epoch; never move the input time.
            val actualNanos = eventNanos(request.cutoffUptimeMillis)
            val actualTimeline = silentPostroll
            val actualFrozen = if (actualTimeline == null) (pcm.durationSeconds +
                (actualNanos - nativeEnd.estimatedEndNanos) / 1_000_000_000.0).coerceIn(pcm.durationSeconds, pcm.durationSeconds + terminalTailSeconds)
                else silentSourceAt(actualTimeline, actualNanos)
            val admitted = request.copy(epoch = epoch, cutoffNanos = actualNanos, frozenSourceSeconds = actualFrozen)
            check(pendingSilentPause.compareAndSet(request, admitted))
            worker.removeCallbacks(silentTick)
            silentUsesNativeTail = silentPostroll == null
            val previous = silentPostroll ?: SilentTimeline(epoch, nativeEnd.acceptedPlaySerial,
                pcm.durationSeconds, pcm.durationSeconds + terminalTailSeconds, nativeEnd.estimatedEndNanos,
                nativeEnd.estimatedEndNanos, nativeEnd.estimatedEndUptimeMs, nativeEnd.epoch, SilentStatus.RUNNING)
            silentPostroll = previous.copy(status = SilentStatus.PAUSING)
            publish(); settleSilentPause()
        }
        return request.id
    }

    /** Requires a real current pause ACK; premature resume returns0 and creates no intent. */
    fun armSilentPostroll(pauseRequestId: Long, endSourceSeconds: Double, prerollMillis: Int = 3000): Long {
        require(prerollMillis in 0..3000 && endSourceSeconds.isFinite())
        val ack = silentPauseAcknowledgement ?: return 0
        if (released.get() || attemptInvalid || pendingSilentPause.get() != null || ack.requestId != pauseRequestId ||
            ack.epoch != activeInputEpoch || silentPostroll?.status != SilentStatus.PAUSED) return 0
        require(endSourceSeconds in ack.sourceSeconds..min(pcm.durationSeconds + terminalTailSeconds, requireNotNull(silentPostroll).endSourceSeconds))
        val intent = newIntent(true, pcm.sampleRate.toLong() * prerollMillis / 1000)
        enqueue {
            if (playbackIntent.get() !== intent || silentPauseAcknowledgement !== ack || pendingSilentPause.get() != null) return@enqueue
            check(state == State.COMPLETED && !attemptInvalid && synchronized(admission) { outstanding.isEmpty() })
            check(ack.sourceSeconds >= pcm.durationSeconds && ack.sourceSeconds >= committedWatermark - 1e-9)
            val nativeEnd = requireNotNull(completionAnchor)
            worker.removeCallbacks(silentTick); worker.removeCallbacks(silentPausePoll)
            epoch++
            epochStarted = SystemClock.uptimeMillis()
            val now = System.nanoTime()
            val nowUptime = SystemClock.uptimeMillis()
            val origin = now + prerollMillis * 1_000_000L
            val value = SilentTimeline(epoch, intent.serial, ack.sourceSeconds, endSourceSeconds,
                now, origin, nowUptime + prerollMillis,
                nativeEnd.epoch, SilentStatus.COUNTDOWN)
            silentAcceptedIntent = intent; silentUsesNativeTail = false
            silentPostroll = value; silentPauseAcknowledgement = null
            publish()
            dispatchSilent(value) { onSilentTimelineReady(value) }
            tickSilentPostroll()
        }
        return intent.serial
    }

    private fun silentSourceAt(value: SilentTimeline, nanos: Long): Double =
        if (value.status == SilentStatus.PAUSED) value.sourceBaseSeconds else
            (value.sourceBaseSeconds + (nanos - value.resumeNanos).coerceAtLeast(0L) / 1_000_000_000.0)
                .coerceAtMost(value.endSourceSeconds)

    private fun silentEndNanos(value: SilentTimeline): Long =
        value.resumeNanos + ((value.endSourceSeconds - value.sourceBaseSeconds) * 1_000_000_000.0).toLong()

    private fun settleSilentPause() {
        val request = pendingSilentPause.get() ?: return
        if (attemptInvalid || released.get()) return
        check(epoch == request.epoch)
        resolveInputs()
        if (attemptInvalid) return
        val now = System.nanoTime()
        if (synchronized(admission) { outstanding.isNotEmpty() } || now < request.cutoffNanos + DELIVERY_GRACE_NS) {
            if (now - request.receivedNanos > MAX_EVENT_AGE_NS) {
                interruptLocked("silent_pause_inputs_not_drained_within_500ms"); return
            }
            worker.removeCallbacks(silentPausePoll); worker.postDelayed(silentPausePoll, 5); return
        }
        if (request.frozenSourceSeconds < committedWatermark - 1e-9) {
            interruptLocked("silent_pause_before_committed_watermark"); return
        }
        if (released.get() || attemptInvalid) return
        val previous = requireNotNull(silentPostroll)
        silentPostroll = previous.copy(sourceBaseSeconds = request.frozenSourceSeconds, status = SilentStatus.PAUSED)
        val ack = SilentPauseAcknowledgement(request.id, epoch, request.frozenSourceSeconds, request.cutoffUptimeMillis)
        silentPauseAcknowledgement = ack; silentUsesNativeTail = false
        check(pendingSilentPause.compareAndSet(request, null))
        publish()
        main.post { if (!released.get() && !attemptInvalid && silentPauseAcknowledgement === ack) listener.onSilentPauseSettled(ack) }
    }

    private fun tickSilentPostroll() {
        val value = silentPostroll ?: return
        if (released.get() || attemptInvalid || pendingSilentPause.get() != null ||
            !playRequested || playbackIntent.get().serial != value.serial) return
        val now = System.nanoTime()
        var active = value
        if (active.status == SilentStatus.COUNTDOWN && now >= active.resumeNanos) {
            active = active.copy(status = SilentStatus.RUNNING); silentPostroll = active
            publish(); val started = active
            dispatchSilent(started) { onSilentStarted(started) }
        }
        resolveInputs()
        if (attemptInvalid) return
        if (active.status == SilentStatus.RUNNING && now >= silentEndNanos(active)) {
            val finished = active.copy(status = SilentStatus.FINISHED)
            silentPostroll = finished
            silentAcceptedIntent?.let { playbackIntent.compareAndSet(it, it.copy(play = false)) }
            publish()
            main.post { if (!released.get() && !attemptInvalid && silentPostroll === finished) listener.onSilentFinished(finished) }
            return
        }
        worker.removeCallbacks(silentTick); worker.postDelayed(silentTick, 5)
    }

    private fun dispatchSilent(value: SilentTimeline, action: Listener.() -> Unit) {
        main.post {
            if (!released.get() && !attemptInvalid && pendingSilentPause.get() == null && silentPostroll?.epoch == value.epoch &&
                playbackIntent.get().serial == value.serial && (playRequested || silentPostroll?.status == SilentStatus.FINISHED)) listener.action()
        }
    }

    fun prepare() = enqueue { if (state == State.IDLE) resetSegment(0, 0, State.READY) }
    fun play(): Long = requestPlay(0)
    fun arm(prerollMillis: Int = 3_000): Long {
        require(prerollMillis in 0..3_000)
        return requestPlay(pcm.sampleRate.toLong() * prerollMillis / 1000)
    }
    private fun requestPlay(prerollFrames: Long): Long {
        if (released.get() || attemptInvalid || silentPostroll != null) return 0
        val intent = newIntent(true, prerollFrames)
        enqueue {
            if (playbackIntent.get() !== intent) return@enqueue
            acceptedPlay = intent
            if (firstSourceNativeFrame == null || state == State.COMPLETED) requestedPrerollFrames = intent.prerollFrames
            when (state) {
                State.IDLE -> resetSegment(0, 0, State.READY)
                State.COMPLETED -> resetSegment(0, 0, State.READY)
                State.READY, State.PAUSED -> schedulePump()
                else -> Unit
            }
        }
        return intent.serial
    }

    /** Exact SOURCE frame. A new AudioTrack prevents accepting a timestamp from a flushed old track. */
    fun seekToFrame(frame: Long): Long = requestPosition(frame)
    fun pauseAtFrame(frame: Long): Long = requestPosition(frame)
    private fun requestPosition(frame: Long): Long {
        require(frame in 0..pcm.frameCount)
        if (released.get() || attemptInvalid) return 0
        newIntent(false)
        val id = sequence.incrementAndGet()
        latestPositionRequest.set(id)
        enqueue { if (latestPositionRequest.get() == id) resetSegment(frame, id, State.PAUSED) }
        return id
    }

    /** A later pause cancels a pending play. Worker-observed head is used; caller UI-time freeze uses pauseAtFrame. */
    fun pause() {
        if (released.get()) return
        if (silentPostroll != null) { pauseSilentPostroll(); return }
        newIntent(false)
        enqueue {
            if (state == State.PLAYING || state == State.ARMED || state == State.PRIMING) {
                track?.pause()
                readHead()
                val sourceHead = firstSourceNativeFrame?.let { (head - it).coerceAtLeast(0) } ?: 0L
                resetSegment((baseFrame + sourceHead).coerceAtMost(pcm.frameCount), 0, State.PAUSED)
            }
        }
    }

    /** Null is explicitly unarmed; a source cursor is not a playback clock. Signed preroll is preserved. */
    fun positionSeconds(): Double? {
        val value = snapshot
        value.silentPostroll?.let { silent ->
            pendingSilentPause.get()?.let { return it.frozenSourceSeconds }
            return silentSourceAt(silent, System.nanoTime())
        }
        if (value.state == State.COMPLETED) return pcm.durationSeconds
        if (value.firstSourceNativeFrame == null || (value.state != State.PLAYING && value.state != State.ARMED)) return null
        return sourceFrameAt(value, System.nanoTime()) / pcm.sampleRate
    }
    fun prerollRemainingSeconds(): Double? {
        val value = snapshot
        value.silentPostroll?.let { return if (it.status == SilentStatus.COUNTDOWN)
            max(0.0, (it.resumeNanos - System.nanoTime()) / 1_000_000_000.0) else null }
        val boundary = value.firstSourceNativeFrame ?: return null
        if (value.state != State.PLAYING && value.state != State.ARMED) return null
        return max(0.0, (boundary - nativeFrameAt(value, System.nanoTime())) / pcm.sampleRate)
    }
    fun currentTimeline(): Timeline? {
        val value = snapshot
        if (value.silentPostroll != null) return null
        return value.firstSourceNativeFrame?.let {
            Timeline(value.epoch, value.baseFrame, it, pcm.sampleRate, value.clockTrackFrame, value.clockNanos, value.sampledNanos,
                value.requestedPrerollFrames, value.clockNanos + (it - value.clockTrackFrame) * 1_000_000_000L / pcm.sampleRate,
                requireNotNull(value.zeroFramesAtTimelineReady), requireNotNull(value.sourceFramesAtTimelineReady),
                value.clockKind, value.sourceStartPlaySerial)
        }
    }

    /** Non-scoring preview; null when guard is busy/unmapped. Health failure can interrupt the attempt. */
    fun positionAtEventTime(eventUptimeMs: Long, expectedEpoch: Long): Double? {
        val nanos = eventNanos(eventUptimeMs)
        return guardedOr<Double?>(null) { if (expectedEpoch == epoch && healthyLocked(System.nanoTime())) estimateLocked(nanos)?.first else null }
    }

    /** Nonblocking bounded ingress. Metadata is captured now, before a potentially busy native worker. */
    fun requestEvent(eventUptimeMs: Long, expectedEpoch: Long): Long {
        val id = inputSequence.incrementAndGet()
        val now = System.nanoTime()
        val input = PendingInput(id, expectedEpoch, eventUptimeMs, eventNanos(eventUptimeMs), now)
        synchronized(admission) {
            if (released.get() || attemptInvalid) {
                emitMapping(EventMapping(id, expectedEpoch, eventUptimeMs,
                    if (released.get()) EventStatus.RELEASED else EventStatus.INTERRUPTED, null, null, "closed_input"))
            } else if (outstanding.size >= 64) {
                // Fence immediately even if the native worker currently owns guard.
                attemptInvalid = true; newIntent(false)
                emitMapping(EventMapping(id, expectedEpoch, eventUptimeMs, EventStatus.INTERRUPTED, null, null, "pending_event_capacity_64"))
                worker.post { safely { interruptLocked("pending_event_capacity_64") } }
            } else {
                outstanding[id] = input
                worker.post {
                    safely {
                        if (synchronized(admission) { outstanding[id] !== input }) return@safely
                        val terminal = completionAnchor
                        val silent = silentPostroll
                        val pause = pendingSilentPause.get()
                        val logicalSilent = silent != null && !silentUsesNativeTail
                        val outsideBeforeEndCheck = input.epoch != epoch || input.received - input.nanos !in -2_000_000L..MAX_EVENT_AGE_NS ||
                            (pause != null && input.uptime > pause.cutoffUptimeMillis) ||
                            (silent?.status == SilentStatus.PAUSED) || if (logicalSilent) {
                                input.nanos < requireNotNull(silent).resumeNanos
                            } else {
                                firstSourceNativeFrame == null || (state != State.ARMED && state != State.PLAYING && state != State.COMPLETED) ||
                                    input.nanos < (timelineReadyNanos ?: Long.MAX_VALUE)
                            }
                        val afterEnd = if (logicalSilent) input.nanos > silentEndNanos(requireNotNull(silent))
                            else terminal != null && input.nanos > terminal.estimatedEndNanos + terminalTailNanos
                        // Only a proven healthy terminal timeline may harmlessly close a NEW tap.
                        // Retained pre-end events still take mapping/late-watermark gates below.
                        val closedTerminal = !released.get() && !attemptInvalid && !outsideBeforeEndCheck && afterEnd &&
                            state == State.COMPLETED && terminal != null && health == Health.TERMINAL && pause == null &&
                            (if (logicalSilent) silent?.status == SilentStatus.RUNNING || silent?.status == SilentStatus.FINISHED
                                else terminal.epoch == input.epoch)
                        if (attemptInvalid || outsideBeforeEndCheck || afterEnd) {
                            synchronized(admission) { outstanding.remove(id) } // Never clear earlier admitted ids.
                            emitMapping(EventMapping(id, input.epoch, input.uptime,
                                when { attemptInvalid -> EventStatus.INTERRUPTED; closedTerminal -> EventStatus.AFTER_SEGMENT_END
                                    else -> EventStatus.OUTSIDE_SEGMENT },
                                null, null, if (closedTerminal) "event_after_proven_segment_end" else "event_outside_active_timeline"))
                        } else {
                            inputs[id] = input
                            resolveInputs()
                        }
                    }
                }
            }
        }
        return id
    }

    /** Exactly one irreversible hit mutation. No100ms hit delay; mapped values alone are not permission. */
    fun commitEvent(mapping: EventMapping, mutation: () -> Unit): CommitDecision = guardedOr(CommitDecision.WAITING) {
        val healthResult = healthDecisionLocked(System.nanoTime())
        if (healthResult != CommitDecision.COMMITTED) return@guardedOr healthResult
        val input = inputs[mapping.id]
        if (input == null || input.mapping != mapping || mapping.status != EventStatus.MAPPED || input.epoch != epoch)
            return@guardedOr CommitDecision.STALE_EVENT
        if (requireNotNull(mapping.sourceSeconds) < committedWatermark - 1e-9) {
            interruptLocked("event_older_than_committed_watermark")
            return@guardedOr CommitDecision.INTERRUPTED
        }
        // Preserve chronological order among already received events, including a pending head bracket.
        if (synchronized(admission) { outstanding.values.any { it.nanos < input.nanos || (it.nanos == input.nanos && it.id < input.id) } })
            return@guardedOr CommitDecision.WAITING
        try {
            mutation()
            inputs.remove(input.id)
            synchronized(admission) { outstanding.remove(input.id) }
            CommitDecision.COMMITTED
        } catch (problem: Throwable) {
            interruptLocked("hit_mutation_failed")
            throw problem
        }
    }

    /** Only MISS/advance waits100ms; unresolved or mapped-but-uncommitted inputs fence it further. */
    fun advanceWatermark(expectedEpoch: Long, requestedSourceSeconds: Double,
        mutation: (Double) -> Unit): CommitDecision = guardedOr(CommitDecision.WAITING) {
        require(requestedSourceSeconds.isFinite())
        if (expectedEpoch != epoch) return@guardedOr CommitDecision.STALE_EVENT
        val healthResult = healthDecisionLocked(System.nanoTime())
        if (healthResult != CommitDecision.COMMITTED) return@guardedOr healthResult
        val now = System.nanoTime()
        val silent = silentPostroll
        val pause = pendingSilentPause.get()
        val observed = if (silent != null) min(now, pause?.cutoffNanos ?: now) else if (state == State.COMPLETED) now else headHistory.last?.readEndNanos
            ?: return@guardedOr CommitDecision.WAITING
        var horizon = observed - DELIVERY_GRACE_NS
        if (silent != null) horizon = min(horizon, silentEndNanos(silent))
        else completionAnchor?.let { horizon = min(horizon, it.estimatedEndNanos + terminalTailNanos) }
        synchronized(admission) { outstanding.values.minOfOrNull { it.nanos } }?.let { horizon = min(horizon, it - 1) }
        val mapped = estimateLocked(horizon)?.first ?: return@guardedOr CommitDecision.WAITING
        var safe = min(requestedSourceSeconds, mapped)
        // An admitted input's mapped source time is immutable. A newer, still valid
        // correlation can move the horizon slightly, so its event-nanos fence alone
        // must not let advance cross the already published source-time mapping.
        for (input in inputs.values) input.mapping?.sourceSeconds?.let { safe = min(safe, it - 1e-9) }
        if (safe <= committedWatermark) return@guardedOr CommitDecision.WAITING
        try {
            mutation(safe)
            committedWatermark = safe
            CommitDecision.COMMITTED
        } catch (problem: Throwable) {
            interruptLocked("advance_mutation_failed")
            throw problem
        }
    }

    /** Owner additionally requires its gameplay result to be complete. No interrupted attempt earns a record. */
    fun canPublishResult(): Boolean = guardedOr(false) {
        val terminal = completionAnchor
        !released.get() && !attemptInvalid && state == State.COMPLETED && synchronized(admission) { outstanding.isEmpty() } &&
            terminal != null && pendingSilentPause.get() == null &&
            (silentPostroll?.let { it.status == SilentStatus.FINISHED && System.nanoTime() >= silentEndNanos(it) + DELIVERY_GRACE_NS }
                ?: (System.nanoTime() >= terminal.estimatedEndNanos + DELIVERY_GRACE_NS))
    }

    private inline fun <T> guardedOr(busy: T, action: () -> T): T {
        if (!guard.tryLock()) return busy
        return try { action() } finally { guard.unlock() }
    }

    // Both Android clocks exclude deep sleep. Sample their sub-millisecond offset once so
    // DOWN, MOVE and UP with the same MotionEvent millisecond also share one native instant.
    private val nativeUptimeOffsetNanos = System.nanoTime() - SystemClock.uptimeMillis() * 1_000_000L
    private fun eventNanos(uptime: Long): Long {
        val silent = silentPostroll
        // A fixed paired timebase bridge within this epoch makes equal event/pause uptimes identical.
        // It is not an audio offset and never changes the supplied MotionEvent timestamp.
        if (silent != null && !silentUsesNativeTail)
            return silent.resumeNanos + (uptime - silent.resumeUptimeMillis) * 1_000_000L
        return nativeUptimeOffsetNanos + uptime * 1_000_000L
    }

    private fun healthDecisionLocked(now: Long): CommitDecision {
        if (released.get() || attemptInvalid) return CommitDecision.INTERRUPTED
        pendingSilentPause.get()?.let { if (it.epoch != epoch) return CommitDecision.WAITING }
        silentPostroll?.let {
            return if (completionAnchor != null && it.status != SilentStatus.PAUSED &&
                (it.status != SilentStatus.COUNTDOWN || now >= it.resumeNanos)) CommitDecision.COMMITTED else CommitDecision.WAITING
        }
        if (state == State.COMPLETED) return if (completionAnchor != null) CommitDecision.COMMITTED else CommitDecision.WAITING
        if (state != State.ARMED && state != State.PLAYING) return CommitDecision.WAITING
        val last = headHistory.last
        if (clockKind == ClockKind.AUDIO_TIMESTAMP) {
            if (lastVerifiedTimestampNanos == 0L) {
                interruptLocked("timestamp_without_verified_anchor")
                return CommitDecision.INTERRUPTED
            }
            // A delayed observation is not proof that the native queue stopped. Keep
            // mutations closed while the worker obtains current native evidence.
            if (now - lastVerifiedTimestampNanos > TIMESTAMP_HEALTH_NS)
                markRevalidatingLocked("timestamp_needs_advancing_anchor")
            if (last == null || now - last.readEndNanos > HEALTH_FRESH_NS)
                markRevalidatingLocked("timestamp_health_needs_current_native_observation")
            if (health == Health.REVALIDATING) {
                if (now - lastVerifiedTimestampNanos > TIMESTAMP_HEALTH_NS + TIMESTAMP_REVALIDATION_NS) {
                    interruptLocked("timestamp_revalidation_timeout")
                    return CommitDecision.INTERRUPTED
                }
                worker.removeCallbacks(clockCheck); worker.postDelayed(clockCheck, 5)
                return CommitDecision.WAITING
            }
            return CommitDecision.COMMITTED
        }
        val reason = when {
            last == null || now - last.readEndNanos > HEALTH_FRESH_NS -> "head_health_older_than_50ms"
            now - lastProgressNanos > HEALTH_FRESH_NS && head < written -> "head_no_progress_over_50ms"
            headHistory.uncertaintySeconds() > .025 -> "head_empirical_uncertainty_over_25ms"
            else -> null
        }
        if (reason != null) { interruptLocked(reason); return CommitDecision.INTERRUPTED }
        return if (clockKind == ClockKind.PLAYBACK_HEAD) CommitDecision.COMMITTED else CommitDecision.WAITING
    }

    private fun healthyLocked(now: Long): Boolean = healthDecisionLocked(now) == CommitDecision.COMMITTED

    private fun markRevalidatingLocked(reason: String) {
        if (health != Health.REVALIDATING) { revalidationCount++; attemptRevalidations++ }
        health = Health.REVALIDATING; healthReason = reason; lastRevalidationReason = reason
        // No native calls on UI. Native worker publishes the full observation after its next real poll.
        snapshot = snapshot.copy(health = health, healthReason = reason, revalidationCount = revalidationCount)
    }

    /** Retain historical correlations: terminal delivery must not replace a pre-EOF event's clock. */
    private fun estimateLocked(nanos: Long): Pair<Double, Double>? {
        silentPostroll?.takeIf { !silentUsesNativeTail }?.let {
            if (it.status == SilentStatus.PAUSED || nanos < it.resumeNanos || nanos > silentEndNanos(it)) return null
            pendingSilentPause.get()?.let { pause -> if (nanos > pause.cutoffNanos) return null }
            return Pair(silentSourceAt(it, nanos), .001) // Monotonic silent time; no native presentation claim.
        }
        val boundary = firstSourceNativeFrame ?: return null
        if (nanos < (timelineReadyNanos ?: return null)) return null
        val terminal = completionAnchor
        if (terminal != null && nanos > terminal.estimatedEndNanos) {
            if (nanos > terminal.estimatedEndNanos + terminalTailNanos) return null
            return Pair(pcm.durationSeconds + (nanos - terminal.estimatedEndNanos) / 1_000_000_000.0,
                if (clockKind == ClockKind.PLAYBACK_HEAD) headHistory.uncertaintySeconds() else .001)
        }
        if (clockKind == ClockKind.PLAYBACK_HEAD) {
            val value = headHistory.estimate(nanos) ?: return null
            if (value.uncertaintySeconds > .025) return null
            return Pair((baseFrame + value.frame - boundary) / pcm.sampleRate, value.uncertaintySeconds)
        }
        if (clockKind != ClockKind.AUDIO_TIMESTAMP) return null
        val value = correlations.minByOrNull { kotlin.math.abs(it.observed - nanos) } ?: return null
        if (kotlin.math.abs(value.observed - nanos) > 200_000_000L) return null
        val nativeFrame = value.frame + (nanos - value.nanos) * pcm.sampleRate / 1_000_000_000.0
        // Uptime conversion contributes <1ms. This is NOT a physical output-latency bound.
        return Pair((baseFrame + nativeFrame - boundary) / pcm.sampleRate, .001)
    }

    private fun resolveInputs() {
        if (inputs.isEmpty() || released.get()) return
        val now = System.nanoTime()
        if (!healthyLocked(now)) return
        for (input in inputs.values.sortedWith(compareBy<PendingInput> { it.nanos }.thenBy { it.id })) {
            if (input.mapping != null) continue
            val estimate = estimateLocked(input.nanos)
            if (estimate == null) {
                if (now - input.received >= BRACKET_WAIT_NS) {
                    interruptLocked("event_clock_bracket_missing_after_50ms")
                    return
                }
                continue
            }
            val value = EventMapping(input.id, input.epoch, input.uptime, EventStatus.MAPPED, estimate.first, estimate.second, null)
            input.mapping = value
            emitMapping(value)
        }
        worker.removeCallbacks(pendingPoll)
        if (inputs.values.any { it.mapping == null }) worker.postDelayed(pendingPoll, 5)
    }

    /** Outcome callbacks deliberately survive an epoch change/release; caller routes by id and epoch. */
    private fun emitMapping(value: EventMapping) { main.post { listener.onEventMapped(value) } }
    private fun cancelInputsLocked(status: EventStatus, reason: String) {
        synchronized(admission) {
            outstanding.values.forEach { emitMapping(EventMapping(it.id, it.epoch, it.uptime, status, null, null, reason)) }
            outstanding.clear()
        }
        inputs.clear()
    }

    /**
     * Instrumented tests only (task 8.10): end this transport as if [reason] had happened on the native worker; [ahead] puts
     * it before the worker's queued jobs, as a glitch the worker meets before it answers a waiting request.
     */
    internal fun interruptForTest(reason: String, ahead: Boolean = false) {
        val job = Runnable { safely { interruptLocked(reason) } }
        if (ahead) worker.postAtFrontOfQueue(job) else worker.post(job)
    }

    private fun interruptLocked(reason: String) {
        if (interruption != null || released.get()) return
        health = Health.INTERRUPTED; healthReason = reason
        val value = Interruption(epoch, reason, reason !in RECOVERABLE_REASONS, System.nanoTime(), synchronized(admission) { outstanding.keys.toList() }, head, previousUnderruns)
        interruption = value
        // Task 8.10: the record goes first, so whoever sees attemptInvalid can already tell a recoverable glitch.
        snapshot = snapshot.copy(state = State.INTERRUPTED, interruption = value, health = health, healthReason = reason)
        attemptInvalid = true
        newIntent(false)
        state = State.INTERRUPTED
        cancelInputsLocked(EventStatus.INTERRUPTED, reason)
        // May be called by UI while worker is stalled. Fence commits immediately; native stop/diagnostics follow.
        worker.post {
            safely {
                worker.removeCallbacks(pump); worker.removeCallbacks(pendingPoll)
                val native = track
                if (native != null && silentPostroll == null) {
                    readHead()
                    previousUnderruns = native.underrunCount
                    native.pause()
                }
                interruption = value.copy(consumedHead = head, underruns = previousUnderruns)
                publish()
                val final = requireNotNull(interruption)
                dispatch { onStateChanged(State.INTERRUPTED); onInterrupted(final) }
            }
        }
    }

    private fun observeHead(force: Boolean) {
        val now = System.nanoTime()
        if (!force && now - lastHeadPollNanos < 10_000_000L) return
        val native = requireNotNull(track)
        val begin = System.nanoTime()
        val before = native.underrunCount
        readHead()
        val after = native.underrunCount
        val end = System.nanoTime()
        lastHeadPollNanos = end
        val value = PcmHeadHistory.Observation(epoch, head, begin, end, SystemClock.uptimeMillis(), written, before, after)
        val expectedEnd = firstSourceNativeFrame?.plus(pcm.frameCount - baseFrame)
        val drainedEof = allSourceWrittenHealthy && expectedEnd != null && sourceWritten == pcm.frameCount - baseFrame &&
            written == expectedEnd && head >= expectedEnd
        val underflow = before > previousUnderruns || after > before
        previousUnderruns = after
        lastHeadGapNanos = headHistory.last?.let { begin - it.readEndNanos }
        val historyProblem = headHistory.append(value)
        if (!underflow && historyProblem == null && expectedEnd != null &&
            sourceWritten == pcm.frameCount - baseFrame && written == expectedEnd) allSourceWrittenHealthy = true
        if (state == State.PRIMING) {
            // Still only real zeros. Restart observation warmup; never manufacture head progression.
            if (underflow || historyProblem != null) {
                headHistory.clear()
                headHistory.append(value)
                correlations.clear(); clockKind = ClockKind.WAITING
                timestampFrame = null; timestampNanos = null; previousTimestampFrame = -1
                timestampAdvances = 0; lastTimestampPoll = 0; lastVerifiedTimestampNanos = 0
                health = Health.WARMUP; healthReason = historyProblem ?: "warmup_underrun"
            }
            return
        }
        when {
            underflow && !drainedEof -> interruptLocked("native_source_underrun")
            historyProblem != null && clockKind == ClockKind.AUDIO_TIMESTAMP -> {
                // A missing approximate-head sample is not a missing native presentation anchor.
                // Do not interpolate across this span; revalidate TS/counter before any scoring.
                headHistory.clear(); headHistory.append(value)
                lastRevalidationGapNanos = lastHeadGapNanos; lastRevalidationObservation = value
                markRevalidatingLocked(historyProblem)
            }
            historyProblem != null -> interruptLocked(historyProblem)
            clockKind == ClockKind.PLAYBACK_HEAD && end - lastProgressNanos > HEALTH_FRESH_NS && head < written ->
                interruptLocked("head_no_progress_over_50ms")
            clockKind == ClockKind.PLAYBACK_HEAD && headHistory.uncertaintySeconds() > .025 ->
                interruptLocked("head_empirical_uncertainty_over_25ms")
        }
    }

    private fun nativeFrameAt(value: Snapshot, nanos: Long): Double {
        if (value.clockKind == ClockKind.PLAYBACK_HEAD && value.completion == null) {
            val last = value.lastHeadObservation ?: return value.clockTrackFrame.toDouble()
            val midpoint = last.readBeginNanos + (last.readEndNanos - last.readBeginNanos) / 2
            val predicted = max(0L, nanos - midpoint) * pcm.sampleRate / 1_000_000_000.0
            val candidate = min(value.writtenFrames.toDouble(), last.frame + min(predicted, (value.uncertaintySeconds ?: 0.0) * pcm.sampleRate))
            // Display-only monotonic hold removes a sawtooth when repeated quantized reads have the same head.
            val mark = headRenderMark.updateAndGet { previous ->
                if (previous.epoch > value.epoch) previous else RenderMark(value.epoch,
                    if (previous.epoch == value.epoch) max(previous.nativeFrame, candidate) else candidate)
            }
            return if (mark.epoch == value.epoch) min(value.writtenFrames.toDouble(), mark.nativeFrame) else candidate
        }
        val terminal = value.completion
        if (terminal != null) {
            val bounded = min(nanos, terminal.estimatedEndNanos + terminalTailNanos)
            return (terminal.correlationFrame + (bounded - terminal.correlationNanos) * pcm.sampleRate / 1_000_000_000.0)
                .coerceIn(0.0, terminal.endNativeFrame + terminalTailNanos * pcm.sampleRate / 1_000_000_000.0)
        }
        val bounded = min(nanos, value.sampledNanos + 100_000_000L)
        // A committed future timestamp may place now before native frame0. Preserve that signed
        // correlation during preroll rather than inventing a later clock by clamping it to zero.
        return min(value.writtenFrames.toDouble(), value.clockTrackFrame +
            (bounded - value.clockNanos) * pcm.sampleRate / 1_000_000_000.0)
    }
    private fun sourceFrameAt(value: Snapshot, nanos: Long): Double =
        value.baseFrame + nativeFrameAt(value, nanos) - requireNotNull(value.firstSourceNativeFrame)

    private fun resetSegment(frame: Long, requestId: Long, ready: State) {
        if (attemptInvalid) return
        worker.removeCallbacks(pump)
        worker.removeCallbacks(pendingPoll); worker.removeCallbacks(clockCheck)
        worker.removeCallbacks(silentTick); worker.removeCallbacks(silentPausePoll)
        silentPostroll = null; silentPauseAcknowledgement = null; pendingSilentPause.set(null); silentAcceptedIntent = null; silentUsesNativeTail = false
        disposeTrack()
        epoch++
        outputNegotiation = OutputNegotiation(epoch, OutputNegotiationStatus.NOT_ATTEMPTED,
            pcm.sampleRate, pcm.channelCount, outputLayout.javaPositionMask, outputLayout.outputEncoding)
        guard.withLock {
            cancelInputsLocked(EventStatus.CANCELLED_BY_POSITION_CHANGE, "source_position_changed")
            // Source time may move backwards in a NEW epoch. Old accepted inputs were
            // cancelled above; retaining their watermark would reject legitimate replay.
            committedWatermark = Double.NEGATIVE_INFINITY
            headHistory.clear(); correlations.clear()
            previousUnderruns = 0; lastHeadPollNanos = 0
            allSourceWrittenHealthy = false; completionPlaySerial = null
            health = Health.WARMUP; healthReason = null; lastVerifiedTimestampNanos = 0
            revalidationCount = 0; lastHeadGapNanos = null
            lastRevalidationReason = null; lastRevalidationGapNanos = null; lastRevalidationObservation = null
        }
        epochStarted = SystemClock.uptimeMillis()
        baseFrame = frame; cursorFrame = frame; written = 0; head = 0; lastHead32 = 0; headWrap = 0
        sourceWritten = 0; zeroWritten = 0; firstSourceNativeFrame = null; firstSourceSubmittedNativeFrame = null
        timelineReadyNanos = null; firstSourceWriteNanos = null; completionAnchor = null
        zeroFramesAtTimelineReady = null; sourceFramesAtTimelineReady = null
        playbackStartUptimeMillis = 0
        segmentPlaySerial = 0
        block = null; readAhead.clear(); firstWriteFrame = null; firstWritePrefix = ""
        pendingAck = requestId; readyState = ready; positioned = null
        startedNanos = 0; clockKind = ClockKind.FROZEN; clockFrame = 0; clockNanos = System.nanoTime()
        clockObservedNanos = clockNanos
        timestampFrame = null; timestampNanos = null; previousTimestampFrame = -1; timestampAdvances = 0
        lastTimestampPoll = 0; nativeBufferFrames = 0
        rawTimestampFrame = null; rawTimestampNanos = null; rawTimestampObservedNanos = null; timestampDecision = "not_polled"
        changeState(if (ready == State.READY) State.PREPARING else State.SEEKING)
        if (frame == pcm.frameCount) { finishPositioning(); return }
        val channelMask = outputLayout.javaPositionMask
        outputNegotiation = outputNegotiation.copy(status = OutputNegotiationStatus.FAILED, reason = "minimum_query_not_completed")
        val minimum = AudioTrack.getMinBufferSize(pcm.sampleRate, channelMask, outputLayout.outputEncoding)
        outputNegotiation = outputNegotiation.copy(minimumBufferBytes = minimum)
        if (minimum <= 0) {
            outputNegotiation = outputNegotiation.copy(status = OutputNegotiationStatus.UNAVAILABLE, reason = "minimum_query_rejected")
            error("AudioTrack output negotiation unavailable: minimum=$minimum")
        }
        outputNegotiation = outputNegotiation.copy(reason = "minimum_buffer_outside_budget")
        check(minimum <= Int.MAX_VALUE / 2) { "AudioTrack minimum buffer overflows the bounded request" }
        // About half a second of queued audio rides out short writer stalls (task 3.4); timing follows the play
        // head and timestamps, never the write position, so the larger queue adds no input latency.
        val bytes = maxOf(minimum * 2, pcm.sampleRate / 2 * outputBytesPerFrame)
        outputNegotiation = outputNegotiation.copy(requestedBufferBytes = bytes)
        check(bytes <= 2 * pcm.sampleRate * outputBytesPerFrame) { "Native buffer exceeds two-second limit" }
        outputNegotiation = outputNegotiation.copy(reason = "builder_configuration_not_completed")
        val builder = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(pcm.sampleRate).setChannelMask(channelMask)
                .setEncoding(outputLayout.outputEncoding).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(bytes)
        outputNegotiation = outputNegotiation.copy(reason = "track_build_not_completed")
        val created = try { builder.build() } catch (problem: UnsupportedOperationException) {
            // Public build contract includes unsupported parameters OR a temporarily unavailable device.
            // Never generalize this to permanent device incompatibility or silently switch backends.
            outputNegotiation = outputNegotiation.copy(status = OutputNegotiationStatus.UNAVAILABLE,
                reason = "track_build_unavailable", exceptionType = problem.javaClass.name)
            throw problem
        }
        track = created // Own it before any state/configuration getter or check can fail.
        outputNegotiation = outputNegotiation.copy(reason = "track_initialization_or_configuration_mismatch")
        check(created.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack initialization failed" }
        val actualRate = created.sampleRate; val actualChannels = created.channelCount
        val actualMask = created.channelConfiguration; val actualEncoding = created.audioFormat
        outputNegotiation = outputNegotiation.copy(actualSampleRate = actualRate, actualChannelCount = actualChannels,
            actualJavaPositionMask = actualMask, actualEncoding = actualEncoding)
        check(actualRate == pcm.sampleRate && actualChannels == pcm.channelCount &&
            actualMask == channelMask && actualEncoding == outputLayout.outputEncoding) { "AudioTrack configured output differs from source-frame contract" }
        nativeBufferFrames = created.bufferSizeInFrames
        // A streaming track starts only once its start threshold is queued, by default the whole buffer. From
        // Android 12 a 100 ms threshold lets the silent lead stay short; older versions keep filling the buffer.
        shortStart = Build.VERSION.SDK_INT >= 31 &&
            runCatching { created.setStartThresholdInFrames(silentLeadFrames.toInt()) <= silentLeadFrames }.getOrDefault(false)
        created.setVolume(volume)
        outputNegotiation = outputNegotiation.copy(status = OutputNegotiationStatus.ACCEPTED, reason = null)
        requestRead()
    }

    private fun requestRead() {
        if (readBusy || (if (block == null) 0 else 1) + readAhead.size >= READ_AHEAD_BLOCKS || cursorFrame >= pcm.frameCount ||
            state == State.ERROR || released.get()) return
        readBusy = true
        val request = ++readNumber; val generation = epoch; val sourceFrame = cursorFrame
        val timeout = Runnable { if (readBusy && readNumber == request) fail("PCM disk read exceeded3s") }
        worker.postDelayed(timeout, 3_000)
        disk.execute {
            val result = runCatching {
                val input = reader ?: PcmOutputFrameReader.open(pcm, READ_FRAMES).also { reader = it }
                input.seekToFrame(sourceFrame)
                val bytes = ByteArray(READ_FRAMES * outputBytesPerFrame)
                val count = input.readFrames(bytes, READ_FRAMES)
                check(count > 0 && sourceFrame + count <= pcm.frameCount) { "Unexpected PCM EOF" }
                ByteBuffer.wrap(bytes, 0, count * outputBytesPerFrame)
            }
            worker.post {
                worker.removeCallbacks(timeout)
                readBusy = false
                safely {
                    if (generation == epoch) {
                        val data = result.getOrThrow()
                        cursorFrame += data.remaining() / outputBytesPerFrame
                        if (block == null) { block = data; blockFirstFrame = sourceFrame } else readAhead.addLast(sourceFrame to data)
                        if (state == State.PREPARING || state == State.SEEKING) finishPositioning()
                        else schedulePump()
                        requestRead()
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
        val pumpNanos = System.nanoTime()
        if (state == State.PLAYING && lastPumpNanos != 0L) longestWriteGap = max(longestWriteGap, pumpNanos - lastPumpNanos)
        lastPumpNanos = if (state == State.PLAYING) pumpNanos else 0L
        if (!playRequested || (state != State.READY && state != State.PAUSED && state != State.PRIMING &&
                state != State.ARMED && state != State.PLAYING)) return
        if (baseFrame == pcm.frameCount) { complete(); return } // Explicit empty tail; no presentation claim.
        val native = requireNotNull(track)
        // A bounded burst; zero/short writes retain the exact unread suffix for the next iteration.
        repeat(4) {
            val boundary = firstSourceNativeFrame
            if (boundary == null || written < boundary) {
                // Before the timeline is ready only a short silent lead stays queued. A queue full of silence would
                // push the first source frame past the requested preroll, e.g. after a pause (task 3.4).
                if (boundary == null && shortStart && written - head >= silentLeadFrames) return@repeat
                val count = min(maxOf(1, pcm.sampleRate / 200).toLong(), boundary?.minus(written) ?: READ_FRAMES.toLong()).toInt()
                zeros.clear(); zeros.limit(count * outputBytesPerFrame)
                val accepted = native.write(zeros, zeros.remaining(), AudioTrack.WRITE_NON_BLOCKING)
                check(accepted >= 0 && accepted <= count * outputBytesPerFrame && accepted % outputBytesPerFrame == 0)
                written += accepted / outputBytesPerFrame; zeroWritten += accepted / outputBytesPerFrame
                return@repeat
            }
            check((clockKind == ClockKind.AUDIO_TIMESTAMP || clockKind == ClockKind.PLAYBACK_HEAD) && timelineReadyNanos != null)
            val data = block ?: return@repeat
            val offset = data.position()
            val requested = min(data.remaining(), maxOf(1, pcm.sampleRate / 200) * outputBytesPerFrame)
            val accepted = native.write(data, requested, AudioTrack.WRITE_NON_BLOCKING)
            check(accepted >= 0 && accepted <= requested && accepted % outputBytesPerFrame == 0) {
                "AudioTrack write failed/partial frame: $accepted"
            }
            check(data.position() == offset + accepted) { "AudioTrack buffer cursor mismatch" }
            if (accepted > 0) {
                if (firstWriteFrame == null) {
                    check(written == boundary) { "First source frame does not follow the exact zero prefix" }
                    firstWriteFrame = blockFirstFrame + offset / outputBytesPerFrame
                    firstSourceSubmittedNativeFrame = written; firstSourceWriteNanos = System.nanoTime()
                    // Prefix evidence is submitted sink bytes; S16 remains byte-identical to the legacy file.
                    firstWritePrefix = hex(data.array(), offset, min(accepted, 32))
                }
                written += accepted / outputBytesPerFrame
                sourceWritten += accepted / outputBytesPerFrame
                if (!data.hasRemaining()) {
                    val next = readAhead.removeFirstOrNull()
                    block = next?.second; if (next != null) blockFirstFrame = next.first
                    requestRead()
                }
            }
        }
        if (state != State.PLAYING && state != State.ARMED && state != State.PRIMING && written > 0) {
            native.play()
            epochStarted = SystemClock.uptimeMillis()
            startedNanos = System.nanoTime(); lastProgressNanos = startedNanos
            clockKind = ClockKind.WAITING
            changeState(State.PRIMING)
        }
        if (state == State.PRIMING || state == State.ARMED || state == State.PLAYING) {
            sampleClock()
            if (state == State.INTERRUPTED) return
            resolveInputs()
            if (state == State.INTERRUPTED) return
            val boundary = firstSourceNativeFrame
            if (state == State.ARMED && boundary != null && sourceWritten > 0) {
                val now = System.nanoTime()
                if (clockFrame + (now - clockNanos) * pcm.sampleRate / 1_000_000_000.0 >= boundary) {
                    val sourceNanos = clockNanos + (boundary - clockFrame) * 1_000_000_000L / pcm.sampleRate
                    playbackStartUptimeMillis = SystemClock.uptimeMillis() + (sourceNanos - now) / 1_000_000L
                    changeState(State.PLAYING)
                }
            }
            if (state == State.PRIMING && System.nanoTime() - startedNanos >= 3_000_000_000L) {
                check(sourceWritten == 0L)
                acceptedPlay?.let { playbackIntent.compareAndSet(it, it.copy(play = false)) }
                native.pause(); changeState(State.CLOCK_UNAVAILABLE)
                val unavailable = snapshot; dispatch { onClockUnavailable(unavailable) }; return
            }
            val endNativeFrame = firstSourceNativeFrame?.plus(pcm.frameCount - baseFrame)
            if (state == State.PLAYING && endNativeFrame != null && cursorFrame == pcm.frameCount && block == null && readAhead.isEmpty() &&
                !readBusy && sourceWritten == pcm.frameCount - baseFrame && head >= endNativeFrame) {
                if (finishPresentationTail(endNativeFrame)) return
            } else {
                check(System.nanoTime() - lastProgressNanos < 5_000_000_000L) { "Native playback made no head progress for5s" }
            }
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
        // The end of the song drains the queue on purpose; only a reserve with source still to write matters.
        if (state == State.PLAYING && sourceWritten < pcm.frameCount - baseFrame) lowestReserve = min(lowestReserve, written - head)
    }

    private fun sampleClock(force: Boolean = false) {
        val now = System.nanoTime()
        observeHead(force)
        if (state == State.INTERRUPTED) return
        if (clockKind == ClockKind.AUDIO_TIMESTAMP && lastVerifiedTimestampNanos > 0L &&
            System.nanoTime() - lastVerifiedTimestampNanos > TIMESTAMP_HEALTH_NS)
            markRevalidatingLocked("timestamp_needs_advancing_anchor")
        // Warmup polls at20ms; regular100ms checks become immediate during revalidation.
        val interval = if (clockKind == ClockKind.WAITING) 20_000_000L else 100_000_000L
        if (force || health == Health.REVALIDATING || now - lastTimestampPoll >= interval) {
            lastTimestampPoll = now
            val stamp = AudioTimestamp()
            val available = timestampPolicy != TimestampPolicy.FORCE_UNAVAILABLE_FOR_TEST && requireNotNull(track).getTimestamp(stamp)
            val observed = System.nanoTime()
            rawTimestampFrame = if (available) stamp.framePosition else null
            rawTimestampNanos = if (available) stamp.nanoTime else null
            rawTimestampObservedNanos = observed
            timestampDecision = when {
                !available -> if (timestampPolicy == TimestampPolicy.FORCE_UNAVAILABLE_FOR_TEST) "forced_unavailable_for_test" else "unavailable"
                stamp.framePosition !in 0..written -> "outside_submitted_frames"
                stamp.framePosition < previousTimestampFrame -> "frame_regressed"
                stamp.nanoTime < (timestampNanos ?: startedNanos) -> "time_regressed_or_old_epoch"
                observed - stamp.nanoTime > 1_000_000_000L -> "older_than_1s"
                stamp.nanoTime - observed > MAX_FUTURE_TIMESTAMP_NS -> "future_over_500ms"
                else -> "accepted"
            }
            if (timestampDecision == "accepted") {
                val advancing = stamp.framePosition > previousTimestampFrame
                if (clockKind == ClockKind.AUDIO_TIMESTAMP && advancing && lastVerifiedTimestampNanos > 0L) {
                    // The extra interval is exclusively a bounded native recheck, never
                    // permission to score from an older anchor. Neither an unavailable nor
                    // a repeated timestamp renews it. A new anchor must retain the old
                    // frame/time relation; monotonically increasing values alone do not
                    // establish continuity after a gap or an output-route change.
                    if (observed - lastVerifiedTimestampNanos > TIMESTAMP_HEALTH_NS + TIMESTAMP_REVALIDATION_NS) {
                        interruptLocked("timestamp_revalidation_timeout")
                        return
                    }
                    if (health == Health.REVALIDATING) {
                        val phaseErrorNanos = (stamp.framePosition - clockFrame).toDouble() * 1_000_000_000.0 / pcm.sampleRate -
                            (stamp.nanoTime - clockNanos).toDouble()
                        if (stamp.nanoTime <= clockNanos || kotlin.math.abs(phaseErrorNanos) > TIMESTAMP_CONTINUITY_NS) {
                            timestampDecision = "discontinuous_over_25ms"
                            interruptLocked("timestamp_discontinuity_over_25ms")
                            return
                        }
                    }
                }
                timestampFrame = stamp.framePosition; timestampNanos = stamp.nanoTime
                if (advancing) timestampAdvances++
                previousTimestampFrame = stamp.framePosition
                if (clockKind == ClockKind.WAITING && timestampAdvances >= 2) clockKind = ClockKind.AUDIO_TIMESTAMP
                if (clockKind == ClockKind.AUDIO_TIMESTAMP && advancing) {
                    // Only an advancing, validated native anchor renews scoring freshness.
                    clockFrame = stamp.framePosition; clockNanos = stamp.nanoTime; clockObservedNanos = observed
                    lastVerifiedTimestampNanos = observed; health = Health.VERIFIED; healthReason = null
                    guard.withLock {
                        val last = correlations.peekLast()
                        if (last == null || last.frame != clockFrame || last.nanos != clockNanos) {
                            if (correlations.size == 64) correlations.removeFirst()
                            correlations.addLast(Correlation(clockFrame, clockNanos, observed))
                        }
                    }
                }
            } else if (clockKind == ClockKind.AUDIO_TIMESTAMP) {
                markRevalidatingLocked("timestamp_poll_" + timestampDecision)
            }
            if (clockKind == ClockKind.AUDIO_TIMESTAMP && health == Health.REVALIDATING &&
                observed - lastVerifiedTimestampNanos > TIMESTAMP_HEALTH_NS + TIMESTAMP_REVALIDATION_NS) {
                interruptLocked("timestamp_revalidation_timeout")
                return
            }
        }
        guard.withLock {
            if (timestampPolicy != TimestampPolicy.TIMESTAMP_REQUIRED && state == State.PRIMING && clockKind == ClockKind.WAITING &&
                now - startedNanos >= 2_000_000_000L && headHistory.ready(now))
                clockKind = ClockKind.PLAYBACK_HEAD
            if (clockKind == ClockKind.PLAYBACK_HEAD) headHistory.last?.let {
                clockFrame = it.frame; clockNanos = it.readBeginNanos + (it.readEndNanos - it.readBeginNanos) / 2
                clockObservedNanos = it.readEndNanos
                health = Health.VERIFIED; healthReason = null
            }
        }
        if (state == State.PRIMING && (clockKind == ClockKind.AUDIO_TIMESTAMP || clockKind == ClockKind.PLAYBACK_HEAD) &&
            guard.withLock { headHistory.last != null }) {
            check(sourceWritten == 0L)
            val armedNanos = System.nanoTime()
            val nativeNow = clockFrame + (armedNanos - clockNanos) * pcm.sampleRate / 1_000_000_000.0
            firstSourceNativeFrame = max(written, ceil(nativeNow + requestedPrerollFrames).toLong())
            timelineReadyNanos = armedNanos
            segmentPlaySerial = requireNotNull(acceptedPlay).serial
            zeroFramesAtTimelineReady = zeroWritten; sourceFramesAtTimelineReady = sourceWritten
            changeState(State.ARMED)
            val timeline = requireNotNull(currentTimeline())
            dispatch { onTimelineReady(timeline) }
        }
        if (clockKind == ClockKind.AUDIO_TIMESTAMP)
            check(now - clockNanos <= 1_500_000_000L) { "Audio timestamp stopped updating" }
    }

    private fun finishPresentationTail(endNativeFrame: Long): Boolean {
        if (completionAnchor == null) {
            sampleClock(force = true)
            val now = System.nanoTime()
            if (state == State.INTERRUPTED) return true
            check((clockKind == ClockKind.AUDIO_TIMESTAMP || clockKind == ClockKind.PLAYBACK_HEAD) && now - clockObservedNanos <= 1_000_000_000L)
            val remaining = endNativeFrame - clockFrame
            check(remaining >= 0)
            val endNanos = clockNanos + (remaining * 1_000_000_000L + pcm.sampleRate - 1) / pcm.sampleRate
            check(endNanos - now in -1_500_000_000L..1_500_000_000L) { "EOF correlation is outside bounded presentation tail" }
            completionAnchor = CompletionAnchor(epoch, clockFrame, clockNanos, endNativeFrame, endNanos,
                SystemClock.uptimeMillis() + (endNanos - now) / 1_000_000L, head, now, clockKind, segmentPlaySerial)
        }
        if (System.nanoTime() < requireNotNull(completionAnchor).estimatedEndNanos) return false
        complete(); return true
    }

    private fun complete() {
        // A public play may already be published while its worker command is still queued behind EOF.
        // Consume only the intent handled for this run; never erase that newer queued command.
        val consumed = acceptedPlay
        completionPlaySerial = consumed?.serial ?: segmentPlaySerial
        completionAnchor = completionAnchor?.copy(acceptedPlaySerial = requireNotNull(completionPlaySerial))
        consumed?.let { playbackIntent.compareAndSet(it, it.copy(play = false)) }
        track?.pause()
        health = Health.TERMINAL; healthReason = null
        // Head proves consumption. The retained correlation estimates presentation end and late event time.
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
            firstWriteFrame, firstWritePrefix, nativeBufferFrames, if (silentPostroll != null) snapshot.underruns else track?.underrunCount ?: 0)
            .copy(firstSourceNativeFrame = firstSourceNativeFrame, sourceWrittenFrames = sourceWritten,
                zeroWrittenFrames = zeroWritten, timelineReadyNanos = timelineReadyNanos,
                firstSourceWriteNanos = firstSourceWriteNanos, firstSourceSubmittedNativeFrame = firstSourceSubmittedNativeFrame,
                rawTimestampFrame = rawTimestampFrame, rawTimestampNanos = rawTimestampNanos,
                rawTimestampObservedNanos = rawTimestampObservedNanos, timestampDecision = timestampDecision, completion = completionAnchor,
                requestedPrerollFrames = requestedPrerollFrames, playbackStartUptimeMillis = playbackStartUptimeMillis,
                zeroFramesAtTimelineReady = zeroFramesAtTimelineReady, sourceFramesAtTimelineReady = sourceFramesAtTimelineReady,
                headObservationCount = headHistory.size, uncertaintySeconds = if (clockKind == ClockKind.PLAYBACK_HEAD) headHistory.uncertaintySeconds() else null,
                timestampPolicy = timestampPolicy.name, acceptedPlaySerial = completionPlaySerial ?: segmentPlaySerial,
                sourceStartPlaySerial = segmentPlaySerial, interruption = interruption,
                lastHeadObservation = headHistory.last, health = health, healthReason = healthReason,
                lastVerifiedTimestampNanos = lastVerifiedTimestampNanos, revalidationCount = revalidationCount,
                lastHeadGapNanos = lastHeadGapNanos, lastRevalidationReason = lastRevalidationReason,
                lastRevalidationGapNanos = lastRevalidationGapNanos, lastRevalidationObservation = lastRevalidationObservation,
                silentPostroll = silentPostroll,
                lowestReserveFrames = lowestReserve.takeIf { it != Long.MAX_VALUE }, longestWriteGapNanos = longestWriteGap,
                attemptRevalidations = attemptRevalidations, attemptUnderruns = retiredUnderruns + (track?.underrunCount ?: 0))
    }
    private fun changeState(value: State) { state = value; publish(); dispatch { onStateChanged(value) } }
    private fun enqueue(action: () -> Unit) { if (!released.get()) worker.post { safely(action) } }
    /** Output volume, 0..1; only loudness changes, never timing (task 3.4). */
    fun setVolume(value: Float) { volume = value.coerceIn(0f, 1f); enqueue { track?.setVolume(volume) } }
    private fun safely(action: () -> Unit) {
        if (released.get() || state == State.ERROR || state == State.RELEASED) return
        guard.withLock {
            try { action() } catch (problem: Exception) { fail(problem.message ?: problem.javaClass.simpleName) }
        }
    }
    private fun dispatch(action: Listener.() -> Unit) {
        val generation = epoch
        main.post { if (!released.get() && snapshot.epoch == generation) listener.action() }
    }
    private fun fail(message: String) {
        newIntent(false); error = message
        worker.removeCallbacks(pump); worker.removeCallbacks(pendingPoll)
        attemptInvalid = true; health = Health.INTERRUPTED; healthReason = message
        cancelInputsLocked(EventStatus.INTERRUPTED, message)
        runCatching { disposeTrack() }.onFailure { error = "$message; release: ${it.message}" }
        changeState(State.ERROR)
        val description = requireNotNull(error)
        dispatch { onError(description) }
    }
    private fun disposeTrack() {
        val old = track; track = null
        if (old != null) try { retiredUnderruns += runCatching { old.underrunCount }.getOrDefault(0); old.pause() } finally { old.release() }
    }
    fun release() {
        if (!released.compareAndSet(false, true)) return
        // Do not wait for native prepare/pause/write/release holding guard.
        synchronized(admission) {
            outstanding.values.forEach { emitMapping(EventMapping(it.id, it.epoch, it.uptime, EventStatus.RELEASED, null, null, "owner_released")) }
            outstanding.clear()
        }
        newIntent(false)
        worker.post {
            try {
                worker.removeCallbacksAndMessages(null)
                guard.withLock { inputs.clear(); disposeTrack(); state = State.RELEASED; publish() }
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
    private fun newIntent(play: Boolean, prerollFrames: Long = 0): PlaybackIntent =
        playbackIntent.updateAndGet { PlaybackIntent(it.serial + 1, play, prerollFrames) }
    private companion object {
        /** Task 8.10: glitches of the source or the clock; the attempt may continue on a new transport. */
        val RECOVERABLE_REASONS = setOf("native_source_underrun", "timestamp_revalidation_timeout", "timestamp_discontinuity_over_25ms",
            "head_no_progress_over_50ms", "head_empirical_uncertainty_over_25ms", "timestamp_without_verified_anchor",
            "event_clock_bracket_missing_after_50ms")
        const val READ_FRAMES = 2048
        /** The current block and up to three more read ahead (task 3.4). */
        const val READ_AHEAD_BLOCKS = 4
        const val HEX = "0123456789abcdef"
        const val MAX_FUTURE_TIMESTAMP_NS = 500_000_000L
        const val TIMESTAMP_HEALTH_NS = 200_000_000L
        const val TIMESTAMP_REVALIDATION_NS = 100_000_000L
        // A bounded correlation consistency check, not a physical speaker-latency guarantee.
        const val TIMESTAMP_CONTINUITY_NS = 25_000_000.0
        const val HEALTH_FRESH_NS = 50_000_000L
        const val BRACKET_WAIT_NS = 50_000_000L
        const val DELIVERY_GRACE_NS = 100_000_000L
        const val MAX_EVENT_AGE_NS = 500_000_000L
    }
}
