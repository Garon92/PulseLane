package cz.garon.pulselane

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import cz.garon.pulselane.core.AttemptLog
import cz.garon.pulselane.core.AutoPlay
import cz.garon.pulselane.core.AttemptRecord
import cz.garon.pulselane.core.CalibrationHint
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.DisplayLead
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.HitEvent
import cz.garon.pulselane.core.Judgement
import cz.garon.pulselane.core.Medal
import cz.garon.pulselane.core.SongWindow
import cz.garon.pulselane.core.SpotLog
import cz.garon.pulselane.core.StagePractice
import cz.garon.pulselane.core.SyncOffsets
import cz.garon.pulselane.core.TapGame
import cz.garon.pulselane.core.TimingLog
import cz.garon.pulselane.core.TimingRecord
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Full-song play, pause and results. All scoring uses transport time, never render frame counts. */
class GameActivity : Activity(), Choreographer.FrameCallback {
    private enum class Mode { LOADING, COUNTDOWN, REWINDING, PLAYING, PAUSED, RESULTS, ERROR }
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var root: FrameLayout
    private lateinit var field: GameView
    private lateinit var scoreLabel: TextView
    private lateinit var comboLabel: TextView
    private lateinit var stageRing: StageRing
    private lateinit var multiplierBar: MeterBar
    private lateinit var compatibilityLabel: TextView
    private lateinit var overlay: FrameLayout
    private lateinit var pauseButton: Button
    private var countdownLabel: TextView? = null
    private var chart: Chart? = null
    private var sourceChart: Chart? = null
    private var previousBest: cz.garon.pulselane.core.PreviousBest? = null
    private var rewindUntil: Double? = null
    private var rewindGameInputStart: Double? = null
    private var rewindStoppedAt: Double? = null
    private var rewindFromEpoch = -1L
    private var rewindAnimationStarted = 0L
    private var rewindAnimationFrom = 0.0
    private var rewindAnimationTo = 0.0
    private var fieldTime = -3.0
    private var scoredFrom = Double.NEGATIVE_INFINITY
    private var songTitle = ""
    private var audioFile: File? = null
    private var game: HoldGame? = null
    private var player: GameAudioPlayer? = null
    @Volatile private var preparedPcm: PlayablePcmAudioFile? = null
    @Volatile private var stream: StreamingSongAudio? = null
    private var compatibilityMono = false
    private val retiredPlayers = mutableListOf<GameAudioPlayer>() // Main only; captured for final joined cleanup.
    @Volatile internal var pcmCleanupFailure: Throwable? = null
        private set
    private var mode = Mode.LOADING
    private var foreground = false
    private var windowFocused = false
    @Volatile private var alive = true
    private var frameScheduled = false
    /**
     * Task 8.5: the scoring watermark's step, one object for every frame instead of a new lambda and counter each time. The
     * player runs it at once, under its own lock, on this thread.
     */
    private val watermarkStep = object : (Double) -> Unit {
        var session: HoldGame? = null
        var misses = 0
        override fun invoke(safeSource: Double) {
            val active = session ?: return
            // The end of a hold whose head was missed is no new mistake to show (scoring v6).
            val before = active.shownMissCount
            active.advance(safeSource - judgeSeconds)
            misses = active.shownMissCount - before
        }
    }
    /** Task 8.5: the API 33+ vsync callback, kept untyped so older systems never load its class. */
    private var vsync: Any? = null
    private var countdownEnd = 0L
    private var countdownFromStart = true
    private var awaitingPlay = false
    private var endedAt = 0L
    private var pausedPostRoll = 0L
    private var pausedAt = 0L
    private var pauseRequestId = 0L
    private var resumeAfterPause = false
    private var inputSegmentStart = 0L
    private data class PendingLaneInput(val touch: TileTouch, val eventMillis: Long, val epoch: Long, val receivedMillis: Long)
    private val pendingLaneInputs = linkedMapOf<Long, PendingLaneInput>()
    private val main = Handler(Looper.getMainLooper())
    private val inputPump = Runnable { drainLaneInputs() }
    private var needsFreshStart = false
    /**
     * The results on screen and what reached them later (the record line, the furthest attempt, an accepted hint), so a turned
     * or resized screen gets them built again for its shape instead of the old shape squeezed into it.
     */
    private class Recap(val result: cz.garon.pulselane.core.GameResult, val failure: String?,
                        val progress: cz.garon.pulselane.core.AttemptProgress?, val hint: CalibrationHint.Suggestion?) {
        var view: RecapView? = null
        var record: CharSequence? = null
        var newRecord = false
        var best: CharSequence? = null
        var hintAccepted = false
    }
    private var recap: Recap? = null
    /** The pause panel's message and kind, to build it again for a new screen shape. */
    private var pausePanel: Pair<String?, Boolean>? = null
    /** The screen shape (orientation and size in dp) the results or the pause panel were built for. */
    private var panelShape: Triple<Int, Int, Int>? = null
    private var postRollResumed = false
    private var runNumber = 0
    // The run whose countdown started an attempt, and the run already written to the attempt log (task 3.3).
    private var openRun = 0
    private var loggedRun = 0
    // Signed timing errors of this attempt's taps and hold starts, for the calibration suggestion (task 3.5).
    private val timingErrors = mutableListOf<Double>()
    // The song's earlier attempts, read while it loads.
    private var previousTiming = emptyList<TimingRecord>()
    // The last judgement of this attempt and the "Tohle místo nesedí" link (task 3.6).
    private var lastJudgement: Judgement? = null
    private val spotActions = SpotActions(::markSpot, ::shareSpots)
    // Task 8.11: notes are drawn with the output's audio offset and touches judged with it plus the shared input offset.
    private var sync = SyncOffsets(emptyMap(), 0, 0)
    private var output = SyncSettings.SPEAKER
    /** Task 8.12: the countdown's words, read once (the countdown is set every frame). */
    private val holdText by lazy { getString(R.string.countdown_hold) }
    private val playText by lazy { getString(R.string.countdown_play) }
    private var drawSeconds = 0.0
    private var judgeSeconds = 0.0
    private var lastHudAt = 0L
    private var lastScore = -1
    private var lastMultiplier = -1
    private var lastCombo = -1
    private var lastStage = -1
    private var restored = false
    private val reprise by lazy { ScreenMusic(this) }
    private val sleeveStore get() = (application as PulseApplication).sleeves
    private lateinit var sleeve: SongSleeve
    private var strict = true
    /** Watch mode: the game plays the map itself with two thumbs, nothing is saved. */
    private var watching = false
    private var watchTouches: List<AutoPlay.Touch>? = null
    private var watchNext = 0
    /** Practice of one stage: that stage alone after a run-up; nothing is saved. */
    private var practiceStage = -1
    private var practice: StagePractice.Practice? = null
    /** The part of the recording that plays: a practice's window, or the map's (silence trimmed at the edges). */
    private val playWindow: SongWindow? get() = practice?.window ?: sourceChart?.window
    private val savesNothing get() = watching || practiceStage >= 0
    /**
     * A practice shows the whole song's stages (ring, pause panel) at its place in the song: that map, the shift, and the
     * practised stage's start, which the run-up of music before it does not go below.
     */
    private var stagesChart: Chart? = null
    private var stagesOffset = 0.0
    private var stagesFloor = Double.NEGATIVE_INFINITY
    /**
     * Review of 30. 11. 2026: the play/pause button of earbuds or a headset pauses the game and plays on from the pause,
     * instead of starting another music app. Wired and USB buttons reach the window, Bluetooth ones this media session.
     */
    private var mediaSession: MediaSession? = null

