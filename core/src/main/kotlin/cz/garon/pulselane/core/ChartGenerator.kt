package cz.garon.pulselane.core

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.*

object ChartGenerator {
    internal const val FIRST_GESTURE_VERSION = "phrase-gestures-v7"
    internal const val THUMB_PHRASES_VERSION = "thumb-phrases-v8"
    internal const val PERCUSSION_VERSION = "percussion-phrases-v9"
    internal const val ACCENT_VERSION = "accent-phrases-v10"
    internal const val BALANCED_VERSION = "balanced-layers-v11"
    internal const val ARTICULATED_VERSION = "articulated-phrases-v12"
    internal const val AUDIBLE_VERSION = "audible-phrases-v13"
    internal const val RHYTHMIC_HANDS_VERSION = "rhythmic-hands-v14"
    internal const val LOCAL_GROOVES_VERSION = "local-grooves-v15"
    internal const val EXPRESSIVE_RUNS_VERSION = "expressive-runs-v16"
    internal const val RESILIENT_VERSION = "resilient-phrases-v17"
    internal const val GROUNDED_BASS_VERSION = "grounded-bass-v18"
    /** Task 4.7: a note time this close to a subdivision of its trusted beat moves onto it. */
    internal const val ALIGN = .025
    internal const val EXPRESSIVE_TIERS_VERSION = "expressive-tiers-v19"
    internal const val CONTENT_SEEDS_VERSION = "content-seeds-v20"
    /** Task 5.2: stage boundaries on the song's parts; the seeds stay those of [CONTENT_SEEDS_VERSION]. */
    internal const val PART_STAGES_VERSION = "part-stages-v21"
    /** Phase 6: gestures and lanes from the music; released with release D. */
    internal const val MUSIC_LANES_VERSION = "music-lanes-v22"
    /** Phase 7: the levels as layers of the music, the lighter always inside the heavier; released with release E. */
    internal const val METRIC_LEVELS_VERSION = "metric-levels-v23"
    /** After release E: bass and melody fill only inside the main music (task 4.4); released with release F. */
    internal const val FILL_SPAN_VERSION = "fill-span-v24"
    /** After release F: a run of half beats is a rhythmic figure at any tempo (LocalRhythm), and Hard and Extreme take bass and
     * melody support up to 4.4 notes per second (PhraseBalance.support); released with release G. */
    internal const val TEMPO_FIGURES_VERSION = "tempo-figures-v25"
    /** After release G: Extreme takes bass and melody support of both layers in a phrase in the busier half of the song,
     * so it plays more than Hard where the music offers more; released with release H. */
    internal const val MIXED_SUPPORT_VERSION = "mixed-support-v26"
    /** After release K: where somebody sings, the notes follow the syllables (SungRhythm); released with release L. */
    internal const val SUNG_PHRASES_VERSION = "sung-phrases-v27"
    /** A new value needs its own row in HoldGame.scoringVersionFor and ScoringVersionsTest (task 2.5). */
    const val ALGORITHM_VERSION = SUNG_PHRASES_VERSION
    /** Task 7.1: a heavier level keeps the attack within this of every note time of the lighter level. */
    internal const val NEST = .03
    /** Task 5.2: what a bar start is worth as a stage boundary: a part start, a phrase start eight or four bars into a part. */
    private const val PART_START = 1.0
    private const val PHRASE_EIGHT = .5
    private const val PHRASE_FOUR = .3
    /**
     * Task 5.4: the highest drive of density in the first stage; it rises to 1 in the last. 0.8 since mapper v24 (0.6 before):
     * with the loudness-independent analysis the lower cap tied Normal's density to the position more than to the music.
     */
    internal const val STAGE_CAP = .8

    /**
     * Task 5.4: what drives the density at [time]: the music's intensity there, capped by the stage's progression; a song
     * too short for an intensity keeps the stage's progression.
     */
    internal fun drive(intensity: MusicIntensity, time: Double, stageProgression: Double): Double =
        intensity.at(time)?.let { min(it, STAGE_CAP + (1 - STAGE_CAP) * stageProgression) } ?: stageProgression
    /** Task 5.2: stages last at least this long where the song allows (60 % of a fifth of a short song). */
    private const val MIN_STAGE_SECONDS = 20.0
    /** Task 5.2: a stage boundary lies within this share of a fifth of the play window from its fifth. */
    private const val REACH = .6

    /** [trace], when given, records why each attack was kept or dropped; the chart is the same without it. */
    /**
     * Task 7.1: a level is built on the one below it (its note times stay), so the lighter levels of the same [variant]
     * are generated first.
     */
    fun generate(analysis: AudioAnalysis, difficulty: Difficulty, variant: Int = 0, trace: GeneratorTrace? = null): Chart {
        validate(analysis)
        require(trace?.isEmpty ?: true) { "Use a new trace for every chart" }
        val audible = analysis.audibleAccents()
        val stages = makeStages(audible)
        val pulse = PhrasePulse(audible)
        var lighter: Chart? = null
        for (level in Difficulty.entries.filter { it < difficulty }) lighter = generate(audible, level, variant, stages, pulse, lighter)
        return generate(audible, difficulty, variant, stages, pulse, lighter, trace)
    }

    fun generateAll(analysis: AudioAnalysis, variants: Map<Difficulty, Int> = emptyMap(),
                    beforeChart: () -> Unit = {}): Map<Difficulty, Chart> {
        validate(analysis)
        val audible = analysis.audibleAccents()
        val stages = makeStages(audible)
        val pulse = PhrasePulse(audible)
        var lighter: Chart? = null
        return Difficulty.entries.associateWith { level ->
            beforeChart()
            val variant = variants[level] ?: 0
            // The level below with this level's variant, so a variant stays one arrangement through the levels.
            val base = if (lighter == null || lighter!!.variant == variant) lighter
                else Difficulty.entries.filter { it < level }.fold(null as Chart?) { below, l -> generate(audible, l, variant, stages, pulse, below) }
            generate(audible, level, variant, stages, pulse, base).also { lighter = it }
        }
    }

    /**
     * For the lab only: why each audible bass and melody event is or is not a support attack on [difficulty] (Hard or Extreme,
     * whose percussion all counts as main; both use the Extreme tier's support): PhraseBalance's gate (see [PhraseBalance.support]), or "outside_main" when it was
     * chosen but lies before the first or after the last main attack. Times are the events' own; the charts do not change.
     */
    fun supportGatesForLab(analysis: AudioAnalysis, difficulty: Difficulty): List<Pair<Double, String>> {
        require(difficulty >= Difficulty.HARD) { "Lower levels take only part of the percussion" }
        val audible = analysis.audibleAccents()
        val primary = (audible.onsets + audible.percussion).sortedBy { it.timeSeconds }
        val span = primary.firstOrNull()?.timeSeconds?.let { it..primary.last().timeSeconds }
        val gates = mutableListOf<Pair<Double, String>>()
        PhraseBalance.support(audible, LevelProfile.tierOf(difficulty), primary, { event, gate ->
            gates += event.timeSeconds to (if (gate == "selected" && span != null && event.timeSeconds !in span) "outside_main" else gate)
        }, bothLayers = mixesLayers(difficulty, MusicIntensity.of(audible)))
        return gates
    }

