package cz.garon.pulselane

import android.app.Activity
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MapHistoryUiInstrumentedTest {
    @Test fun startupReplacesOutdatedMapBeforePlayAndReopeningSkipsRewrites() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val id=UUID.randomUUID().toString()
        val dir=File(ctx.filesDir,"songs/$id").apply { check(mkdirs()) }
        val prefs=ctx.getSharedPreferences("settings",Activity.MODE_PRIVATE)
        val previous=prefs.getString("song",null)
        try {
            SongRepository.writeDemo(File(dir,"audio.source"))
            val doc=File(dir,"song.json")
            val charts=JSONObject().apply {
                for (d in Difficulty.entries) put(d.name,JSONObject(Chart(24.0,d,"1".repeat(64),"old",0,120.0,
                    listOf(Stage(0,0.0,24.0)),listOf(Note(1.0,0,0))).toCanonicalJson()))
            }
            doc.writeText(JSONObject().put("schemaVersion",2).put("id",id).put("createdAt",1)
                .put("title","Library upgrade test").put("charts",charts).toString())
            prefs.edit().putString("song",id).commit()
            repeat(2) { launch ->
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    var ready=false
                    val deadline=SystemClock.uptimeMillis()+15000
                    while(!ready && SystemClock.uptimeMillis()<deadline) {
                        scenario.onActivity { a -> ready=a.findViewById<Button>(R.id.play_button).isEnabled &&
                            a.findViewById<android.widget.TextView>(R.id.selected_title).text=="Library upgrade test" }
                        SystemClock.sleep(25)
                    }
                    assertTrue(ready)
                    scenario.onActivity { a -> assertFalse(descendants(a.window.decorView).any { it is ScrollView })
                        assertTrue(a.findViewById<View>(R.id.play_button).isShown)
                        assertTrue("Task 8.7: the song is deleted by holding its sleeve", a.findViewById<View>(R.id.library_list).isLongClickable)
                    }
                }
                assertEquals(ChartGenerator.ALGORITHM_VERSION,SongRepository(ctx).get(id).charts.getValue(Difficulty.NORMAL).algorithmVersion)
                if(launch==0) assertTrue(doc.setLastModified(1500000000000L)) else assertEquals(1500000000000L,doc.lastModified())
            }
        } finally {
            prefs.edit().putString("song",previous).commit()
            if(dir.isDirectory) SongRepository(ctx).deleteSong(id)
        }
    }
    private fun descendants(root:View):Sequence<View> = sequence {
        yield(root)
        if(root is ViewGroup) for(i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
    }
}
