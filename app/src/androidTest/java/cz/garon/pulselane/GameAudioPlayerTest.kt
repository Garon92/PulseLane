package cz.garon.pulselane

import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.sin

/** Playback is opt-in: run only in this project's -no-window -no-audio AVD. */
@RunWith(AndroidJUnit4::class)
class GameAudioPlayerTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun missingSourceReportsAnErrorOnMainThread() {
        val failed = CountDownLatch(1)
        val mainCallback = AtomicBoolean(false)
        val error = AtomicReference<String>()
        val player = GameAudioPlayer(context, File(context.cacheDir, "missing-${UUID.randomUUID()}.wav"),
            object : GameAudioPlayer.Listener {
                override fun onError(message: String) {
                    mainCallback.set(Looper.myLooper() == Looper.getMainLooper())
                    error.set(message)
                    failed.countDown()
                }
            })
        try {
            player.prepare()
            assertTrue("Error callback", failed.await(15, TimeUnit.SECONDS))
            assertTrue(mainCallback.get())
            assertFalse(error.get().isNullOrBlank())
            assertEquals(GameAudioPlayer.State.ERROR, player.state)
            assertEquals(0.0, player.positionSeconds(), 0.0)
        } finally { player.release() }
        assertEquals(GameAudioPlayer.State.RELEASED, player.state)
    }

    @Test fun releaseCancelsQueuedPreparationCallbacks() {
        withWave { file ->
            val callbacks = AtomicInteger()
            lateinit var player: GameAudioPlayer
            instrumentation.runOnMainSync {
                player = GameAudioPlayer(context, file, object : GameAudioPlayer.Listener {
                    override fun onReady(durationSeconds: Double) { callbacks.incrementAndGet() }
                    override fun onStateChanged(state: GameAudioPlayer.State) { callbacks.incrementAndGet() }
                    override fun onError(message: String) { callbacks.incrementAndGet() }
                })
                player.prepare()
                player.release()
                player.release()
            }
            SystemClock.sleep(200)
            instrumentation.waitForIdleSync()
            assertEquals(GameAudioPlayer.State.RELEASED, player.state)
            assertEquals("No stale callbacks reach a destroyed owner", 0, callbacks.get())
        }
    }

    @Test fun playbackUsesEventTimeFreezesWhenPausedAndCompletesAfterSeek() {
        requireSilentPlaybackOptIn()
        ActivityScenario.launch(MainActivity::class.java).use {
            withWave { file ->
                val ready = CountDownLatch(1)
                val sought = CountDownLatch(1)
                val completed = CountDownLatch(1)
                val error = AtomicReference<String>()
                val allCallbacksOnMain = AtomicBoolean(true)
                val delayCompletionDelivery = AtomicBoolean(false)
                val completionDeliveredAt = AtomicLong()
                val firstPlayingCallbackAt = AtomicLong()
                lateinit var player: GameAudioPlayer
                player = GameAudioPlayer(context, file, object : GameAudioPlayer.Listener {
                    private fun checkThread() {
                        if (Looper.myLooper() != Looper.getMainLooper()) allCallbacksOnMain.set(false)
                    }
                    override fun onReady(durationSeconds: Double) { checkThread(); ready.countDown() }
                    override fun onSeekComplete() { checkThread(); sought.countDown() }
                    override fun onStateChanged(state: GameAudioPlayer.State) {
                        checkThread()
                        if (state == GameAudioPlayer.State.PLAYING) firstPlayingCallbackAt.compareAndSet(0L, SystemClock.uptimeMillis())
                        if (state == GameAudioPlayer.State.PLAYING && delayCompletionDelivery.compareAndSet(true, false)) {
                            // Hold only the UI looper while native playback and its worker finish.
                            // This reproduces a final touch queued before a late completion callback.
                            val deadline = SystemClock.elapsedRealtime() + 2_000
                            while (player.state == GameAudioPlayer.State.PLAYING && SystemClock.elapsedRealtime() < deadline) {
                                SystemClock.sleep(5)
                            }
                            SystemClock.sleep(150)
                        }
                    }
                    override fun onCompletion() {
                        checkThread(); completionDeliveredAt.set(SystemClock.uptimeMillis()); completed.countDown()
                    }
                    override fun onError(message: String) { checkThread(); error.set(message) }
                    override fun onInterrupted(message: String) { checkThread(); error.set(message) }
                })
                try {
                    player.prepare()
                    assertTrue("Audio prepared", ready.await(20, TimeUnit.SECONDS))
                    assertEquals(4.0, player.durationSeconds, 0.1)
                    var nativeStartedAt = 0L
                    instrumentation.runOnMainSync {
                        player.play()
                        val deadline = SystemClock.elapsedRealtime() + 3_000
                        while ((player.state != GameAudioPlayer.State.PLAYING || player.positionSeconds() < 0.12) &&
                            player.state != GameAudioPlayer.State.ERROR && SystemClock.elapsedRealtime() < deadline) {
                            SystemClock.sleep(5)
                        }
                        assertEquals("Playback worker runs while its UI callback is held", GameAudioPlayer.State.PLAYING, player.state)
                        nativeStartedAt = player.playbackStartUptimeMillis
                        assertTrue("Start boundary precedes any UI callback", nativeStartedAt > 0L)
                        assertEquals("The main callback is still queued", 0L, firstPlayingCallbackAt.get())
                    }
                    await { firstPlayingCallbackAt.get() > 0L }
                    assertTrue("Start timing does not shift with delayed callback delivery", firstPlayingCallbackAt.get() - nativeStartedAt >= 100)
                    await { error.get() != null || (player.state == GameAudioPlayer.State.PLAYING && player.positionSeconds() > 0.2) }
                    assertNull(error.get())
                    val position = player.positionSeconds()
                    val eventPosition = player.positionAtEventTime(SystemClock.uptimeMillis() - 80)
                    assertEquals("Queued input is judged at occurrence, not processing", 0.08, position - eventPosition, 0.025)
                    var previous = position
                    repeat(8) {
                        SystemClock.sleep(10)
                        val now = player.positionSeconds()
                        assertTrue("The displayed audio clock cannot regress", now >= previous)
                        previous = now
                    }
                    player.pause()
                    await { player.state == GameAudioPlayer.State.PAUSED || error.get() != null }
                    assertNull(error.get())
                    val paused = player.positionSeconds()
                    SystemClock.sleep(180)
                    assertEquals("Paused audio has no wall-clock drift", paused, player.positionSeconds(), 0.0)
                    assertEquals("Paused render and input use the same rebased clock", paused,
                        player.positionAtEventTime(SystemClock.uptimeMillis()), 0.002)
                    player.seekTo(3.65)
                    assertTrue("Seek completed", sought.await(15, TimeUnit.SECONDS))
                    assertEquals(3.65, player.positionSeconds(), 0.1)
                    assertEquals(GameAudioPlayer.State.PAUSED, player.state)
                    assertEquals("Seeking clears the previous completion epoch", 0L, player.completionUptimeMillis)
                    delayCompletionDelivery.set(true)
                    player.play()
                    assertTrue("Audio completion delivered", completed.await(15, TimeUnit.SECONDS))
                    assertNull(error.get())
                    assertEquals(GameAudioPlayer.State.COMPLETED, player.state)
                    assertEquals(player.durationSeconds, player.positionSeconds(), 0.0)
                    val endedAt = player.completionUptimeMillis
                    assertTrue("Native completion has an uptime anchor", endedAt > 0)
                    assertTrue("Completion timing is independent of delayed UI delivery",
                        completionDeliveredAt.get() - endedAt >= 100)
                    assertEquals("A queued pre-end tap retains its occurrence time", player.durationSeconds - 0.08,
                        player.positionAtEventTime(endedAt - 80), 0.025)
                    assertEquals("A late tap retains its post-roll timing", player.durationSeconds + 0.08,
                        player.positionAtEventTime(endedAt + 80), 0.025)
                    player.seekToStart()
                    await { player.state == GameAudioPlayer.State.PAUSED || error.get() != null }
                    assertNull(error.get())
                    assertEquals("A seek after completion clears the terminal anchor", 0L, player.completionUptimeMillis)
                    assertEquals("Retry no longer uses the completed segment's event clock", 0.0,
                        player.positionAtEventTime(SystemClock.uptimeMillis()), 0.03)
                    assertTrue(allCallbacksOnMain.get())
                } finally { player.release() }
            }
        }
    }

    @Test fun pauseCancelsPlayQueuedDuringPreparation() {
        requireSilentPlaybackOptIn()
        ActivityScenario.launch(MainActivity::class.java).use {
            withWave { file ->
                val ready = CountDownLatch(1)
                val failure = AtomicReference<String>()
                lateinit var player: GameAudioPlayer
                instrumentation.runOnMainSync {
                    player = GameAudioPlayer(context, file, object : GameAudioPlayer.Listener {
                        override fun onReady(durationSeconds: Double) { ready.countDown() }
                        override fun onError(message: String) { failure.set(message) }
                    })
                    player.prepare()
                    player.play()
                    player.pause()
                }
                try {
                    assertTrue(ready.await(20, TimeUnit.SECONDS))
                    SystemClock.sleep(200)
                    assertNull(failure.get())
                    assertTrue(player.state == GameAudioPlayer.State.READY || player.state == GameAudioPlayer.State.PAUSED)
                    assertEquals("A superseded play request never advances audio", 0.0, player.positionSeconds(), 0.03)
                } finally { player.release() }
            }
        }
    }

    private fun requireSilentPlaybackOptIn() {
        assumeTrue("Playback tests require the project's silent AVD and -e silentAudioTests true",
            InstrumentationRegistry.getArguments().getString("silentAudioTests") == "true")
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!condition()) {
            if (SystemClock.elapsedRealtime() >= deadline) fail("Audio state did not settle in time")
            SystemClock.sleep(10)
        }
    }

    private fun withWave(block: (File) -> Unit) {
        val rate = 22050
        val frames = rate * 4
        val bytes = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        repeat(frames) { sample -> bytes.putShort((sin(2 * PI * 330 * sample / rate) * 4000).toInt().toShort()) }
        val file = File(context.cacheDir, "audio-clock-${UUID.randomUUID()}.wav")
        try { file.writeBytes(bytes.array()); block(file) } finally { file.delete() }
    }
}
