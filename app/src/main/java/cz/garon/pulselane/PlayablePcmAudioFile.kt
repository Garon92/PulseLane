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

/** Prepared playback data only; source audio, analysis, chart and score identities remain untouched. */
internal class PlayablePcmAudioFile internal constructor(val directory: File, val sampleRate: Int,
    val channelCount: Int, val encoding: RawPcmEncoding, val frameCount: Long, val layout: OutputLayout,
    val preparationMode: PcmPreparationMode, val pcmSha256: String, val metadataJson: String) : Closeable {
    val bytesPerFrame: Int = channelCount * encoding.bytesPerSample
    val pcmBytes: Long = frameCount * bytesPerFrame
    val durationSeconds: Double get() = frameCount.toDouble() / sampleRate
    private val lock = Any()
    private var readers = 0
    private var closed = false
    fun byteOffset(frame: Long): Long { require(frame in 0..frameCount); return frame * bytesPerFrame }
    fun openReader(): PreparedPcmFrameReader = synchronized(lock) {
        check(!closed)
        val file = File(directory, "audio.pcm"); PlayablePcmDecoder.checkRegular(file)
        val stream = RandomAccessFile(file, "r")
        try {
            val reader = PreparedPcmFrameReader(stream, frameCount, bytesPerFrame) {
                synchronized(lock) { readers--; check(readers >= 0) }
            }
            readers++; reader
        } catch (failure: Throwable) {
            runCatching { stream.close() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }
    override fun close() = synchronized(lock) {
        if (!closed) {
            check(readers == 0) { "Close prepared PCM readers before removing their file" }
            PlayablePcmDecoder.removeOwnedDirectory(directory); closed = true
        }
    }
}

/** No audio output. At most one explicit metadata fallback, not a retry of failed decoding. */
internal object PlayablePcmDecoder {
    const val VERSION = "playable-pcm-compatibility-v1"
    private const val COPY_BYTES = 64 * 1024
    private const val MAX_PCM_BYTES = 600L * 192_000 * 8 * 4
    private const val FREE_RESERVE_BYTES = 64L * 1024 * 1024
    private const val MAX_PTS_BYTES = 64L * 1024 * 1024
    private const val MAX_OUTPUT_BUFFERS = 1_000_000
    private val ownedNames = setOf("audio.pcm", "buffers.tsv", "metadata.json")

    fun prepare(source: File, cacheParent: File, cancelled: () -> Boolean = { false }): PlayablePcmAudioFile {
        fun checkCancelled() { if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException() }
        checkCancelled()
        require(source.isFile && source.length() in 1..AudioDecoder.MAX_FILE_BYTES)
        val sourceSha = sha256(source, ::checkCancelled)
        return prepareWithMonoFallback(::checkCancelled,
            { decodePass(source, cacheParent, sourceSha, PcmPreparationMode.DIRECT_KNOWN, null, ::checkCancelled) },
            { reason -> decodePass(source, cacheParent, sourceSha, PcmPreparationMode.COMPATIBILITY_MONO_V1, reason, ::checkCancelled) })
    }

    private fun decodePass(source: File, cacheParent: File, sourceSha: String, mode: PcmPreparationMode,
        compatibilityReason: String?, checkCancelled: () -> Unit): PlayablePcmAudioFile {
        checkCancelled()
        check(sha256(source, checkCancelled) == sourceSha) { "Source changed between preparation passes" }
        check(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN)
        val parent = cacheParent.canonicalFile
        check(OsConstants.S_ISDIR(Os.lstat(parent.path).st_mode))
        val directory = File(parent, "pcm-${UUID.randomUUID()}")
        check(directory.mkdir())
        var codec: MediaCodec? = null; var started = false
        var extractor: MediaExtractor? = null
        var terminalFailure: Throwable? = null
        try {
            check(directory.canonicalFile == directory)
            val input = MediaExtractor().also { extractor = it }
            input.setDataSource(source.path)
            val track = (0 until input.trackCount).firstOrNull {
                input.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("Source has no audio track")
            input.selectTrack(track)
            val inputFormat = input.getTrackFormat(track)
            // Match existing import: encoded input rate/channels need not equal decoded output.
            if (inputFormat.containsKey(MediaFormat.KEY_DURATION))
                require(inputFormat.getLong(MediaFormat.KEY_DURATION) <= AudioDecoder.MAX_SECONDS * 1_000_000L)
            val decoder = MediaCodec.createDecoderByType(requireNotNull(inputFormat.getString(MediaFormat.KEY_MIME))).also { codec = it }
            decoder.configure(inputFormat, null, null, 0); decoder.start(); started = true
            val policy = PcmCompatibilityPolicy(mode)
            var frames = 0L; var outputBytes = 0L; var buffers = 0; var ptsBytes = 0L
            var firstPts: Long? = null; var lastPts: Long? = null
            var backwardsPts = 0; var repeatedPts = 0; var nextSpaceCheck = 0L
            var previousFormat: DecodedPcmFormat? = null; var formatEvents = 0L
            val formats = JSONArray(); val formatDigest = MessageDigest.getInstance("SHA-256")
            val digest = MessageDigest.getInstance("SHA-256")
            val copy = ByteArray(COPY_BYTES)
            val pcmFile = File(directory, "audio.pcm"); val ptsFile = File(directory, "buffers.tsv")
            check(pcmFile.createNewFile() && ptsFile.createNewFile())
            val info = MediaCodec.BufferInfo()
            var inputDone = false; var outputDone = false
            var lastProgress = SystemClock.elapsedRealtime()
            FileOutputStream(pcmFile).use { output -> FileOutputStream(ptsFile).use { pts ->
                val header = "first_frame\tframe_count\tpresentation_time_us\tflags\n".toByteArray()
                pts.write(header); ptsBytes = header.size.toLong()
                while (!outputDone) {
                    checkCancelled()
                    check(SystemClock.elapsedRealtime() - lastProgress < 20_000) { "PCM decoder stopped progressing" }
                    if (!inputDone) {
                        val i = decoder.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val buffer = requireNotNull(decoder.getInputBuffer(i)).apply { clear() }
                            val count = input.readSampleData(buffer, 0)
                            if (count < 0) {
                                decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                            } else {
                                decoder.queueInputBuffer(i, 0, count, input.sampleTime.coerceAtLeast(0), 0); input.advance()
                            }
                            lastProgress = SystemClock.elapsedRealtime()
                        }
                    }
                    val i = decoder.dequeueOutputBuffer(info, 10_000)
                    if (i >= 0) try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            // Public per-buffer API: no encoded-input or latest-global format substitution.
                            val outputFormat = requireNotNull(decoder.getOutputFormat(i)) { "Missing per-buffer decoded format" }
                            val format = decodedFormat(outputFormat)
                            format.validate()
                            require(info.size % format.bytesPerFrame == 0) { "Partial decoded PCM frame" }
                            val buffer = requireNotNull(decoder.getOutputBuffer(i)).duplicate().order(ByteOrder.LITTLE_ENDIAN)
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            if (format.encoding == RawPcmEncoding.F32_LE) {
                                val finite = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                                var count = 0
                                while (finite.hasRemaining()) {
                                    if (count++ % 4096 == 0) checkCancelled()
                                    require(finite.float.isFinite()) { "Audio obsahuje neplatné vzorky." }
                                }
                            }
                            val layout = policy.accept(format) // Only this call can request compatibility retry.
                            val added = info.size / format.bytesPerFrame
                            val fileFrameBytes = if (mode == PcmPreparationMode.COMPATIBILITY_MONO_V1) 4 else format.bytesPerFrame
                            require(frames + added <= AudioDecoder.MAX_SECONDS.toLong() * format.sampleRate &&
                                outputBytes + added.toLong() * fileFrameBytes <= MAX_PCM_BYTES) { "PCM exceeds ten-minute disk budget" }
                            if (outputBytes >= nextSpaceCheck) {
                                require(directory.usableSpace >= FREE_RESERVE_BYTES + added.toLong() * fileFrameBytes) { "Pro přípravu zvuku není dost volného místa." }
                                nextSpaceCheck = outputBytes + 4L * 1024 * 1024
                            }
                            check(++buffers <= MAX_OUTPUT_BUFFERS) { "Output buffer budget exceeded" }
                            if (format != previousFormat) {
                                formatEvents++
                                val row = formatJson(format).put("first_frame", frames).put("output_buffer_index", buffers)
                                formatDigest.update((row.toString() + "\n").toByteArray())
                                if (formats.length() < 128) formats.put(row)
                                previousFormat = format
                            }
                            val row = "$frames\t$added\t${info.presentationTimeUs}\t${info.flags}\n".toByteArray()
                            require(ptsBytes + row.size <= MAX_PTS_BYTES)
                            pts.write(row); ptsBytes += row.size
                            if (firstPts == null) firstPts = info.presentationTimeUs
                            lastPts?.let { if (info.presentationTimeUs < it) backwardsPts++ else if (info.presentationTimeUs == it) repeatedPts++ }
                            lastPts = info.presentationTimeUs
                            while (buffer.hasRemaining()) {
                                checkCancelled()
                                val bytes = if (mode == PcmPreparationMode.COMPATIBILITY_MONO_V1) {
                                    val amount = minOf(copy.size / 4, buffer.remaining() / format.bytesPerFrame)
                                    CompatibilityMonoConverter.convert(buffer, format, amount, copy)
                                } else {
                                    val amount = minOf(copy.size, buffer.remaining())
                                    buffer.get(copy, 0, amount); amount
                                }
                                output.write(copy, 0, bytes); digest.update(copy, 0, bytes); outputBytes += bytes
                            }
                            frames += added
                            check(outputBytes == frames * layout.sourceBytesPerFrame) { "Prepared fixed-width frame accounting mismatch" }
                        }
                        outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        lastProgress = SystemClock.elapsedRealtime()
                    } finally { decoder.releaseOutputBuffer(i, false) }
                }
            } }
            checkCancelled()
            val layout = requireNotNull(policy.layout) { "Source has no decoded frames" }
            require(frames > 0 && pcmFile.length() == frames * layout.sourceBytesPerFrame && pcmFile.length() == outputBytes)
            check(ptsFile.length() == ptsBytes)
            check(sha256(source, checkCancelled) == sourceSha) { "Source changed during decode" }
            val pcmSha = hex(digest.digest()); check(pcmSha == sha256(pcmFile, checkCancelled))
            val metadata = JSONObject().put("schema_version", 1).put("version", VERSION).put("complete", true)
                .put("mode", mode.name).put("compatibility_reason", compatibilityReason ?: JSONObject.NULL)
                .put("source_sha256", sourceSha).put("pcm_sha256", pcmSha).put("sample_rate", layout.sampleRate)
                .put("channels", layout.channelCount).put("encoding", layout.sourceEncoding.name)
                .put("source_bytes_per_frame", layout.sourceBytesPerFrame).put("sink_bytes_per_frame", layout.outputBytesPerFrame)
                .put("sink_encoding", layout.outputEncoding).put("sink_java_position_mask", layout.javaPositionMask)
                .put("frame_count", frames).put("pcm_bytes", outputBytes).put("duration_seconds", frames.toDouble() / layout.sampleRate)
                .put("frame_zero", "first nonempty nonconfig per-buffer decoder output frame; append order; no extra trim")
                .put("format_evidence", "MediaCodec.getOutputFormat(bufferIndex); encoded input is not validated as PCM")
                .put("format_events", formats).put("format_event_count", formatEvents).put("format_event_sha256", hex(formatDigest.digest()))
                .put("format_events_omitted", (formatEvents - formats.length()).coerceAtLeast(0))
                .put("output_buffer_count", buffers).put("first_output_pts_us", firstPts).put("last_output_pts_us", lastPts)
                .put("backwards_pts_count", backwardsPts).put("repeated_pts_count", repeatedPts)
                .put("pts_sha256", sha256(ptsFile, checkCancelled)).put("additional_gapless_trim", false)
                .put("resampled", false).put("playback_performed", false)
                .put("mix_note", if (mode == PcmPreparationMode.COMPATIBILITY_MONO_V1)
                    "Equal mean of individually clamped samples; mono loses spatial image and can cancel antiphase; not canonical reanalysis bit equality" else JSONObject.NULL)
                .toString(2)
            val metadataFile = File(directory, "metadata.json"); check(metadataFile.createNewFile()); metadataFile.writeText(metadata)
            checkCancelled()
            return PlayablePcmAudioFile(directory, layout.sampleRate, layout.channelCount, layout.sourceEncoding,
                frames, layout, mode, pcmSha, metadata)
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
            codec?.let { if (started) release { it.stop() }; release { it.release() } }
            extractor?.let { release { it.release() } }
            releaseFailure?.let { failure ->
                if (terminalFailure != null) terminalFailure!!.addSuppressed(failure)
                else {
                    runCatching { removeOwnedDirectory(directory) }.onFailure(failure::addSuppressed)
                    throw failure
                }
            }
        }
    }

    internal fun decodedFormat(format: MediaFormat): DecodedPcmFormat {
        val rawMask = if (format.containsKey(MediaFormat.KEY_CHANNEL_MASK)) format.getInteger(MediaFormat.KEY_CHANNEL_MASK) else null
        // Public MediaFormat contract is Java. Numeric values alone never become native or index masks.
        // Known contradictory WAVE/native63 fails the verified direct table and deliberately mixes mono.
        val mask = rawMask?.takeIf { it != 0 }?.let { SourceChannelMask(ChannelMaskDomain.JAVA_POSITION, it) }
        return DecodedPcmFormat(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
            RawPcmEncoding.fromAndroidEncoding(if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT),
            mask, if (rawMask == null) "decoded_mask_absent" else if (rawMask == 0) "decoded_mask_unspecified_zero" else "MediaCodec_per_buffer_Java_contract")
    }
    private fun formatJson(format: DecodedPcmFormat) = JSONObject().put("sample_rate", format.sampleRate)
        .put("channels", format.channels).put("encoding", format.encoding.name)
        .put("mask", format.mask?.value ?: JSONObject.NULL).put("mask_domain", format.mask?.domain?.name ?: JSONObject.NULL)
        .put("mask_provenance", format.maskProvenance)
    private fun sha256(file: File, cancelled: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256"); val bytes = ByteArray(COPY_BYTES)
        file.inputStream().use { input -> while (true) { cancelled(); val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) } }
        return hex(digest.digest())
    }
    private fun hex(value: ByteArray) = value.joinToString("") { "%02x".format(it.toInt() and 255) }
    internal fun checkRegular(file: File) {
        check(file.canonicalFile == file && OsConstants.S_ISREG(Os.lstat(file.path).st_mode)) { "Unexpected PCM cache path" }
    }
    internal fun removeOwnedDirectory(directory: File) {
        check(directory.name.matches(Regex("pcm-[0-9a-f-]{36}")) && directory.canonicalFile == directory &&
            OsConstants.S_ISDIR(Os.lstat(directory.path).st_mode)) { "Refusing unowned cache cleanup" }
        val children = requireNotNull(directory.listFiles())
        check(children.all { it.name in ownedNames }) { "Unexpected cache child; retaining evidence" }
        children.forEach { checkRegular(it) }
        children.forEach { check(it.delete()) }; check(directory.delete())
    }
}
