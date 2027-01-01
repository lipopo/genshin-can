"""Summarize M3 proposal evidence. A clean replay alone cannot authorize M4."""
import argparse
from collections import Counter
import json
from pathlib import Path
import re

from validate_gather_spatial_dataset import METRIC_SCALES, validate_spatial_jsonl


def audit_logs(lines):
    """Count scheduler decisions separately from pre-inference rejection events."""
    reasons, guards = Counter(), Counter()
    for line in lines:
        decision = re.search(r"gather_shadow frame=\d+ .*?reason=(\w+)", line)
        if decision:
            reasons[decision[1]] += 1
        guard = re.search(r"gather_shadow_guard reason=(\w+)(?: posture=(\w+))?", line)
        if guard:
            guards[guard[2] or guard[1]] += 1
    return dict(decisions=sum(reasons.values()), reasons=dict(reasons), early_guards=dict(guards))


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
    args = parser.parse_args()
    report = validate_spatial_jsonl(args.replay)
    result = audit(report["rows"])
    if args.log:
        result["scheduler"] = audit_logs(line for path in args.log
                                         for line in path.read_text(encoding="utf-8").splitlines())
    print(json.dumps(dict(is_clean=report["is_clean"], **result), indent=2))
    raise SystemExit(0 if report["is_clean"] and result["has_positive_control"]
                     and not result["illegal_proposals"] else 1)
