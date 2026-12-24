import cz.garon.pulselane.core.*;
import java.nio.file.*;
import java.util.*;

/** Independent synthetic annotations; diagnostic baseline, not a pass/fail quality gate. */
public final class TempoBenchmark {
    private static final int RATE = 11025;
    private static final double PHASE = 0.117;
    private static final double TOLERANCE = 0.035;
    private record Event(double seconds, double strength, int voice) {}
    private record Fixture(String id, String kind, double duration, Double expectedBpm, int beatsPerBar, List<Event> events) {}

    public static void main(String[] args) throws Exception {
        Path output = Path.of(args.length == 0 ? ".local/logs/tempo-benchmark.json" : args[0]).toAbsolutePath();
        Files.createDirectories(output.getParent());
        List<Fixture> fixtures = new ArrayList<>();
        for (double bpm : new double[]{120, 124, 125, 130, 137.1})
            fixtures.add(regular("straight_" + bpm, bpm, 60, 4, false, false));
        fixtures.add(regular("half_time_70_with_eighths", 70, 60, 4, true, false));
        fixtures.add(regular("fast_190", 190, 60, 4, false, false));
        fixtures.add(regular("swing_120", 120, 60, 4, true, true));
        fixtures.add(regular("waltz_96", 96, 60, 3, false, false));
        fixtures.add(syncopated());
        fixtures.add(tempoRamp());
        fixtures.add(withSilence());
        fixtures.add(quietSection());
        fixtures.add(new Fixture("silence", "silence", 12, null, 0, List.of()));
        List<String> rows = new ArrayList<>();
        for (Fixture fixture : fixtures) {
            float[] pcm = synthesize(fixture);
            AudioAnalysis result = AudioAnalyzer.INSTANCE.analyze(pcm, RATE);
            double[] metrics = onsetMetrics(fixture.events, result.getOnsets());
            Double bpm = result.getEstimatedBpm();
            TempoEstimate tempo = result.getTempo();
            Double tempoError = fixture.expectedBpm == null || bpm == null ? null : octaveError(bpm, fixture.expectedBpm);
            Double phaseError = fixture.expectedBpm == null || tempo == null ? null :
                phaseError(tempo.getPhaseSeconds(), PHASE, 60 / tempo.getBpm() / tempo.getGridDivision()) * 1000;
            if (fixture.events.isEmpty() && (!result.getOnsets().isEmpty() || bpm != null))
                throw new AssertionError("Silence generated rhythm");
            String row = "{\"id\":\"" + fixture.id + "\",\"kind\":\"" + fixture.kind +
                "\",\"duration_seconds\":" + fixture.duration + ",\"annotated_tempo_bpm\":" + fixture.expectedBpm +
                ",\"annotated_phase_seconds\":" + (fixture.events.isEmpty() ? "null" : PHASE) +
                ",\"annotated_beats_per_bar\":" + fixture.beatsPerBar +
                ",\"analysis_version\":\"" + result.getAnalysisVersion() + "\"" +
                ",\"estimated_bpm\":" + bpm + ",\"octave_tolerant_error_bpm\":" + tempoError +
                ",\"tempo\":" + tempoJson(tempo) + ",\"subdivision_phase_error_ms\":" + phaseError +
                ",\"expected_onsets\":" + fixture.events.size() + ",\"detected_onsets\":" + result.getOnsets().size() +
                ",\"onset_precision\":" + metrics[0] + ",\"onset_recall\":" + metrics[1] +
                ",\"onset_f1\":" + metrics[2] + ",\"matched_median_error_ms\":" + metrics[3] +
                ",\"matched_signed_mean_error_ms\":" + metrics[4] +
                ",\"quiet_section_recall\":" + (fixture.id.equals("quiet_section_120") ? onsetMetrics(
                    fixture.events.stream().filter(e -> e.seconds >= 20 && e.seconds < 40).toList(),
                    result.getOnsets().stream().filter(o -> o.getTimeSeconds() >= 20 && o.getTimeSeconds() < 40).toList())[1] : "null") +
                ",\"onsets_in_annotated_silence\":" + (fixture.id.equals("long_silence") ?
                    result.getOnsets().stream().filter(o -> o.getTimeSeconds() >= 20.3 && o.getTimeSeconds() < 60).count() : 0) +
                ",\"reference_events\":[" + String.join(",", fixture.events.stream().map(e ->
                    "{\"time_seconds\":" + e.seconds + ",\"amplitude\":" + e.strength + ",\"voice\":" + e.voice + "}").toList()) + "]}";
            rows.add(row);
            System.out.printf(Locale.ROOT, "%s expected=%s estimated=%s octave-error=%s confidence=%s phase-error=%sms onset F1=%.3f median=%.1fms%n",
                fixture.id, fixture.expectedBpm, bpm, tempoError, tempo == null ? null : tempo.getConfidence(), phaseError, metrics[2], metrics[3]);
        }
        Files.writeString(output, "{\"schema_version\":2,\"mode\":\"diagnostic_baseline_not_quality_gate\",\"generator_version\":\"" +
            ChartGenerator.ALGORITHM_VERSION + "\",\"sample_rate\":" + RATE + ",\"onset_tolerance_ms\":35," +
            "\"phase_estimate_available\":true,\"phase_kind\":\"subdivision_grid_not_downbeat\"," +
            "\"local_tempo_estimate_available\":false,\"confidence_available\":true," +
            "\"confidence_kind\":\"heuristic_periodic_evidence_not_calibrated_probability\"," +
            "\"fixtures\":[" + String.join(",\n", rows) + "]}\n");
        System.out.println("Saved independent reference-event report to " + output);
    }