    /** One bass or melody event the support step weighed, for the lab: its strength, the gate it met, the music's intensity there. */
    data class LabSupport(val timeSeconds: Double, val strength: Double, val gate: String, val intensity: Double?)

    /** Lab only (chapter 4, identical stretches): every event [supportGatesForLab] reports, with strength and intensity. Charts do not change. */
    fun supportEventsForLab(analysis: AudioAnalysis, difficulty: Difficulty): List<LabSupport> {
        require(difficulty >= Difficulty.HARD) { "Lower levels take only part of the percussion" }
        val audible = analysis.audibleAccents()
        val primary = (audible.onsets + audible.percussion).sortedBy { it.timeSeconds }
        val intensity = MusicIntensity.of(audible)
        val events = mutableListOf<LabSupport>()
        PhraseBalance.support(audible, LevelProfile.tierOf(difficulty), primary, { event, gate ->
            events += LabSupport(event.timeSeconds, event.strength, gate, intensity.at(event.timeSeconds))
        }, bothLayers = mixesLayers(difficulty, intensity))
        return events
    }

    /**
     * Where a level's phrase may take both bass and melody as support: Extreme in the busier half of the song (music
     * intensity at least [MIXED_SUPPORT_INTENSITY]), so it can play more than Hard where the music offers more, while quiet
     * passages and endings keep one layer.
     */
    private fun mixesLayers(level: Difficulty, intensity: MusicIntensity): (Double) -> Boolean =
        if (level != Difficulty.EXTREME) { _ -> false } else { time -> (intensity.at(time) ?: 0.0) >= MIXED_SUPPORT_INTENSITY }

    private const val MIXED_SUPPORT_INTENSITY = .5

    private fun validate(analysis: AudioAnalysis) {
        require(analysis.durationSeconds.isFinite() && analysis.durationSeconds >= 0)
        require(analysis.fingerprint.matches(Regex("[a-f0-9]{64}"))) { "Expected SHA-256 PCM fingerprint" }
    }

    /**
     * One chart in six steps (task 4.0): the attacks to consider, their scoring as candidates, the spacing
     * selection, lanes and double hits, holds and swipes, and the two-thumb playability pass.
     */
    private fun generate(analysis: AudioAnalysis, requestedDifficulty: Difficulty, variant: Int, stages: List<Stage>, pulse: PhrasePulse,
                         lighter: Chart?, trace: GeneratorTrace? = null): Chart {
        val profile = LevelProfile.of(requestedDifficulty)
        // Task 4.8: one seed for every level, and draws keyed by an attack's time (see drawKey), so one attack more
        // or less does not reshuffle the rest and the same attack draws the same on every level.
        val noteSeed = seed("${analysis.fingerprint}|$CONTENT_SEEDS_VERSION|pattern|$variant")
        val intensity = MusicIntensity.of(analysis)
        val sung = SungRhythm(analysis)
        val attacks = attacks(analysis, profile, stages, intensity, sung, lighter)
        val candidates = nest(candidates(analysis, profile, stages, pulse, attacks, trace, intensity, sung), lighter)
        val selection = select(candidates, analysis, profile, stages.size)
        val choreographed = lanesAndChords(selection.selected, analysis, profile, variant, stages.size)
        // Task 4.7: before the gestures, so hold ends are measured from the aligned heads.
        val moves = alignments(choreographed, analysis, stages, ChartInvariants.minimumGap(profile.tier.ordinal), TwoThumbs.recovery(profile.tier))
        val arranged = if (moves.isEmpty()) choreographed else choreographed.map { note -> moves[note.timeSeconds]?.let { note.copy(timeSeconds = it) } ?: note }
        // Task 4.6: holds end on the song's own tracked beats, not on the raster of an assumed or clamped tempo.
        val grid = BeatGrid.of(analysis)
        // Notes added after the selection keep the shortest spacing the level's own selection keeps, not just the
        // playability floor of the next level (release C: Easy pairs 140-200 ms apart that the selection never makes).
        val addedGap = max(profile.burstGap, ChartInvariants.minimumGap(profile.tier.ordinal))
        // Task 5.3: a repeated part plays the note times and lanes of its first occurrence; the two-thumb pass below still repairs.
        val motif = MotifMemory.apply(arranged, analysis, candidates.map { it.time }, addedGap, stages, profile.chordFromStage, sung)
        // Task 5.4: rests belong at the ends of phrases; an audible rest in the middle of one gets a note on an attack.
        // The level the player chose: the profile's tier is one level up (travel and recovery).
        val rests = PhraseRests.fill(motif.notes, candidates.map { it.time to it.strength }, analysis, profile.level == Difficulty.EASY,
            addedGap, stages)
        // Task 5.5: the music never runs on for 2 s without a note where two layers hear something together.
        val holes = HoleFill.apply(rests.notes, analysis, easy = profile.level == Difficulty.EASY, percussion = profile.level >= Difficulty.HARD,
            addedGap, stages)
        // Task 6.6: the planner lays out the lanes of all heads once more, keeping the motif's lanes, now that the motif,
        // the rests and the holes have their notes.
        // Task 4.7: the notes the motif, the rests and the holes added sit on their measured times; they move onto the grid
        // like the selected ones did, before the gestures measure hold ends from them.
        val lateMoves = alignments(holes.notes, analysis, stages, ChartInvariants.minimumGap(profile.tier.ordinal), TwoThumbs.recovery(profile.tier))
        val aligned = if (lateMoves.isEmpty()) holes.notes else holes.notes.map { note -> lateMoves[note.timeSeconds]?.let { note.copy(timeSeconds = it) } ?: note }
        val motifTimes = if (lateMoves.isEmpty()) motif.motif else motif.motif.mapTo(hashSetOf()) { lateMoves[it] ?: it }
        val planned = replan(aligned, analysis, profile, variant, motifTimes)
        val gestured = MotifMemory.finish(gestures(planned, analysis, profile, noteSeed, stages, grid), analysis,
            if (profile.level <= Difficulty.NORMAL) SWIPE_ROOM_SAME_LANE else SWIPE_ROOM)
        // Task 5.4: after a long rest the music comes back with a strong note on a beat, played as a plain tap.
        val entry = RestEntry.apply(gestured, candidates.map { it.time to it.strength }, analysis.beats.map { it.timeSeconds },
            addedGap, stages)
        // Task 6.6: the lanes once more, now that the holds are known: a hold keeps its thumb and its lane while it lasts.
        val finalNotes = playable(holdPlan(entry.notes, analysis, profile, variant, motifTimes, grid), profile, stages, grid)
        if (trace != null) traceSelection(trace, candidates, selection, finalNotes, composed(moves, lateMoves, candidates), motif, entry, rests,
            holes, lateMoves)
        // Dense Extreme runs must not silently accelerate the track through chartPace.
        val pace = if (profile.expert) requireNotNull(lighter?.takeIf { it.difficulty == Difficulty.HARD } ?: generate(analysis, Difficulty.HARD, variant, stages, pulse,
            Difficulty.entries.filter { it < Difficulty.HARD }.fold(null as Chart?) { below, l -> generate(analysis, l, variant, stages, pulse, below) })).scrollPace!!
            else NoteTravel.chartPace(finalNotes)
        return Chart(analysis.durationSeconds, requestedDifficulty, analysis.fingerprint,
            ALGORITHM_VERSION, variant, BeatTrust.chartBpm(analysis), stages, finalNotes, analysis.window, pace)
    }

