package cz.garon.pulselane

import android.animation.ValueAnimator
import android.text.Editable
import android.text.TextWatcher
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import cz.garon.pulselane.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecapTallyInstrumentedTest {
    @Test fun maximumScoreCountsThroughStarsAndEachMasteryMedal() {
        val points = mutableListOf<Int>()
        val medals = linkedSetOf<String>()
        val chart = Chart(4.0,Difficulty.NORMAL,"0".repeat(64),ChartGenerator.ALGORITHM_VERSION,0,
            null,listOf(Stage(0,0.0,4.0)),listOf(Note(1.0,0,0)))
        val result = GameResult(1_000_000,100.0,1,Medal.DIAMOND_PERFECT,1,0,0,0,0,1,true)
        val finished = CountDownLatch(1)
        fun observe(label: TextView, update: (String) -> Unit) {
            update(label.text.toString())
            label.addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(text: Editable) = update(text.toString())
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            })
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val recap = RecapView(activity,SongSleeve("Daybreak","Robin Winter",210,null),
                    SleeveStore(activity),chart,result,null,{},{})
                observe(recap.findViewById(R.id.result_score)) { score ->
                    points += score.replace(" ","").toInt()
                }
                observe(recap.findViewById(R.id.result_medal)) { medal ->
                    medals += medal
                    if (medal == "DOKONALÝ DIAMANT") finished.countDown()
                }
                activity.setContentView(recap)
            }
            assertTrue("Tally did not finish",finished.await(7,TimeUnit.SECONDS))
            // Detach on the main thread so no more animation frames mutate these collections.
            scenario.onActivity { activity ->
                if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("captureRecap") == "1") {
                    val view = activity.window.decorView
                    val bmp = android.graphics.Bitmap.createBitmap(view.width,view.height,android.graphics.Bitmap.Config.ARGB_8888)
                    view.draw(android.graphics.Canvas(bmp))
                    java.io.File(activity.getExternalFilesDir(null),"recap-080.png").outputStream().use {
                        bmp.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
                    }
                    bmp.recycle()
                }
                activity.setContentView(android.view.View(activity))
            }
            assertEquals(50_000,points.last())
            assertEquals("DOKONALÝ DIAMANT",medals.last())
            if (ValueAnimator.areAnimatorsEnabled()) {
                assertTrue("Scores $points", points.any { it in 1 until 47_500 })
                assertTrue(points.zipWithNext().all { (a,b) -> a <= b })
                assertTrue("Medals $medals",medals.containsAll(listOf("ZLATO","PLATINA","DIAMANT")))
            }
        }
    }
}
