package cz.garon.pulselane

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MapHistoryInstrumentedTest {
    @Test fun reusesCurrentArchivedSetRetiresOldRecordsAndDeletesOnlyOwnedFiles() {
        val base=InstrumentationRegistry.getInstrumentation().targetContext
        val area=File(base.cacheDir,"library-test-"+UUID.randomUUID()).apply { mkdir() }
        val ctx=object:ContextWrapper(base) { override fun getFilesDir()=area; override fun getCacheDir()=area }
        val repo=SongRepository(ctx)
        try {
            val source=File(area,"outside.wav")
            SongRepository.writeDemo(source)
            val song=repo.importFile(source)
            val folder=File(area,"songs/"+song.id)
            val doc=File(folder,"song.json")
            val legacy=JSONObject(doc.readText()).put("schemaVersion",2).put("analysis",JSONObject())
            for (d in Difficulty.entries) legacy.getJSONObject("charts").getJSONObject(d.name).put("algorithmVersion","old-mapper")
            doc.writeText(legacy.toString())
            val canonical=song.charts.mapValues { it.value.toCanonicalJson() }
            val key=hash(Difficulty.entries.joinToString("\n") { canonical.getValue(it) }.toByteArray())
            val saved=JSONObject().apply { Difficulty.entries.forEach { put(it.name,canonical.getValue(it)) } }
            File(folder,"maps.json").writeText(JSONObject().put("schemaVersion",2)
                .put("sourceDocumentSha256",hash(doc.readBytes())).put("activeMapSetId","original").put("sets",JSONArray().put(
                    JSONObject().put("id",key).put("createdAt",12L).put("charts",saved))).toString())
            val old=repo.get(song.id)
            val outdated=old.charts.getValue(Difficulty.NORMAL)
            val current=song.charts.getValue(Difficulty.NORMAL)
            val store=ScoreStore(ctx)
            for (map in listOf(outdated,current)) store.save(map,HoldGame(map).finish().asGameResult())
            // A deliberately undecodable private copy proves the stored matching set is reused.
            File(folder,"audio.source").writeBytes(byteArrayOf(4,5,6))
            val migrated=repo.ensureCurrent(old)
            assertEquals(song.charts,migrated.charts)
            // Tasks 2.1 and 2.3: the stored analysis stays and the retired record becomes the previous-map record.
            assertEquals(setOf("audio.source",AnalysisStore.FILE_NAME,PreviousBest.FILE_NAME,"song.json"),folder.list()!!.toSet())
            assertEquals("old-mapper",PreviousBest.read(File(folder,PreviousBest.FILE_NAME).readText()).getValue(Difficulty.NORMAL).mapperVersion)
            assertNull(store.best(outdated)); assertNotNull(store.best(current))
            assertTrue(doc.setLastModified(1500000000000L))
            repo.ensureCurrent(migrated)
            assertEquals(1500000000000L,doc.lastModified())
            val art=File(area,"sleeves-v1").apply { mkdirs() }
            File(art,"${song.id}.jpg").writeBytes(byteArrayOf(1))
            repo.deleteSong(song.id)
            assertTrue(source.isFile); assertFalse(folder.exists()); assertFalse(File(art,"${song.id}.jpg").exists())
            assertNull(store.best(current)); assertTrue(repo.list().isEmpty())
            repo.cleanupDeleted()
        } finally { area.deleteRecursively() }
    }
    private fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
}
