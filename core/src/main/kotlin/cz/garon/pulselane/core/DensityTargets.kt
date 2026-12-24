package cz.garon.pulselane.core

/**
 * Task 7.2: the most notes per second a level plays in each stage of a song. It is a cap only: where the music offers
 * fewer notes, the chart stays below it, so a sparse song stays sparse.
 *
 * The shape follows the official maps of the model game (LOOP.md chapter 8, notes per second by stage: Normal 1.0, 1.6,
 * 2.8, 2.6, 3.4; Hard 1.9, 2.8, 3.2, 3.6, 4.1; Extreme 4.3, 5.4, 5.6, 5.7, 5.6) on the scale the phrase ceilings had
 * before ([model]): Easy plays the model's Normal and Normal its Hard (their means were those ceilings, 2.28 and 3.12),
 * Hard the model's Extreme scaled to the ceiling 4.04, and Extreme that with its effort of 1.28. Taken as it is, that
 * shape made density follow the position in the song more than the music (task 5.4), so a stage whose model value is
 * below the level's mean opens toward the mean as far as the stage lets the music drive ([ChartGenerator.STAGE_CAP]),
 * and no stage passes the mean: a gentler start, then the old ceiling. A song longer than 210 s gets a little less, a
 * shorter one a little more ([endurance]).
 */
object DensityTargets {
    private val MODEL_NORMAL = doubleArrayOf(1.0, 1.6, 2.8, 2.6, 3.4)
    private val MODEL_HARD = doubleArrayOf(1.9, 2.8, 3.2, 3.6, 4.1)
    private val MODEL_EXTREME = doubleArrayOf(4.3, 5.4, 5.6, 5.7, 5.6)
    private const val HARD_CEILING = 4.04

    /** The model game's density of [level] at [stage] of [stages] (a song with fewer stages takes them at the same place). */
    fun model(level: Difficulty, stage: Int, stages: Int): Double {
        val at = if (stages <= 1) 4 else Math.round(stage * 4.0 / (stages - 1)).toInt().coerceIn(0, 4)
        val extreme = MODEL_EXTREME[at] * HARD_CEILING / MODEL_EXTREME.average()
        return when (level) {
            Difficulty.EASY -> MODEL_NORMAL[at]
            Difficulty.NORMAL -> MODEL_HARD[at]
            // Extreme's effort (LevelProfile.intensity, 1.28) on top of Hard's.
            Difficulty.HARD, Difficulty.EXTREME -> extreme * LevelProfile.of(level).intensity
        }
    }

    /** The mean of the model's five stages of [level], the old phrase ceiling: no stage's target passes it. */
    fun mean(level: Difficulty): Double = (0..4).map { model(level, it, 5) }.average()

    /** The target of [level] at [stage] of [stages]: the model's value opened toward the [mean] by the stage's drive cap. */
    fun of(level: Difficulty, stage: Int, stages: Int): Double {
        val model = model(level, stage, stages)
        val mean = mean(level)
        if (model >= mean) return mean
        val progression = if (stages <= 1) 1.0 else stage.toDouble() / (stages - 1)
        val open = ChartGenerator.STAGE_CAP + (1 - ChartGenerator.STAGE_CAP) * progression
        return model + (mean - model) * open
    }

    /** [of] for a song of [durationSeconds] seconds. */
    fun forSong(level: Difficulty, stage: Int, stages: Int, durationSeconds: Double): Double =
        of(level, stage, stages) * endurance(durationSeconds)

    /** Long songs tire the hands: a little less density above 210 s, a little more below, within 0.92-1.04. */
    fun endurance(durationSeconds: Double): Double = (1.0 - (durationSeconds - 210.0) / 3200).coerceIn(.92, 1.04)
}
