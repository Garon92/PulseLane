package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AudioAnalysis
import cz.garon.pulselane.core.Bar
import cz.garon.pulselane.core.Beat
import cz.garon.pulselane.core.Chart
import cz.garon.pulselane.core.DensityTargets
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.Note
import cz.garon.pulselane.core.Onset
import cz.garon.pulselane.core.SongPart
import cz.garon.pulselane.core.SongWindow
import cz.garon.pulselane.core.Stage
import cz.garon.pulselane.core.TempoEstimate
import org.junit.Assert.*
import org.junit.Test

class MetricsTest {
    @Test fun `peak rate counts the fullest half open window`() {
        val times = listOf(0.0, .2, .4, .6, .8, 1.0, 5.0)
        assertEquals(5.0, Metrics.peakRate(times, 1.0), 0.0)
        assertEquals(6 / 4.0, Metrics.peakRate(times, 4.0), 0.0)
        assertEquals(0.0, Metrics.peakRate(emptyList(), 1.0), 0.0)
    }

    @Test fun `only loud bins inside rests of two seconds count as audible gap time`() {
        // 10 s of 50 ms bins: loud (-20 dB) except three quiet stretches; the track level is -20 dB.
        val quiet = (38..47) + (60..67) + (112..123)
        val energy = List(200) { if (it in quiet) -60 else -20 }
        val gaps = Metrics.gaps(taps(1.0, 2.0, 6.0, 7.0, 8.0, 9.0), 0.0, 10.0, energy)
        assertEquals(1, gaps.size)
        val gap = gaps.single()
        assertTrue(gap.inner)
        assertEquals(2.0 to 6.0, gap.start to gap.end)
        // Bins 48-59 and 68-111 are loud and inside [2.15 s, 5.95 s).
        assertEquals((12 + 44) / 20.0, gap.audibleSeconds, 1e-12)
        val lead = Metrics.gaps(taps(5.0), 0.0, 10.0, energy)
        assertEquals(listOf(false, false), lead.map { it.inner })
    }

    @Test fun `a hold keeps the player busy until its end, so a rest starts there`() {
        val energy = List(200) { -20 }
        // A hold from 1 to 4 s and the next note at 6 s: the rest is 4-6 s, not 1-6 s.
        val held = Metrics.gaps(listOf(1.0 to 4.0, 6.0 to 6.0), 0.0, 7.5, energy)
        assertEquals(listOf(4.0 to 6.0), held.filter { it.inner }.map { it.start to it.end })
        // A tap during a hold from 1 to 5.5 s and the next note at 6 s: held through, no rest of 2 s.
        val through = Metrics.gaps(listOf(1.0 to 5.5, 2.0 to 2.0, 6.0 to 6.0), 0.0, 7.5, energy)
        assertTrue(through.none { it.inner })
    }

    private fun taps(vararg times: Double) = times.map { it to it }

    @Test fun `nesting and identical stretches follow the forensic definitions`() {
        assertEquals(2 to 3, Metrics.nesting(listOf(1.0, 2.0, 3.0), listOf(1.01, 2.03, 3.0)))
        // 1-9 s is one shared 8 s stretch; the extra event at 10 s ends it.
        assertEquals(8.0, Metrics.identicalStretchSeconds(listOf(1.0, 2.0, 9.0), listOf(1.0, 2.0, 9.0, 10.0)), 0.0)
        // An event in only one chart splits 0-9 s into stretches shorter than 8 s.
        assertEquals(0.0, Metrics.identicalStretchSeconds(listOf(0.0, 5.0, 9.0), listOf(0.0, 5.0, 6.0, 9.0)), 0.0)
        assertEquals(0.0, Metrics.identicalStretchSeconds(emptyList(), emptyList()), 0.0)
    }

