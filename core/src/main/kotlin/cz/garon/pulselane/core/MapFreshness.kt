package cz.garon.pulselane.core

/**
 * When saved charts must be regenerated (task 2.2): when the generator or the analysis they were made
 * from is older than the app's. A song saves the analysis version of its charts; songs saved before that field
 * existed are treated as [UNRECORDED_ANALYSIS], the only analysis behind charts of the generator current then, so an
 * update does not recompute the whole library needlessly.
 */
object MapFreshness {
    const val UNRECORDED_ANALYSIS = "onset-analysis-v8-bass-continuity"

    /** The analysis version charts were made from, given what the song recorded (null or blank when nothing). */
    fun analysisOf(recorded: String?): String = recorded?.takeIf { it.isNotBlank() } ?: UNRECORDED_ANALYSIS

    fun isCurrent(chartVersions: Collection<String>, recordedAnalysis: String?): Boolean =
        chartVersions.isNotEmpty() && chartVersions.all { it == ChartGenerator.ALGORITHM_VERSION } &&
            analysisOf(recordedAnalysis) == AudioAnalyzer.ANALYSIS_VERSION
}
