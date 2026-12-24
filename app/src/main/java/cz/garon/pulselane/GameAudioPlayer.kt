package cz.garon.pulselane

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import cz.garon.pulselane.core.AttemptLog
import cz.garon.pulselane.core.AttemptRecord
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Integration candidate. Native PCM transport is candidate06 (freeze pending); no MediaPlayer compatibility shim.
 * Supplied PCM remains owned by the Activity. File-constructor PCM is closed only after native/IO join.
 * Guarded head/timestamp inputs and invalid-attempt no-PB policy; app/native integration remains unverified.
 */
class GameAudioPlayer private constructor(
    context: Context,
    private val source: File?,
    private val suppliedPcm: PcmPlaybackSource?,
    private val listener: Listener,
    private val terminalTailSeconds: Double = .5,
) {
    constructor(context: Context, file: File, listener: Listener) : this(context, file, null, listener)
    internal constructor(context: Context, pcm: PcmAudioFile, listener: Listener) : this(context, null, pcm.asPlaybackSource(), listener)
    internal constructor(context: Context, pcm: PlayablePcmAudioFile, listener: Listener) : this(context, null, pcm.asPlaybackSource(), listener)

    internal constructor(context: Context, pcm: PcmPlaybackSource, listener: Listener, terminalTailSeconds: Double = .5) :
        this(context, null, pcm, listener, terminalTailSeconds)

    enum class State { IDLE, PREPARING, READY, PRIMING, ARMED, PLAYING, PAUSED, SEEKING, COMPLETED, INTERRUPTED, ERROR, RELEASED }
    data class PauseAcknowledgement(val requestId: Long, val requestedSeconds: Double, val actualSeconds: Double)
    enum class TimelineAuthority { NATIVE_AUDIO, SILENT_MONOTONIC }
    data class Timeline(val epoch: Long, val sourceBaseSeconds: Double, val estimatedSourceStartUptimeMillis: Long,
        val authority: TimelineAuthority = TimelineAuthority.NATIVE_AUDIO)
    interface Listener {
        fun onReady(durationSeconds: Double) {}
        fun onStateChanged(state: State) {}
        fun onTimelineReady(timeline: Timeline) {}
        fun onCompletion() {}
        fun onError(message: String) {}
        fun onInterrupted(message: String) {}
        fun onSeekComplete() {}
        fun onPauseSettled(acknowledgement: PauseAcknowledgement) {}
        fun onInputAvailable(id: Long) {}
        fun onAttemptInvalidated(reason: AttemptBreak) {}
        /** Task 8.10: a glitch of the source or the clock ended this player, not the attempt; [stoppedSeconds] as displayed. */
        fun onRecoverableGlitch(stoppedSeconds: Double) {}
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("PulseLane PCM facade").apply { start() }
    private val worker = Handler(thread.looper)
    private val released = AtomicBoolean()
    private val cleanupFailure = AtomicReference<Throwable?>()
    private data class PlayIntent(val serial: Long, val play: Boolean, val prerollMillis: Int)
    private val playIntent = AtomicReference(PlayIntent(0, false, 0))
    private var appliedPlaySerial = -1L
    private var issuedPlay: PlayIntent? = null
    private val nativePlayIntents = mutableMapOf<Long, PlayIntent>() // Backend accepted/consumed serial → immutable facade intent.
    private val invalidAttempt = AtomicBoolean()
    private val inputIds = ConcurrentHashMap.newKeySet<Long>()
    private val inputMappings = ConcurrentHashMap<Long, GuardedPcmAudioTrackPlayer.EventMapping>()
    /** Task 8.10: the transport ended on a glitch of the source or the clock; the attempt itself stays valid. */
    internal val recoverableGlitch: Boolean get() = transport?.snapshot?.interruption?.requiresRestart == false

    /** Task 8.11: the output the player's track plays through now, or null before it plays. */
    internal fun routedOutput(): SyncSettings.Output? = transport?.routedDevice()?.let { SyncSettings.of(it) }
    val attemptInvalid: Boolean get() = invalidAttempt.get() || (transport?.attemptInvalid == true && !recoverableGlitch)
    internal val inputEpoch: Long get() = transport?.activeInputEpoch ?: -1L
    internal val hasSilentPostroll: Boolean get() = transport?.silentPostroll != null
    internal val silentInputEnded: Boolean get() = transport?.silentPostroll?.let {
        System.nanoTime() >= it.resumeNanos + ((it.endSourceSeconds - it.sourceBaseSeconds) * 1_000_000_000.0).toLong() &&
            (it.status == GuardedPcmAudioTrackPlayer.SilentStatus.RUNNING || it.status == GuardedPcmAudioTrackPlayer.SilentStatus.FINISHED)
    } == true
    /** Close new post-end taps using the ORIGINAL event time and the current logical epoch. */
    internal fun isAfterSilentInputEnd(eventMillis: Long, expectedEpoch: Long): Boolean {
        val value = transport?.silentPostroll ?: return false
        if (value.epoch != expectedEpoch) return false // Stale epoch is handled explicitly by the typed backend gate.
        val eventNanos = value.resumeNanos + (eventMillis - value.resumeUptimeMillis) * 1_000_000L
        val endNanos = value.resumeNanos + ((value.endSourceSeconds - value.sourceBaseSeconds) * 1_000_000_000.0).toLong()
        return eventNanos > endNanos
    }
    private var pausedWhenReady = false
    @Volatile private var prepared: PcmPlaybackSource? = null // View retained until release/join; never owns deletion.
    private var ownedPrepared: PlayablePcmAudioFile? = null // Facade worker only; supplied owners remain with their caller.
    @Volatile private var transport: GuardedPcmAudioTrackPlayer? = null
    @Volatile private var sampleRate = 0
    @Volatile private var frozenSeconds = 0.0
    @Volatile var state = State.IDLE
        private set
    @Volatile var durationSeconds = 0.0
        private set
    @Volatile var timeline: Timeline? = null
        private set
    @Volatile var pauseAcknowledgement: PauseAcknowledgement? = null
        private set
    val usingMediaTimestamp: Boolean get() = transport?.let { it.silentPostroll == null && it.snapshot.clockKind == GuardedPcmAudioTrackPlayer.ClockKind.AUDIO_TIMESTAMP } == true
    val playbackStartUptimeMillis: Long get() = transport?.let { it.silentPostroll?.resumeUptimeMillis ?: it.playbackStartUptimeMillis } ?: 0L
    val completionUptimeMillis: Long get() {
        val backend = transport ?: return 0L
        return if (pendingPause.get() == null && backend.state == GuardedPcmAudioTrackPlayer.State.COMPLETED)
            backend.completionAnchor?.estimatedEndUptimeMs ?: 0L else 0L
    }
    private val pauseSequence = AtomicLong()
    private data class PauseRequest(val id: Long, val cutoffUptimeMillis: Long, val seconds: Double?, val frame: Long?,
        val captureInputId: Long?, val receivedUptimeMillis: Long, val silent: Boolean = false)
    private val pendingPause = AtomicReference<PauseRequest?>()
    internal val pendingPauseRequestId: Long get() = pendingPause.get()?.id ?: 0L
    @Volatile private var pendingSilentPauseBackendId = 0L
    @Volatile private var pendingBackendPauseId = 0L
    @Volatile private var pendingBackendSeekId = 0L
    @Volatile private var pauseMapping: GuardedPcmAudioTrackPlayer.EventMapping? = null
    private val settlePause = Runnable { settlePauseOnMain() }
    private val displayLock = Any()
    private var displayedTimelineNanos = -1L
    private var displayedSeconds = 0.0
    /** The last displayed position and its epoch (-1 for none), under [displayLock]; fields, not an object per frame (task 8.5). */
    private var lastDisplayEpoch = -1L
    private var lastDisplaySeconds = 0.0
    private var interruptedDisplayPosition: Double? = null
    @Volatile private var retainedInterruption: GuardedPcmAudioTrackPlayer.Interruption? = null
    /** Native cause remains available even if a commit invalidated the attempt before its callback. */
    internal val interruption: GuardedPcmAudioTrackPlayer.Interruption?
        get() = transport?.interruption ?: retainedInterruption

    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var focusHeld = false
    private var receiverRegistered = false
    // We duck ourselves, so the system reports every short sound of another app instead of deciding for us.
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes).setAcceptsDelayedFocusGain(false).setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener({ change -> onFocusChange(change) }, worker).build()
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                interruptPlayback(appContext.getString(R.string.audio_unplugged))
        }
    }
    // Outputs present when the game started; a later one changes the latency (task 3.4). Worker only.
    private val knownOutputs = mutableSetOf<Int>()
    private var deviceCallbackRegistered = false
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            added.filter { it.isSink && knownOutputs.add(it.id) && it.type in LISTENING_OUTPUTS }
                .firstOrNull()?.let { onOutputAdded(outputName(it)) }
        }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { removed.forEach { knownOutputs.remove(it.id) } }
    }

    /** A short sound of another app only lowers the music; a real loss of audio focus pauses (task 3.4). Worker. */
    internal fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                interruptPlayback(appContext.getString(R.string.audio_focus_lost))
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> duck(true)
            AudioManager.AUDIOFOCUS_GAIN -> duck(false)
        }
    }
    @Volatile internal var ducked = false
        private set
    private fun duck(on: Boolean) { ducked = on; transport?.setVolume(if (on) DUCKED_VOLUME else 1f) }

    /** A newly connected output pauses the game and says where the sound goes now (task 3.4). Worker. */
    internal fun onOutputAdded(name: String) =
        interruptPlayback(appContext.getString(R.string.audio_output_changed, name))
    private fun outputName(device: AudioDeviceInfo): String {
        val product = device.productName?.toString()?.trim().orEmpty()
        return when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER ->
                if (product.isEmpty()) appContext.getString(R.string.output_bluetooth) else appContext.getString(R.string.output_bluetooth_named, product)
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> appContext.getString(R.string.output_usb)
            AudioDeviceInfo.TYPE_HDMI -> appContext.getString(R.string.output_hdmi)
            AudioDeviceInfo.TYPE_HEARING_AID -> appContext.getString(R.string.output_hearing_aid)
            else -> appContext.getString(R.string.output_wired)
        }
    }

    fun prepare() = enqueue { if (state == State.IDLE) prepareInternal() }
    fun play() = requestPlay(0)
    fun arm(prerollMillis: Int = 3000) {
        require(prerollMillis in 0..3000)
        requestPlay(prerollMillis)
    }
    private fun requestPlay(prerollMillis: Int) {
        if (released.get() || attemptInvalid) return
        // A silent running/countdown/finished segment cannot implicitly replay the audio file.
        // Linearize these public requests as no-ops before issuing a new facade intent.
        if (transport?.silentPostroll?.status in setOf(GuardedPcmAudioTrackPlayer.SilentStatus.COUNTDOWN,
                GuardedPcmAudioTrackPlayer.SilentStatus.RUNNING, GuardedPcmAudioTrackPlayer.SilentStatus.FINISHED)) return
        val intent = playIntent.updateAndGet { PlayIntent(it.serial + 1, true, prerollMillis) }
        enqueue {
            if (playIntent.get() !== intent) return@enqueue
            pausedWhenReady = false
            if (state == State.IDLE) prepareInternal()
            val backend = transport
            if (backend != null && backend.state in ACTIVE_NATIVE_STATES && issuedPlay != null &&
                pendingPause.get() == null && pendingBackendSeekId == 0L) {
                // Forward even a no-op so its exact accepted token can be reported at EOF.
                val serial = if (prerollMillis > 0) backend.arm(prerollMillis) else backend.play()
                if (serial != 0L) nativePlayIntents[serial] = intent
                return@enqueue
            }
            maybePlay()
        }
    }
    fun pause() {
        if (released.get()) return
        val backend = transport
        if (pendingPause.get() != null) { cancelPlay(); return }
        if (backend?.silentPostroll?.status == GuardedPcmAudioTrackPlayer.SilentStatus.FINISHED) {
            cancelPlay(); enqueue { abandonFocus() }; return
        }
        if (backend?.silentPostroll != null) { beginSilentPause(SystemClock.uptimeMillis()); return }
        if (backend?.state == GuardedPcmAudioTrackPlayer.State.PLAYING || backend?.state == GuardedPcmAudioTrackPlayer.State.ARMED) {
            pauseAtEventTime(SystemClock.uptimeMillis()); return
        }
        cancelPlay()
        enqueue {
            pausedWhenReady = true
            if (pendingPause.get() == null && state != State.SEEKING) {
                if (backend != null && (state == State.PRIMING || backend.state in ACTIVE_NATIVE_STATES)) {
                    // Only zero PCM may be running here. Preserve its positioned source base.
                    val frame = backend.snapshot.baseFrame
                    timeline = null; frozenSeconds = frame.toDouble() / sampleRate
                    updateState(State.SEEKING)
                    pendingBackendSeekId = backend.pauseAtFrame(frame)
                } else if (state == State.READY) updateState(State.PAUSED)
            }
            abandonFocus()
        }
    }
    /** Existing explicit-source API. Activity uses the timestamp capture below instead. */
    fun pauseAt(seconds: Double): Long {
        require(seconds.isFinite() && seconds >= 0.0 && sampleRate > 0)
        val pcm = prepared ?: return 0L
        val wanted = seconds.coerceAtMost(durationSeconds)
        return beginPause(seconds = wanted, frame = floor(wanted * pcm.sampleRate).toLong().coerceIn(0, pcm.frameCount),
            cutoff = SystemClock.uptimeMillis())
    }
    /** Capture the actual request timestamp, including a real right head bracket if required. */
    internal fun pauseAtEventTime(cutoffUptimeMillis: Long): Long =
        if (transport?.state == GuardedPcmAudioTrackPlayer.State.COMPLETED) beginSilentPause(cutoffUptimeMillis)
        else beginPause(null, null, cutoffUptimeMillis)
    private fun beginPause(seconds: Double?, frame: Long?, cutoff: Long): Long {
        if (released.get() || attemptInvalid) return 0L
        cancelPlay()
        while (true) {
            pendingPause.get()?.let { return it.id }
            val request = PauseRequest(pauseSequence.incrementAndGet(), cutoff, seconds, frame, null, SystemClock.uptimeMillis())
            if (!pendingPause.compareAndSet(null, request)) continue
            pauseAcknowledgement = null; pauseMapping = null
            enqueue {
                if (pendingPause.get()?.id != request.id) return@enqueue
                pausedWhenReady = true; updateState(State.SEEKING); abandonFocus()
            }
            // Admission and drain must not wait behind this facade's worker queue.
            // The registered700ms pause fault blocks that queue while the native PCM
            // worker continues. Capture now; enqueue only the later exact reposition.
            main.post {
                if (released.get() || attemptInvalid || pendingPause.get() !== request) return@post
                if (request.frame == null) {
                    val backend = transport
                    if (backend == null) {
                        invalidateAttempt(AttemptBreak.PAUSE_CLOCK_UNAVAILABLE); return@post
                    }
                    // Publish the returned id on the same main looper that receives outcomes;
                    // a fast worker must not deliver the mapping before its owner knows the id.
                    val capture = request.copy(captureInputId = backend.requestEvent(cutoff, backend.snapshot.epoch))
                    // Timeout/release can cancel concurrently after the check above.
                    // Its interruption already fences PB and clears native admission.
                    if (!pendingPause.compareAndSet(request, capture)) return@post
                }
                main.post(settlePause)
            }
            // Keep this deadline independent of the queue being diagnosed, too.
            main.postDelayed({
                if (!released.get() && pendingPause.get()?.id == request.id)
                    invalidateAttempt(AttemptBreak.PAUSE_UNCONFIRMED)
            }, 5_000)
            return request.id
        }
    }
    /** Silent continuation freezes only a proven EOF tail; native evidence stays untouched. */
    private fun beginSilentPause(cutoff: Long): Long {
        if (released.get() || attemptInvalid) return 0L
        cancelPlay()
        while (true) {
            pendingPause.get()?.let { return it.id }
            val request = PauseRequest(pauseSequence.incrementAndGet(), cutoff, null, null, null,
                SystemClock.uptimeMillis(), silent = true)
            if (!pendingPause.compareAndSet(null, request)) continue
            pauseAcknowledgement = null
            enqueue {
                if (pendingPause.get()?.id != request.id) return@enqueue
                pausedWhenReady = true; updateState(State.SEEKING); abandonFocus()
            }
            // As for source pause, admission is independent of the delayed facade worker.
            main.post {
                if (released.get() || attemptInvalid || pendingPause.get() !== request) return@post
                val id = transport?.pauseSilentPostroll(cutoff) ?: 0L
                if (id == 0L) { invalidateAttempt(AttemptBreak.END_PAUSE_IMPOSSIBLE); return@post }
                pendingSilentPauseBackendId = id
            }
            main.postDelayed({
                if (!released.get() && pendingPause.get()?.id == request.id)
                    invalidateAttempt(AttemptBreak.END_PAUSE_UNCONFIRMED)
            }, 5_000)
            return request.id
        }
    }

    /** Main only: old accepted lane hits settle before native reposition cancels an input epoch. */
    private fun settlePauseOnMain() {
        val request = pendingPause.get() ?: return
        if (released.get() || attemptInvalid || request.silent || pendingBackendPauseId != 0L) return
        // Task 8.10: a recoverable glitch answers this pause's clock request "interrupted" before the glitch itself is
        // reported; that report pauses the game and drops this request, so the answer must not end the attempt first (P5-P7).
        if (recoverableGlitch) return
        if (SystemClock.uptimeMillis() - request.receivedUptimeMillis > 250) {
            invalidateAttempt(AttemptBreak.PAUSE_CLOCK_LATE); return
        }
        var ready = request
        if (request.frame == null) {
            val mapped = pauseMapping
            if (mapped == null) { main.postDelayed(settlePause, 5); return }
            if (mapped.id != request.captureInputId || mapped.status != GuardedPcmAudioTrackPlayer.EventStatus.MAPPED) {
                invalidateAttempt(AttemptBreak.PAUSE_CLOCK_MISMATCH); return
            }
            val backend = transport ?: return
            when (backend.commitEvent(mapped) {}) {
                GuardedPcmAudioTrackPlayer.CommitDecision.WAITING -> { main.postDelayed(settlePause, 5); return }
                GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED -> Unit
                else -> { invalidateAttempt(AttemptBreak.PAUSE_COMMIT_FAILED); return }
            }
            val pcm = prepared ?: return
            val seconds = requireNotNull(mapped.sourceSeconds).coerceIn(0.0, durationSeconds)
            ready = request.copy(seconds = seconds, frame = floor(seconds * pcm.sampleRate).toLong().coerceIn(0, pcm.frameCount))
            if (!pendingPause.compareAndSet(request, ready)) return // Concurrent cancellation is a normal terminal outcome.
        }
        if (inputIds.isNotEmpty()) { main.postDelayed(settlePause, 5); return }
        val positioned = ready
        // Reserve before posting so duplicate main drains cannot issue a second position command.
        pendingBackendPauseId = -1L
        enqueue {
            if (pendingPause.get() !== positioned) return@enqueue
            timeline = null; frozenSeconds = requireNotNull(positioned.frame).toDouble() / sampleRate
            val backend = requireNotNull(transport)
            val id = backend.pauseAtFrame(requireNotNull(positioned.frame))
            // An interruption closed the transport since the pause settled: its own report pauses or ends the attempt.
            if (id == 0L && backend.attemptInvalid) return@enqueue
            pendingBackendPauseId = id
            check(id > 0)
        }
    }
    fun seekToStart() = seekTo(0.0)
    fun seekTo(seconds: Double) {
        require(seconds.isFinite())
        if (released.get()) return
        cancelPlay()
        enqueue {
            if (pendingPause.get() != null) return@enqueue
            val pcm = prepared ?: return@enqueue
            val frame = floor(seconds.coerceIn(0.0, durationSeconds) * pcm.sampleRate).toLong().coerceIn(0, pcm.frameCount)
            pausedWhenReady = true; timeline = null
            frozenSeconds = frame.toDouble() / pcm.sampleRate
            updateState(State.SEEKING); abandonFocus()
            pendingBackendSeekId = requireNotNull(transport).seekToFrame(frame)
        }
    }

    /** Signed initial preroll; paused/ready callers receive the explicitly positioned source cursor. */
    fun positionSeconds(): Double {
        val backend = transport
        val snapshot = backend?.snapshot
        val epoch = snapshot?.epoch
        val value = currentPositionSeconds()
        val hasCurrentClock = snapshot != null && (snapshot.silentPostroll != null ||
            snapshot.state == GuardedPcmAudioTrackPlayer.State.COMPLETED ||
            (snapshot.firstSourceNativeFrame != null && (snapshot.state == GuardedPcmAudioTrackPlayer.State.PLAYING ||
                snapshot.state == GuardedPcmAudioTrackPlayer.State.ARMED)))
        // In READY/SEEKING/PAUSED the fallback cursor may await onPositioned. Never
        // attach that older facade value to a newly positioned native epoch.
        if (backend != null && epoch != null && hasCurrentClock && value.isFinite() && !attemptInvalid) synchronized(displayLock) {
            if (!attemptInvalid && transport === backend && backend.activeInputEpoch == epoch) {
                lastDisplayEpoch = epoch
                lastDisplaySeconds = value
            }
        }
        return value
    }
    private fun currentPositionSeconds(): Double {
        val backend = transport ?: return frozenSeconds
        if (backend.silentPostroll != null) return backend.positionSeconds() ?: frozenSeconds
        if (backend.state == GuardedPcmAudioTrackPlayer.State.COMPLETED) {
            val end = backend.originalCompletionEvidence ?: return durationSeconds
            return durationSeconds + ((System.nanoTime() - end.estimatedEndNanos) / 1_000_000_000.0).coerceIn(0.0, terminalTailSeconds)
        }
        val value = backend.positionSeconds() ?: return frozenSeconds
        val key = backend.snapshot.timelineReadyNanos ?: return value
        return synchronized(displayLock) {
            if (displayedTimelineNanos != key) { displayedTimelineNanos = key; displayedSeconds = value }
            displayedSeconds = max(displayedSeconds, value)
            displayedSeconds
        }
    }
    /** Terminal panel only. Never a clock, event mapping, pause capture or scoring watermark. */
    internal fun interruptionDisplaySeconds(): Double = synchronized(displayLock) {
        interruptedDisplayPosition?.let { return@synchronized it }
        val backend = transport
        val snapshot = backend?.snapshot
        val last = if (lastDisplayEpoch >= 0 && lastDisplayEpoch == snapshot?.epoch) lastDisplaySeconds else null
        // A new seek/silent epoch must not inherit the previous segment's displayed time,
        // even when its positioned callback has not reached the facade worker yet.
        val positioned = snapshot?.silentPostroll?.sourceBaseSeconds
            ?: snapshot?.let { if (sampleRate > 0) it.baseFrame.toDouble() / sampleRate else null }
        (last ?: positioned ?: frozenSeconds).also { interruptedDisplayPosition = it }
    }
    private fun resetDisplayPosition(epoch: Long, seconds: Double) = synchronized(displayLock) {
        lastDisplayEpoch = epoch
        lastDisplaySeconds = seconds
        interruptedDisplayPosition = null
    }
    fun prerollRemainingSeconds(): Double? = transport?.prerollRemainingSeconds()
    /** Read-only compatibility preview; never used by scoring or pause capture. */
    fun positionAtEventTime(eventTimeMillis: Long): Double =
        transport?.let { it.positionAtEventTime(eventTimeMillis, it.snapshot.epoch) } ?: Double.NaN

    internal fun requestInput(eventMillis: Long, epoch: Long): Long {
        check(Looper.myLooper() == Looper.getMainLooper())
        val backend = transport ?: return 0L
        if (released.get() || attemptInvalid) return 0L
        val id = backend.requestEvent(eventMillis, epoch)
        inputIds.add(id)
        return id
    }
    internal fun inputOutcome(id: Long): GuardedPcmAudioTrackPlayer.EventMapping? = inputMappings[id]
    /** A typed terminal no-op removes only its own input bookkeeping; never an unrelated OUTSIDE. */
    internal fun discardAfterSegmentEnd(id: Long): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val value = inputMappings[id] ?: return false
        val backend = transport ?: return false
        if (released.get() || attemptInvalid || value.epoch != backend.activeInputEpoch ||
            value.status != GuardedPcmAudioTrackPlayer.EventStatus.AFTER_SEGMENT_END || id !in inputIds) return false
        if (!inputMappings.remove(id, value)) return false
        val removed = inputIds.remove(id)
        if (removed && pendingPause.get() != null) { main.removeCallbacks(settlePause); main.post(settlePause) }
        return removed
    }
    internal fun commitInput(id: Long, mutation: (Double) -> Unit): GuardedPcmAudioTrackPlayer.CommitDecision {
        check(Looper.myLooper() == Looper.getMainLooper())
        val mapped = inputMappings[id] ?: return GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
        val backend = transport ?: return GuardedPcmAudioTrackPlayer.CommitDecision.INTERRUPTED
        if (attemptInvalid) return GuardedPcmAudioTrackPlayer.CommitDecision.INTERRUPTED
        if (mapped.status != GuardedPcmAudioTrackPlayer.EventStatus.MAPPED)
            return GuardedPcmAudioTrackPlayer.CommitDecision.STALE_EVENT
        val result = backend.commitEvent(mapped) { mutation(requireNotNull(mapped.sourceSeconds)) }
        if (result == GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED) {
            inputMappings.remove(id); inputIds.remove(id)
            if (pendingPause.get() != null) { main.removeCallbacks(settlePause); main.post(settlePause) }
        }
        return result
    }
    internal fun advanceWatermark(requestedSourceSeconds: Double, mutation: (Double) -> Unit): GuardedPcmAudioTrackPlayer.CommitDecision {
        val backend = transport ?: return GuardedPcmAudioTrackPlayer.CommitDecision.WAITING
        if (attemptInvalid) return GuardedPcmAudioTrackPlayer.CommitDecision.INTERRUPTED
        return backend.advanceWatermark(backend.activeInputEpoch, requestedSourceSeconds, mutation)
    }
    internal fun canPublishResult(): Boolean = !attemptInvalid && inputIds.isEmpty() && transport?.canPublishResult() == true
    /** The output numbers of this attempt for the attempt log: no song name, path or audio (task 3.3). */
    internal fun attemptRecord(outcome: AttemptRecord.Outcome, breakCode: String?): AttemptRecord {
        val backend = transport
        val output = backend?.outputNegotiation?.takeIf { it.status == GuardedPcmAudioTrackPlayer.OutputNegotiationStatus.ACCEPTED }
        val snapshot = backend?.snapshot
        val format = output?.encoding?.let { encoding -> when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> "PCM_16BIT"
            AudioFormat.ENCODING_PCM_FLOAT -> "PCM_FLOAT"
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM_24BIT"
            AudioFormat.ENCODING_PCM_32BIT -> "PCM_32BIT"
            else -> "ENCODING_$encoding"
        } }
        return AttemptRecord(System.currentTimeMillis(), outcome, breakCode, format, output?.sampleRate, output?.channelCount,
            snapshot?.nativeBufferFrames?.takeIf { it > 0 }, snapshot?.attemptRevalidations, snapshot?.attemptUnderruns,
            snapshot?.lowestReserveFrames, snapshot?.longestWriteGapNanos?.takeIf { it > 0 }?.let { (it / 1_000_000).toInt() })
    }

    @Volatile private var firstBreak: AttemptBreak? = null
    /**
     * The first cause that ended this attempt, for the panel and diagnostics (task 3.3). A native interruption the
     * transport already raised but has not relayed yet is reported as such, not as an unknown cause.
     */
    internal val attemptBreak: AttemptBreak?
        get() = firstBreak ?: if (transport?.attemptInvalid == true && !recoverableGlitch) AttemptBreak.AUDIO_INTERRUPTED else null

    /** Task 8.10: stop this player as an interruption would, but leave the attempt valid; the activity takes a new player. */
    private fun reportRecoverableGlitch(displaySeconds: Double) {
        if (released.get() || invalidAttempt.get()) return
        cancelPlay(); pendingPause.set(null); main.removeCallbacks(settlePause)
        transport?.pause()
        enqueue { abandonFocus(); updateState(State.INTERRUPTED) }
        dispatch { onRecoverableGlitch(displaySeconds) }
    }

    internal fun invalidateAttempt(reason: AttemptBreak) {
        if (released.get() || !invalidAttempt.compareAndSet(false, true)) return
        firstBreak = reason
        interruptionDisplaySeconds() // Freeze before a facade-triggered pause can position a new epoch.
        cancelPlay(); pendingPause.set(null); main.removeCallbacks(settlePause)
        transport?.pause()
        enqueue { abandonFocus(); updateState(State.INTERRUPTED) }
        dispatch { onAttemptInvalidated(reason) }
    }

    private fun prepareInternal() {
        updateState(State.PREPARING)
        val pcm = suppliedPcm ?: PlayablePcmDecoder.prepare(requireNotNull(source), appContext.cacheDir) { released.get() }
            .also { ownedPrepared = it }.asPlaybackSource()
        prepared = pcm; sampleRate = pcm.sampleRate; durationSeconds = pcm.durationSeconds
        if (released.get()) return // Queued release owns the completed handle and closes it after any consumer.
        registerNoisy()
        lateinit var backend: GuardedPcmAudioTrackPlayer
        backend = GuardedPcmAudioTrackPlayer(pcm, object : GuardedPcmAudioTrackPlayer.Listener {
            private fun current(epoch: Long = backend.snapshot.epoch, action: () -> Unit) =
                enqueue { if (!invalidAttempt.get() && transport === backend && backend.snapshot.epoch == epoch) action() }
            override fun onPositioned(value: GuardedPcmAudioTrackPlayer.Positioned) = current(value.epoch) {
                issuedPlay = null
                nativePlayIntents.clear() // A new positioned epoch cannot complete an old accepted play.
                frozenSeconds = value.sourceFrame.toDouble() / sampleRate
                resetDisplayPosition(value.epoch, frozenSeconds)
                timeline = null
                val pause = pendingPause.get()
                when {
                    pause != null && value.requestId == pendingBackendPauseId -> {
                        check(value.sourceFrame == pause.frame) { "Pause acknowledgement frame differs from requested frame" }
                        if (!pendingPause.compareAndSet(pause, null)) return@current // Concurrent invalidation/release is normal cancellation.
                        pendingBackendPauseId = 0
                        val ack = PauseAcknowledgement(pause.id, requireNotNull(pause.seconds), frozenSeconds)
                        pauseAcknowledgement = ack
                        updateState(State.PAUSED, value.epoch)
                        dispatch { onPauseSettled(ack) }; dispatch { onSeekComplete() }
                    }
                    value.requestId == pendingBackendSeekId && pendingBackendSeekId != 0L -> {
                        pendingBackendSeekId = 0; updateState(State.PAUSED, value.epoch); dispatch { onSeekComplete() }
                    }
                    state == State.PREPARING -> {
                        updateState(if (pausedWhenReady) State.PAUSED else State.READY, value.epoch)
                        dispatch { onReady(durationSeconds) }
                    }
                    else -> updateState(State.PAUSED, value.epoch)
                }
                maybePlay()
            }
            override fun onStateChanged(value: GuardedPcmAudioTrackPlayer.State) = current {
                if (backend.state != value || pendingPause.get() != null || pendingBackendSeekId != 0L) return@current
                when (value) {
                    GuardedPcmAudioTrackPlayer.State.PRIMING -> updateState(State.PRIMING, backend.snapshot.epoch)
                    GuardedPcmAudioTrackPlayer.State.ARMED -> updateState(State.ARMED, backend.snapshot.epoch)
                    GuardedPcmAudioTrackPlayer.State.PLAYING -> updateState(State.PLAYING, backend.snapshot.epoch)
                    else -> Unit // Positioned/completion/error callbacks carry the corresponding evidence.
                }
            }
            override fun onTimelineReady(value: GuardedPcmAudioTrackPlayer.Timeline) = current(value.epoch) {
                if (pendingPause.get() != null || pendingBackendSeekId != 0L) return@current
                check(nativePlayIntents.containsKey(value.acceptedPlaySerial)) { "Timeline has no issued facade intent" }
                val now = System.nanoTime()
                val ready = Timeline(value.epoch, value.sourceBaseFrame.toDouble() / sampleRate,
                    SystemClock.uptimeMillis() + (value.estimatedSourceStartNanos - now) / 1_000_000)
                timeline = ready
                dispatchEpoch(value.epoch) {
                    if (pendingPause.get() == null && pendingBackendSeekId == 0L &&
                        (state == State.PRIMING || state == State.ARMED || state == State.PLAYING)) onTimelineReady(ready)
                }
            }
            override fun onClockUnavailable(snapshot: GuardedPcmAudioTrackPlayer.Snapshot) = current(snapshot.epoch) {
                fail(appContext.getString(R.string.audio_clock_unavailable))
            }
            override fun onCompletion(snapshot: GuardedPcmAudioTrackPlayer.Snapshot) = current(snapshot.epoch) {
                if (pendingPause.get() != null || backend.silentPostroll != null) return@current
                val accepted = requireNotNull(nativePlayIntents.remove(snapshot.acceptedPlaySerial)) { "Completion has no consumed facade intent" }
                nativePlayIntents.keys.removeAll { it < snapshot.acceptedPlaySerial }
                playIntent.compareAndSet(accepted, accepted.copy(play = false))
                issuedPlay = null
                updateState(State.COMPLETED, snapshot.epoch); abandonFocus()
                dispatchEpoch(snapshot.epoch) { onCompletion() }
                maybePlay()
            }
            override fun onSilentPauseSettled(value: GuardedPcmAudioTrackPlayer.SilentPauseAcknowledgement) = current(value.epoch) {
                val request = pendingPause.get() ?: return@current
                if (!request.silent || pendingSilentPauseBackendId != value.requestId) return@current
                if (!pendingPause.compareAndSet(request, null)) return@current
                pendingSilentPauseBackendId = 0L
                frozenSeconds = value.sourceSeconds; timeline = null; issuedPlay = null
                resetDisplayPosition(value.epoch, frozenSeconds)
                val ack = PauseAcknowledgement(request.id, value.sourceSeconds, value.sourceSeconds)
                pauseAcknowledgement = ack; updateState(State.PAUSED, value.epoch)
                dispatch { onPauseSettled(ack) }; dispatch { onSeekComplete() }
                maybePlay()
            }
            override fun onSilentTimelineReady(value: GuardedPcmAudioTrackPlayer.SilentTimeline) = current(value.epoch) {
                if (pendingPause.get() != null || backend.silentPostroll?.serial != value.serial) return@current
                check(nativePlayIntents.containsKey(value.serial)) { "Silent timeline has no issued facade intent" }
                val ready = Timeline(value.epoch, value.sourceBaseSeconds, value.resumeUptimeMillis, TimelineAuthority.SILENT_MONOTONIC)
                timeline = ready
                updateState(State.ARMED, value.epoch)
                dispatchEpoch(value.epoch) {
                    if (pendingPause.get() == null && backend.silentPostroll?.serial == value.serial &&
                        (state == State.ARMED || state == State.PLAYING || state == State.COMPLETED)) onTimelineReady(ready)
                }
            }
            override fun onSilentStarted(value: GuardedPcmAudioTrackPlayer.SilentTimeline) = current(value.epoch) {
                if (pendingPause.get() == null && backend.silentPostroll?.serial == value.serial)
                    updateState(State.PLAYING, value.epoch)
            }
            override fun onSilentFinished(value: GuardedPcmAudioTrackPlayer.SilentTimeline) = current(value.epoch) {
                if (pendingPause.get() != null || backend.silentPostroll?.serial != value.serial) return@current
                val accepted = requireNotNull(nativePlayIntents.remove(value.serial)) { "Silent completion has no accepted facade intent" }
                nativePlayIntents.keys.removeAll { it < value.serial }
                playIntent.compareAndSet(accepted, accepted.copy(play = false))
                issuedPlay = null; updateState(State.COMPLETED, value.epoch)
                dispatchEpoch(value.epoch) { onCompletion() }
                // FINISHED is the end of this same attempt; retry is an explicit new Activity run.
            }
            override fun onEventMapped(value: GuardedPcmAudioTrackPlayer.EventMapping) {
                if (released.get() || transport !== backend) return
                if (value.id == pendingPause.get()?.captureInputId) {
                    pauseMapping = value
                    main.removeCallbacks(settlePause); main.post(settlePause)
                } else if (value.id in inputIds) {
                    inputMappings[value.id] = value
                    listener.onInputAvailable(value.id) // Already main; avoid another worker/main latency hop.
                }
            }
            override fun onInterrupted(value: GuardedPcmAudioTrackPlayer.Interruption) {
                if (!released.get() && transport === backend) {
                    retainedInterruption = value
                    val display = interruptionDisplaySeconds()
                    val snapshot = backend.snapshot
                    // Capture a deliberately small allowlist. Never serialize source metadata,
                    // paths, exception messages, or Snapshot.firstWritePrefixHex (audio bytes).
                    val record = AudioInterruptionDiagnostics.record(value, display, snapshot)
                    // Queue outside the native guard and main looper, also when invalidation
                    // already won its CAS. Diagnostics must not break playback/release.
                    worker.post { runCatching { AudioInterruptionDiagnostics.append(appContext.filesDir, record) } }
                    if (value.requiresRestart) invalidateAttempt(AttemptBreak.AUDIO_INTERRUPTED) else reportRecoverableGlitch(display)
                }
            }
            override fun onError(message: String) = current {
                val unavailable = backend.outputNegotiation.status == GuardedPcmAudioTrackPlayer.OutputNegotiationStatus.UNAVAILABLE
                fail(if (unavailable) appContext.getString(R.string.audio_start_failed) else message)
            }
        }, terminalTailSeconds = terminalTailSeconds)
        transport = backend
        backend.prepare()
    }
    private fun maybePlay() {
        val intent = playIntent.get()
        if (!intent.play || intent.serial == appliedPlaySerial || pendingPause.get() != null || released.get()) return
        if (state != State.READY && state != State.PAUSED && state != State.COMPLETED) return
        val backend = requireNotNull(transport)
        if (backend.silentPostroll != null) {
            val ack = backend.silentPauseAcknowledgement ?: return
            if (backend.silentPostroll?.status != GuardedPcmAudioTrackPlayer.SilentStatus.PAUSED) return
            if (playIntent.get() !== intent || released.get()) return
            val serial = backend.armSilentPostroll(ack.requestId, durationSeconds + terminalTailSeconds, intent.prerollMillis)
            if (serial == 0L) return // Keep latest resume intent until a real current ACK exists.
            appliedPlaySerial = intent.serial; issuedPlay = intent; nativePlayIntents[serial] = intent
            updateState(State.PRIMING, backend.activeInputEpoch)
            return
        }
        if (state == State.COMPLETED) {
            // Position first so no old completion/timeline can be rebound to the new intent.
            timeline = null; frozenSeconds = 0.0
            updateState(State.SEEKING)
            pendingBackendSeekId = backend.seekToFrame(0)
            return
        }
        if (backend.state != GuardedPcmAudioTrackPlayer.State.READY && backend.state != GuardedPcmAudioTrackPlayer.State.PAUSED) return
        if (!focusHeld) focusHeld = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!focusHeld) {
            cancelPlay(); updateState(State.PAUSED)
            dispatch { onInterrupted(appContext.getString(R.string.audio_busy)) }; return
        }
        if (playIntent.get() !== intent || released.get()) { abandonFocus(); return }
        appliedPlaySerial = intent.serial
        issuedPlay = intent
        updateState(State.PRIMING, backend.snapshot.epoch)
        val serial = if (intent.prerollMillis > 0) backend.arm(intent.prerollMillis) else backend.play()
        check(serial > 0) { "Playback attempt is closed" }
        nativePlayIntents[serial] = intent
    }
    private fun interruptPlayback(message: String) {
        if (released.get() || (!playIntent.get().play && state != State.PLAYING && state != State.ARMED && state != State.PRIMING)) return
        if (prepared != null && transport?.state == GuardedPcmAudioTrackPlayer.State.PLAYING)
            pauseAtEventTime(SystemClock.uptimeMillis()) else pause()
        dispatch { onInterrupted(message) }
    }
    private fun registerNoisy() {
        if (receiverRegistered) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33)
            appContext.registerReceiver(noisyReceiver, filter, null, worker, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(noisyReceiver, filter, null, worker)
        }
        receiverRegistered = true
        knownOutputs += audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.id }
        audioManager.registerAudioDeviceCallback(deviceCallback, worker)
        deviceCallbackRegistered = true
    }
    private fun cancelPlay() { playIntent.updateAndGet { PlayIntent(it.serial + 1, false, 0) } }
    /** Giving the focus up also ends a duck: no gain follows an abandoned request, so the next play would stay lowered. */
    private fun abandonFocus() {
        if (focusHeld) { focusHeld = false; audioManager.abandonAudioFocusRequest(focusRequest) }
        if (ducked) duck(false)
    }
    private fun updateState(value: State, epoch: Long? = null) {
        if (!released.get()) {
            state = value
            main.post {
                if (!released.get() && state == value && (epoch == null || transport?.snapshot?.epoch == epoch))
                    listener.onStateChanged(value)
            }
        }
    }
    private fun dispatch(action: Listener.() -> Unit) { main.post { if (!released.get()) listener.action() } }
    private fun dispatchEpoch(epoch: Long, action: Listener.() -> Unit) {
        main.post { if (!released.get() && state != State.ERROR && transport?.snapshot?.epoch == epoch) listener.action() }
    }
    private fun enqueue(action: () -> Unit) {
        if (!released.get()) worker.post {
            if (!released.get() && state != State.ERROR) try { action() } catch (problem: Exception) { fail(problem.message ?: appContext.getString(R.string.audio_prepare_failed)) }
        }
    }
    private fun fail(message: String) {
        if (released.get() || state == State.ERROR) return
        invalidAttempt.set(true); cancelPlay(); pendingPause.set(null); timeline = null; main.removeCallbacks(settlePause)
        transport?.pause(); abandonFocus(); updateState(State.ERROR); dispatch { onError(message) }
    }
    /** Queues complete native/IO shutdown; caller must await this before deleting Activity-owned PCM. */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        cancelPlay(); state = State.RELEASED; pendingPause.set(null); main.removeCallbacks(settlePause)
        inputIds.clear(); inputMappings.clear()
        worker.post {
            try {
                val backend = transport
                backend?.release()
                check(backend == null || backend.awaitReleased(6000)) { "PCM consumer did not finish release" }
                ownedPrepared?.close()
                ownedPrepared = null; prepared = null; transport = null
            } catch (problem: Throwable) { cleanupFailure.compareAndSet(null, problem) }
            finally {
                runCatching { abandonFocus() }.onFailure { cleanupFailure.compareAndSet(null, it) }
                if (receiverRegistered) runCatching { appContext.unregisterReceiver(noisyReceiver) }
                    .onFailure { cleanupFailure.compareAndSet(null, it) }
                if (deviceCallbackRegistered) runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
                deviceCallbackRegistered = false
                receiverRegistered = false; worker.removeCallbacksAndMessages(null); thread.quitSafely()
            }
        }
    }
    internal fun awaitReleased(timeoutMillis: Long): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(timeoutMillis > 0)
        thread.join(timeoutMillis)
        return !thread.isAlive && cleanupFailure.get() == null
    }
    private companion object {
        val ACTIVE_NATIVE_STATES = setOf(GuardedPcmAudioTrackPlayer.State.PRIMING,
            GuardedPcmAudioTrackPlayer.State.ARMED, GuardedPcmAudioTrackPlayer.State.PLAYING)
        /** Music level while another app plays a short sound. */
        const val DUCKED_VOLUME = .25f
        /** Outputs a player listens through; one connected mid-attempt changes the latency. */
        val LISTENING_OUTPUTS = setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_AUX_LINE, AudioDeviceInfo.TYPE_DOCK)
    }
}

