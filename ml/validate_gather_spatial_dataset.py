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
import base64
import binascii
import hashlib
import json
import math
from pathlib import Path
from typing import Any

VALID_SURFACES = {"GROUND", "WALL", "TREE", "ROOF", "CLIFF", "WATER_EDGE", "UNKNOWN"}
# Mirror Android VisualTargetTracker.isGroundStandMaterial. Older prompts
# hardcoded GROUND even when collecting a mushroom attached to a wall.
GROUND_STAND_MATERIALS = {"甜甜花", "风车菊", "薄荷", "小灯草", "金鱼草", "蘑菇"}
VALID_HEIGHTS = {"SAME_LEVEL", "ABOVE", "BELOW", "UNKNOWN"}
VALID_VISIBILITY = {"VISIBLE", "PARTIAL_OCCLUDED", "MEMORY_ONLY", "AMBIGUOUS", "NOT_VISIBLE"}
METRIC_SCALES = {"CALIBRATED_MOTION", "MINIMAP_PARALLAX", "PRIOR_MEMORY"}


def _contains_private_fields(value: Any) -> bool:
    """Reject identity, credential and unmasked capture fields, including nested metadata."""
    if isinstance(value, dict):
        for key, item in value.items():
            key = key.lower().replace("_", "").replace("-", "")
            if key in {"uid", "gameuid", "playeruid", "userid", "accesstoken",
                       "refreshtoken", "authorization", "clientsecret", "privatekey",
                       "screenshot", "rawframe", "rawimage", "account", "email"}:
                return True
            if _contains_private_fields(item):
                return True
    elif isinstance(value, list):
        return any(_contains_private_fields(item) for item in value)
    return False


def _is_finite_pair(val: Any) -> bool:
    return (
        isinstance(val, list)
        and len(val) == 2
        and all(isinstance(x, (int, float)) and math.isfinite(float(x)) for x in val)
    )


