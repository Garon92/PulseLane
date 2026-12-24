package cz.garon.pulselane.lab

import cz.garon.pulselane.core.AudioAnalyzer
import cz.garon.pulselane.core.DownbeatTracker
import cz.garon.pulselane.core.CanonicalPcm
import cz.garon.pulselane.core.ChartGenerator
import cz.garon.pulselane.core.Difficulty
import cz.garon.pulselane.core.PhraseRoles
import cz.garon.pulselane.core.StrikeRole
import java.nio.file.Files
import java.util.Locale
import java.util.Random
import kotlin.math.*

/**
 * `lab synth` (task 1.6): songs rendered in memory from a seed with exactly known events,
 * so the analyzer and the charts can be scored without listening. Instruments and cases follow the
 * takeover probes (a drum kit with an optional pad and a lead with a 20 or 60 ms attack; one held note
 * with vibrato or tremolo). Nothing is played or written as audio.
 */
internal object Synth {
    const val RATE = CanonicalPcm.RATE

    class Song(val name: String, val pcm: FloatArray, val truth: Map<String, List<Double>>,
               val sustain: ClosedFloatingPointRange<Double>? = null, val release: Double? = null,
               val sections: List<Section> = emptyList(), val downbeats: List<Double> = emptyList(), val bpm: Double? = null,
               val beats: List<Double>? = null)

    data class Section(val name: String, val start: Double, val end: Double)

    data class Row(val case: String, val part: String, val metric: String, val value: Double)

    private const val HIT_SECONDS = .020
    private const val EXTRA_SECONDS = .030

    fun cases(seed: Long = 20261121L): List<Song> = listOf(
        band("drums124", 124.0, 62.0, setOf("kick", "snare", "hat"), pad = false, seed = seed),
        band("drums124_pad", 124.0, 62.0, setOf("kick", "snare", "hat"), pad = true, seed = seed),
        band("band124_lead20", 124.0, 62.0, setOf("kick", "snare", "hat", "lead20"), pad = true, seed = seed),
        band("band124_lead60", 124.0, 62.0, setOf("kick", "snare", "hat", "lead60"), pad = true, seed = seed),
        heldNote("held440"), heldNote("vibrato30", vibratoCents = 30.0), heldNote("vibrato60", vibratoCents = 60.0),
        heldNote("tremolo20", tremoloDepth = .2), heldNote("tremolo40", tremoloDepth = .4),
        structure(seed), swing(seed), tempoRamp(seed),
        bars("bars_band", 118.0, 32, seed), bars("bars_swing", 100.0, 24, seed, swing = true),
        bars("bars_shift", 124.0, 32, seed, shiftAfter = 12), bars("bars_bass", 110.0, 24, seed, chords = false),
        form("form_pop", 104.0, listOf("intro" to 4, "verse" to 8, "chorus" to 8, "verse" to 8, "chorus" to 8, "bridge" to 4, "chorus" to 8), seed),
        form("form_aaba", 92.0, listOf("verse" to 8, "verse" to 8, "bridge" to 8, "verse" to 8), seed),
    )

    fun run(options: Options): Int {
        val name = options.positional.singleOrNull() ?: throw IllegalArgumentException("synth needs one run name")
        val out = RunWriter.prepare(options, name)
        val rows = cases().flatMap { score(it) } + SynthTempo.score()
        Files.write(out.resolve("synth.tsv"), listOf("case\tpart\tmetric\tvalue") +
            rows.map { "${it.case}\t${it.part}\t${it.metric}\t${it.value}" })
        val table = table(rows).map { it.trimEnd() }
        Files.write(out.resolve("synth-summary.txt"), table)
        Files.writeString(out.resolve(RunWriter.MARKER), listOf("status=done", "kind=synth",
            "algorithm=${ChartGenerator.ALGORITHM_VERSION}", "analysis=${AudioAnalyzer.ANALYSIS_VERSION}")
            .joinToString("\n", postfix = "\n"))
        table.forEach(::println)
        return 0
    }

    private fun value(metric: String, rows: List<Row>, case: String) = rows.firstOrNull { it.case == case && it.part == "all" && it.metric == metric }?.value

