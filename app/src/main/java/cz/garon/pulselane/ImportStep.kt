package cz.garon.pulselane

/**
 * Task 8.3: the steps an import shows on its card: downloading (links only), decoding (with copying the file in),
 * analysis and maps. The song library reports the processing steps with these fixed messages, so the step of a running
 * import follows from its message without parsing anything else.
 */
internal enum class ImportStep(val label: Int) {
    DOWNLOAD(R.string.import_step_download), DECODE(R.string.import_step_decode), ANALYSIS(R.string.import_step_analysis),
    MAPS(R.string.import_step_maps);

    companion object {
        const val COPYING = "Kopíruji zvuk do soukromé knihovny…"
        const val DECODING = "Dekóduji audio. Nic se nepřehrává…"
        const val ANALYSING = "Hledám rytmus a hudební změny…"
        const val MAPPING = "Vytvářím a ukládám všechny čtyři mapy…"

        /** The step of the song being processed, or of the one downloading when nothing is processed yet. */
        fun of(downloading: Boolean, processing: Boolean, processMessage: String): ImportStep? = when {
            processing -> when {
                processMessage.startsWith(MAPPING) -> MAPS
                processMessage.startsWith(ANALYSING) -> ANALYSIS
                else -> DECODE
            }
            downloading -> DOWNLOAD
            else -> null
        }
    }
}
