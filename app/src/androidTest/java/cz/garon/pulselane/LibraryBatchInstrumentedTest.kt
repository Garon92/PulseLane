package cz.garon.pulselane

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.ChartGenerator
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LibraryBatchInstrumentedTest {
    @Test fun batchImportAndRemapProduceTheSameFilesAsSerialWorkAndDeduplicateRaces() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val temp = File(ctx.cacheDir, "batch-test-"+UUID.randomUUID()).apply { check(mkdir()) }
        try {
            val sources = listOf("pulse-fixture-cbr.mp3","pulse-fixture-vbr.mp3","pulse-fixture.wav").map { name ->
                File(temp,name).also { file ->
                    inst.context.assets.open(name).use { input -> file.outputStream().use(input::copyTo) }
                }
            }
            val items = listOf(sources[0],sources[0],sources[1],sources[2])
            var reference: List<List<String>>? = null
            for ((round,parallel) in listOf(false,true,true,false).withIndex()) {
                val repoRoot = File(temp,"library-$round")
                val repo = SongRepository(ctx,repoRoot)
                val start = SystemClock.elapsedRealtime()
                val songs = if (parallel) LibraryBatch.map(items) { _, file -> repo.importFile(file) }
                    else items.map { repo.importFile(it) }
                val imported = SystemClock.elapsedRealtime()
                assertEquals(songs[0].id,songs[1].id)
                val distinct = songs.distinctBy { it.id }
                assertEquals(3,distinct.size)
                val bytes = distinct.map { song -> song.charts.values.map { it.toCanonicalJson() } }
                if (reference == null) reference = bytes else assertEquals(reference, bytes)
                distinct.forEach { song ->
                    val file = File(repoRoot,"${song.id}/song.json")
                    val old = JSONObject(file.readText())
                    old.getJSONObject("charts").apply {
                        keys().forEach { level -> getJSONObject(level).put("algorithmVersion","percussion-phrases-v9") }
                    }
                    file.writeText(old.toString())
                }
                val begin = SystemClock.elapsedRealtime()
                val fresh = if (parallel) LibraryBatch.map(distinct) { _, song -> repo.ensureCurrent(song) }
                    else distinct.map { repo.ensureCurrent(it) }
                val end = SystemClock.elapsedRealtime()
                assertEquals(bytes, fresh.map { it.charts.values.map { map -> map.toCanonicalJson() } })
                assertTrue(fresh.all { s -> s.charts.values.all { it.algorithmVersion == ChartGenerator.ALGORITHM_VERSION } })
                assertTrue(repoRoot.list().orEmpty().none { it.startsWith('.') })
                Log.i("PulseBatch", "round=$round parallel=$parallel width=${LibraryBatch.width} importMs=${imported-start} remapMs=${end-begin}")
            }
        } finally { temp.deleteRecursively() }
    }
}