    /** Recall and timing of every truth layer, false primary onsets, chart notes, and events inside a held note. */
    fun score(song: Song): List<Row> {
        val analysis = AudioAnalyzer.analyze(song.pcm, RATE)
        val rows = mutableListOf<Row>()
        fun add(part: String, metric: String, value: Double) { rows += Row(song.name, part, metric, value) }
        val primary = analysis.onsets.map { it.timeSeconds }.sorted()
        val any = (analysis.onsets + analysis.percussion + analysis.bass + analysis.melody).map { it.timeSeconds }.sorted()
        for ((layer, events) in song.truth) {
            add(layer, "events", events.size.toDouble())
            val errors = events.mapNotNull { nearest(primary, it)?.takeIf { e -> abs(e) <= HIT_SECONDS } }
            add(layer, "primary_recall", errors.size.toDouble() / events.size)
            add(layer, "any_recall", events.count { t -> nearest(any, t)?.let { abs(it) <= HIT_SECONDS } == true }.toDouble() / events.size)
            if (errors.isNotEmpty()) add(layer, "timing_ms", 1000 * errors.average())
        }
        val truth = song.truth.values.flatten().sorted()
        // Task 6.1: the role of the analysis event (primary or percussion) at each drum hit that sounds alone (no other truth
        // event within 30 ms), against the drum played.
        // With the phrase roles (PhraseRoles) of the event's own layer as well.
        val phraseRoles = (PhraseRoles.of(analysis, analysis.onsets).zip(analysis.onsets) + PhraseRoles.of(analysis, analysis.percussion)
            .zip(analysis.percussion)).filter { it.second.sound != null }.sortedBy { it.second.timeSeconds }
        for (layer in listOf("kick", "snare", "hat").filter { it in song.truth }) {
            val matched = song.truth.getValue(layer).filter { t -> truth.count { abs(it - t) <= .030 } == 1 }.mapNotNull { t ->
                phraseRoles.minByOrNull { abs(it.second.timeSeconds - t) }?.takeIf { abs(it.second.timeSeconds - t) <= HIT_SECONDS }
            }
            if (matched.isEmpty()) continue
            add(layer, "role_n", matched.size.toDouble())
            for (role in StrikeRole.entries) {
                add(layer, "role_" + role.name.lowercase(), matched.count { it.second.sound!!.role == role }.toDouble())
                add(layer, "phrase_role_" + role.name.lowercase(), matched.count { it.first == role }.toDouble())
            }
        }
        // Task 4.6: the tempo is the tracked beats' (median interval); published = the trusted typical beat.
        BeatScore.trackedBpm(analysis.beats.map { it.timeSeconds })?.let { add("all", "tempo_bpm", it) }
        analysis.estimatedBpm?.let { add("all", "published_bpm", it) }
        song.bpm?.let { bpm -> add("all", "tempo_correct", if (value("tempo_bpm", rows, song.name)?.let { abs(it / bpm - 1) <= .03 } == true) 1.0 else 0.0) }
        // Task 5.1: bar starts against the known downbeats.
        if (song.downbeats.isNotEmpty()) {
            val bars = DownbeatTracker.track(song.pcm, RATE, analysis).map { it.timeSeconds }
            add("all", "downbeat_f", BeatScore.f(bars, song.downbeats.filter { it < analysis.durationSeconds - .5 }))
        }
        // Task 5.2: the song's parts against the known ones: boundaries within PART_SECONDS, and for every pair of known
        // parts whether "same name" and "same found label" agree (the label of the found part over its middle).
        if (song.sections.size > 1) {
            val parts = analysis.parts
            val found = parts.drop(1).map { it.startSeconds }
            val known = song.sections.drop(1).map { it.start }
            add("all", "part_boundaries", found.size.toDouble())
            add("all", "part_f", partF(found, known))
            val labels = song.sections.map { section -> parts.lastOrNull { it.startSeconds <= (section.start + section.end) / 2 }?.label }
            var agree = 0
            var pairs = 0
            for (i in song.sections.indices) for (j in i + 1 until song.sections.size) {
                pairs++
                if ((song.sections[i].name == song.sections[j].name) == (labels[i] != null && labels[i] == labels[j])) agree++
            }
            add("all", "part_label_agreement", agree.toDouble() / pairs)
        }
        song.beats?.let { known ->
            val tracked = analysis.beats
            val times = tracked.map { it.timeSeconds }
            add("all", "beat_f", BeatScore.f(times, known))
            add("all", "beat_f_any", BeatScore.fAnyLevel(times, known))
            BeatScore.meanErrorMs(times, known)?.let { add("all", "beat_ms", it) }
            if (tracked.isNotEmpty()) add("all", "beat_confident", tracked.count { it.confidence >= Beats.CONFIDENT }.toDouble() / tracked.size)
        }
        add("all", "primary", primary.size.toDouble())
        add("all", "primary_extra", primary.count { t -> nearest(truth, t)?.let { abs(it) > EXTRA_SECONDS } ?: true }.toDouble())
        for (difficulty in Difficulty.values()) {
            val chart = ChartGenerator.generate(analysis, difficulty, 0)
            val level = difficulty.name.lowercase()
            add(level, "notes", chart.notes.size.toDouble())
            val heads = chart.notes.map { it.timeSeconds }.sorted()
            // Which instruments this level plays: truth events with a note head within 20 ms.
            for ((layer, events) in song.truth) {
                add("$level:$layer", "kept", events.count { t -> nearest(heads, t)?.let { abs(it) <= HIT_SECONDS } == true }.toDouble() / events.size)
            }
            if (song.sections.isNotEmpty()) {
                // Stage boundaries against the song's parts, and the two sample-identical choruses against each other.
                val parts = song.sections.drop(1).map { it.start }
                val bar = song.downbeats[1] - song.downbeats[0]
                val starts = chart.stages.drop(1).map { it.startSeconds }
                add(level, "stage_boundaries", starts.size.toDouble())
                add(level, "stage_near_part", starts.count { s -> parts.any { abs(it - s) <= bar } }.toDouble())
                add(level, "stage_on_downbeat", starts.count { s -> song.downbeats.any { abs(it - s) <= .050 } }.toDouble())
                val choruses = song.sections.filter { it.name == "chorus" }
                if (choruses.size == 2) {
                    fun slice(section: Section) = chart.copy(notes = chart.notes.filter { it.timeSeconds >= section.start && it.timeSeconds < section.end })
                    val (timeJaccard, lanes) = Meta.charts(slice(choruses[0]), slice(choruses[1]), choruses[1].start - choruses[0].start)
                    add(level, "chorus_time_j12", timeJaccard)
                    lanes?.let { add(level, "chorus_lanes_same", it) }
                }
            }
            song.sustain?.let { range ->
                add(level, "notes_in_sustain", chart.notes.count { it.timeSeconds in range }.toDouble())
                // Share of the sounding note (onset to release) covered by a hold that starts on its onset.
                val onset = song.truth.getValue("note").single()
                val hold = chart.notes.firstOrNull { it.endTimeSeconds != null && abs(it.timeSeconds - onset) <= HIT_SECONDS }
                val sounding = song.release!! - onset
                add(level, "hold_coverage", hold?.let { (it.endTimeSeconds!! - it.timeSeconds) / sounding } ?: 0.0)
            }
        }
        song.sustain?.let { range ->
            add("sustain", "onsets", analysis.onsets.count { it.timeSeconds in range }.toDouble())
            add("sustain", "percussion", analysis.percussion.count { it.timeSeconds in range }.toDouble())
            add("sustain", "bass", analysis.bass.count { it.timeSeconds in range }.toDouble())
            add("sustain", "melody", analysis.melody.count { it.timeSeconds in range }.toDouble())
            // Task 6.2: how long the analysis hears the held note ring from its onset.
            song.truth["note"]?.firstOrNull()?.let { start ->
                (analysis.onsets + analysis.melody).filter { it.sound != null }.minByOrNull { abs(it.timeSeconds - start) }
                    ?.takeIf { abs(it.timeSeconds - start) <= HIT_SECONDS }?.let { add("sustain", "decay_s", it.sound!!.decaySeconds) }
            }
        }
        return rows
    }