    @Test fun `spearman uses average ranks for ties and refuses short or flat series`() {
        assertEquals(1.0, Metrics.spearman(listOf(1.0, 2.0, 3.0, 4.0, 5.0), listOf(2.0, 4.0, 8.0, 16.0, 32.0))!!, 1e-12)
        assertEquals(-1.0, Metrics.spearman(listOf(1.0, 2.0, 3.0, 4.0, 5.0), listOf(5.0, 4.0, 3.0, 2.0, 1.0))!!, 1e-12)
        // Ranks of b with ties: 0.5, 0.5, 2.5, 2.5, 4 -> 9 / sqrt(10 * 9).
        assertEquals(9 / kotlin.math.sqrt(90.0), Metrics.spearman(listOf(1.0, 2.0, 3.0, 4.0, 5.0), listOf(1.0, 1.0, 2.0, 2.0, 3.0))!!, 1e-12)
        assertNull(Metrics.spearman(listOf(1.0, 2.0, 3.0, 4.0), listOf(1.0, 2.0, 3.0, 4.0)))
        assertNull(Metrics.spearman(listOf(1.0, 2.0, 3.0, 4.0, 5.0), List(5) { 7.0 }))
    }

    @Test fun `density rising through the song correlates with position`() {
        // Six whole 8 s windows; window i holds i + 1 notes.
        val notes = (0 until 6).flatMap { i -> (0..i).map { j -> i * 8.0 + j * .5 } }
        val rho = Metrics.densityCorrelations(notes, 0.0, 50.0, analysis = null)
        assertEquals(listOf("rho_position" to 1.0), rho)
    }

    @Test fun `density following loud and busy music correlates with its intensity, not its position`() {
        // Six windows; the music is busy and loud in windows 1, 3 and 4, and so is the chart.
        val loud = setOf(1, 3, 4)
        val events = (0 until 6).flatMap { i -> (0 until if (i in loud) 12 else 3).map { j -> Onset(i * 8.0 + j * .5 + .1, .8) } }
        val analysis = AudioAnalysis(50.0, "0".repeat(64), 11025, 120.0, events, emptyList(),
            energyDb = List(1000) { bin -> if ((bin / 160) in loud) -12 else -30 })
        val notes = (0 until 6).flatMap { i -> (0 until if (i in loud) 10 else 2).map { j -> i * 8.0 + j * .5 + .1 } }
        val rho = Metrics.densityCorrelations(notes, 0.0, 48.0, analysis).toMap()
        assertEquals(1.0, rho.getValue("rho_intensity"), 1e-9)
        assertTrue(rho.getValue("rho_intensity") > rho.getValue("rho_position"))
        assertTrue(kotlin.math.abs(rho.getValue("rho_music_position")) < 1)
    }

    @Test fun `grid residual measures intervals against sixteenths of the analysis tempo`() {
        val tempo = TempoEstimate(120.0, 0.0, 2, .9, false, emptyList())
        // Intervals .125, .25, .13 and .5 s; the 1.995 s rest is longer than two beats and is ignored.
        val events = listOf(0.0, .125, .375, .505, 1.005, 3.0)
        assertEquals(1000 * .005 * .7, Metrics.gridResidualP90(events, tempo)!!, 1e-9)
        // In triple time a sixteenth is a sixth of the beat: .5 / 6 s.
        val triple = tempo.copy(gridDivision = 3)
        assertEquals(0.0, Metrics.gridResidualP90(listOf(0.0, .5 / 6, .5), triple)!!, 1e-9)
        assertNull(Metrics.gridResidualP90(listOf(1.0), tempo))
    }

    @Test fun `holds count as on raster within three percent of whole half beats`() {
        val tempo = TempoEstimate(120.0, 0.0, 2, .9, false, emptyList())
        assertEquals(3, Metrics.holdsOnRaster(listOf(.5, .25, .3, .755), tempo))
        assertEquals(2.5, Metrics.percentile(listOf(4.0, 1.0, 3.0, 2.0), 50.0), 0.0)
    }

    @Test fun `repeats compare lane sets and kept onsets one lag later`() {
        val groups = listOf(listOf(Note(0.0, 0, 0)), listOf(Note(2.0, 1, 0)), listOf(Note(4.0, 0, 0)),
            listOf(Note(6.0, 0, 0), Note(6.0, 2, 0)))
        // 0 s -> 4 s keeps lane 0; 2 s -> 6 s changes {1} to {0, 2}; later events have no partner.
        assertEquals(2 to 1, Metrics.laneRepeats(groups, 4.0))
        assertEquals(1 to 0, Metrics.laneRepeats(groups.drop(1), 4.02))
        // Onsets 0 -> 4 and 1 -> 5 recur; the chart plays 0, 4 and 5.
        assertEquals(Metrics.RhythmRepeats(pairs = 2, first = 1, both = 1, second = 2),
            Metrics.rhythmRepeats(listOf(0.0, 1.0, 4.0, 5.0), listOf(0.0, 4.0, 5.0), 4.0))
    }

