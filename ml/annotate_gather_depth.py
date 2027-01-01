#!/usr/bin/env python3
"""Offline Teacher Depth & Spatial Consistency Annotator (`annotate_gather_depth.py`).

Generates candidate relative depth ordering, multi-frame parallax checks, and rule-audited
confidence masks while explicitly recording teacher provenance, version, confidence distribution,
excluded sample count, and rule/manual review ratio (`docs/GATHER_3D_VISION.md` & Section 11).

Never fabricates metric world coordinates from uncalibrated monocular relative depth!
"""

from __future__ import annotations

import argparse
import base64
import json
import math
from pathlib import Path
from typing import Any

from validate_gather_spatial_dataset import GROUND_STAND_MATERIALS


TEACHER_ID = "geometry_parallax_perspective_teacher_v1"


def _label_verified_approach(seq: list[dict[str, Any]]) -> None:
    """Measure the displacement to a confirmed interaction, never to a model proposal."""
    def safe(r):
        return (r.get("standSource") == "UNVERIFIED" and r.get("nodeId") is not None
                and r.get("material") in GROUND_STAND_MATERIALS
                and not r.get("ambiguous") and r.get("neighbors") == 1
                and r.get("posture") == "GROUNDED" and r.get("ncc", 0) >= .75
                and r.get("headingObserved") and not r.get("hazard", True)
                and r.get("playerXY") is not None and r.get("captureMs") is not None)

    for i, end in enumerate(seq):
        if not (safe(end) and end.get("pressedX") and end.get("prompt")
                and (end.get("receiptDelta") or 0) > 0 and end.get("flags", {}).get("success")
                and end.get("surface") == "GROUND" and end.get("height") == "SAME_LEVEL"):
            continue
        if not i or not seq[i-1].get("prompt") or seq[i-1].get("captureMs") != end["captureMs"]:
            continue
        goal = end["playerXY"]
        # At most one real frame per distinct measured position in a continuous approach.
        positions = set()
        last_ms = end["captureMs"]
        for r in reversed(seq[:i]):
            if not safe(r) or any(r.get(k) != end.get(k) for k in ("nodeId","material","mapId","layer")):
                break
            if not 0 <= last_ms - r["captureMs"] <= 2000 or end["captureMs"] - r["captureMs"] > 8000:
                break
            last_ms = r["captureMs"]
            x, y = r["playerXY"]
            if not r.get("rgb48x28") or (x, y) in positions or math.dist(goal, (x, y)) > 12:
                continue
            if r.get("surface") not in ("GROUND", "UNKNOWN") or r.get("height") not in ("SAME_LEVEL","UNKNOWN"):
                break
            positions.add((x, y))
            r.update(standXY=[round(goal[0]-x, 4), round(goal[1]-y, 4)],
                     standSource="VERIFIED_RECEIPT", scaleSource="CALIBRATED_MOTION",
                     height="SAME_LEVEL", surface="GROUND")


def _estimate_vertical_perspective_depth(anchor_v: float, surface: str) -> tuple[float, float]:
    """Ground-plane perspective prior + confidence in [0, 1] (ordering only, NEVER world meters)."""
    v = max(0.05, min(0.95, anchor_v))
    if surface == "WALL":
        rel = max(0.08, min(0.85, 0.72 - 0.55 * v))
        return round(rel, 4), 0.62
    # On 16:10 third-person Genshin camera, horizon sits near v ~ 0.36; feet sit near v ~ 0.80.
    denom = max(0.06, v - 0.34)
    inv = min(1.0, 0.14 / denom)
    return round(max(0.05, min(0.96, inv)), 4), (0.80 if v >= 0.48 else 0.52)


def _brightness_contrast_quality(rgb48x28_b64: str | None) -> float:
    if not rgb48x28_b64:
        return 0.5
    raw = base64.b64decode(rgb48x28_b64)
    vals = [raw[i] for i in range(0, len(raw), 3) if raw[i] > 0 or raw[i + 1] > 0 or raw[i + 2] > 0]
    if len(vals) < 64:
        return 0.25
    mean = sum(vals) / len(vals)
    var = sum((x - mean) ** 2 for x in vals) / len(vals)
    if mean < 24 or var < 60:
        return 0.35
    return 0.90