    private const val PART_SECONDS = .100

    /** F-measure of found part boundaries against known ones, each matched at most once within [PART_SECONDS]. */
    fun partF(found: List<Double>, known: List<Double>): Double {
        if (found.isEmpty() || known.isEmpty()) return if (found.isEmpty() && known.isEmpty()) 1.0 else 0.0
        val left = known.toMutableList()
        var matched = 0
        for (time in found) {
            val index = left.indices.minByOrNull { abs(left[it] - time) } ?: break
            if (abs(left[index] - time) <= PART_SECONDS) { matched++; left.removeAt(index) }
        }
        return 2.0 * matched / (found.size + known.size)
    }

    /** Signed distance from [t] to the nearest of [sorted], or null when the list is empty. */
    fun nearest(sorted: List<Double>, t: Double): Double? {
        if (sorted.isEmpty()) return null
        var low = 0
        var high = sorted.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (sorted[mid] < t) low = mid + 1 else high = mid
        }
        return listOfNotNull(sorted.getOrNull(low - 1), sorted.getOrNull(low)).map { it - t }.minBy { abs(it) }
    }

    /**
     * Kick on beats 1 and 3, snare on 2 and 4, hats on every off-beat, from 1 s; optionally a three-tone pad
     * and a lead note three quarters of a beat after every kick, with a 20 or 60 ms attack. Peak 0.8.
     */
    fun band(name: String, bpm: Double, seconds: Double, layers: Set<String>, pad: Boolean, seed: Long): Song {
        val random = Random(seed)
        val beat = 60 / bpm
        val buffer = DoubleArray((seconds * RATE).toInt())
        if (pad) for (i in buffer.indices) {
            val t = i.toDouble() / RATE
            if (t > .5) buffer[i] += .08 * (sin(2 * PI * 110 * t) + sin(2 * PI * 164.8 * t) + sin(2 * PI * 220 * t))
        }
        val beats = generateSequence(0) { it + 1 }.map { 1.0 + it * beat }.takeWhile { it < seconds - 1 }.toList()
        val truth = linkedMapOf<String, List<Double>>()
        if ("kick" in layers) truth["kick"] = beats.filterIndexed { i, _ -> i % 2 == 0 }.onEach { place(buffer, kick(), it, .9) }
        if ("snare" in layers) truth["snare"] = beats.filterIndexed { i, _ -> i % 2 == 1 }.onEach { place(buffer, snare(random), it, .6) }
        if ("hat" in layers) truth["hat"] = beats.map { it + beat / 2 }.onEach { place(buffer, hat(random), it, 1.0) }
        layers.firstOrNull { it.startsWith("lead") }?.let { lead ->
            val attack = lead.removePrefix("lead").toInt() / 1000.0
            val pitches = listOf(440.0, 523.25, 587.33, 659.25, 587.33, 523.25, 440.0, 392.0)
            truth[lead] = beats.filterIndexed { i, _ -> i % 2 == 0 }.map { it + beat * .75 }
                .onEachIndexed { j, t -> place(buffer, leadTone(pitches[j % pitches.size], beat * 1.2, attack), t, .5) }
        }
        val peak = buffer.maxOf { abs(it) }
        return Song(name, FloatArray(buffer.size) { (buffer[it] / peak * .8).toFloat() }, truth, bpm = bpm, beats = beats)
    }

    /** One 8 s note on 440 Hz (six harmonics) from 1 s, with 6 Hz vibrato or tremolo; nothing new happens in 1.3-8.8 s. */
    fun heldNote(name: String, vibratoCents: Double = 0.0, tremoloDepth: Double = 0.0): Song {
        val buffer = DoubleArray(10 * RATE)
        val length = 8 * RATE
        val attack = (.02 * RATE).toInt()
        val release = (.05 * RATE).toInt()
        var phase = 0.0
        for (i in 0 until length) {
            val t = i.toDouble() / RATE
            phase += 2 * PI * 440 * 2.0.pow(vibratoCents / 1200 * sin(2 * PI * 6 * t)) / RATE
            var value = 0.0
            for (h in 1..6) value += sin(h * phase) / h
            val envelope = minOf(1.0, i.toDouble() / attack) * minOf(1.0, (length - i).toDouble() / release)
            val tremolo = 1 - tremoloDepth * .5 * (1 - cos(2 * PI * 6 * t))
            buffer[RATE + i] += .22 * value * envelope * tremolo
        }
        return Song(name, FloatArray(buffer.size) { buffer[it].toFloat() }, mapOf("note" to listOf(1.0)), 1.3..8.8, release = 9.0)
    }

    /**
     * Intro (4 bars), verse (8), chorus (8), verse (8), chorus (8) and outro (4) at 120 BPM from 1 s. Each part has
     * its own instruments and density; the choruses are sample-identical copies, so an ideal mapper charts them
     * alike and puts stage boundaries on the part boundaries. Truth: every hit, the bar downbeats and the parts.
     */
    fun structure(seed: Long): Song {
        val random = Random(seed)
        val beat = .5
        val bar = 4 * beat
        val plan = listOf("intro" to 4, "verse" to 8, "chorus" to 8, "verse" to 8, "chorus" to 8, "outro" to 4)
        val sections = mutableListOf<Section>()
        var at = 1.0
        for ((name, bars) in plan) { sections += Section(name, at, at + bars * bar); at += bars * bar }
        val buffer = DoubleArray(((at + 1.0) * RATE).toInt())
        val truth = linkedMapOf<String, MutableList<Double>>("kick" to mutableListOf(), "snare" to mutableListOf(),
            "hat" to mutableListOf(), "bass" to mutableListOf(), "lead" to mutableListOf())
        fun hit(layer: String, sample: DoubleArray, t: Double, gain: Double) { place(buffer, sample, t, gain); truth.getValue(layer) += t }
        fun pad(from: Double, to: Double, gain: Double, vararg hz: Double) {
            for (i in (from * RATE).toInt() until (to * RATE).toInt()) {
                val t = i.toDouble() / RATE
                buffer[i] += gain * minOf(1.0, (t - from) / .3) * hz.sumOf { sin(2 * PI * it * t) }
            }
        }
        // The chorus is rendered once and added twice.
        val chorus = DoubleArray(((8 * bar + 1.0) * RATE).toInt())
        val chorusHits = mutableListOf<Pair<String, Double>>()
        fun chorusHit(layer: String, sample: DoubleArray, t: Double, gain: Double) { place(chorus, sample, t, gain); chorusHits += layer to t }
        for (b in 0 until 8) for (k in 0 until 4) {
            val t = b * bar + k * beat
            chorusHit("kick", kick(), t, .9)
            if (k % 2 == 1) chorusHit("snare", snare(random), t, .7)
            chorusHit("hat", hat(random), t + beat / 2, .9)
        }
        val motif = listOf(0.0 to 523.25, .5 to 587.33, 1.0 to 659.25, 1.5 to 587.33, 2.5 to 523.25, 3.0 to 440.0, 4.0 to 392.0, 5.5 to 440.0)
        for (pair in 0 until 4) for ((position, hz) in motif) chorusHit("lead", leadTone(hz, .4, .010), pair * 2 * bar + position * beat, .45)
        for (i in 0 until (8 * bar * RATE).toInt()) {
            val t = i.toDouble() / RATE
            chorus[i] += .05 * minOf(1.0, t / .3) * (sin(2 * PI * 261.63 * t) + sin(2 * PI * 329.63 * t) + sin(2 * PI * 392.0 * t))
        }
        for (section in sections) {
            when (section.name) {
                "intro", "outro" -> {
                    pad(section.start, section.end, .04, 220.0, 329.63)
                    for (b in 0 until ((section.end - section.start) / bar).roundToInt()) {
                        val t = section.start + b * bar
                        hit("kick", kick(), t, .5)
                        if (section.name == "outro") hit("lead", leadTone(440.0, .9, .030), t, .3)
                    }
                }
                "verse" -> {
                    pad(section.start, section.end, .04, 220.0, 277.18)
                    val bassline = listOf(55.0, 55.0, 73.42, 65.41)
                    for (b in 0 until 8) for (k in 0 until 4) {
                        val t = section.start + b * bar + k * beat
                        if (k % 2 == 0) {
                            hit("kick", kick(), t, .8)
                            hit("bass", bassTone(bassline[b % 4], .45), t, .6)
                        } else hit("snare", snare(random), t, .45)
                        hit("hat", hat(random), t, .35)
                        hit("hat", hat(random), t + beat / 2, .35)
                        if (k == 0) hit("lead", leadTone(if (b % 2 == 0) 440.0 else 392.0, .9, .030), t, .25)
                    }
                }
                "chorus" -> {
                    place(buffer, chorus, section.start, 1.0)
                    for ((layer, t) in chorusHits) truth.getValue(layer) += section.start + t
                }
            }
        }
        val peak = buffer.maxOf { abs(it) }
        val downbeats = (0..plan.sumOf { it.second }).map { 1.0 + it * bar }
        return Song("structure120", FloatArray(buffer.size) { (buffer[it] / peak * .8).toFloat() },
            truth.mapValues { (_, v) -> v.sorted() }, sections = sections, downbeats = downbeats, bpm = 60 / beat,
            beats = (0 until plan.sumOf { it.second } * 4).map { 1.0 + it * beat })
    }

    /**
     * Task 5.1: bars with known first beats from 1 s: kick on 1 and 3, snare on 2 and 4, eighth hats (the second at two
     * thirds of the beat when [swing]), a bass root on every beat and, when [chords], a pad chord, both changing with the
     * bar (C, G, Am, F). With [shiftAfter] a two-beat bar follows that many bars and moves the bar phase by two beats.
     */
    fun bars(name: String, bpm: Double, bars: Int, seed: Long, swing: Boolean = false, shiftAfter: Int? = null, chords: Boolean = true): Song {
        val random = Random(seed)
        val beat = 60 / bpm
        val buffer = DoubleArray(((2.5 + (bars + 1) * 4 * beat) * RATE).toInt())
        val truth = linkedMapOf<String, MutableList<Double>>("kick" to mutableListOf(), "snare" to mutableListOf(),
            "hat" to mutableListOf(), "bass" to mutableListOf())
        val progression = listOf(listOf(261.63, 329.63, 392.0), listOf(196.0, 246.94, 293.66), listOf(220.0, 261.63, 329.63), listOf(174.61, 220.0, 261.63))
        val roots = listOf(65.41, 98.0, 110.0, 87.31)
        val downbeats = mutableListOf<Double>()
        val beats = mutableListOf<Double>()
        var t = 1.0
        for (b in 0 until bars + if (shiftAfter != null) 1 else 0) {
            val length = if (shiftAfter != null && b == shiftAfter) 2 else 4
            val chord = progression[downbeats.size % 4]
            val root = roots[downbeats.size % 4]
            downbeats += t
            if (chords) {
                val from = (t * RATE).toInt()
                for (i in 0 until (length * beat * RATE).toInt()) {
                    if (from + i !in buffer.indices) break
                    val s = i.toDouble() / RATE
                    buffer[from + i] += .05 * minOf(1.0, s / .03) * exp(-s * .4) * chord.sumOf { sin(2 * PI * it * s) }
                }
            }
            for (k in 0 until length) {
                val at = t + k * beat
                beats += at
                if (k % 2 == 0) { place(buffer, kick(), at, .9); truth.getValue("kick") += at } else { place(buffer, snare(random), at, .6); truth.getValue("snare") += at }
                place(buffer, bassTone(root, beat * .9), at, .35); truth.getValue("bass") += at
                for (offset in listOf(0.0, if (swing) 2 * beat / 3 else beat / 2)) { place(buffer, hat(random), at + offset, .7); truth.getValue("hat") += at + offset }
            }
            t += length * beat
        }
        val peak = buffer.maxOf { abs(it) }
        return Song(name, FloatArray(buffer.size) { (buffer[it] / peak * .8).toFloat() }, truth.mapValues { (_, v) -> v.sorted() },
            downbeats = downbeats, bpm = bpm, beats = beats)
    }

    /**
     * Task 5.2: a song of known parts from 1 s, one chord per bar, each part with its own harmony and arrangement:
     * intro (pad and a kick on the first beat, Am F), verse (kick on 1 and 3, snare on 2 and 4, eighth hats, a bass root
     * on every beat, C G Am F), chorus (kick on every beat, snare on 2 and 4, sixteenth hats, a lead note per beat,
     * F G Em Am), bridge (half time: kick on 1, snare on 3, a held pad, Dm Am Dm G). Repeated parts are played again,
     * not copied, so their noise differs. Truth: every hit, the bar downbeats, the beats and the parts.
     */
    fun form(name: String, bpm: Double, plan: List<Pair<String, Int>>, seed: Long): Song {
        val random = Random(seed)
        val beat = 60 / bpm
        val bar = 4 * beat
        val sections = mutableListOf<Section>()
        var at = 1.0
        for ((part, bars) in plan) { sections += Section(part, at, at + bars * bar); at += bars * bar }
        val buffer = DoubleArray(((at + 1.5) * RATE).toInt())
        val truth = linkedMapOf<String, MutableList<Double>>("kick" to mutableListOf(), "snare" to mutableListOf(),
            "hat" to mutableListOf(), "bass" to mutableListOf(), "lead" to mutableListOf())
        fun hit(layer: String, sample: DoubleArray, t: Double, gain: Double) { place(buffer, sample, t, gain); truth.getValue(layer) += t }
        val c = listOf(261.63, 329.63, 392.0); val g = listOf(196.0, 246.94, 293.66); val am = listOf(220.0, 261.63, 329.63)
        val f = listOf(174.61, 220.0, 261.63); val em = listOf(164.81, 196.0, 246.94); val dm = listOf(146.83, 174.61, 220.0)
        val progressions = mapOf("intro" to listOf(am, f), "verse" to listOf(c, g, am, f), "chorus" to listOf(f, g, em, am), "bridge" to listOf(dm, am, dm, g))
        val downbeats = mutableListOf<Double>()
        val beats = mutableListOf<Double>()
        for (section in sections) {
            val bars = ((section.end - section.start) / bar).roundToInt()
            for (b in 0 until bars) {
                val start = section.start + b * bar
                downbeats += start
                val chord = progressions.getValue(section.name).let { it[b % it.size] }
                val padGain = when (section.name) { "intro", "bridge" -> .05; "chorus" -> .035; else -> .025 }
                val from = (start * RATE).toInt()
                for (i in 0 until (bar * RATE).toInt()) {
                    if (from + i !in buffer.indices) break
                    val s = i.toDouble() / RATE
                    buffer[from + i] += padGain * minOf(1.0, s / .03) * chord.sumOf { sin(2 * PI * it * s) }
                }
                for (k in 0 until 4) {
                    val t = start + k * beat
                    beats += t
                    when (section.name) {
                        "intro" -> if (k == 0) hit("kick", kick(), t, .6)
                        "verse" -> {
                            if (k % 2 == 0) hit("kick", kick(), t, .9) else hit("snare", snare(random), t, .6)
                            hit("bass", bassTone(chord[0] / 4, beat * .9), t, .4)
                            for (offset in listOf(0.0, beat / 2)) hit("hat", hat(random), t + offset, .6)
                        }
                        "chorus" -> {
                            hit("kick", kick(), t, .9)
                            if (k % 2 == 1) hit("snare", snare(random), t, .7)
                            for (q in 0 until 4) hit("hat", hat(random), t + q * beat / 4, .7)
                            hit("lead", leadTone(chord[2] * 2, beat * .8, .010), t, .35)
                        }
                        "bridge" -> {
                            if (k == 0) hit("kick", kick(), t, .8)
                            if (k == 2) hit("snare", snare(random), t, .6)
                        }
                    }
                }
            }
        }
        val peak = buffer.maxOf { abs(it) }
        return Song(name, FloatArray(buffer.size) { (buffer[it] / peak * .8).toFloat() }, truth.mapValues { (_, v) -> v.sorted() },
            sections = sections, downbeats = downbeats, bpm = bpm, beats = beats)
    }

    /** 40 s of kick, snare and hats at 120 BPM with swung eighths: the off-beat hat sits at two thirds of the beat. */
    fun swing(seed: Long): Song {
        val random = Random(seed)
        val beat = .5
        val buffer = DoubleArray(42 * RATE)
        val truth = linkedMapOf<String, MutableList<Double>>("kick" to mutableListOf(), "snare" to mutableListOf(), "hat" to mutableListOf())
        for (k in 0 until 80) {
            val t = 1.0 + k * beat
            if (k % 2 == 0) { place(buffer, kick(), t, .9); truth.getValue("kick") += t } else { place(buffer, snare(random), t, .6); truth.getValue("snare") += t }
            for (offset in listOf(0.0, 2 * beat / 3)) { place(buffer, hat(random), t + offset, 1.0); truth.getValue("hat") += t + offset }
        }
        val peak = buffer.maxOf { abs(it) }
        return Song("swing120", FloatArray(buffer.size) { (buffer[it] / peak * .8).toFloat() }, truth, bpm = 60 / beat,
            beats = (0 until 80).map { 1.0 + it * beat })
    }

    /** Kick, snare and eighth hats while the tempo rises smoothly from 100 to 130 BPM over 60 s. */
    fun tempoRamp(seed: Long): Song {
        val random = Random(seed)
        val buffer = DoubleArray(63 * RATE)
        val truth = linkedMapOf<String, MutableList<Double>>("kick" to mutableListOf(), "snare" to mutableListOf(), "hat" to mutableListOf())
        var t = 1.0
        var k = 0
        while (t < 61.0) {
            val beat = 60.0 / (100.0 + 30.0 * (t - 1.0) / 60.0)
            if (k % 2 == 0) { place(buffer, kick(), t, .9); truth.getValue("kick") += t } else { place(buffer, snare(random), t, .6); truth.getValue("snare") += t }
            place(buffer, hat(random), t + beat / 2, 1.0)
            truth.getValue("hat") += t + beat / 2
            t += beat
            k++
        }
        val peak = buffer.maxOf { abs(it) }
        return Song("ramp100to130", FloatArray(buffer.size) { (buffer[it] / peak * .8).toFloat() }, truth,
            beats = (truth.getValue("kick") + truth.getValue("snare")).sorted())
    }

    fun bassTone(frequency: Double, seconds: Double) = DoubleArray((seconds * RATE).toInt()) { i ->
        val t = i.toDouble() / RATE
        (1..4).sumOf { h -> sin(2 * PI * h * frequency * t) / h } * minOf(1.0, t / .010) * exp(-t / (seconds * .5))
    }

    fun kick(): DoubleArray {
        var phase = 0.0
        return DoubleArray((.18 * RATE).toInt()) { i ->
            val t = i.toDouble() / RATE
            phase += 2 * PI * (50 + 90 * exp(-t / .025)) / RATE
            sin(phase) * exp(-t / .06)
        }
    }

    fun snare(random: Random) = DoubleArray((.16 * RATE).toInt()) { i ->
        val t = i.toDouble() / RATE
        (random.nextGaussian() * .7 + .5 * sin(2 * PI * 190 * t)) * exp(-t / .045)
    }

    fun hat(random: Random): DoubleArray {
        var previous = 0.0
        return DoubleArray((.04 * RATE).toInt()) { i ->
            val noise = random.nextGaussian()
            val highPassed = noise - previous
            previous = noise
            highPassed * exp(-i.toDouble() / RATE / .010) * .35
        }
    }

    fun leadTone(frequency: Double, seconds: Double, attack: Double) = DoubleArray((seconds * RATE).toInt()) { i ->
        val t = i.toDouble() / RATE
        val envelope = minOf(1.0, t / max(attack, 1e-4)) * exp(-t / (seconds * .6))
        (sin(2 * PI * frequency * t) + .4 * sin(2 * PI * 2 * frequency * t) + .2 * sin(2 * PI * 3 * frequency * t)) * envelope * .5
    }

    /** Adds [sample] starting at [time] with fractional-sample placement by linear interpolation. */
    fun place(buffer: DoubleArray, sample: DoubleArray, time: Double, gain: Double) {
        val position = time * RATE
        val start = floor(position).toInt()
        val fraction = position - start
        for (k in 0..sample.size) {
            val index = start + k
            if (index !in buffer.indices) continue
            val current = if (k < sample.size) sample[k] else 0.0
            val before = if (k > 0) sample[k - 1] else 0.0
            buffer[index] += gain * ((1 - fraction) * current + fraction * before)
        }
    }

    fun table(rows: List<Row>): List<String> {
        val lines = mutableListOf<String>()
        fun value(case: String, part: String, metric: String) = rows.firstOrNull { it.case == case && it.part == part && it.metric == metric }?.value
        fun text(v: Double?, pattern: String = "%.2f") = v?.let { pattern.format(Locale.ROOT, it) } ?: "-"
        lines += "truth events within ±20 ms (primary onsets / any layer), mean timing error of primary hits"
        lines += "%-16s %-7s %5s %9s %9s %10s".format("case", "layer", "n", "primary", "any", "timing ms")
        val cases = rows.map { it.case }.distinct().filterNot { it.startsWith("tempo:") }
        for (case in cases) {
            for (layer in rows.filter { it.case == case && it.metric == "events" }.map { it.part }) {
                lines += "%-16s %-7s %5s %9s %9s %10s".format(case, layer, text(value(case, layer, "events"), "%.0f"),
                    text(value(case, layer, "primary_recall")), text(value(case, layer, "any_recall")), text(value(case, layer, "timing_ms"), "%+.1f"))
            }
        }
        lines += ""
        val levels = Difficulty.values().map { it.name.lowercase() }
        lines += "%-16s %9s %7s %13s   %-24s %s".format("case", "primary", "extra", "tempo/trusted", "chart notes e/n/h/x", "inside the held note")
        for (case in cases) {
            val sustain = if (rows.any { it.case == case && it.part == "sustain" }) {
                "onsets ${text(value(case, "sustain", "onsets"), "%.0f")}, melody ${text(value(case, "sustain", "melody"), "%.0f")}, " +
                    "bass ${text(value(case, "sustain", "bass"), "%.0f")}; notes " + levels.joinToString("/") { text(value(case, it, "notes_in_sustain"), "%.0f") } +
                    "; rings ${text(value(case, "sustain", "decay_s"))} s"
            } else ""
            lines += "%-16s %9s %7s %13s   %-24s %s".format(case, text(value(case, "all", "primary"), "%.0f"), text(value(case, "all", "primary_extra"), "%.0f"),
                "${text(value(case, "all", "tempo_bpm"), "%.1f")}/${text(value(case, "all", "published_bpm"), "%.1f")}",
                levels.joinToString("/") { text(value(case, it, "notes"), "%.0f") }, sustain)
        }
        val constant = cases.filter { case -> rows.any { it.case == case && it.metric == "tempo_correct" } }
        if (constant.isNotEmpty()) {
            val wrong = constant.filter { value(it, "all", "tempo_correct") == 0.0 }
            lines += "tempo of the songs with a constant tempo, within 3 %: ${constant.size - wrong.size}/${constant.size} correct" +
                if (wrong.isEmpty()) "" else ", wrong: " + wrong.joinToString(" ") { "$it→${text(value(it, "all", "tempo_bpm"), "%.0f")}" }
        }
        val barred = cases.filter { case -> rows.any { it.case == case && it.metric == "downbeat_f" } }
        if (barred.isNotEmpty()) lines += "bar starts (task 5.1), F at ±35 ms against the known downbeats: " +
            barred.joinToString("  ") { "$it ${text(value(it, "all", "downbeat_f"))}" }
        val parted = cases.filter { case -> rows.any { it.case == case && it.metric == "part_f" } }
        if (parted.isNotEmpty()) lines += "song parts (task 5.2), found boundaries, F at ±0.1 s against the known ones and label agreement over part pairs: " +
            parted.joinToString("  ") { "$it ${text(value(it, "all", "part_boundaries"), "%.0f")} ${text(value(it, "all", "part_f"))} ${text(value(it, "all", "part_label_agreement"))}" }
        val tracked = cases.filter { case -> rows.any { it.case == case && it.metric == "beat_f" } }
        if (tracked.isNotEmpty()) {
            lines += "beats tracked at the estimated tempo: F at ±35 ms true level / any level, mean |error| ms, confident share"
            for (case in tracked) lines += "  %-16s %s / %s  %6s ms  %s".format(case, text(value(case, "all", "beat_f")),
                text(value(case, "all", "beat_f_any")), text(value(case, "all", "beat_ms"), "%.1f"), text(value(case, "all", "beat_confident")))
        }
        // Task 6.1: pooled over the cases, the roles of the analysis events at lone drum hits.
        val drums = listOf("kick", "snare", "hat").filter { drum -> rows.any { it.part == drum && it.metric == "role_n" } }
        if (drums.isNotEmpty()) {
            fun pooled(drum: String, metric: String) = rows.filter { it.part == drum && it.metric == metric }.sumOf { it.value }
            lines += "strike roles (task 6.1) of the events at lone drum hits, pooled: drum, hits, share low / mid / high per event and" +
                " with the phrase roles"
            for (drum in drums) {
                val n = pooled(drum, "role_n")
                lines += "  %-6s %5.0f   %.2f / %.2f / %.2f   %.2f / %.2f / %.2f".format(Locale.ROOT, drum, n, pooled(drum, "role_low") / n,
                    pooled(drum, "role_mid") / n, pooled(drum, "role_high") / n, pooled(drum, "phrase_role_low") / n,
                    pooled(drum, "phrase_role_mid") / n, pooled(drum, "phrase_role_high") / n)
            }
        }
        lines += ""
        lines += "which truth layers each level plays (events with a note head within 20 ms), e/n/h/x"
        for (case in cases) {
            val layers = rows.filter { it.case == case && it.metric == "events" }.map { it.part }
            if (layers.size < 2) continue
            lines += "%-16s ".format(case) + layers.joinToString("  ") { layer ->
                "$layer " + levels.joinToString("/") { text(value(case, "$it:$layer", "kept"), "%.2f") }
            }
        }
        val held = cases.filter { rows.any { r -> r.case == it && r.metric == "hold_coverage" } }
        if (held.isNotEmpty()) {
            lines += ""
            lines += "held 8 s note covered by a hold from its onset, e/n/h/x: " + held.joinToString("; ") { case ->
                "$case " + levels.joinToString("/") { text(value(case, it, "hold_coverage"), "%.2f") }
            }
        }
        val structured = cases.filter { rows.any { r -> r.case == it && r.metric == "stage_boundaries" } }
        for (case in structured) {
            lines += ""
            lines += "$case: stage boundaries within one bar of a part boundary / on a downbeat (±50 ms), e/n/h/x: " +
                levels.joinToString("  ") { "${text(value(case, it, "stage_near_part"), "%.0f")}/${text(value(case, it, "stage_on_downbeat"), "%.0f")} of ${text(value(case, it, "stage_boundaries"), "%.0f")}" }
            lines += "$case: two identical choruses, head-time Jaccard / same lanes, e/n/h/x: " +
                levels.joinToString("  ") { "${text(value(case, it, "chorus_time_j12"))}/${text(value(case, it, "chorus_lanes_same"))}" }
        }
        lines += ""
        lines += SynthTempo.table(rows)
        return lines
    }
}
