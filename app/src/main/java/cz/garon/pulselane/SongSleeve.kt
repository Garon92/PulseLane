package cz.garon.pulselane

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.util.AtomicFile
import android.util.LruCache
import org.json.JSONObject
import java.io.File

internal data class SongSleeve(val title: String, val artist: String, val hue: Int, val cover: File?) {
    val illustration get() = Math.floorMod(hue, 4)
    val displayHue get() = if (cover != null) hue else when (illustration) {
        0 -> 242
        1 -> 328
        2 -> 215
        else -> 193
    }
}

internal class SleeveStore(context: Context) {
    private val dir = File(context.cacheDir, "sleeves-v1")
    // Decode the four illustrations once, away from the render loop. The one-pixel
    // inset keeps filtering at the edge from picking up the next illustration.
    private val illustrations by lazy {
        val atlas = requireNotNull(BitmapFactory.decodeResource(context.resources, R.drawable.pulse_artwork))
        val side = atlas.width / 2
        Array(4) { i -> Bitmap.createBitmap(atlas, i % 2 * side + 1, i / 2 * side + 1, side - 2, side - 2) }
            .also { atlas.recycle() }
    }
    val welcomeArtwork get() = illustrations[0]
    fun cached(item: SongSleeve?): Bitmap? = when {
        item == null -> null
        item.cover != null -> memory.get(item.cover.path)
        else -> illustrations[item.illustration]
    }
    fun warm(item: SongSleeve): Bitmap? = synchronized(cacheLock) {
        val file = item.cover ?: return@synchronized cached(item)
        if (!file.isFile) { memory.remove(file.path); return@synchronized null }
        memory.get(file.path) ?: BitmapFactory.decodeFile(file.path)?.also { memory.put(file.path, it) }
    }

    /** The source in each private song directory is immutable. Missing cache entries rebuild on launch. */
    fun read(song: LibrarySong, source: File): SongSleeve {
        val rawName = song.title.replace(Regex("\\.(mp3|wav|m4a|flac|ogg|aac)$", RegexOption.IGNORE_CASE), "")
        // Task 8.8: a title and artist named by the shared link stay as they are; otherwise "artist - title" and the tags.
        val named = song.artist != null || song.renamed
        val split = if (named) listOf(song.title) else rawName.split(" - ", limit = 2)
        var title = split.last()
        var artist = song.artist ?: if (split.size == 2) split.first() else ""
        var hue = Math.floorMod(song.originalFingerprint.hashCode(), 360)
        val meta = AtomicFile(File(dir, song.id + ".json"))
        val cover = File(dir, song.id + ".jpg")
        synchronized(cacheLock) {
            // A stale UI/background reader must not recreate cache files after deletion.
            if (!source.isFile) return SongSleeve(title.take(180), artist.take(180), hue, null)
            val downloaded = File(source.parentFile, SongCover.FILE_NAME)
                .takeIf { it.isFile && it.length() in 1..SongCover.MAX_STORED_BYTES.toLong() }
            val json = runCatching { meta.openRead().bufferedReader().use { JSONObject(it.readText()) } }.getOrNull()
            if (json != null && json.optBoolean("downloadedCover") == (downloaded != null) &&
                (!json.optBoolean("cover") || cover.isFile))
                return SongSleeve(json.getString("title"), json.getString("artist"), json.getInt("hue"), cover.takeIf { json.optBoolean("cover") })
            dir.mkdirs()
            var image: Bitmap? = downloaded?.let { BitmapFactory.decodeFile(it.path) }
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(source.path)
                if (!named) {
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }?.let { title = it }
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()?.takeIf { it.isNotEmpty() }?.let { artist = it }
                }
                // Task 8.8: tag artwork has the same bounds as a downloaded cover; an oversized one is skipped.
                if (image == null) reader.embeddedPicture?.let { image = SongCover.decode(it, SLEEVE_EDGE, SongCover.MAX_TAG_BYTES) }
            } catch (_: RuntimeException) { /* Untagged and unsupported containers use their filename. */ }
            finally { runCatching { reader.release() } }
            val bitmap = image
            var hasCover = false
            if (bitmap != null) {
                val hsv = FloatArray(3)
                var best = 0f
                for (y in 1..7) for (x in 1..7) {
                    Color.colorToHSV(bitmap.getPixel(x * bitmap.width / 8, y * bitmap.height / 8), hsv)
                    val weight = hsv[1] * (1f - kotlin.math.abs(hsv[2] - .64f))
                    if (weight > best) { best = weight; hue = hsv[0].toInt() }
                }
                hasCover = write(AtomicFile(cover)) { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it)) }
                bitmap.recycle()
            }
            val result = SongSleeve(title.take(180), artist.take(180), hue, cover.takeIf { hasCover })
            write(meta) { it.write(JSONObject().put("title", result.title).put("artist", result.artist)
                .put("hue", hue).put("cover", hasCover).put("downloadedCover", downloaded != null)
                .toString().toByteArray(Charsets.UTF_8)) }
            return result
        }
    }
    private fun write(file: AtomicFile, block: (java.io.OutputStream) -> Unit): Boolean = runCatching {
        val out = file.startWrite()
        try { block(out); file.finishWrite(out) }
        catch (e: Exception) { file.failWrite(out); throw e }
    }.isSuccess
    companion object {
        /** The longer side of a sleeve cover in pixels. */
        const val SLEEVE_EDGE = 768
        private val cacheLock = Any()
        // All instances share the same path-keyed cache, including repository invalidation.
        private val memory = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
        }

        fun remove(context: Context, id: String) = synchronized(cacheLock) {
            require(runCatching { java.util.UUID.fromString(id).toString() == id }.getOrDefault(false))
            val directory = File(context.cacheDir, "sleeves-v1")
            val cover = File(directory, "$id.jpg")
            memory.remove(cover.path) // Existing Views may still own the bitmap; never recycle it here.
            for (suffix in listOf(".jpg", ".json")) {
                val file = File(directory, id + suffix)
                AtomicFile(file).delete()
                check(!file.exists() && !File(file.path + ".new").exists() && !File(file.path + ".bak").exists())
            }
        }
    }
}
