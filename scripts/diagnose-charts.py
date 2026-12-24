#!/usr/bin/env python3
"""Read-only musical diagnostics for saved host maps, not a quality certificate.

No audio decoding, playback, network, third-party packages, or generator changes.
Grid support is a periodic-consistency proxy, not annotated reference BPM.
"""
import argparse
from collections import Counter
import json
import math
from pathlib import Path
import statistics

LEVELS = ("easy", "normal", "hard", "extreme")


def grid_fit(onsets, bpm, tolerance=0.020, subdivision=2):
    """Maximum onset-strength mass within ±tolerance of a constant periodic grid.

    Optimize phase exactly using a circular sliding window over onset phases.
    Search uses all onsets: the returned support is descriptive, not held-out.
    """
    period = 60.0 / bpm / subdivision
    phases = sorted((o["timeSeconds"] % period, o["strength"]) for o in onsets)
    total = sum(weight for _, weight in phases)
    if not phases or total <= 0:
        return {"support": 0.0, "phase_seconds": 0.0}
    assert 2 * tolerance < period
    doubled = phases + [(phase + period, weight) for phase, weight in phases]
    left, mass, best_mass, best_phase = 0, 0.0, -1.0, 0.0
    for right, (phase, weight) in enumerate(doubled):
        mass += weight
        while phase - doubled[left][0] > 2 * tolerance or right - left + 1 > len(phases):
            mass -= doubled[left][1]
            left += 1
        if left < len(phases) and mass > best_mass:
            best_mass = mass
            best_phase = ((doubled[left][0] + phase) / 2) % period
    return {"support": min(1.0, best_mass / total), "phase_seconds": best_phase}


def conditional_lane_entropy(notes):
    # Single tap charts only; this measures predictability, not musical correctness.
    lane_pairs = Counter((a["lane"], b["lane"]) for a, b in zip(notes, notes[1:]))
    previous_counts = Counter()
    for (previous, _), count in lane_pairs.items():
        previous_counts[previous] += count
    total = sum(lane_pairs.values())
    return -sum(count / total * math.log2(count / previous_counts[previous])
                for (previous, _), count in lane_pairs.items()) if total else 0.0


def diagnose(directory):
    analysis = json.loads((directory / "analysis.json").read_text())
    charts = {level: json.loads((directory / f"{level}.json").read_text()) for level in LEVELS}
    onsets = analysis["onsets"]
    onset_by_ms = {round(o["timeSeconds"] * 1000): o for o in onsets}
    times = {level: {round(n["timeSeconds"] * 1000) for n in chart["notes"]}
             for level, chart in charts.items()}
    bpm = analysis["estimatedBpm"]
    tempo = None
    if bpm is not None and onsets:
        original = grid_fit(onsets, bpm)
        choices = [(bpm + step / 10, grid_fit(onsets, bpm + step / 10))
                   for step in range(-30, 31) if bpm + step / 10 > 0]
        refined, best = max(choices, key=lambda item: (item[1]["support"], -abs(item[0] - bpm)))
        tempo = {"stored_bpm": bpm, "original_grid": original,
                 "best_nearby_bpm": refined, "best_nearby_grid": best,
                 "support_gain_percentage_points": 100 * (best["support"] - original["support"])}
    levels = {}
    for level, chart in charts.items():
        chosen = [o["strength"] for t, o in onset_by_ms.items() if t in times[level]]
        rejected = [o["strength"] for t, o in onset_by_ms.items() if t not in times[level]]
        levels[level] = {
            "notes": len(chart["notes"]), "tap_groups": len(times[level]),
            "selected_onset_mean_strength": statistics.mean(chosen) if chosen else None,
            "rejected_onset_mean_strength": statistics.mean(rejected) if rejected else None,
            "unmatched_tap_groups": len(times[level] - onset_by_ms.keys()),
            "stages": [{
                "index": stage["index"], "start": stage["startSeconds"], "end": stage["endSeconds"],
                "notes_per_second": sum(n["stage"] == stage["index"] for n in chart["notes"]) /
                                    (stage["endSeconds"] - stage["startSeconds"]),
                "candidate_onsets": sum(stage["startSeconds"] <= o["timeSeconds"] < stage["endSeconds"] for o in onsets),
            } for stage in chart["stages"]],
        }
        if level in ("easy", "normal"):
            levels[level]["next_lane_entropy_bits"] = conditional_lane_entropy(chart["notes"])
    nesting = {}
    for lower, higher in zip(LEVELS, LEVELS[1:]):
        missing = times[lower] - times[higher]
        nesting[f"{lower}_to_{higher}"] = {
            "lower_tap_groups": len(times[lower]), "missing_in_higher": len(missing),
            "missing_fraction": len(missing) / len(times[lower]) if times[lower] else 0.0,
        }
    boundaries = []
    candidates = analysis["boundaryCandidates"]
    for stage in charts["normal"]["stages"][1:]:
        time = stage["startSeconds"]
        nearest = min(candidates, key=lambda c: abs(c["timeSeconds"] - time)) if candidates else None
        boundaries.append({"time": time,
                           "nearest_novelty_candidate_seconds": abs(nearest["timeSeconds"] - time) if nearest else None,
                           "nearest_novelty_candidate_strength": nearest["strength"] if nearest else None,
                           "equal_fifth_target_seconds": analysis["durationSeconds"] * stage["index"] / 5})
    return {"id": directory.name, "algorithm_version": charts["normal"]["algorithmVersion"],
            "duration_seconds": analysis["durationSeconds"], "onsets": len(onsets),
            "boundary_candidates": len(candidates), "tempo_consistency": tempo,
            "levels": levels, "difficulty_overlap": nesting, "selected_boundaries": boundaries}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", type=Path, default=Path(".local/logs/corpus-host"))
    parser.add_argument("--output", type=Path, default=Path(".local/logs/chart-quality-diagnostics.json"))
    args = parser.parse_args()
    # Two independent hand-chosen phase fixtures, including circular wrapping.
    assert grid_fit([{"timeSeconds": t, "strength": 1} for t in (0.01, 0.26, 0.51, 0.76)], 120)["support"] > 0.999
    assert grid_fit([{"timeSeconds": t, "strength": 1} for t in (0.249, 0.251, 0.749, 0.751)], 120)["support"] > 0.999
    tracks = [diagnose(path) for path in sorted(args.input.iterdir()) if path.is_dir() and (path / "analysis.json").is_file()]
    report = {
        "method": "Read-only saved-analysis diagnostics; no listening or annotated tempo references",
        "grid": {"subdivision": 2, "tolerance_ms": 20, "nearby_search_bpm": 3, "search_step_bpm": 0.1},
        "caveat": "Phase/BPM search is an in-sample periodicity proxy; it does not prove perceived beat, metrum, phrasing, or musical quality.",
        "tracks": tracks,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    print("Track | stored BPM / grid support | nearby BPM / support | Easy times absent in Normal")
    for track in tracks:
        tempo = track["tempo_consistency"]
        if tempo:
            print(f"{track['id']} | {tempo['stored_bpm']:g} / {tempo['original_grid']['support']:.1%} | "
                  f"{tempo['best_nearby_bpm']:g} / {tempo['best_nearby_grid']['support']:.1%} | "
                  f"{track['difficulty_overlap']['easy_to_normal']['missing_fraction']:.1%}")
    print(f"Saved {len(tracks)} track diagnostics to {args.output}")


if __name__ == "__main__":
    main()
