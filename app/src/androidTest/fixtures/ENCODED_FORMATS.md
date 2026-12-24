# Original encoded-format regression fixtures

`generate-codec-fixtures.py` synthesizes a 12.5s stereo/48kHz signal with 18
hand-scheduled percussion attacks, a silent intro, a long middle gap and a silent
tail. No existing song or external recording is used. It never opens an audio
output. The uncompressed source is temporary; the four small encoded `.fixture`
files and their hashes in `assets/encoded-formats/manifest.json` are frozen inputs.
The `.fixture` suffix keeps original synthetic test assets separate from ignored
user audio. Android identifies the real container and codec from their bytes.

Initial generation used the existing bundled FFmpeg 6.0-5-6.0 from LosslessCut.
Its native Opus encoder is marked experimental; these are valid Opus container
fixtures, not a claim about every YouTube encoder profile. The script records
the exact encoding options, generator hash and uncompressed WAV hash. Do not
regenerate audio or relax timing thresholds in response to test results.

`EncodedFormatsInstrumentedTest` has four actual Android cases: AAC in M4A,
Opus in WebM, Opus in Ogg, and FLAC. Each requires all 18 physical attacks within
40ms in the analyzer candidate union. Every generated head must be within 40ms
of an authored attack; Extreme variants 0 and 3 must retain at least 16/18.
Duration tolerance is 60ms. The expected schedule is never shifted to a detected
first onset. Stored charts must exactly match independent Android decoding and
regeneration, including deterministic variants. Duplicate encoded bytes under a
new filename must preserve the song ID and map bytes; cancellation must publish
nothing.

The same test compares every prepared/streamed PCM byte and backward seeks, then
uses a fresh streaming decoder with the production guarded AudioTrack. It checks
the submitted prefix against independently prepared PCM, a real advancing native
head and native EOF for a tail containing actual attacks. No autoplay is used.
It does not prove physical speaker latency, all codec profiles, networking,
provider availability, downloader execution or foreground-service UI behavior.

Run only through the project's owned silent emulator. Root orchestration supplies
the existing owner token; there is no host audio or volume adjustment:

```
adb -s "$SERIAL" shell am instrument -w -r \
  -e silentAudioTests true -e encodedFormatsQa true \
  -e encodedFormatsOwnerToken "$OWNER" \
  -e class cz.garon.pulselane.EncodedFormatsInstrumentedTest \
  cz.garon.pulselane.test/androidx.test.runner.AndroidJUnitRunner
```

Four `files/encoded-format-*-report.json` outputs contain source/PCM hashes,
coverage, playback-index details, native EOF evidence and cleanup outcomes.
These reports are private test evidence, not additional library songs.

The first Android run exposed two incorrect test assumptions, without changing
the frozen audio or timing criteria. AAC/M4A and Opus/WebM passed. Ogg/Opus decoded
stereo with channel mask 3; the existing playback compatibility policy treats the
public mask as Java-domain data (Java stereo is 12) and deliberately uses a mono
float mean. The test now checks that exact fallback reason, the original two
decoded channels and every resulting sample against an independently calculated
arithmetic mean. It reports this loss of stereo explicitly. Direct playback
still requires two channels and now also compares every byte against a separate
raw decoder pass.

FLAC is decoded inside the AOSP extractor, which can expose its track as
`audio/raw`; this is distinct from the encoded file MIME. The test accepts raw
only for the hash-pinned FLAC fixture, additionally checking its `fLaC` signature
and original stereo/48k format. See the
[AOSP FLAC extractor](https://android.googlesource.com/platform/frameworks/av/+/6214eb6120fb2aef06af02e7c0efb9f217da4c16/media/module/extractors/flac/FLACExtractor.cpp).
Neither correction counts as a successful native rerun until its full PCM,
timing, import and AudioTrack assertions actually finish.
