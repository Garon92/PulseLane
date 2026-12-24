package cz.garon.pulselane

import android.graphics.Bitmap
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Task 8.2: after a failed attempt the results show the stage and time it reached and the furthest any attempt got, and
 * the golden button is another try. Saves a screenshot to files/recap-failure.png for a look; nothing is played.
 */
@RunWith(AndroidJUnit4::class)
class RecapFailureInstrumentedTest {
    private val chart = Chart(90.0, Difficulty.HARD, UUID.randomUUID().toString().replace("-", "").repeat(2), ChartGenerator.ALGORITHM_VERSION, 0, null,
        listOf(Stage(0, 0.0, 20.0), Stage(1, 20.0, 40.0), Stage(2, 40.0, 60.0), Stage(3, 60.0, 75.0), Stage(4, 75.0, 90.0)), listOf(Note(1.0, 0, 0)))

    @Test fun furthestProgressIsKeptPerMap() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val store = ScoreStore(ctx)
        try {
            assertNull(store.reach(chart, 30.0))
            assertEquals(30.0, store.reach(chart, 12.0)!!, 0.0)
            assertEquals(30.0, store.reach(chart, 45.0)!!, 0.0)
            assertEquals(45.0, store.reach(chart, 1.0)!!, 0.0)
        } finally { store.remove(ScoreStore.identities(chart)) }
        assertNull(store.reach(chart, 2.0))
        store.remove(ScoreStore.identities(chart))
    }

    @Test fun failedAttemptShowsReachedStageTimeAndAGoldenRetry() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val progress = AttemptProgress.of(chart, 64.0)
        val result = GameResult(312_000, 81.5, 47, Medal.NONE, 60, 41, 12, 1, 2, 1, false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val recap = RecapView(activity, SongSleeve("Daybreak", "Robin Winter", 210, null), SleeveStore(activity), chart, result,
                    "Vynechaná nota", {}, {}, progress = progress)
                recap.best.text = RecapView.bestLine(activity, progress, 75.0)
                activity.setContentView(recap)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals("Fáze 4 z 5   ·   1:04 z 1:30", activity.findViewById<TextView>(R.id.result_progress).text.toString())
                assertEquals("Nejdál zatím   1:15 z 1:30", activity.findViewById<TextView>(R.id.result_best).text.toString())
                assertEquals(MainActivity.BG, activity.findViewById<Button>(R.id.result_retry).currentTextColor)
                assertEquals(MainActivity.WHITE, activity.findViewById<Button>(R.id.result_library).currentTextColor)
                assertEquals("Task 8.7: every control at least 48 dp", emptyList<String>(), smallTargets(activity.window.decorView))
            }
            SystemClock.sleep(400)
            val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try { File(instrumentation.targetContext.filesDir, "recap-failure.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { bitmap.recycle() }
        }
        assertEquals("Zatím nejdál, kam ses na téhle mapě dostal", RecapView.bestLine(instrumentation.targetContext, progress, null))
        assertEquals("Zatím nejdál, kam ses na téhle mapě dostal", RecapView.bestLine(instrumentation.targetContext, progress, 30.0))
        assertEquals("Tuhle mapu už máš celou dohranou", RecapView.bestLine(instrumentation.targetContext, progress, 90.0))
    }
}
