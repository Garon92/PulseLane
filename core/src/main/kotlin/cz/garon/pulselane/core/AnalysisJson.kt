package cz.garon.pulselane.core

/**
 * Complete text form of [AudioAnalysis]: every field, every number bit for bit.
 *
 * Finite doubles use the platform's shortest round-trip decimal (Double.toString), which parses
 * back to the same bits on the JVM and on ART; NaN and infinities are the strings "NaN",
 * "Infinity" and "-Infinity". An onset is [time, strength], [time, strength, definition] or
 * [time, strength, definition or null, 1] when it is a recurring strike. A beat and a bar start are [time, confidence],
 * a part of the song [start, end, bars, label]. Version 2 added the beats (task 4.6), version 3 the bar starts (task
 * 5.1), version 4 the parts (task 5.2), version 5 what every event sounds like (task 6.1): one list per layer
 * ("onsetSounds" and so on), in the layer's order, of [low, middle, high, decay, pitch or null] or null, version 6 the singing
 * (mapper v27): its stretches as [start, end] and its syllables as [time, confidence]. Files of versions 2 to 5 still read,
 * without what came later, so older lab runs stay comparable; their analysis version is older, so the app computes the
 * analysis again anyway. A version 1 file is refused like any other.
 *
 * The reader is strict: another format, a missing or extra key, a non-canonical onset or a
 * malformed value throws IllegalArgumentException instead of returning a partial analysis.
 * Any analysisVersion is accepted; the caller decides whether a stored analysis is current.
 */
object AnalysisJson {
    const val FORMAT = "pulse-analysis-json-v6"
    private val BANDS = listOf("onsetSounds", "percussionSounds", "bassSounds", "melodySounds")
    private val SUNG = setOf("singing", "syllables")
    /** Older formats that still read, with the keys they lack. */
    private val OLDER = mapOf("pulse-analysis-json-v5" to SUNG, "pulse-analysis-json-v4" to SUNG + BANDS,
        "pulse-analysis-json-v3" to SUNG + BANDS + "parts", "pulse-analysis-json-v2" to SUNG + BANDS + "bars" + "parts")

    private val KEYS = setOf(
        "format", "analysisVersion", "fingerprint", "sampleRate", "durationSeconds", "estimatedBpm", "tempo", "beats", "bars",
        "parts", "window", "playableFloorDb", "energyDb", "onsets", "percussion", "bass", "melody", "boundaryCandidates",
    ) + BANDS + SUNG
    private val TEMPO_KEYS = setOf("bpm", "phaseSeconds", "gridDivision", "confidence", "octaveAmbiguous", "alternatives")

    fun write(analysis: AudioAnalysis): String = buildString {
        append("{\"format\":"); writeString(FORMAT)
        append(",\"analysisVersion\":"); writeString(analysis.analysisVersion)
        append(",\"fingerprint\":"); writeString(analysis.fingerprint)
        append(",\"sampleRate\":").append(analysis.sampleRate)
        append(",\"durationSeconds\":"); writeNumber(analysis.durationSeconds)
        append(",\"estimatedBpm\":"); writeOptional(analysis.estimatedBpm)
        append(",\"tempo\":"); writeTempo(analysis.tempo)
        append(",\"beats\":[")
        analysis.beats.forEachIndexed { i, beat ->
            if (i > 0) append(',')
            append('['); writeNumber(beat.timeSeconds); append(','); writeNumber(beat.confidence); append(']')
        }
        append("],\"bars\":[")
        analysis.bars.forEachIndexed { i, bar ->
            if (i > 0) append(',')
            append('['); writeNumber(bar.timeSeconds); append(','); writeNumber(bar.confidence); append(']')
        }
        append("],\"parts\":[")
        analysis.parts.forEachIndexed { i, part ->
            if (i > 0) append(',')
            append('['); writeNumber(part.startSeconds); append(','); writeNumber(part.endSeconds)
            append(',').append(part.bars).append(',').append(part.label).append(']')
        }
        append(']')
        append(",\"window\":")
        val window = analysis.window
        if (window == null) append("null") else {
            append('['); writeNumber(window.start); append(','); writeNumber(window.end); append(']')
        }
        append(",\"playableFloorDb\":").append(analysis.playableFloorDb?.toString() ?: "null")
        append(",\"energyDb\":[")
        analysis.energyDb.forEachIndexed { i, db -> if (i > 0) append(','); append(db) }
        append("],\"onsets\":"); writeOnsets(analysis.onsets)
        append(",\"percussion\":"); writeOnsets(analysis.percussion)
        append(",\"bass\":"); writeOnsets(analysis.bass)
        append(",\"melody\":"); writeOnsets(analysis.melody)
        val layers = listOf(analysis.onsets, analysis.percussion, analysis.bass, analysis.melody)
        for ((key, layer) in BANDS.zip(layers)) { append(",\"").append(key).append("\":"); writeBands(layer) }
        append(",\"singing\":[")
        analysis.singing.forEachIndexed { i, stretch ->
            if (i > 0) append(',')
            append('['); writeNumber(stretch.startSeconds); append(','); writeNumber(stretch.endSeconds); append(']')
        }
        append("],\"syllables\":"); writeOnsets(analysis.syllables)
        append(",\"boundaryCandidates\":[")
        analysis.boundaryCandidates.forEachIndexed { i, boundary ->
            if (i > 0) append(',')
            append('['); writeNumber(boundary.timeSeconds); append(','); writeNumber(boundary.strength); append(']')
        }
        append("]}")
    }

