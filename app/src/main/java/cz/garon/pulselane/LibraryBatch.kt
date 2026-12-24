package cz.garon.pulselane

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** All activity instances share the limit. A worker owns at most one decoded song. */
internal object LibraryBatch {
    private val runtime = Runtime.getRuntime()
    // A ten-minute import can need tens of MiB for decoded PCM, FFT and the old/new maps.
    private val heapSlots = ((runtime.maxMemory() / (1024 * 1024) - 64) / 64).toInt()
    val width = minOf(runtime.availableProcessors(), heapSlots, 4).coerceAtLeast(1)
    private val pool = Executors.newFixedThreadPool(width) { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "PulseLane library")
    }

    fun <T,R> map(items: List<T>, action: (Int,T) -> R): List<R> {
        if (items.isEmpty()) return emptyList()
        val jobs = items.mapIndexed { i, item -> pool.submit(Callable { action(i,item) }) }
        try {
            return jobs.map { it.get() }
        } catch (error: ExecutionException) {
            throw (error.cause ?: error)
        } finally {
            jobs.forEach { if (!it.isDone) it.cancel(true) }
        }
    }
}
