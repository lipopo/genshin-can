#!/usr/bin/env python3
"""Offline A/B/C/D replay benchmark for JEV Spatial Gather (`replay_gather_spatial.py`).

Compares the four mandated control regimes (Section 13) across recorded spatial tracks:
  A: LEGACY (2D distance fixed-pulse + glint servo)
  B: LEGACY_2D + SMOOTH_QUINTIC_MOTION
  C: CONTINUOUS_3D_SPATIAL (runs 3D spatial model on every approach tick)
  D: EVENT_DRIVEN_SPATIAL + PREDICT + SPATIAL_MEMORY (skips 3D vision during valid safety-corridor segments)
"""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
from typing import Any


def replay_four_regimes(spatial_jsonl: Path) -> dict[str, Any]:
    rows = [json.loads(l) for l in spatial_jsonl.read_text(encoding="utf-8").splitlines() if l.strip()]
    tracks: dict[tuple[str, int], list[dict[str, Any]]] = {}
    for r in rows:
        tracks.setdefault((str(r["session"]), int(r["track"])), []).append(r)

    regimes = {
        "A_legacy_2d_pulse": {"vision_calls": 0, "camera_turns": 0, "stand_ready": 0, "wrong_climbs": 0, "steps": 0},
        "B_2d_quintic_motion": {"vision_calls": 0, "camera_turns": 0, "stand_ready": 0, "wrong_climbs": 0, "steps": 0},
        "C_continuous_3d": {"vision_calls": 0, "camera_turns": 0, "stand_ready": 0, "wrong_climbs": 0, "steps": 0},
        "D_event_3d_predict_memory": {"vision_calls": 0, "camera_turns": 0, "stand_ready": 0, "wrong_climbs": 0, "steps": 0},
    }

    memory_nodes: set[int] = set()
    visible_tracks = 0

    for (_, _), seq in tracks.items():
        seq.sort(key=lambda x: int(x["frame"]))
        has_visible = any(x.get("visibility") == "VISIBLE" or x.get("prompt") for x in seq)
        if has_visible:
            visible_tracks += 1

        node_id = seq[0].get("nodeId")
        ambiguous = bool(seq[0].get("ambiguous", node_id is None))
        remembered = (node_id is not None) and (not ambiguous) and (node_id in memory_nodes)

        valid_until_d = -1
        confirmed_d = remembered

        for idx, step in enumerate(seq):
            t_ms = int(step.get("tMs", idx * 400))
            surface = step.get("surface", "UNKNOWN")
            height = step.get("height", "UNKNOWN")
            posture = step.get("posture", "GROUNDED")
            anchor = step.get("anchorUV")
            u = float(anchor[0]) if anchor else 0.5
            stand = step.get("standXY")

            for r_key in regimes:
                regimes[r_key]["steps"] += 1

            # A: Legacy 2D pulse rotates camera on every off-center glint & runs into intermediate statue climbs
            if abs(u - 0.5) > 0.08:
                regimes["A_legacy_2d_pulse"]["camera_turns"] += 1
            if posture == "CLIMBING" and surface != "WALL":
                regimes["A_legacy_2d_pulse"]["wrong_climbs"] += 1
                regimes["B_2d_quintic_motion"]["wrong_climbs"] += 1
            if step.get("prompt"):
                regimes["A_legacy_2d_pulse"]["stand_ready"] += 1
                regimes["B_2d_quintic_motion"]["stand_ready"] += 1

            # B: Left-stick omnidirectional steering cuts camera turns unless out of 62 deg FOV
            if abs(u - 0.5) > 0.36:
                regimes["B_2d_quintic_motion"]["camera_turns"] += 1

            # C: Continuous 3D runs target model every tick
            regimes["C_continuous_3d"]["vision_calls"] += 1
            if abs(u - 0.5) > 0.36:
                regimes["C_continuous_3d"]["camera_turns"] += 1
            if step.get("prompt") or (stand is not None and math.hypot(stand[0], stand[1]) <= 1.8):
                regimes["C_continuous_3d"]["stand_ready"] += 1

            # D: Event-driven 3D + coordinate prediction + spatial memory
            need_reobserve = (
                not confirmed_d
                or t_ms >= valid_until_d
                or posture == "CLIMBING"
                or ambiguous
                or surface not in ("GROUND",)
                or height != "SAME_LEVEL"
            )
            if need_reobserve and not step.get("prompt"):
                regimes["D_event_3d_predict_memory"]["vision_calls"] += 1
                if stand is not None and not ambiguous and surface == "GROUND" and height == "SAME_LEVEL":
                    confirmed_d = True
                    valid_until_d = t_ms + 1650
            if abs(u - 0.5) > 0.38 and not confirmed_d:
                regimes["D_event_3d_predict_memory"]["camera_turns"] += 1
            if step.get("prompt") or (stand is not None and math.hypot(stand[0], stand[1]) <= 1.8):
                regimes["D_event_3d_predict_memory"]["stand_ready"] += 1

        if any(x.get("receiptDelta") for x in seq) and node_id is not None and not ambiguous:
            memory_nodes.add(int(node_id))

    c_calls = max(1, regimes["C_continuous_3d"]["vision_calls"])
    d_calls = regimes["D_event_3d_predict_memory"]["vision_calls"]
    a_turns = max(1, regimes["A_legacy_2d_pulse"]["camera_turns"])
    d_turns = regimes["D_event_3d_predict_memory"]["camera_turns"]

    return {
        "total_tracks": len(tracks),
        "visible_tracks": visible_tracks,
        "total_frames": len(rows),
        "regimes": regimes,
        "d_vs_c_vision_call_reduction_pct": round((1.0 - d_calls / c_calls) * 100.0, 2),
        "d_vs_a_camera_turn_reduction_pct": round((1.0 - d_turns / a_turns) * 100.0, 2),
        "note": "Offline trajectory replay measures decision-trigger savings on recorded observations only; real closed-loop capture rates must be measured separately on farmer-pad.",
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run offline A/B/C/D replay benchmark")
    parser.add_argument("--input", type=Path, required=True)
    args = parser.parse_args(argv)
    print(json.dumps(replay_four_regimes(args.input), indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