    @Test fun `gesture contrast compares local strength beat position and the following rest per kind`() {
        val groups = listOf(listOf(Note(1.0, 0, 0)), listOf(Note(2.0, 0, 0), Note(2.0, 2, 0)),
            listOf(Note(2.1, 1, 0, swipe = cz.garon.pulselane.core.Swipe.UP)), listOf(Note(3.0, 2, 0, endTimeSeconds = 3.5)))
        val primary = listOf(cz.garon.pulselane.core.Onset(1.0, .2), cz.garon.pulselane.core.Onset(2.0, .9),
            cz.garon.pulselane.core.Onset(2.1, .5), cz.garon.pulselane.core.Onset(3.0, .4))
        val tempo = TempoEstimate(120.0, 0.0, 2, .9, false, emptyList())
        val rows = Metrics.gestureContrast(groups, primary, tempo).toMap()
        // All four onsets are neighbours: a tap on the weakest, a chord on the strongest.
        assertEquals(.25, rows.getValue("strength_sum_tap"), 1e-12)
        assertEquals(1.0, rows.getValue("strength_sum_double"), 1e-12)
        assertEquals(.75, rows.getValue("strength_sum_swipe"), 1e-12)
        assertEquals(.5, rows.getValue("strength_sum_hold"), 1e-12)
        // 2.1 s is 100 ms off the half-second beat grid.
        assertEquals(0.0, rows.getValue("onbeat_swipe"), 0.0)
        assertEquals(1.0, rows.getValue("onbeat_hold"), 0.0)
        // Only the chord is followed within 250 ms; the hold is last and has no next event.
        assertEquals(1.0, rows.getValue("next_fast_double"), 0.0)
        assertEquals(0.0, rows.getValue("next_fast_swipe"), 0.0)
        assertFalse("next_n_hold" in rows)
        assertFalse(Metrics.gestureContrast(groups, null, null).toMap().keys.any { it.startsWith("strength") || it.startsWith("onbeat") })
    }

    @Test fun `fast repeats count consecutive heads in one lane only`() {
        assertEquals(2, Metrics.sameLaneFast(listOf(0 to 0.0, 0 to .2, 1 to .1, 0 to .5, 1 to .3)))
        assertEquals(0, Metrics.sameLaneFast(listOf(0 to 0.0, 1 to .1, 2 to .2)))
    }

    @Test fun `song metrics cover levels and adjacent pairs`() {
        val notes = listOf(Note(1.0, 0, 0), Note(1.0, 2, 0), Note(3.0, 1, 1), Note(7.5, 1, 1))
        val easy = chart(Difficulty.EASY, notes.take(2))
        val normal = chart(Difficulty.NORMAL, notes)
        val analysis = AudioAnalysis(10.0, "0".repeat(64), 11025, null, emptyList(), emptyList(), energyDb = List(200) { -20 })
        val rows = Metrics.song("fixture", mapOf(Difficulty.EASY to easy, Difficulty.NORMAL to normal), analysis)
        fun value(level: String, metric: String) = rows.single { it.level == level && it.metric == metric }.value
        assertEquals(4 / 8.0, value("normal", "nps_mean"), 1e-12)
        // Stage 2 spans 2-10 s but the play window ends at 9 s: two notes in seven seconds.
        assertEquals(2 / 7.0, value("normal", "nps_stage_2"), 1e-12)
        // Task 7.2: the last of two stages has the level's mean target (the old ceiling), a short song a little more of it.
        val target = DensityTargets.forSong(Difficulty.NORMAL, 1, 2, 10.0)
        assertEquals(DensityTargets.mean(Difficulty.NORMAL) * 1.04, target, 1e-12)
        assertEquals(target, value("normal", "nps_target_stage_2"), 1e-12)
        assertEquals(2 / 7.0 / target, value("normal", "nps_of_target_stage_2"), 1e-12)
        assertTrue(Metrics.targetTable(rows).any { it.startsWith("fixture") && it.contains("%.2f".format(java.util.Locale.ROOT, 2 / 7.0 / target)) })
        assertEquals(1.0, value("easy-normal", "nest_matched") / value("easy-normal", "nest_events"), 0.0)
        // Easy has one chord at the window start, so its only rest is the 8 s tail.
        assertEquals(1.0, value("easy", "gaps_2s"), 0.0)
        val summary = Metrics.summarize(rows)
        assertEquals(1.0, summary.single { it.level == "easy-normal" && it.metric == "nested share" }.value, 0.0)
        assertTrue(Metrics.table(summary).any { it.startsWith("nps_mean median") })
    }

