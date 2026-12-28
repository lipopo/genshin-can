"""Attach real V5 2D visual-waypoint 10D goal features to paired overland `trace.jsonl` logs.

Never fabricates missing fields:
- Rows with a matched real `waypoints.jsonl` frame (same session, |ts_trace - ts_wp| <= 2000ms)
  receive genuine V5-inferred 10D features (`routeBearingSin`, `routeBearingCos`, `waypointX`,
  `waypointY`, `waypointConfidence`, `waypointRisk`, `waypointWidth`, `waypointAge`,
  `waypointValid`, `goalVisible=0.0`).
- Rows without a matched visual frame (e.g. climbing/gliding or legacy 64D replay) keep
  `waypointValid=0.0` and zeroed visual fields so V9's residual gate (`enabled = valid`)
  preserves baseline invariance cleanly.
"""
from __future__ import annotations

import argparse
import base64
import json
import math
from pathlib import Path

import numpy as np
import torch

from train_waypoint import GRID_H, GRID_W, NO_POINT_CLASS, WaypointNet, load_trace


@torch.no_grad()
def infer_waypoint_map(wp_path: Path, net: WaypointNet, stack_frames: int, temp: float, device: torch.device) -> list[dict]:
    """Run V5 WaypointNet over every frame in a real waypoints.jsonl session."""
    rows = load_trace(wp_path, stack_frames)
    out: list[dict] = []
    for tick in sorted(rows):
        row, stack = rows[tick]
        delta = row["route_rad"] - row["heading_rad"]
        if not math.isfinite(delta):
            continue
        chw = np.concatenate([x.transpose(2, 0, 1) for x in stack], axis=0)
        tensor = torch.from_numpy(chw).float().unsqueeze(0).to(device) / 127.5 - 1.0
        angle = torch.tensor([[math.sin(delta), math.cos(delta)]], dtype=torch.float32, device=device)
        logits = net(tensor, angle) / temp
        probs = torch.softmax(logits, dim=1)[0].cpu().numpy()

        no_point = float(probs[NO_POINT_CLASS])
        # Restrict to Android valid ground cells (col 1..10, row 3..5)
        best_idx = -1
        best_prob = -1.0
        for r in range(3, 6):
            for c in range(1, 11):
                idx = r * GRID_W + c
                p = float(probs[idx])
                if p > best_prob:
                    best_prob = p
                    best_idx = idx

        valid = 1.0 if (no_point < 0.35 and best_prob >= 0.11 and best_prob > no_point) else 0.0
        if valid > 0.5 and best_idx >= 0:
            br, bc = best_idx // GRID_W, best_idx % GRID_W
            wx = (bc + 0.5) / GRID_W
            wy = (br + 0.5) / GRID_H
            width = sum(1 for c in range(1, 11) if float(probs[br * GRID_W + c]) >= 0.08) / 10.0
        else:
            wx, wy, width = 0.0, 0.0, 0.0

        out.append({
            "ts": int(row["ts"]),
            "session": row["session"],
            "routeBearingSin": round(math.sin(delta), 6),
            "routeBearingCos": round(math.cos(delta), 6),
            "waypointX": round(wx, 6),
            "waypointY": round(wy, 6),
            "waypointConfidence": round(best_prob if valid > 0.5 else 0.0, 6),
            "waypointRisk": round(no_point, 6),
            "waypointWidth": round(width, 6),
            "waypointValid": valid,
            "goalVisible": 0.0,  # Explicitly masked: no macro goal-visibility detector yet
        })
    return out


def match_nearest_wp(wp_list: list[dict], trace_ts: int, max_age_ms: int = 2000) -> dict | None:
    best = None
    best_dt = max_age_ms + 1
    for item in wp_list:
        dt = trace_ts - item["ts"]
        if 0 <= dt <= max_age_ms and dt < best_dt:
            best = item
            best_dt = dt
        elif -300 <= dt < 0 and abs(dt) < best_dt:
            best = item
            best_dt = abs(dt)
    if best is None:
        return None
    vg = {k: best[k] for k in (
        "routeBearingSin", "routeBearingCos", "waypointX", "waypointY",
        "waypointConfidence", "waypointRisk", "waypointWidth", "waypointValid", "goalVisible"
    )}
    vg["waypointAge"] = round(min(1.0, max(0.0, (trace_ts - best["ts"]) / float(max_age_ms))), 6)
    return vg


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--overland-dir", type=Path, required=True)
    ap.add_argument("--waypoint-ckpt", type=Path, required=True)
    ap.add_argument("--base-replay", type=Path, default=None, help="Optional legacy 64D replay JSONL to append")
    ap.add_argument("--out", type=Path, required=True)
    args = ap.parse_args()

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    raw_ckpt = torch.load(args.waypoint_ckpt, map_location=device, weights_only=False)
    state_dict = raw_ckpt["state_dict"] if isinstance(raw_ckpt, dict) and "state_dict" in raw_ckpt else raw_ckpt
    # Infer stack_frames from conv1.weight shape [out_c, 3 * stack_frames, 3, 3]
    conv1_w = state_dict.get("conv1.weight")
    inferred_k = int(conv1_w.shape[1] // 3) if conv1_w is not None else 3
    net = WaypointNet(
        stack_frames=inferred_k,
        use_direction=True,
        use_spatial=True,
        in_w=48,
        in_h=28,
    ).to(device)
    net.load_state_dict(state_dict)
    net.eval()
    # Temperature scaling is already folded into exported waypoint.pt heads when calibrated
    temp = 1.0

    args.out.parent.mkdir(parents=True, exist_ok=True)
    total = matched = valid_wp = 0
    sessions_seen: set[str] = set()
    lines_out: list[str] = []

    for run_dir in sorted(args.overland_dir.iterdir()):
        trace_p = run_dir / "trace.jsonl"
        wp_p = run_dir / "waypoints.jsonl"
        if not trace_p.is_file():
            continue
        wp_feats = infer_waypoint_map(wp_p, net, inferred_k, temp, device) if wp_p.is_file() else []
        for raw_line in trace_p.read_text(encoding="utf-8-sig").splitlines():
            if not raw_line.strip():
                continue
            row = json.loads(raw_line)
            if not isinstance(row.get("s"), list) or len(row["s"]) != 64:
                continue
            sessions_seen.add(str(row.get("session", run_dir.name)))
            vg = match_nearest_wp(wp_feats, int(row["ts"])) if wp_feats else None
            if vg is not None:
                row["visual_goal"] = vg
                matched += 1
                if vg["waypointValid"] > 0.5:
                    valid_wp += 1
            lines_out.append(json.dumps(row, ensure_ascii=False))
            total += 1

    base_added = 0
    if args.base_replay and args.base_replay.is_file():
        for raw_line in args.base_replay.read_text(encoding="utf-8-sig").splitlines():
            if not raw_line.strip():
                continue
            row = json.loads(raw_line)
            if str(row.get("session", "")) in sessions_seen:
                continue
            lines_out.append(raw_line.strip())
            base_added += 1

    args.out.write_text("\n".join(lines_out) + "\n", encoding="utf-8")
    print(json.dumps({
        "out": str(args.out),
        "overland_rows": total,
        "matched_visual_rows": matched,
        "valid_waypoint_rows": valid_wp,
        "base_replay_rows": base_added,
        "total_rows": len(lines_out),
        "overland_sessions": len(sessions_seen),
    }, indent=2))


if __name__ == "__main__":
    main()
