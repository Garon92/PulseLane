# Deterministic rhythm prototype

This is a pure Kotlin/JVM module, independent of Android UI and audio playback.
The Android import worker supplies **mono PCM floats** and their sample rate.
Analysis and generated charts can be cached; gameplay should not rerun analysis.

```kotlin
val analysis = AudioAnalyzer.analyze(monoSamples, sampleRate)
val chart = ChartGenerator.generate(analysis, Difficulty.NORMAL)
val json = chart.toCanonicalJson()
```

The current pipeline:

1. Canonicalize PCM into a sample-rate-sensitive SHA-256 fingerprint.
2. Downsample to at most 11025 Hz, calculate a 1024-point Hann-windowed FFT,
   and detect attacks from spectral flux plus amplitude rise.
3. Estimate a **rough** 60–180 BPM tempo using onset-interval voting.
4. Compare six frequency bands and energy on either side of candidate times
   to identify structural changes. This is a novelty heuristic, not a semantic
   verse/chorus detector. A fallback splits stable recordings near equal times.
5. Place five contiguous stages for audio at least 20 seconds long (fewer for
   short clips). Prefer structural changes and nearby attacks at transitions.
6. Select onset-aligned taps with progressively less restrictive density and
   spacing across each difficulty. Hard and Extreme can add two-finger chords.

All choices are a function of the PCM fingerprint, algorithm version, difficulty,
variant, and note/stage position. Position-dependent lane choices vary repeated
musical passages while a replay of a saved chart remains identical. There is no
wall-clock seed or nondeterministic RNG. `variant=0` is the default; changing the
variant intentionally creates another reproducible arrangement. Persist charts
with `algorithmVersion` so future analyzer updates do not silently change an
existing song's map.

Current scope and limits:

- Taps only; holds, swipes and a playable Android engine are separate work.
- No notes are invented in silence. Difficulties increase allowed complexity;
  sparse or quiet passages can remain sparse even in the final stage.
- A generated chart cannot require three simultaneous fingers or duplicate a
  lane at the same timestamp. The strictest global event spacing is 120 ms.
- Float processing and decoding are deterministic for the same PCM; a different
  decoder's PCM output or algorithm version can yield another chart. The saved
  chart is the source of truth during gameplay.
- Automated pulse/timbre fixtures validate signal timing and basic structure.
  They do not establish musical quality on arbitrary commercial recordings.
- Tempo can have half/double-time ambiguity; onset detection can miss legato or
  quiet attacks. Per-song timing correction and tempo override remain useful.
- This initial analyzer takes PCM in memory. At 11025 Hz a five-minute mono
  recording needs about 13 MB; decoder-side downsampling is recommended.

Run `./gradlew :core:test` from the project root. Tests cover attack timing,
determinism, frequency-transition boundaries, all four difficulties, progression,
two-finger constraints, repeated passage variation, and empty/silent input.
