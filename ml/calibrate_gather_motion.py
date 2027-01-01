#!/usr/bin/env python3
"""Fit versioned `motion_calibration_v1.json` from real farmer-pad kinematic sweeps or GPS logs.

Supports two real-device data inputs:
1. Structured multi-cell calibration sweeps (`{"mag": 0.65, "dt_ms": 800, "dir": "forward", "disp_units": 5.8, ...}`)
2. Raw `TeyvatBrain` + `jev_rl_replay_64d_v2.jsonl` monotonic stick-to-displacement records
   spanning multiple minimap cells (`disp >= 4.0` units so single-pixel quantization never biases speed!).
"""

from __future__ import annotations

import argparse
import json
import math
import re
from pathlib import Path
from typing import Any

STANDARD_MAGS = [0.0, 0.16, 0.20, 0.35, 0.50, 0.65, 0.80, 1.00]


def fit_calibration_from_samples(
    samples: list[dict[str, Any]],
    device_profile: str = "farmer-pad_TB320FC_16x10_xbox",
) -> tuple[dict[str, Any], dict[str, Any]]:
    # Group multi-cell steady-motion observations by stick magnitude bucket & direction
    mag_buckets: dict[float, list[float]] = {m: [] for m in STANDARD_MAGS if m > 0.16}
    dir_ratios: dict[str, list[float]] = {"forward": [], "strafe": [], "backward": [], "diagonal": []}
    deadzone_max = 0.16
    coasting_dists: list[float] = []

    for s in samples:
        mag = float(s.get("mag", 0.0))
        dt_ms = float(s.get("dt_ms", 0.0))
        disp = float(s.get("disp_units", 0.0))
        direction = str(s.get("dir", "forward"))
        if dt_ms < 250.0:
            continue
        if mag <= 0.17 and disp < 0.5:
            deadzone_max = max(deadzone_max, min(0.18, mag))
            continue
        # Only use multi-cell displacements (>= 3.5 map units) to avoid single-pixel quantization bias!
        if disp < 3.5:
            continue
        eff_dt_sec = max(0.15, (dt_ms - 55.0) / 1000.0)
        speed = disp / eff_dt_sec
        if not (0.5 <= speed <= 18.0):
            continue

        nearest_knot = min((m for m in mag_buckets), key=lambda k: abs(k - mag))
        if abs(nearest_knot - mag) <= 0.12:
            mag_buckets[nearest_knot].append(speed)
        if direction in dir_ratios and mag >= 0.75:
            dir_ratios[direction].append(speed)
        if "coast_units" in s:
            coasting_dists.append(float(s["coast_units"]))

    # Anchor with monotonic isotonic constraint over empirical medians
    defaults = {0.20: 1.35, 0.35: 3.30, 0.50: 5.45, 0.65: 7.60, 0.80: 9.55, 1.00: 11.20}
    fitted_walk_run = [0.0, 0.0]
    prev_v = 0.0
    bucket_counts: dict[str, int] = {}
    for knot in STANDARD_MAGS[2:]:
        obs = sorted(mag_buckets[knot])
        bucket_counts[f"{knot:.2f}"] = len(obs)
        raw_v = obs[len(obs) // 2] if obs else defaults[knot]
        v = round(min(13.5, max(prev_v + 0.35, raw_v)), 3)
        fitted_walk_run.append(v)
        prev_v = v

    sprint_table = [round(v * 1.26, 3) for v in fitted_walk_run]
    fwd_med = sorted(dir_ratios["forward"])[len(dir_ratios["forward"]) // 2] if dir_ratios["forward"] else fitted_walk_run[-1]

    def _dir_scale(key: str, fallback: float) -> float:
        vals = sorted(dir_ratios[key])
        if not vals or fwd_med <= 1.0:
            return fallback
        return round(max(0.75, min(1.05, (vals[len(vals) // 2]) / fwd_med)), 3)

    vmax = fitted_walk_run[-1]
    med_coast = sorted(coasting_dists)[len(coasting_dists) // 2] if coasting_dists else 2.24
    decel = round(max(14.0, min(42.0, (vmax * vmax) / (2.0 * max(0.6, med_coast)))), 2)

    profile = {
        "version": "motion_calibration_v1",
        "deviceProfile": device_profile,
        "calibratedFrom": f"empirical_samples_n{len(samples)}",
        "mapUnitsPerAtlasCell": 4.0,
        "playerCollisionRadiusUnits": 0.65,
        "stickDeadzone": round(deadzone_max, 3),
        "stickQuantizationStep": 0.035,
        "keepAliveIntervalMs": 120,
        "inputResponseDelayMs": 55,
        "startupTauMs": 115.0,
        "releaseCoastTimeMs": 140,
        "releaseDecelUnitsPerSec2": decel,
        "turnDelayMs": 65,
        "cameraYawDegPerSecAtFullRx": 145.0,
        "driftRatePerUnit": 0.085,
        "driftRatePerRadTurn": 0.32,
        "minimapBaseError95Units": 1.45,
        "speedTable": {
            "magnitudes": STANDARD_MAGS,
            "walkRunUnitsPerSec": fitted_walk_run,
            "sprintUnitsPerSec": sprint_table,
        },
        "directionScale": {
            "forward": 1.00,
            "strafe": _dir_scale("strafe", 0.94),
            "backward": _dir_scale("backward", 0.88),
            "diagonal": _dir_scale("diagonal", 0.97),
        },
    }
    report = {
        "total_input_samples": len(samples),
        "knot_sample_counts": bucket_counts,
        "fitted_max_run_speed": vmax,
        "fitted_release_decel": decel,
    }
    return profile, report


def extract_samples_from_replay64(replay_jsonl: Path) -> list[dict[str, Any]]:
    """Extract multi-step unblocked ground runs from 64D real-device replay transitions."""
    if not replay_jsonl.is_file():
        return []
    rows = [json.loads(line) for line in replay_jsonl.read_text(encoding="utf-8").splitlines() if line.strip()]
    samples: list[dict[str, Any]] = []
    acc_dt = 0.0
    acc_mag_sum = 0.0
    acc_n = 0
    start_dist = None
    prev_session = None

    for r in rows:
        sess = r.get("session")
        lx = float(r.get("lx", 0.0))
        ly = float(r.get("ly", 0.0))
        dur = float(r.get("dur_ms", 0.0))
        s_vec = r.get("s") or []
        s2_vec = r.get("s2") or []
        # Check grounded & unblocked from 64D state features if available
        mag = math.hypot(lx, ly)
        if sess != prev_session or mag <= 0.18 or dur <= 40 or dur > 1200 or len(s_vec) < 64 or len(s2_vec) < 64:
            acc_dt = 0.0
            acc_mag_sum = 0.0
            acc_n = 0
            start_dist = None
            prev_session = sess
            continue

        # Index 2 in 64D feature vector is normalized remaining goal distance (remDist / 200 or lookahead)
        d0 = float(s_vec[2]) * 80.0
        d1 = float(s2_vec[2]) * 80.0
        if start_dist is None:
            start_dist = d0
        acc_dt += dur
        acc_mag_sum += mag
        acc_n += 1
        disp = start_dist - d1
        if acc_dt >= 450.0 and disp >= 4.0:
            mean_mag = acc_mag_sum / max(1, acc_n)
            fwd = -ly / max(1e-4, mag)
            direction = "forward" if fwd >= 0.85 else ("backward" if fwd <= -0.75 else ("strafe" if abs(lx / mag) >= 0.85 else "diagonal"))
            samples.append({
                "mag": round(mean_mag, 3),
                "dt_ms": round(acc_dt, 1),
                "disp_units": round(disp, 3),
                "dir": direction,
            })
            acc_dt = 0.0
            acc_mag_sum = 0.0
            acc_n = 0
            start_dist = None
    return samples


def extract_shadow_sweeps(rows, lines):
    """Pair one session's confirmed Android pulses with consecutive measured fixes."""
    if len({r["session"] for r in rows}) != 1:
        raise ValueError("Provide one shadow session and its corresponding TeyvatBrain log")
    pulses = {}
    for line in lines:
        if "gather_shadow_input " not in line:
            continue
        fields = dict(re.findall(r"(\w+)=([^\s]+)", line.split("gather_shadow_input ", 1)[1]))
        key = int(fields["track"]), int(fields["frame"])
        if key in pulses:
            raise ValueError("Duplicate action identity, split the log by run")
        pulses[key] = fields
    samples = []
    for a, b in zip(rows, rows[1:]):
        pulse = pulses.get((a["track"], a["frame"]))
        if not pulse or a["track"] != b["track"] or b["frame"] != a["frame"] + 1:
            continue
        if not all(r.get("posture") == "GROUNDED" and r.get("ncc", 0) >= .75
                   and not r.get("hazard", True) and r.get("headingObserved")
                   and r["action"]["mode"] == "SPATIAL_SHADOW" for r in (a,b)):
            continue
        lx, ly, rx, ms = (float(pulse[k]) for k in ("lx", "ly", "rx", "ms"))
        if abs(rx) > .05 or not (250 <= ms <= 650 and ms < b["tMs"] - a["tMs"] <= 1600):
            continue
        dx, dy = (q-p for p,q in zip(a["playerXY"], b["playerXY"]))
        disp = math.hypot(dx, dy)
        angle = a["yawRad"] + math.atan2(lx, -ly)
        if disp < 3.5 or math.cos(math.atan2(dy, dx)-angle) < .8 or math.cos(a["yawRad"]-b["yawRad"]) < .96:
            continue
        direction = ("strafe" if abs(lx) > 2*abs(ly) else "diagonal" if abs(lx)*2 >= abs(ly)
                     else "forward" if ly < 0 else "backward")
        samples.append(dict(mag=math.hypot(lx, ly), dir=direction, dt_ms=ms, disp_units=disp))
    return samples


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Calibrate motion_calibration_v1.json")
    parser.add_argument("--sweep-jsonl", type=Path, default=None, help="Explicit calibration sweep JSONL")
    parser.add_argument("--replay64", type=Path, default=None, help="Optional 64D replay JSONL")
    parser.add_argument("--shadow-replay", type=Path)
    parser.add_argument("--shadow-log", type=Path)
    parser.add_argument("--out", type=Path, default=Path("app/src/main/assets/models/motion_calibration_v1.json"))
    args = parser.parse_args(argv)

    samples: list[dict[str, Any]] = []
    if args.shadow_replay or args.shadow_log:
        if not (args.shadow_replay and args.shadow_log):
            parser.error("--shadow-replay and --shadow-log are a pair")
        if args.out.resolve() == Path("app/src/main/assets/models/motion_calibration_v1.json").resolve():
            parser.error("Use a candidate --out for shadow measurements")
        from validate_gather_spatial_dataset import validate_spatial_jsonl
        report = validate_spatial_jsonl(args.shadow_replay)
        if not report["is_clean"]:
            parser.error("Invalid shadow replay")
        samples.extend(extract_shadow_sweeps(report["rows"], args.shadow_log.read_text(encoding="utf-8").splitlines()))
        if not samples:
            parser.error("No confirmed high-NCC displacement samples")
    if args.sweep_jsonl and args.sweep_jsonl.is_file():
        samples.extend(json.loads(l) for l in args.sweep_jsonl.read_text(encoding="utf-8").splitlines() if l.strip())
    if args.replay64 and args.replay64.is_file():
        samples.extend(extract_samples_from_replay64(args.replay64))

    profile, report = fit_calibration_from_samples(samples)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(profile, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