    /** Step 1 input: every attack by time, with the percussion and support sets the scoring tells apart. */
    private class Attacks(val all: List<Onset>, val secondary: Set<Onset>, val support: Set<Onset>)

    /** Step 1: primary onsets, the profile's percussion subdivisions and supporting bass and melody attacks. */
    private fun attacks(analysis: AudioAnalysis, profile: LevelProfile, stages: List<Stage>, intensity: MusicIntensity,
                        sung: SungRhythm, lighter: Chart?): Attacks {
        val secondary = when (profile.percussion) {
            LevelProfile.Percussion.ALL -> analysis.percussion.toHashSet()
            LevelProfile.Percussion.LATE_STRONG -> analysis.percussion.filterTo(hashSetOf()) {
                it.timeSeconds >= (stages.getOrNull(stages.size / 2)?.startSeconds ?: 0.0) && it.strength >= .22
            }
            LevelProfile.Percussion.NONE -> emptySet()
        }
        val primary = (analysis.onsets + secondary).sortedBy { it.timeSeconds }
        // Task 4.4: bass and melody fill the main music, so they neither lead into its first attack nor trail after its last;
        // a song without main attacks has only them.
        val span = primary.firstOrNull()?.timeSeconds?.let { it..primary.last().timeSeconds }
        val chosen = PhraseBalance.support(analysis, profile.tier, primary, bothLayers = mixesLayers(profile.level, intensity))
        // Mapper v27: a sure syllable that no attack lies on is one of its own.
        val support = (chosen + sung.missing(primary + chosen, analysis.bass + analysis.melody, analysis.percussion,
            lighter?.notes.orEmpty().map { it.timeSeconds }))
            .filterTo(hashSetOf()) { span == null || it.timeSeconds in span }
        return Attacks((primary + support).sortedBy { it.timeSeconds }, secondary, support)
    }

