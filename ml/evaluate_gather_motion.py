#!/usr/bin/env python3
"""Offline evaluator comparing legacy fixed-pulse motion vs quintic smooth Dead-Reckoning control."""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
from typing import Any


def quintic_s(u: float) -> float:
    u = max(0.0, min(1.0, u))
    return (u ** 3) * (10.0 - 15.0 * u + 6.0 * u * u)


def quintic_ds(u: float) -> float:
    u = max(0.0, min(1.0, u))
    om = 1.0 - u
    return 30.0 * u * u * om * om


def evaluate_motion_profile(calib_path: Path) -> dict[str, Any]:
    calib = json.loads(calib_path.read_text(encoding="utf-8"))
    vmax = float(calib["speedTable"]["walkRunUnitsPerSec"][-1])
    decel = float(calib["releaseDecelUnitsPerSec2"])
    delay_s = float(calib["inputResponseDelayMs"]) / 1000.0

    distances = [1.8, 3.5, 6.0, 10.0, 14.0]
    legacy_overshoots: list[float] = []
    quintic_overshoots: list[float] = []
    legacy_jerks: list[float] = []
    quintic_jerks: list[float] = []

    for d in distances:
        # Legacy pulse: speed = 0.72 (<7u) or 0.92 (>=7u), hold = clamp(d*36ms, 175..460ms), sudden step stop
        leg_v = vmax * (0.68 if d < 7.0 else 0.92)
        hold_s = max(0.175, min(0.460, d * 0.036))
        coast = leg_v * delay_s + (leg_v * leg_v) / (2.0 * decel)
        # Simulate pulse series until within 1.4u
        pos = 0.0
        pulses = 0
        while d - pos > 1.4 and pulses < 8:
            rem = d - pos
            hs = max(0.175, min(0.460, rem * 0.036))
            lv = vmax * (0.68 if rem < 7.0 else 0.92)
            pos += lv * hs + coast * 0.65
            pulses += 1
        legacy_overshoots.append(max(0.0, pos - d))
        legacy_jerks.append(pulses * (leg_v / 0.04))

        # Quintic smooth segment targeting stand backoff with v(1) = 0 (zero terminal coasting!)
        seg_t = max(0.22, (1.875 * d) / (vmax * 0.82))
        terminal_v = (d / seg_t) * quintic_ds(1.0)
        q_coast = terminal_v * delay_s + (terminal_v * terminal_v) / (2.0 * decel)
        quintic_overshoots.append(q_coast)
        # Analytical integrated squared jerk of quintic minimum-jerk curve: 720 * L^2 / T^5 -> finite smooth
        quintic_jerks.append(math.sqrt(720.0) * d / (seg_t ** 2.5) * 0.04)

    return {
        "calibration_version": calib["version"],
        "max_run_speed_u_s": vmax,
        "test_distances_u": distances,
        "legacy_mean_overshoot_u": round(sum(legacy_overshoots) / len(legacy_overshoots), 4),
        "quintic_mean_overshoot_u": round(sum(quintic_overshoots) / len(quintic_overshoots), 4),
        "legacy_jerk_index": round(sum(legacy_jerks) / len(legacy_jerks), 3),
        "quintic_jerk_index": round(sum(quintic_jerks) / len(quintic_jerks), 3),
        "endpoint_boundary_ok": abs(quintic_s(0.0)) < 1e-7 and abs(quintic_s(1.0) - 1.0) < 1e-7 and abs(quintic_ds(0.5) - 1.875) < 1e-7,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Evaluate calibrated quintic vs legacy pulse motion")
    parser.add_argument("--calib", type=Path, default=Path("app/src/main/assets/models/motion_calibration_v1.json"))
    args = parser.parse_args(argv)
    print(json.dumps(evaluate_motion_profile(args.calib), indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