    fun read(text: String): AudioAnalysis {
        val root = JsonValues.obj(JsonText.parse(text), "analysis")
        val missing = if (root["format"] == FORMAT) emptySet() else OLDER[root["format"]]
            ?: throw IllegalArgumentException("Unsupported analysis format ${root["format"]}")
        val keys = KEYS - missing
        require(root.keys == keys) { "Analysis keys differ: ${(root.keys - keys) + (keys - root.keys)}" }
        val window = root["window"]?.let { value ->
            val pair = JsonValues.array(value, "window", 2, 2)
            SongWindow(JsonValues.double(pair[0], "window"), JsonValues.double(pair[1], "window"))
        }
        // Task 6.1: what each layer's events sound like, matched to them in order.
        fun layer(name: String, bandsKey: String): List<Onset> {
            val onsets = readOnsets(root[name], name)
            if (bandsKey in missing) return onsets
            val rises = JsonValues.array(root[bandsKey], bandsKey)
            require(rises.size == onsets.size) { "$bandsKey: ${rises.size} entries for ${onsets.size} events" }
            return onsets.zip(rises) { onset, rise -> onset.copy(sound = rise?.let { readSound(it, bandsKey) }) }
        }
        return AudioAnalysis(
            durationSeconds = JsonValues.double(root["durationSeconds"], "durationSeconds"),
            fingerprint = JsonValues.string(root["fingerprint"], "fingerprint"),
            sampleRate = JsonValues.int(root["sampleRate"], "sampleRate"),
            estimatedBpm = root["estimatedBpm"]?.let { JsonValues.double(it, "estimatedBpm") },
            onsets = layer("onsets", "onsetSounds"),
            boundaryCandidates = JsonValues.array(root["boundaryCandidates"], "boundaryCandidates").map { item ->
                val pair = JsonValues.array(item, "boundaryCandidates", 2, 2)
                BoundaryCandidate(JsonValues.double(pair[0], "boundaryCandidates"), JsonValues.double(pair[1], "boundaryCandidates"))
            },
            analysisVersion = JsonValues.string(root["analysisVersion"], "analysisVersion"),
            tempo = root["tempo"]?.let { readTempo(it) },
            energyDb = JsonValues.array(root["energyDb"], "energyDb").map { JsonValues.int(it, "energyDb") },
            percussion = layer("percussion", "percussionSounds"),
            bass = layer("bass", "bassSounds"),
            melody = layer("melody", "melodySounds"),
            window = window,
            playableFloorDb = root["playableFloorDb"]?.let { JsonValues.int(it, "playableFloorDb") },
            beats = JsonValues.array(root["beats"], "beats").map { item ->
                val pair = JsonValues.array(item, "beats", 2, 2)
                Beat(JsonValues.double(pair[0], "beats"), JsonValues.double(pair[1], "beats"))
            },
            bars = if ("bars" in missing) emptyList() else JsonValues.array(root["bars"], "bars").map { item ->
                val pair = JsonValues.array(item, "bars", 2, 2)
                Bar(JsonValues.double(pair[0], "bars"), JsonValues.double(pair[1], "bars"))
            },
            parts = if ("parts" in missing) emptyList() else JsonValues.array(root["parts"], "parts").map { item ->
                val fields = JsonValues.array(item, "parts", 4, 4)
                SongPart(JsonValues.double(fields[0], "parts"), JsonValues.double(fields[1], "parts"),
                    JsonValues.int(fields[2], "parts"), JsonValues.int(fields[3], "parts"))
            },
            singing = if ("singing" in missing) emptyList() else JsonValues.array(root["singing"], "singing").map { item ->
                val pair = JsonValues.array(item, "singing", 2, 2)
                SungStretch(JsonValues.double(pair[0], "singing"), JsonValues.double(pair[1], "singing"))
            },
            syllables = if ("syllables" in missing) emptyList() else readOnsets(root["syllables"], "syllables"),
        )
    }

