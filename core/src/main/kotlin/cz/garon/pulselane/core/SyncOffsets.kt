package cz.garon.pulselane.core

/**
 * Task 8.11: sync calibration per audio output. Every output (the phone's speaker, a wired headset, USB, HDMI, each
 * Bluetooth device) keeps its own audio offset, how much later its sound is heard than the playback clock says; one input
 * offset, shared by all outputs, says how much later a touch is registered. Notes are drawn with the audio offset alone and
 * touches are judged with both. An output without an offset of its own uses [fallbackAudioMs]: the single calibration of
 * older versions moves there with no input offset, so drawing and judging stay exactly as they were until the player
 * calibrates again. Every value stays within ±[LIMIT_MS], the settings slider's range.
 */
data class SyncOffsets(val audioMs: Map<String, Int>, val fallbackAudioMs: Int, val inputMs: Int) {
    init {
        require(audioMs.values.all { it in -LIMIT_MS..LIMIT_MS } && fallbackAudioMs in -LIMIT_MS..LIMIT_MS && inputMs in -LIMIT_MS..LIMIT_MS) {
            "Sync offsets must stay within ±$LIMIT_MS ms"
        }
    }

    /** The audio offset of [output], its own or the fallback. */
    fun audioMs(output: String): Int = audioMs[output] ?: fallbackAudioMs

    /** What notes are drawn with on [output]: its audio offset. */
    fun drawSeconds(output: String): Double = audioMs(output) / 1000.0

    /** What touches are judged with on [output]: its audio offset plus the input offset. */
    fun judgeSeconds(output: String): Double = (audioMs(output) + inputMs) / 1000.0

    /**
     * The largest judging offset any output has with these offsets. A game's audio clock must run on after the song long
     * enough for it whichever output plays: the output, and its offset with it, can change after the player is built.
     */
    fun maxJudgeSeconds(): Double = (maxOf(fallbackAudioMs, audioMs.values.maxOrNull() ?: fallbackAudioMs) + inputMs) / 1000.0

    /** [output]'s own audio offset set to [ms], kept within the limits; the other outputs keep theirs. */
    fun withAudio(output: String, ms: Int): SyncOffsets = copy(audioMs = audioMs + (output to ms.coerceIn(-LIMIT_MS, LIMIT_MS)))

    /** The shared input offset set to [ms], kept within the limits. */
    fun withInput(ms: Int): SyncOffsets = copy(inputMs = ms.coerceIn(-LIMIT_MS, LIMIT_MS))

    /** Stored form: a flat map of names to milliseconds (one per output, the fallback and the input offset). */
    fun toEntries(): Map<String, Int> = audioMs.mapKeys { AUDIO_PREFIX + it.key } + mapOf(FALLBACK to fallbackAudioMs, INPUT to inputMs)

    companion object {
        const val LIMIT_MS = CalibrationHint.LIMIT_MS
        const val SPEAKER = "speaker"
        const val WIRED = "wired"
        const val USB = "usb"
        const val HDMI = "hdmi"
        const val HEARING_AID = "hearing-aid"
        const val AUDIO_PREFIX = "sync_audio_ms:"
        const val FALLBACK = "sync_audio_fallback_ms"
        const val INPUT = "sync_input_ms"
        /** Addresses Android reports when it hides the real one. */
        private val HIDDEN_ADDRESSES = setOf("00:00:00:00:00:00", "02:00:00:00:00:00")

        /** The key of a Bluetooth output: its address, else its name, else one shared unknown device. */
        fun bluetooth(address: String?, name: String?): String {
            val known = address?.trim()?.uppercase()?.takeIf { it.isNotEmpty() && it !in HIDDEN_ADDRESSES }
            return "bluetooth:" + (known ?: name?.trim()?.takeIf { it.isNotEmpty() } ?: "unknown")
        }

        /**
         * Offsets from their stored entries. Without stored offsets yet, the single calibration of older versions
         * ([oldCalibrationMs], when stored) becomes the fallback audio offset and the input offset is zero.
         */
        fun fromEntries(entries: Map<String, Int>, oldCalibrationMs: Int?): SyncOffsets {
            fun clamp(value: Int) = value.coerceIn(-LIMIT_MS, LIMIT_MS)
            val audio = entries.filterKeys { it.startsWith(AUDIO_PREFIX) && it.length > AUDIO_PREFIX.length }
                .entries.associate { (key, value) -> key.removePrefix(AUDIO_PREFIX) to clamp(value) }
            val fallback = entries[FALLBACK] ?: oldCalibrationMs ?: 0
            return SyncOffsets(audio, clamp(fallback), clamp(entries[INPUT] ?: 0))
        }
    }
}
