package cz.garon.pulselane

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.SyncOffsets
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Task 8.7: the settings open in the import's look instead of a stock grey dialog, save every change at once and keep
 * every control at least 48 dp tall. Saves files/settings-panel.png; nothing is played.
 */
@RunWith(AndroidJUnit4::class)
class SettingsPanelInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun settingsOpenInTheImportsLookAndSaveAtOnce() {
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val hadStrict = prefs.contains("strict_run"); val strictBefore = prefs.getBoolean("strict_run", true)
        fun syncKeys() = prefs.all.keys.filter { it.startsWith("sync_") || it == SyncSettings.OLD_KEY }
        val savedSync = prefs.all.filterKeys { it in syncKeys() }
        assertTrue(prefs.edit().apply { syncKeys().forEach { remove(it) } }.putBoolean("strict_run", true).putInt(SyncSettings.OLD_KEY, 0).commit())
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { a ->
                    assertTrue(descendants(a.window.decorView).filterIsInstance<Button>().single { it.contentDescription == "Nastavení" }.performClick())
                }
                var laidOut = false
                val deadline = SystemClock.uptimeMillis() + 3_000
                while (!laidOut && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { a -> laidOut = (panel(a)?.findViewById<View>(R.id.settings_done)?.height ?: 0) > 0 }
                    if (!laidOut) SystemClock.sleep(50)
                }
                assertTrue("The settings panel did not open", laidOut)
                scenario.onActivity { a ->
                    val panel = requireNotNull(panel(a))
                    assertTrue(panel.isShowing)
                    assertFalse("No stock dialog", panel is AlertDialog)
                    val texts = descendants(panel.window!!.decorView).filterIsInstance<TextView>().map { it.text.toString() }.toList()
                    assertTrue("The import's heading and title", "PULSELANE" in texts && "Nastavení" in texts)

                    val strict = panel.findViewById<Switch>(R.id.settings_strict)
                    assertTrue(strict.isChecked)
                    // A switch toggles on a click; performClick reports only whether a click listener ran.
                    strict.performClick()
                    assertFalse(strict.isChecked)
                    assertFalse("The switch saves at once", prefs.getBoolean("strict_run", true))

                    val slider = panel.findViewById<SeekBar>(R.id.settings_calibration)
                    // Task 8.11: the slider sets the audio offset of the output media plays through, here the speaker.
                    assertEquals("Kalibrace synchronizace pro reproduktor v milisekundách", slider.contentDescription)
                    assertTrue(slider.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 280f) }))
                    assertEquals("The slider saves at once", 30, prefs.getInt(SyncOffsets.AUDIO_PREFIX + SyncOffsets.SPEAKER, 0))
                    assertEquals("Other outputs keep the old calibration", 0, SyncSettings.read(a).audioMs(SyncOffsets.WIRED))
                    assertTrue("Kalibrace pro reproduktor   +30 ms" in descendants(panel.window!!.decorView).filterIsInstance<TextView>().map { it.text.toString() })
                    assertNull("No touch offset, no line for it", panel.findViewById<View>(R.id.settings_touch_reset))

                    val minimum = 48 * a.resources.displayMetrics.density - 1
                    for (control in listOf<View>(strict, slider, panel.findViewById<Button>(R.id.settings_done)))
                        assertTrue("${control.javaClass.simpleName} is ${control.height} px", control.height >= minimum)
                }
                SystemClock.sleep(400)
                val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                try { File(ctx.filesDir, "settings-panel.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                finally { bitmap.recycle() }
                scenario.onActivity { a ->
                    val panel = requireNotNull(panel(a))
                    assertTrue(panel.findViewById<Button>(R.id.settings_done).performClick())
                    assertFalse("Hotovo closes the settings", panel.isShowing)
                }
            }
        } finally {
            prefs.edit().apply {
                if (hadStrict) putBoolean("strict_run", strictBefore) else remove("strict_run")
                syncKeys().forEach { remove(it) }
                savedSync.forEach { (key, value) -> if (value is Int) putInt(key, value) }
            }.commit()
        }
    }

    /**
     * A review of 30. 11. 2026: the results' "Nastavit posun dotyků" moved an offset no screen showed or could undo. The
     * settings show it once it is not zero and set it back to zero; the calibration slider then keeps it at zero.
     */
    @Test fun theTouchOffsetFromTheResultsShowsAndGoesBackToZero() {
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        fun syncKeys() = prefs.all.keys.filter { it.startsWith("sync_") || it == SyncSettings.OLD_KEY }
        val savedSync = prefs.all.filterKeys { it in syncKeys() }
        assertTrue(prefs.edit().apply { syncKeys().forEach { remove(it) } }.putInt(SyncSettings.OLD_KEY, 0).commit())
        SyncSettings.write(ctx, SyncSettings.read(ctx).withInput(30))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { a ->
                    assertTrue(descendants(a.window.decorView).filterIsInstance<Button>().single { it.contentDescription == "Nastavení" }.performClick())
                }
                var reset: Button? = null
                val deadline = SystemClock.uptimeMillis() + 3_000
                while ((reset?.height ?: 0) == 0 && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { a -> reset = panel(a)?.findViewById(R.id.settings_touch_reset) }
                    if ((reset?.height ?: 0) == 0) SystemClock.sleep(50)
                }
                scenario.onActivity { a ->
                    val panel = requireNotNull(panel(a))
                    val button = requireNotNull(reset) { "The settings offer no reset of the touch offset" }
                    val line = panel.findViewById<TextView>(R.id.settings_touch_offset)
                    assertEquals("Posun dotyků z výsledků: +30 ms", line.text.toString())
                    assertTrue("${button.height} px", button.height >= 48 * a.resources.displayMetrics.density - 1)
                    assertTrue(button.performClick())
                    assertEquals("Back to zero at once", 0, SyncSettings.read(a).inputMs)
                    assertEquals("Posun dotyků z výsledků: 0 ms", line.text.toString())
                    assertFalse(button.isEnabled)
                    val slider = panel.findViewById<SeekBar>(R.id.settings_calibration)
                    assertTrue(slider.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 270f) }))
                    assertEquals(20, SyncSettings.read(a).audioMs(SyncOffsets.SPEAKER))
                    assertEquals("The slider keeps the touch offset at zero", 0, SyncSettings.read(a).inputMs)
                    panel.dismiss()
                }
            }
        } finally {
            prefs.edit().apply {
                syncKeys().forEach { remove(it) }
                savedSync.forEach { (key, value) -> if (value is Int) putInt(key, value) }
            }.commit()
        }
    }

    /**
     * The owner's choice of 24. 11. 2026: unless the player turns it on, a missed note or a tap into an empty lane does not
     * end the attempt. With no saved choice the switch is off and a game opens without the strict run; turning the switch
     * on saves it.
     */
    @Test fun theStrictRunIsOffUntilThePlayerTurnsItOn() {
        val ctx = instrumentation.targetContext
        val prefs = ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val hadStrict = prefs.contains("strict_run"); val strictBefore = prefs.getBoolean("strict_run", false)
        assertTrue(prefs.edit().remove("strict_run").commit())
        try {
            assertFalse(GameActivity.STRICT_RUN_DEFAULT)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { a ->
                    assertTrue(descendants(a.window.decorView).filterIsInstance<Button>().single { it.contentDescription == "Nastavení" }.performClick())
                }
                var strict: Switch? = null
                val deadline = SystemClock.uptimeMillis() + 3_000
                while (strict == null && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { a -> strict = panel(a)?.findViewById(R.id.settings_strict) }
                    if (strict == null) SystemClock.sleep(50)
                }
                scenario.onActivity { _ ->
                    val switch = requireNotNull(strict) { "The settings panel did not open" }
                    assertFalse("Off with no saved choice", switch.isChecked)
                    assertFalse("Looking at the settings saves nothing", prefs.contains("strict_run"))
                    switch.performClick()
                    assertTrue(switch.isChecked)
                    assertTrue("Turning it on saves at once", prefs.getBoolean("strict_run", false))
                }
            }
            // A game opened with no saved choice plays without the strict run.
            assertTrue(prefs.edit().remove("strict_run").commit())
            withGameSong { _, launch ->
                assertTrue(prefs.edit().remove("strict_run").commit())
                GameScreen(launch).use { game ->
                    assertFalse(game.read { GameActivity::class.java.getDeclaredField("strict").apply { isAccessible = true }.getBoolean(it) })
                }
            }
        } finally {
            prefs.edit().apply { if (hadStrict) putBoolean("strict_run", strictBefore) else remove("strict_run") }.commit()
        }
    }

    private fun panel(a: MainActivity) = MainActivity::class.java.getDeclaredField("settingsPanel").apply { isAccessible = true }.get(a) as? Dialog

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
    }
}
