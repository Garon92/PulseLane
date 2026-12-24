package cz.garon.pulselane

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.*
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Medal
import cz.garon.pulselane.core.SongSearch
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private var uiInitialized = false
    private val background = Executors.newSingleThreadExecutor()
    private val artWorker = Executors.newSingleThreadExecutor()
    private lateinit var repository: SongRepository
    private lateinit var covers: SleeveStore
    private lateinit var music: ScreenMusic
    private lateinit var importMenu: ImportMenu
    private lateinit var page: LinearLayout
    private lateinit var deck: SleeveCarousel
    private lateinit var title: TextView
    private lateinit var byline: TextView
    private lateinit var titleBlock: LinearLayout
    private lateinit var stats: LinearLayout
    private lateinit var duration: TextView
    private lateinit var noteCount: TextView
    private lateinit var strip: RhythmStrip
    private lateinit var sound: Button
    private lateinit var edit: Button
    private lateinit var bestLabel: TextView
    private lateinit var cancel: Button
    private lateinit var status: TextView
    private lateinit var importCard: LinearLayout
    private lateinit var importSteps: LinearLayout
    private lateinit var importBar: android.widget.ProgressBar
    private var bottomSpace: Space? = null
    private lateinit var navigation: LinearLayout
    private lateinit var pageNumber: TextView
    private lateinit var prev: Button
    private lateinit var next: Button
    private lateinit var play: Button
    private lateinit var watch: Button
    private lateinit var add: Button
    private var deletePanel: android.app.Dialog? = null
    private var settingsPanel: android.app.Dialog? = null
    private var searchPanel: android.app.Dialog? = null
    private lateinit var search: Button
    private lateinit var demo: Button
    private lateinit var levels: LinearLayout
    private var songs = emptyList<LibrarySong>()
    private var sleeves = emptyList<SongSleeve>()
    private var records = emptyMap<String, Map<Difficulty, PlayRecord?>>()
    private var selected: LibrarySong? = null
    private var difficulty = Difficulty.NORMAL
    private var libraryBusy = true
    private var importStarting = false
    private var importState = ImportMonitor.State()
    private val busy get() = libraryBusy || importStarting || importState.running
    /** Task 8.3: what locks browsing and difficulties: library work of its own, not an import running in the background. */
    private val libraryLocked get() = libraryBusy || importStarting
    /** Task 8.3: the last song an import finished that the library already shows, and whether the player browsed meanwhile. */
    private var shownImportSong: String? = null
    private var browsedDuringImport = false
    /** Songs whose maps are brought up to date in the background; they cannot be played until done (task 2.4). */
    private var converting = emptySet<String>()
    @Volatile private var libraryGeneration = 0
    @Volatile private var shownSongId: String? = null
    private val converter = Executors.newSingleThreadExecutor()
    private val imports get() = (application as PulseApplication).imports
    private var seenImportRevision = 0L
    private var pendingImportRefresh = false
    private val importListener: (ImportMonitor.State) -> Unit = { state ->
        importState = state
        importStarting = false
        importing = state.running
        importCancelled = state.cancelling
        cancel.isEnabled = !state.cancelling
        if (state.revision != seenImportRevision) {
            seenImportRevision = state.revision
            pendingImportRefresh = true
        }
        if (pendingImportRefresh && !libraryBusy && !state.running) {
            pendingImportRefresh = false
            // Task 8.3: a player who browsed during the import keeps their song; otherwise the new one shows.
            val wanted = if (browsedDuringImport) selected?.id ?: state.songId else state.songId ?: selected?.id
            browsedDuringImport = false; shownImportSong = null
            reload(wanted, state.message)
        } else if (state.running && state.songId != null && state.songId != shownImportSong && !libraryBusy && loadedOnce) {
            // Task 8.3: each finished song appears at once, while the player stays where they are.
            shownImportSong = state.songId
            reload(selected?.id ?: state.songId, state.message)
        } else {
            render()
            if (state.message.isNotBlank()) message(ImportService.displayMessage(this@MainActivity, state))
            syncMenuMusic()
        }
    }
    private var loadedOnce = false
    @Volatile private var alive = true
    @Volatile private var coverRequest = 0
    private var selection = 0
    private var returningFromGame = false
    /** The library's revision this screen last loaded (SongRepository.revision). */
    private var loadedRevision = -1
    private var resumed = false
    private var removingSongId: String? = null
    @Volatile private var importCancelled = false
    private var importing = false
    private val settings by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The volume keys set the music's volume, also before the menu music starts (review of 30. 11. 2026).
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        if (AppTasks.forwardForeignShare(this, intent)) return
        AppTasks.removeLegacyDuplicates(this)
        repository = SongRepository(applicationContext); covers = (application as PulseApplication).sleeves; music = ScreenMusic(this)
        importMenu = ImportMenu(this, { pick() }, { url, name -> beginImport { ImportService.enqueueLink(this, url, name) } })
        difficulty = runCatching { Difficulty.valueOf(settings.getString("level","NORMAL")!!) }.getOrDefault(Difficulty.NORMAL)
        importState = imports.state
        seenImportRevision = importState.revision
        buildUi()
        uiInitialized = true
        imports.observe(importListener)
        reload(savedInstanceState?.getString("selected") ?: importState.songId ?: settings.getString("song",null), importState.message)
        if (savedInstanceState == null) acceptShare(intent) else importMenu.restore(savedInstanceState)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!uiInitialized) return
        val progress = status.text.toString()
        buildUi()
        selectSong(selection)
        message(progress)
        cancel.isEnabled = !importCancelled
    }

    private fun buildUi() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val tight = resources.configuration.screenHeightDp < 620
        val compactWidth = resources.configuration.screenWidthDp < 365
        val margin = if (landscape) 16 else maxOf(if (compactWidth) 12 else 18, (resources.configuration.screenWidthDp - 540) / 2)
        page = column().apply { setPadding(dp(margin),0,dp(margin),0) }
        page.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r-l != or-ol || b-t != ob-ot) updateBackdrop()
        }
        val base = LibrarySwipeSurface(this)
        base.setBackgroundColor(BG)
        // Task 8.7: the song's colours reach under the status bar; only the content keeps clear of the bars.
        drawUnderBars()
        base.setOnApplyWindowInsetsListener { v,i ->
            val bars = barInsets(i)
            v.setPadding(0,0,0,0)
            page.setPadding(dp(margin)+bars[0],bars[1],dp(margin)+bars[2],bars[3]+dp(if (tight) 2 else 12)); i
        }
        base.addView(page); setContentView(base)
        val head = row()
        head.addView(PulseMark(this), LinearLayout.LayoutParams(dp(29),dp(32)))
        head.addView(label(getString(R.string.library_title), 24, WHITE).apply {
            gravity=Gravity.START or Gravity.CENTER_VERTICAL
            typeface=Typeface.create("sans-serif-black",Typeface.ITALIC)
            letterSpacing=-.04f
            maxLines=1
            setAutoSizeTextTypeUniformWithConfiguration(14,26,1,android.util.TypedValue.COMPLEX_UNIT_DIP)
        }, LinearLayout.LayoutParams(0,dp(44),1f).apply { marginStart=dp(6); marginEnd=dp(6) })
        add = button(getString(if (compactWidth) R.string.library_plus else R.string.library_add),CARD,WHITE).apply {
            id=R.id.import_button; contentDescription=getString(R.string.library_add_music); tooltipText=contentDescription
            maxLines=1
            if (compactWidth) iconSize(24) else fitGameLabel(15)
            setOnClickListener { addMusicDialog() }
        }
        head.addView(add, LinearLayout.LayoutParams(dp(if (compactWidth) 48 else 90), dp(48)))
        sound=button("",0,WHITE).apply {
            id=R.id.preview_sound
            iconSize(23)
            setOnClickListener {
                settings.edit().putBoolean(MENU_MUTED,!settings.getBoolean(MENU_MUTED,false)).apply()
                updatePreviewButton()
                syncMenuMusic()
            }
        }
        updatePreviewButton()
        head.addView(sound,LinearLayout.LayoutParams(dp(48),dp(48)).apply { marginStart=dp(4) })
        head.addView(button("⚙",0,WHITE).apply {
            contentDescription=getString(R.string.settings_title); tooltipText=contentDescription
            iconSize(22); setOnClickListener { settingsDialog() }
        },LinearLayout.LayoutParams(dp(48),dp(48)))
        page.addView(head,LinearLayout.LayoutParams(-1,dp(if (tight) 50 else 64)))
        val body = LinearLayout(this).apply { orientation=if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL; gravity=Gravity.CENTER }
        page.addView(body, LinearLayout.LayoutParams(-1,0,1f))
        val gallery = column()
        body.addView(gallery, if (landscape) LinearLayout.LayoutParams(0,-1,1f) else LinearLayout.LayoutParams(-1,0,1f))
        deck = base.deck.apply {
            id=R.id.library_list; cover=covers::cached
            select={ if (importState.running) browsedDuringImport = true; selectSong(it) }
            setOnClickListener { if (interactive) searchDialog() }
            // Only the centre sleeve belongs to the selected song.
            setOnLongClickListener {
                selected?.takeIf { canDelete() && !touchingNeighbour }?.let { confirmDelete(it); true } ?: false
            }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    if (host.isLongClickable) info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK, getString(R.string.song_panel_action)))
                }
            }
        }
        gallery.addView(deck,LinearLayout.LayoutParams(-1,0,1f))
        navigation=row().apply { gravity=Gravity.CENTER }
        search=button("⌕",CARD,WHITE).apply {
            id=R.id.search_button; contentDescription=getString(R.string.library_search); tooltipText=contentDescription
            iconSize(25); setOnClickListener { searchDialog() }
        }
        edit=button("⋯",CARD,WHITE).apply {
            id=R.id.song_options; contentDescription=getString(R.string.song_panel_action); tooltipText=contentDescription
            iconSize(23); setOnClickListener { selected?.takeIf { canDelete() }?.let(::confirmDelete) }
        }
        prev=button("‹",0,WHITE).apply {
            contentDescription=getString(R.string.library_previous); iconSize(23); setOnClickListener { deck.go(-1) }
        }
        next=button("›",0,WHITE).apply {
            contentDescription=getString(R.string.library_next); iconSize(23); setOnClickListener { deck.go(1) }
        }
        pageNumber=label("",AppLook.Type.BODY,WHITE,true).apply { maxLines=1; fitGameLabel(14) }
        navigation.addView(search,LinearLayout.LayoutParams(dp(48),-1))
        navigation.addView(Space(this),LinearLayout.LayoutParams(0,1,if (landscape) .45f else 1f))
        navigation.addView(prev,LinearLayout.LayoutParams(dp(48),-1))
        navigation.addView(pageNumber,LinearLayout.LayoutParams(0,-1,1.8f))
        navigation.addView(next,LinearLayout.LayoutParams(dp(48),-1))
        navigation.addView(Space(this),LinearLayout.LayoutParams(0,1,if (landscape) .45f else 1f))
        navigation.addView(edit,LinearLayout.LayoutParams(dp(48),-1))
        gallery.addView(navigation,LinearLayout.LayoutParams(-1,dp(48)))

        val details=column().apply { gravity=Gravity.CENTER }
        // The normal layout fits without scrolling. An import or large type can reduce the
        // space in landscape, where the cover should stay visible while the controls scroll.
        if (landscape) {
            val viewport = ScrollView(this).apply {
                isFillViewport = true
                addView(details,FrameLayout.LayoutParams(-1,-2))
            }
            body.addView(viewport,LinearLayout.LayoutParams(0,-1,1.15f).apply { marginStart=dp(16) })
        } else body.addView(details,LinearLayout.LayoutParams(-1,-2))
        title=label("",if(tight) 21 else 29,WHITE,true).apply {
            id=R.id.selected_title; maxLines=2; ellipsize=TextUtils.TruncateAt.END
            typeface=Typeface.create("sans-serif-black",Typeface.NORMAL); letterSpacing=-.025f
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, minOf(textSize,dp(if(tight) 24 else 34).toFloat()))
        }
        byline=label("",if(tight) 14 else 16,MUTED).apply { maxLines=1; ellipsize=TextUtils.TruncateAt.END }
        titleBlock = column().apply { gravity = Gravity.CENTER }
        titleBlock.addView(title, LinearLayout.LayoutParams(-1,-2))
        titleBlock.addView(byline, LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(3) })
        details.addView(titleBlock, spaced(if(tight) 0 else 8))
        stats=row().apply { gravity=Gravity.CENTER }
        duration=label("",AppLook.Type.SMALL,WHITE,true)
        noteCount=label("",AppLook.Type.SMALL,WHITE,true)
        strip=RhythmStrip(this).apply { id=R.id.chart_preview; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        stats.addView(duration)
        stats.addView(strip, LinearLayout.LayoutParams(0,dp(if(tight) 18 else 24),1f).apply { marginStart=dp(12); marginEnd=dp(12) })
        stats.addView(noteCount)
        details.addView(stats,spaced(if(tight) 1 else 6))
        levels=row().apply { gravity=Gravity.CENTER }
        for (level in Difficulty.entries) levels.addView(button(levelName(level),0,WHITE).apply {
            fitGameLabel(14, lines=2); setLineSpacing(dp(2).toFloat(),1f)
            setOnClickListener { difficulty=level; settings.edit().putString("level",level.name).apply(); render() }
        },LinearLayout.LayoutParams(0,-1,1f).apply { if (level.ordinal > 0) marginStart=dp(6) })
        details.addView(levels,LinearLayout.LayoutParams(-1,dp(if(tight) 49 else 60)).apply { topMargin=dp(if(tight) 6 else 18) })
        bestLabel=label("",AppLook.Type.SMALL,MUTED).apply { maxLines=2; ellipsize=TextUtils.TruncateAt.END }
        details.addView(bestLabel,spaced(if(tight) 1 else 7))
        play=button(getString(R.string.library_play),AppLook.Palette.LIME,BG).apply {
            id=R.id.play_button; maxLines=1; fitGameLabel(AppLook.Type.PLAY)
            setOnClickListener { if (selected == null) addMusicDialog() else startGame(watch = false) }
        }
        watch=button("◉",CARD,WHITE).apply {
            id=R.id.watch_button; contentDescription=getString(R.string.library_watch); tooltipText=contentDescription
            iconSize(26); setOnClickListener { startGame(watch = true) }
        }
        val playRow=row()
        playRow.addView(play,LinearLayout.LayoutParams(0,-1,1f))
        playRow.addView(watch,LinearLayout.LayoutParams(dp(if(tight) 48 else 60),-1).apply { marginStart=dp(10) })
        details.addView(playRow,LinearLayout.LayoutParams(-1,dp(if(tight) 48 else 60)).apply { topMargin=dp(if(tight) 4 else 10) })
        demo=button(getString(R.string.library_demo),AppLook.Library.DEMO_BUTTON,WHITE).apply {
            id=R.id.demo_button; maxLines=1; fitGameLabel(16)
            setOnClickListener { importSongs(listOf(null)) }
        }
        details.addView(demo,LinearLayout.LayoutParams(-1,dp(if(tight) 48 else 54)).apply { topMargin=dp(10) })
        bottomSpace = if (!landscape && !tight) Space(this).also {
            body.addView(it, LinearLayout.LayoutParams(-1,0,.1f))
        } else null
        status=label("",AppLook.Type.SMALL,WHITE).apply { id=R.id.import_status; accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
        // Task 8.3: while an import runs this line becomes a card: its message and cancel, the steps and a bar.
        importCard=column()
        val top=row()
        top.addView(status,weighted())
        cancel=button(getString(R.string.action_cancel),CARD,WHITE).apply {
            id = R.id.import_cancel
            setOnClickListener { ImportService.cancel(this@MainActivity); isEnabled=false }
        }
        top.addView(cancel,LinearLayout.LayoutParams(dp(72),dp(48)))
        importCard.addView(top,LinearLayout.LayoutParams(-1,-2))
        importSteps=row().apply { id=R.id.import_steps; gravity=Gravity.CENTER }
        for (step in ImportStep.entries) importSteps.addView(label(getString(step.label),AppLook.Type.KICKER,MUTED),weighted())
        importCard.addView(importSteps,spaced(6))
        importBar=android.widget.ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {
            id=R.id.import_progress; max=ImportStep.entries.size*100; isIndeterminate=false
            progressTintList=android.content.res.ColorStateList.valueOf(AppLook.Palette.LIME)
        }
        importCard.addView(importBar,LinearLayout.LayoutParams(-1,dp(6)).apply { topMargin=dp(6) })
        page.addView(importCard,spaced(0))
        render()
    }

    private fun pick() {
        if (busy || converting.isNotEmpty()) return
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type="audio/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true) },PICK_AUDIO)
    }
    @Deprecated("System document picker")
    override fun onActivityResult(requestCode: Int,resultCode: Int,data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode == PICK_AUDIO && resultCode == RESULT_OK && data != null) {
            val files = linkedSetOf<android.net.Uri>()
            data.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(files::add) }
            data.data?.let(files::add)
            if (files.isNotEmpty()) importSongs(files.toList())
        }
        if (requestCode == SAVE_BACKUP && resultCode == RESULT_OK) data?.data?.let(::backupTo)
        if (requestCode == OPEN_BACKUP && resultCode == RESULT_OK) data?.data?.let(::restoreFrom)
    }

    /** Library backup: every song, map and record into the file the system picker made. */
    private fun backupTo(uri: android.net.Uri) {
        val keep = selected?.id
        work(getString(R.string.backup_running)) {
            val summary = try {
                (contentResolver.openOutputStream(uri, "wt") ?: error(getString(R.string.backup_unwritable)))
                    .use { LibraryBackup(applicationContext).export(it) }
            } catch (problem: Exception) {
                // A half-written file is no backup and must not be restored later (review of 30. 11. 2026); the player is told
                // whether it went.
                val removed = runCatching {
                    if (uri.scheme == android.content.ContentResolver.SCHEME_FILE) java.io.File(requireNotNull(uri.path)).let { !it.exists() || it.delete() }
                    else android.provider.DocumentsContract.deleteDocument(contentResolver, uri)
                }.getOrDefault(false)
                if (problem is CancellationException) throw problem
                throw IllegalStateException(FailureText.of(this, problem, R.string.backup_failed) + " " +
                    getString(if (removed) R.string.backup_removed else R.string.backup_left), problem)
            }
            load(keep, getString(R.string.backup_done, summary.songs.toString(), summary.records.toString()))
        }
    }

    /** Restores what a backup holds and the library lacks; songs and records already here stay as they are. */
    private fun restoreFrom(uri: android.net.Uri) {
        val keep = selected?.id
        work(getString(R.string.restore_running)) {
            val summary = try {
                (contentResolver.openInputStream(uri) ?: error(getString(R.string.backup_not_ours)))
                    .use { LibraryBackup(applicationContext).import(it) }
            } catch (problem: Exception) {
                if (problem is CancellationException) throw problem
                // A cut or broken zip reports itself in English (ZipException, EOFException).
                throw IllegalStateException(FailureText.of(this, problem, R.string.backup_damaged), problem)
            }
            load(keep, getString(R.string.restore_done, summary.songs.toString(), summary.records.toString(), summary.skippedSongs.toString()))
        }
    }

    private fun importSongs(files: List<android.net.Uri?>) = beginImport {
        ImportService.enqueueFiles(this, files)
    }

    private fun beginImport(action: () -> Unit) {
        try {
            importMenu.hide()
            importStarting = true
            action()
            music.stop()
            render()
            message(getString(R.string.library_import_starting))
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
                !settings.getBoolean("import_notification_asked", false)) {
                settings.edit().putBoolean("import_notification_asked", true).apply()
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 12)
            }
        } catch (error: Exception) {
            importStarting = false
            render()
            showImportError(error)
        }
    }

    private fun addMusicDialog() {
        if (!busy && converting.isEmpty()) importMenu.showSources()
    }

    private fun acceptShare(shared: Intent?) {
        if (shared == null || (shared.action != Intent.ACTION_SEND && shared.action != Intent.ACTION_SEND_MULTIPLE)) return
        // A recreation must not re-enqueue an already consumed share.
        if (shared.getBooleanExtra(SHARE_CONSUMED, false)) return
        shared.putExtra(SHARE_CONSUMED, true)
        try {
            when (val source = SharedImport.read(shared)) {
                is SharedImport.Spotify -> importMenu.showSpotify(source.reference)
                is SharedImport.Link -> beginImport { ImportService.enqueueLink(this, source.url) }
                is SharedImport.Files -> beginImport { ImportService.enqueueFiles(this, source.uris) }
                null -> Unit
            }
        } catch (error: Exception) { showImportError(error) }
    }

    private fun showImportError(error: Exception) {
        val text = if (error is IllegalArgumentException) error.message ?: getString(R.string.library_import_unreadable)
            else getString(R.string.library_import_failed)
        importMenu.showError(text)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (AppTasks.forwardForeignShare(this, intent)) return
        AppTasks.removeLegacyDuplicates(this)
        acceptShare(intent)
    }

    private fun reload(wanted: String?, summary: String = "") = work(getString(R.string.library_preparing)) { load(wanted, summary) }
    private fun load(wanted: String?, summary: String = "") {
        val revision = SongRepository.revision
        repository.cleanupDeleted()
        val library=repository.list()
        // Outdated, broken or unmeasured songs wait for the background; a song with a map error stays as it is.
        val pending=library.filter { song -> song.mapError == null && (song.needsRecompute ||
            !cz.garon.pulselane.core.MapFreshness.isCurrent(song.charts.values.map { it.algorithmVersion }, song.analysisVersion) ||
            PlaybackIndex.parse(song.playbackMetadata) == null) }
        val art=library.map { covers.read(it,repository.audioFile(it.id)) }
        val store=ScoreStore(applicationContext)
        val best=library.associate { s -> s.id to s.charts.mapValues { store.best(it.value) } }
        val index=library.indexOfFirst { it.id==wanted }.coerceAtLeast(0)
        if (library.isEmpty() || art.any { it.cover == null }) covers.welcomeArtwork
        art.getOrNull(index)?.let(covers::warm)
        ui {
            val generation=++libraryGeneration
            songs=library; sleeves=art; records=best; converting=pending.mapTo(hashSetOf()) { it.id }; loadedRevision=revision
            loadedOnce=true; libraryBusy=false; importing=importState.running; removingSongId=null
            message(if (importState.running) ImportService.displayMessage(this@MainActivity, importState) else if (pending.isEmpty()) summary else progress(0, pending.size))
            selectSong(index)
            if (resumed) advanceIfAsked()
            if (pending.isNotEmpty()) convert(generation, pending, summary)
            if (pendingImportRefresh && !importState.running) {
                pendingImportRefresh = false
                reload(importState.songId ?: selected?.id, importState.message)
            }
        }
    }
    private fun work(text: String, job: () -> Unit) {
        libraryBusy=true; render(); message(if (importState.running) ImportService.displayMessage(this@MainActivity, importState) else text)
        background.execute {
            try { job() }
            catch (e: Exception) { ui {
                libraryBusy=false; importing=importState.running; removingSongId=null
                render(); syncMenuMusic(); message(if(e is CancellationException) getString(R.string.library_cancelled) else FailureText.of(this@MainActivity, e, R.string.library_failed))
                if (pendingImportRefresh && !importState.running) {
                    pendingImportRefresh=false
                    reload(importState.songId ?: selected?.id, importState.message)
                }
            } }
        }
    }
    /** The library is already on screen; outdated songs follow, the one on screen next (task 2.4). */
    private fun convert(generation: Int, pending: List<LibrarySong>, summary: String) {
        val queue=pending.toMutableList()
        val done=java.util.concurrent.atomic.AtomicInteger()
        val current={ alive && generation==libraryGeneration }
        converter.execute {
            try {
                LibraryBatch.map(pending) { _,_ ->
                    if (!current()) throw CancellationException()
                    val (old, turn)=synchronized(queue) { queue.removeAt(queue.indexOfFirst { it.id==shownSongId }.coerceAtLeast(0)) to pending.size-queue.size-1 }
                    beforeConversion?.invoke(old, turn)
                    // Task 8.3: map conversion waits while a game is on screen.
                    val cancelled=PlayGate.gated { !current() || Thread.currentThread().isInterrupted }
                    val fresh=try { repository.ensurePlayback(repository.ensureCurrent(old, cancelled), cancelled) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { old.copy(mapError=e.message ?: getString(R.string.library_map_failed)) }
                    val art=runCatching { covers.read(fresh,repository.audioFile(fresh.id)) }.getOrNull()
                    val best=runCatching { ScoreStore(applicationContext).let { store -> fresh.charts.mapValues { store.best(it.value) } } }.getOrDefault(emptyMap())
                    val count=done.incrementAndGet()
                    ui { if (generation==libraryGeneration) converted(fresh, art, best, count, pending.size, summary) }
                }
            }
            catch (_: CancellationException) { /* A newer library load lists these songs again. */ }
            catch (e: Exception) { ui { if (generation==libraryGeneration) {
                songs=songs.map { if (it.id in converting) it.copy(mapError=e.message ?: getString(R.string.library_map_failed)) else it }
                converting=emptySet(); selected=songs.getOrNull(selection); render()
            } } }
        }
    }
    private fun converted(song: LibrarySong, art: SongSleeve?, best: Map<Difficulty, PlayRecord?>, done: Int, total: Int, summary: String) {
        val index=songs.indexOfFirst { it.id==song.id }
        if (index<0) return
        songs=songs.toMutableList().also { it[index]=song }
        if (art!=null) { sleeves=sleeves.toMutableList().also { it[index]=art }; deck.items=sleeves; deck.invalidate() }
        records=records+(song.id to best)
        converting=converting-song.id
        if (index==selection) selected=song
        if (!importState.running) message(if (converting.isEmpty()) summary else progress(done, total))
        render()
    }
    private fun progress(done: Int, total: Int) = getString(R.string.library_maps_updating, done.toString(), total.toString())
    private fun selectSong(requested: Int) {
        val index = requested.coerceIn(0, songs.lastIndex.coerceAtLeast(0))
        selection=index; selected=songs.getOrNull(index); shownSongId=selected?.id
        selected?.let { settings.edit().putString("song",it.id).apply() }
        deck.welcomeArtwork = if (loadedOnce && selected == null) covers.welcomeArtwork else null
        deck.show(sleeves,index)
        syncMenuMusic()
        val token=++coverRequest
        val wanted=listOfNotNull(sleeves.getOrNull(index),sleeves.getOrNull(index-1),sleeves.getOrNull(index+1))
        artWorker.execute {
            if (token == coverRequest) {
                wanted.forEach(covers::warm)
                ui { if (token==coverRequest) deck.invalidate() }
            }
        }
        render()
    }
    private fun message(text: String) { status.text=text; status.visibility=if(text.isBlank()) View.GONE else View.VISIBLE }
    private fun updateBackdrop() {
        val hue = sleeves.getOrNull(selection)?.displayHue ?: 242
        page.background = StageStyle.backdrop(hue.toFloat(), page.width, page.height)
    }
    private fun render() {
        val song=selected; val art=sleeves.getOrNull(selection)
        updateBackdrop()
        bottomSpace?.let { space ->
            val params = space.layoutParams as LinearLayout.LayoutParams
            val weight = if (song == null) .26f else .075f
            if (params.weight != weight) { params.weight = weight; space.layoutParams = params }
        }
        // Keep the sleeve, navigation and controls anchored across every track, even
        // when title/artist metadata wraps, is missing, or uses a different script.
        fun reserve(label: TextView, lines: Int) {
            val height = if (song == null) LinearLayout.LayoutParams.WRAP_CONTENT else label.lineHeight * lines
            val params = label.layoutParams
            if (params.height != height) { params.height=height; label.layoutParams=params }
        }
        reserve(bestLabel, 2)
        val block = if (song == null) LinearLayout.LayoutParams.WRAP_CONTENT else title.lineHeight * 2 + byline.lineHeight + dp(3)
        val welcomeGap = if (song == null && resources.configuration.screenHeightDp >= 620) dp(16) else 0
        titleBlock.setPadding(0,0,0,welcomeGap)
        titleBlock.layoutParams.let { if (it.height != block) { it.height = block; titleBlock.layoutParams = it } }
        title.gravity = Gravity.CENTER_HORIZONTAL
        title.isAccessibilityHeading = true
        title.text=art?.title ?: getString(if (loadedOnce) R.string.library_first_song else R.string.library_loading)
        byline.text=art?.artist ?: if (loadedOnce) getString(R.string.library_first_song_hint) else ""
        byline.maxLines=if (art==null) 3 else 1
        byline.visibility=if(byline.text.isNotEmpty()) View.VISIBLE else View.GONE
        val waiting=song!=null && song.id in converting
        val chart=song?.takeIf { !waiting }?.charts?.get(difficulty)
        val notes = chart?.notes?.size?.let { count -> getString(when (count) { 1 -> R.string.library_notes_one; in 2..4 -> R.string.library_notes_few; else -> R.string.library_notes_many }, points(count)) }
        duration.text = chart?.let { Icons.spanned("◷  ${clock(it.playingDuration)}") } ?: ""
        noteCount.text = notes.orEmpty()
        noteCount.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        strip.bind(chart)
        duration.contentDescription = chart?.let { getString(R.string.library_duration_description, clock(it.playingDuration), notes) }
        stats.visibility=if(chart!=null) View.VISIBLE else if(song!=null) View.INVISIBLE else View.GONE
        levels.visibility=if(song==null) View.GONE else View.VISIBLE
        Difficulty.entries.forEachIndexed { i,level ->
            val b=levels.getChildAt(i) as Button
            val chosen=level==difficulty
            StageStyle.button(b, if(chosen) LEVEL_COLORS[i] else AppLook.Library.LEVEL_FACE, if(chosen) BG else WHITE, radiusDp=13)
            b.isSelected=chosen; b.isEnabled=!libraryLocked
            // Task 8.1: the stars and medal of every difficulty, under its name.
            val record=song?.let { records[it.id]?.get(level) }
            val badge=cz.garon.pulselane.core.LevelBadge.of(level, record?.let { level.points(it.score) }, song?.previousBests?.get(level))
            b.text=levelText(levelName(level), badge, chosen)
            b.contentDescription=levelDescription(levelName(level), badge)
        }
        val best=song?.let { records[it.id]?.get(difficulty) }
        val previous=cz.garon.pulselane.core.PreviousBest.shown(song?.previousBests?.get(difficulty), best?.score)
        bestLabel.text=when {
            song==null -> ""
            song.mapError!=null -> song.mapError
            waiting && song.needsRecompute -> getString(R.string.library_maps_repairing)
            waiting -> getString(R.string.library_song_preparing)
            song.needsRecompute -> getString(R.string.library_maps_broken)
            chart?.notes.isNullOrEmpty() -> getString(R.string.library_no_onsets)
            best!=null && previous!=null -> getString(R.string.library_record_and_previous, points(difficulty.points(best.score)), points(previous.points(difficulty)))
            best!=null -> getString(R.string.library_record, points(difficulty.points(best.score)), points(difficulty.scoreLimit))
            previous!=null -> getString(R.string.library_record_previous, points(previous.points(difficulty)), points(difficulty.scoreLimit))
            else -> getString(R.string.library_unplayed)
        }
        bestLabel.setTextColor(if (best != null && !waiting && song?.mapError == null) GOLD else MUTED)
        bestLabel.visibility=if(song==null) View.GONE else View.VISIBLE
        cancel.visibility=if(importState.running) View.VISIBLE else View.GONE
        renderImportCard()
        navigation.visibility=if(song==null) View.GONE else View.VISIBLE
        add.visibility=if(song==null) View.GONE else View.VISIBLE
        add.isEnabled=!busy && converting.isEmpty()
        play.text=Icons.spanned(getString(if(song==null) R.string.library_play_add else R.string.library_play))
        play.contentDescription=getString(if(song==null) R.string.library_add_music else R.string.library_play_description)
        // Task 8.3: a song plays during an import too (the import waits for the game); adding music waits for the import.
        play.isEnabled=if (song==null) !busy else !libraryLocked && song.mapError==null && !waiting && !chart?.notes.isNullOrEmpty()
        play.alpha=if(play.isEnabled) 1f else .55f
        watch.visibility=if(song==null) View.GONE else View.VISIBLE
        watch.isEnabled=song != null && play.isEnabled; watch.alpha=if(watch.isEnabled) 1f else .55f
        demo.visibility=if(song==null && !busy) View.VISIBLE else View.GONE
        deck.isLongClickable=canDelete()
        pageNumber.text=if(song==null) "" else "${selection+1} / ${songs.size}"
        prev.isEnabled=!libraryLocked && selection>0; next.isEnabled=!libraryLocked && selection<songs.lastIndex
        search.isEnabled=!libraryLocked; search.alpha=if(search.isEnabled) 1f else .35f
        edit.isEnabled=canDelete(); edit.alpha=if(edit.isEnabled) 1f else .35f
        prev.alpha=if(prev.isEnabled) 1f else .30f; next.alpha=if(next.isEnabled) 1f else .30f
        deck.interactive=!libraryLocked && songs.size>1
        deck.isClickable=deck.interactive; deck.isFocusable=deck.interactive || deck.isLongClickable
        deck.importantForAccessibility=if(art==null) View.IMPORTANT_FOR_ACCESSIBILITY_NO else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        deck.contentDescription=art?.let { getString(if(songs.size>1) R.string.library_sleeve_swipe else R.string.library_sleeve, it.title) }
    }
    /** Task 8.7: deleting waits for imports and conversions, as adding music does. */
    private fun canDelete() = selected!=null && !busy && converting.isEmpty()
    /**
     * Task 8.7 and the review of 30. 11. 2026: holding the sleeve opens the song's panel in the import's look: its name to
     * change, or deleting it; nothing changes until "Uložit název" or "Smazat skladbu".
     */
    private fun confirmDelete(song: LibrarySong) {
        val art=sleeves.getOrNull(selection)
        val name=art?.title ?: song.title
        deletePanel?.dismiss()
        val (panel, body) = Panels.open(this, getString(R.string.delete_kicker), getString(R.string.song_panel_title, name),
            getString(R.string.song_panel_description)) { if (deletePanel === it) deletePanel = null }
        deletePanel = panel
        fun field(id: Int, value: String, hint: Int) = EditText(this).apply {
            this.id=id; setText(value); this.hint=getString(hint); setSingleLine()
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setTextColor(WHITE); setHintTextColor(MUTED); textSize=AppLook.Type.LEAD.toFloat(); background=Panels.cardFace(this@MainActivity)
            setPadding(dp(14),0,dp(14),0)
        }
        val title=field(R.id.rename_title, name, R.string.rename_title_hint)
        val artist=field(R.id.rename_artist, art?.artist ?: song.artist.orEmpty(), R.string.rename_artist_hint)
        body.addView(title, LinearLayout.LayoutParams(-1, dp(AppLook.Space.TOUCH)))
        body.addView(artist, LinearLayout.LayoutParams(-1, dp(AppLook.Space.TOUCH)).apply { topMargin=dp(8) })
        Panels.button(body, getString(R.string.rename_save), Panels.Look.PRIMARY, R.id.rename_confirm) {
            val newTitle=title.text.toString().trim(); val newArtist=artist.text.toString().trim()
            if (newTitle.isEmpty()) { title.error=getString(R.string.rename_empty); return@button }
            panel.dismiss()
            if (selected?.id != song.id || !canDelete()) return@button
            work(getString(R.string.rename_progress)) { repository.rename(song.id, newTitle, newArtist); load(song.id, getString(R.string.rename_done)) }
        }
        Panels.button(body, getString(R.string.delete_confirm), Panels.Look.DANGER, R.id.delete_confirm) {
            panel.dismiss()
            if (selected?.id != song.id || !canDelete()) return@button
            val nextId=(songs.getOrNull(selection+1) ?: songs.getOrNull(selection-1))?.id
            removingSongId=song.id
            music.stop()
            work(getString(R.string.delete_progress)) { repository.deleteSong(song.id); load(nextId) }
        }
        Panels.button(body, getString(R.string.action_cancel), Panels.Look.PLAIN, R.id.delete_cancel) { panel.dismiss() }
    }
    /** The library overview: a search field and the songs whose title or artist has every typed word; a tap selects one. */
    private fun searchDialog() {
        searchPanel?.dismiss()
        val (panel, body) = Panels.open(this, getString(R.string.search_kicker), getString(R.string.search_title), getString(R.string.search_description)) {
            if (searchPanel === it) searchPanel = null
        }
        searchPanel = panel
        val field = EditText(this).apply {
            id=R.id.search_field; hint=getString(R.string.search_hint); setSingleLine()
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(WHITE); setHintTextColor(MUTED); textSize=AppLook.Type.LEAD.toFloat(); background=Panels.cardFace(this@MainActivity)
            setPadding(dp(14),0,dp(14),0)
        }
        body.addView(field, LinearLayout.LayoutParams(-1, dp(AppLook.Space.TOUCH)))
        val results = LinearLayout(this).apply { id=R.id.search_results; orientation=LinearLayout.VERTICAL }
        field.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        field.setOnEditorActionListener { _, action, _ ->
            val first = results.getChildAt(0)
            action == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH && first?.isClickable == true && first.performClick()
        }
        body.addView(results, Panels.spacing(this, AppLook.Space.TEXT_GAP))
        fun show(query: String) {
            results.removeAllViews()
            // The name the carousel shows (the file's tags, "artist - title") counts as much as the stored one (review of 30. 11. 2026).
            val found = songs.indices.filter { i ->
                val art = sleeves.getOrNull(i)
                SongSearch.matches(query, songs[i].title + " " + art?.title.orEmpty(), listOfNotNull(songs[i].artist, art?.artist).joinToString(" "))
            }
            if (found.isEmpty()) results.addView(Panels.text(this, getString(R.string.search_none), AppLook.Type.LEAD, MUTED), Panels.spacing(this, AppLook.Space.TEXT_GAP))
            val matches = found.map { songs[it] to sleeves.getOrNull(it) }
            fun appendPage(start: Int) {
                val end = minOf(matches.size, start + SEARCH_ROWS)
                for (i in start until end) {
                    val (song, art) = matches[i]
                    results.addView(searchRow(song, art, panel), spaced(6))
                }
                if (end < matches.size) {
                    val more = button(getString(R.string.library_more, end, matches.size), CARD, WHITE)
                    more.setOnClickListener {
                        results.removeView(more)
                        appendPage(end)
                    }
                    results.addView(more, LinearLayout.LayoutParams(-1,dp(48)).apply { topMargin=dp(8) })
                }
            }
            appendPage(0)
        }
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { show(s?.toString().orEmpty()) }
        })
        show("")
    }

    /** One song of the overview, named as the carousel names it; a tap selects it there (by its id, as the library may have changed). */
    private fun searchRow(song: LibrarySong, art: SongSleeve?, panel: android.app.Dialog): View = LinearLayout(this).apply {
        val title = art?.title?.takeIf { it.isNotBlank() } ?: song.title
        val artist = art?.artist?.takeIf { it.isNotBlank() } ?: song.artist
        gravity=Gravity.CENTER_VERTICAL
        minimumHeight=dp(AppLook.Space.TOUCH)
        setPadding(dp(10),dp(8),dp(12),dp(8))
        background=android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(AppLook.Import.RIPPLE),
            Panels.cardFace(this@MainActivity), null)
        isClickable=true; isFocusable=true
        isSelected=song.id==selected?.id
        contentDescription=title + (artist?.let { ", $it" } ?: "")
        val thumb = FrameLayout(context).apply {
            background=GradientDrawable().apply {
                cornerRadius=dp(8).toFloat()
                setColor(SleeveCarousel.color(art?.displayHue?.toFloat() ?: 242f,.54f,.6f))
            }
            clipToOutline=true
            val bitmap = covers.cached(art)
            if (bitmap == null) {
                addView(label(title.take(1).uppercase(), AppLook.Type.HEADING, WHITE, true))
            } else addView(ImageView(context).apply {
                scaleType=ImageView.ScaleType.CENTER_CROP
                setImageBitmap(bitmap)
            })
        }
        addView(thumb, LinearLayout.LayoutParams(dp(40), dp(40)))
        val names = column()
        fun line(value: String, size: Int, color: Int, bold: Boolean=false) =
            label(value,size,color,bold).apply { gravity=Gravity.START; maxLines=1; ellipsize=TextUtils.TruncateAt.END }
        names.addView(line(title,AppLook.Type.LEAD,if(isSelected) AppLook.Palette.LIME else WHITE,true))
        if (!artist.isNullOrBlank()) names.addView(line(artist,AppLook.Type.SMALL,MUTED))
        addView(names,weighted().apply { marginStart=dp(12); marginEnd=dp(6) })
        if (isSelected) addView(label("",AppLook.Type.PLAY,AppLook.Palette.LIME).apply { text=Icons.spanned("✓") })
        else song.charts[difficulty]?.let { addView(label(clock(it.playingDuration),AppLook.Type.NOTE,MUTED)) }
        setOnClickListener {
            val index = songs.indexOfFirst { it.id == song.id }
            if (index >= 0 && !libraryLocked) {
                if (importState.running) browsedDuringImport = true
                selectSong(index)
            }
            panel.dismiss()
        }
    }

    private fun settingsDialog() {
        settingsPanel?.dismiss()
        val (panel, body) = Panels.open(this, getString(R.string.settings_kicker), getString(R.string.settings_title), getString(R.string.settings_description)) {
            if (settingsPanel === it) settingsPanel = null
        }
        settingsPanel = panel
        Panels.card(body).addView(Switch(this).apply {
            id=R.id.settings_strict; text=getString(R.string.settings_strict); textSize=AppLook.Type.LEAD.toFloat()
            setTextColor(AppLook.Palette.TEXT); minHeight=dp(AppLook.Space.TOUCH); switchPadding=dp(AppLook.Space.SWITCH_GAP); Panels.tint(this)
            isChecked=settings.getBoolean(GameActivity.STRICT_RUN,GameActivity.STRICT_RUN_DEFAULT)
            setOnCheckedChangeListener { _,v -> settings.edit().putBoolean(GameActivity.STRICT_RUN,v).apply() }
        }, LinearLayout.LayoutParams(-1,-2))
        // Task 8.11: the slider moves the audio offset of the output media plays through now; other outputs keep theirs.
        val calibration=Panels.card(body)
        var sync=SyncSettings.read(this)
        val output=SyncSettings.currentOutput(this)
        val value=sync.audioMs(output.key)
        val caption=Panels.text(this,calibrationText(output,value),AppLook.Type.LEAD,AppLook.Palette.TEXT,true)
        calibration.addView(caption, Panels.spacing(this,AppLook.Space.CAPTION_GAP))
        calibration.addView(SeekBar(this).apply {
            id=R.id.settings_calibration; contentDescription=getString(R.string.settings_calibration_description, output.label(this@MainActivity)); max=500; progress=value+250
            minHeight=dp(AppLook.Space.TOUCH); Panels.tint(this)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar,p: Int,fromUser: Boolean) {
                    caption.text=calibrationText(output,p-250)
                    if(fromUser) { sync=sync.withAudio(output.key,p-250); SyncSettings.write(this@MainActivity,sync) }
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }, LinearLayout.LayoutParams(-1,dp(AppLook.Space.TOUCH)))
        calibration.addView(Panels.text(this,getString(R.string.settings_calibration_hint),AppLook.Type.NOTE,AppLook.Palette.TEXT_MUTED).apply {
            setLineSpacing(dp(AppLook.Space.NOTE_GAP).toFloat(),1f)
        }, Panels.spacing(this,AppLook.Space.NOTE_GAP))
        // The results' suggestion moves the touch offset of every output (task 3.5): here it shows, with a way back, once
        // it is not zero. The slider above saves this same [sync], so the reset goes into it too.
        if (sync.inputMs != 0) {
            val touch=Panels.text(this,touchOffsetText(sync.inputMs),AppLook.Type.NOTE,AppLook.Palette.TEXT).apply { id=R.id.settings_touch_offset }
            calibration.addView(touch, Panels.spacing(this,AppLook.Space.CAPTION_GAP))
            lateinit var reset: Button
            reset=Panels.button(calibration, getString(R.string.settings_touch_reset), Panels.Look.PLAIN, R.id.settings_touch_reset) {
                sync=sync.withInput(0); SyncSettings.write(this,sync)
                touch.text=touchOffsetText(0); reset.isEnabled=false
            }
        }
        // Library backup: to a file the player picks, and back; not while songs are imported.
        val backup=Panels.card(body)
        backup.addView(Panels.text(this,getString(R.string.settings_backup_title),AppLook.Type.LEAD,AppLook.Palette.TEXT,true))
        backup.addView(Panels.text(this,getString(R.string.settings_backup_note),AppLook.Type.NOTE,AppLook.Palette.TEXT_MUTED).apply {
            setLineSpacing(dp(AppLook.Space.NOTE_GAP).toFloat(),1f)
        }, Panels.spacing(this,AppLook.Space.NOTE_GAP))
        val idle=!busy && !importState.running
        Panels.button(backup, getString(R.string.settings_backup), Panels.Look.PLAIN, R.id.settings_backup) {
            panel.dismiss()
            val day=java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date())
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, "PulseLane-zaloha-$day.zip"), SAVE_BACKUP)
        }.isEnabled=idle
        Panels.button(backup, getString(R.string.settings_restore), Panels.Look.PLAIN, R.id.settings_restore) {
            panel.dismiss()
            // Some file managers call a zip a plain binary file.
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")), OPEN_BACKUP)
        }.isEnabled=idle
        Panels.button(body, getString(R.string.action_done), Panels.Look.PRIMARY, R.id.settings_done) { panel.dismiss() }
    }
    private fun touchOffsetText(ms: Int) = getString(R.string.settings_touch_offset, if (ms > 0) "+$ms" else "$ms")
    /** Positive calibration makes the notes arrive later against the sound. */
    private fun calibrationText(output: SyncSettings.Output, ms: Int) = getString(R.string.settings_calibration, output.label(this), if (ms > 0) "+$ms" else "$ms")
    private fun ui(action: () -> Unit) = runOnUiThread { if(alive && !isFinishing) action() }
    private fun updatePreviewButton() {
        val muted=settings.getBoolean(MENU_MUTED,false)
        sound.text=Icons.spanned(if (muted) "\uE002" else "\uE001")
        sound.contentDescription=getString(if (muted) R.string.library_unmute else R.string.library_mute)
        sound.tooltipText=sound.contentDescription
        sound.setTextColor(if (muted) MUTED else AppLook.Palette.LIME)
    }
    private fun syncMenuMusic() {
        if (!resumed || !loadedOnce || returningFromGame) return
        if (importState.running || importStarting || settings.getBoolean(MENU_MUTED,false)) { music.stop(); return }
        val song = selected
        if (song == null) {
            music.play()
            return
        }
        if (song.id == removingSongId) return
        val source = runCatching { repository.audioFile(song.id) }.getOrNull()
        if (source == null) { music.stop(); return }
        // Difficulty changes should leave the same excerpt running.
        val chart = song.charts[Difficulty.NORMAL]
        val section = chart?.stages?.getOrNull(2)?.startSeconds ?: (chart?.durationSeconds ?: 0.0) * .35
        val note = chart?.notes?.minByOrNull { kotlin.math.abs(it.timeSeconds - section) }
        music.play(source, (note?.timeSeconds?.minus(.25) ?: section).coerceAtLeast(0.0),
            PlaybackIndex.parse(song.playbackMetadata)?.gain ?: 1.0, window = chart?.window)
    }
    override fun onResume() { super.onResume(); if (!uiInitialized) return; resumed=true
        updatePreviewButton()
        val played = selected
        // Another library screen (one opened by sharing over a game) deleted, renamed or restored songs meanwhile.
        if (loadedOnce && !libraryLocked && loadedRevision != SongRepository.revision) reload(selected?.id)
        advanceIfAsked()
        if(returningFromGame) {
            returningFromGame=false
            // The record of the song just played, also when "Další skladba" has selected the next one already. An import
            // in the background does not lock the library and does not stop this either (review of 30. 11. 2026).
            if (loadedOnce && !libraryLocked) played?.let { song ->
                background.execute {
                    val store=ScoreStore(applicationContext); val scores=song.charts.mapValues { store.best(it.value) }
                    ui { records=records+(song.id to scores); render() }
                }
            }
        }
        syncMenuMusic()
    }
    /**
     * Task 8.2: "Další skladba" on the results moves on to the next song (after the last, the first). An import running
     * meanwhile does not lock the library, so it does not stop this; a load or a backup does, and this waits for its end
     * instead of firing on some later return (review of 30. 11. 2026).
     */
    private fun advanceIfAsked() {
        val pulse=application as PulseApplication
        if (!pulse.advanceAfterGame || !loadedOnce || libraryLocked) return
        pulse.advanceAfterGame=false
        if (songs.size > 1) { if (selection < songs.lastIndex) deck.go(1) else selectSong(0) }
    }
    override fun onPause() { resumed=false; if (uiInitialized) music.stop(); super.onPause() }
    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); if (uiInitialized) { out.putString("selected",selected?.id); importMenu.save(out) } }
    override fun onDestroy() { searchPanel?.dismiss(); deletePanel?.dismiss(); settingsPanel?.dismiss(); if (uiInitialized) { importMenu.close(); imports.remove(importListener); music.stop() }; alive=false; artWorker.shutdownNow(); converter.shutdownNow(); background.shutdownNow(); super.onDestroy() }
    private fun column()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    /** Task 8.7: the window draws under the status and navigation bars (left, top, right, bottom insets from [barInsets]). */
    @Suppress("DEPRECATION")
    private fun drawUnderBars() {
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        else window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    @Suppress("DEPRECATION")
    private fun barInsets(insets: WindowInsets): IntArray = if (android.os.Build.VERSION.SDK_INT >= 30)
        insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).let { intArrayOf(it.left,it.top,it.right,it.bottom) }
    else intArrayOf(insets.systemWindowInsetLeft,insets.systemWindowInsetTop,insets.systemWindowInsetRight,insets.systemWindowInsetBottom)

    private fun row()=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
    private fun label(t: String,size: Int,color: Int,bold: Boolean=false)=TextView(this).apply {
        text=t; textSize=size.toFloat(); gravity=Gravity.CENTER; setTextColor(color); includeFontPadding=false
        if(bold) typeface=Typeface.create("sans-serif-medium",Typeface.BOLD)
    }
    /** Plays the selected song, or with [watch] lets the game play it itself (watch mode); the same level and map set. */
    private fun startGame(watch: Boolean) {
        val s=selected ?: return
        if (libraryLocked || s.mapError != null || s.id in converting || s.charts[difficulty]?.notes.isNullOrEmpty()) return
        (application as PulseApplication).launchSelection = PulseApplication.Selection(s, sleeves[selection])
        music.stop(); returningFromGame=true
        startActivity(Intent(this@MainActivity,GameActivity::class.java).putExtra(GameActivity.EXTRA_SONG_ID,s.id)
            .putExtra(GameActivity.EXTRA_DIFFICULTY,difficulty.name).putExtra(GameActivity.EXTRA_MAP_SET_ID,s.activeMapSetId)
            .putExtra(GameActivity.EXTRA_WATCH,watch))
    }

    private fun button(t: String,color: Int,foreground: Int)=Button(this).apply {
        text=Icons.spanned(t); isAllCaps=false; includeFontPadding=false; textSize=AppLook.Type.LEAD.toFloat(); gravity=Gravity.CENTER; setPadding(0,0,0,0)
        StageStyle.button(this, color, foreground, primary=color==AppLook.Palette.LIME, outline=color==CARD); minWidth=0; minimumWidth=0; minHeight=0; minimumHeight=0; stateListAnimator=null
    }
    /**
     * Task 8.3: the import card. While an import runs: a rounded card, the steps (done ones ticked, the current one
     * white and bold, the rest dimmed) and a bar halfway into the current step; otherwise only the message line.
     */
    private fun renderImportCard() {
        val step = importState.step.takeIf { importState.running }
        importCard.background = if (importState.running) GradientDrawable().apply { setColor(AppLook.Library.IMPORT_CARD); cornerRadius=dp(16).toFloat(); setStroke(dp(1),AppLook.Library.IMPORT_EDGE) } else null
        importCard.setPadding(if (importState.running) dp(12) else 0, if (importState.running) dp(8) else 0, if (importState.running) dp(8) else 0, if (importState.running) dp(10) else 0)
        importSteps.visibility = if (step != null) View.VISIBLE else View.GONE
        importBar.visibility = importSteps.visibility
        if (step == null) return
        ImportStep.entries.forEachIndexed { i, each ->
            val label = importSteps.getChildAt(i) as TextView
            label.text = if (i < step.ordinal) Icons.spanned("✓ ${getString(each.label)}") else getString(each.label)
            label.setTextColor(if (i == step.ordinal) WHITE else MUTED)
            label.alpha = if (i > step.ordinal) .5f else 1f
            label.typeface = if (i == step.ordinal) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        }
        importBar.progress = step.ordinal * 100 + 50
        importCard.contentDescription = getString(R.string.library_import_step, (step.ordinal + 1).toString(), ImportStep.entries.size.toString(), getString(step.label))
    }

    /** For instrumented tests (task 8.3): the titles of the library's songs and whether the library is busy with work of its own. */
    internal fun libraryTitles(): List<String> = sleeves.map { it.title }
    internal fun libraryBusyForTest(): Boolean = libraryBusy
    private fun levelName(level: Difficulty)=getString(LEVEL_NAMES[level.ordinal])
    /** Task 8.1: the difficulty's name over its five stars (earned ones lit) and, with a medal, a diamond in its colour. */
    private fun levelText(name: String, badge: cz.garon.pulselane.core.LevelBadge, chosen: Boolean): CharSequence {
        val lit=when { chosen -> BG; badge.previousMap -> MUTED; else -> GOLD }
        val unlit=if(chosen) AppLook.Library.STAR_UNLIT_CHOSEN else AppLook.Library.STAR_UNLIT
        val text=android.text.SpannableStringBuilder(name).append('\n')
        val line=text.length
        for (i in 0 until cz.garon.pulselane.core.LevelBadge.STARS) {
            val start=text.length
            text.append(if (i < badge.stars) "★" else "☆")
            text.setSpan(android.text.style.ForegroundColorSpan(if (i < badge.stars) lit else unlit), start, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (badge.medal!=Medal.NONE) {
            val start=text.length
            text.append(" ◆")
            text.setSpan(android.text.style.ForegroundColorSpan(if(chosen) BG else GameActivity.medalColor(badge.medal)), start, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        text.setSpan(android.text.style.RelativeSizeSpan(.78f), line, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return Icons.spanned(text)
    }
    private fun levelDescription(name: String, badge: cz.garon.pulselane.core.LevelBadge): String = when {
        !badge.played -> getString(R.string.level_unplayed, name)
        else -> listOfNotNull(name, if (badge.previousMap) getString(R.string.level_previous_map) else null, getString(R.string.level_stars, badge.stars.toString(), cz.garon.pulselane.core.LevelBadge.STARS.toString()),
            badge.medal.takeIf { it != Medal.NONE }?.let { GameActivity.medalName(this, it).lowercase() }).joinToString(", ")
    }
    private fun TextView.iconSize(size: Int) = setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, size.toFloat())
    private fun spaced(top: Int)=LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(top) }
    private fun weighted()=LinearLayout.LayoutParams(0,-2,1f)
    private fun dp(v: Int)=(v*resources.displayMetrics.density).roundToInt()
    companion object {
        /** Tests hold the background conversion here to look at the library while songs wait; turn 0 starts first (task 2.4). */
        @Volatile internal var beforeConversion: ((LibrarySong, Int) -> Unit)? = null
        private const val MENU_MUTED="menu_muted"
        private const val SHARE_CONSUMED = "cz.garon.pulselane.SHARE_CONSUMED"
        private const val PICK_AUDIO=10
        private const val SAVE_BACKUP=21
        private const val OPEN_BACKUP=22
        // Task 8.12: the library's palette lives in AppLook; these names stay for the screens that use them.
        const val BG=AppLook.Palette.BACKGROUND
        const val CARD=AppLook.Palette.LIBRARY_CARD
        const val WHITE=AppLook.Palette.TEXT
        const val MUTED=AppLook.Palette.TEXT_SOFT
        const val ACCENT=AppLook.Palette.MINT
        const val GOLD=AppLook.Palette.GOLD
        val LEVEL_COLORS=AppLook.Palette.LEVELS
        val STAGE_COLORS=AppLook.Palette.STAGES
        /** Task 8.12: the names of the difficulties, in [Difficulty] order. */
        val LEVEL_NAMES=intArrayOf(R.string.level_easy,R.string.level_normal,R.string.level_hard,R.string.level_extreme)
        /** Entries inflated in each page of the overview. */
        const val SEARCH_ROWS = 80
        fun points(v: Int)=String.format(Locale.ROOT,"%,d",v).replace(',',' ')
        fun clock(s: Double)=String.format(Locale.ROOT,"%d:%02d",s.toInt()/60,s.toInt()%60)
    }
}