def visual_error(row: dict[str, Any]) -> str | None:
    """Reject malformed tensors and leaked context pixels before collecting or uploading."""
    for name, size in (("rgb48x28", 48 * 28), ("roi24x24", 24 * 24)):
        if name not in row:
            continue  # receipt-only events do not have a frame
        try:
            raw = base64.b64decode(row[name], validate=True)
        except (TypeError, ValueError, binascii.Error):
            return f"invalid {name} encoding"
        if len(raw) != 3 * size:
            return f"invalid {name} length"
        if name == "rgb48x28":
            for y in range(28):
                start = 48 * y * 3
                left = 18 if 8 <= y <= 21 else (12 if y < 11 else 4)
                if y < 4 or y >= 23:
                    left = 48
                if any(raw[start:start + 3 * left]) or any(raw[start + 117:start + 144]):
                    return "unmasked HUD, UID or receipt context"
        else:
            uv = row.get("anchorUV") or row.get("screenUV")
            if not _is_finite_pair(uv) or not all(0 <= k <= 1 for k in uv):
                return "missing ROI center"
            # Only verify ROI masking when the logger recorded its exact source geometry.
            geom = row.get("roiGeometry")
            if geom is None:
                if "standSource" in row:
                    return "missing device ROI geometry"
                continue
            if not isinstance(geom, list) or len(geom) != 6 or not all(type(i) is int for i in geom):
                return "invalid ROI geometry"
            x0, y0, w, h, fw, fh = geom
            if min(x0, y0) < 0 or min(w, h) <= 0 or x0 + w > fw or y0 + h > fh:
                return "invalid ROI bounds"
            for i in range(size):
                x = (x0 + (i % 24 + .5) * w / 24) / fw
                y = (y0 + (i // 24 + .5) * h / 24) / fh
                if (y < .12 or y > .84 or x > .81 or (x < .24 and y < .36)
                        or (x < .38 and .28 <= y <= .76)) and any(raw[i*3:i*3+3]):
                    return "unmasked HUD or receipt ROI"
    return None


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

        if not isinstance(obj, dict):
            errors.append(f"line {idx}: expected object")
            continue
        if _contains_private_fields(obj):
            errors.append(f"line {idx}: unexpected private metadata")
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

        if problem := visual_error(obj):
            errors.append(f"line {idx}: {problem}")
            continue
        key = (session, track, frame)
        if key in dedup_seen:
            duplicate_count += 1
            continue
        dedup_seen.add(key)

        if not _is_finite_pair(obj.get("originXY")):
            errors.append(f"line {idx}: invalid originXY")
            continue
        if ("standSource" in obj and (not _is_finite_pair(obj.get("playerXY"))
                or type(obj.get("neighbors")) is not int or obj["neighbors"] < 1)):
            errors.append(f"line {idx}: invalid measured position or neighbor count")
            continue
        ncc = obj.get("ncc", 0)
        if type(ncc) not in (float, int) or not 0 <= ncc <= 1:
            errors.append(f"line {idx}: invalid NCC")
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
        if not isinstance(obs_ms, int) or not isinstance(valid_ms, int) or obs_ms < 0 or valid_ms < obs_ms:
            errors.append(f"line {idx}: invalid observation validity window [{obs_ms}, {valid_ms}]")
            continue

        scale_source = str(obj.get("scaleSource", "NONE"))
        node_id = obj.get("nodeId")
        ambiguous = bool(obj.get("ambiguous", node_id is None))
        if node_id is None:
            ambiguous = True
        if (ambiguous and node_id is not None) or (obj.get("neighbors", 1) > 1 and node_id is not None):
            errors.append(f"line {idx}: ambiguous candidate must have null nodeId")
            continue
        if ambiguous:
            ambiguous_count += 1
        if scale_source not in METRIC_SCALES:
            unscaled_count += 1

        stand_xy = obj.get("standXY")
        if stand_xy is not None:
            if ambiguous:
                errors.append(f"line {idx}: ambiguous stand label")
                continue
            if not _is_finite_pair(stand_xy):
                errors.append(f"line {idx}: malformed standXY")
                continue
            if scale_source not in METRIC_SCALES:
                errors.append(f"line {idx}: standXY present without metric scaleSource={scale_source}")
                continue

        can_supervise_stand = (
            not ambiguous
            and bool(obj.get("rgb48x28"))
            and obj.get("ncc", 0) >= 0.72
            and obj.get("posture") == "GROUNDED"
            and not obj.get("hazard", False)
            and ("standSource" not in obj or (obj["standSource"] == "VERIFIED_RECEIPT"
                 and obj.get("material") in GROUND_STAND_MATERIALS
                 and obj.get("headingObserved") is True and obj.get("hazard") is False
                 and obj.get("neighbors") == 1 and ncc >= .75))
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
        "legacy_roi_without_geometry": sum("roi24x24" in r and "roiGeometry" not in r for r in valid_rows),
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
    # Form components before isolating a region. A session or nearby point outside
    # the box can otherwise leak the held-out sequence into the training set.
    pool = rows
    m = n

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

    if holdout_bbox is not None:
        x0, y0, x1, y1 = holdout_bbox
        for key, group in list(groups.items()):
            if any(x0 <= float(r["originXY"][0]) <= x1 and y0 <= float(r["originXY"][1]) <= y1 for r in group):
                holdout.extend(groups.pop(key))
        m -= len(holdout)

    # Unlabelled frames still connect tracks and sessions above. Do not let
    # them fill a split or change the weighting of supervised components.
    for key, group in list(groups.items()):
        labelled = [r for r in group if "masks" not in r or any(r["masks"].values())]
        m -= len(group) - len(labelled)
        if labelled:
            groups[key] = labelled
        else:
            del groups[key]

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
        return {"train": [r for g in groups.values() for r in g], "val": [], "test": [], "holdout_region": holdout}

    # Keep whole components intact. When possible, give each partition at least
    # one independent approach with a non-zero stand offset. Never duplicate rows.
    def approaches(key):
        return sum(1 for r in groups[key] if r.get("masks", {}).get("stand")
                   and any(r["labels"][k] for k in ("stand_dx", "stand_dy")))

    eligible = [k for k in ordered_keys if approaches(k)]
    if len(eligible) >= 3:
        first = sorted(eligible, key=approaches, reverse=True)[:3]
        ordered_keys = first + [k for k in ordered_keys if k not in first]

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
        if not report["is_clean"]:
            print(json.dumps(report, indent=2, ensure_ascii=False))
            return 1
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
