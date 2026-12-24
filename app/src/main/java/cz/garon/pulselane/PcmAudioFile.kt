package cz.garon.pulselane

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException

/** Scratch only: decoded PCM, no AudioTrack, playback clock or library mutation. */
internal class PcmAudioFile internal constructor(
    val directory: File,
    val sampleRate: Int,
    val channelCount: Int,
    val frameCount: Long,
    val pcmSha256: String,
    val metadataJson: String,
) : Closeable {
    val bytesPerFrame: Int = channelCount * 2
    val pcmBytes: Long = frameCount * bytesPerFrame
    val durationSeconds: Double get() = frameCount.toDouble() / sampleRate
    private val lock = Any()
    private var readers = 0
    private var closed = false

    fun byteOffset(frame: Long): Long {
        require(frame in 0..frameCount)
        return frame * bytesPerFrame
    }

    fun openReader(): Reader = synchronized(lock) {
        check(!closed)
        val pcm = File(directory, "audio.pcm")
        PcmAudioDecoder.checkRegular(pcm)
        val stream = RandomAccessFile(pcm, "r")
        try {
            check(stream.length() == pcmBytes) { "PCM file length changed" }
            readers++
            Reader(stream)
        } catch (failure: Throwable) { stream.close(); throw failure }
    }

    /** One worker owns each reader. EOF is zero frames; a partial/truncated frame is an error. */
    inner class Reader internal constructor(private val stream: RandomAccessFile) : Closeable {
        private var frame = 0L
        private var readerClosed = false
        fun seekToFrame(value: Long) {
            check(!readerClosed)
            stream.seek(byteOffset(value)); frame = value
        }
        fun readFrames(target: ByteArray, maximumFrames: Int, offset: Int = 0): Int {
            check(!readerClosed)
            require(offset in 0..target.size && maximumFrames >= 0 &&
                maximumFrames <= (target.size - offset) / bytesPerFrame)
            val count = minOf(maximumFrames.toLong(), frameCount - frame).toInt()
            if (count == 0) return 0
            stream.readFully(target, offset, count * bytesPerFrame)
            frame += count
            return count
        }
        override fun close() {
            if (!readerClosed) {
                readerClosed = true
                try { stream.close() } finally { synchronized(lock) { readers--; check(readers >= 0) } }
            }
        }
    }

    /** Caller must stop/join its consumers first. Never unlink a file used by an owned reader. */
    override fun close() = synchronized(lock) {
        if (!closed) {
            check(readers == 0) { "Close PCM readers before removing their file" }
            PcmAudioDecoder.removeOwnedDirectory(directory)
            closed = true
        }
    }
}

internal object PcmAudioDecoder {
    const val VERSION = "pcm-file-append-v1"
    private const val COPY_BYTES = 64 * 1024
    private const val MAX_OUTPUT_BUFFERS = 100_000
    private const val MAX_PTS_BYTES = 8L * 1024 * 1024
    private const val MAX_PCM_BYTES = 600L * 48_000 * 2 * 2
    private val ownedNames = setOf("audio.pcm", "buffers.tsv", "metadata.json")

