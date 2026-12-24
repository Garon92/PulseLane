package cz.garon.pulselane

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Task 8.12: pixel snapshots of the library's static panels (settings, adding music), so that moving colours, sizes and texts
 * into one place can be shown to change nothing. Each panel's window is drawn into a bitmap; files/appearance/<name>.png and
 * files/appearance/appearance.tsv (name, width, height, SHA-256 of the pixels) let two builds be compared. The settings are
 * fixed for the run and restored after it.
 */
@RunWith(AndroidJUnit4::class)
class AppearanceSnapshotInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun panelsDrawTheirPixels() {
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        fun fixedKeys() = prefs.all.keys.filter { it.startsWith("sync_") || it == SyncSettings.OLD_KEY || it == "strict_run" }
        val before = prefs.all.filterKeys { it in fixedKeys() }
        assertTrue(prefs.edit().apply { fixedKeys().forEach { remove(it) } }.putBoolean("strict_run", true).putInt(SyncSettings.OLD_KEY, 0).commit())
        val folder = File(ctx.filesDir, "appearance").apply { mkdirs() }
        val rows = mutableListOf("name\twidth\theight\tpixels_sha256")
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun open(button: String, find: (MainActivity) -> View, dialog: (MainActivity) -> Dialog?): Dialog {
                    scenario.onActivity { a -> assertTrue(find(a).performClick()) }
                    var shown: Dialog? = null
                    val deadline = SystemClock.uptimeMillis() + 5_000
                    while (shown == null && SystemClock.uptimeMillis() < deadline) {
                        scenario.onActivity { a -> shown = dialog(a)?.takeIf { (it.window?.decorView?.height ?: 0) > 0 } }
                        if (shown == null) SystemClock.sleep(50)
                    }
                    SystemClock.sleep(600) // Let the content settle; the window's own fade does not touch the views drawn below.
                    return requireNotNull(shown) { "The $button panel did not open" }
                }
                fun snapshot(name: String, dialog: Dialog) {
                    var row = ""
                    instrumentation.runOnMainSync {
                        val view = requireNotNull(dialog.window).decorView
                        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                        view.draw(Canvas(image))
                        val pixels = ByteBuffer.allocate(image.byteCount).also { image.copyPixelsToBuffer(it) }.array()
                        val hash = MessageDigest.getInstance("SHA-256").digest(pixels).joinToString("") { "%02x".format(it) }
                        File(folder, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        row = listOf(name, image.width, image.height, hash).joinToString("\t")
                        image.recycle()
                    }
                    rows += row
                }
                val settings = open("Nastavení", { a -> descendants(a.window.decorView).filterIsInstance<Button>().single { it.contentDescription == "Nastavení" } }) { a ->
                    field(a, "settingsPanel") as? Dialog
                }
                snapshot("settings", settings)
                instrumentation.runOnMainSync { settings.dismiss() }
                val import = open("Přidat hudbu", { a -> a.findViewById<View>(R.id.import_button) }) { a -> field(field(a, "importMenu")!!, "dialog") as? Dialog }
                snapshot("import", import)
                instrumentation.runOnMainSync { import.dismiss() }
            }
            File(folder, "appearance.tsv").writeText(rows.joinToString("\n", postfix = "\n"))
            assertEquals("Both panels drew", 3, rows.size)
        } finally {
            prefs.edit().apply {
                fixedKeys().forEach { remove(it) }
                for ((key, value) in before) when (value) { is Int -> putInt(key, value); is Boolean -> putBoolean(key, value) }
            }.commit()
        }
    }

    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
    }
}
