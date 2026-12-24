package cz.garon.pulselane

import android.content.Context
import android.system.Os
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Export and import of the library: every song's folder (audio, maps, analysis, earlier bests)
 * and every record in one zip, so a new phone or a reinstall keeps them. Import adds what the library lacks and never
 * overwrites a song or a record it has, nor adds a song whose audio the library has under another id (the same file
 * imported on this phone); it writes only the names a backup can hold, so no entry reaches another place,
 * and no more than a file of this app can be: a larger entry means the file is not a backup, and nothing of it is kept.
 * [songFileBytes] is the most one file of a song may hold (the import's own limit for audio).
 */
internal class LibraryBackup(private val context: Context, private val songFileBytes: Long = AudioDecoder.MAX_FILE_BYTES) {
    data class Summary(val songs: Int, val records: Int, val skippedSongs: Int, val skippedRecords: Int)

    private val songs = File(context.filesDir, "songs")
    private val records = File(context.filesDir, "records")

    fun export(out: OutputStream, cancelled: () -> Boolean = { false }): Summary {
        var songCount = 0
        var recordCount = 0
        ZipOutputStream(out.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(JSONObject().put("format", FORMAT).put("createdAt", System.currentTimeMillis()).toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            // While copying, no song is published, converted or removed: the backup is one consistent library. The records
            // are copied inside the same lock, because a conversion that commits between the two copies moves a song's
            // records into its folder as its earlier bests, and a song copied before it would come back with neither
            // (review of 24. 11. 2026). A game that ends meanwhile only adds a record.
            SongRepository.published {
                for (dir in songs.listFiles().orEmpty().filter { it.isDirectory && isSongId(it.name) }.sortedBy { it.name }) {
                    val files = dir.listFiles().orEmpty().filter { it.isFile && kept(it.name) }
                    for (file in files.sortedBy { it.name }) {
                        if (cancelled()) throw CancellationException()
                        zip.putNextEntry(ZipEntry("songs/${dir.name}/${file.name}"))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                    songCount++
                }
                ScoreStore.locked {
                    for (file in records.listFiles().orEmpty().filter { it.isFile && ScoreStore.FILE_NAME.matches(it.name) }.sortedBy { it.name }) {
                        if (cancelled()) throw CancellationException()
                        zip.putNextEntry(ZipEntry("records/${file.name}"))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                        recordCount++
                    }
                }
            }
        }
        return Summary(songCount, recordCount, 0, 0)
    }

    fun import(input: InputStream, cancelled: () -> Boolean = { false }): Summary {
        check(songs.isDirectory || songs.mkdirs()) { context.getString(R.string.backup_unreadable) }
        val staged = linkedSetOf<String>()
        val skippedSongs = linkedSetOf<String>()
        val songBytes = hashMapOf<String, Long>()
        var recordCount = 0
        var skippedRecords = 0
        synchronized(restoreLock) { restoring++ }
        try {
            ZipInputStream(input.buffered()).use { zip ->
                val first = zip.nextEntry
                require(first != null && first.name == MANIFEST) { context.getString(R.string.backup_not_ours) }
                val manifest = runCatching {
                    JSONObject(java.io.ByteArrayOutputStream().also { copyLimited(zip, it, MANIFEST_BYTES) }.toString(Charsets.UTF_8.name()))
                }.getOrNull()
                require(manifest?.optString("format") == FORMAT) { context.getString(R.string.backup_not_ours) }
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (cancelled()) throw CancellationException()
                    if (entry.isDirectory) continue
                    val song = SONG_ENTRY.matchEntire(entry.name)
                    val record = RECORD_ENTRY.matchEntire(entry.name)
                    when {
                        song != null && isSongId(song.groupValues[1]) -> {
                            val id = song.groupValues[1]
                            // A song the library has stays as it is; its files in the backup are passed over.
                            if (id in skippedSongs || (id !in staged && File(songs, id).exists())) { skippedSongs += id; continue }
                            val dir = File(songs, "$STAGING$id")
                            if (staged.add(id)) { dir.deleteRecursively(); check(dir.mkdirs()) { context.getString(R.string.backup_unreadable) } }
                            if (kept(song.groupValues[2])) {
                                // One file at most as large as an imported audio file, a whole song little more than that.
                                val room = songFileBytes + SONG_EXTRA_BYTES - (songBytes[id] ?: 0L)
                                val copied = File(dir, song.groupValues[2]).outputStream().use { copyLimited(zip, it, minOf(songFileBytes, room)) }
                                songBytes[id] = (songBytes[id] ?: 0L) + copied
                            }
                        }
                        record != null -> {
                            val target = File(records, record.groupValues[1])
                            val written = ScoreStore.locked {
                                if (target.exists()) false else {
                                    check(records.isDirectory || records.mkdirs()) { context.getString(R.string.backup_unreadable) }
                                    val file = AtomicFile(target)
                                    val output = file.startWrite()
                                    try { copyLimited(zip, output, RECORD_BYTES); file.finishWrite(output) } catch (error: Throwable) { file.failWrite(output); throw error }
                                    true
                                }
                            }
                            if (written) recordCount++ else skippedRecords++
                        }
                        // Anything else (a newer format's extra) is not written anywhere.
                    }
                }
            }
            // Each restored song appears whole or not at all, and only when the library can read it.
            var songCount = 0
            val repository = SongRepository(context)
            for (id in staged) {
                val dir = File(songs, "$STAGING$id")
                val target = File(songs, id)
                remeasureHere(dir)
                val published = SongRepository.published {
                    val audio = SongRepository.fingerprintIn(dir)
                    if (target.exists() || (audio != null && repository.hasOriginal(audio))) false
                    else { Os.rename(dir.path, target.path); true }
                }
                if (!published) { dir.deleteRecursively(); skippedSongs += id; continue }
                if (runCatching { repository.get(id) }.isSuccess) songCount++
                else SongRepository.published { target.deleteRecursively() }
            }
            if (songCount > 0 || recordCount > 0) SongRepository.changed()
            return Summary(songCount, recordCount, skippedSongs.size, skippedRecords)
        } finally {
            staged.forEach { File(songs, "$STAGING$it").takeIf { dir -> dir.exists() }?.deleteRecursively() }
            synchronized(restoreLock) { restoring-- }
        }
    }

    /**
     * The playback index of a restored song measured the old phone's decoder; this phone measures its own once the library
     * loads it (review of 30. 11. 2026: a decoder counting other frames failed every attempt of a restored song). Only for
     * the current document, whose bytes no map history checks; an older one is converted, and measured, anyway.
     */
    private fun remeasureHere(dir: File) = runCatching {
        val document = File(dir, "song.json")
        val json = JSONObject(document.readText())
        if (json.optInt("schemaVersion") == 3 && json.remove("playback") != null) {
            val temp = File(dir, "song.json.tmp")
            temp.writeText(json.toString())
            Os.rename(temp.path, document.path)
        }
    }

    /** Copies the rest of the current entry, at most [limit] bytes; a longer entry is not a file this app wrote. */
    private fun copyLimited(from: InputStream, to: OutputStream, limit: Long): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = from.read(buffer)
            if (read < 0) return total
            total += read
            require(total <= limit) { context.getString(R.string.backup_not_ours) }
            to.write(buffer, 0, read)
        }
    }

    /** A song's own file; half-written ones and AtomicFile's .bak/.new stay out (a stray .bak would be restored over the file). */
    private fun kept(name: String) = FILE.matches(name) && listOf(".tmp", ".bak", ".new").none(name::endsWith)

    companion object {
        const val MANIFEST = "pulselane-backup.json"
        const val FORMAT = "pulselane-backup-v1"
        /** The manifest is one short line; a record is a few hundred bytes. */
        internal const val MANIFEST_BYTES = 64L * 1024
        internal const val RECORD_BYTES = 256L * 1024
        /** What a song's folder may hold besides its audio: maps, analysis, cover, earlier bests, timing. */
        internal const val SONG_EXTRA_BYTES = 32L * 1024 * 1024
        /** A song folder's file name: letters, digits, dots, dashes and underscores, never a path. */
        private val FILE = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
        private val SONG_ENTRY = Regex("songs/([0-9a-f-]{36})/([A-Za-z0-9][A-Za-z0-9._-]{0,95})")
        private val RECORD_ENTRY = Regex("records/([a-f0-9]{64}(?:\\.json|\\.progress\\.json))")
        /** A restore stages each song next to the library under this prefix until it is whole. */
        internal const val STAGING = ".restore-"
        private val restoreLock = Any()
        private var restoring = 0

        private fun isSongId(name: String) = runCatching { UUID.fromString(name).toString() == name }.getOrDefault(false)

        /**
         * Removes what a restore left staged in [songs] when its process was killed: nothing else deleted these folders,
         * each as large as a song (review of 24. 11. 2026). Leaves them alone while a restore of this process runs.
         */
        internal fun purgeLeftovers(songs: File) = synchronized(restoreLock) {
            if (restoring == 0) songs.listFiles().orEmpty()
                .filter { it.isDirectory && it.name.startsWith(STAGING) && isSongId(it.name.removePrefix(STAGING)) }
                .forEach { it.deleteRecursively() }
        }
    }
}
