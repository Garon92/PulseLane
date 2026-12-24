package cz.garon.pulselane

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Task 8.3: a running import shows as a card with its message and cancel, the steps (done ones ticked, the current one
 * bold) and a bar; when it ends only the message line remains. The import is simulated by publishing its states.
 * Saves a screenshot to files/import-card.png.
 */
@RunWith(AndroidJUnit4::class)
class ImportCardInstrumentedTest {
    @Test fun aRunningImportShowsItsStepsAndCancel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = (instrumentation.targetContext.applicationContext as PulseApplication).imports
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val revision = monitor.state.revision
            try {
                scenario.onActivity { monitor.publish(ImportMonitor.State(running = true, message = "Stahuji skladbu… 42 %", downloading = true,
                    step = ImportStep.DOWNLOAD, revision = revision)) }
                scenario.onActivity { a ->
                    assertEquals(View.VISIBLE, a.findViewById<LinearLayout>(R.id.import_steps).visibility)
                    assertEquals(listOf("Stahování", "Dekódování", "Analýza", "Mapy"), steps(a))
                    assertEquals(50, a.findViewById<ProgressBar>(R.id.import_progress).progress)
                }
                scenario.onActivity { monitor.publish(ImportMonitor.State(running = true, message = ImportStep.ANALYSING, processing = true,
                    waiting = 2, step = ImportStep.ANALYSIS, revision = revision)) }
                scenario.onActivity { a ->
                    assertEquals(listOf("✓ Stahování", "✓ Dekódování", "Analýza", "Mapy"), steps(a))
                    assertEquals("Task 8.7: the ticks are drawn by the app", emptyList<String>(), typedIcons(a.window.decorView))
                    assertEquals("Task 8.7: every control at least 48 dp", emptyList<String>(), smallTargets(a.window.decorView))
                    assertEquals(250, a.findViewById<ProgressBar>(R.id.import_progress).progress)
                    assertEquals(ImportStep.ANALYSING + " · ve frontě 2", a.findViewById<TextView>(R.id.import_status).text.toString())
                    val cancel = a.findViewById<Button>(R.id.import_cancel)
                    assertTrue(cancel.visibility == View.VISIBLE && cancel.isEnabled)
                    val current = (a.findViewById<LinearLayout>(R.id.import_steps).getChildAt(2) as TextView)
                    assertTrue(current.typeface.isBold)
                }
                SystemClock.sleep(400)
                val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try { File(instrumentation.targetContext.filesDir, "import-card.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                finally { bitmap.recycle() }
                scenario.onActivity { monitor.publish(ImportMonitor.State(message = "Skladba je připravena ke hraní.", revision = revision + 1)) }
                SystemClock.sleep(300)
                scenario.onActivity { a ->
                    assertEquals(View.GONE, a.findViewById<LinearLayout>(R.id.import_steps).visibility)
                    assertEquals(View.GONE, a.findViewById<ProgressBar>(R.id.import_progress).visibility)
                    assertEquals(View.GONE, a.findViewById<Button>(R.id.import_cancel).visibility)
                }
            } finally {
                instrumentation.runOnMainSync { monitor.publish(ImportMonitor.State(revision = monitor.state.revision + 1)) }
            }
        }
    }

    private fun steps(a: MainActivity): List<String> {
        val row = a.findViewById<LinearLayout>(R.id.import_steps)
        return (0 until row.childCount).map { (row.getChildAt(it) as TextView).text.toString() }
    }
}
