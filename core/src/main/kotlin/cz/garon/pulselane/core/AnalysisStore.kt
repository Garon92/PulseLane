package cz.garon.pulselane.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The analysis saved next to a song (task 2.1): gzip-compressed [AnalysisJson], so a generator-only
 * change can regenerate charts in milliseconds without decoding the audio again. A stored analysis is reused only
 * when it decodes completely, belongs to the same canonical PCM and has the current analysis version.
 */
object AnalysisStore {
    const val FILE_NAME = "analysis.json.gz"

    /** Far above any real analysis (about 0.25 MB for ten minutes); guards against a corrupt or hostile file. */
    const val MAX_TEXT_BYTES = 16 * 1024 * 1024

    fun encode(analysis: AudioAnalysis): ByteArray {
        val text = AnalysisJson.write(analysis).toByteArray(Charsets.UTF_8)
        require(text.size <= MAX_TEXT_BYTES) { "Analysis is larger than $MAX_TEXT_BYTES bytes" }
        return ByteArrayOutputStream(text.size / 3 + 64).also { bytes -> GZIPOutputStream(bytes).use { it.write(text) } }.toByteArray()
    }

    /** Strict decode; throws IllegalArgumentException for a damaged, oversized or foreign file. */
    fun decode(bytes: ByteArray): AudioAnalysis {
        val text = try {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    require(out.size() <= MAX_TEXT_BYTES) { "Stored analysis is larger than $MAX_TEXT_BYTES bytes" }
                }
                out.toByteArray()
            }
        } catch (error: java.io.IOException) {
            throw IllegalArgumentException("Stored analysis is not valid gzip: ${error.message}", error)
        }
        return AnalysisJson.read(String(text, Charsets.UTF_8))
    }

    /** The stored analysis when it can replace decoding and analysing [fingerprint] now; null otherwise. */
    fun reusable(bytes: ByteArray?, fingerprint: String): AudioAnalysis? {
        if (bytes == null) return null
        val analysis = runCatching { decode(bytes) }.getOrNull() ?: return null
        return analysis.takeIf { it.analysisVersion == AudioAnalyzer.ANALYSIS_VERSION && it.fingerprint == fingerprint }
    }
}