    /** Step 2: each attack scored against its neighbours as a candidate, or dropped by an accent rule. */
    private fun candidates(analysis: AudioAnalysis, profile: LevelProfile, stages: List<Stage>, pulse: PhrasePulse,
                           attackSet: Attacks, trace: GeneratorTrace?, intensity: MusicIntensity, sung: SungRhythm): List<Candidate> {
        val attacks = attackSet.all
        val secondary = attackSet.secondary
        val support = attackSet.support
        val tier = profile.tier
        val baseDensity = profile.baseDensity
        val minimumGap = profile.minimumGap
        val burstGap = profile.burstGap
        val minimumAccent = profile.minimumAccent
        val candidates = mutableListOf<Candidate>()
        // Task 7.1: the metric layer of each candidate, for the pool below.
        val places = mutableListOf<MetricLayers.Place>()
        val grid = BeatGrid.of(analysis, duple = 4, triple = 6)
        val localRhythm = LocalRhythm(attacks, secondary) { BeatTrust.beatAt(analysis, it) }
        // Only for the trace: the layer each attack came from (primary onsets first).
        val layers = if (trace == null) emptyMap() else HashMap<Onset, String>().apply {
            for ((name, events) in listOf("onset" to analysis.onsets, "percussion" to analysis.percussion,
                "bass" to analysis.bass, "melody" to analysis.melody)) for (event in events) putIfAbsent(event, name)
        }
        // Support attacks are bass or melody events with a rescaled strength, so they are found by time.
        val supportLayers = if (trace == null) emptyMap() else HashMap<Double, String>().apply {
            for ((name, events) in listOf("bass" to analysis.bass, "melody" to analysis.melody))
                for (event in events) putIfAbsent(event.timeSeconds, name)
        }
        fun decide(index: Int, onset: Onset, time: Double, rule: GeneratorTrace.Rule, salience: Double? = null,
                   value: Double? = null, threshold: Double? = null) {
            trace?.decide(index, GeneratorTrace.Decision(time, layers[onset] ?: supportLayers[onset.timeSeconds] ?: "support",
                onset.strength, rule, salience, value, threshold))
        }
        for ((index, onset) in attacks.withIndex()) {
            if (!onset.timeSeconds.isFinite() || onset.timeSeconds < 0 || onset.timeSeconds >= analysis.durationSeconds) {
                decide(index, onset, onset.timeSeconds, GeneratorTrace.Rule.OUTSIDE_SONG); continue
            }
            val time = round(onset.timeSeconds * 1000) / 1000
            if (time >= analysis.durationSeconds) { decide(index, onset, time, GeneratorTrace.Rule.OUTSIDE_SONG); continue }
            val stage = stages.lastOrNull { time >= it.startSeconds }
                ?: run { decide(index, onset, time, GeneratorTrace.Rule.OUTSIDE_SONG); null } ?: continue
            val stageProgression = if (stages.size == 1) 1.0 else stage.index.toDouble() / (stages.size - 1)
            // Task 5.4: the music's intensity drives the density (pool, spacing, accent floor, phrase budget, double
            // hits); the stage only caps it, so the opening stays gentle.
            val progression = drive(intensity, time, stageProgression)
            val subdivision = onset in secondary
            val density = (baseDensity + progression * .18).coerceAtMost(1.0)
            // Local accent contrast preserves strong attacks even inside a quiet verse.
            // Consecutive short intervals describe a fill; a lone close pair does not.
            var peak = 0.0
            var primaryPeak = 0.0
            var nearby = 0
            // Task 4.8: a primary attack's accent and the primary peak count primary attacks only; the rescaled
            // strengths of bass and melody support do not belong on that scale.
            val supporting = onset in support
            for (i in (index - 8).coerceAtLeast(0)..(index + 8).coerceAtMost(attacks.lastIndex)) {
                val neighbour = attacks[i]
                if (abs(neighbour.timeSeconds - time) > 1.25 || !neighbour.strength.isFinite()) continue
                nearby++
                val upper = neighbour in secondary
                val neighbourSupports = neighbour in support
                if (upper == subdivision && (supporting || !neighbourSupports)) peak = max(peak, neighbour.strength)
                if (!upper && !neighbourSupports) primaryPeak = max(primaryPeak, neighbour.strength)
            }
            val accent = if (peak > 0) onset.strength / peak else 0.0
            val rhythm = localRhythm.at(index)
            // Task 4.6: the trusted local beat (BeatTrust), one rule for every reader of the tempo.
            val beat = BeatTrust.beatAt(analysis, time)
            val onPulse = BeatTrust.onPulse(analysis, time)
            // A figure may consistently sit off the estimated grid (swing, syncopation).
            // Look for the same layer at that relative time one beat earlier or later.
            val globalRepeat = if (beat != null && nearby >= 5) {
                fun echoed(target: Double): Boolean {
                    val start = attacks.binarySearchBy(target - .032) { it.timeSeconds }
                    var k = if (start < 0) -start-1 else start
                    while (k < attacks.size && attacks[k].timeSeconds <= target + .032) {
                        val other = attacks[k++]
                        if ((other in secondary) == subdivision && other.strength >= onset.strength * .40) return true
                    }
                    return false
                }
                echoed(time-beat) || echoed(time+beat)
            } else false
            // Mapper v27: how sure it is that a syllable starts here; it confirms a weak attack like a repeated rhythm does.
            val syllable = sung.at(time)
            val confirmed = sung.starts(syllable)
            val rhythmSupported = globalRepeat || rhythm.recurring || rhythm.run || confirmed
            if (beat != null && nearby >= 6 && !onPulse && !rhythmSupported) {
                val unconfirmedFloor = profile.unconfirmedFloor
                if (accent < unconfirmedFloor && !onset.recurringStrike) {
                    decide(index, onset, time, GeneratorTrace.Rule.OFF_GRID_WEAK, value = accent, threshold = unconfirmedFloor); continue
                }
            }
            val neighbours = (index - 2).coerceAtLeast(0)..(index + 2).coerceAtMost(attacks.lastIndex)
            val figureAccent = accent * LocalRhythm.articulation(onset)
            val fill = (rhythm.run && accent >= profile.runFillAccent) ||
                (rhythm.figure && figureAccent >= profile.figureFillAccent)
            val openingRoom = profile.openingRoom * (1.0 - stageProgression)
            // Keep isolated accents. In continuously busy music, reserve more space for the main pulse; on Extreme that room
            // closes with the intensity for a clear or rhythmically supported attack, an ornament between the notes of Hard
            // (task 7.1), while weak texture keeps it.
            val ornament = accent >= profile.unconfirmedFloor || rhythmSupported
            val phraseGap = if (nearby < 5) minimumGap
                else profile.ornamentRoom?.takeIf { ornament }?.let { minimumGap + (profile.busyGap - minimumGap) * it * (1 - progression) }
                    ?: profile.busyGap
            val gap = if (fill) burstGap * (1.13 - .13 * progression) + openingRoom
                else phraseGap * (1.25 - .25 * progression)
            val cutoff = minimumAccent * (1.12 - .24 * progression) * (if (onPulse) .76 else 1.12)
            if (neighbours.count() >= 4 && accent < cutoff && onset.definition != 1.0 && !confirmed) {
                decide(index, onset, time, GeneratorTrace.Rule.WEAK_IN_BUSY_PHRASE, value = accent, threshold = cutoff); continue
            }
            // Upper-band flux is normalized independently. A bright hat alone must not
            // outweigh the main musical accents of this phrase in the spacing selector.
            val weight = if (onset in support) onset.strength * .63 else if (subdivision) min(onset.strength, primaryPeak * .8) else onset.strength
            val supportedWeight = if (onset.recurringStrike) weight * 1.22 else weight
            // Local cell evidence opens playable spacing; it is not a second
            // loudness bonus that should displace a nearby stronger articulation.
            val salience = supportedWeight * pulse.weight(onset, tier, rhythmSupported) * (if (onPulse) 1.16 else 1.0) *
                (if (globalRepeat) 1.22 else 1.0) * sung.weight(syllable)
            candidates += Candidate(index, time, salience, stage, progression, gap, density, pooled = false)
            // Mapper v27: where somebody sings, the lighter levels take the syllables before the beats inside a held one.
            val layer = MetricLayers.layer(MetricLayers.place(grid, analysis, time), globalRepeat || rhythm.recurring || onset.recurringStrike)
            val strong = fill || accent >= .77
            places += MetricLayers.Place(time, salience, density, when {
                layer == null -> null
                sung.starts(syllable) -> max(0, layer - 1)
                sung.held(syllable) -> min(3, layer + 1)
                else -> layer
            }, always = strong && (onPulse || !sung.held(syllable)))
            decide(index, onset, time, GeneratorTrace.Rule.SPACING, salience = salience)
        }
        val pooled = MetricLayers.pool(places, profile.level, PhraseBalance.EFFORT_WINDOW)
        return candidates.mapIndexed { k, candidate -> if (pooled[k]) candidate.copy(pooled = true) else candidate }
    }

    /** Step 3 result: the metric pool, the spacing selection from it and what the effort limit left. */
    private class Selection(val pool: List<Candidate>, val chosen: List<Candidate>, val selected: List<Candidate>)

    /**
     * Task 7.1: the candidate nearest to each note time of the [lighter] level (within [NEST]) is forced: it is in the pool,
     * the spacing selection takes it and the effort limit keeps it, so the lighter level stays inside this one.
     */
    private fun nest(candidates: List<Candidate>, lighter: Chart?): List<Candidate> {
        if (lighter == null || candidates.isEmpty()) return candidates
        val times = candidates.map { it.time }.toDoubleArray()
        val forced = HashSet<Int>()
        for (t in lighter.notes.map { it.timeSeconds }.distinct()) {
            var low = 0
            var high = times.size
            while (low < high) { val mid = (low + high) ushr 1; if (times[mid] < t) low = mid + 1 else high = mid }
            val nearest = listOf(low - 1, low).filter { it in times.indices }.minByOrNull { kotlin.math.abs(times[it] - t) } ?: continue
            if (kotlin.math.abs(times[nearest] - t) <= NEST + 1e-9) forced += nearest
        }
        return candidates.mapIndexed { k, c -> if (k in forced) c.copy(forced = true) else c }
    }

    /** Step 3: the metric pool ([MetricLayers]), the spacing selection and the phrase effort limit. */
    private fun select(candidates: List<Candidate>, analysis: AudioAnalysis, profile: LevelProfile, stages: Int): Selection {
        val (pool, chosen) = selectWithPool(candidates)
        return Selection(pool, chosen, PhraseBalance.limit(chosen, analysis, profile, stages))
    }

