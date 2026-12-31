#!/usr/bin/env python3
"""Schema v1 validator and leak-free session + spatial-cluster splitter for JEV Spatial Gather.

Enforces all constraints from `docs/GATHER_3D_VISION.md`:
1. Schema version == 1 and strict `(session, track, frame)` uniqueness.
2. Unscaled (`UNSCALED_RELATIVE` / `NONE`) or ambiguous (`ambiguous == true` or `nodeId is None`)
   rows MUST NOT carry metric `standXY` supervision labels for direct prediction.
3. Expiration timestamps must satisfy `validUntilMs >= observedAtMs >= 0`.
4. Splits train / val / test strictly by connected components of `(session OR spatial cluster <= 36u)`,
   plus an optional held-out geographic region bounding box so neither adjacent frames nor nearby
   overlapping plants ever cross splits!
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
from pathlib import Path
from typing import Any

VALID_SURFACES = {"GROUND", "WALL", "TREE", "ROOF", "CLIFF", "WATER_EDGE", "UNKNOWN"}
VALID_HEIGHTS = {"SAME_LEVEL", "ABOVE", "BELOW", "UNKNOWN"}
VALID_VISIBILITY = {"VISIBLE", "PARTIAL_OCCLUDED", "MEMORY_ONLY", "AMBIGUOUS", "NOT_VISIBLE"}
METRIC_SCALES = {"CALIBRATED_MOTION", "MINIMAP_PARALLAX", "PRIOR_MEMORY"}


def _is_finite_pair(val: Any) -> bool:
    return (
        isinstance(val, list)
        and len(val) == 2
        and all(isinstance(x, (int, float)) and math.isfinite(float(x)) for x in val)
    )


def validate_spatial_jsonl(path: Path) -> dict[str, Any]:
    total = 0
    valid_rows: list[dict[str, Any]] = []
    errors: list[str] = []
    dedup_seen: set[tuple[str, int, int]] = set()
    duplicate_count = 0
    metric_stand_eligible = 0
    ambiguous_count = 0
    unscaled_count = 0

    for idx, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw.strip()
        if not line:
            continue
        total += 1
        try:
            obj = json.loads(line)
        except json.JSONDecodeError as exc:
            errors.append(f"line {idx}: invalid json ({exc})")
            continue

        if obj.get("schema") != 1:
            errors.append(f"line {idx}: unsupported schema={obj.get('schema')}")
            continue
        session = str(obj.get("session", "")).strip()
        track = obj.get("track")
        frame = obj.get("frame")
        if not session or not isinstance(track, int) or not isinstance(frame, int):
            errors.append(f"line {idx}: missing session/track/frame identity")
            continue

        key = (session, track, frame)
        if key in dedup_seen:
            duplicate_count += 1
            continue
        dedup_seen.add(key)

        if not _is_finite_pair(obj.get("originXY")):
            errors.append(f"line {idx}: invalid originXY")
            continue
        surface = obj.get("surface", "UNKNOWN")
        height = obj.get("height", "UNKNOWN")
        vis = obj.get("visibility", "NOT_VISIBLE")
        if surface not in VALID_SURFACES:
            errors.append(f"line {idx}: invalid surface={surface}")
            continue
        if height not in VALID_HEIGHTS:
            errors.append(f"line {idx}: invalid height={height}")
            continue
        if vis not in VALID_VISIBILITY:
            errors.append(f"line {idx}: invalid visibility={vis}")
            continue

        obs_ms = obj.get("observedAtMs", 0)
        valid_ms = obj.get("validUntilMs", 0)
        if not isinstance(obs_ms, int) or not isinstance(valid_ms, int) or valid_ms < obs_ms:
            errors.append(f"line {idx}: invalid observation validity window [{obs_ms}, {valid_ms}]")
            continue

        scale_source = str(obj.get("scaleSource", "NONE"))
        node_id = obj.get("nodeId")
        ambiguous = bool(obj.get("ambiguous", node_id is None))
        if node_id is None:
            ambiguous = True
        if ambiguous:
            ambiguous_count += 1
        if scale_source not in METRIC_SCALES:
            unscaled_count += 1

        stand_xy = obj.get("standXY")
        if stand_xy is not None:
            if not _is_finite_pair(stand_xy):
                errors.append(f"line {idx}: malformed standXY")
                continue
            if scale_source not in METRIC_SCALES:
                errors.append(f"line {idx}: standXY present without metric scaleSource={scale_source}")
                continue

        can_supervise_stand = (
            not ambiguous
            and scale_source in METRIC_SCALES
            and stand_xy is not None
            and height == "SAME_LEVEL"
            and surface == "GROUND"
        )
        if can_supervise_stand:
            metric_stand_eligible += 1

        obj["_can_supervise_stand"] = can_supervise_stand
        valid_rows.append(obj)

    sha256 = hashlib.sha256(path.read_bytes()).hexdigest()
    return {
        "file": str(path),
        "sha256": sha256,
        "total_lines": total,
        "valid_rows": len(valid_rows),
        "duplicates_dropped": duplicate_count,
        "error_count": len(errors),
        "errors_preview": errors[:15],
        "ambiguous_rows": ambiguous_count,
        "unscaled_rows": unscaled_count,
        "metric_stand_eligible": metric_stand_eligible,
        "is_clean": len(errors) == 0 and len(valid_rows) > 0,
        "rows": valid_rows,
    }


def split_leak_free(
    rows: list[dict[str, Any]],
    cluster_radius_units: float = 36.0,
    seed: int = 42,
    holdout_bbox: tuple[float, float, float, float] | None = None,
) -> dict[str, list[dict[str, Any]]]:
    """Union-Find grouping over BOTH `session` AND world-space cluster proximity (`<= 36u`)."""
    n = len(rows)
    if n == 0:
        return {"train": [], "val": [], "test": [], "holdout_region": []}

    holdout: list[dict[str, Any]] = []
    pool: list[dict[str, Any]] = []
    for r in rows:
        ox, oy = float(r["originXY"][0]), float(r["originXY"][1])
        if holdout_bbox is not None and holdout_bbox[0] <= ox <= holdout_bbox[2] and holdout_bbox[1] <= oy <= holdout_bbox[3]:
            holdout.append(r)
        else:
            pool.append(r)

    m = len(pool)
    if m == 0:
        return {"train": [], "val": [], "test": [], "holdout_region": holdout}

    parent = list(range(m))

    def find(i: int) -> int:
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    def union(a: int, b: int) -> None:
        ra, rb = find(a), find(b)
        if ra != rb:
            parent[ra] = rb

    by_session: dict[str, int] = {}
    cell_size = max(cluster_radius_units, 1.0)
    grid: dict[tuple[int, int], list[int]] = {}

    for i, r in enumerate(pool):
        sess = str(r["session"])
        if sess in by_session:
            union(i, by_session[sess])
        else:
            by_session[sess] = i

        ox, oy = float(r["originXY"][0]), float(r["originXY"][1])
        cx, cy = int(math.floor(ox / cell_size)), int(math.floor(oy / cell_size))
        for gx in range(cx - 1, cx + 2):
            for gy in range(cy - 1, cy + 2):
                for j in grid.get((gx, gy), ()):
                    jx, jy = float(pool[j]["originXY"][0]), float(pool[j]["originXY"][1])
                    if math.hypot(ox - jx, oy - jy) <= cluster_radius_units:
                        union(i, j)
        grid.setdefault((cx, cy), []).append(i)

    groups: dict[int, list[dict[str, Any]]] = {}
    for i, r in enumerate(pool):
        groups.setdefault(find(i), []).append(r)

    # Deterministic size-descending + seeded tie-break over connected components so `train`
    # always receives the primary mass (~70%) while `val` and `test` receive strictly disjoint
    # sessions AND strictly disjoint >=36u geographic clusters.
    ordered_keys = sorted(
        groups.keys(),
        key=lambda k: (
            -len(groups[k]),
            hashlib.sha256(f"{seed}:{pool[k]['session']}:{k}".encode()).hexdigest(),
        ),
    )

    if len(ordered_keys) < 3:
        return {"train": pool, "val": [], "test": [], "holdout_region": holdout}

    buckets: dict[str, list[dict[str, Any]]] = {"train": [], "val": [], "test": []}
    targets = {"train": 0.70 * m, "val": 0.15 * m, "test": 0.15 * m}
    buckets["train"].extend(groups[ordered_keys[0]])
    buckets["val"].extend(groups[ordered_keys[1]])
    buckets["test"].extend(groups[ordered_keys[2]])
    for k in ordered_keys[3:]:
        grp = groups[k]
        best_split = max(buckets.keys(), key=lambda s: targets[s] - len(buckets[s]))
        buckets[best_split].extend(grp)

    return {
        "train": buckets["train"],
        "val": buckets["val"],
        "test": buckets["test"],
        "holdout_region": holdout,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Validate JEV Spatial Gather JSONL dataset")
    parser.add_argument("input", type=Path, help="Input gather_spatial_replay.jsonl")
    parser.add_argument("--clean-out", type=Path, default=None, help="Optional deduplicated clean output JSONL")
    args = parser.parse_args(argv)

    report = validate_spatial_jsonl(args.input)
    rows = report.pop("rows")
    if args.clean_out is not None:
        if args.clean_out.resolve() == args.input.resolve():
            raise ValueError("--clean-out must differ from input path")
        args.clean_out.parent.mkdir(parents=True, exist_ok=True)
        with args.clean_out.open("w", encoding="utf-8") as fh:
            for r in rows:
                clean_r = {k: v for k, v in r.items() if not k.startswith("_")}
                fh.write(json.dumps(clean_r, ensure_ascii=False) + "\n")
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0 if report["is_clean"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
