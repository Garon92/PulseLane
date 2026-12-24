package cz.garon.pulselane

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CancellationException
import kotlin.math.max

/** Optional artwork never becomes a prerequisite for playable audio. */
internal object SongCover {
    const val FILE_NAME = "cover.jpg"
    const val MAX_INPUT_BYTES = 2 * 1024 * 1024
    const val MAX_STORED_BYTES = 512 * 1024
    const val MAX_EDGE = 960
    /** Task 8.8: artwork from the song's own tags; it is already in memory, so this only bounds the decode. */
    const val MAX_TAG_BYTES = 16 * 1024 * 1024
    const val MAX_SOURCE_EDGE = 4096
    const val MAX_SOURCE_PIXELS = 16_000_000L

    fun normalize(bytes: ByteArray, cancelled: () -> Boolean = { false }): ByteArray? {
        checkCancelled(cancelled)
        val bitmap = decode(bytes, MAX_EDGE, MAX_INPUT_BYTES, cancelled) ?: return null
        try {
            checkCancelled(cancelled)
            val output = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 86, output)) return null
            checkCancelled(cancelled)
            return output.toByteArray().takeIf { it.size in 1..MAX_STORED_BYTES }
        } finally { bitmap.recycle() }
    }

    /**
     * Downloaded and tag artwork share one bound: oversized, huge or broken images give no cover instead of a
     * long decode. The result has at most [edge] pixels on its longer side.
     */
    fun decode(bytes: ByteArray, edge: Int, maxBytes: Int, cancelled: () -> Boolean = { false }): Bitmap? {
        if (bytes.size !in 1..maxBytes) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..MAX_SOURCE_EDGE || bounds.outHeight !in 1..MAX_SOURCE_EDGE ||
            bounds.outWidth.toLong() * bounds.outHeight > MAX_SOURCE_PIXELS) return null
        var scale = 1
        while ((max(bounds.outWidth, bounds.outHeight) + scale - 1) / scale > edge) scale *= 2
        checkCancelled(cancelled)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = scale })
    }

    /** A private staging directory owns both names. A failed optional write leaves no half cover. */
    fun copyNormalized(source: File?, directory: File, cancelled: () -> Boolean): File? {
        if (source == null) return null
        val target = File(directory, FILE_NAME)
        val pending = File(directory, "$FILE_NAME.pending")
        try {
            checkCancelled(cancelled)
            if (!source.isFile || source.length() !in 1..MAX_INPUT_BYTES.toLong()) return null
            val bytes = source.inputStream().use { it.readBytesBounded(MAX_INPUT_BYTES) }
            val normalized = normalize(bytes, cancelled) ?: return null
            FileOutputStream(pending).use { output -> output.write(normalized); output.fd.sync() }
            checkCancelled(cancelled)
            check(pending.renameTo(target))
            return target
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { return null }
        finally { pending.delete() }
    }

    internal fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val block = ByteArray(8192)
        while (true) {
            val count = read(block)
            if (count < 0) return output.toByteArray()
            require(output.size() + count <= limit)
            output.write(block, 0, count)
        }
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
    }
}