/** The ring of the last attempts in `filesDir` (task 3.3); writing never breaks playback. */
internal object AttemptDiagnostics {
    private val lock = Any()

    fun append(directory: File, record: AttemptRecord) = synchronized(lock) {
        val file = AtomicFile(File(directory, AttemptLog.FILE_NAME))
        val old = runCatching { file.baseFile.takeIf { it.length() <= 64 * 1024 }?.let { String(file.readFully(), Charsets.UTF_8) } }.getOrNull()
        val bytes = AttemptLog.append(old, record).toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (problem: Throwable) { file.failWrite(output); throw problem }
    }
}

/** Three local interruption summaries, atomically replaced; never uploads anything. */
internal object AudioInterruptionDiagnostics {
    const val FILE_NAME = "audio-interruptions.json"
    private const val MAX_BYTES = 16 * 1024
    private val lock = Any()
    private val reasonCode = Regex("[a-z0-9_]{1,120}")

    fun record(value: GuardedPcmAudioTrackPlayer.Interruption, displaySeconds: Double,
        snapshot: GuardedPcmAudioTrackPlayer.Snapshot): JSONObject = JSONObject()
        .put("reason", value.reason.takeIf(reasonCode::matches) ?: "unclassified")
        .put("epoch", value.epoch).put("observedNanos", value.observedNanos)
        .put("displaySeconds", displaySeconds).put("requiresRestart", value.requiresRestart)
        .put("pendingCount", value.pendingIds.size).put("consumedHead", value.consumedHead)
        .put("underruns", value.underruns).put("clockKind", snapshot.clockKind.name)
        .put("health", snapshot.health.name).put("writtenFrames", snapshot.writtenFrames)
        .put("nativeBufferFrames", snapshot.nativeBufferFrames)
        .put("revalidationCount", snapshot.revalidationCount)
        .put("lastVerifiedTimestampNanos", snapshot.lastVerifiedTimestampNanos)
        .put("rawTimestampObservedNanos", snapshot.rawTimestampObservedNanos ?: JSONObject.NULL)
        .put("rawTimestampNanos", snapshot.rawTimestampNanos ?: JSONObject.NULL)
        .put("rawTimestampFrame", snapshot.rawTimestampFrame ?: JSONObject.NULL)
        .put("lastHeadGapNanos", snapshot.lastHeadGapNanos ?: JSONObject.NULL)
        .put("lastRevalidationGapNanos", snapshot.lastRevalidationGapNanos ?: JSONObject.NULL)

    fun append(directory: File, record: JSONObject) = synchronized(lock) {
        val file = AtomicFile(File(directory, FILE_NAME))
        val old = runCatching {
            file.openRead().use { input ->
                val bytes = ByteArray(MAX_BYTES + 1)
                var count = 0
                while (count < bytes.size) {
                    val read = input.read(bytes, count, bytes.size - count)
                    if (read < 0) break
                    count += read
                }
                check(count <= MAX_BYTES)
                JSONArray(String(bytes, 0, count, Charsets.UTF_8))
            }
        }.getOrElse { JSONArray() }
        val records = JSONArray()
        for (i in max(0, old.length() - 2) until old.length()) records.put(old.getJSONObject(i))
        records.put(record)
        val bytes = records.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size <= MAX_BYTES)
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (problem: Throwable) { file.failWrite(output); throw problem }
    }
}