    @Test fun `stage boundaries count on a bar start within a quarter beat`() {
        // Beats every half second, a bar every two seconds; the bar phase is clear until 30 s, then not.
        val analysis = AudioAnalysis(60.0, "0".repeat(64), 11025, 120.0, emptyList(), emptyList(),
            tempo = TempoEstimate(120.0, 0.0, 2, .9, false, emptyList()),
            beats = (0 until 120).map { Beat(it * .5, 1.0) }, bars = (0 until 30).map { Bar(it * 2.0, if (it < 15) .3 else 0.0) })
        // 10.1 s starts a bar, 20.5 s is a beat inside one, 33.3 s neither, 40 s a bar of an unclear stretch.
        val bounds = listOf(0.0, 10.1, 20.5, 33.3, 40.0, 60.0)
        val chart = Chart(60.0, Difficulty.NORMAL, "0".repeat(64), "fixture", 0, null,
            bounds.zipWithNext().mapIndexed { i, (a, b) -> Stage(i, a, b) }, listOf(Note(1.0, 0, 0)), window = SongWindow(1.0, 60.0))
        assertEquals(Metrics.StageBounds(4, 2, 3, 2), Metrics.stageBounds(chart, analysis))
        assertNull(Metrics.stageBounds(chart, analysis.copy(bars = emptyList())))
        val rows = Metrics.song("fixture", mapOf(Difficulty.NORMAL to chart), analysis)
        fun value(metric: String) = rows.single { it.metric == metric }.value
        assertEquals(2.0, value("stage_bounds_on_bar"), 0.0)
        // Inside the play window the stages last 9.1, 10.4, 12.8, 6.7 and 20 s.
        assertEquals(1.0, value("stages_20_70"), 0.0)
        assertEquals(6.7, value("stage_min_s"), 1e-9)
        val summary = Metrics.summarize(rows)
        assertEquals(.5, summary.single { it.metric == "stage bounds on a bar start share" }.value, 0.0)
    }

    @Test fun `rests are counted against the phrases and the first note after a long rest is described`() {
        // Beats every half second, bars every two, one part from 0 s: phrases start at 0, 8, 16 and 24 s; loud throughout.
        val times = listOf(4.0, 4.5, 5.0, 5.5, 6.0, 6.5, 7.0, 8.0, 8.5, 9.0, 11.75, 12.25, 12.75, 15.0, 15.5, 16.0, 16.5)
        val analysis = AudioAnalysis(32.0, "0".repeat(64), 11025, 120.0, times.map { Onset(it, .5) }, emptyList(),
            energyDb = List(640) { -12 }, beats = (0 until 64).map { Beat(it * .5, 1.0) },
            bars = (0 until 16).map { Bar(it * 2.0, .5) }, parts = listOf(SongPart(0.0, 32.0, 16, 0)))
        // Half-second streams with three rests: 7 -> 8 s (two beats, into the phrase at 8 s), 9 -> 11.75 s (mid-phrase,
        // longer than 2 s, ends off the beat on a hold), 12.75 -> 15 s (mid-phrase, longer than 2 s, ends on a beat with a
        // plain tap). The half-second steps of the streams are no rests.
        val notes = times.map { if (it == 11.75) Note(it, 2, 0, endTimeSeconds = 12.0) else Note(it, 0, 0) }
        val chart = Chart(32.0, Difficulty.HARD, "0".repeat(64), "fixture", 0, null, listOf(Stage(0, 0.0, 32.0)), notes)
        val p = requireNotNull(Metrics.pauses(chart, analysis))
        assertEquals(3, p.audible)
        assertEquals(1, p.atPhrase)
        assertEquals(2, p.long)
        assertEquals(1, p.longOnBeat)
        assertEquals(1, p.longTap)
        assertEquals(2, p.longStrengthCount)
        assertNull(Metrics.pauses(chart, analysis.copy(bars = emptyList())))
    }

