package cz.garon.pulselane

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Controlled stage boundaries prove ownership/scheduling, not network throughput. */
@RunWith(AndroidJUnit4::class)
class ImportPipelineInstrumentedTest {
    @Test fun onePreparationOverlapsOneConsumerWithOnlyOneReadyItemAndFifoResults() {
        val releaseA = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val enteredA = CountDownLatch(1)
        Harness(prepareHook = { job, _ -> if (job.key == "b") assertTrue(enteredA.await(10, TimeUnit.SECONDS)) },
            consumeHook = { job, _ -> when (job.key) {
                "a" -> { enteredA.countDown(); releaseA.await() }; "b" -> releaseB.await()
            } }).use { h ->
            try {
                h.enqueue(Item("a"), Item("b"), Item("c"))
                h.await("b is ready while a is still consuming") { h.snapshot.get()?.prefetched == 1 && h.consumed.contains("a") }
                assertEquals(listOf("a", "b"), h.prepared.toList())
                assertTrue(h.results.isEmpty())
                assertEquals(2, h.liveResources.get())
                assertEquals(1, h.enqueue(Item("a"), Item("b"), Item("d")))
                releaseA.countDown()
                h.await("c is ready while b is consuming") { h.consumed.contains("b") && h.prepared.contains("c") && h.snapshot.get()?.prefetched == 1 }
                assertEquals(listOf("a"), h.results.map { it.first })
                assertFalse(h.prepared.contains("d"))
                releaseB.countDown()
                h.awaitIdle()
                assertEquals(listOf("a", "b", "c", "d"), h.results.map { it.first })
                assertTrue(h.results.all { it.second.isSuccess })
                assertEquals(1, h.maxPreparing.get())
                assertEquals(1, h.maxConsuming.get())
                assertEquals(2, h.maxPhases.get())
                assertEquals(2, h.maxResources.get())
                assertTrue(h.resources.all { it.closes.get() == 1 })
                assertEquals(0, h.liveResources.get())
            } finally { releaseA.countDown(); releaseB.countDown() }
        }
    }

    @Test fun cancelDisposesLatePreparationAndAllowsTheSameIdentityToBeQueuedAgain() {
        val releaseOldA = CountDownLatch(1)
        val releaseOldB = CountDownLatch(1)
        val aConsumes = AtomicInteger()
        Harness(prepareHook = { job, _ -> if (job.key == "b") releaseOldB.await() },
            consumeHook = { job, _ -> if (job.key == "a" && aConsumes.incrementAndGet() == 1) releaseOldA.await() }).use { h ->
            try {
                h.enqueue(Item("a"), Item("b"), Item("c"))
                h.await("a consumes and b prepares") { h.consumed.contains("a") && h.prepared.contains("b") }
                h.cancel()
                assertEquals(1, h.enqueue(Item("a")))
                assertTrue(h.snapshot.get()!!.cancelling)
                assertEquals(1, h.snapshot.get()!!.waiting)
                releaseOldB.countDown()
                h.await("fresh a is ready behind cancelled old a") { h.prepared.count { it == "a" } == 2 && h.snapshot.get()?.prefetched == 1 }
                assertEquals(1, h.resources.single { it.key == "b" }.closes.get())
                assertFalse(h.prepared.contains("c"))
                releaseOldA.countDown()
                h.awaitIdle()
                assertEquals(listOf("a"), h.results.map { it.first })
                assertTrue(h.results.single().second.isSuccess)
                assertEquals(2, h.consumed.count { it == "a" })
                assertTrue(h.resources.all { it.closes.get() == 1 })
                assertEquals(0, h.liveResources.get())
            } finally { releaseOldA.countDown(); releaseOldB.countDown() }
        }
    }

    @Test fun preparationFailureWaitsForEarlierResultAndCapacityIncludesActiveWork() {
        val releaseA = CountDownLatch(1)
        Harness(capacity = 2, prepareHook = { job, _ -> if (job.key == "b") throw IOException("known preparation failure") },
            consumeHook = { job, _ -> if (job.key == "a") releaseA.await() }).use { h ->
            try {
                h.enqueue(Item("a", download = false), Item("b"))
                h.await("later preparation failed while earlier local item consumes") { h.prepared.contains("b") && h.preparing.get() == 0 }
                assertTrue(h.results.isEmpty())
                assertEquals(0, h.enqueue(Item("a", download = false), Item("b")))
                try { h.enqueue(Item("c")); fail("Active plus pending work must respect capacity") }
                catch (_: IllegalArgumentException) { /* expected */ }
                releaseA.countDown()
                h.awaitIdle()
                assertEquals(listOf("a", "b"), h.results.map { it.first })
                assertTrue(h.results[0].second.isSuccess)
                assertTrue(h.results[1].second.exceptionOrNull() is IOException)
                assertEquals(listOf("a"), h.consumed.toList())
                assertFalse(h.prepared.contains("c"))
            } finally { releaseA.countDown() }
        }
    }

