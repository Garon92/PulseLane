#!/usr/bin/env python3
"""Plot saved analysis/charts without audio playback or a GUI.

Requires matplotlib in a local analysis environment. These plots describe detected events
and selected notes, not source waveform energy or independently annotated musical truth.
"""
import argparse
import json
import os
from pathlib import Path
# Bundled DejaVu fonts make the output portable and avoid scanning host font services.
os.environ.setdefault("MPL_IGNORE_SYSTEM_FONTS", "1")
os.environ.setdefault("MPLCONFIGDIR", str(Path(".local/matplotlib").resolve()))
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.ticker import MultipleLocator

LEVELS = ("easy", "normal", "hard", "extreme")
LANES = ("#087f8c", "#8056b3", "#cb6e21")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("track", help="Saved corpus directory identifier")
    parser.add_argument("--input", type=Path, default=Path(".local/logs/corpus-host"))
    parser.add_argument("--diagnostics", type=Path, default=Path(".local/logs/chart-quality-diagnostics.json"))
    parser.add_argument("--output", type=Path, default=Path(".local/logs/chart-plots"))
    parser.add_argument("--start", type=float, default=None)
    parser.add_argument("--window", type=float, default=8.0)
    args = parser.parse_args()
    source = args.input / args.track
    analysis = json.loads((source / "analysis.json").read_text())
    charts = {level: json.loads((source / f"{level}.json").read_text()) for level in LEVELS}
    diagnostics = next(t for t in json.loads(args.diagnostics.read_text())["tracks"] if t["id"] == args.track)
    duration = analysis["durationSeconds"]
    start = min(max(0.0, args.start if args.start is not None else duration * 0.65), duration)
    end = min(duration, start + args.window)
    if end <= start:
        parser.error("The selected window must overlap the song")
    fig, axes = plt.subplots(7, 1, figsize=(15, 13), constrained_layout=True,
                             gridspec_kw={"height_ratios": [1.2, 1, 1, 1, 1, 1.3, 1.3]})
    fig.suptitle(f"{args.track} | {charts['normal']['algorithmVersion']}\nDetected onsets, saved notes and periodicity diagnostics", fontsize=16)
    onsets = analysis["onsets"]
    axes[0].vlines([o["timeSeconds"] for o in onsets], 0, [o["strength"] for o in onsets], color="#536475", linewidth=0.65)
    axes[0].set_ylabel("Detected\nstrength")
    for index, level in enumerate(LEVELS, 1):
        chart = charts[level]
        axis = axes[index]
        for lane, color in enumerate(LANES):
            axis.plot([n["timeSeconds"] for n in chart["notes"] if n["lane"] == lane],
                      [lane] * sum(n["lane"] == lane for n in chart["notes"]),
                      linestyle="none", marker="|", markersize=5, color=color)
        axis.set_yticks([0, 1, 2], ["L", "C", "R"])
        axis.set_ylim(-0.7, 2.7)
        axis.set_ylabel(f"{level}\n{len(chart['notes'])} notes")
    for axis in axes[:5]:
        axis.set_xlim(0, duration)
        for stage in charts["normal"]["stages"]:
            axis.axvspan(stage["startSeconds"], stage["endSeconds"], color="#467e9d", alpha=0.05 if stage["index"] % 2 == 0 else 0.13)
            if stage["index"]:
                axis.axvline(stage["startSeconds"], color="#627786", linewidth=0.6, linestyle="--")
        axis.axvspan(start, end, facecolor="none", edgecolor="#b3424c", linewidth=1)
        axis.grid(axis="x", alpha=0.15)
    axes[4].set_xlabel("Song time (s); dashed lines = saved stage boundaries, red outline = detail window")
    selected = [o for o in onsets if start <= o["timeSeconds"] <= end]
    tempo = diagnostics["tempo_consistency"]
    for axis, candidate, title in zip(axes[5:], ("original_grid", "best_nearby_grid"), ("Stored BPM", "Nearby diagnostic candidate")):
        axis.vlines([o["timeSeconds"] for o in selected], 0, [o["strength"] for o in selected], color="#243d51", linewidth=1.5)
        if tempo:
            bpm = tempo["stored_bpm"] if candidate == "original_grid" else tempo["best_nearby_bpm"]
            fit = tempo[candidate]
            period = 60 / bpm / 2
            phase = fit["phase_seconds"]
            first = int((start - phase) // period)
            last = int((end - phase) // period) + 1
            for beat in range(first, last + 1):
                at = phase + beat * period
                axis.axvspan(at - .020, at + .020, color="#d95f34", alpha=0.18)
            axis.set_title(f"{title}: {bpm:g} BPM | whole-song onset support {fit['support']:.1%} | orange = eighth-note grid +/-20 ms", fontsize=10, loc="left")
        else:
            axis.set_title("No periodicity estimate", fontsize=10, loc="left")
        axis.set_xlim(start, end)
        axis.set_ylim(0, 1.05)
        axis.set_ylabel("Detected\nstrength")
        axis.xaxis.set_major_locator(MultipleLocator(1))
    axes[-1].set_xlabel("Song time (s). Grid fit uses these same onsets: it is a consistency proxy, not a musical reference.")
    fig.text(.5, -.012, "No audio playback. Onset strength is not waveform energy. No reference beat/phrase annotations or listening evaluation.", ha="center", fontsize=10)
    args.output.mkdir(parents=True, exist_ok=True)
    target = args.output / f"{args.track}-baseline.png"
    fig.savefig(target, dpi=130, bbox_inches="tight")
    plt.close(fig)
    print(target.resolve())


if __name__ == "__main__":
    main()