    /** Read on the UI thread. Countdown/pre-roll is excluded; the audio clock must have advanced. */
    internal val playbackActive: Boolean
        get() = foreground && windowFocused && mode == Mode.PLAYING && player?.state == GameAudioPlayer.State.PLAYING &&
            (player?.positionSeconds() ?: 0.0) > 0.0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The volume keys set the music's volume, also in a countdown or a pause when nothing sounds (review of 30. 11. 2026).
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        mediaSession = runCatching {
            MediaSession(this, "PulseLane").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() = playByButton()
                    override fun onPause() = pauseByButton()
                    override fun onStop() = pauseByButton()
                })
            }
        }.getOrNull()
        mediaState(playing = true)
        watching = intent.getBooleanExtra(EXTRA_WATCH, false)
        practiceStage = intent.getIntExtra(EXTRA_PRACTICE_STAGE, -1)
        strict = !watching && practiceStage < 0 && getSharedPreferences("settings", MODE_PRIVATE).getBoolean(STRICT_RUN, STRICT_RUN_DEFAULT)
        restored = savedInstanceState != null
        sync = SyncSettings.read(this)
        refreshSync()
        buildUi()
        hideSystemBars()
        preferHighestRefreshRate()
        overlay.visibility = View.GONE
        val songId = intent.getStringExtra(EXTRA_SONG_ID)
        val expectedMapSetId = intent.getStringExtra(EXTRA_MAP_SET_ID)
        val app = application as PulseApplication
        val selected = app.launchSelection?.takeIf { it.song.id == songId && it.song.activeMapSetId == expectedMapSetId }
        app.launchSelection = null
        val level = runCatching { Difficulty.valueOf(intent.getStringExtra(EXTRA_DIFFICULTY) ?: "NORMAL") }.getOrDefault(Difficulty.NORMAL)
        worker.execute {
            try {
                requireNotNull(songId) { getString(R.string.game_no_song) }
                val repository = SongRepository(applicationContext)
                val song = selected?.song ?: repository.get(songId, expectedMapSetId)
                val timing = repository.timing(songId)
                val loaded = requireNotNull(song.charts[level]) { getString(R.string.game_map_missing) }
                require(loaded.notes.isNotEmpty()) { getString(R.string.game_map_empty) }
                val source = repository.audioFile(songId)
                val art = selected?.sleeve ?: sleeveStore.read(song, source)
                if (selected == null) sleeveStore.warm(art)
                val index = song.playbackMetadata?.let { metadata ->
                    PlaybackIndex.parse(metadata) ?: PlaybackIndex.parse(repository.ensurePlayback(song) { !alive }.playbackMetadata)
                }
                // A restored activity can precede the library migration after an app update.
                if (index != null) {
                    stream = StreamingSongAudio(source, cacheDir, index)
                    compatibilityMono = index.mode == PcmPreparationMode.COMPATIBILITY_MONO_V1
                } else {
                    preparedPcm = PlayablePcmDecoder.prepare(source, cacheDir) { !alive }
                    compatibilityMono = preparedPcm?.preparationMode == PcmPreparationMode.COMPATIBILITY_MONO_V1
                }
                val duration = stream?.durationSeconds ?: requireNotNull(preparedPcm).durationSeconds
                require(abs(duration - loaded.durationSeconds) <= 1.0 / AudioDecoder.SAMPLE_RATE + 1e-9) {
                    getString(R.string.game_audio_length)
                }
                ui {
                    // Loading may complete after onPause; retain that interruption
                    // even though beginRun creates a fresh transport in LOADING.
                    val interrupted = mode == Mode.PAUSED
                    sourceChart = loaded
                    previousBest = song.previousBests[level]
                    previousTiming = timing
                    if (practiceStage >= 0) practice = StagePractice.of(loaded, practiceStage) ?: run {
                        showError(getString(R.string.practice_unavailable)); return@ui
                    }
                    chart = practice?.chart ?: loaded.window?.project(loaded) ?: loaded
                    stagesChart = practice?.let { loaded.window?.project(loaded) ?: loaded }
                    stagesOffset = practice?.let { it.window.start - (loaded.window?.start ?: 0.0) } ?: 0.0
                    stagesFloor = practice?.let { p -> stagesChart?.stages?.firstOrNull { it.index == p.stage }?.startSeconds } ?: Double.NEGATIVE_INFINITY
                    sleeve = art; songTitle = art.title; audioFile = source
                    beginRun()
                    if (interrupted) pauseGame()
                }
            } catch (error: Exception) { ui { showError(error.message ?: getString(R.string.game_open_failed)) } }
        }
    }

    private fun buildUi() {
        window.statusBarColor = MainActivity.BG; window.navigationBarColor = MainActivity.BG
        // The lanes keep the bars' space even while the bars are hidden, so nothing moves when a swipe shows them (task 3.1).
        if (android.os.Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        root = FrameLayout(this).apply { setBackgroundColor(MainActivity.BG) }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = if (android.os.Build.VERSION.SDK_INT >= 30) insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()) else null
            @Suppress("DEPRECATION")
            view.setPadding(bars?.left ?: insets.systemWindowInsetLeft, bars?.top ?: insets.systemWindowInsetTop, bars?.right ?: insets.systemWindowInsetRight, bars?.bottom ?: insets.systemWindowInsetBottom)
            insets
        }
        setContentView(root)
        val page = column()
        root.addView(page, FrameLayout.LayoutParams(-1, -1))
        val hud = column().apply { setPadding(dp(14), dp(5), dp(14), dp(5)) }
        val top = FrameLayout(this)
        pauseButton = button("Ⅱ", false).apply {
            id = R.id.game_pause; contentDescription = getString(R.string.game_pause); textSize = AppLook.Type.ICON.toFloat()
            StageStyle.button(this, MainActivity.CARD, MainActivity.WHITE, outline = true)
            setOnClickListener { pauseGame() }
        }
        top.addView(pauseButton, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL))
        // Task 8.6: one cluster in the middle: the stage as a ring, the score, the multiplier and how far it has come. The
        // texts have fixed boxes, so a hit only redraws them and never lays the bar out again.
        val cluster = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        stageRing = StageRing(this).apply { id = R.id.game_stage }
        cluster.addView(stageRing, LinearLayout.LayoutParams(dp(56), dp(56)))
        val figures = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        scoreLabel = label("0", AppLook.Type.SCORE, MainActivity.WHITE, true).apply {
            id = R.id.game_score; includeFontPadding = false; gravity = Gravity.CENTER; maxLines = 1
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
            letterSpacing = .015f
            setAutoSizeTextTypeUniformWithConfiguration(12, 32, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        figures.addView(scoreLabel, LinearLayout.LayoutParams(-1, dp(40)))
        comboLabel = label(getString(R.string.hud_combo, "1", "0"), AppLook.Type.BODY, AppLook.Palette.LIME, true).apply {
            id = R.id.game_combo; gravity = Gravity.CENTER; maxLines = 1; setLineSpacing(0f, 1f)
            includeFontPadding = false
            setAutoSizeTextTypeUniformWithConfiguration(9, AppLook.Type.BODY, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        figures.addView(comboLabel, LinearLayout.LayoutParams(-1, dp(20)))
        multiplierBar = MeterBar(this)
        figures.addView(multiplierBar, LinearLayout.LayoutParams(dp(120), dp(5)).apply { topMargin = dp(5) })
        // Only the figures can shrink on narrow windows. Equal space on both sides keeps the score centred.
        cluster.addView(figures, LinearLayout.LayoutParams(dp(176), -2, 1f))
        cluster.addView(View(this), LinearLayout.LayoutParams(dp(56), 1))
        top.addView(cluster, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        hud.addView(top, LinearLayout.LayoutParams(-1, dp(84)))
        if (savesNothing) {
            hud.addView(label(unsavedText(), AppLook.Type.NOTE, MainActivity.ACCENT, true).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                setAutoSizeTextTypeUniformWithConfiguration(8, AppLook.Type.NOTE, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }, LinearLayout.LayoutParams(-1, dp(20)))
        }
        compatibilityLabel = label(getString(R.string.game_mono), AppLook.Type.KICKER, MainActivity.MUTED).apply {
            gravity = Gravity.CENTER; visibility = View.GONE
        }
        hud.addView(compatibilityLabel)
        page.addView(hud)
        field = GameView(this).apply {
            id = R.id.game_field
            onTouchTile = ::handleTile
            inputSeconds = judgeSeconds - drawSeconds
        }
        page.addView(field, LinearLayout.LayoutParams(-1, 0, 1f).apply { bottomMargin = dp(10) })
        overlay = FrameLayout(this).apply { setBackgroundColor(AppLook.Overlay.LOADING); isClickable = true }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
    }

    private fun handleTile(touch: TileTouch, eventMillis: Long) {
        if (watching) return // The thumbs of watch mode play alone.
        val session = game ?: return
        if (session.isFrozen && mode == Mode.COUNTDOWN) {
            when (touch.kind) {
                TouchKind.DOWN -> session.regrip(touch.finger, touch.lane, session.inputSegment)
                TouchKind.LEAVE, TouchKind.UP, TouchKind.CANCEL -> session.releaseRegrip(touch.finger, session.inputSegment)
                TouchKind.SWIPE -> Unit
            }
            return
        }
        if (!foreground || !windowFocused || (mode != Mode.COUNTDOWN && mode != Mode.PLAYING)) return
        val audio = player ?: return
        if (audio.attemptInvalid) { showInterrupted(audio.attemptBreak ?: AttemptBreak.UNKNOWN); return }
        // Task 8.10: the glitch's pause is on its way and this transport's clock is closed; a touch now is not judged.
        if (audio.recoverableGlitch) return
        val epoch = audio.inputEpoch
        if (epoch < 0) return
        // A completed silent tail still needs a delivery/publish drain. New taps after
        // its proven end must not invalidate the already played attempt. This checks
        // the original event timestamp, independently of the last rendered input flag.
        if (audio.isAfterSilentInputEnd(eventMillis, epoch)) return
        if (pendingLaneInputs.size >= 32) {
            audio.invalidateAttempt(AttemptBreak.INPUTS_LATE); return
        }
        val id = audio.requestInput(eventMillis, epoch)
        if (id == 0L) { showInterrupted(AttemptBreak.INPUT_REQUEST_FAILED); return }
        pendingLaneInputs[id] = PendingLaneInput(touch, eventMillis, epoch, SystemClock.uptimeMillis())
        main.removeCallbacks(inputPump); main.post(inputPump)
    }

    /** Main-only irreversible hit mutation; a preview/mapping alone never changes score. */
    private fun drainLaneInputs() {
        main.removeCallbacks(inputPump)
        val audio = player ?: return
        if (!alive || mode == Mode.RESULTS || mode == Mode.ERROR) return
        if (audio.attemptInvalid) { showInterrupted(audio.attemptBreak ?: AttemptBreak.UNKNOWN); return }
        val now = SystemClock.uptimeMillis()
        // Task 8.5: no sorting, and so no garbage, on the frames without a waiting touch.
        val waiting = if (pendingLaneInputs.isEmpty()) emptyList() else pendingLaneInputs.entries.sortedWith(compareBy({ it.value.eventMillis }, { it.key }))
        for ((id, input) in waiting) {
            val mapping = audio.inputOutcome(id)
            if (mapping == null && now - input.receivedMillis > 250) {
                audio.invalidateAttempt(AttemptBreak.INPUT_CLOCK_LATE); return
            }
            if (mapping == null) break
            if (mapping.epoch == input.epoch && mapping.status == GuardedPcmAudioTrackPlayer.EventStatus.AFTER_SEGMENT_END &&
                audio.discardAfterSegmentEnd(id)) {
                pendingLaneInputs.remove(id) // Proven end no-op, not a stray; older ids retain their fences.
                continue
            }
            if (mapping.epoch != input.epoch || mapping.status != GuardedPcmAudioTrackPlayer.EventStatus.MAPPED) {
                // Task 8.10: a recoverable glitch answers every waiting touch "interrupted" before the glitch itself is
                // reported. Its pause drops these touches (recoverAudio); they are no reason to end the attempt.
                if (audio.recoverableGlitch) return
                audio.invalidateAttempt(AttemptBreak.INPUT_CLOCK_MISMATCH); return
            }
            val session = game ?: return
            val touch = input.touch
            val oldMiss = session.missCount
            val oldStray = session.strayTapCount
            val wasHeld = touch.target in 0 until session.totalNotes && session.isHoldViable(touch.target)
            var hit: HitEvent? = null
            var touchedAt = Double.NaN
            val decision = audio.commitInput(id) { sourceSeconds ->
                if (sourceSeconds < scoredFrom) return@commitInput
                val time = sourceSeconds - judgeSeconds
                touchedAt = time
                val segment = session.inputSegment
                when (touch.kind) {
                    TouchKind.DOWN -> hit = session.down(touch.finger, touch.lane, time, segment, touch.target)
                    TouchKind.SWIPE -> hit = session.swipe(touch.finger, requireNotNull(touch.direction), time, segment)
                    TouchKind.LEAVE -> session.move(touch.finger, false, time, segment)
                    TouchKind.UP -> session.up(touch.finger, time, segment)
                    TouchKind.CANCEL -> session.cancel(touch.finger, time, segment)
                }
            }
            when (decision) {
                GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED -> {
                    pendingLaneInputs.remove(id)
                    // Arrows report their stroke start; only taps and hold starts measure the player's timing.
                    hit?.takeIf { touch.kind == TouchKind.DOWN && it.judgement != Judgement.MISS }?.let { timingErrors += it.deltaSeconds }
                    val stray = session.strayTapCount > oldStray
                    val missed = session.missCount > oldMiss
                    hit?.let { lastJudgement = it.judgement } ?: run { if (missed) lastJudgement = Judgement.MISS }
                    val broken = wasHeld && !session.isHoldViable(touch.target)
                    if (hit != null || stray) field.showHit(hit, touch.lane,
                        if (touch.kind == TouchKind.SWIPE && hit?.judgement == Judgement.MISS) getString(R.string.miss_arrow) else "")
                    else if (broken) field.showHit(HitEvent(touch.target, touch.lane, Judgement.GREAT, 0.0), reason = getString(R.string.hold_released), holdTail = true)
                    else if (missed) field.showMiss(touch.target, touch.lane, getString(R.string.miss_swipe))
                    if (strict && (missed || stray)) { failRun(touchedAt); return }
                }
                GuardedPcmAudioTrackPlayer.CommitDecision.WAITING -> break
                // The same for a touch mapped just before the glitch: the closed transport refuses its commit.
                else -> { if (!audio.recoverableGlitch) audio.invalidateAttempt(AttemptBreak.INPUT_COMMIT_FAILED); return }
            }
        }
        if (pendingLaneInputs.isNotEmpty()) main.postDelayed(inputPump, 5)
        else if (mode == Mode.PAUSED && resumeAfterPause && pauseRequestId == 0L) resumePausedRun()
    }

    /** The attempt cannot continue; the panel shows why, with the reason's code (task 3.3). */
    private fun showInterrupted(reason: AttemptBreak, message: String = getString(reason.message)) {
        if (!alive || mode == Mode.RESULTS || mode == Mode.ERROR) return
        logAttempt(AttemptRecord.Outcome.INTERRUPTED, reason.code)
        val figures = runCatching { player?.attemptRecord(AttemptRecord.Outcome.INTERRUPTED, reason.code) }.getOrNull()
        needsFreshStart = true; resumeAfterPause = false; pauseRequestId = 0; awaitingPlay = false
        mode = Mode.PAUSED; field.acceptsInput = false
        pendingLaneInputs.clear(); main.removeCallbacks(inputPump); stopFrames()
        attemptWindow(playing = false)
        showPausePanel(reason.panelText(this, message) + figuresText(figures), interrupted = true)
        // No finish()/result publication: previously committed feedback is not a valid score/PB.
    }

    private fun beginRun() {
        if (chart == null) { if (mode == Mode.PAUSED) continueLoading(); return }
        recap = null; pausePanel = null
        logAttempt(AttemptRecord.Outcome.RESTARTED)
        refreshSync()
        timingErrors.clear(); lastJudgement = null
        reprise.stop()
        val value = chart ?: return
        val pcm = SongPlayback(stream ?: preparedPcm?.asPlaybackSource() ?: return, playWindow)
        rewindUntil = null
        rewindGameInputStart = null
        rewindStoppedAt = null
        rewindAnimationStarted = 0L
        fieldTime = -3.0
        scoredFrom = Double.NEGATIVE_INFINITY
        runNumber++
        val thisRun = runNumber
        val previous = player
        previous?.release()
        if (previous != null) retiredPlayers += previous
        player = null
        main.removeCallbacks(inputPump)
        game = HoldGame(value)
        if (watching) {
            watchTouches = watchTouches ?: AutoPlay.touches(value) ?: run { showError(getString(R.string.watch_unplayable)); return }
            watchNext = 0
        }
        field.bind(value, requireNotNull(game)); field.acceptsInput = false
        endedAt = 0; pausedPostRoll = 0; pausedAt = 0; postRollResumed = false; pendingLaneInputs.clear()
        pauseRequestId = 0; resumeAfterPause = false
        lastScore = -1; lastCombo = -1; lastMultiplier = -1; lastStage = -1
        needsFreshStart = restored
        compatibilityLabel.visibility = if (compatibilityMono) View.VISIBLE else View.GONE
        updateHud(0.0, SystemClock.uptimeMillis())
        mode = Mode.LOADING
        overlay.removeAllViews(); overlay.visibility = View.GONE
        if (previous == null) {
            attachPlayer(thisRun, pcm)
            return
        }
        worker.execute {
            try {
                check(previous.awaitReleased(7000)) { getString(R.string.game_previous_playback) }
                ui {
                    retiredPlayers.remove(previous)
                    if (thisRun == runNumber) attachPlayer(thisRun, pcm)
                }
            } catch (problem: Exception) { ui { if (thisRun == runNumber) showError(problem.message ?: getString(R.string.game_playback_failed)) } }
        }
    }

    private fun attachPlayer(thisRun: Int, pcm: PcmPlaybackSource) {
        player = GameAudioPlayer(this, pcm, object : GameAudioPlayer.Listener {
            private fun current() = alive && thisRun == runNumber
            override fun onReady(durationSeconds: Double) {
                if (!current()) return
                if (mode == Mode.LOADING) {
                    if (restored) pauseGame(getString(R.string.game_restored))
                    else maybeStartInitialCountdown()
                } else if (mode == Mode.PAUSED && resumeAfterPause && foreground && windowFocused) resumePausedRun()
                restored = false
            }
            override fun onTimelineReady(timeline: GameAudioPlayer.Timeline) {
                if (!current() || mode != Mode.COUNTDOWN || !awaitingPlay) return
                if (!foreground || !windowFocused) { pauseGame(); return }
                // Diagnostic/compatibility value only; input and drawing use the native clock.
                countdownEnd = timeline.estimatedSourceStartUptimeMillis
                scheduleFrame()
            }
            override fun onStateChanged(state: GameAudioPlayer.State) {
                if (!current()) return
                if (state == GameAudioPlayer.State.PLAYING) {
                    if (!foreground || !windowFocused || mode != Mode.COUNTDOWN || !awaitingPlay) { player?.pause(); return }
                    if (rewindUntil == null) enterPlaying() else scheduleFrame()
                }
            }
            override fun onPauseSettled(acknowledgement: GameAudioPlayer.PauseAcknowledgement) {
                if (!current() || pauseRequestId != acknowledgement.requestId || mode != Mode.PAUSED) return
                if (player?.hasSilentPostroll == true)
                    pausedPostRoll = ((acknowledgement.actualSeconds - (player?.durationSeconds ?: acknowledgement.actualSeconds)) * 1000).roundToInt().toLong().coerceAtLeast(0L)
                pauseRequestId = 0L
                if (resumeAfterPause && foreground && windowFocused) resumePausedRun()
            }
            override fun onCompletion() {
                if (current() && pauseRequestId == 0L && mode != Mode.RESULTS && mode != Mode.ERROR) {
                    rememberCompletion()
                    // A blocked main thread can receive EOF before its PLAYING transition.
                    // Native completion proves that source crossed its boundary; preserve its
                    // real end anchor and flush accepted timestamped inputs before finishing.
                    if (mode == Mode.COUNTDOWN && awaitingPlay && foreground && windowFocused) enterPlaying()
                    if (mode == Mode.PLAYING) scheduleFrame()
                }
            }
            override fun onInputAvailable(id: Long) { if (current() && pendingLaneInputs.containsKey(id)) drainLaneInputs() }
            override fun onAttemptInvalidated(reason: AttemptBreak) { if (current()) showInterrupted(reason) }
            override fun onRecoverableGlitch(stoppedSeconds: Double) { if (current()) recoverAudio(stoppedSeconds) }
            override fun onError(message: String) { if (current()) showError(message) }
            override fun onInterrupted(message: String) { if (current() && mode != Mode.RESULTS) pauseGame(message) }
        }, tailSeconds(requireNotNull(game))).also { it.prepare() }
    }

    /**
     * How long the audio clock runs on after the song. The last arrow's stroke and the end of the run are both judged
     * later by the judging offset, and the clock stops at the end of this tail, so a tail shorter than the offset needs
     * never reaches the results. The output can change while this player lives: the largest offset of the settings
     * counts. Up to a quarter of a second of offset (the old single calibration's limit) it is half a second as before.
     */
    private fun tailSeconds(session: HoldGame): Double {
        val offset = maxOf(judgeSeconds, sync.maxJudgeSeconds())
        return maxOf(session.postrollSeconds(offset), TapGame.MISS_WINDOW_SECONDS + INPUT_DELIVERY_GRACE + offset + END_SPARE)
    }

    private fun maybeStartInitialCountdown() {
        // Preparation can finish before the first input-focus callback. Wait in
        // LOADING; a later focus gain must never resume an interrupted PAUSED run.
        if (alive && !restored && foreground && windowFocused && mode == Mode.LOADING &&
            player?.state == GameAudioPlayer.State.READY) { refreshSync(); startCountdown(true) }
    }

    private fun startCountdown(fromStart: Boolean = false) {
        if (!alive || !foreground || !windowFocused || chart == null || player == null) return
        check(pendingLaneInputs.isEmpty()) { "Accepted inputs must settle before a new countdown" }
        mode = Mode.COUNTDOWN; field.acceptsInput = false; awaitingPlay = true
        openRun = runNumber
        countdownFromStart = fromStart && endedAt == 0L
        countdownEnd = 0L
        overlay.removeAllViews(); overlay.setBackgroundColor(AppLook.Overlay.COUNTDOWN); overlay.visibility = View.VISIBLE; overlay.isClickable = false
        countdownLabel = label("…", AppLook.Type.COUNTDOWN, MainActivity.WHITE, true).apply { gravity = Gravity.CENTER }
        overlay.addView(countdownLabel, FrameLayout.LayoutParams(-1, -1))
        attemptWindow(playing = true)
        pauseButton.isEnabled = true
        mediaState(playing = true)
        // A resume in the silent half-second after the music has nothing to count down to (review of 30. 11. 2026).
        player?.arm(if (rewindUntil != null || player?.hasSilentPostroll == true) 120 else 3000)
        scheduleFrame()
    }

    /**
     * Task 8.10: a glitch of the source or the clock ended the audio player, not the attempt. The game pauses as a pause
     * would, a new player takes over, and "Pokračovat" replays from the pending notes after the countdown.
     */
    private fun recoverAudio(stoppedSeconds: Double) {
        if (!alive || mode == Mode.RESULTS || mode == Mode.ERROR) return
        val previous = player ?: return
        val pcm = SongPlayback(stream ?: preparedPcm?.asPlaybackSource() ?: return, playWindow)
        resumeAfterPause = false; pauseRequestId = 0L; awaitingPlay = false
        pendingLaneInputs.clear(); main.removeCallbacks(inputPump)
        if (mode != Mode.PAUSED) pausedAt = SystemClock.uptimeMillis()
        game?.clearFrozenRegrips()
        // A glitch in the silent lead-in before the music reports a negative time; a pause can only return to 0 or later.
        if (rewindStoppedAt == null) rewindStoppedAt = stoppedSeconds.coerceAtLeast(0.0)
        // Watch mode promises a perfect run: after a glitch it watches the map again from the start.
        if (watching) needsFreshStart = true
        mode = Mode.PAUSED; field.acceptsInput = false
        stopFrames(); attemptWindow(playing = false, attempt = true)
        showPausePanel(getString(R.string.audio_glitch), interrupted = false)
        runNumber++
        val thisRun = runNumber
        previous.release(); retiredPlayers += previous
        player = null
        worker.execute {
            try {
                check(previous.awaitReleased(7000)) { getString(R.string.game_previous_playback) }
                ui {
                    retiredPlayers.remove(previous)
                    if (thisRun == runNumber) attachPlayer(thisRun, pcm)
                }
            } catch (problem: Exception) { ui { if (thisRun == runNumber) showError(problem.message ?: getString(R.string.game_playback_failed)) } }
        }
    }

    private fun pauseGame(message: String? = null) {
        if (mode == Mode.RESULTS || mode == Mode.ERROR) return
        // Watch mode does not replay from a pause: its next attempt starts from the beginning.
        if (watching) needsFreshStart = true
        val now = SystemClock.uptimeMillis()
        resumeAfterPause = false
        rememberCompletion()
        pausedAt = now
        game?.clearFrozenRegrips()
        val audio = player
        // Keep every already admitted input. The facade captures this timestamp through the same
        // typed clock gate and only repositions after all older input ids have committed.
        if (pauseRequestId == 0L && audio != null &&
            (mode == Mode.PLAYING || (mode == Mode.COUNTDOWN && awaitingPlay)) &&
            (audio.state == GameAudioPlayer.State.PLAYING || audio.state == GameAudioPlayer.State.ARMED ||
                audio.state == GameAudioPlayer.State.COMPLETED || audio.hasSilentPostroll ||
                (audio.state == GameAudioPlayer.State.SEEKING && audio.pendingPauseRequestId != 0L))) {
            // The replay contains no scoreable input. A second pause returns to the already
            // confirmed boundary, even immediately after AudioTrack starts its new segment.
            pauseRequestId = rewindStoppedAt?.coerceAtLeast(0.0)?.let(audio::pauseAt) ?: audio.pauseAtEventTime(now)
            if (pauseRequestId == 0L) { showInterrupted(AttemptBreak.PAUSE_REQUEST_FAILED); return }
        } else audio?.pause()
        mode = Mode.PAUSED; field.acceptsInput = false; awaitingPlay = false
        stopFrames(); attemptWindow(playing = false, attempt = true)
        mediaState(playing = false)
        showPausePanel(message, interrupted = false)
    }

    /** What the media session tells the system: playing, so its button pauses, or paused, so it plays on. */
    private fun mediaState(playing: Boolean) {
        mediaSession?.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
            .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f).build())
    }
    private fun pauseByButton() { if (mode == Mode.PLAYING || mode == Mode.COUNTDOWN || mode == Mode.REWINDING) pauseGame() }
    private fun playByButton() { if (mode == Mode.PAUSED && !needsFreshStart) resumePausedRun() }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode !in MEDIA_BUTTONS) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> pauseByButton()
            KeyEvent.KEYCODE_MEDIA_PLAY -> playByButton()
            else -> if (mode == Mode.PAUSED) playByButton() else pauseByButton()
        }
        return true
    }
    // The release too, or the system hands it to another app's music.
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = keyCode in MEDIA_BUTTONS || super.onKeyUp(keyCode, event)

    private fun showPausePanel(message: String?, interrupted: Boolean) {
        pausePanel = message to interrupted
        panelShape = shapeOf(resources.configuration)
        overlay.removeAllViews()
        overlay.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        overlay.visibility = View.VISIBLE
        overlay.isClickable = true
        val position = (if (interrupted) player?.interruptionDisplaySeconds() ?: 0.0
            else rewindStoppedAt ?: player?.positionSeconds() ?: 0.0).coerceIn(0.0, chart?.durationSeconds ?: 0.0)
        val art = if (::sleeve.isInitialized) sleeve else null
        val stagesMap = stagesChart ?: chart
        val songPosition = maxOf(position + stagesOffset, stagesFloor).coerceIn(0.0, stagesMap?.durationSeconds ?: 0.0)
        overlay.addView(PausePanel(this, art, sleeveStore, stagesMap, songPosition,
            message, needsFreshStart, interrupted,
            ::resumePausedRun, ::beginRun, ::returnToLibrary, if (interrupted) ::shareDiagnostics else null,
            if (interrupted) null else spotActions,
            if (interrupted || needsFreshStart) null else pausePractice(position)), FrameLayout.LayoutParams(-1, -1))
    }

    /** A few output numbers for the interruption panel (task 3.3). */
    private fun figuresText(r: AttemptRecord?): String {
        if (r == null) return ""
        val parts = listOfNotNull(
            listOfNotNull(r.output, r.sampleRate?.let { "$it Hz" }).joinToString(", ").takeIf { it.isNotEmpty() },
            r.bufferFrames?.let { getString(R.string.figure_buffer, it.toString()) },
            r.lowestReserveFrames?.let { getString(R.string.figure_reserve, it.toString()) },
            r.longestWriteGapMs?.let { getString(R.string.figure_write_gap, it.toString()) },
            r.underruns?.let { getString(R.string.figure_underruns, it.toString()) },
        )
        return if (parts.isEmpty()) "" else "\n" + parts.joinToString("  ·  ")
    }

    /**
     * Sends the attempt log and the native interruption records as text through the system share sheet. Both are
     * written again from their parsed form, so only their short codes and numbers leave the phone (task 3.3).
     */
    private fun shareDiagnostics() {
        val directory = filesDir
        worker.execute {
            val attempts = runCatching { AttemptLog.write(AttemptLog.read(File(directory, AttemptLog.FILE_NAME).readText())) }.getOrNull()
            val native = runCatching { org.json.JSONArray(File(directory, AudioInterruptionDiagnostics.FILE_NAME).readText()).toString() }.getOrNull()
            val text = "{\"app\":\"PulseLane\",\"attemptLog\":${attempts ?: "null"},\"audioInterruptions\":${native ?: "null"}}"
            ui {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.diagnostics_subject)).putExtra(Intent.EXTRA_TEXT, text)
                runCatching { startActivity(Intent.createChooser(send, getString(R.string.pause_share_diagnostics))) }
            }
        }
    }

    /**
     * Pokračovat or Od začátku while the song still loads: back to loading, and the run starts once it is ready (review of
     * 30. 11. 2026: both buttons did nothing, and the pause panel came back when the song had loaded).
     */
    private fun continueLoading() {
        pausePanel = null; resumeAfterPause = false
        mode = Mode.LOADING
        overlay.removeAllViews(); overlay.visibility = View.GONE
    }

    private fun resumePausedRun() {
        if (!alive || !foreground || !windowFocused || mode != Mode.PAUSED) return
        if (chart == null) { continueLoading(); return }
        if (needsFreshStart) { beginRun(); return }
        if (pauseRequestId != 0L) { resumeAfterPause = true; return }
        if (pendingLaneInputs.isNotEmpty()) { resumeAfterPause = true; drainLaneInputs(); return }
        // Task 8.10: after an audio glitch the new player may still be preparing; it resumes as soon as it is ready.
        if (player == null) { resumeAfterPause = true; return }
        resumeAfterPause = false
        val session = game ?: return
        val audio = player ?: return
        val stopped = rewindStoppedAt ?: audio.positionSeconds().coerceAtLeast(0.0)
        if (!session.isFrozen) session.freezeContacts(stopped - judgeSeconds)
        // What was judged so far froze with the old offsets; the replay plays through the output that plays now.
        refreshSync()
        val gameInputStart = session.replayInputStart()
        val inputStart = gameInputStart + judgeSeconds
        val pendingHeadNeedsReplay = inputStart < stopped - 1e-9
        // Also from the recording's last frame, where a pause in the last milliseconds of the music lands: playing on from
        // there has no end of the music to wait for, and the run never reached its results (review of 30. 11. 2026).
        val ordinaryReplay = stopped >= .10 && !audio.hasSilentPostroll && endedAt == 0L
        if (ordinaryReplay || (stopped > 0.0 && pendingHeadNeedsReplay)) {
            // A head just below the line can still be pending at pause. Open the new
            // input segment before its full hit window, rather than dropping all input
            // until the old pause time has already passed that head again.
            rewindUntil = inputStart
            rewindGameInputStart = gameInputStart
            rewindStoppedAt = stopped
            rewindFromEpoch = audio.inputEpoch
            // An explicit replay for a pending final head replaces the completed
            // transport epoch too; an ordinary silent-tail resume still stays silent.
            endedAt = 0L
            pausedPostRoll = 0L
            postRollResumed = false
            val beat = 60.0 / (chart?.estimatedBpm ?: 100.0)
            val start = (requireNotNull(rewindUntil) - (3 * beat).coerceIn(1.35, 2.1)).coerceAtLeast(0.0)
            audio.seekTo(start)
            field.resetPendingTouchVisuals()
            // Only the visual cursor runs backwards. Keep PCM silent and input frozen
            // until every lane has visibly returned, then replay the actual audio.
            rewindAnimationFrom = fieldTime
            rewindAnimationTo = start - drawSeconds
            rewindAnimationStarted = SystemClock.uptimeMillis()
            mode = Mode.REWINDING
            awaitingPlay = false
            field.acceptsInput = false
            overlay.removeAllViews(); overlay.visibility = View.GONE
            attemptWindow(playing = true)
            scheduleFrame()
            return
        }
        startCountdown(stopped < .05)
    }

    private fun rememberCompletion() {
        if (endedAt > 0L || pauseRequestId != 0L || rewindStoppedAt != null) return
        val nativeEnd = player?.completionUptimeMillis?.takeIf { it > 0L } ?: return
        endedAt = nativeEnd
        // Original native EOF is evidence only. Silent continuation owns its new explicit source timeline.
    }

    /** Below API 33: the frame is expected on screen two refresh periods after its time (task 8.5). */
    override fun doFrame(frameTimeNanos: Long) {
        frame(DisplayLead.seconds(DisplayLead.shownNanos(frameTimeNanos, refreshHz()), System.nanoTime()))
    }

    /** API 33+: the system says when the frame will be on screen (task 8.5). */
    @android.annotation.TargetApi(33)
    private fun postVsync() {
        @Suppress("UNCHECKED_CAST")
        val callback = vsync as Choreographer.VsyncCallback? ?: Choreographer.VsyncCallback { data ->
            frame(DisplayLead.seconds(data.preferredFrameTimeline.expectedPresentationTimeNanos, System.nanoTime()))
        }.also { vsync = it }
        Choreographer.getInstance().postVsyncCallback(callback)
    }

    @android.annotation.TargetApi(33)
    private fun removeVsync() { (vsync as Choreographer.VsyncCallback?)?.let { Choreographer.getInstance().removeVsyncCallback(it) } }

    private fun refreshHz(): Float = window.decorView.display?.refreshRate ?: 60f

    /**
     * One frame; [lead] is the time until it is on screen. While the audio clock runs the field is drawn that much later, so
     * the notes stand where the music is when they are seen; scoring, misses and touch targets keep the audio time.
     */
    private fun frame(lead: Double) {
        frameScheduled = false
        // When the time drawn with the lead is on screen; touches map back from it (task 8.5).
        val shownAt = SystemClock.uptimeMillis() + lead * 1000
        if (!foreground || !windowFocused || !alive) return
        val now = SystemClock.uptimeMillis()
        val activePlayer = player ?: return
        val activeChart = chart ?: return
        val activeGame = game ?: return
        if (activePlayer.attemptInvalid) { showInterrupted(activePlayer.attemptBreak ?: AttemptBreak.UNKNOWN); return }
        if (mode == Mode.REWINDING) {
            val progress = ((now - rewindAnimationStarted).toDouble() / REWIND_ANIMATION_MS).coerceIn(0.0, 1.0)
            val eased = progress * progress * (3.0 - 2.0 * progress)
            showFieldTime(rewindAnimationFrom + (rewindAnimationTo - rewindAnimationFrom) * eased)
            if (progress >= 1.0) startCountdown() else scheduleFrame()
            return
        }
        if (mode == Mode.COUNTDOWN) {
            val remaining = activePlayer.prerollRemainingSeconds()
            val sourceTime = activePlayer.positionSeconds()
            val resumeAt = rewindUntil
            if (resumeAt != null) {
                val timeline = activePlayer.timeline
                val running = timeline != null && timeline.epoch != rewindFromEpoch &&
                    activePlayer.state == GameAudioPlayer.State.PLAYING
                val left = if (running) (resumeAt - sourceTime).coerceAtLeast(0.0) else null
                field.acceptsInput = activeGame.hasRegrip
                if (running) showFieldTime(sourceTime - drawSeconds + lead, shownAt)
                countdownLabel?.text = if (activeGame.hasRegrip) holdText else
                    left?.let { ceil(it).toInt().coerceAtLeast(1).toString() } ?: "…"
                if (running && sourceTime >= resumeAt) {
                    enterPlaying()
                } else scheduleFrame()
                return
            }
            countdownLabel?.text = when { remaining == null -> "…"; remaining > 0 -> ceil(remaining).toInt().toString(); else -> playText }
            field.acceptsInput = activeGame.isFrozen || remaining != null && (activePlayer.state == GameAudioPlayer.State.PLAYING ||
                (!activePlayer.hasSilentPostroll && countdownFromStart && sourceTime >= -PRE_ROLL_INPUT_MS / 1000.0))
            if (activeGame.isFrozen) {
                if (activeGame.hasRegrip) countdownLabel?.text = holdText + "\n" + countdownLabel?.text
            }
            val moving = countdownFromStart && activePlayer.state == GameAudioPlayer.State.PLAYING
            if (remaining != null) showFieldTime((if (countdownFromStart) sourceTime else activePlayer.timeline?.sourceBaseSeconds ?: sourceTime) - drawSeconds +
                (if (moving) lead else 0.0), if (moving) shownAt else Double.NaN)
            // Only the transport's actual boundary callback starts play. Silent countdown keeps the core frozen.
            scheduleFrame()
        } else if (mode == Mode.PLAYING) {
            if (activePlayer.state == GameAudioPlayer.State.COMPLETED) rememberCompletion()
            if (activePlayer.silentInputEnded) field.acceptsInput = false
            val audioTime = activePlayer.positionSeconds() // Native source/tail or explicit SILENT_MONOTONIC descriptor.
            val time = audioTime - judgeSeconds
            val drawTime = audioTime - drawSeconds
            drainLaneInputs()
            if (mode != Mode.PLAYING) return
            if (watching) playWatched(activeGame, activeChart, time)
            // The native gate applies its own100ms MISS grace and admitted-input fence exactly once.
            watermarkStep.session = activeGame
            watermarkStep.misses = 0
            val decision = activePlayer.advanceWatermark(audioTime, watermarkStep)
            val newMisses = watermarkStep.misses
            if (decision == GuardedPcmAudioTrackPlayer.CommitDecision.INTERRUPTED) {
                // Task 8.10: a recoverable glitch pauses through onRecoverableGlitch; only a real failure ends the attempt here.
                if (activePlayer.recoverableGlitch) return
                showInterrupted(activePlayer.attemptBreak ?: AttemptBreak.FRAME_INTERRUPTED); return
            }
            if (newMisses > 0) {
                lastJudgement = Judgement.MISS
                field.showMiss(activeGame.lastExpiredNote)
                if (strict) { failRun(expiredAt(activeGame, activeChart)); return }
            }
            if (newMisses == 0 && decision == GuardedPcmAudioTrackPlayer.CommitDecision.COMMITTED && activeGame.lastCompletedHold >= 0) {
                val i = activeGame.lastCompletedHold
                field.showHit(HitEvent(i, activeChart.notes[i].lane, Judgement.PERFECT_PLUS, 0.0), reason = getString(R.string.hold_done), holdTail = true)
            }
            showFieldTime(drawTime + lead, shownAt)
            updateHud(drawTime, now)
            if (endedAt > 0 && time >= activeChart.durationSeconds + TapGame.MISS_WINDOW_SECONDS + INPUT_DELIVERY_GRACE &&
                activeGame.judgedEndpoints == activeGame.totalJudgements &&
                pendingLaneInputs.isEmpty() && activePlayer.canPublishResult()) finishRun()
            // A publish tryLock can become busy between this check and finishRun.
            // Keep advancing/retrying unless the actual results transition completed.
            if (mode == Mode.PLAYING) scheduleFrame()
        }
    }

    /**
     * Watch mode: the [AutoPlay] touches due by the song's [time], each at its own time and before this frame's watermark
     * step, so the game judges them as exactly timed touches (main thread, like the watermark step).
     */
    private fun playWatched(session: HoldGame, map: Chart, time: Double) {
        val touches = watchTouches ?: return
        while (watchNext < touches.size && touches[watchNext].time <= time) {
            val touch = touches[watchNext++]
            val hit = when (touch.kind) {
                AutoPlay.Kind.DOWN -> if (session.headJudgementAt(touch.note) != null) null
                    else session.down(touch.finger, map.notes[touch.note].lane, touch.time, session.inputSegment, touch.note)
                AutoPlay.Kind.STROKE -> session.swipe(touch.finger, requireNotNull(touch.direction), touch.time, session.inputSegment)
                AutoPlay.Kind.UP -> { session.up(touch.finger, touch.time, session.inputSegment); null }
            }
            hit?.let { lastJudgement = it.judgement; field.showHit(it, it.lane) }
        }
    }

    private fun updateHud(time: Double, now: Long) {
        val session = game ?: return
        val map = chart ?: return
        if (session.score != lastScore) { lastScore = session.score; scoreLabel.text = MainActivity.points(map.difficulty.points(session.score)) }
        if (session.combo != lastCombo || session.multiplier != lastMultiplier) {
            lastCombo = session.combo; lastMultiplier = session.multiplier
            comboLabel.text = getString(R.string.hud_combo, session.multiplier.toString(), session.combo.toString())
            // Task 8.6: how far the multiplier has come towards the next one, and the streak's glow around the lanes.
            multiplierBar.progress = if (session.multiplier >= TapGame.MAX_MULTIPLIER) 1f
                else (session.combo % TapGame.MULTIPLIER_STEP).toFloat() / TapGame.MULTIPLIER_STEP
            field.streak(session.combo)
        }
        val stages = (stagesChart ?: map).stages
        val songTime = maxOf(time + stagesOffset, stagesFloor)
        var stage = 0
        while (stage + 1 < stages.size && songTime >= stages[stage + 1].startSeconds) stage++
        if (stage != lastStage) {
            // Task 8.6: a new stage is a short event in the field; the first one starts with the song.
            if (lastStage >= 0 && stage > lastStage) field.showStage(stage, stages.size)
            lastStage = stage
        }
        if (now - lastHudAt >= 100 || songTime <= 0.0) {
            lastHudAt = now
            val current = stages[stage]
            stageRing.show(if (songTime > 0.0) stage else -1, stages.size,
                ((songTime - current.startSeconds) / (current.endSeconds - current.startSeconds)).toFloat())
        }
    }

    private fun enterPlaying() {
        val resumeAt = rewindUntil
        // Once the track plays its routing is known; an attempt's first note is judged with that output's offsets.
        if (resumeAt == null && game?.isFrozen != true) refreshSync()
        game?.takeIf { it.isFrozen }?.let { session ->
            if (resumeAt != null) session.resumeAt(requireNotNull(rewindGameInputStart)) else session.resume()
        }
        if (resumeAt != null) scoredFrom = resumeAt
        rewindUntil = null
        rewindGameInputStart = null
        rewindStoppedAt = null
        mode = Mode.PLAYING; awaitingPlay = false
        postRollResumed = player?.hasSilentPostroll == true
        inputSegmentStart = player?.playbackStartUptimeMillis ?: 0L
        overlay.visibility = View.GONE; field.acceptsInput = true
        drainLaneInputs()
        scheduleFrame()
    }

    private fun showFieldTime(value: Double, shownAt: Double = Double.NaN) {
        fieldTime = value
        field.showTime(value, shownAt)
    }

    /** When the note [session] has just let pass was due: its head, or the end of a hold whose head was hit. */
    private fun expiredAt(session: HoldGame, map: Chart): Double {
        val index = session.lastExpiredNote
        val note = map.notes.getOrNull(index) ?: return Double.NaN
        return if (session.headJudgementAt(index) == Judgement.MISS) note.timeSeconds else note.endTimeSeconds ?: note.timeSeconds
    }

    /** Ends a strict attempt at the miss or stray touch due at [at], in the played map's time (NaN: where the lanes are). */
    private fun failRun(at: Double = Double.NaN) {
        mode = Mode.RESULTS
        field.acceptsInput = false
        stopFrames()
        main.removeCallbacks(inputPump)
        pendingLaneInputs.clear()
        logAttempt(AttemptRecord.Outcome.FAILED)
        player?.release()
        attemptWindow(playing = false)
        val result = game?.snapshot()?.asGameResult() ?: return
        val reason = field.lastFeedback.ifEmpty { getString(R.string.miss_note) }
        val attempt = runNumber
        // Task 8.2: how far this attempt got, to the note that ended it (the lanes are a miss window further), kept with the
        // map when it is the furthest yet. Its stage is the one the results offer to practise.
        val progress = chart?.let { cz.garon.pulselane.core.AttemptProgress.of(it, if (at.isFinite()) at else fieldTime) }
        val map = sourceChart
        val animationTime = field.animateFailure()
        main.postDelayed({
            if (alive && mode == Mode.RESULTS && runNumber == attempt) {
                val state = presentRecap(result, reason, progress)
                if (progress != null && map != null && !savesNothing) worker.execute {
                    val line = runCatching { RecapView.bestLine(this@GameActivity, progress, ScoreStore(applicationContext).reach(map, progress.playedSeconds)) }.getOrNull()
                    if (line != null) ui { if (attempt == runNumber && mode == Mode.RESULTS) { state.best = line; state.view?.best?.text = line } }
                }
            }
        }, animationTime)
    }

    private fun presentRecap(result: cz.garon.pulselane.core.GameResult, failure: String?,
                             progress: cz.garon.pulselane.core.AttemptProgress? = null): Recap {
        // A watched run has no touches of the player: no calibration is suggested from the song's earlier attempts.
        val state = Recap(result, failure, progress, if (watching) null else timingHint())
        recap = state
        showRecap(state, first = true)
        return state
    }

    /** The results, first with their count-up and music; again, for a turned or resized screen, as they stand. */
    private fun showRecap(state: Recap, first: Boolean) {
        val view = RecapView(this, sleeve, sleeveStore, requireNotNull(chart), state.result, state.failure, ::beginRun, ::returnToLibrary,
            state.hint, ::acceptCalibration, spotActions, state.progress, ::nextSong, countUp = first, hintAccepted = state.hintAccepted,
            practice = practiceAction(state))
        state.record?.let { view.record.text = it }
        if (state.newRecord) view.celebrateRecord(animate = first)
        state.best?.let { view.best.text = it }
        state.view = view
        overlay.removeAllViews(); overlay.isClickable = true; overlay.visibility = View.VISIBLE
        overlay.addView(view, FrameLayout.LayoutParams(-1,-1))
        panelShape = shapeOf(resources.configuration)
        if (!first) return
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            view.alpha = 0f
            view.translationY = dp(9).toFloat()
            view.animate().alpha(1f).translationY(0f).setDuration(180).start()
        }
        if (foreground) playReprise()
    }

    private fun shapeOf(c: Configuration) = Triple(c.orientation, c.screenWidthDp, c.screenHeightDp)

    /** The results' line for a run that saves nothing. */
    private fun unsavedText() = if (watching) getString(R.string.watch_not_saved)
        else getString(R.string.practice_not_saved, ((practice?.stage ?: practiceStage) + 1).toString())

    /** Practice of the stage at [position] of the played map, from the pause (not in a practice or a watched run). */
    private fun pausePractice(position: Double): RecapView.PracticeOffer? {
        if (savesNothing) return null
        val played = chart ?: return null
        val map = sourceChart ?: return null
        val at = played.stages.indexOfLast { position >= it.startSeconds }.coerceAtLeast(0)
        val stage = played.stages.getOrNull(at)?.index ?: return null
        if (StagePractice.of(map, stage) == null) return null
        return RecapView.PracticeOffer(at + 1) {
            startActivity(Intent(intent).putExtra(EXTRA_PRACTICE_STAGE, stage).putExtra(EXTRA_WATCH, false))
            finish()
        }
    }

    /**
     * Practice of one stage, when it has notes (not after a practice or a watched run): after a failed attempt the stage it
     * ended in, after a completed one the stage with the most misses (none without a miss).
     */
    private fun practiceAction(state: Recap): RecapView.PracticeOffer? {
        if (savesNothing) return null
        val played = chart ?: return null
        val map = sourceChart ?: return null
        val stage = (if (state.failure != null) state.progress?.let { played.stages.getOrNull(it.stage - 1)?.index }
            else game?.let { StagePractice.mostMissed(played, it) }) ?: return null
        if (StagePractice.of(map, stage) == null) return null
        return RecapView.PracticeOffer(played.stages.indexOfFirst { it.index == stage } + 1) {
            startActivity(Intent(intent).putExtra(EXTRA_PRACTICE_STAGE, stage).putExtra(EXTRA_WATCH, false))
            finish()
        }
    }

    /**
     * Keeps this attempt's timing errors with the song and suggests a calibration from them, filled up with the
     * song's earlier attempts when this one had few touches (task 3.5).
     */
    private fun timingHint(): CalibrationHint.Suggestion? {
        // Errors are measured against the judged time, so they are logged with the whole judging offset; the hint moves
        // the shared input offset (task 8.11).
        val judgedMs = (judgeSeconds * 1000).roundToInt()
        val latest = TimingLog.record(System.currentTimeMillis(), requireNotNull(chart).difficulty, judgedMs, timingErrors,
            requireNotNull(chart).algorithmVersion)
        val hint = CalibrationHint.suggest(TimingLog.forSuggestion(latest, previousTiming, judgedMs), sync.inputMs)
        val songId = intent.getStringExtra(EXTRA_SONG_ID)
        if (latest.errorsMs.isNotEmpty() && songId != null) {
            previousTiming = (previousTiming + latest).takeLast(TimingLog.CAPACITY)
            val context = applicationContext
            runCatching { worker.execute { runCatching { SongRepository(context).saveTiming(songId, latest) } } }
        }
        return hint
    }

    /**
     * Marks the spot on the lanes in the song's own time, with the map identity and the last judgement (task 3.6).
     * A window that trims the song shifts the played chart, so its start is added back.
     */
    private fun markSpot() {
        val map = sourceChart ?: return
        val songSeconds = fieldTime + (playWindow?.start ?: 0.0)
        val report = runCatching { SpotLog.report(System.currentTimeMillis(), map, songSeconds, lastJudgement) }.getOrNull() ?: return
        val directory = filesDir
        runCatching { worker.execute { runCatching { synchronized(SpotLog) {
            val file = android.util.AtomicFile(File(directory, SpotLog.FILE_NAME))
            val previous = runCatching { String(file.readFully(), Charsets.UTF_8) }.getOrNull()
            val output = file.startWrite()
            try { output.write(SpotLog.append(previous, report).toByteArray(Charsets.UTF_8)); file.finishWrite(output) }
            catch (problem: Throwable) { file.failWrite(output); throw problem }
        } } } }
    }

    /** Sends the marked spots as text through the system share sheet; only fingerprints and codes leave the phone. */
    private fun shareSpots() {
        val directory = filesDir
        runCatching { worker.execute {
            val text = runCatching { SpotLog.write(SpotLog.read(File(directory, SpotLog.FILE_NAME).readText())) }.getOrNull() ?: return@execute
            ui {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.spot_share_subject)).putExtra(Intent.EXTRA_TEXT, text)
                runCatching { startActivity(Intent.createChooser(send, getString(R.string.spot_share_title))) }
            }
        } }
    }

    /**
     * The offsets of the output media plays through now (task 8.11): the player's track's own routing once it plays, else the
     * connected outputs. Read when a game opens, when an attempt starts and plays, on resume after a pause, and after a new
     * calibration; never while touches are judged.
     */
    private fun refreshSync() {
        output = player?.routedOutput() ?: SyncSettings.currentOutput(this)
        drawSeconds = sync.drawSeconds(output.key)
        judgeSeconds = sync.judgeSeconds(output.key)
        // The field picks a touch's note by the judged time, not the drawn one.
        if (::field.isInitialized) field.inputSeconds = judgeSeconds - drawSeconds
    }

    /** The next attempt plays with the suggested input offset; the setting keeps it. */
    private fun acceptCalibration(hint: CalibrationHint.Suggestion) {
        recap?.hintAccepted = true
        sync = sync.withInput(hint.calibrationMs)
        SyncSettings.write(this, sync)
        refreshSync()
    }

    private fun playReprise() {
        audioFile?.let { reprise.play(it, sourceChart?.stages?.getOrNull(2)?.startSeconds ?: 0.0, stream?.playbackGain ?: 1.0, recap = true, window = sourceChart?.window) }
    }

    private fun finishRun() {
        if (mode == Mode.RESULTS) return
        val audio = player ?: return
        if (audio.attemptInvalid) { showInterrupted(audio.attemptBreak ?: AttemptBreak.UNKNOWN, getString(R.string.attempt_unsaved)); return }
        if (pendingLaneInputs.isNotEmpty() || !audio.canPublishResult()) return
        val map = sourceChart ?: return
        val session = game ?: return
        // finish() must not create MISS outside the guarded advance mutation.
        if (session.judgedEndpoints != session.totalJudgements) return
        val result = session.finish().asGameResult()
        logAttempt(AttemptRecord.Outcome.COMPLETED)
        mode = Mode.RESULTS; field.acceptsInput = false; stopFrames()
        player?.pause(); attemptWindow(playing = false)
        val state = presentRecap(result, null)
        val currentRun = runNumber
        val played = chart?.let { cz.garon.pulselane.core.AttemptProgress.completed(it).playedSeconds }
        worker.execute {
            var newRecord = false
            val message = if (savesNothing) unsavedText() else runCatching {
                val store = ScoreStore(applicationContext)
                // Task 8.2: a completed attempt got all the way.
                played?.let { runCatching { store.reach(map, it) } }
                newRecord = store.save(map, result)
                val text = if (newRecord) getString(R.string.result_new_record) else getString(R.string.result_record, MainActivity.points(map.difficulty.points(store.best(map)?.score ?: result.score)))
                // Until beaten on this map, the best result on the map an update retired stays visible (task 2.3).
                val previous = cz.garon.pulselane.core.PreviousBest.shown(previousBest, store.best(map)?.score)
                if (previous == null) text else text + "   ·   " + getString(R.string.result_previous_map, MainActivity.points(previous.points(map.difficulty)))
            }.getOrElse { getString(R.string.result_record_failed, it.message.orEmpty()) }
            ui {
                if (currentRun == runNumber && mode == Mode.RESULTS) {
                    state.record = message; state.newRecord = newRecord
                    state.view?.let { view -> view.record.text = message; if (newRecord) view.celebrateRecord() }
                }
            }
        }
    }

    private fun showError(message: String) {
        logAttempt(AttemptRecord.Outcome.ERROR)
        mode = Mode.ERROR; field.acceptsInput = false; player?.pause(); stopFrames()
        attemptWindow(playing = false)
        val content = overlayContent()
        content.addView(label(getString(R.string.game_error_title), AppLook.Type.TITLE_LARGE, MainActivity.WHITE, true), spacing(12))
        content.addView(label(message, AppLook.Type.LEAD, MainActivity.MUTED), spacing(18))
        if (chart != null) content.addView(button(getString(R.string.game_error_retry), true).apply { setOnClickListener { beginRun() } }, buttonSpace())
        content.addView(button(getString(R.string.action_library), false).apply { setOnClickListener { finish() } }, buttonSpace())
    }


    private fun overlayContent(): LinearLayout {
        overlay.removeAllViews(); overlay.visibility = View.VISIBLE; overlay.isClickable = true; overlay.setBackgroundColor(AppLook.Overlay.SOLID)
        val scroll = ScrollView(this).apply { isFillViewport = true }
        overlay.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        return column().apply {
            gravity = Gravity.CENTER; setPadding(dp(28), dp(24), dp(28), dp(24))
            scroll.addView(this, android.widget.FrameLayout.LayoutParams(-1, -1))
        }
    }

    /** Writes this run's attempt once, when it ends in any way (task 3.3). Never blocks or breaks play. */
    private fun logAttempt(outcome: AttemptRecord.Outcome, breakCode: String? = null) {
        if (openRun != runNumber || loggedRun == runNumber) return
        loggedRun = runNumber
        val record = runCatching { player?.attemptRecord(outcome, breakCode) }.getOrNull() ?: return
        val directory = filesDir
        runCatching { worker.execute { runCatching { AttemptDiagnostics.append(directory, record) } } }
    }

    /**
     * The screen stays on while an attempt counts down or plays. The orientation stays fixed for the whole attempt,
     * pauses included, and frees on results (task 3.1).
     */
    private fun attemptWindow(playing: Boolean, attempt: Boolean = playing) {
        if (playing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = if (attempt) ActivityInfo.SCREEN_ORIENTATION_LOCKED else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    /**
     * The game screen is full screen from opening to leaving; a swipe from an edge shows the bars for a moment (task 3.1).
     * The first time, the system shows a hint window that takes focus. Hiding the bars on opening lets the hint come
     * while the song loads: the countdown waits for focus, so the hint never pauses an attempt.
     */
    private fun hideSystemBars() {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        window.insetsController?.let { bars ->
            bars.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsets.Type.systemBars())
        }
    }
    private fun scheduleFrame() {
        if (frameScheduled || !alive || !foreground || !windowFocused) return
        frameScheduled = true
        if (Build.VERSION.SDK_INT >= 33) postVsync() else Choreographer.getInstance().postFrameCallback(this)
    }

    /** Task 8.5: the game screen asks for the display's highest refresh rate at its current resolution. */
    private fun preferHighestRefreshRate() {
        @Suppress("DEPRECATION") val display = window.decorView.display ?: windowManager.defaultDisplay ?: return
        val current = display.mode
        val best = display.supportedModes.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: return
        if (best.modeId != window.attributes.preferredDisplayModeId) window.attributes = window.attributes.also { it.preferredDisplayModeId = best.modeId }
    }
    private fun returnToLibrary() {
        if (mode == Mode.RESULTS) worker.execute { ui { finish() } } else finish()
    }

    /** Task 8.2: back to the library with the next song selected, ready to play. */
    private fun nextSong() {
        (application as PulseApplication).advanceAfterGame = true
        returnToLibrary()
    }
    private fun stopFrames() {
        if (Build.VERSION.SDK_INT >= 33) removeVsync() else Choreographer.getInstance().removeFrameCallback(this)
        frameScheduled = false
    }
    private fun ui(block: () -> Unit) = runOnUiThread { if (alive && !isDestroyed && !isFinishing) block() }
    override fun onStart() { super.onStart(); mediaSession?.isActive = true }
    override fun onStop() { mediaSession?.isActive = false; super.onStop() }
    override fun onResume() {
        // Task 8.3: background imports and map conversions wait while the game is on screen.
        super.onResume(); foreground = true; PlayGate.hold()
        if (mode == Mode.RESULTS) playReprise()
        maybeStartInitialCountdown()
        if (mode == Mode.PLAYING || mode == Mode.COUNTDOWN || mode == Mode.REWINDING) scheduleFrame()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowFocused = hasFocus
        if (hasFocus) hideSystemBars()
        if (!hasFocus) resumeAfterPause = false
        if (!alive) return
        // SystemUI can take input focus while this Activity remains RESUMED.
        if (!hasFocus && (mode == Mode.PLAYING || mode == Mode.COUNTDOWN || mode == Mode.REWINDING)) pauseGame()
        else if (hasFocus) maybeStartInitialCountdown()
    }
    override fun onPause() { PlayGate.release(); reprise.stop(); foreground = false; resumeAfterPause = false; if (mode == Mode.PLAYING || mode == Mode.COUNTDOWN || mode == Mode.REWINDING || mode == Mode.LOADING) pauseGame(); player?.pause(); stopFrames(); super.onPause() }
    /** Folding the phone or resizing the window keeps the attempt; the lanes follow the new size (task 3.1). */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemBars()
        // The results and the pause panel are laid out for the screen's shape when they appear. Results and an interruption
        // free the orientation (task 3.1), and a window can be resized: the panel on screen is built again for the new shape.
        if (!::overlay.isInitialized || shapeOf(newConfig) == panelShape) return
        val shown = if (overlay.visibility == View.VISIBLE && overlay.childCount == 1) overlay.getChildAt(0) else null
        val results = recap
        if (mode == Mode.RESULTS && results != null && shown != null && shown === results.view) showRecap(results, first = false)
        else if (mode == Mode.PAUSED && shown is PausePanel) pausePanel?.let { (message, interrupted) -> showPausePanel(message, interrupted) }
    }
    override fun onSaveInstanceState(outState: Bundle) { outState.putBoolean("interrupted", true); super.onSaveInstanceState(outState) }
    @Deprecated("Legacy back dispatch") override fun onBackPressed() { if (mode == Mode.PLAYING || mode == Mode.COUNTDOWN || mode == Mode.REWINDING) pauseGame() else returnToLibrary() }
    override fun onDestroy() {
        mediaSession?.release(); mediaSession = null
        logAttempt(AttemptRecord.Outcome.LEFT)
        reprise.stop()
        alive = false; runNumber++; main.removeCallbacks(inputPump); stopFrames()
        val consumers = (retiredPlayers + listOfNotNull(player)).distinct()
        consumers.forEach { it.release() }
        worker.execute {
            try {
                check(consumers.all { it.awaitReleased(7000) }) { "PCM consumer did not finish cleanup" }
                stream?.close(); stream = null
                preparedPcm?.close()
                preparedPcm = null
            } catch (problem: Throwable) { pcmCleanupFailure = problem } // Retain PCM if any reader/native cleanup is uncertain.
        }
        worker.shutdown(); super.onDestroy()
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun label(text: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = size.toFloat(); setTextColor(color); setLineSpacing(dp(3).toFloat(), 1f)
        if (bold) typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private fun button(text: String, primary: Boolean) = Button(this).apply {
        this.text = Icons.spanned(text); isAllCaps = false; textSize = AppLook.Type.HEADING.toFloat(); minHeight = 0; minimumHeight = 0
        setTextColor(if (primary) MainActivity.BG else MainActivity.WHITE)
        background = GradientDrawable().apply { setColor(if (primary) MainActivity.ACCENT else MainActivity.CARD); cornerRadius = dp(16).toFloat() }
        stateListAnimator = null
    }
    private fun spacing(bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(bottom) }
    private fun buttonSpace() = LinearLayout.LayoutParams(-1, dp(54)).apply { bottomMargin = dp(10) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun clock(value: Double) = String.format(Locale.ROOT, "%d:%02d", value.toInt() / 60, value.toInt() % 60)

    companion object {
        const val EXTRA_SONG_ID = "song_id"
        /** Watch mode: the game plays the map itself and saves nothing. */
        const val EXTRA_WATCH = "watch"
        /** Practice of one stage, by its index: that stage alone after a run-up, nothing saved. */
        const val EXTRA_PRACTICE_STAGE = "practice_stage"
        /** The keys of a headset's or earbuds' play/pause button. */
        private val MEDIA_BUTTONS = setOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP)
        const val EXTRA_MAP_SET_ID = "map_set_id"
        const val EXTRA_DIFFICULTY = "difficulty"
        /**
         * The strict run's setting: a missed note or a tap into an empty lane ends the attempt. Off unless the player turns it
         * on (the owner's choice of 24. 11. 2026; it was on by default up to 0.29.1).
         */
        internal const val STRICT_RUN = "strict_run"
        internal const val STRICT_RUN_DEFAULT = false
        private const val INPUT_DELIVERY_GRACE = 0.100
        /** Left of the half-second tail at the old calibration limit: 0.5 − (0.14 + 0.1 + 0.25). */
        private const val END_SPARE = 0.010
        private const val PRE_ROLL_INPUT_MS = 400L
        private const val REWIND_ANIMATION_MS = 450L
        fun medalName(context: android.content.Context, medal: Medal): String = context.getString(when (medal) { Medal.NONE -> R.string.medal_none; Medal.BRONZE -> R.string.medal_bronze; Medal.SILVER -> R.string.medal_silver; Medal.GOLD -> R.string.medal_gold; Medal.PLATINUM -> R.string.medal_platinum; Medal.DIAMOND -> R.string.medal_diamond; Medal.DIAMOND_PERFECT -> R.string.medal_diamond_perfect })
        fun medalColor(medal: Medal) = when (medal) { Medal.BRONZE -> AppLook.Medals.BRONZE; Medal.SILVER -> AppLook.Medals.SILVER; Medal.GOLD -> AppLook.Medals.GOLD; Medal.PLATINUM -> AppLook.Medals.PLATINUM; Medal.DIAMOND, Medal.DIAMOND_PERFECT -> MainActivity.ACCENT; else -> MainActivity.WHITE }
    }
}