    /**
     * Step 4: a double hit where the music asks for one ([ChordPlaces], task 6.4) and the phrase budget leaves room, and
     * the lanes and thumbs of every selected attack planned at once ([LanePlanner], task 6.6) from the lane the music asks
     * for ([MusicLanes], task 6.5, arranged by the [variant]).
     */
    private fun lanesAndChords(selected: List<Candidate>, analysis: AudioAnalysis, profile: LevelProfile, variant: Int,
                               stages: Int): List<Note> {
        val desire = MusicLanes.desire(selected.map { it.time }, analysis, variant)
        val window = PhraseBalance.EFFORT_WINDOW
        val chordSlots = selected.groupBy { (it.time / window).toInt() }.mapValues { (phrase, group) ->
            PhraseBalance.budget(analysis, window, phrase, profile.level, group.first().stage.index, stages) - group.size
        }.toMutableMap()
        val chordTimes = ChordPlaces.of(selected.map { ChordPlaces.Place(it.time, it.strength, it.stage.index, it.progression) }, analysis,
            profile.chordShare, profile.chordFromStage, profile.chordRoom, chordSlots) { (it / window).toInt() }
        val events = selected.mapIndexed { index, candidate ->
            val time = candidate.time
            val phrase = (time / window).toInt()
            val slots = chordSlots.getValue(phrase)
            val chord = time in chordTimes && slots > 0
            if (chord) chordSlots[phrase] = slots - 1
            val lane = desire.lanes[index]
            LanePlanner.Event(time, lane, desire.weights[index], desire.avoid[index], chord, (lane + 1 + (drawKey(time) % 2).toInt()) % 3)
        }
        val lanes = LanePlanner.plan(events, TwoThumbs.recovery(profile.tier))
        return selected.indices.flatMap { index -> lanes[index].sorted().map { Note(selected[index].time, it, selected[index].stage.index) } }
    }

    /**
     * Task 6.6: the lanes of all [heads] planned again ([LanePlanner]): a head whose lane comes from the motif ([motif]) asks
     * for that lane with [MOTIF_WEIGHT], the others for the music's lane ([MusicLanes]); a double hit asks for its pair.
     */
    private fun replan(heads: List<Note>, analysis: AudioAnalysis, profile: LevelProfile, variant: Int, motif: Set<Double>): List<Note> {
        val groups = heads.groupBy { it.timeSeconds }.toSortedMap()
        val times = groups.keys.toList()
        val desire = MusicLanes.desire(times, analysis, variant)
        val events = times.mapIndexed { index, time ->
            val lanes = groups.getValue(time).map { it.lane }.sorted()
            val chord = lanes.size == 2
            when {
                time in motif -> LanePlanner.Event(time, lanes[0], MOTIF_WEIGHT, desire.avoid[index], chord, lanes.getOrElse(1) { -1 })
                chord -> LanePlanner.Event(time, lanes[0], desire.weights[index], desire.avoid[index], true, lanes[1])
                else -> LanePlanner.Event(time, desire.lanes[index], desire.weights[index], desire.avoid[index])
            }
        }
        val planned = LanePlanner.plan(events, TwoThumbs.recovery(profile.tier))
        return times.indices.flatMap { index ->
            val first = groups.getValue(times[index]).first()
            planned[index].sorted().map { lane -> first.copy(lane = lane) }
        }
    }

    /**
     * Task 6.6: the lanes of all heads with their gestures planned once more ([LanePlanner]), each asking for the lane it
     * has (a motif head with [MOTIF_WEIGHT], the others with their voice's weight), and each hold keeping its thumb and its
     * lane until it ends. A double hit whose note holds is planned as a double hit; the hold pass after this keeps it.
     */
    private fun holdPlan(notes: List<Note>, analysis: AudioAnalysis, profile: LevelProfile, variant: Int, motif: Set<Double>, grid: BeatGrid?): List<Note> {
        val sorted = notes.sortedWith(compareBy<Note> { it.timeSeconds }.thenBy { it.lane })
        val groups = sorted.groupBy { it.timeSeconds }.toSortedMap()
        val times = groups.keys.toList()
        if (groups.values.none { group -> group.size == 1 && group[0].endTimeSeconds != null }) return notes
        val desire = MusicLanes.desire(times, analysis, variant)
        val firstIndex = HashMap<Double, Int>().apply { sorted.forEachIndexed { k, note -> putIfAbsent(note.timeSeconds, k) } }
        val events = times.mapIndexed { index, time ->
            val group = groups.getValue(time)
            val weight = if (time in motif) MOTIF_WEIGHT else desire.weights[index]
            if (group.size == 2) LanePlanner.Event(time, group[0].lane, weight, chord = true, second = group[1].lane)
            else {
                // The end the hold pass will give it: a hold too short after that plans as a tap.
                val end = if (group[0].endTimeSeconds == null) Double.NaN
                    else HoldArrangement.end(sorted, firstIndex.getValue(time), profile.tier, grid).takeIf { it - time >= TwoThumbs.MIN_HOLD_SECONDS } ?: Double.NaN
                LanePlanner.Event(time, group[0].lane, weight, holdEnd = end)
            }
        }
        val planned = LanePlanner.plan(events, TwoThumbs.recovery(profile.tier), balance = false)
        return times.indices.flatMap { index ->
            val group = groups.getValue(times[index])
            val lanes = planned[index].sorted()
            if (lanes.size == group.size) group.zip(lanes).map { (note, lane) -> note.copy(lane = lane) }
            else listOf((group.firstOrNull { it.endTimeSeconds != null || it.swipe != null } ?: group[0]).copy(lane = lanes[0]))
        }
    }

