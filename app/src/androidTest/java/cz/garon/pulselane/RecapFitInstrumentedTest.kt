package cz.garon.pulselane

import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 8.7: the results keep every button at least 48 dp tall on small screens too and still fit there, with the most
 * they can show (a long title, the attempt's progress, a calibration hint, the buttons with a stage practice and the map
 * spot link).
 */
@RunWith(AndroidJUnit4::class)
class RecapFitInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val chart = Chart(90.0, Difficulty.NORMAL, "0".repeat(64), ChartGenerator.ALGORITHM_VERSION, 0, null,
        (0 until 5).map { Stage(it, it * 18.0, it * 18.0 + 18) }, listOf(Note(1.0, 0, 0)))

    @Test fun theResultsFitSmallScreensWithFullSizeButtons() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // A phone on its side (the bars take their part), and a small phone upright: both lay the results out compactly.
            for ((width, height, landscape) in listOf(Triple(780, 370, true), Triple(360, 530, false)))
                for (failed in listOf(false, true)) check(scenario, width, height, landscape, failed)
        }
    }

    private fun check(scenario: ActivityScenario<MainActivity>, width: Int, height: Int, landscape: Boolean, failed: Boolean) {
        val case = "${width}×$height dp, ${if (failed) "failed" else "completed"}"
        var recap: RecapView? = null
        scenario.onActivity { activity ->
            fun build(): RecapView {
                val small = ContextThemeWrapper(activity, 0).apply {
                    applyOverrideConfiguration(Configuration().apply {
                        orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                        screenWidthDp = width; screenHeightDp = height
                    })
                }
                val result = if (failed) GameResult(312_000, 81.5, 47, Medal.NONE, 60, 41, 12, 1, 2, 1, false)
                    else GameResult(964_000, 96.4, 120, Medal.NONE, 100, 20, 0, 0, 0, 120, true)
                return RecapView(small, SongSleeve("A rather long song title that has to fit a small screen", "Some Artist", 210, null),
                    SleeveStore(activity), chart, result, if (failed) "Vynechaná nota" else null, {}, {},
                    CalibrationHint.Suggestion(30, -30), {}, SpotActions({}, {}),
                    if (failed) AttemptProgress.of(chart, 64.0) else null, if (failed) null else ({}),
                    practice = RecapView.PracticeOffer(3) {})
            }
            val d = activity.resources.displayMetrics.density
            val w = (width * d).toInt(); val h = (height * d).toInt()
            // Everything but the sleeve has its natural height; upright, at least 120 dp are left for the sleeve.
            val natural = build().apply {
                measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            }.measuredHeight
            val room = h - if (landscape) 0f else 120 * d
            assertTrue("$case: the results need ${(natural / d).toInt()} dp of $height dp", natural <= room)
            val host = FrameLayout(activity)
            recap = build().also { host.addView(it, FrameLayout.LayoutParams(w, h)) }
            activity.setContentView(host)
        }
        instrumentation.waitForIdleSync()
        scenario.onActivity {
            val shown = requireNotNull(recap)
            assertEquals("$case: every control at least 48 dp", emptyList<String>(), smallTargets(shown))
            assertEquals("$case: nothing is cut off", emptyList<String>(), cutOff(shown))
            assertTrue(case, shown.findViewById<View>(R.id.result_calibration_accept).isShown && shown.findViewById<View>(R.id.map_spot).isShown)
            // A stage practice after both kinds of attempt: beside "Znovu" and "Knihovna", or after
            // a completed one on a small upright screen beside the calibration's button (a row of its own does not fit).
            val practice = shown.findViewById<android.widget.Button>(R.id.result_practice)
            assertTrue(case, practice?.isShown == true)
            assertEquals(case, shown.context.getString(R.string.result_practice, "3"), practice.text.toString())
            assertEquals("$case: one line", 1, practice.lineCount)
            if (!failed && !landscape) assertSame("$case: beside the calibration", shown.findViewById<View>(R.id.result_calibration_accept).parent, practice.parent)
        }
    }
}
