package cz.garon.pulselane

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.AttemptLog
import cz.garon.pulselane.core.AttemptRecord
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Task 3.3: every place that ends an attempt has a stable code, and the panel shows the first cause with it. */
@RunWith(AndroidJUnit4::class)
class AttemptBreakInstrumentedTest {
    @Test fun codesNeverChangeMeaning() {
        // A new place gets a new code; an existing code is never reused for another cause.
        assertEquals(mapOf(
            "AUDIO_INTERRUPTED" to "Z1", "FRAME_INTERRUPTED" to "Z2",
            "PAUSE_CLOCK_UNAVAILABLE" to "P1", "PAUSE_UNCONFIRMED" to "P2", "END_PAUSE_IMPOSSIBLE" to "P3",
            "END_PAUSE_UNCONFIRMED" to "P4", "PAUSE_CLOCK_LATE" to "P5", "PAUSE_CLOCK_MISMATCH" to "P6",
            "PAUSE_COMMIT_FAILED" to "P7", "PAUSE_REQUEST_FAILED" to "P8",
            "INPUTS_LATE" to "V1", "INPUT_REQUEST_FAILED" to "V2", "INPUT_CLOCK_LATE" to "V3",
            "INPUT_CLOCK_MISMATCH" to "V4", "INPUT_COMMIT_FAILED" to "V5", "UNKNOWN" to "X0",
        ), AttemptBreak.entries.associate { it.name to it.code })
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(AttemptBreak.entries.all { context.getString(it.message).endsWith("Spusť nový pokus.") })
    }

    @Test fun thePanelShowsTheFirstCauseWithItsCode() = withGameSong { _, launch ->
        val since = System.currentTimeMillis()
        GameScreen(launch).use { game ->
            game.waitFor("the countdown starts") { gameMode(it) == "COUNTDOWN" }
            game.read { a ->
                val audio = GameActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(a) as GameAudioPlayer
                audio.invalidateAttempt(AttemptBreak.PAUSE_UNCONFIRMED)
                audio.invalidateAttempt(AttemptBreak.INPUTS_LATE)
                assertEquals("The first cause stays", AttemptBreak.PAUSE_UNCONFIRMED, audio.attemptBreak)
            }
            game.waitFor("the interruption panel names the first cause and its code") { a ->
                val text = texts(a.window.decorView)
                gameMode(a) == "PAUSED" && a.getString(AttemptBreak.PAUSE_UNCONFIRMED.message) in text && "Kód přerušení: P2" in text &&
                    "V1" !in text && " Hz" in text && "zásobník" in text
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            if (InstrumentationRegistry.getArguments().getString("captureBreak") == "1") game.read { a ->
                // For looking at the panel by eye: the window as drawn, kept in the app's external files.
                val view = a.window.decorView
                val image = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                view.draw(android.graphics.Canvas(image))
                File(a.getExternalFilesDir(null), "break-panel.png").outputStream()
                    .use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            // The share button hands the log to the system share sheet; nothing about the song goes with it.
            val captured = AtomicReference<Intent?>()
            val monitor = object : Instrumentation.ActivityMonitor() {
                override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                    if (intent.action != Intent.ACTION_CHOOSER) return null
                    captured.set(intent)
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
            }
            instrumentation.addMonitor(monitor)
            try {
                game.read { a -> a.findViewById<View>(R.id.game_share_diagnostics).performClick() }
                val deadline = SystemClock.uptimeMillis() + 10_000
                while (captured.get() == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(20)
            } finally { instrumentation.removeMonitor(monitor) }
            @Suppress("DEPRECATION")
            val send = requireNotNull(requireNotNull(captured.get()) { "No share sheet" }.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(Intent.ACTION_SEND, send.action)
            val text = requireNotNull(send.getStringExtra(Intent.EXTRA_TEXT))
            assertTrue(text, "\"attemptLog\":{\"schemaVersion\":1" in text && "\"breakCode\":\"P2\"" in text)
            assertFalse("No song title or path is shared", "Window" in text || "/" in text)
        }
        val logged = loggedSince(since)
        assertEquals(AttemptRecord.Outcome.INTERRUPTED, logged.outcome)
        assertEquals("P2", logged.breakCode)
    }

    /** Successful and failed attempts are logged too, with the output numbers and nothing about the song. */
    @Test fun aStrictFailIsLoggedWithItsOutput() = withGameSong { _, launch ->
        val since = System.currentTimeMillis()
        GameScreen(launch).use { game -> game.waitFor("the strict run fails", 40_000) { gameMode(it) == "RESULTS" } }
        val logged = loggedSince(since)
        assertEquals(AttemptRecord.Outcome.FAILED, logged.outcome)
        assertNull(logged.breakCode)
        assertNotNull(logged.output)
        assertTrue(requireNotNull(logged.sampleRate) > 0 && requireNotNull(logged.bufferFrames) > 0)
        assertTrue("About half a second of buffer (task 3.4): ${logged.bufferFrames}", logged.bufferFrames!! >= logged.sampleRate!! * 45 / 100)
        // Five seconds of play give a measured reserve within the native buffer and a writer gap above its 5 ms rhythm.
        assertTrue("reserve ${logged.lowestReserveFrames}", requireNotNull(logged.lowestReserveFrames) in 0..requireNotNull(logged.bufferFrames).toLong())
        assertTrue("gap ${logged.longestWriteGapMs}", requireNotNull(logged.longestWriteGapMs) in 1..5_000)
        val text = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, AttemptLog.FILE_NAME).readText()
        assertFalse("No song title or path in the log", "Window" in text || "/" in text)
    }

    /** The one attempt this test opened; the log is written off the main thread. */
    private fun loggedSince(since: Long): AttemptRecord {
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, AttemptLog.FILE_NAME)
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val rows = runCatching { AttemptLog.read(file.readText()) }.getOrDefault(emptyList()).filter { it.playedAt >= since }
            if (rows.isNotEmpty()) return rows.single()
            SystemClock.sleep(20)
        }
        throw AssertionError("The attempt was not logged")
    }

    private fun texts(view: View): String = when (view) {
        is TextView -> view.text.toString()
        is ViewGroup -> (0 until view.childCount).joinToString("\n") { texts(view.getChildAt(it)) }
        else -> ""
    }
}