    /**
     * Step 5: some heads become holds or swipes. Task 6.2: a hold only on a held tone ([HeldTones]), every one the level's
     * gesture spacing and the double-hit rules allow, ending where the tone stops ringing, aligned to the song's beats,
     * before the next note in its lane and inside the play window; it may be longer than the 1.25 s of the older rule (at
     * most [OnsetSound.MAX_DECAY]). A held tone that cannot be held stays a tap. Then task 6.3: swipes where the music
     * asks for one ([SwipePlaces]), at the level's gesture spacing from every earlier hold or swipe, with room after
     * them: [SWIPE_ROOM] s to the next note, [SWIPE_ROOM_SAME_LANE] s to one in the same lane on Easy and Normal.
     */
    private fun gestures(notes: List<Note>, analysis: AudioAnalysis, profile: LevelProfile, seed: Long, stages: List<Stage>,
                         grid: BeatGrid?): List<Note> {
        val rest = profile.gestureRest
        val held = HeldTones.of(analysis)
        fun cooldown(n: Note) = rest * (1.35 - .50 * n.stage.toDouble() / max(1, stages.lastIndex))
        fun paired(i: Int) = notes.getOrNull(i - 1)?.timeSeconds == notes[i].timeSeconds || notes.getOrNull(i + 1)?.timeSeconds == notes[i].timeSeconds
        val tails = DoubleArray(notes.size) { Double.NaN }
        val heldTone = BooleanArray(notes.size)
        var lastHold = Double.NEGATIVE_INFINITY
        for ((i, n) in notes.withIndex()) {
            val time = n.timeSeconds
            val ring = held.ringAt(time) ?: continue
            heldTone[i] = true
            val firstAfter = i + if (notes.getOrNull(i + 1)?.timeSeconds == time) 2 else 1
            val next = notes.getOrNull(firstAfter)?.timeSeconds ?: analysis.durationSeconds
            if (time - lastHold < cooldown(n) || paired(i) && (n.lane != 1 || !profile.pairedGestures) || next - time < .24) continue
            // The last stage runs to the end of the file, so the play window ends a hold there.
            val limit = minOf(stages[n.stage].endSeconds, analysis.window?.end ?: Double.MAX_VALUE, time + ring)
            var stop = limit
            var j = firstAfter
            while (j < notes.size && notes[j].timeSeconds < limit) {
                val other = notes[j]
                if (other.lane == n.lane || notes.getOrNull(j + 1)?.timeSeconds == other.timeSeconds) {
                    stop = other.timeSeconds - .10
                    break
                }
                j++
            }
            val tail = BeatGrid.holdEnd(grid, stop)
            if (tail - time < TwoThumbs.MIN_HOLD_SECONDS) continue
            tails[i] = tail
            lastHold = tail
        }
        val places = SwipePlaces.of(notes, analysis, profile.level) { !heldTone[it] }
        val sameLaneRoom = if (profile.level <= Difficulty.NORMAL) SWIPE_ROOM_SAME_LANE else SWIPE_ROOM
        var lastSpecial = Double.NEGATIVE_INFINITY
        return notes.mapIndexed { i, n ->
            val time = n.timeSeconds
            if (!tails[i].isNaN()) {
                lastSpecial = max(lastSpecial, tails[i])
                return@mapIndexed n.copy(endTimeSeconds = tails[i])
            }
            val way = places[i]
            if (heldTone[i] || way == null || time - lastSpecial < cooldown(n)) return@mapIndexed n
            val previous = notes.getOrNull(i - 1)?.timeSeconds ?: -1.0
            val next = notes.getOrNull(i + 1)
            val sameLane = notes.drop(i + 1).firstOrNull { it.lane == n.lane }?.timeSeconds ?: Double.POSITIVE_INFINITY
            if (time - previous < .19 || next != null && next.timeSeconds - time < SWIPE_ROOM - 1e-9 ||
                sameLane - time < sameLaneRoom - 1e-9) return@mapIndexed n
            lastSpecial = time
            n.copy(swipe = way)
        }
    }

    /** Task 6.3: room after a swipe to the next note, and to the next one in the same lane on Easy and Normal. */
    private const val SWIPE_ROOM = .25
    private const val SWIPE_ROOM_SAME_LANE = .35

    /** Step 6: holds fitted to the hands, then every head given to a free thumb (two-thumb playability). */
    private fun playable(notes: List<Note>, profile: LevelProfile, stages: List<Stage>, grid: BeatGrid?): List<Note> =
        ThumbRecovery.arrange(HoldArrangement.arrange(notes, profile.tier, stages, grid), profile.tier, grid)

    // Internal domain input keeps the production density policy directly testable.
    // generate supplies canonical times, original unique indices and valid g/p.
    internal data class Candidate(
        val index: Int,
        val time: Double,
        val strength: Double,
        val stage: Stage,
        val progression: Double,
        val gap: Double,
        val density: Double,
        /** Task 7.1: in the level's metric pool ([MetricLayers]). */
        val pooled: Boolean,
        /** Task 7.1: a note time of the lighter level, which this level keeps. */
        val forced: Boolean = false,
    ) {
        val priorityStrength: Double
            get() = if (strength.isFinite() && strength > 0.0) strength else 0.0
    }

    internal fun selectWithDensityCoverage(candidates: List<Candidate>): List<Candidate> = selectWithPool(candidates).second

    /** The pool (the metric layers plus the coverage skeleton) and the spacing selection from it. */
    private fun selectWithPool(candidates: List<Candidate>): Pair<List<Candidate>, List<Candidate>> {
        // G = g / p uses existing density and minimum gap, with no new cutoff.
        // The skeleton adds candidates; it does not lock its winners or move them.
        val skeletonIndices = selectCompatible(candidates, coverageSpacing = true)
            .mapTo(mutableSetOf()) { it.index }
        val pool = candidates.filter { it.pooled || it.forced || it.index in skeletonIndices }
        return pool to selectCompatible(pool)
    }

    /** Task 1.14: the fate of every candidate after selection, the effort limit and the hand arrangement. */
    /** Where each candidate's time ended after both alignments (task 4.7), for the trace. */
    private fun composed(first: Map<Double, Double>, late: Map<Double, Double>, candidates: List<Candidate>): Map<Double, Double> {
        if (late.isEmpty()) return first
        val out = HashMap(first)
        for (candidate in candidates) {
            val once = first[candidate.time] ?: candidate.time
            late[once]?.let { out[candidate.time] = it }
        }
        return out
    }

    private fun traceSelection(trace: GeneratorTrace, candidates: List<Candidate>, selection: Selection, notes: List<Note>,
                               moves: Map<Double, Double>, motif: MotifMemory.Result, entry: RestEntry.Result, rests: PhraseRests.Result,
                               holes: HoleFill.Result, lateMoves: Map<Double, Double> = emptyMap()) {
        // Task 5.5: a hole note on a layer event that is none of the candidates gets a decision of its own.
        val candidateTimes = candidates.mapTo(hashSetOf()) { it.time }
        for ((eventTime, source) in holes.added) if (eventTime !in candidateTimes) (lateMoves[eventTime] ?: eventTime).let { time ->
            notes.filter { it.timeSeconds == time } }.takeIf { it.isNotEmpty() }?.let { atTime ->
            val time = atTime[0].timeSeconds
            // It took no part in the spacing selection; its salience is the event's own strength.
            trace.add(GeneratorTrace.Decision(time, source.layer, source.strength, GeneratorTrace.Rule.KEPT, salience = source.strength, note = when {
                atTime.size > 1 -> "chord"; atTime[0].endTimeSeconds != null -> "hold"; atTime[0].swipe != null -> "swipe"; else -> "tap" }))
        }
        val inPool = selection.pool.mapTo(hashSetOf()) { it.index }
        val inChosen = selection.chosen.mapTo(hashSetOf()) { it.index }
        val inSelected = selection.selected.mapTo(hashSetOf()) { it.index }
        val byTime = notes.groupBy { it.timeSeconds }
        fun kind(atTime: List<Note>) = when {
            atTime.size > 1 -> "chord"
            atTime[0].endTimeSeconds != null -> "hold"
            atTime[0].swipe != null -> "swipe"
            else -> "tap"
        }
        for (candidate in candidates) {
            val time = moves[candidate.time] ?: candidate.time
            val atTime = byTime[time]
            when {
                // Task 5.3: played because the first occurrence of its repeated part has a note at this place of the bar.
                candidate.index !in inSelected && atTime != null &&
                    (candidate.time in motif.added || candidate.time in entry.added || candidate.time in rests.added ||
                        candidate.time in holes.added.keys) ->
                    trace.update(candidate.index, GeneratorTrace.Rule.KEPT, kind(atTime))
                candidate.index !in inPool -> trace.update(candidate.index, GeneratorTrace.Rule.NOT_IN_POOL)
                candidate.index !in inChosen -> trace.update(candidate.index, GeneratorTrace.Rule.SPACING)
                candidate.index !in inSelected -> trace.update(candidate.index, GeneratorTrace.Rule.EFFORT_LIMIT)
                atTime == null && time in motif.dropped -> trace.update(candidate.index, GeneratorTrace.Rule.MOTIF)
                atTime == null && time in entry.dropped -> trace.update(candidate.index, GeneratorTrace.Rule.REST_ENTRY)
                atTime == null -> trace.update(candidate.index, GeneratorTrace.Rule.ARRANGEMENT)
                else -> trace.update(candidate.index, GeneratorTrace.Rule.KEPT, kind(atTime))
            }
        }
    }