    /**
     * Same first-track/append-order semantics as AudioDecoder, but preserve native PCM16 frames.
     * No PTS-based padding, seeking, gap filling, resampling, gain change or extra gapless trim.
     * Accept only 8..48kHz mono/stereo, with unchanged rate/channels/encoding throughout.
     * cacheParent must already exist. Success transfers cleanup ownership to the returned handle.
     */
    fun prepare(source: File, cacheParent: File, cancelled: () -> Boolean = { false }): PcmAudioFile {
        fun checkCancelled() {
            if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
        }
        checkCancelled()
        require(source.isFile && source.length() in 1..AudioDecoder.MAX_FILE_BYTES)
        val parent = cacheParent.canonicalFile
        check(OsConstants.S_ISDIR(Os.lstat(parent.path).st_mode))
        val directory = File(parent, "pcm-${UUID.randomUUID()}")
        check(directory.mkdir() && directory.canonicalFile == directory)
        var codec: MediaCodec? = null
        var ownedExtractor: MediaExtractor? = null
        var terminalFailure: Throwable? = null
        try {
            val extractor = MediaExtractor().also { ownedExtractor = it }
            val sourceSha = sha256(source, ::checkCancelled)
            extractor.setDataSource(source.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("Source has no audio track")
            extractor.selectTrack(track)
            val inputFormat = extractor.getTrackFormat(track)
            requireFormat(inputFormat)
            if (inputFormat.containsKey(MediaFormat.KEY_DURATION))
                require(inputFormat.getLong(MediaFormat.KEY_DURATION) <= AudioDecoder.MAX_SECONDS * 1_000_000L)
            val decoder = MediaCodec.createDecoderByType(requireNotNull(inputFormat.getString(MediaFormat.KEY_MIME)))
            codec = decoder
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()
            var format = inputFormat
            var activeRate = 0; var channels = 0
            var frames = 0L; var bufferCount = 0; var ptsBytes = 0L
            var firstPts: Long? = null; var lastPts: Long? = null
            var backwardsPts = 0; var repeatedPts = 0
            val formats = JSONArray()
            val copy = ByteArray(COPY_BYTES)
            val pcmDigest = MessageDigest.getInstance("SHA-256")
            val info = MediaCodec.BufferInfo()
            var inputDone = false; var outputDone = false
            var lastProgress = SystemClock.elapsedRealtime()
            val pcmFile = File(directory, "audio.pcm")
            val ptsFile = File(directory, "buffers.tsv")
            check(pcmFile.createNewFile() && ptsFile.createNewFile())
            FileOutputStream(pcmFile).use { output -> FileOutputStream(ptsFile).use { pts ->
                val header = "first_frame\tframe_count\tpresentation_time_us\tflags\n".toByteArray()
                pts.write(header); ptsBytes = header.size.toLong()
                while (!outputDone) {
                    checkCancelled()
                    check(SystemClock.elapsedRealtime() - lastProgress < 20_000) { "PCM decoder stopped progressing" }
                    if (!inputDone) {
                        val index = decoder.dequeueInputBuffer(10_000)
                        if (index >= 0) {
                            val input = requireNotNull(decoder.getInputBuffer(index)).apply { clear() }
                            val count = extractor.readSampleData(input, 0)
                            if (count < 0) {
                                decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(index, 0, count, extractor.sampleTime.coerceAtLeast(0), 0)
                                extractor.advance()
                            }
                            lastProgress = SystemClock.elapsedRealtime()
                        }
                    }
                    val index = decoder.dequeueOutputBuffer(info, 10_000)
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            format = decoder.outputFormat
                            requireFormat(format)
                            check(formats.length() < 16) { "Too many output format changes" }
                            formats.put(formatEvidence(format))
                        }
                        index >= 0 -> {
                            try {
                                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                    val count = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                    requireFormat(format)
                                    require(activeRate == 0 || (activeRate == rate && channels == count)) { "PCM format changed" }
                                    activeRate = rate; channels = count
                                    val frameBytes = channels * 2
                                    require(info.size % frameBytes == 0) { "Partial decoded PCM frame" }
                                    val added = info.size / frameBytes
                                    require(frames + added <= AudioDecoder.MAX_SECONDS.toLong() * rate &&
                                        (frames + added) * frameBytes <= MAX_PCM_BYTES) { "PCM exceeds ten-minute disk budget" }
                                    check(++bufferCount <= MAX_OUTPUT_BUFFERS) { "Output buffer budget exceeded" }
                                    val row = "$frames\t$added\t${info.presentationTimeUs}\t${info.flags}\n".toByteArray()
                                    require(ptsBytes + row.size <= MAX_PTS_BYTES)
                                    pts.write(row); ptsBytes += row.size
                                    if (firstPts == null) firstPts = info.presentationTimeUs
                                    lastPts?.let { if (info.presentationTimeUs < it) backwardsPts++ else if (info.presentationTimeUs == it) repeatedPts++ }
                                    lastPts = info.presentationTimeUs
                                    val buffer = requireNotNull(decoder.getOutputBuffer(index)).duplicate()
                                    buffer.position(info.offset); buffer.limit(info.offset + info.size)
                                    while (buffer.hasRemaining()) {
                                        checkCancelled()
                                        val bytes = minOf(copy.size, buffer.remaining())
                                        buffer.get(copy, 0, bytes); output.write(copy, 0, bytes); pcmDigest.update(copy, 0, bytes)
                                    }
                                    frames += added
                                }
                                outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                lastProgress = SystemClock.elapsedRealtime()
                            } finally { decoder.releaseOutputBuffer(index, false) }
                        }
                    }
                }
            } }
            checkCancelled()
            require(frames > 0 && activeRate > 0 && pcmFile.length() == frames * channels * 2)
            check(ptsFile.length() == ptsBytes)
            check(sourceSha == sha256(source, ::checkCancelled)) { "Source changed during decode" }
            val pcmSha = hex(pcmDigest.digest())
            check(pcmSha == sha256(pcmFile, ::checkCancelled)) { "PCM file differs from written bytes" }
            val metadata = JSONObject().put("schema_version", 1).put("version", VERSION).put("complete", true)
                .put("source_sha256", sourceSha).put("pcm_sha256", pcmSha)
                .put("sample_rate", activeRate).put("channels", channels).put("encoding", "pcm_s16le")
                .put("frame_count", frames).put("pcm_bytes", pcmFile.length()).put("duration_seconds", frames.toDouble() / activeRate)
                .put("frame_zero", "first nonempty non-config decoder output frame in append order; no additional trim")
                .put("input_format", formatEvidence(inputFormat)).put("output_formats", formats)
                .put("output_buffer_count", bufferCount).put("first_output_pts_us", firstPts).put("last_output_pts_us", lastPts)
                .put("backwards_pts_count", backwardsPts).put("repeated_pts_count", repeatedPts)
                .put("pts_file", "buffers.tsv").put("pts_bytes", ptsBytes).put("pts_sha256", sha256(ptsFile, ::checkCancelled))
                .put("additional_gapless_trim", false).put("resampled", false).put("playback_performed", false)
                .toString(2)
            val metadataFile = File(directory, "metadata.json")
            check(metadataFile.createNewFile())
            metadataFile.writeText(metadata)
            checkCancelled()
            return PcmAudioFile(directory, activeRate, channels, frames, pcmSha, metadata)
        } catch (failure: Throwable) {
            terminalFailure = failure
            runCatching { removeOwnedDirectory(directory) }.onFailure(failure::addSuppressed)
            throw failure
        } finally {
            var releaseFailure: Throwable? = null
            fun release(action: () -> Unit) {
                try { action() } catch (failure: Throwable) {
                    if (releaseFailure == null) releaseFailure = failure else releaseFailure!!.addSuppressed(failure)
                }
            }
            codec?.let { runCatching { it.stop() }; release { it.release() } }
            ownedExtractor?.let { release { it.release() } }
            releaseFailure?.let { failure ->
                if (terminalFailure != null) terminalFailure!!.addSuppressed(failure)
                else {
                    // A failed native release must not lose the unreturned cache handle.
                    runCatching { removeOwnedDirectory(directory) }.onFailure(failure::addSuppressed)
                    throw failure
                }
            }
        }
    }

    private fun requireFormat(format: MediaFormat) {
        require(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) in 8000..48000 &&
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) in 1..2) { "Prototype supports native mono/stereo 8..48kHz only" }
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
        require(encoding == AudioFormat.ENCODING_PCM_16BIT && ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) { "Prototype accepts PCM16 little-endian only" }
    }

    private fun formatEvidence(format: MediaFormat): JSONObject = JSONObject().apply {
        put("mime", format.getString(MediaFormat.KEY_MIME) ?: JSONObject.NULL)
        for (key in listOf("sample-rate", "channel-count", "pcm-encoding", "encoder-delay", "encoder-padding"))
            put(key, if (format.containsKey(key)) format.getInteger(key) else JSONObject.NULL)
        put("durationUs", if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else JSONObject.NULL)
    }

    internal fun checkRegular(file: File) {
        check(file.canonicalFile == file && OsConstants.S_ISREG(Os.lstat(file.path).st_mode)) { "Unexpected PCM cache path" }
    }
    internal fun removeOwnedDirectory(directory: File) {
        check(directory.name.matches(Regex("pcm-[0-9a-f-]{36}")) && directory.canonicalFile == directory &&
            OsConstants.S_ISDIR(Os.lstat(directory.path).st_mode)) { "Refusing unowned cache cleanup" }
        val children = requireNotNull(directory.listFiles())
        check(children.all { it.name in ownedNames }) { "Unexpected cache child; retaining evidence" }
        children.forEach { checkRegular(it) }
        children.forEach { check(it.delete()) }
        check(directory.delete())
    }
    private fun sha256(file: File, checkCancelled: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(COPY_BYTES)
            while (true) { checkCancelled(); val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
        }
        return hex(digest.digest())
    }
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
