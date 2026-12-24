package cz.garon.pulselane

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.GameResult
import cz.garon.pulselane.core.Medal
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/** Library export and import: songs, maps, audio and records come back whole, nothing is overwritten. */
@RunWith(AndroidJUnit4::class)
class LibraryBackupInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun aBackupBringsSongsAndRecordsBackAndNeverOverwrites() {
        val repository = SongRepository(context)
        val store = ScoreStore(context)
        val existing = repository.list().map { it.id }.toSet()
        val nonce = UUID.randomUUID().toString().take(8)
        val sources = (0..1).map { File(context.cacheDir, "backup-$nonce-$it.wav") }
        val zip = File(context.cacheDir, "backup-$nonce.zip")
        val owned = mutableListOf<String>()
        try {
            sources.forEachIndexed { index, file ->
                writePulseWave(file, UUID.randomUUID())
                owned += repository.importFile(file, "Backup fixture $index $nonce").id.also { check(it !in existing) }
            }
            val songs = owned.map { repository.get(it) }
            val chart = songs[0].charts.getValue(Difficulty.NORMAL)
            val notes = chart.notes.size
            assertTrue(store.save(chart, GameResult(410_000, 91.5, notes, Medal.NONE, notes, 0, 0, 0, 0, notes, true)))
            store.reach(chart, 3.0)
            val best = requireNotNull(store.best(chart))
            val audio = owned.map { repository.audioFile(it).readBytes() }

            val exported = zip.outputStream().use { LibraryBackup(context).export(it) }
            assertTrue("Both fixtures went out", exported.songs >= 2 && exported.records >= 2)

            // A new phone: the fixtures and their records are gone.
            owned.forEach { File(context.filesDir, "songs/$it").deleteRecursively() }
            store.remove(songs.flatMap { song -> song.charts.values.flatMap { ScoreStore.identities(it) } })
            assertFalse(repository.list().any { it.id in owned })

            val restored = zip.inputStream().use { LibraryBackup(context).import(it) }
            assertEquals("Both fixtures came back", 2, restored.songs)
            for ((index, id) in owned.withIndex()) {
                val song = repository.get(id)
                assertEquals("Maps come back unchanged", songs[index].charts, song.charts)
                assertEquals(songs[index].title, song.title)
                assertArrayEquals("Audio comes back byte for byte", audio[index], repository.audioFile(id).readBytes())
                // A review of 30. 11. 2026: the old phone's playback index is not trusted; this phone measures its own.
                assertNull("No playback index from the backup", org.json.JSONObject(File(context.filesDir, "songs/$id/song.json").readText()).optJSONObject("playback"))
                assertEquals("…and measures the same here", songs[index].playbackMetadata, repository.ensurePlayback(song) { false }.playbackMetadata)
            }
            assertEquals("The record comes back", best, store.best(chart))
            assertEquals("How far an attempt got comes back", 3.0, requireNotNull(store.reach(chart, 0.0)), 0.0)

            val again = zip.inputStream().use { LibraryBackup(context).import(it) }
            assertEquals("A second import adds nothing", 0, again.songs)
            assertTrue("…and overwrites no song or record", again.skippedSongs >= 2 && again.skippedRecords >= 2)
        } finally {
            owned.forEach { File(context.filesDir, "songs/$it").deleteRecursively() }
            sources.forEach { it.delete() }
            zip.delete()
        }
    }

    /**
     * A review of 30. 11. 2026: a restore added a song again that this phone had imported itself (same audio, another id).
     * It now keeps the library's copy; the backup's records, made for the same maps, still come back.
     */
    @Test fun aRestoreDoesNotAddASongThePhoneHasUnderAnotherId() {
        val repository = SongRepository(context)
        val store = ScoreStore(context)
        val existing = repository.list().map { it.id }.toSet()
        val nonce = UUID.randomUUID()
        val source = File(context.cacheDir, "backup-twin-$nonce.wav")
        val zip = File(context.cacheDir, "backup-twin-$nonce.zip")
        val owned = mutableListOf<String>()
        try {
            writePulseWave(source, nonce)
            val first = repository.importFile(source, "Twin fixture $nonce").also { owned += it.id; check(it.id !in existing) }
            val chart = first.charts.getValue(Difficulty.NORMAL)
            val notes = chart.notes.size
            assertTrue(store.save(chart, GameResult(410_000, 91.5, notes, Medal.NONE, notes, 0, 0, 0, 0, notes, true)))
            val best = requireNotNull(store.best(chart))
            zip.outputStream().use { LibraryBackup(context).export(it) }

            // This phone: the song was gone and the same file came in again, under a new id, without its record.
            File(context.filesDir, "songs/${first.id}").deleteRecursively()
            store.remove(first.charts.values.flatMap { ScoreStore.identities(it) })
            val again = repository.importFile(source, "Twin fixture $nonce").also { owned += it.id }
            assertTrue("A new id for the same audio", again.id != first.id && again.originalFingerprint == first.originalFingerprint)

            val restored = zip.inputStream().use { LibraryBackup(context).import(it) }
            assertEquals("The backup's copy is not added", 0, restored.songs)
            assertFalse(File(context.filesDir, "songs/${first.id}").exists())
            assertEquals("One song of this audio", 1, repository.list().count { it.originalFingerprint == first.originalFingerprint })
            assertTrue(restored.skippedSongs >= 1)
            assertEquals("The record of the same map comes back to the phone's copy", best, store.best(again.charts.getValue(Difficulty.NORMAL)))
        } finally {
            owned.forEach { File(context.filesDir, "songs/$it").deleteRecursively() }
            repository.list().filter { it.id in owned }.forEach { song -> store.remove(song.charts.values.flatMap { ScoreStore.identities(it) }) }
            source.delete(); zip.delete()
        }
    }

    @Test fun aBackupWritesOnlyTheNamesItCanHold() {
        val zip = File(context.cacheDir, "backup-evil-${UUID.randomUUID()}.zip")
        val id = UUID.randomUUID().toString()
        try {
            fun backup(vararg names: String) = ZipOutputStream(zip.outputStream()).use { out ->
                fun entry(name: String, text: String) { out.putNextEntry(ZipEntry(name)); out.write(text.toByteArray()); out.closeEntry() }
                entry(LibraryBackup.MANIFEST, """{"format":"${LibraryBackup.FORMAT}"}""")
                names.forEach { entry(it, "x") }
            }
            fun nothingWritten() {
                assertFalse(File(context.filesDir, "evil.txt").exists())
                assertFalse(File(context.filesDir, "songs/$id").exists())
                assertFalse(File(context.filesDir, "songs/.restore-$id").exists())
                assertFalse(File(context.filesDir, "records/evil.json").exists())
            }
            // Names a backup cannot hold: a folder inside a song, a song that is no song id, a stray record, a file at the top.
            backup("songs/$id/sub/evil.txt", "songs/not-a-song/evil.txt", "records/evil.json", "evil.txt")
            val summary = zip.inputStream().use { LibraryBackup(context).import(it) }
            assertEquals(0, summary.songs)
            assertEquals(0, summary.records)
            nothingWritten()
            // A path out of the library: Android refuses it already while reading (API 34), the backup's own names otherwise.
            backup("songs/$id/../../evil.txt", "records/../evil.txt")
            val escaped = runCatching { zip.inputStream().use { LibraryBackup(context).import(it) } }.getOrNull()
            assertTrue("Refused, or nothing imported", escaped == null || (escaped.songs == 0 && escaped.records == 0))
            nothingWritten()

            ZipOutputStream(zip.outputStream()).use { out -> out.putNextEntry(ZipEntry("song.json")); out.write("{}".toByteArray()); out.closeEntry() }
            val refusal = runCatching { zip.inputStream().use { LibraryBackup(context).import(it) } }.exceptionOrNull()
            assertNotNull("A zip that is not a backup is refused", refusal)
            assertEquals(context.getString(R.string.backup_not_ours), refusal?.message)
        } finally { zip.delete() }
    }

    /** Review of release J: an entry larger than a file of this app can be is no backup of ours, and nothing of it is kept. */
    @Test fun aBackupWithAnOversizedEntryIsRefusedWhole() {
        val zip = File(context.cacheDir, "backup-big-${UUID.randomUUID()}.zip")
        val id = UUID.randomUUID().toString()
        val record = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val manifest = """{"format":"${LibraryBackup.FORMAT}"}""".toByteArray()
        try {
            fun backup(first: ByteArray, vararg entries: Pair<String, Int>) = ZipOutputStream(zip.outputStream().buffered()).use { out ->
                out.putNextEntry(ZipEntry(LibraryBackup.MANIFEST)); out.write(first); out.closeEntry()
                for ((name, size) in entries) { out.putNextEntry(ZipEntry(name)); out.write(ByteArray(size)); out.closeEntry() }
            }
            fun refused(what: String, fileLimit: Long = AudioDecoder.MAX_FILE_BYTES) {
                val refusal = runCatching { zip.inputStream().use { LibraryBackup(context, fileLimit).import(it) } }.exceptionOrNull()
                assertEquals(what, context.getString(R.string.backup_not_ours), refusal?.message)
                assertFalse("$what: no song", File(context.filesDir, "songs/$id").exists())
                assertFalse("$what: no half-restored song", File(context.filesDir, "songs/.restore-$id").exists())
                assertTrue("$what: no record", File(context.filesDir, "records").list().orEmpty().none { it.startsWith(record) })
            }
            // A manifest padded far beyond its one line: valid JSON, but never read whole.
            backup(manifest + ByteArray(LibraryBackup.MANIFEST_BYTES.toInt()) { ' '.code.toByte() })
            refused("an oversized manifest")
            backup(manifest, "records/$record.json" to LibraryBackup.RECORD_BYTES.toInt() + 1)
            refused("an oversized record")
            // One file of a song over the limit for a file.
            backup(manifest, "songs/$id/song.json" to 10, "songs/$id/audio.source" to 4097)
            refused("an oversized song file", fileLimit = 4096)
            // Files within the limit each, but more of them than a song's folder can hold: the audio and 32 MB besides.
            val file = 8 * 1024 * 1024
            backup(manifest, *(0..4).map { "songs/$id/part$it.bin" to file }.toTypedArray(), "songs/$id/last.bin" to 1)
            refused("an oversized song", fileLimit = file.toLong())
            // Exactly at the limits it is read; this folder is no song, so nothing comes back, and nothing is refused.
            backup(manifest, *(0..4).map { "songs/$id/part$it.bin" to file }.toTypedArray())
            val summary = zip.inputStream().use { LibraryBackup(context, file.toLong()).import(it) }
            assertEquals(0, summary.songs)
            assertFalse(File(context.filesDir, "songs/$id").exists())
            assertFalse(File(context.filesDir, "songs/.restore-$id").exists())
        } finally { zip.delete() }
    }

    /**
     * Review of 24. 11. 2026: songs and records were copied under two locks, one after the other. A map conversion that
     * committed between them had moved a song's records into its folder as earlier bests, so a song copied before it came
     * back with neither. Every file of a backup, the records too, is copied while the library is held.
     */
    @Test fun recordsAreCopiedWhileTheLibraryIsHeld() {
        val repository = SongRepository(context)
        val nonce = UUID.randomUUID().toString().take(8)
        val source = File(context.cacheDir, "backup-held-$nonce.wav")
        val zip = File(context.cacheDir, "backup-held-$nonce.zip")
        var owned: String? = null
        try {
            writePulseWave(source, UUID.randomUUID())
            val song = repository.importFile(source, "Backup held $nonce")
            owned = song.id
            val chart = song.charts.getValue(Difficulty.NORMAL)
            val notes = chart.notes.size
            assertTrue(ScoreStore(context).save(chart, GameResult(300_000, 80.0, notes, Medal.NONE, notes, 0, 0, 0, 0, notes, true)))
            // Asked once before every file: whether this thread holds the library's lock then.
            val held = mutableListOf<Boolean>()
            val exported = zip.outputStream().use { out -> LibraryBackup(context).export(out) { held += SongRepository.holdsPublication(); false } }
            val entries = ZipFile(zip).use { file -> file.entries().asSequence().map { it.name }.toList() }
            val records = entries.count { it.startsWith("records/") }
            assertTrue("The fixture's record went out", records >= 1 && exported.records == records)
            assertEquals("Asked for every song file and every record", entries.count { it.startsWith("songs/") } + records, held.size)
            assertTrue("The library is held for every file, the records included: $held", held.all { it })
            assertFalse("…and released afterwards", SongRepository.holdsPublication())
        } finally {
            owned?.let { id ->
                runCatching { repository.deleteSong(id) }
                File(context.filesDir, "songs/$id").deleteRecursively()
            }
            source.delete(); zip.delete()
        }
    }

    /**
     * Review of 24. 11. 2026: a restore whose process was killed left its staged songs (".restore-<id>", each as large as
     * a song) in the library's folder for good. The library's own cleanup removes them, but not under a running restore.
     */
    @Test fun aKilledRestoreLeavesNothingBehindAndARunningOneIsLeftAlone() {
        val repository = SongRepository(context)
        val songs = File(context.filesDir, "songs")
        val nonce = UUID.randomUUID().toString().take(8)
        val source = File(context.cacheDir, "backup-left-$nonce.wav")
        val zip = File(context.cacheDir, "backup-left-$nonce.zip")
        val killed = File(songs, "${LibraryBackup.STAGING}${UUID.randomUUID()}")
        val other = File(songs, "${LibraryBackup.STAGING}not-a-song")
        var owned: String? = null
        try {
            writePulseWave(source, UUID.randomUUID())
            val id = repository.importFile(source, "Backup left $nonce").id
            owned = id
            zip.outputStream().use { LibraryBackup(context).export(it) }
            check(killed.mkdirs()); File(killed, "audio.source").writeBytes(ByteArray(4096))
            check(other.mkdirs())
            repository.cleanupDeleted()
            assertFalse("What a killed restore staged is gone", killed.exists())
            assertTrue("A folder that is no staged song is not this cleanup's to remove", other.isDirectory)
            assertTrue("The library's songs stay", File(songs, id).isDirectory)

            // A restore in progress keeps its staged files: the cleanup runs before every entry of the backup here.
            File(songs, id).deleteRecursively()
            var cleanups = 0
            val restored = zip.inputStream().use { input -> LibraryBackup(context).import(input) { repository.cleanupDeleted(); cleanups++; false } }
            assertTrue("The cleanup ran while the song was staged", cleanups >= 2)
            assertTrue("The song came back whole", restored.songs >= 1 && runCatching { repository.get(id) }.isSuccess)
            assertFalse(File(songs, "${LibraryBackup.STAGING}$id").exists())
        } finally {
            killed.deleteRecursively(); other.deleteRecursively()
            owned?.let { id ->
                runCatching { repository.deleteSong(id) }
                File(context.filesDir, "songs/$id").deleteRecursively()
            }
            source.delete(); zip.delete()
        }
    }

    /** Unique quiet pulses from 0.6 s every half second. */
    private fun writePulseWave(file: File, nonce: UUID) {
        val rate = 22050
        val frames = rate * 6
        val bytes = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        val noise = Random(nonce.mostSignificantBits xor nonce.leastSignificantBits)
        repeat(frames) { index ->
            val t = index.toDouble() / rate
            val phase = (t - 0.6) % 0.5
            val pulse = if (t >= 0.6) sin(2 * PI * 90 * phase) * exp(-phase * 32) * 0.7 else 0.0
            bytes.putShort(((pulse + noise.nextDouble(-0.0005, 0.0005)) * 32767).toInt().toShort())
        }
        file.writeBytes(bytes.array())
    }
}