    @Test fun shutdownNeverClosesAResourceStillOwnedByItsConsumer() {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val h = Harness(consumeHook = { job, _ -> if (job.key == "a") {
            entered.countDown()
            // Model an in-flight decoder/analysis that cannot stop at this exact instruction.
            var interrupted = false
            while (release.count > 0) try { release.await() } catch (_: InterruptedException) { interrupted = true }
            if (interrupted) Thread.currentThread().interrupt()
        } })
        try {
            h.enqueue(Item("a"), Item("b"))
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            h.await("b was prepared") { h.snapshot.get()?.prefetched == 1 }
            val a = h.resources.single { it.key == "a" }
            val b = h.resources.single { it.key == "b" }
            h.close()
            assertEquals("Queued resource is released immediately", 1, b.closes.get())
            assertEquals("Active worker still owns its resource", 0, a.closes.get())
            release.countDown()
            h.await("active consumer releases its own resource") { a.closes.get() == 1 }
            assertTrue("A destroyed owner receives no new result", h.results.isEmpty())
            assertEquals(0, h.liveResources.get())
        } finally { release.countDown(); h.close() }
    }

    private data class Item(val key: String, val download: Boolean = true)

    private class Harness(
        capacity: Int = 20,
        prepareHook: (Item, () -> Boolean) -> Unit = { _, _ -> },
        consumeHook: (Item, () -> Boolean) -> Unit = { _, _ -> },
    ) : Closeable {
        val prepared = CopyOnWriteArrayList<String>()
        val consumed = CopyOnWriteArrayList<String>()
        val results = CopyOnWriteArrayList<Pair<String, Result<String>>>()
        val resources = CopyOnWriteArrayList<Lease>()
        val preparing = AtomicInteger()
        private val consuming = AtomicInteger()
        val maxPreparing = AtomicInteger()
        val maxConsuming = AtomicInteger()
        val maxPhases = AtomicInteger()
        val liveResources = AtomicInteger()
        val maxResources = AtomicInteger()
        val snapshot = AtomicReference<ImportPipeline.Snapshot>()
        private val idle = CountDownLatch(1)
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val main = Handler(Looper.getMainLooper())
        private lateinit var pipeline: ImportPipeline<Item, Lease, String>
        init {
            instrumentation.runOnMainSync {
                pipeline = ImportPipeline(
                    key = Item::key, requiresPreparation = Item::download,
                    prepare = { job, cancelled, _ ->
                        val active = preparing.incrementAndGet(); maxPreparing.accumulateAndGet(active, ::maxOf)
                        maxPhases.accumulateAndGet(active + consuming.get(), ::maxOf)
                        prepared.add(job.key)
                        try {
                            prepareHook(job, cancelled)
                            Lease(job.key, liveResources).also {
                                maxResources.accumulateAndGet(liveResources.get(), ::maxOf); resources.add(it)
                            }
                        } finally { preparing.decrementAndGet() }
                    },
                    consume = { job, resource, cancelled, _ ->
                        val active = consuming.incrementAndGet(); maxConsuming.accumulateAndGet(active, ::maxOf)
                        maxPhases.accumulateAndGet(active + preparing.get(), ::maxOf)
                        consumed.add(job.key)
                        try {
                            if (job.download) assertEquals(0, requireNotNull(resource).closes.get())
                            consumeHook(job, cancelled)
                            if (cancelled()) throw CancellationException()
                            job.key
                        } finally { consuming.decrementAndGet() }
                    },
                    dispatch = { action -> main.post { action() }; Unit }, changed = snapshot::set,
                    completed = { job, result -> results.add(job.key to result) }, idle = { idle.countDown() }, capacity = capacity,
                )
            }
        }
        fun enqueue(vararg jobs: Item): Int {
            var result = 0
            var error: Throwable? = null
            instrumentation.runOnMainSync { try { result = pipeline.enqueue(jobs.toList()) } catch (caught: Throwable) { error = caught } }
            error?.let { throw it }
            return result
        }
        fun cancel() = instrumentation.runOnMainSync { pipeline.cancel() }
        fun awaitIdle() { assertTrue("Pipeline reaches idle", idle.await(15, TimeUnit.SECONDS)) }
        fun await(reason: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10)
            assertTrue(reason, condition())
        }
        override fun close() = instrumentation.runOnMainSync { pipeline.close() }
    }

    private class Lease(val key: String, private val live: AtomicInteger) : Closeable {
        val closes = AtomicInteger()
        init { live.incrementAndGet() }
        override fun close() { check(closes.incrementAndGet() == 1); live.decrementAndGet() }
    }
}
