package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AutoPlay
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.ChartJson
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.HoldGame
import cz.garon.pulselane.core.StagePractice
import cz.garon.pulselane.core.TapGame
import java.nio.file.Files
import java.nio.file.Path

/**
 * The watch mode's touches (core [AutoPlay]) through the game's own rules for every chart of a run: each must be played
 * whole by two thumbs, every endpoint PERFECT+, no miss and no tap outside a note. Writes autoplay.tsv into the run;
 * exit code 1 when a chart falls short.
 */
internal object AutoPlayCheck {
    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("autoplay needs one run")
        val run = if ('/' in name) Path.of(name) else Path.of(options.value("--runs", ".local/lab/runs")).resolve(name)
        require(Files.isRegularFile(run.resolve(RunWriter.MARKER))) { "$run is not a lab run" }
        val rows = mutableListOf("song\tlevel\tnotes\tholds\tarrows\tresult")
        var charts = 0
        var failed = 0
        // Every stage of every chart as a practice run (StagePractice): valid for the game and played whole too.
        var practices = 0
        val practiceFailures = mutableListOf<String>()
        for (song in Report.songs(run).sorted()) for (level in Difficulty.entries) {
            val file = run.resolve(song).resolve("${level.name.lowercase()}.json")
            if (!Files.isRegularFile(file)) continue
            val chart = ChartJson.read(Files.readString(file))
            val result = play(chart)
            charts++
            if (result != PERFECT) failed++
            rows += listOf(song, level.name.lowercase(), chart.notes.size, chart.notes.count { it.endTimeSeconds != null },
                chart.notes.count { it.swipe != null }, result).joinToString("\t")
            for (stage in chart.stages) {
                val practice = StagePractice.of(chart, stage.index) ?: continue
                practices++
                val outcome = runCatching { play(practice.chart) }.getOrElse { "invalid: ${it.message}" }
                if (outcome != PERFECT) practiceFailures += "$song ${level.name.lowercase()} stage ${stage.index + 1}: $outcome"
            }
        }
        require(charts > 0) { "$run has no charts" }
        Files.write(run.resolve("autoplay.tsv"), rows)
        println("autoplay: ${charts - failed} of $charts charts played whole by two thumbs, every endpoint PERFECT+")
        rows.drop(1).filterNot { it.endsWith("\t$PERFECT") }.forEach { println("  $it") }
        println("stage practice: ${practices - practiceFailures.size} of $practices stages played whole")
        practiceFailures.forEach { println("  $it") }
        return if (failed == 0 && practiceFailures.isEmpty()) 0 else 1
    }

    const val PERFECT = "perfect"

    /** [PERFECT], or the first way the chart falls short. */
    fun play(chart: Chart): String {
        val touches = AutoPlay.touches(chart) ?: return "needs a third thumb"
        val game = HoldGame(chart)
        for (touch in touches) {
            // The watermark trails the touches as the game's frames trail the audio clock.
            game.advance(touch.time - .1)
            when (touch.kind) {
                AutoPlay.Kind.DOWN -> game.down(touch.finger, chart.notes[touch.note].lane, touch.time, game.inputSegment, touch.note)
                AutoPlay.Kind.STROKE -> game.swipe(touch.finger, requireNotNull(touch.direction), touch.time, game.inputSegment)
                AutoPlay.Kind.UP -> game.up(touch.finger, touch.time, game.inputSegment)
            }
        }
        game.advance(chart.durationSeconds + 2)
        val result = game.finish()
        return when {
            result.missCount > 0 -> "${result.missCount} missed"
            result.strayTapCount > 0 -> "${result.strayTapCount} outside a note"
            result.perfectPlusCount != result.totalJudgements -> "${result.totalJudgements - result.perfectPlusCount} below PERFECT+"
            result.score != TapGame.MAX_SCORE -> "score ${result.score}"
            else -> PERFECT
        }
    }
}
