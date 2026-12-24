#!/usr/bin/env python3
"""Create original deterministic test music; never plays audio or fetches songs."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import shutil
import struct
import subprocess
import wave

ROOT = Path(__file__).resolve().parents[1]
RATE = 22050
DURATION = 30.0
BPM = 120.0


def make_wav(path: Path) -> dict:
    count = round(DURATION * RATE)
    # Different timbre/density at each known six-second boundary; exact beats every 0.5s.
    pcm = [0.0] * count
    onsets = []
    for beat in range(int(DURATION * BPM / 60)):
        t = beat * 60 / BPM + .12
        stage = min(4, int(t / 6))
        onsets.append(t)
        for offset in range(int(.13 * RATE)):
            sample = round(t * RATE) + offset
            if sample >= count:
                break
            x = offset / RATE
            frequency = 100 + stage * 85
            pulse = math.sin(2 * math.pi * frequency * x) * math.exp(-x * 34)
            accent = .10 * math.sin(2 * math.pi * (900 + stage * 200) * x) * math.exp(-x * 80)
            pcm[sample] += .65 * pulse + accent
        if stage >= 2:
            for offset in range(int(.04 * RATE)):
                sample = round((t + .25) * RATE) + offset
                if sample < count:
                    x = offset / RATE
                    pcm[sample] += .23 * math.sin(2 * math.pi * 2300 * x) * math.exp(-x * 100)
    with wave.open(str(path), 'wb') as output:
        output.setparams((1, 2, RATE, 0, 'NONE', 'not compressed'))
        output.writeframes(b''.join(struct.pack('<h', round(max(-1, min(1, x)) * 32767)) for x in pcm))
    return {'durationSeconds': DURATION, 'sampleRate': RATE, 'bpm': BPM,
            'sectionBoundariesSeconds': [0, 6, 12, 18, 24, 30], 'mainOnsetsSeconds': onsets,
            'provenance': 'Original procedurally generated test audio; no commercial recording.'}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--wav-only', action='store_true')
    args = parser.parse_args()
    output = ROOT / '.local' / 'fixtures'
    output.mkdir(parents=True, exist_ok=True)
    wav = output / 'pulse-fixture.wav'
    reference = make_wav(wav)
    files = [wav]
    if not args.wav_only:
        lame = shutil.which('lame')
        if not lame:
            raise SystemExit('MP3 fixtures require LAME: brew install lame (or use --wav-only).')
        for name, options in [('cbr', ['--cbr', '-b', '128']), ('vbr', ['-V', '3'])]:
            mp3 = output / f'pulse-fixture-{name}.mp3'
            subprocess.run([lame, '--silent', *options, str(wav), str(mp3)], check=True)
            files.append(mp3)
    reference['sha256'] = {f.name: hashlib.sha256(f.read_bytes()).hexdigest() for f in files}
    (output / 'reference.json').write_text(json.dumps(reference, indent=2) + '\n')
    # Generated assets are ignored; reproducible scripts, not binary songs, are committed.
    assets = ROOT / 'app' / 'src' / 'androidTest' / 'assets'
    assets.mkdir(parents=True, exist_ok=True)
    for path in files:
        shutil.copyfile(path, assets / path.name)
    print(f'Created {len(files)} silent-on-host audio fixtures in {output}')


if __name__ == '__main__':
    main()