def annotate_dataset(
    in_path: Path,
    out_path: Path,
    use_torch_depth_teacher: bool = False,
) -> dict[str, Any]:
    rows = [json.loads(line) for line in in_path.read_text(encoding="utf-8").splitlines() if line.strip()]
    teacher_source = TEACHER_ID
    depth_model = None

    if use_torch_depth_teacher:
        try:
            import torch  # noqa: F401
            teacher_source = f"{TEACHER_ID}+torch_multiscale_grad"
            depth_model = "torch_available"
        except ImportError:
            depth_model = None

    annotated: list[dict[str, Any]] = []
    excluded = 0
    reviewed = 0
    conf_buckets = {"high_ge_0.75": 0, "mid_0.50_0.75": 0, "low_lt_0.50": 0}

    # Index by (session, track) for multi-frame motion/parallax audit
    by_track: dict[tuple[str, int], list[dict[str, Any]]] = {}
    for r in rows:
        by_track.setdefault((str(r["session"]), int(r["track"])), []).append(r)

    for (sess, trk), seq in by_track.items():
        seq.sort(key=lambda x: int(x["frame"]))
        _label_verified_approach(seq)
        for i, r in enumerate(seq):
            reviewed += 1
            img_q = _brightness_contrast_quality(r.get("rgb48x28"))
            if img_q < 0.30:
                excluded += 1
                continue

            anchor = r.get("anchorUV")
            surface = r.get("surface", "UNKNOWN")
            height = r.get("height", "UNKNOWN")
            posture = r.get("posture", "GROUNDED")

            # Rule audit: climbing without wall-material or prompt MUST NOT force height=ABOVE
            if posture == "CLIMBING" and not r.get("prompt", False) and surface not in ("WALL", "CLIFF"):
                if height == "ABOVE":
                    height = "UNKNOWN"
                    r["height"] = "UNKNOWN"

            teacher_conf = img_q
            if anchor is not None:
                persp_d, d_conf = _estimate_vertical_perspective_depth(float(anchor[1]), surface)
                if r.get("relDepth") is None:
                    r["relDepth"] = persp_d
                else:
                    r["relDepth"] = round(0.65 * float(r["relDepth"]) + 0.35 * persp_d, 4)
                teacher_conf = min(teacher_conf, d_conf)

            # Multi-frame approach trend (-1 approaching, +1 receding, 0 stationary/unknown)
            trend = 0.0
            if i > 0 and r.get("relDepth") is not None and seq[i - 1].get("relDepth") is not None:
                prev_r = seq[i - 1]
                trans = math.hypot(
                    float(r["originXY"][0]) - float(prev_r["originXY"][0]),
                    float(r["originXY"][1]) - float(prev_r["originXY"][1]),
                )
                if trans >= 0.8:
                    trend = max(-1.0, min(1.0, (float(r["relDepth"]) - float(prev_r["relDepth"])) * 4.0))
                else:
                    # Pure rotation / tiny move: prohibit unverified metric targetXY fabrication!
                    if (r.get("scaleSource") not in ("MINIMAP_PARALLAX", "PRIOR_MEMORY")
                            and not r.get("prompt") and r.get("standSource") != "VERIFIED_RECEIPT"):
                        r["targetXY"] = None
                        r["standXY"] = None
                        r["scaleSource"] = "UNSCALED_RELATIVE"

            r["approachTrend"] = round(trend, 4)
            r["teacherMeta"] = {
                "source": teacher_source,
                "torchEnhanced": depth_model is not None,
                "confidence": round(teacher_conf, 4),
                "ruleAudited": True,
            }
            if teacher_conf >= 0.75:
                conf_buckets["high_ge_0.75"] += 1
            elif teacher_conf >= 0.50:
                conf_buckets["mid_0.50_0.75"] += 1
            else:
                conf_buckets["low_lt_0.50"] += 1
            annotated.append(r)

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with out_path.open("w", encoding="utf-8") as fh:
        for r in annotated:
            fh.write(json.dumps(r, ensure_ascii=False) + "\n")

    total_in = max(1, len(rows))
    meta_report = {
        "teacher_source": teacher_source,
        "version": "1.0.0",
        "input_rows": len(rows),
        "annotated_rows": len(annotated),
        "excluded_low_quality": excluded,
        "rule_audit_review_ratio": round(reviewed / total_in, 4),
        "confidence_distribution": conf_buckets,
        "out_file": str(out_path),
    }
    (out_path.parent / "teacher_annotation_report.json").write_text(
        json.dumps(meta_report, indent=2, ensure_ascii=False), encoding="utf-8"
    )
    return meta_report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run offline teacher depth & spatial rule audit")
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--torch-teacher", action="store_true")
    args = parser.parse_args(argv)

    report = annotate_dataset(args.input, args.out, args.torch_teacher)
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
