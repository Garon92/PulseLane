package cz.garon.pulselane

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import cz.garon.pulselane.core.SourceLink
import java.util.concurrent.CancellationException

/** A finite user-started queue. No accounts, polling, boot receiver or automatic retries. */
class ImportService : Service() {
    private sealed class Job(val key: String) {
        /** Task 8.8: [name] is the title and artist the shared link named, kept instead of the video's title. */
        class Link(val url: String, val name: SongName? = null) : Job(url)
        class Audio(val uri: Uri) : Job(uri.toString())
        data object Demo : Job("demo")
    }

    private val main = Handler(Looper.getMainLooper())
    /** A link's preparation: its downloaded audio, or (task 8.8) the song already downloaded from the same link. */
    private class Prepared(val audio: DownloadedAudio?, val known: LibrarySong?) : java.io.Closeable {
        override fun close() { audio?.close() }
    }

    private lateinit var pipeline: ImportPipeline<Job, Prepared, LibrarySong>
    /** Task 8.8: links and files whose song was already in the library, until their result is counted (worker to main thread). */
    private val known = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var alreadyIn = 0
    private var destroyed = false
    private var cancelledBatch = false
    private var completed = 0
    private var failures = 0
    private var lastError = ""
    private var lastSong: String? = null
    private var lastStartId = 0
    private var lastNotification = 0L
    private var lastWakeLockRefresh = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private val monitor get() = (application as PulseApplication).imports
    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.import_channel), NotificationManager.IMPORTANCE_LOW)
            .apply { setSound(null, null) })
        pipeline = ImportPipeline(
            key = Job::key,
            requiresPreparation = { it is Job.Link },
            prepare = { job, cancelled, progress ->
                val link = job as Job.Link
                SongRepository(applicationContext).findBySource(link.url)?.let { Prepared(null, it) }
                    ?: Prepared(EmbeddedAudioDownloader.download(applicationContext, link.url, cancelled, progress), null)
            },
            consume = { job, audio, cancelled, progress ->
                val repository = SongRepository(applicationContext)
                when (job) {
                    is Job.Link -> requireNotNull(audio).let { prepared ->
                        if (prepared.known == null) repository.importDownloaded(requireNotNull(prepared.audio).named(job.name), cancelled, progress)
                        // The song was found before the link's turn came and can be gone by now (deleted while the queue ran).
                        // Nothing was downloaded for it, so the link is shared again rather than a missing song reported ready.
                        else (repository.findBySource(job.url) ?: error(getString(R.string.import_known_gone))).also { known += job.key }
                    }
                    is Job.Audio -> {
                        // A file whose audio the library has gives back that song (review of 30. 11. 2026): no new song.
                        val started = System.currentTimeMillis()
                        repository.importUri(job.uri, cancelled, progress).also { if (it.createdAt < started) known += job.key }
                    }
                    Job.Demo -> repository.createDemo(cancelled, progress)
                }
            },
            dispatch = { action -> main.post { action() }; Unit },
            changed = { state -> if (!destroyed && state.running) publish(state) },
            completed = { job, result ->
                val wasKnown = known.remove(job.key)
                result.fold({ song -> completed++; lastSong = song.id; if (wasKnown) alreadyIn++ }, { error ->
                    if (error !is CancellationException) {
                        failures++
                        lastError = when (error) {
                            is SecurityException, is java.io.FileNotFoundException -> getString(R.string.import_no_access)
                            else -> FailureText.of(this, error, R.string.import_failed)
                        }
                    }
                })
            },
            idle = { if (!destroyed) finishBatch() },
            capacity = MAX_QUEUE,
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == CANCEL) {
            cancelQueue()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION, notification(getString(R.string.library_import_starting), true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (!pipeline.snapshot.running) {
            completed = 0; failures = 0; lastError = ""; lastSong = null; cancelledBatch = false; alreadyIn = 0
        }
        try {
            val jobs = mutableListOf<Job>()
            intent?.getStringExtra(URL)?.let { jobs.add(Job.Link(SourceLink.parse(it).canonicalUrl, nameOf(intent))) }
            @Suppress("DEPRECATION")
            intent?.getParcelableArrayListExtra<Uri>(FILES)?.forEach {
                require(it.scheme == "content" || it.scheme == "file") { getString(R.string.import_pick_file) }
                jobs.add(Job.Audio(it))
            }
            if (intent?.getBooleanExtra(DEMO, false) == true) jobs.add(Job.Demo)
            // Cancelled active work does not reserve the same identity for a new share.
            if (pipeline.enqueue(jobs) > 0) cancelledBatch = false
        } catch (error: IllegalArgumentException) {
            failures++; lastError = error.message ?: getString(R.string.import_not_started)
            if (!pipeline.snapshot.running) finishBatch() else publish(pipeline.snapshot)
        }
        return START_NOT_STICKY
    }

    private fun cancelQueue() {
        cancelledBatch = true
        if (!pipeline.snapshot.running) finishBatch() else pipeline.cancel()
    }

    private fun publish(current: ImportPipeline.Snapshot) {
        val message = when {
            current.cancelling -> getString(R.string.import_cancelling)
            current.processing && current.downloading -> current.processMessage +
                " · " + getString(R.string.import_next_song, current.downloadMessage.replaceFirstChar { it.lowercase() })
            current.processing -> current.processMessage + if (current.prefetched > 0) " · " + getString(R.string.import_next_downloaded) else ""
            current.downloading -> current.downloadMessage
            else -> getString(R.string.import_preparing_song)
        }
        val state = monitor.state.copy(running = true, cancelling = current.cancelling, message = message,
            waiting = current.waiting, songId = lastSong, downloading = current.downloading,
            processing = current.processing, prefetched = current.prefetched,
            step = ImportStep.of(current.downloading, current.processing, current.processMessage))
        monitor.publish(state)
        val now = android.os.SystemClock.elapsedRealtime()
        if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PulseLane:import").apply { setReferenceCounted(false) }
        if (wakeLock?.isHeld != true || now - lastWakeLockRefresh >= 60_000) {
            wakeLock?.acquire(15 * 60 * 1000L)
            lastWakeLockRefresh = now
        }
        if (now - lastNotification >= 400) {
            notifications.notify(NOTIFICATION, notification(displayMessage(this, state), true))
            lastNotification = now
        }
    }

    private fun finishBatch() {
        releaseWakeLock()
        val summary = when {
            cancelledBatch -> if (completed > 0) getString(R.string.import_cancelled_some, completed.toString()) else getString(R.string.import_cancelled)
            failures > 0 -> if (completed > 0) getString(R.string.import_partly, completed.toString(), (completed + failures).toString(), lastError) else lastError
            completed == 1 && alreadyIn == 1 -> getString(R.string.import_known)
            completed == 1 -> getString(R.string.import_ready)
            completed > 1 && alreadyIn == completed -> getString(R.string.import_known_all)
            completed > 1 && alreadyIn > 0 -> getString(R.string.import_ready_some_known, (completed - alreadyIn).toString(), alreadyIn.toString())
            completed > 1 -> getString(if (completed <= 4) R.string.import_ready_few else R.string.import_ready_many, completed.toString())
            else -> ""
        }
        monitor.publish(ImportMonitor.State(message = summary, songId = lastSong, revision = monitor.state.revision + 1))
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (summary.isNotBlank()) notifications.notify(RESULT_NOTIFICATION, notification(summary, false))
        stopSelfResult(lastStartId)
    }

    private fun notification(text: String, running: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, openIntent(this), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(if (running) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.import_notification_title)).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(open)
            .setOngoing(running).setAutoCancel(!running).setOnlyAlertOnce(true)
            .apply {
                if (running) {
                    setProgress(0, 0, true)
                    addAction(Notification.Action.Builder(null, getString(R.string.action_cancel), PendingIntent.getService(this@ImportService, 1,
                        Intent(this@ImportService, ImportService::class.java).setAction(CANCEL),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build())
                }
            }.build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        destroyed = true; pipeline.close(); releaseWakeLock()
        monitor.publish(ImportMonitor.State(message = getString(R.string.import_timed_out), songId = lastSong,
            revision = monitor.state.revision + 1))
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    override fun onDestroy() {
        destroyed = true; pipeline.close(); releaseWakeLock()
        if (monitor.state.running) monitor.publish(ImportMonitor.State(message = getString(R.string.import_stopped),
            songId = lastSong, revision = monitor.state.revision + 1))
        super.onDestroy()
    }

    private fun releaseWakeLock() { wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null }

    companion object {
        /**
         * Task 8.8: the notification opens the app as its launcher icon does: an open task comes to the front as it is, so a
         * game on top of the library keeps running (CLEAR_TOP used to finish it); without a task the library starts.
         */
        internal fun openIntent(context: Context): Intent =
            Intent.makeMainActivity(android.content.ComponentName(context, MainActivity::class.java)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        private const val CHANNEL = "music_import"
        private const val NOTIFICATION = 1801
        private const val RESULT_NOTIFICATION = 1802
        private const val URL = "source_url"
        private const val TITLE = "source_title"
        private const val ARTIST = "source_artist"
        private const val FILES = "source_files"
        private const val DEMO = "demo"
        private const val CANCEL = "cz.garon.pulselane.CANCEL_IMPORT"
        const val MAX_QUEUE = 20

        internal fun displayMessage(context: Context, state: ImportMonitor.State): String = state.message +
            if (state.waiting > 0) " · " + context.getString(R.string.import_waiting, state.waiting.toString()) else ""

        internal fun enqueueLink(context: Context, text: String, name: SongName? = null) {
            context.startForegroundService(linkIntent(context, text, name))
        }

        /** The service intent for one link; task 8.8: with the title and artist the shared link named. */
        internal fun linkIntent(context: Context, text: String, name: SongName? = null): Intent =
            Intent(context, ImportService::class.java).putExtra(URL, SourceLink.parse(text).canonicalUrl).apply {
                if (name != null) putExtra(TITLE, name.title).putExtra(ARTIST, name.artist)
            }

        /** The title and artist a link intent carries, or null. */
        internal fun nameOf(intent: Intent): SongName? = SongName.of(intent.getStringExtra(TITLE), intent.getStringExtra(ARTIST))

        fun enqueueFiles(context: Context, files: List<Uri?>) {
            require(files.isNotEmpty() && files.size <= MAX_QUEUE) { context.getString(R.string.import_too_many, MAX_QUEUE.toString()) }
            val uris = files.filterNotNull().distinct()
            val intent = Intent(context, ImportService::class.java)
                .putParcelableArrayListExtra(FILES, ArrayList(uris)).putExtra(DEMO, files.any { it == null })
            if (uris.isNotEmpty()) {
                intent.clipData = ClipData.newRawUri("Hudba", uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startForegroundService(intent)
        }

        fun cancel(context: Context) {
            context.startService(Intent(context, ImportService::class.java).setAction(CANCEL))
        }
    }
}
