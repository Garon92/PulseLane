package cz.garon.pulselane

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.widget.Button
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Task 8.8: the link panels have a "Vložit ze schránky" button that puts the copied text in the field, and says so when
 * the clipboard holds no text. Saves files/import-paste.png; nothing is downloaded.
 */
@RunWith(AndroidJUnit4::class)
class ImportPasteInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun pastingPutsTheCopiedLinkInTheField() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (kind in listOf("link", "spotify_link")) {
                scenario.onActivity { a -> menu(a).restore(Bundle().apply { putString("import.menu", kind) }) }
                awaitFocusedPanel(scenario)
                scenario.onActivity { a ->
                    val panel = requireNotNull(dialog(a))
                    a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("odkaz", "  https://youtu.be/aB3_dE5-fG7 \n"))
                    assertTrue(panel.findViewById<Button>(R.id.import_paste).performClick())
                    val field = panel.findViewById<EditText>(R.id.import_link)
                    assertEquals("$kind: the copied link, trimmed", "https://youtu.be/aB3_dE5-fG7", field.text.toString())
                    assertNull(field.error)
                }
                if (kind == "link") {
                    SystemClock.sleep(300)
                    val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                    try { File(instrumentation.targetContext.filesDir, "import-paste.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                    finally { bitmap.recycle() }
                }
                scenario.onActivity { a ->
                    val panel = requireNotNull(dialog(a))
                    a.getSystemService(ClipboardManager::class.java).clearPrimaryClip()
                    val field = panel.findViewById<EditText>(R.id.import_link)
                    field.setText("")
                    panel.findViewById<Button>(R.id.import_paste).performClick()
                    assertEquals("", field.text.toString())
                    assertNotNull("$kind: an empty clipboard says so", field.error)
                }
                scenario.onActivity { a -> menu(a).hide() }
            }
        }
    }

    private fun menu(a: MainActivity) = MainActivity::class.java.getDeclaredField("importMenu").apply { isAccessible = true }.get(a) as ImportMenu
    private fun dialog(a: MainActivity) = ImportMenu::class.java.getDeclaredField("dialog").apply { isAccessible = true }.get(menu(a)) as? Dialog

    /** Reading the clipboard needs the window focus, so wait until the panel has it. */
    private fun awaitFocusedPanel(scenario: ActivityScenario<MainActivity>) {
        var ready = false
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (!ready && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { a -> ready = dialog(a)?.window?.decorView?.hasWindowFocus() == true }
            if (!ready) SystemClock.sleep(50)
        }
        assertTrue("The link panel did not open", ready)
    }
}
