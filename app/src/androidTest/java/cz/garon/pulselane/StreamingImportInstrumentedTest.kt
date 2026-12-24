package cz.garon.pulselane

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class StreamingImportInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = instrumentation.targetContext

    @Test fun streamedMp3MatchesPreparedDecoderAcrossEndAndBackwardSeek() {
        for (name in listOf("pulse-fixture-cbr.mp3","pulse-fixture-vbr.mp3")) {
            val source = File.createTempFile("stream-test-", ".mp3", ctx.cacheDir)
            val library = File(ctx.cacheDir, UUID.randomUUID().toString())
            try {
                instrumentation.context.assets.open(name).use { input -> source.outputStream().use(input::copyTo) }
                val song = SongRepository(ctx,library).importFile(source)
                val index = requireNotNull(storedIndex(library,song.id))
                PlayablePcmDecoder.prepare(source, ctx.cacheDir).use { reference ->
                    fun scratch() = ctx.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("play-stream-") }.toSet()
                    val before = scratch()
                    StreamingSongAudio(source, ctx.cacheDir, index).use { streamed ->
                        val temporary = (scratch() - before).single()
                        assertEquals(reference.frameCount,streamed.frameCount)
                        reference.openReader().use { expected -> streamed.openReader().use { actual ->
                            for (frame in listOf(0L,179L,streamed.frameCount-1021,5123L)) {
                                val a = ByteArray(1021 * reference.bytesPerFrame); val b = ByteArray(a.size)
                                actual.seekToFrame(frame); expected.seekToFrame(frame)
                                assertEquals(expected.readFrames(a,1021),actual.readFrames(b,1021))
                                assertArrayEquals(a,b)
                                if (frame == 0L) assertTrue("Countdown only needs a short prefix",
                                    temporary.length() < reference.sampleRate * reference.bytesPerFrame * 4L)
                            }
                        } }
                        val window = cz.garon.pulselane.core.SongWindow(.15, 1.15)
                        val clipped = SongPlayback(streamed, window)
                        val rate = reference.sampleRate
                        val first = (.15 * rate).roundToInt()
                        val end = (1.15 * rate).roundToInt()
                        assertEquals((end - first).toLong(), clipped.frameCount)
                        PcmOutputFrameReader.open(clipped, 512).use { output ->
                            reference.openReader().use { original ->
                                var attenuated = 0
                                for (pos in listOf(0L, clipped.frameCount - 512, rate / 2L, 0L)) {
                                    val raw = ByteArray(512 * reference.bytesPerFrame)
                                    val actual = ByteArray(raw.size)
                                    original.seekToFrame(first + pos)
                                    output.seekToFrame(pos)
                                    assertEquals(512, original.readFrames(raw, 512))
                                    assertEquals(512, output.readFrames(actual, 512))
                                    val samples = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                                    val played = ByteBuffer.wrap(actual).order(ByteOrder.LITTLE_ENDIAN)
                                    for (n in 0 until 512) {
                                        val f = pos + n
                                        val t = minOf(f.toDouble() / (rate*.035).roundToInt(),
                                            (clipped.frameCount - 1 - f).toDouble() / (rate*.18).roundToInt(), 1.0)
                                        for (ch in 0 until reference.channelCount) {
                                            val value = samples.short * index.gain
                                            val expected = (value * t * t * (3 - 2*t)).roundToInt().coerceIn(-32768,32767)
                                            assertEquals(expected.toDouble(), played.short.toDouble(), 1.0)
                                            if (t < .9 && kotlin.math.abs(value) > 100) attenuated++
                                        }
                                    }
                                }
                                assertTrue("Faded real decoded audio", attenuated > 40)
                                output.seekToFrame(clipped.frameCount)
                                assertEquals(0, output.readFrames(ByteArray(64 * reference.bytesPerFrame), 64))
                            }
                        }
                        // Read what the playback worker will actually submit, including replay after a seek.
                        assertTrue(index.gain > 0 && index.gain != 1.0)
                        PcmOutputFrameReader.open(streamed, 512).use { output ->
                            reference.openReader().use { raw ->
                                assertEquals(RawPcmEncoding.S16_LE, index.layout.sourceEncoding)
                                val expected = ByteArray(512 * reference.bytesPerFrame)
                                val actual = ByteArray(expected.size)
                                for (frame in listOf(5123L, 179L)) {
                                    raw.seekToFrame(frame)
                                    output.seekToFrame(frame)
                                    assertEquals(512, raw.readFrames(expected, 512))
                                    assertEquals(512, output.readFrames(actual, 512))
                                    val sourceSamples = ByteBuffer.wrap(expected).order(ByteOrder.LITTLE_ENDIAN)
                                    val gained = ByteBuffer.wrap(actual).order(ByteOrder.LITTLE_ENDIAN)
                                    while (sourceSamples.hasRemaining()) {
                                        assertEquals((sourceSamples.short * index.gain).roundToInt(), gained.short.toInt())
                                    }
                                }
                            }
                        }
                    }
                    assertEquals(before, scratch())
                }
            } finally { source.delete(); library.deleteRecursively() }
        }
    }

    @Test fun importDerivesGainFromSamplesEvenWhenBothFilesHaveTheSameTitle() {
        val root = File(ctx.cacheDir, UUID.randomUUID().toString()).apply { check(mkdir()) }
        try {
            fun importGain(amplitude: Double, folder: String): Double {
                val dir = File(root, folder).apply { check(mkdir()) }
                val source = File(dir, "Stejný název.wav")
                val rate = 22050
                val frames = rate * 3
                val bytes = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
                bytes.put("RIFF".toByteArray()).putInt(36 + frames*2).put("WAVEfmt ".toByteArray())
                    .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate*2)
                    .putShort(2).putShort(16).put("data".toByteArray()).putInt(frames*2)
                repeat(frames) { i ->
                    val accent = if (i % 5512 < 1378) 1.0 else .72
                    bytes.putShort((32767 * amplitude * accent * kotlin.math.sin(2*Math.PI*997*i/rate)).roundToInt().toShort())
                }
                source.writeBytes(bytes.array())
                val library = File(dir, "songs")
                val song = SongRepository(ctx, library).importFile(source)
                return requireNotNull(storedIndex(library, song.id)).gain
            }
            val quiet = importGain(.20, "quiet")
            val loud = importGain(.40, "loud")
            assertTrue(quiet > 1 && loud < 1)
            assertEquals(2.0, quiet / loud, .015)
        } finally { root.deleteRecursively() }
    }

    @Test fun multiplePickerItemsContinuePastBadFileAndKeepCompletedSongs() {
        val root = File(ctx.cacheDir,UUID.randomUUID().toString()).apply { check(mkdir()) }
        val repository = SongRepository(ctx)
        val initial = repository.list().mapTo(mutableSetOf()) { it.id }
        val prefs=ctx.getSharedPreferences("settings", Activity.MODE_PRIVATE)
        val previous=prefs.getString("song",null)
        try {
            val files = listOf("pulse-fixture-vbr.mp3", "broken.mp3", "pulse-fixture-cbr.mp3").map { name ->
                File(root,name).apply {
                    if (name == "broken.mp3") writeText("broken")
                    else instrumentation.context.assets.open(name).use { input -> outputStream().use(input::copyTo) }
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                fun waitUntil(check: (MainActivity)->Boolean) {
                    val deadline = SystemClock.uptimeMillis()+60000
                    do {
                        var found=false
                        scenario.onActivity { found=check(it) }
                        if(found) return
                        SystemClock.sleep(75)
                    } while(SystemClock.uptimeMillis()<deadline)
                    error("Batch import timed out")
                }
                waitUntil { it.findViewById<Button>(R.id.import_button).isEnabled }
                scenario.onActivity { a ->
                    val result = Intent().apply {
                        clipData = ClipData.newRawUri("songs",Uri.fromFile(files[0])).apply {
                            files.drop(1).forEach { addItem(ClipData.Item(Uri.fromFile(it))) }
                        }
                        data = Uri.fromFile(files.first())
                    }
                    deliverPickerResult(a,result)
                }
                waitUntil { it.findViewById<Button>(R.id.import_button).isEnabled &&
                    it.findViewById<TextView>(R.id.import_status).text.contains("2 / 3") }
                val songs = repository.list()
                val selected = listOf(files.first(), files.last()).map { file ->
                    songs.single { song -> repository.audioFile(song.id).let { copy ->
                        copy.length() == file.length() && copy.readBytes().contentEquals(file.readBytes())
                    } }
                }
                assertEquals(2,selected.map { it.id }.distinct().size)
                assertTrue(selected.all { storedIndex(File(ctx.filesDir,"songs"),it.id) != null })
            }
        } finally {
            repository.list().filter { it.id !in initial }.forEach { repository.deleteSong(it.id) }
            prefs.edit().putString("song",previous).commit()
            root.deleteRecursively()
        }
    }

    private fun storedIndex(root: File, id: String): PlaybackIndex? {
        val document = org.json.JSONObject(File(root,"$id/song.json").readText())
        return PlaybackIndex.parse(document.getJSONObject("playback").toString())
    }

    private fun deliverPickerResult(activity: MainActivity, result: Intent) {
        val callback = MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java)
        callback.isAccessible = true
        callback.invoke(activity,10,Activity.RESULT_OK,result)
    }
}