    /**
     * Task 4.7 (owner approved): the note times that move onto a subdivision of their trusted tracked beat (sixteenths,
     * sixths in triple time), chords as one: those within [ALIGN] of it. Nothing is created; a time in an untrusted beat
     * (rubato, a break) keeps its measured time, and so does one whose move would leave its stage, bring a neighbour
     * closer than the level's minimum spacing [gap], or pull a neighbour within a thumb's [recovery] (after a chord or
     * during a hold that thumb would then miss the next head).
     */
    private fun alignments(notes: List<Note>, analysis: AudioAnalysis, stages: List<Stage>, gap: Double,
                           recovery: Double): Map<Double, Double> {
        val fine = BeatGrid.of(analysis, duple = 4, triple = 6) ?: return emptyMap()
        val groups = notes.groupBy { it.timeSeconds }.toSortedMap()
        val times = groups.keys.toList()
        val moves = HashMap<Double, Double>()
        var previous = Double.NEGATIVE_INFINITY
        for ((i, time) in times.withIndex()) {
            val next = times.getOrNull(i + 1) ?: Double.POSITIVE_INFINITY
            val stage = stages[groups.getValue(time).first().stage]
            var target = time
            if (BeatTrust.beatAt(analysis, time) != null && fine.distance(time) <= ALIGN) {
                val grid = round(fine.nearest(time) * 1000) / 1000
                fun keepsRecovery(before: Double, after: Double) = before < recovery - 1e-9 || after >= recovery - 1e-9
                if (grid - previous >= gap - 1e-9 && next - grid >= gap - 1e-9 && grid >= stage.startSeconds && grid < stage.endSeconds &&
                    keepsRecovery(time - previous, grid - previous) && keepsRecovery(next - time, next - grid) &&
                    grid >= 0 && grid < analysis.durationSeconds) target = grid
            }
            if (target != time) moves[time] = target
            previous = target
        }
        return moves
    }

    private fun selectCompatible(candidates: List<Candidate>, coverageSpacing: Boolean = false): List<Candidate> {
        val ordered = candidates.sortedWith(compareBy<Candidate> { it.time }.thenBy { it.index })
        // best[k] is the maximum positive strength sum in the first k candidates.
        val best = DoubleArray(ordered.size + 1)
        val compatiblePrefixSize = IntArray(ordered.size)
        val takeCurrent = BooleanArray(ordered.size)
        for (index in ordered.indices) {
            val candidate = ordered[index]
            val requiredGap = if (coverageSpacing) candidate.gap / candidate.density else candidate.gap
            var low = 0
            var high = index
            // The compatibility threshold belongs to the later event. Reuse the
            // original subtraction predicate, including its canonical-time epsilon.
            while (low < high) {
                val middle = (low + high) ushr 1
                if (candidate.time - ordered[middle].time >= requiredGap - 1e-9) low = middle + 1
                else high = middle
            }
            compatiblePrefixSize[index] = low
            val take = best[low] + candidate.priorityStrength + if (candidate.forced) FORCED else 0.0
            require(take.isFinite()) { "Onset strength total exceeds the finite range" }
            // Exact ties retain the existing prefix, without a new weight tolerance.
            if (take > best[index]) {
                best[index + 1] = take
                takeCurrent[index] = true
            } else best[index + 1] = best[index]
        }
        val selected = mutableListOf<Candidate>()
        var prefixSize = ordered.size
        while (prefixSize > 0) {
            val index = prefixSize - 1
            if (takeCurrent[index]) {
                selected += ordered[index]
                prefixSize = compatiblePrefixSize[index]
            } else prefixSize = index
        }
        // Choreography consumes chronological winners with their original onset indices.
        return selected.asReversed()
    }

    private data class StageOption(
        val time: Double,
        val score: Double,
        val fallback: Boolean,
        val sourceIndex: Int,
    )

    private data class StagePath(
        val score: BigDecimal,
        val fallbacks: Int,
        val options: List<StageOption>,
    ) {
        val time: Double get() = options.lastOrNull()?.time ?: 0.0
    }

    private fun betterStagePath(left: StagePath, right: StagePath?): Boolean {
        if (right == null) return true
        val scoreOrder = left.score.compareTo(right.score)
        if (scoreOrder != 0) return scoreOrder > 0
        if (left.fallbacks != right.fallbacks) return left.fallbacks > right.fallbacks
        for (index in left.options.indices) {
            val timeOrder = left.options[index].time.compareTo(right.options[index].time)
            if (timeOrder != 0) return timeOrder < 0
        }
        for (index in left.options.indices) {
            val sourceOrder = left.options[index].sourceIndex.compareTo(right.options[index].sourceIndex)
            if (sourceOrder != 0) return sourceOrder < 0
        }
        return false
    }

    private fun makeStages(analysis: AudioAnalysis): List<Stage> = partStages(analysis) ?: noveltyStages(analysis)

