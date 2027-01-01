"""Summarize M3 proposal evidence. A clean replay alone cannot authorize M4."""
import argparse
from collections import Counter
import json
import math
from pathlib import Path
import re
from statistics import median

from validate_gather_spatial_dataset import METRIC_SCALES, validate_spatial_jsonl


def audit_logs(lines):
    """Count scheduler decisions separately from pre-inference rejection events."""
    reasons, guards = Counter(), Counter()
    pairs = []
    outliers = 0
    for line in lines:
        peak = re.search(r"gather_peak frame=\d+ track=\d+ grid=(\S+) peak=(\S+) accepted=(true|false) ncc=(\S+)", line)
        if peak:
            grid, refined, ncc = (float(peak[i]) for i in (1, 2, 4))
            if not all(math.isfinite(v) for v in (grid, refined, ncc)) or min(grid, refined) < 0 or ncc < .75:
                raise ValueError("invalid shadow peak measurement")
            if peak[3] == "true":
                pairs.append((grid, refined))
            else:
                outliers += 1
        decision = re.search(r"gather_shadow frame=\d+ .*?reason=(\w+)", line)
        if decision:
            reasons[decision[1]] += 1
        guard = re.search(r"gather_shadow_guard reason=(\w+)(?: posture=(\w+))?", line)
        if guard:
            guards[guard[2] or guard[1]] += 1
    report = dict(decisions=sum(reasons.values()), reasons=dict(reasons), early_guards=dict(guards))
    if pairs or outliers:
        def stats(values):
            ordered = sorted(values)
            return dict(p50=round(median(ordered), 3),
                        p95=round(ordered[math.ceil(.95 * len(ordered)) - 1], 3),
                        above_3_6=sum(v > 3.6 for v in ordered))

        # Innovation is measured against a common prior, not external ground truth.
        result = dict(accepted=len(pairs), rejected=outliers)
        if pairs:
            result.update(grid=stats(g for g, _ in pairs), refined=stats(p for _, p in pairs),
                          improved=sum(p < g for g, p in pairs),
                          crossed_down=sum(p <= 3.6 < g for g, p in pairs),
                          crossed_up=sum(g <= 3.6 < p for g, p in pairs))
        report["paired_residual_units"] = result
    return report


def ground_corridor_evidence(rows, radius):
    """Necessary, not sufficient, conditions. Motion covariance may further reduce clearance."""
    if not math.isfinite(radius) or radius <= 0:
        raise ValueError("invalid player collision radius")
    ground = [r for r in rows if not r.get("prompt") and not r.get("pressedX")
              and r.get("neighbors") == 1 and r.get("nodeId") is not None
              and r.get("surface") == "GROUND" and r.get("height") == "SAME_LEVEL"
              and r.get("visibility") in ("VISIBLE", "PARTIAL_OCCLUDED")
              and r.get("posture") == "GROUNDED"]
    metric = [r for r in ground if r.get("scaleSource") in METRIC_SCALES
              and r.get("proposedStandXY") is not None]
    corridors = [r for r in metric if r.get("clearLength", 0) > .4 and r.get("halfWidth", 0) > .45]
    measured = [r for r in corridors if r.get("error95") is not None]
    return dict(visible_ground=len(ground), metric_stand_candidates=len(metric),
                nonempty_corridors=len(corridors), missing_error=len(corridors) - len(measured),
                too_narrow_even_before_motion_error=sum(
                    r["halfWidth"] - radius <= r["error95"] + .10 for r in measured))


def audit(rows):
    frames = [r for r in rows if r.get("action", {}).get("mode") == "SPATIAL_SHADOW"]
    runs = set()
    models = proposals = violations = receipts = positives = 0
    seen_models = set()
    blocked = {"ambiguous": 0, "posture": 0, "hazard": 0, "expired": 0}
    for r in frames:
        a = r["action"]
        runs.add(r["session"])
        track = (r["session"], r["track"], r.get("nodeId"))
        moving = any(a.get(k, 0) for k in ("lx", "ly", "rx"))
        if r.get("pressedX"):
            receipts += int(bool(r.get("prompt") and r.get("flags", {}).get("success")
                                 and (r.get("receiptDelta") or 0) > 0))
            if moving:
                violations += 1
            continue
        models += int(bool(r.get("modelUsed")))
        if r.get("modelUsed"):
            seen_models.add(track)
        guards = dict(ambiguous=r.get("nodeId") is None or r.get("neighbors") != 1,
                      posture=r.get("posture") != "GROUNDED", hazard=r.get("hazard", True),
                      expired=r["tMs"] >= r["validUntilMs"])
        for key, applies in guards.items():
            blocked[key] += int(applies)
        if a.get("dtMs", 0) > 0 or moving:
            proposals += 1
            if (any(guards.values()) or not r.get("headingObserved") or not a.get("proposalOnly")
                    or a.get("sched") not in ("PREDICT", "FINE_ALIGN") or r.get("prompt")
                    or r.get("visibility") not in ("VISIBLE", "PARTIAL_OCCLUDED")
                    or r.get("scaleSource") not in METRIC_SCALES or a.get("dtMs", 0) <= 0
                    or r.get("accessibility") not in ("DIRECT_WALK", "SIDE_APPROACH")
                    or r.get("surface") != "GROUND" or r.get("height") != "SAME_LEVEL"):
                violations += 1
            elif track in seen_models and (a.get("lx") or a.get("ly")):
                positives += 1
    return dict(sessions=len(runs), frames=len(frames), model_calls=models, proposals=proposals,
                receipt_events=receipts, prohibited_frames=blocked, illegal_proposals=violations,
                has_positive_control=positives > 0)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("replay", type=Path)
    parser.add_argument("--log", type=Path, action="append", help="One TeyvatBrain log per run")
    parser.add_argument("--motion-calibration", type=Path, help="Calibration JSON used by the device")
    args = parser.parse_args()
    report = validate_spatial_jsonl(args.replay)
    result = audit(report["rows"])
    if args.motion_calibration:
        calibration = json.loads(args.motion_calibration.read_text(encoding="utf-8"))
        result["corridors"] = ground_corridor_evidence(
            [r for r in report["rows"] if r.get("action", {}).get("mode") == "SPATIAL_SHADOW"],
            float(calibration["playerCollisionRadiusUnits"]))
    if args.log:
        result["scheduler"] = audit_logs(line for path in args.log
                                         for line in path.read_text(encoding="utf-8").splitlines())
    print(json.dumps(dict(is_clean=report["is_clean"], **result), indent=2))
    raise SystemExit(0 if report["is_clean"] and result["has_positive_control"]
                     and not result["illegal_proposals"] else 1)
