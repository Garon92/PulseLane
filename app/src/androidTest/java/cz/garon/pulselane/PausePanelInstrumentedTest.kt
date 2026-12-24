package cz.garon.pulselane

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PausePanelInstrumentedTest {
    @Test fun pauseKeepsTheSelectedSongAndResumesTheRun() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val repo = SongRepository(context)
        val existing = repo.list().map { it.id }
        val settings = context.getSharedPreferences("settings", 0)
        val strict = settings.all["strict_run"] as? Boolean
        val file = File.createTempFile("pause-panel", ".wav", context.cacheDir)
        try {
            SongRepository.writeDemo(file)
            // Other UI exercises import the standard demo under different display names.
            // Give this fixture a distinct PCM fingerprint, even when those songs already exist.
            java.io.RandomAccessFile(file, "rw").use { wav ->
                wav.seek(44)
                val chunk = ByteArray(8192)
                wav.readFully(chunk)
                val words = java.nio.ByteBuffer.wrap(chunk).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (i in chunk.indices step 2) words.putShort(i, (words.getShort(i) / 2).toShort())
                wav.seek(44)
                wav.write(chunk)
            }
            val song = repo.importFile(file, "Karel Novák - Máj.wav")
            settings.edit().putBoolean("strict_run", false).commit()
            val intent = Intent(context, GameActivity::class.java).putExtra(GameActivity.EXTRA_SONG_ID, song.id)
                .putExtra(GameActivity.EXTRA_DIFFICULTY, "EXTREME").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ActivityScenario.launch<GameActivity>(intent).use { screen ->
                lateinit var activity: GameActivity
                screen.onActivity { activity = it }
                // ActivityScenario waits for UI idleness, which may skip the entire moving
                // replay. Sample the same activity directly on its looper throughout the run.
                fun onGame(action: (GameActivity) -> Unit) = instrumentation.runOnMainSync { action(activity) }
                fun awaitForm(test: (GameActivity) -> Boolean) {
                    val deadline = SystemClock.uptimeMillis() + 18000
                    val history = linkedSetOf<String>()
                    do {
                        var ready = false
                        onGame { a ->
                            ready = test(a)
                            fun value(name: String) = GameActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a)
                            val audio = value("player") as? GameAudioPlayer
                            history += "${value("mode")}/${audio?.state} t=${audio?.positionSeconds()?.toInt()} gate=${value("rewindUntil")} ack=${value("pauseRequestId")} frozen=${(value("game") as? cz.garon.pulselane.core.HoldGame)?.isFrozen}"
                        }
                        if (ready) return
                        SystemClock.sleep(45)
                    } while (SystemClock.uptimeMillis() < deadline)
                    error("Game did not reach the expected pause/resume state: $history")
                }
                fun mode(a: GameActivity) = GameActivity::class.java.getDeclaredField("mode").apply { isAccessible = true }.get(a).toString()
                fun player(a: GameActivity) = GameActivity::class.java.getDeclaredField("player").apply {
                    isAccessible = true
                }.get(a) as GameAudioPlayer
                fun session(a: GameActivity) = GameActivity::class.java.getDeclaredField("game").apply {
                    isAccessible = true
                }.get(a) as cz.garon.pulselane.core.HoldGame
                var stopped = 0.0
                var resumedInputStart = 0.0
                var judged = 0
                awaitForm { mode(it) == "PLAYING" && player(it).positionSeconds() >= 2.6 }
                onGame {
                    stopped = player(it).positionSeconds()
                    it.findViewById<View>(R.id.game_pause).performClick()
                }
                awaitForm { it.findViewById<View>(R.id.game_resume)?.let { v -> v.isShown && v.height > 0 } == true }
                onGame { a ->
                    fun labels(v: View): List<String> = when (v) {
                        is TextView -> listOf(v.text.toString())
                        is ViewGroup -> (0 until v.childCount).flatMap { labels(v.getChildAt(it)) }
                        else -> emptyList()
                    }
                    val texts = labels(a.findViewById<View>(R.id.game_resume).parent as View)
                    assertTrue("Selected sleeve missing in $texts", texts.any { it.contains("Máj") })
                    assertTrue(texts.any { it.contains("EXTREME") })
                    assertTrue("Knihovna" in texts)
                    assertTrue(a.findViewById<View>(R.id.game_restart).isShown)
                    assertEquals("Task 8.7: every control at least 48 dp", emptyList<String>(), smallTargets(a.window.decorView))
                    if (InstrumentationRegistry.getArguments().getString("capturePause") == "1") {
                        val view = a.window.decorView
                        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                        view.draw(Canvas(image))
                        File(a.getExternalFilesDir(null), "pause-090.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
                        image.recycle()
                    }
                    judged = session(a).judgedEndpoints
                    a.findViewById<View>(R.id.game_resume).performClick()
                }
                fun catchingUp(a: GameActivity) = mode(a) == "COUNTDOWN" && session(a).isFrozen &&
                    player(a).state == GameAudioPlayer.State.PLAYING && player(a).positionSeconds() < stopped - .5
                awaitForm(::catchingUp)
                onGame {
                    assertEquals(judged, session(it).judgedEndpoints)
                    it.findViewById<View>(R.id.game_pause).performClick()
                }
                awaitForm { mode(it) == "PAUSED" }
                onGame { it.findViewById<View>(R.id.game_resume).performClick() }
                awaitForm(::catchingUp)
                onGame {
                    assertEquals(judged, session(it).judgedEndpoints)
                    resumedInputStart = GameActivity::class.java.getDeclaredField("rewindUntil").apply {
                        isAccessible = true
                    }.get(it) as Double
                    assertTrue("Pending heads may reopen input before the old pause", resumedInputStart <= stopped + .05)
                }
                awaitForm { mode(it) == "PLAYING" && it.findViewById<View>(R.id.game_resume) == null }
                onGame {
                    assertTrue("Scoring resumed at the pending-head boundary", player(it).positionSeconds() in resumedInputStart-.05..resumedInputStart+.5)
                    assertFalse(session(it).isFrozen)
                }
            }
        } finally {
            (if (strict == null) settings.edit().remove("strict_run") else settings.edit().putBoolean("strict_run", strict)).commit()
            repo.list().filter { it.id !in existing }.forEach { repo.deleteSong(it.id) }
            file.delete()
        }
    }
}