    /**
     * Task 5.2: stage boundaries on the song's parts. Every bar start inside the play window is a choice for the
     * boundary near a fifth of the window: a part start is worth [PART_START], the start of a phrase eight or four bars
     * into a part [PHRASE_EIGHT] or [PHRASE_FOUR], any other bar start nothing, less its distance from the fifth in
     * fifths. One dynamic programme picks a bar start within [REACH] of a fifth of each fifth, keeping every stage at least
     * [MIN_STAGE_SECONDS] long (60 % of a fifth in a short song). Null without parts or without such a choice: the stages
     * then follow the timbre changes as before ([noveltyStages]).
     */
    private fun partStages(analysis: AudioAnalysis): List<Stage>? {
        if (analysis.parts.size < 2) return null
        val duration = analysis.durationSeconds
        val window = analysis.window ?: SongWindow(0.0, duration)
        val count = min(5, max(1, ((window.end - window.start) / 4).toInt()))
        if (count < 2) return null
        val segment = (window.end - window.start) / count
        val minimum = min(MIN_STAGE_SECONDS, segment * .6)
        val bars = analysis.bars.map { it.timeSeconds }.sorted()
        val partStarts = analysis.parts.drop(1).map { it.startSeconds }.toSet()
        fun worth(time: Double): Double {
            if (time in partStarts) return PART_START
            val part = analysis.parts.lastOrNull { it.startSeconds <= time && time < it.endSeconds } ?: return 0.0
            val offset = bars.binarySearch(time) - bars.binarySearch(part.startSeconds)
            return when { offset > 0 && offset % 8 == 0 -> PHRASE_EIGHT; offset > 0 && offset % 4 == 0 -> PHRASE_FOUR; else -> 0.0 }
        }
        val choices = (1 until count).map { i ->
            val target = window.start + i * segment
            bars.filter { abs(it - target) <= segment * REACH && it - window.start >= minimum && window.end - it >= minimum }
                .map { it to worth(it) - abs(it - target) / segment }
        }
        if (choices.any { it.isEmpty() }) return null
        // best[i][c]: the best total for the first i + 1 boundaries ending with choice c; from[i][c] its predecessor.
        val best = choices.map { DoubleArray(it.size) { Double.NEGATIVE_INFINITY } }
        val from = choices.map { IntArray(it.size) { -1 } }
        for ((c, choice) in choices[0].withIndex()) best[0][c] = choice.second
        for (i in 1 until choices.size) for ((c, choice) in choices[i].withIndex()) {
            for ((p, previous) in choices[i - 1].withIndex()) {
                if (best[i - 1][p] == Double.NEGATIVE_INFINITY || choice.first - previous.first < minimum) continue
                val value = best[i - 1][p] + choice.second
                if (value > best[i][c]) { best[i][c] = value; from[i][c] = p }
            }
        }
        val last = best.last().indices.filter { best.last()[it] > Double.NEGATIVE_INFINITY }.maxByOrNull { best.last()[it] } ?: return null
        val chosen = IntArray(choices.size)
        chosen[choices.lastIndex] = last
        for (i in choices.lastIndex downTo 1) chosen[i - 1] = from[i][chosen[i]]
        val boundaries = listOf(0.0) + chosen.mapIndexed { i, c -> choices[i][c].first } + duration
        return boundaries.zipWithNext().mapIndexed { i, (start, end) -> Stage(i, start, end) }
    }

    private fun noveltyStages(analysis: AudioAnalysis): List<Stage> {
        val bounds = analysis.window
        if (bounds != null) {
            val local = analysis.copy(durationSeconds = bounds.end - bounds.start, window = null,
                onsets = analysis.onsets.map { it.copy(timeSeconds = it.timeSeconds - bounds.start) },
                boundaryCandidates = analysis.boundaryCandidates.map { it.copy(timeSeconds = it.timeSeconds - bounds.start) })
            val stages = noveltyStages(local)
            return stages.mapIndexed { i, s -> Stage(i, if (i == 0) 0.0 else s.startSeconds + bounds.start,
                if (i == stages.lastIndex) analysis.durationSeconds else s.endSeconds + bounds.start) }
        }
        val duration = analysis.durationSeconds
        if (duration <= 0) return emptyList()
        val count = min(5, max(1, (duration / 4).toInt()))
        if (count == 1) return listOf(Stage(0, 0.0, duration))
        val segment = duration / count
        val minimumStage = segment * 0.30
        val window = segment * 0.35
        val attacks = analysis.onsets.filter { it.timeSeconds.isFinite() && it.timeSeconds >= 0 && it.timeSeconds < duration }
        val snapCache = mutableMapOf<Double, Double>()
        fun snapped(time: Double): Double = snapCache.getOrPut(time) {
            val nearest = attacks.minByOrNull { abs(it.timeSeconds - time) }
            if (nearest != null && abs(nearest.timeSeconds - time) < 0.25) nearest.timeSeconds else time
        }
        var previous = listOf(StagePath(BigDecimal.ZERO, 0, emptyList()))
        for (i in 1 until count) {
            val target = segment * i
            val choices = mutableListOf(StageOption(snapped(target), 0.0, true, -1))
            for ((index, candidate) in analysis.boundaryCandidates.withIndex()) {
                if (!candidate.timeSeconds.isFinite() || !candidate.strength.isFinite() ||
                    candidate.timeSeconds < 0 || candidate.timeSeconds >= duration) continue
                // Preserve the existing raw score expression, including operation order.
                val score = candidate.strength - abs(candidate.timeSeconds - target) / window * 0.35
                if (score.isFinite() && score > 0.0) choices += StageOption(snapped(candidate.timeSeconds), score, false, index)
            }
            val ordered = choices.filter { it.time >= i * minimumStage && it.time <= duration - (count - i) * minimumStage }
                .sortedWith(compareBy<StageOption> { it.time }.thenBy { it.sourceIndex })
            val next = mutableListOf<StagePath>()
            var prefix = 0
            var bestPrefix: StagePath? = null
            // previous and choices are time ordered. Each previous path enters the
            // running prefix maximum once; there is no quadratic predecessor scan.
            for (choice in ordered) {
                while (prefix < previous.size && previous[prefix].time + minimumStage <= choice.time) {
                    val path = previous[prefix++]
                    if (betterStagePath(path, bestPrefix)) bestPrefix = path
                }
                val best = bestPrefix ?: continue
                // Exact sums of the already-computed Double scores keep prefix tie
                // ordering valid even when adding the same later score would round
                // two unequal Double totals together. No new numeric tolerance.
                next += StagePath(best.score.add(BigDecimal(choice.score)),
                    best.fallbacks + if (choice.fallback) 1 else 0, best.options + choice)
            }
            check(next.isNotEmpty()) { "Nominal stage fallbacks must remain feasible" }
            previous = next
        }
        var best: StagePath? = null
        for (path in previous) if (betterStagePath(path, best)) best = path
        val boundaries = listOf(0.0) + requireNotNull(best).options.map { it.time } + duration
        return (0 until count).map { Stage(it, boundaries[it], boundaries[it + 1]) }
    }

    private fun seed(text: String): Long = ByteBuffer.wrap(
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)),
    ).long

    /**
     * Task 4.8: the draw key of an attack at [seconds]: its 20 ms slot. Attacks are at least 25 ms apart, a small
     * timing change mostly keeps the slot, and an attack added elsewhere does not move it.
     */
    internal fun drawKey(seconds: Double): Long = floor(seconds / DRAW_SLOT_SECONDS).toLong()

    private const val DRAW_SLOT_SECONDS = .020
    /** Task 7.1: what a forced candidate adds to the selection's strength sum: more than all others together could. */
    private const val FORCED = 1e6
    /**
     * How much a head cares to keep the lane its motif gave it (task 6.6): more than any voice of the music and than a lane
     * played again too soon, so a motif changes only where a thumb cannot play it.
     */
    private const val MOTIF_WEIGHT = 2.5

}
