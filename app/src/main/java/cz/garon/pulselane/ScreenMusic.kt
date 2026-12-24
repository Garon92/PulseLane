package cz.garon.pulselane

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File

/** One foreground player owns either the menu theme or an excerpt of the selected file. */
internal class ScreenMusic(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var player: MediaPlayer? = null
    private var sourceFile: File? = null
    private var requestedCue = 0
    private var excerptVolume = .4f
    private var focus: AudioFocusRequest? = null
    private var hasFocus = false
    private var registered = false
    private var prepared = false
    private var seeking = false
    private var start = 0
    private var end = 0
    private var fadeStart = 0L

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = stop()
    }

    private val envelope = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (!prepared || !hasFocus || seeking) return
            runCatching {
                val remaining = if (p.isLooping) Int.MAX_VALUE else end - p.currentPosition
                if (remaining <= 25) {
                    seekToCue(p)
                } else {
                    val elapsed = SystemClock.uptimeMillis() - fadeStart
                    val fraction = minOf(elapsed / 650f, remaining / 320f).coerceIn(0f, 1f)
                    val gain = (if (sourceFile == null) .32f else excerptVolume) * fraction * fraction * (3 - 2 * fraction)
                    p.setVolume(gain, gain)
                    when {
                        fraction < 1f -> handler.postDelayed(this, 32)
                        !p.isLooping -> handler.postDelayed(this, (remaining - 320).toLong().coerceIn(25, 500))
                    }
                }
            }.onFailure { stop() }
        }
    }

    private var bounds: cz.garon.pulselane.core.SongWindow? = null

    fun play(source: File? = null, cueSeconds: Double = 0.0, trackGain: Double = 1.0, recap: Boolean = false,
             window: cz.garon.pulselane.core.SongWindow? = null) {
        val volume = (trackGain * (if (recap) .25 else .40)).toFloat().coerceIn(0f, 1f)
        val cue = (cueSeconds * 1000).toInt()
        if (player != null && source == sourceFile && cue == requestedCue && volume == excerptVolume && bounds == window) return
        stop()
        val p = MediaPlayer()
        player = p
        sourceFile = source
        bounds = window
        requestedCue = cue
        excerptVolume = volume
        runCatching {
            p.setAudioAttributes(attributes)
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener({ change ->
                    if (player === p) when (change) {
                        AudioManager.AUDIOFOCUS_GAIN -> { hasFocus = true; begin(p) }
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                            hasFocus = false
                            handler.removeCallbacks(envelope)
                            if (prepared && p.isPlaying) p.pause()
                        }
                        AudioManager.AUDIOFOCUS_LOSS -> stop()
                    }
                }, handler).build()
            if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { stop(); return }
            focus = request
            hasFocus = true
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(noisy, filter, Context.RECEIVER_NOT_EXPORTED)
            else { @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(noisy, filter) }
            registered = true
            if (source == null) context.resources.openRawResourceFd(R.raw.menu_theme).use {
                p.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            } else p.setDataSource(source.path)
            p.setVolume(0f, 0f)
            p.setOnErrorListener { _, _, _ -> if (player === p) stop(); true }
            p.setOnSeekCompleteListener {
                if (player === p && seeking) {
                    seeking = false
                    begin(p)
                }
            }
            p.setOnPreparedListener {
                if (player === p) runCatching {
                    prepared = true
                    val duration = p.duration
                    val first = ((window?.start ?: 0.0) * 1000).toInt().coerceIn(0, duration)
                    val last = (window?.let { (it.end * 1000).toInt() } ?: duration).coerceIn(first, duration)
                    start = cue.coerceIn(first, (last - EXCERPT_MS).coerceAtLeast(first))
                    end = (start + EXCERPT_MS).coerceAtMost(last)
                    p.isLooping = source == null || window == null && duration <= EXCERPT_MS
                    if (start > 0) seekToCue(p) else begin(p)
                }.onFailure { stop() }
            }
            p.setOnCompletionListener { if (player === p && !p.isLooping && !seeking) seekToCue(p) }
            p.prepareAsync()
        }.onFailure { stop() }
    }

    private fun seekToCue(p: MediaPlayer) {
        seeking = true
        p.setVolume(0f, 0f)
        if (p.isPlaying) p.pause()
        p.seekTo(start.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    private fun begin(p: MediaPlayer) {
        if (!hasFocus || !prepared || seeking || p.isPlaying) return
        p.setVolume(0f, 0f)
        p.start()
        fadeStart = SystemClock.uptimeMillis()
        handler.removeCallbacks(envelope)
        handler.post(envelope)
    }

    fun stop() {
        handler.removeCallbacks(envelope)
        val old = player
        player = null
        sourceFile = null
        prepared = false
        seeking = false
        hasFocus = false
        old?.release()
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        if (registered) { context.unregisterReceiver(noisy); registered = false }
    }

    private companion object { const val EXCERPT_MS = 14_000 }
}
