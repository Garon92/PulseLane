package cz.garon.pulselane

import java.io.Closeable
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Two bounded stages, controlled exclusively by the creating thread.
 * Preparation may overlap consumption, but only the FIFO head can be prepared ahead.
 * Ownership transfers prepare -> queue -> consumer; every prepared resource is closed once.
 */
internal class ImportPipeline<J, P : Closeable, R>(
    private val key: (J) -> String,
    private val requiresPreparation: (J) -> Boolean,
    private val prepare: (J, () -> Boolean, (String) -> Unit) -> P,
    private val consume: (J, P?, () -> Boolean, (String) -> Unit) -> R,
    private val dispatch: (() -> Unit) -> Unit,
    private val changed: (Snapshot) -> Unit,
    private val completed: (J, Result<R>) -> Unit,
    private val idle: () -> Unit,
    private val capacity: Int = 20,
    private val prefetch: Boolean = true,
) : Closeable {
    data class Snapshot(
        val running: Boolean,
        val cancelling: Boolean,
        val waiting: Int,
        val downloading: Boolean,
        val processing: Boolean,
        val prefetched: Int,
        val downloadMessage: String,
        val processMessage: String,
    )

    private inner class Entry(val job: J) {
        val cancelled = AtomicBoolean(false)
        var prepared: P? = null
        var preparationDone = false
        var preparationError: Throwable? = null
        var message = "Připravuji skladbu…"
    }

    private val owner = Thread.currentThread()
    private val downloadWorker = Executors.newSingleThreadExecutor { Thread(it, "import-download") }
    private val mapWorker = Executors.newSingleThreadExecutor { Thread(it, "import-maps") }
    private val queue = ArrayDeque<Entry>()
    private var downloading: Entry? = null
    private var processing: Entry? = null
    private var closed = false
    private var idleReported = true

    val snapshot: Snapshot get() = Snapshot(
        running = processing != null || downloading != null || queue.isNotEmpty(),
        cancelling = processing?.cancelled?.get() == true || downloading?.cancelled?.get() == true,
        waiting = queue.count { it !== downloading },
        downloading = downloading != null,
        processing = processing != null,
        prefetched = queue.count { it.prepared != null },
        downloadMessage = downloading?.message.orEmpty(),
        processMessage = processing?.message.orEmpty(),
    )

    /** Returns the number of new identities. Cancelled active work does not reserve a key. */
    fun enqueue(jobs: List<J>): Int {
        checkOwner()
        check(!closed)
        require(jobs.isNotEmpty()) { "Chybí odkaz nebo zvukový soubor." }
        val reserved = queue.mapTo(mutableSetOf()) { key(it.job) }
        listOfNotNull(processing, downloading).filterNot { it.cancelled.get() }.forEach { reserved.add(key(it.job)) }
        val additions = jobs.distinctBy(key).filter { key(it) !in reserved }
        require(reserved.size + additions.size <= capacity) { "Ve frontě může být nejvýše $capacity skladeb." }
        additions.forEach { queue.addLast(Entry(it)) }
        if (additions.isNotEmpty()) idleReported = false
        pump()
        return additions.size
    }

    fun cancel() {
        checkOwner()
        processing?.cancelled?.set(true)
        downloading?.cancelled?.set(true)
        queue.forEach { it.cancelled.set(true); discard(it) }
        queue.clear()
        pump()
    }

    private fun pump() {
        checkOwner()
        if (closed) return
        while (processing == null && queue.isNotEmpty()) {
            val next = queue.first
            if (requiresPreparation(next.job) && !next.preparationDone) break
            queue.removeFirst()
            val error = next.preparationError
            if (error != null) completed(next.job, Result.failure(error)) else startConsumer(next)
        }
        val next = queue.peekFirst()
        if (downloading == null && next != null && requiresPreparation(next.job) && !next.preparationDone &&
            (prefetch || processing == null)) startDownload(next)
        val current = snapshot
        check(current.prefetched <= 1)
        changed(current)
        if (!current.running && !idleReported) {
            idleReported = true
            idle()
        }
    }

    private fun startDownload(entry: Entry) {
        downloading = entry
        entry.message = "Připravuji stahování…"
        downloadWorker.execute {
            val cancelled = { entry.cancelled.get() || Thread.currentThread().isInterrupted }
            val result = runCatching {
                if (cancelled()) throw CancellationException()
                prepare(entry.job, cancelled) { message -> dispatch {
                    if (!closed && downloading === entry && !entry.cancelled.get()) {
                        entry.message = message; changed(snapshot)
                    }
                } }
            }
            dispatch {
                checkOwner()
                if (downloading === entry) downloading = null
                if (closed || entry.cancelled.get() || entry !in queue) {
                    result.getOrNull()?.close()
                } else {
                    entry.preparationDone = true
                    entry.prepared = result.getOrNull()
                    entry.preparationError = result.exceptionOrNull()
                }
                pump()
            }
        }
    }

    private fun startConsumer(entry: Entry) {
        processing = entry
        entry.message = "Připravuji skladbu…"
        val resource = entry.prepared
        entry.prepared = null // The worker owns it from this point, including during cancellation.
        mapWorker.execute {
            // Task 8.3: decoding, analysis and mapping run at a low priority and wait while a game is on screen.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val cancelled = PlayGate.gated { entry.cancelled.get() || Thread.currentThread().isInterrupted }
            val progress: (String) -> Unit = { message -> dispatch {
                if (!closed && processing === entry && !entry.cancelled.get()) {
                    entry.message = message; changed(snapshot)
                }
            } }
            val result = runCatching {
                fun run(): R {
                    if (cancelled()) throw CancellationException()
                    return consume(entry.job, resource, cancelled, progress)
                }
                if (resource == null) run() else resource.use { run() }
            }
            dispatch {
                checkOwner()
                if (processing === entry) processing = null
                if (!closed) {
                    // A successful atomic publication immediately before cancel remains a success.
                    if (result.isSuccess || !entry.cancelled.get()) completed(entry.job, result)
                    pump()
                }
            }
        }
    }

    private fun discard(entry: Entry) {
        val resource = entry.prepared
        entry.prepared = null
        resource?.close()
    }

    override fun close() {
        checkOwner()
        if (closed) return
        closed = true
        processing?.cancelled?.set(true)
        downloading?.cancelled?.set(true)
        queue.forEach { it.cancelled.set(true); discard(it) }
        queue.clear()
        downloadWorker.shutdownNow()
        mapWorker.shutdownNow()
        // Active consumers close their own resource; late preparation callbacks close theirs.
    }

    private fun checkOwner() = check(Thread.currentThread() === owner) { "Import pipeline must be controlled on its owner thread" }
}
