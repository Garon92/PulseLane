package cz.garon.pulselane.lab

import cz.garon.pulselane.core.CanonicalPcm
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer

/** `lab chart`: one audio file as a one-song run, comparable with corpus runs through `lab diff`. */
internal object SingleChart {
    private val CORPUS_WAV = Regex("(.+)-[0-9a-f]{12}")

    fun run(options: Options): Int {
        val file = Path.of(options.positional.singleOrNull() ?: throw IllegalArgumentException("chart needs one audio file"))
        require(Files.isRegularFile(file)) { "No file $file" }
        val song = options.value("--song", songId(file.fileName.toString()))
        require(song.matches(Regex("[a-z0-9]+(-[a-z0-9]+)*"))) { "Song ids use lowercase letters, digits and single '-'" }
        val rate = options.value("--rate", CanonicalPcm.RATE.toString()).toIntOrNull()
            ?: throw IllegalArgumentException("--rate needs a whole number of Hz")
        val extension = file.fileName.toString().substringAfterLast('.', "").lowercase()
        require(rate == CanonicalPcm.RATE || extension == "f32") { "--rate applies only to raw .f32 PCM" }
        val pcm = when (extension) {
            "wav" -> WavReader.canonical(file)
            "mp3" -> decodeMp3(file)
            "f32" -> PcmFiles.readF32(file, rate)
            else -> throw IllegalArgumentException("Unsupported file type .$extension; use .wav, .mp3 or .f32")
        }
        options.value("--pcm-out", "").takeIf { it.isNotEmpty() }?.let { target ->
            require(rate == CanonicalPcm.RATE) { "--pcm-out saves canonical 11 025 Hz PCM only" }
            PcmFiles.writeF32(Path.of(target), pcm)
        }
        val run = RunWriter.open(options, options.value("--name", "chart-$song"))
        val analysis = run.song(song, pcm, rate)
        println("fingerprint ${analysis.fingerprint}  duration %.2f s  tempo %s".format(analysis.durationSeconds,
            analysis.estimatedBpm?.let { "%.1f BPM".format(it) } ?: "not trusted"))
        run.finish(listOf("source=${file.fileName}", "source_rate=$rate"))
        return 0
    }

    /** File name to a song id: corpus hash suffix dropped, diacritics removed, words joined by '-'. */
    fun songId(fileName: String): String {
        val stem = fileName.substringBeforeLast('.').let { CORPUS_WAV.matchEntire(it)?.groupValues?.get(1) ?: it }
        val ascii = Normalizer.normalize(stem, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        return ascii.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "song" }
    }

    /** Decodes with the same `lame --decode` as the host corpus; the temporary WAV lives in .local/lab/tmp. */
    private fun decodeMp3(file: Path): FloatArray {
        val tmp = Files.createDirectories(Path.of(".local/lab/tmp"))
        val wav = Files.createTempFile(tmp, "lame-", ".wav")
        try {
            val process = try {
                ProcessBuilder("lame", "--decode", "--silent", file.toString(), wav.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            } catch (error: IOException) {
                throw IllegalArgumentException("Could not start lame: ${error.message}")
            }
            require(process.waitFor() == 0) { "lame could not decode $file" }
            return WavReader.canonical(wav)
        } finally {
            Files.deleteIfExists(wav)
        }
    }
}

/** Raw little-endian float32 mono PCM, the form in which canonical PCM is exchanged with Android. */
internal object PcmFiles {
    fun readF32(path: Path, rate: Int): FloatArray {
        require(rate in 1000..384000) { "Unsupported PCM rate $rate" }
        val bytes = Files.readAllBytes(path)
        require(bytes.isNotEmpty() && bytes.size % 4 == 0) { "$path: raw float32 PCM must be a non-empty multiple of 4 bytes" }
        require(bytes.size / 4 <= rate.toLong() * CanonicalPcm.MAX_SECONDS) { "$path: audio exceeds ten minutes" }
        val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(floats.remaining()).also { floats.get(it) }
    }

    fun writeF32(path: Path, samples: FloatArray) {
        val buffer = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(samples)
        path.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        Files.write(path, buffer.array())
    }
}