    private static String tempoJson(TempoEstimate tempo) {
        if (tempo == null) return "null";
        return "{\"bpm\":" + tempo.getBpm() + ",\"phase_seconds\":" + tempo.getPhaseSeconds() +
            ",\"grid_division\":" + tempo.getGridDivision() + ",\"confidence\":" + tempo.getConfidence() +
            ",\"octave_ambiguous\":" + tempo.getOctaveAmbiguous() + ",\"alternatives\":[" +
            String.join(",", tempo.getAlternatives().stream().map(candidate ->
                "{\"bpm\":" + candidate.getBpm() + ",\"grid_division\":" + candidate.getGridDivision() +
                ",\"confidence\":" + candidate.getConfidence() + "}").toList()) + "]}";
    }

    private static double phaseError(double estimated, double expected, double period) {
        double difference = estimated - expected;
        return Math.abs(difference - Math.round(difference / period) * period);
    }

    private static Fixture regular(String id, double bpm, double duration, int meter, boolean eighths, boolean swing) {
        List<Event> events = new ArrayList<>();
        double beat = 60 / bpm;
        for (int index = 0; ; index++) {
            double time = PHASE + index * beat;
            if (time >= duration - .3) break;
            events.add(new Event(time, index % meter == 0 ? .78 : .52, index % 2));
            double offbeat = time + beat * (swing ? 2.0 / 3 : .5);
            if (eighths && offbeat < duration - .3) events.add(new Event(offbeat, .28, 2));
        }
        events.sort(Comparator.comparingDouble(Event::seconds));
        return new Fixture(id, swing ? "swing" : "constant_tempo", duration, bpm, meter, events);
    }

    private static Fixture syncopated() {
        List<Event> events = new ArrayList<>();
        double beat = .6;
        double[] positions = {0, .75, 1.5, 2, 2.75, 3.5};
        for (int bar = 0; bar < 24; bar++) {
            for (int index = 0; index < positions.length; index++)
                events.add(new Event(PHASE + (bar * 4 + positions[index]) * beat, index % 3 == 0 ? .75 : .45, index % 3));
        }
        return new Fixture("syncopated_100", "syncopation", 59, 100.0, 4, events);
    }

