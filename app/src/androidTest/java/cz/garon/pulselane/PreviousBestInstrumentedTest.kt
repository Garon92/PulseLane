package cz.garon.pulselane

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.GameResult
import cz.garon.pulselane.core.Medal
import cz.garon.pulselane.core.PreviousBest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Task 2.3: a mapper update keeps the best result on the retired chart as "record on the previous map". */
@RunWith(AndroidJUnit4::class)
class PreviousBestInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun mapperUpdateKeepsTheBestResultAsPreviousMapRecord() {
        val root = File(context.cacheDir, "previous-best-${UUID.randomUUID()}")
        try {
            val repository = SongRepository(context, root)
            val song = repository.createDemo()
            val directory = File(root, song.id)
            // Pretend the saved charts came from an older mapper and the player set a record on Hard.
            val document = File(directory, "song.json")
            val json = JSONObject(document.readText())
            for (level in Difficulty.entries) json.getJSONObject("charts").getJSONObject(level.name).put("algorithmVersion", "older-mapper")
            document.writeText(json.toString())
            val old = repository.get(song.id).charts.getValue(Difficulty.HARD)
            val store = ScoreStore(context)
            assertTrue(store.save(old, GameResult(900_000, 93.5, 12, Medal.NONE, 10, 5, 3, 0, 0, old.notes.size, true)))

            val current = repository.ensureCurrent(repository.get(song.id))
            val row = current.previousBests.getValue(Difficulty.HARD)
            assertEquals(900_000, row.score)
            assertEquals(93.5, row.accuracyPercent, 0.0)
            assertEquals("older-mapper", row.mapperVersion)
            assertEquals(setOf(Difficulty.HARD), current.previousBests.keys)
            assertNull("The retired chart's record is deleted", store.best(old))
            assertNull("The new map starts without a record", store.best(current.charts.getValue(Difficulty.HARD)))
            assertTrue(File(directory, PreviousBest.FILE_NAME).isFile)
            assertEquals(row, repository.get(song.id).previousBests[Difficulty.HARD])
            assertEquals(row, PreviousBest.shown(row, null))
        } finally {
            root.deleteRecursively()
        }
    }
}
