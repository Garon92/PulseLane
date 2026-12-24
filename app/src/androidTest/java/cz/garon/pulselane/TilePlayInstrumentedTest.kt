package cz.garon.pulselane

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage as ActivityStage
import cz.garon.pulselane.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class TilePlayInstrumentedTest {
    @Test fun directTilesHoldsSwipesAndStrictRetryRunThroughTheAudioClock() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val hadSetting = prefs.contains("strict_run")
        val old = prefs.getBoolean("strict_run", true)
        val hadCalibration = prefs.contains("calibration_ms")
        val oldCalibration = prefs.getInt("calibration_ms", 0)
        val id = UUID.randomUUID().toString()
        val folder = File(context.filesDir, "songs/$id")
        check(folder.mkdirs())
        val notes = listOf(Note(1.5, 1, 0), Note(2.7, 0, 0, 3.4), Note(4.5, 0, 0, swipe = Swipe.DOWN),
            Note(5.6, 2, 0, swipe = Swipe.LEFT), Note(7.0, 1, 0))
        val map = Chart(8.5, Difficulty.NORMAL, id.replace("-", "").repeat(2), ChartGenerator.ALGORITHM_VERSION, 0,
            120.0, listOf(Stage(0, 0.0, 8.5)), notes)
        val launch = Intent(context, GameActivity::class.java).putExtra(GameActivity.EXTRA_SONG_ID, id)
            .putExtra(GameActivity.EXTRA_DIFFICULTY, "NORMAL").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            val rate = 22050
            val frames = (map.durationSeconds * rate).toInt()
            val wav = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
            wav.put("RIFF".toByteArray()).putInt(36+frames*2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
                .putInt(rate).putInt(rate*2).putShort(2).putShort(16).put("data".toByteArray()).putInt(frames*2)
            repeat(frames) { wav.putShort((3000 * sin(it * .056)).toInt().toShort()) }
            File(folder,"audio.source").writeBytes(wav.array())
            val charts = JSONObject().apply { Difficulty.entries.forEach { put(it.name, JSONObject(map.copy(difficulty = it).toCanonicalJson())) } }
            File(folder,"song.json").writeText(JSONObject().put("schemaVersion",2).put("id",id).put("title","Gestures")
                .put("createdAt",1).put("charts",charts)
                .put("playback",PlaybackIndex(OutputLayout.create(rate,1,RawPcmEncoding.S16_LE),
                    frames.toLong(),PcmPreparationMode.DIRECT_KNOWN).json()).toString())
            // This fixture schedules touches on the unshifted audio clock. Isolate it
            // from the persisted manual calibration used by other tests or the player.
            // The first part plays the strict run, which is a choice in the settings since 0.29.2 and no longer the default.
            assertTrue(prefs.edit().putBoolean("strict_run", true).putInt("calibration_ms", 0).commit())
            val strictHandler = Handler(Looper.getMainLooper())
            var strictStep = 0
            var downAt = 0L
            val times = doubleArrayOf(1.5, 2.7, 2.94)
            val strictDriver = ActivityLifecycleCallback { activity, state ->
                if (activity is GameActivity && state == ActivityStage.RESUMED) strictHandler.post(object : Runnable {
                    override fun run() {
                        if (activity.isDestroyed || strictStep == times.size) return
                        val audio = GameActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(activity) as? GameAudioPlayer
                        if (audio?.state == GameAudioPlayer.State.PLAYING && audio.positionSeconds() >= times[strictStep]) {
                            val field = activity.findViewById<GameView>(R.id.game_field)
                            fun touch(action: Int, x: Float) {
                                val now = SystemClock.uptimeMillis()
                                if (action == MotionEvent.ACTION_DOWN) downAt = now
                                val event = MotionEvent.obtain(downAt, now, action, field.width*x, field.height*.775f, 0)
                                try { field.dispatchTouchEvent(event) } finally { event.recycle() }
                            }
                            when (strictStep++) {
                                0 -> { touch(0,.5f); touch(1,.5f) }
                                1 -> touch(0,.17f)
                                2 -> touch(1,.17f)
                            }
                        }
                        strictHandler.postDelayed(this, 6)
                    }
                })
            }
            val strictMonitor = ActivityLifecycleMonitorRegistry.getInstance()
            strictMonitor.addLifecycleCallback(strictDriver)
            try { ActivityScenario.launch<GameActivity>(launch).use { scenario ->
                waitFor(scenario) { it.findViewById<android.view.View>(R.id.result_retry)?.isShown == true }
                scenario.onActivity { activity ->
                    val session = GameActivity::class.java.getDeclaredField("game").apply { isAccessible=true }.get(activity) as HoldGame
                    assertEquals(Judgement.GREAT, session.tailJudgementAt(1))
                    assertEquals(Judgement.MISS, session.headJudgementAt(2))
                    assertEquals(1, session.missCount)
                }
                assertNull(ScoreStore(context).best(map))
            } } finally {
                strictMonitor.removeLifecycleCallback(strictDriver)
                strictHandler.removeCallbacksAndMessages(null)
            }
            assertTrue(prefs.edit().putBoolean("strict_run",false).putInt("calibration_ms",0).commit())
            val handler = Handler(Looper.getMainLooper())
            var phase = 0
            var downTime = 0L
            val scheduled = doubleArrayOf(1.5, 2.7, 3.49, 4.5, 4.55, 5.6, 5.65, 6.64)
            fun step(a: GameActivity) {
                    val audio = GameActivity::class.java.getDeclaredField("player").apply { isAccessible = true }.get(a) as? GameAudioPlayer ?: return
                    if (audio.state != GameAudioPlayer.State.PLAYING) return
                    if (audio.positionSeconds() < scheduled[phase]) return
                    val v = a.findViewById<GameView>(R.id.game_field)
                    fun touch(action: Int, x: Float, y: Float = .775f) {
                        val now = SystemClock.uptimeMillis()
                        if (action == MotionEvent.ACTION_DOWN) downTime = now
                        val e = MotionEvent.obtain(downTime, now, action, x*v.width, y*v.height, 0)
                        try { v.dispatchTouchEvent(e) } finally { e.recycle() }
                    }
                    when (phase++) {
                        0 -> { touch(0,.5f); touch(1,.5f) }
                        1 -> touch(0,.17f)
                        2 -> touch(1,.17f)
                        3 -> touch(0,.17f)
                        4 -> {
                            val slop = (.98f*v.width/3*.075f).coerceIn(7*v.resources.displayMetrics.density,10*v.resources.displayMetrics.density)
                            val x = .17f + 1.35f*slop/v.width
                            val y = .775f + 1.1f*slop/v.height
                            touch(2,x,y); touch(1,x,y)
                        }
                        5 -> touch(0,.83f)
                        6 -> { touch(2,.83f,.67f); touch(1,.83f,.67f) }
                        7 -> { touch(0,.5f,.53f); touch(1,.5f,.53f) }
                    }
            }
            val listener = ActivityLifecycleCallback { activity, state ->
                if (activity is GameActivity && state == ActivityStage.RESUMED) {
                    handler.post(object : Runnable {
                        override fun run() {
                            if (!activity.isDestroyed && phase < scheduled.size) {
                                step(activity)
                                handler.postDelayed(this, 6)
                            }
                        }
                    })
                }
            }
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            monitor.addLifecycleCallback(listener)
            try { ActivityScenario.launch<GameActivity>(launch).use { scenario ->
                waitFor(scenario) { activity ->
                    val best = ScoreStore(context).best(map)
                    best != null && activity.findViewById<TextView>(R.id.result_record)?.text?.contains("REKORD") == true &&
                        activity.findViewById<TextView>(R.id.result_score)?.text == MainActivity.points(map.difficulty.points(best.score))
                }
                scenario.onActivity { a ->
                    val session = GameActivity::class.java.getDeclaredField("game").apply { isAccessible = true }.get(a) as HoldGame
                    assertEquals(4, session.perfectPlusCount + session.perfectCount + session.greatCount)
                    assertEquals(Judgement.PERFECT_PLUS, session.tailJudgementAt(1))
                    assertNotEquals(Judgement.MISS, session.headJudgementAt(2))
                    assertEquals(Judgement.MISS, session.headJudgementAt(3))
                    assertEquals(Judgement.MISS, session.headJudgementAt(4))
                    assertEquals(0, session.strayTapCount)
                    assertEquals(MainActivity.points(Difficulty.NORMAL.points(session.score)), a.findViewById<TextView>(R.id.result_score).text.toString())
                }
                assertEquals(scheduled.size, phase)
                assertNotNull(ScoreStore(context).best(map))
            } } finally {
                monitor.removeLifecycleCallback(listener)
                handler.removeCallbacksAndMessages(null)
            }
        } finally {
            prefs.edit().apply {
                if (hadSetting) putBoolean("strict_run",old) else remove("strict_run")
                if (hadCalibration) putInt("calibration_ms",oldCalibration) else remove("calibration_ms")
            }.commit()
            folder.deleteRecursively()
            File(context.filesDir,"records/${ScoreStore.identity(map)}.json").delete()
        }
    }

    private fun waitFor(scenario: ActivityScenario<GameActivity>, predicate: (GameActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 22000
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            scenario.onActivity { ready = predicate(it) }
            if (ready) return
            SystemClock.sleep(5)
        }
        error("Timed out waiting for gameplay state")
    }
}