    private static Fixture tempoRamp() {
        List<Event> events = new ArrayList<>();
        double duration = 75, startBps = 90.0 / 60, acceleration = (150.0 - 90) / 60 / duration;
        for (int index = 0; ; index++) {
            // Integral of linearly increasing tempo = beat index. No analyzer-generated annotations.
            double relative = (-startBps + Math.sqrt(startBps * startBps + 2 * acceleration * index)) / acceleration;
            if (PHASE + relative >= duration - .3) break;
            events.add(new Event(PHASE + relative, index % 4 == 0 ? .78 : .52, index % 2));
        }
        return new Fixture("tempo_ramp_90_to_150", "variable_tempo_no_single_reference_bpm", duration, null, 4, events);
    }

    private static Fixture withSilence() {
        Fixture original = regular("long_silence", 120, 80, 4, false, false);
        return new Fixture(original.id, "constant_tempo_with_40s_silence", original.duration, original.expectedBpm, 4,
            original.events.stream().filter(event -> event.seconds < 20 || event.seconds >= 60).toList());
    }

    private static Fixture quietSection() {
        Fixture original = regular("quiet_section_120", 120, 60, 4, false, false);
        return new Fixture(original.id, "constant_tempo_with_quiet_middle_minus35db", original.duration,
            original.expectedBpm, 4, original.events.stream().map(event ->
                event.seconds >= 20 && event.seconds < 40 ? new Event(event.seconds, event.strength * .018, event.voice) : event).toList());
    }

    private static float[] synthesize(Fixture fixture) {
        float[] samples = new float[(int) Math.round(fixture.duration * RATE)];
        for (Event event : fixture.events) {
            int start = (int) Math.round(event.seconds * RATE);
            int length = (int) (.18 * RATE);
            for (int offset = 0; offset < length && start + offset < samples.length; offset++) {
                double t = offset / (double) RATE;
                // Different controlled timbres and envelopes, all with annotated exact attack start.
                double frequency = switch (event.voice) { case 0 -> 82; case 1 -> 330; default -> 2700; };
                double decay = switch (event.voice) { case 0 -> 24; case 1 -> 40; default -> 90; };
                double attack = Math.min(1, t / .003);
                double value = Math.sin(2 * Math.PI * frequency * t) + .2 * Math.sin(2 * Math.PI * frequency * 1.73 * t);
                samples[start + offset] += (float) (event.strength * attack * Math.exp(-decay * t) * value / 1.2);
            }
        }
        return samples;
    }

    private static double octaveError(double estimated, double expected) {
        return Math.min(Math.abs(estimated - expected), Math.min(Math.abs(estimated / 2 - expected), Math.abs(estimated * 2 - expected)));
    }

    private static double[] onsetMetrics(List<Event> references, List<Onset> detected) {
        // Chronological, one-to-one matching. Missing/extra onsets remain penalties.
        int expected = 0, actual = 0, matched = 0;
        List<Double> errors = new ArrayList<>();
        double signed = 0;
        while (expected < references.size() && actual < detected.size()) {
            double delta = detected.get(actual).getTimeSeconds() - references.get(expected).seconds;
            if (delta < -TOLERANCE) actual++;
            else if (delta > TOLERANCE) expected++;
            else { errors.add(Math.abs(delta)); signed += delta; matched++; actual++; expected++; }
        }
        double precision = detected.isEmpty() ? (references.isEmpty() ? 1 : 0) : matched / (double) detected.size();
        double recall = references.isEmpty() ? (detected.isEmpty() ? 1 : 0) : matched / (double) references.size();
        errors.sort(Double::compare);
        double median = errors.isEmpty() ? 0 : errors.get(errors.size() / 2);
        return new double[]{precision, recall, precision + recall == 0 ? 0 : 2 * precision * recall / (precision + recall),
            median * 1000, matched == 0 ? 0 : signed / matched * 1000};
    }
}
