#!/usr/bin/env python3
"""Create original codec fixtures without any audio device or external recording.

Run explicitly; generated .fixture assets and the manifest are frozen test inputs.
Do not regenerate in response to a failing decoder/mapper assertion.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct
import subprocess
import tempfile
import wave

RATE = 48_000
DURATION = 12.5
ATTACKS = [1 + i * .5 for i in range(8)] + [7 + i * .5 for i in range(10)]


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--ffmpeg", default="ffmpeg")
    parser.add_argument("--output", type=Path,
                        default=Path(__file__).resolve().parents[1] / "assets/encoded-formats")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    payload = bytearray(round(RATE * DURATION) * 4)
    for event, start in enumerate(ATTACKS):
        for frame in range(round(.18 * RATE)):
            t = frame / RATE
            # Independent 3ms attack, exponential decay, smooth 20ms release.
            envelope = min(1, t / .003) * math.exp(-t / .038) * min(1, (.18 - t) / .020)
            body = (.48 * math.sin(2 * math.pi * 150 * t)
                    + .25 * math.sin(2 * math.pi * (630 + 70 * (event % 3)) * t)
                    + .18 * math.sin(2 * math.pi * 1840 * t)) * envelope
            left, right = body * .92, body * .68
            struct.pack_into("<hh", payload, (round(start * RATE) + frame) * 4,
                             round(left * 32767), round(right * 32767))
    variants = [
        ("aac-m4a", "m4a", "audio/mp4a-latm", ["-c:a", "aac", "-b:a", "96k", "-f", "ipod"]),
        ("opus-webm", "webm", "audio/opus", ["-c:a", "opus", "-strict", "-2", "-b:a", "96k", "-f", "webm"]),
        ("opus-ogg", "ogg", "audio/opus", ["-c:a", "opus", "-strict", "-2", "-b:a", "96k", "-f", "ogg"]),
        ("flac", "flac", "audio/flac", ["-c:a", "flac", "-compression_level", "8", "-f", "flac"]),
    ]
    manifest = {
        "schema_version": 1,
        "provenance": "Original synthesized percussion; no external/user audio; no audio output invoked.",
        "ffmpeg_version": subprocess.check_output([args.ffmpeg, "-version"], text=True).splitlines()[0],
        "generator_sha256": digest(Path(__file__)),
        "sample_rate": RATE, "channels": 2, "duration_seconds": DURATION,
        "attack_seconds": ATTACKS, "attack_duration_seconds": .18,
        "timing_tolerance_seconds": .040, "duration_tolerance_seconds": .060,
        "fixtures": [],
    }
    with tempfile.TemporaryDirectory(prefix="pulselane-codec-fixture-") as temp:
        source = Path(temp) / "authored.wav"
        with wave.open(str(source), "wb") as output:
            output.setnchannels(2)
            output.setsampwidth(2)
            output.setframerate(RATE)
            output.writeframes(payload)
        manifest["authored_wav_sha256"] = digest(source)
        for identifier, extension, mime, encoder in variants:
            destination = args.output / (identifier + ".fixture")
            options = ["-map_metadata", "-1", "-fflags", "+bitexact", "-flags:a", "+bitexact"] + encoder
            subprocess.run([args.ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                            "-i", str(source), "-vn"] + options + [str(destination)], check=True)
            manifest["fixtures"].append({"id": identifier, "asset": destination.name, "extension": extension,
                                         "mime": mime, "bytes": destination.stat().st_size,
                                         "sha256": digest(destination), "encoding_options": options})
    (args.output / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(json.dumps({"total_bytes": sum(f["bytes"] for f in manifest["fixtures"]),
                      "fixtures": manifest["fixtures"]}, indent=2))


if __name__ == "__main__":
    main()
