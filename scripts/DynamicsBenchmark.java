import cz.garon.pulselane.core.AudioAnalysis;
import cz.garon.pulselane.core.AudioAnalyzer;
import cz.garon.pulselane.core.ChartGenerator;
import cz.garon.pulselane.core.Onset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Independent PCM annotations. Quality failures are reported, never hidden or used to tune inputs. */
public final class DynamicsBenchmark {
    private static final int RATE = 11025;
    private static final double TOLERANCE = 0.035;
    private static final double QUIET_GAIN = 0.018;
    private static final double PULSE_LENGTH = 0.18;
    private static final String FIXTURE_VERSION = "dynamics-fixtures-v1";
    private record Event(int sample, double amplitude, int voice, int noiseSeed) {
        double seconds() { return sample / (double) RATE; }
    }
    private record Noise(String kind, int seed, double rms, double edgeFadeSeconds) {}
    private record Fixture(String id, String suite, String kind, double duration, double phase,
                           List<Event> events, Noise noise, Double referenceSnrDb,
                           double minRecall, double minPrecision, Integer maxFalsePositives,
                           Double quietStart, Double quietEnd) {}
    private record Signal(float[] samples, double peak, double rms, double noiseRmsBeforeFade) {}
    private record Match(boolean[] referenceHit, boolean[] detectedHit, double[] signedErrors) {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !List.of("development", "validation", "all").contains(args[1]))
            throw new IllegalArgumentException("Usage: DynamicsBenchmark OUTPUT.json development|validation|all");
        Path output = Path.of(args[0]).toAbsolutePath().normalize();
        if (Files.exists(output)) throw new IllegalArgumentException("Refusing to overwrite " + output);
        verifyMatchingContract();
        String suite = args[1];
        List<Object> rows = new ArrayList<>();
        for (Fixture fixture : fixtures()) {
            if (!suite.equals("all") && !suite.equals(fixture.suite)) continue;
            Signal signal = synthesize(fixture);
            long started = System.nanoTime();
            AudioAnalysis analysis = AudioAnalyzer.INSTANCE.analyze(signal.samples, RATE);
            double analysisMillis = (System.nanoTime() - started) / 1_000_000.0;
            List<Double> detected = analysis.getOnsets().stream().map(Onset::getTimeSeconds).toList();
            List<Double> expected = fixture.events.stream().map(Event::seconds).toList();
            requireOrderedFinite(expected, fixture.duration);
            requireOrderedFinite(detected, fixture.duration);
            Match match = match(expected, detected);
            Map<String, Object> overall = metrics(expected, detected, match, 0, fixture.duration);
            List<Object> blocks = new ArrayList<>();
            for (double start = 0; start < fixture.duration; start += 10)
                blocks.add(metrics(expected, detected, match, start, Math.min(start + 10, fixture.duration)));
            Map<String, Object> quiet = fixture.quietStart == null ? null :
                metrics(expected, detected, match, fixture.quietStart, fixture.quietEnd);
            List<Object> annotations = fixture.events.stream().map(event -> (Object) object(
                "sample", event.sample, "time_seconds", event.seconds(), "amplitude", event.amplitude,
                "voice", event.voice, "noise_seed", event.voice == 2 ? event.noiseSeed : null)).toList();
            List<Object> detections = new ArrayList<>();
            for (int i = 0; i < detected.size(); i++) detections.add(object(
                "time_seconds", detected.get(i), "strength", analysis.getOnsets().get(i).getStrength(),
                "matched", match.detectedHit[i]));
            List<String> unmet = unmetTargets(fixture, overall, quiet);
            rows.add(object("id", fixture.id, "suite", fixture.suite, "kind", fixture.kind,
                "duration_seconds", fixture.duration, "phase_seconds", fixture.phase,
                "noise", noiseMetadata(fixture.noise), "reference_snr_db", fixture.referenceSnrDb,
                "snr_reference", fixture.referenceSnrDb == null ? null : "first_30ms_of_330Hz_pulse_amplitude_0.52_times_0.018",
                "pcm_peak", signal.peak, "pcm_rms", signal.rms,
                "noise_interior_rms_before_fade", signal.noiseRmsBeforeFade,
                "analysis_millis", analysisMillis, "pcm_fingerprint", analysis.getFingerprint(),
                "analysis_version", analysis.getAnalysisVersion(), "estimated_bpm", analysis.getEstimatedBpm(),
                "metrics", overall, "ten_second_blocks", blocks, "quiet_section_metrics", quiet,
                "prospective_targets", object("minimum_recall", fixture.events.isEmpty() ? null : fixture.minRecall,
                    "minimum_precision", fixture.events.isEmpty() ? null : fixture.minPrecision,
                    "maximum_false_positives", fixture.maxFalsePositives, "matching_tolerance_ms", 35,
                    "quiet_section_complete", fixture.quietStart != null),
                "targets_met_diagnostic_only", unmet.isEmpty(), "unmet_targets", unmet,
                "reference_events", annotations, "detected_onsets", detections));
            System.out.printf(Locale.ROOT, "%s [%s] matched=%s/%s FP=%s FN=%s targets=%s time=%.0fms%n",
                fixture.id, fixture.suite, overall.get("matched_references"), overall.get("expected_onsets"),
                overall.get("false_positives"), overall.get("false_negatives"), unmet.isEmpty() ? "met" : "unmet", analysisMillis);
        }
        Map<String, Object> report = object("schema_version", 1, "fixture_version", FIXTURE_VERSION,
            "mode", "diagnostic_baseline_not_quality_gate", "suite", suite,
            "quality_failures_change_exit_status", false, "sample_rate", RATE, "matching_tolerance_ms", 35,
            "generator_version", ChartGenerator.ALGORITHM_VERSION,
            "validation_policy", "fixed_seeds_and_phases_do_not_tune_on_validation_results",
            "fixture_count", rows.size(), "fixtures", rows);
        Files.createDirectories(output.getParent());
        Files.writeString(output, json(report) + "\n", StandardOpenOption.CREATE_NEW);
        System.out.println("Saved diagnostics (quality targets do not determine exit status): " + output);
    }

    private static List<Fixture> fixtures() {
        List<Fixture> values = new ArrayList<>();
        values.add(pulses("straight_120", "development", 30, .117, "constant", 2, null, null, 1, 1, 0));
        values.add(pulses("quiet_middle_minus35db", "development", 60, .117, "quiet_middle", 2, null, null, 1, 1, 0));
        values.add(pulses("gain_steps_between_pulses", "development", 30, .117, "gain_steps", 3, null, null, 1, 1, 0));
        values.add(pulses("pulse_fade_down_35db", "development", 30, .117, "fade_down", 3, null, null, .98, 1, 0));
        values.add(pulses("pulse_fade_up_35db", "development", 30, .117, "fade_up", 3, null, null, .98, 1, 0));
        values.add(negative("exact_silence", "development", "silence", null));
        values.add(negative("subfloor_bounded_noise", "development", "subfloor_noise", new Noise("subfloor", 1, 0, 0)));
        values.add(negative("tpdf_16bit_one_lsb", "development", "quantization_noise", new Noise("tpdf", 7, 0, 0)));
        values.add(negative("white_minus40_seed1", "development", "stationary_noise", new Noise("white", 1, db(-40), 2)));
        values.add(negative("colored_minus40_seed7", "development", "stationary_noise", new Noise("colored", 7, db(-40), 2)));
        values.add(negative("white_minus70_seed41", "development", "stationary_noise", new Noise("white", 41, db(-70), 2)));
        values.add(negative("colored_minus18_seed41", "development", "stationary_noise", new Noise("colored", 41, db(-18), 2)));
        values.add(pulses("quiet_white_snr18_seed7", "development", 30, .117, "quiet", 2,
            new Noise("white", 7, referencePulseRms() / db(18), 2), 18.0, .95, .99, null));
        // Fixed before the first run. These are absent from the default development suite.
        values.add(negative("white_validation_seed1907", "validation", "stationary_noise", new Noise("white", 1907, db(-40), 2)));
        values.add(negative("colored_validation_seed7919", "validation", "stationary_noise", new Noise("colored", 7919, db(-40), 2)));
        values.add(pulses("quiet_colored_validation_snr12", "validation", 30, .243, "quiet", 2,
            new Noise("colored", 104729, referencePulseRms() / db(12), 2), 12.0, .90, .98, null));
        return values;
    }

    private static Fixture pulses(String id, String suite, double duration, double phase, String envelope,
                                  int voices, Noise noise, Double snr, double recall, double precision, Integer maxFp) {
        List<Event> events = new ArrayList<>();
        for (int beat = 0; ; beat++) {
            double time = phase + beat * .5;
            if (time >= duration - .3) break;
            double gain = switch (envelope) {
                case "quiet_middle" -> time >= 20 && time < 40 ? QUIET_GAIN : 1;
                case "gain_steps" -> time >= 10.03 && time < 20.03 ? QUIET_GAIN : 1;
                case "fade_down" -> db(-35 * time / duration);
                case "fade_up" -> db(-35 * (1 - time / duration));
                case "quiet" -> QUIET_GAIN;
                default -> 1;
            };
            events.add(new Event((int) Math.round(time * RATE), (beat % 4 == 0 ? .78 : .52) * gain,
                beat % voices, 0x13579BDF ^ (beat + 1)));
        }
        return new Fixture(id, suite, envelope, duration, phase, List.copyOf(events), noise, snr,
            recall, precision, maxFp, envelope.equals("quiet_middle") ? 20.0 : null,
            envelope.equals("quiet_middle") ? 40.0 : null);
    }

    private static Fixture negative(String id, String suite, String kind, Noise noise) {
        return new Fixture(id, suite, kind, 30, 0, List.of(), noise, null, 1, 1, 0, null, null);
    }

    private static Signal synthesize(Fixture fixture) {
        float[] pcm = new float[(int) Math.round(fixture.duration * RATE)];
        for (Event event : fixture.events) {
            Rng rng = new Rng(event.noiseSeed);
            for (int offset = 0; offset < (int) (PULSE_LENGTH * RATE) && event.sample + offset < pcm.length; offset++)
                pcm[event.sample + offset] += (float) pulse(offset, event.amplitude, event.voice, rng);
        }
        double noiseRms = 0;
        if (fixture.noise != null) {
            Noise noise = fixture.noise;
            float[] background = new float[pcm.length];
            Rng rng = new Rng(noise.seed);
            double previous = 0;
            for (int i = 0; i < background.length; i++) {
                double white = 2 * rng.next() - 1;
                double value = switch (noise.kind) {
                    case "colored" -> previous = .92 * previous + .08 * white;
                    case "subfloor" -> white * 1e-5;
                    case "tpdf" -> (rng.next() - rng.next()) / 32768.0;
                    default -> white;
                };
                background[i] = (float) value;
            }
            int margin = (int) Math.round(noise.edgeFadeSeconds * RATE);
            double measured = rms(background, margin, background.length - margin);
            double gain = noise.rms > 0 ? noise.rms / measured : 1;
            noiseRms = measured * gain;
            for (int i = 0; i < background.length; i++) {
                double edge = noise.edgeFadeSeconds == 0 ? 1 : Math.min(1,
                    Math.min(i / (double) RATE, (background.length - 1 - i) / (double) RATE) / noise.edgeFadeSeconds);
                double envelope = Math.pow(Math.sin(Math.PI / 2 * edge), 2);
                pcm[i] += (float) (background[i] * gain * envelope);
            }
        }
        double peak = 0;
        for (float value : pcm) {
            if (!Float.isFinite(value)) throw new IllegalStateException("Invalid generated PCM in " + fixture.id);
            peak = Math.max(peak, Math.abs(value));
        }
        if (peak > 1) throw new IllegalStateException("Fixture clips; do not silently normalize: " + fixture.id + " peak=" + peak);
        return new Signal(pcm, peak, rms(pcm, 0, pcm.length), noiseRms);
    }

    private static double pulse(int offset, double amplitude, int voice, Rng rng) {
        double time = offset / (double) RATE;
        double decay = voice == 0 ? 24 : voice == 1 ? 40 : 90;
        double frequency = voice == 0 ? 82 : 330;
        double wave = voice == 2 ? 2 * rng.next() - 1 :
            Math.sin(2 * Math.PI * frequency * time) + .2 * Math.sin(2 * Math.PI * frequency * 1.73 * time);
        return amplitude * Math.min(1, time / .003) * Math.exp(-decay * time) * wave / 1.2;
    }

    private static double referencePulseRms() {
        double sum = 0;
        int count = (int) Math.round(.030 * RATE);
        Rng unused = new Rng(1);
        for (int i = 0; i < count; i++) {
            double value = pulse(i, .52 * QUIET_GAIN, 1, unused);
            sum += value * value;
        }
        return Math.sqrt(sum / count);
    }

    /** xorshift32, no platform RNG or time seed; uniform [0,1). */
    private static final class Rng {
        private int state;
        Rng(int seed) { if (seed == 0) throw new IllegalArgumentException("Zero RNG seed"); state = seed; }
        double next() {
            state ^= state << 13; state ^= state >>> 17; state ^= state << 5;
            return Integer.toUnsignedLong(state) / 4294967296.0;
        }
    }

    private static Match match(List<Double> expected, List<Double> detected) {
        boolean[] referenceHit = new boolean[expected.size()];
        boolean[] detectedHit = new boolean[detected.size()];
        double[] errors = new double[expected.size()];
        Arrays.fill(errors, Double.NaN);
        int e = 0, d = 0;
        while (e < expected.size() && d < detected.size()) {
            double delta = detected.get(d) - expected.get(e);
            if (delta < -TOLERANCE - 1e-9) d++;
            else if (delta > TOLERANCE + 1e-9) e++;
            else { referenceHit[e] = true; detectedHit[d] = true; errors[e] = delta; e++; d++; }
        }
        return new Match(referenceHit, detectedHit, errors);
    }

    /** Regional accounting uses the global assignment; a block boundary cannot create a fake miss. */
    private static Map<String, Object> metrics(List<Double> expected, List<Double> detected, Match match,
                                               double start, double end) {
        int references = 0, detections = 0, hitReferences = 0, hitDetections = 0;
        List<Double> absoluteErrors = new ArrayList<>();
        double signedSum = 0;
        for (int i = 0; i < expected.size(); i++) if (expected.get(i) >= start && expected.get(i) < end) {
            references++;
            if (match.referenceHit[i]) {
                hitReferences++; absoluteErrors.add(Math.abs(match.signedErrors[i])); signedSum += match.signedErrors[i];
            }
        }
        for (int i = 0; i < detected.size(); i++) if (detected.get(i) >= start && detected.get(i) < end) {
            detections++; if (match.detectedHit[i]) hitDetections++;
        }
        absoluteErrors.sort(Double::compare);
        Double precision = null;
        if (detections > 0) precision = hitDetections / (double) detections;
        else if (references > 0 && hitReferences == 0) precision = 0.0;
        Double recall = references == 0 ? null : hitReferences / (double) references;
        Double f1 = precision == null || recall == null ? null :
            precision + recall == 0 ? 0 : 2 * precision * recall / (precision + recall);
        return object("start_seconds", start, "end_seconds", end, "expected_onsets", references,
            "detected_onsets", detections, "matched_references", hitReferences, "matched_detections", hitDetections,
            "false_negatives", references - hitReferences, "false_positives", detections - hitDetections,
            "precision", precision, "recall", recall, "f1", f1,
            "false_positives_per_minute", (detections - hitDetections) * 60.0 / (end - start),
            "matched_median_error_ms", quantileMillis(absoluteErrors, .5),
            "matched_p95_error_ms", quantileMillis(absoluteErrors, .95),
            "matched_max_error_ms", quantileMillis(absoluteErrors, 1),
            "matched_signed_mean_error_ms", hitReferences == 0 ? null : signedSum / hitReferences * 1000);
    }

    private static List<String> unmetTargets(Fixture fixture, Map<String, Object> metrics, Map<String, Object> quiet) {
        List<String> unmet = new ArrayList<>();
        if (!fixture.events.isEmpty()) {
            if (((Number) metrics.get("recall")).doubleValue() + 1e-12 < fixture.minRecall) unmet.add("recall");
            if (((Number) metrics.get("precision")).doubleValue() + 1e-12 < fixture.minPrecision) unmet.add("precision");
        }
        if (fixture.maxFalsePositives != null && ((Number) metrics.get("false_positives")).intValue() > fixture.maxFalsePositives)
            unmet.add("false_positives");
        if (quiet != null && ((Number) quiet.get("false_negatives")).intValue() != 0) unmet.add("quiet_section_recall");
        return unmet;
    }

    private static void verifyMatchingContract() {
        List<Double> expected = List.of(1.0, 2.0, 3.0);
        List<Double> detected = List.of(.5, .965, 1.01, 2.035, 4.0);
        Match result = match(expected, detected);
        Map<String, Object> overall = metrics(expected, detected, result, 0, 5);
        if (!overall.get("matched_references").equals(2) || !overall.get("false_positives").equals(3) ||
            !overall.get("false_negatives").equals(1)) throw new IllegalStateException("Broken independent metric assignment");
        Map<String, Object> left = metrics(List.of(10.0), List.of(9.98), match(List.of(10.0), List.of(9.98)), 0, 10);
        if (!left.get("false_positives").equals(0)) throw new IllegalStateException("Block assignment lost a cross-boundary match");
        Map<String, Object> right = metrics(List.of(10.0), List.of(9.98), match(List.of(10.0), List.of(9.98)), 10, 20);
        if (!right.get("false_negatives").equals(0) || !right.get("recall").equals(1.0) ||
            right.get("precision") != null || right.get("f1") != null)
            throw new IllegalStateException("Undefined block precision was reported as a failed match");
    }

    private static void requireOrderedFinite(List<Double> times, double duration) {
        double previous = -1;
        for (double time : times) {
            if (!Double.isFinite(time) || time < 0 || time >= duration || time < previous)
                throw new IllegalStateException("Invalid/non-chronological onset time: " + time);
            previous = time;
        }
    }

    private static Double quantileMillis(List<Double> sorted, double fraction) {
        return sorted.isEmpty() ? null : sorted.get((int) Math.ceil(fraction * (sorted.size() - 1))) * 1000;
    }
    private static double db(double value) { return Math.pow(10, value / 20); }
    private static double rms(float[] values, int start, int end) {
        if (end <= start) throw new IllegalArgumentException("Empty RMS window");
        double sum = 0;
        for (int i = start; i < end; i++) sum += values[i] * (double) values[i];
        return Math.sqrt(sum / (end - start));
    }
    private static Object noiseMetadata(Noise noise) {
        return noise == null ? null : object("kind", noise.kind, "seed", noise.seed,
            "target_interior_rms", noise.rms > 0 ? noise.rms : null, "edge_fade_seconds", noise.edgeFadeSeconds,
            "colored_filter", noise.kind.equals("colored") ? "y[n]=0.92*y[n-1]+0.08*uniform[n]" : null);
    }
    private static Map<String, Object> object(Object... pairs) {
        if (pairs.length % 2 != 0) throw new IllegalArgumentException("Unpaired JSON field");
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }
    private static String json(Object value) {
        if (value == null) return "null";
        if (value instanceof String text) return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\"";
        if (value instanceof Number number) {
            if (!Double.isFinite(number.doubleValue())) throw new IllegalArgumentException("Nonfinite JSON number");
            return number.toString();
        }
        if (value instanceof Boolean flag) return flag.toString();
        if (value instanceof List<?> values) return "[" + String.join(",", values.stream().map(DynamicsBenchmark::json).toList()) + "]";
        if (value instanceof Map<?, ?> values) return "{" + String.join(",", values.entrySet().stream()
            .map(entry -> json(entry.getKey()) + ":" + json(entry.getValue())).toList()) + "}";
        throw new IllegalArgumentException("Unsupported JSON value " + value.getClass());
    }
}