    private fun StringBuilder.writeTempo(tempo: TempoEstimate?) {
        if (tempo == null) { append("null"); return }
        append("{\"bpm\":"); writeNumber(tempo.bpm)
        append(",\"phaseSeconds\":"); writeNumber(tempo.phaseSeconds)
        append(",\"gridDivision\":").append(tempo.gridDivision)
        append(",\"confidence\":"); writeNumber(tempo.confidence)
        append(",\"octaveAmbiguous\":").append(tempo.octaveAmbiguous)
        append(",\"alternatives\":[")
        tempo.alternatives.forEachIndexed { i, candidate ->
            if (i > 0) append(',')
            append('['); writeNumber(candidate.bpm); append(',').append(candidate.gridDivision).append(',')
            writeNumber(candidate.confidence); append(']')
        }
        append("]}")
    }

    private fun StringBuilder.writeOnsets(onsets: List<Onset>) {
        append('[')
        onsets.forEachIndexed { i, onset ->
            if (i > 0) append(',')
            append('['); writeNumber(onset.timeSeconds); append(','); writeNumber(onset.strength)
            if (onset.definition != null || onset.recurringStrike) { append(','); writeOptional(onset.definition) }
            if (onset.recurringStrike) append(",1")
            append(']')
        }
        append(']')
    }

    private fun StringBuilder.writeBands(onsets: List<Onset>) {
        append('[')
        onsets.forEachIndexed { i, onset ->
            if (i > 0) append(',')
            val sound = onset.sound
            if (sound == null) append("null") else {
                append('['); writeNumber(sound.low); append(','); writeNumber(sound.mid); append(','); writeNumber(sound.high)
                append(','); writeNumber(sound.decaySeconds); append(','); writeOptional(sound.pitch); append(']')
            }
        }
        append(']')
    }

    private fun readSound(value: Any, name: String): OnsetSound {
        val fields = JsonValues.array(value, name, 5, 5)
        return OnsetSound(JsonValues.double(fields[0], name), JsonValues.double(fields[1], name), JsonValues.double(fields[2], name),
            JsonValues.double(fields[3], name), fields[4]?.let { JsonValues.double(it, name) })
    }

    private fun StringBuilder.writeNumber(value: Double) {
        when {
            value.isNaN() -> append("\"NaN\"")
            value == Double.POSITIVE_INFINITY -> append("\"Infinity\"")
            value == Double.NEGATIVE_INFINITY -> append("\"-Infinity\"")
            else -> append(value.toString())
        }
    }

    private fun StringBuilder.writeOptional(value: Double?) {
        if (value == null) append("null") else writeNumber(value)
    }

    private fun StringBuilder.writeString(text: String) {
        append('"')
        for (c in text) when {
            c == '"' || c == '\\' -> append('\\').append(c)
            c < ' ' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> append(c)
        }
        append('"')
    }

    private fun readTempo(value: Any): TempoEstimate {
        val tempo = JsonValues.obj(value, "tempo")
        require(tempo.keys == TEMPO_KEYS) { "Tempo keys differ: ${(tempo.keys - TEMPO_KEYS) + (TEMPO_KEYS - tempo.keys)}" }
        return TempoEstimate(
            bpm = JsonValues.double(tempo["bpm"], "tempo.bpm"),
            phaseSeconds = JsonValues.double(tempo["phaseSeconds"], "tempo.phaseSeconds"),
            gridDivision = JsonValues.int(tempo["gridDivision"], "tempo.gridDivision"),
            confidence = JsonValues.double(tempo["confidence"], "tempo.confidence"),
            octaveAmbiguous = JsonValues.boolean(tempo["octaveAmbiguous"], "tempo.octaveAmbiguous"),
            alternatives = JsonValues.array(tempo["alternatives"], "tempo.alternatives").map { item ->
                val candidate = JsonValues.array(item, "tempo.alternatives", 3, 3)
                TempoCandidate(JsonValues.double(candidate[0], "tempo.alternatives"),
                    JsonValues.int(candidate[1], "tempo.alternatives"), JsonValues.double(candidate[2], "tempo.alternatives"))
            },
        )
    }

    private fun readOnsets(value: Any?, name: String): List<Onset> = JsonValues.array(value, name).map { item ->
        val fields = JsonValues.array(item, name, 2, 4)
        val definition = fields.getOrNull(2)?.let { JsonValues.double(it, name) }
        val recurring = fields.size == 4
        // Only the canonical forms written above are accepted, so write(read(text)) == text.
        require(fields.size != 3 || definition != null) { "$name: a plain onset has no null definition" }
        require(!recurring || JsonValues.int(fields[3], name) == 1) { "$name: the recurring flag must be 1" }
        Onset(JsonValues.double(fields[0], name), JsonValues.double(fields[1], name), definition, recurring)
    }
}