    @Test fun `places where two layers sound together are counted once each`() {
        // Bass at 1.0 and melody at 1.03 sound together; percussion alone at 2.0; three layers around 3.0 make one place.
        val layers = listOf(listOf(3.0), listOf(2.0, 3.02), listOf(1.0, 2.9), listOf(1.03, 3.04))
        assertEquals(2, Holes.together(layers))
        assertEquals(0, Holes.together(listOf(listOf(1.0, 2.0), emptyList(), emptyList(), emptyList())))
    }

    @Test fun `repeated parts are compared bar by bar with their first occurrence`() {
        // Bars every two seconds; parts A (0-8 s), B (8-16 s) and A again (16-24 s).
        val analysis = AudioAnalysis(26.0, "0".repeat(64), 11025, 120.0, emptyList(), emptyList(),
            bars = (0 until 13).map { Bar(it * 2.0, .5) },
            parts = listOf(SongPart(0.0, 8.0, 4, 0), SongPart(8.0, 16.0, 4, 1), SongPart(16.0, 24.0, 4, 0)))
        // The first A has notes at 0.5, 1.0 (a chord) and 2.5 s; the second keeps 16.5 (same lane), 17.0 (another lane)
        // and moves the third 0.1 s off.
        val notes = listOf(Note(.5, 0, 0), Note(1.0, 0, 0), Note(1.0, 1, 0), Note(2.5, 2, 0), Note(9.0, 1, 0),
            Note(16.5, 0, 0), Note(17.0, 2, 0), Note(18.6, 2, 0))
        val chart = Chart(26.0, Difficulty.HARD, "0".repeat(64), "fixture", 0, null, listOf(Stage(0, 0.0, 26.0)), notes)
        assertEquals(Metrics.MotifRepeat(3, 2, 1), Metrics.motifRepeats(chart, analysis))
        assertNull(Metrics.motifRepeats(chart, analysis.copy(parts = analysis.parts.take(2))))
    }

    @Test fun `notes on the grid, near it and far from it are told apart`() {
        // Trusted beats every half second from 0 s: sixteenths every 125 ms. One note on the grid, one 10 ms off it (jitter
        // the alignment would move) and one 50 ms off it (between a sixteenth and the next, off the grid on purpose).
        val analysis = AudioAnalysis(10.0, "0".repeat(64), 11025, 120.0, emptyList(), emptyList(),
            tempo = TempoEstimate(120.0, 0.0, 2, .9, false, emptyList()), beats = (0..20).map { Beat(it * .5, 1.0) })
        val notes = listOf(Note(2.0, 0, 1), Note(3.01, 1, 1), Note(4.05, 2, 1))
        val rows = Metrics.song("fixture", mapOf(Difficulty.HARD to chart(Difficulty.HARD, notes)), analysis)
        fun value(metric: String) = rows.single { it.metric == metric }.value
        assertEquals(3.0, value("align_trusted"), 0.0)
        assertEquals(1.0, value("align_on_grid"), 0.0)
        assertEquals(1.0, value("align_near"), 0.0)
        assertEquals(1.0, value("align_off_grid"), 0.0)
        val summary = Metrics.summarize(rows)
        assertEquals(1 / 3.0, summary.single { it.level == "hard" && it.metric == "note times over 25 ms off the beat grid share" }.value, 1e-12)
    }

    private fun chart(difficulty: Difficulty, notes: List<Note>) = Chart(10.0, difficulty, "0".repeat(64), "fixture", 0, null,
        listOf(Stage(0, 0.0, 2.0), Stage(1, 2.0, 10.0)), notes, window = SongWindow(1.0, 9.0))
}
