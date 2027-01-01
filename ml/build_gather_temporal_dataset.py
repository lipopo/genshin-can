#!/usr/bin/env python3
"""Build temporal 2-frame paired tensors + per-head validity masks for JevSpatialGatherV1.

Pairs each frame `(session, track, frame)` with its preceding frame in the same `(session, track)`
(or repeats self on cold start, matching Android `GatherSpatialPerception` 100%) and applies
leak-free connected-component session + spatial-cluster splitting.
"""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
from typing import Any

from validate_gather_spatial_dataset import split_leak_free, validate_spatial_jsonl

WALL_FLORA_MATERIALS = {"慕风蘑菇", "琉璃袋", "清心", "劫波莲", "石珀", "夜泊石"}
HEIGHT_TO_IDX = {"SAME_LEVEL": 0, "ABOVE": 1, "BELOW": 2, "UNKNOWN": 3}
SURFACE_TO_IDX = {
    "GROUND": 0,
    "WALL": 1,
    "TREE": 2,
    "ROOF": 3,
    "CLIFF": 4,
    "WATER_EDGE": 5,
    "UNKNOWN": 6,
}


def build_temporal_records(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    by_track: dict[tuple[str, int], list[dict[str, Any]]] = {}
    for r in rows:
        by_track.setdefault((str(r["session"]), int(r["track"])), []).append(r)

    temporal: list[dict[str, Any]] = []
    for seq in by_track.values():
        seq.sort(key=lambda x: int(x["frame"]))
        for i, cur in enumerate(seq):
            prev = seq[i - 1] if i > 0 and 0 < int(cur["tMs"]) - int(seq[i - 1]["tMs"]) <= 3000 else cur
            ctx_cur = cur.get("rgb48x28")
            ctx_prev = prev.get("rgb48x28") or ctx_cur
            if not ctx_cur:
                continue

            anchor = cur.get("anchorUV")
            vis = cur.get("visibility", "NOT_VISIBLE")
            present = 1.0 if (anchor is not None and vis in ("VISIBLE", "PARTIAL_OCCLUDED")) else 0.0
            height_name = cur.get("height", "UNKNOWN")
            surface_name = cur.get("surface", "UNKNOWN")
            stand_xy = cur.get("standXY")
            can_stand = bool(cur.get("_can_supervise_stand", False)) and stand_xy is not None
            # On-device estimates are inputs, not independent teacher labels. Keep
            # every observation for pairing and spatial split isolation, even if
            # its only use is as the previous frame of a supervised example.
            replay = "standSource" in cur

            cat_xy = cur.get("catalogOffsetXY") or cur.get("targetXY")
            rel_dx = float(cat_xy[0]) if isinstance(cat_xy, list) and len(cat_xy) == 2 else 0.0
            rel_dy = float(cat_xy[1]) if isinstance(cat_xy, list) and len(cat_xy) == 2 else 0.0
            planar_dist = math.hypot(rel_dx, rel_dy)
            yaw = float(cur.get("yawRad", 0.0))
            rel_bearing = math.atan2(rel_dy, rel_dx) - yaw if planar_dist > 1e-3 else 0.0
            ncc = max(0.0, min(1.0, float(cur.get("ncc", 0.75))))
            is_wall_flora = 1.0 if str(cur.get("material", "")) in WALL_FLORA_MATERIALS else 0.0
            is_climb = 1.0 if cur.get("posture") == "CLIMBING" else 0.0

            rec = {
                "session": cur["session"],
                "track": cur["track"],
                "frame": cur["frame"],
                "originXY": cur["playerXY"] if cur.get("standSource") else cur["originXY"],
                "material": cur["material"],
                "prev_rgb48x28": ctx_prev,
                "cur_rgb48x28": ctx_cur,
                "roi24x24": cur.get("roi24x24"),
                "kinematic8": [
                    max(-1.0, min(1.0, rel_dx / 20.0)),
                    max(-1.0, min(1.0, rel_dy / 20.0)),
                    float(math.sin(rel_bearing)),
                    float(math.cos(rel_bearing)),
                    max(0.0, min(1.0, planar_dist / 20.0)),
                    ncc,
                    is_wall_flora,
                    is_climb,
                ],
                "labels": {
                    "present": present,
                    "anchor_u": float(anchor[0]) if anchor else 0.5,
                    "anchor_v": float(anchor[1]) if anchor else 0.5,
                    "rel_depth": float(cur["relDepth"]) if cur.get("relDepth") is not None else 0.5,
                    "approach_trend": float(cur.get("approachTrend", 0.0)),
                    "height_idx": HEIGHT_TO_IDX[height_name],
                    "surface_idx": SURFACE_TO_IDX[surface_name],
                    "stand_dx": float(stand_xy[0]) if can_stand else 0.0,
                    "stand_dy": float(stand_xy[1]) if can_stand else 0.0,
                    "clear_len": float(cur.get("clearLength", 0.0)),
                    "half_width": float(cur.get("halfWidth", 1.6)),
                },
                "masks": {
                    "detect": float(not replay),
                    "anchor": float(not replay and present > .5),
                    "depth": float(not replay and cur.get("relDepth") is not None),
                    "height": float(not replay) * (1.0 if height_name != "UNKNOWN" else 0.25),
                    "surface": float(not replay) * (1.0 if surface_name != "UNKNOWN" else 0.25),
                    "stand": 1.0 if can_stand else 0.0,
                    "corridor": float(can_stand and not replay),
                },
            }
            temporal.append(rec)
    return temporal


def stand_counts(splits):
    return {name: {
        "eligible": sum(int(r["masks"]["stand"]) for r in rows),
        "nonzero": sum(1 for r in rows if r["masks"]["stand"]
                       and any(r["labels"][k] for k in ("stand_dx", "stand_dy"))),
    } for name, rows in splits.items() if name in ("train", "val", "test")}


def training_splits(rows, min_stand=0):
    # Optimizer seeds must not change which real-world sessions are held out.
    splits = split_leak_free(build_temporal_records(rows), cluster_radius_units=36.0, seed=42)
    counts = stand_counts(splits)
    if not all(splits[k] for k in counts):
        raise ValueError("Need three disjoint session/spatial components for train, val and test")
    if min_stand and (sum(c["eligible"] for c in counts.values()) < min_stand
                      or not all(c["nonzero"] for c in counts.values())):
        raise ValueError(f"Need >= {min_stand} stand labels and nonzero approaches in every split: {counts}")
    return splits


def build_splits_to_dir(input_jsonl: Path, out_dir: Path, seed: int = 42) -> dict[str, Any]:
    val_report = validate_spatial_jsonl(input_jsonl)
    if not val_report["is_clean"]:
        raise ValueError(f"Dataset failed validation: {val_report['errors_preview']}")

    temporal = build_temporal_records(val_report["rows"])
    splits = split_leak_free(temporal, cluster_radius_units=36.0, seed=seed)
    out_dir.mkdir(parents=True, exist_ok=True)

    counts: dict[str, int] = {}
    for split_name, split_rows in splits.items():
        counts[split_name] = len(split_rows)
        out_file = out_dir / f"{split_name}.jsonl"
        with out_file.open("w", encoding="utf-8") as fh:
            for r in split_rows:
                fh.write(json.dumps(r, ensure_ascii=False) + "\n")

    manifest = {
        "source_sha256": val_report["sha256"],
        "seed": seed,
        "cluster_radius_units": 36.0,
        "counts": counts,
        "stand_counts": stand_counts(splits),
    }
    (out_dir / "temporal_manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    return manifest


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Build leak-free 2-frame temporal spatial gather dataset")
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args(argv)

    manifest = build_splits_to_dir(args.input, args.out_dir, args.seed)
    print(json.dumps(manifest, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
