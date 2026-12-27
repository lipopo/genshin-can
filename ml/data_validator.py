"""Validate 64-D V9 transitions and split trajectories without joining discarded rows."""
from __future__ import annotations

import argparse
import json
import math
from collections import Counter
from pathlib import Path


def finite(x):
    return type(x) in (int, float) and math.isfinite(x) and abs(x) <= 3.4e38


def stalled_targets(episode, minimum=8):
    """Mark sustained failure runs, leaving observations available for temporal context."""
    suppressed = set()
    start = 0
    for i, row in enumerate(episode):
        s = row["s"]
        pivot = abs(row["rx"]) > .55 and max(abs(row["lx"]), abs(row["ly"])) <= .125
        loop = s[55] >= .8 and abs(s[56]) < .09
        if (not row.get("overridden") or not (pivot or loop) or row["r"] > 0 or
                row["terminated"] or s[23] >= .5):
            start = i + 1
            continue
        if i - start + 1 == minimum:
            suppressed.update(range(start, i + 1))
        elif i - start + 1 > minimum:
            suppressed.add(i)
    return suppressed


def _check(row):
    if not isinstance(row, dict) or any(k not in row for k in ("s", "s2", "r", "rx", "ly", "lx", "mask")):
        return "malformed_lines"
    for key in ("s", "s2"):
        if not isinstance(row[key], list) or len(row[key]) != 64:
            return "dimension_errors"
        if not all(map(finite, row[key])):
            return "non_finite_errors"
    if not finite(row["r"]):
        return "non_finite_errors"
    for key in ("lx", "ly", "rx", "rt", "raw_lx", "raw_ly", "raw_rx", "raw_rt"):
        if key not in row:
            continue
        if not finite(row[key]):
            return "non_finite_errors"
        if not (-1 if not key.endswith("rt") else 0) <= row[key] <= 1:
            return "action_bound_warnings"
    row["m"] = row.get("m", row.get("raw_mode", row.get("mode")))
    for key, limit in (("m", 10), ("mask", 65535), ("raw_mask", 65535), ("exec_mode", 10)):
        if key in row and (type(row[key]) is not int or not 0 <= row[key] <= limit):
            return "action_bound_warnings"
    if any(not isinstance(row.get(k), str) or not row[k].strip() for k in ("session", "specialist")):
        return "missing_identity"
    if any(type(row.get(k)) is not int or not 0 <= row[k] < 2**63 for k in ("ts", "ts2")) or row["ts2"] <= row["ts"]:
        return "timestamp_order_errors"
    if any(type(row.get(k)) is not bool for k in ("terminated", "truncated")):
        return "malformed_lines"
    if row["terminated"] and row["truncated"]:
        return "stitch_errors"
    done = int(row["terminated"] or row["truncated"])
    if "d" in row and (type(row["d"]) is not int or row["d"] != done):
        return "stitch_errors"
    if row.get("executed", True) is not True or row.get("next_observed", True) is not True:
        return "unobserved"
    if "route" in row and (not isinstance(row["route"], str) or not row["route"].strip()):
        return "missing_identity"
    if "overridden" in row and type(row["overridden"]) is not bool:
        return "malformed_lines"
    if "dur_ms" in row and (type(row["dur_ms"]) is not int or row["dur_ms"] <= 0):
        return "malformed_lines"
    row["d"] = done
    for key in ("raw_mode", "mode"):
        if key in row and (type(row[key]) is not int or not 0 <= row[key] <= 10):
            return "action_bound_warnings"
    return None


def validate_and_slice(input_path: Path, clean_out: Path | None = None, max_gap_ms: int = 10_000):
    if clean_out is not None and input_path.resolve() == clean_out.resolve():
        raise ValueError("Use a different file for cleaned data")
    counts, dims, reasons = Counter(), Counter(), Counter()
    episodes, episode = [], []
    last_end = {}
    session_routes = {}
    total = 0
    def close():
        if episode:
            episodes.append(episode.copy())
            episode.clear()

    with input_path.open(encoding="utf-8-sig") as stream:
        for line in stream:
            if not line.strip():
                continue
            total += 1
            try:
                row = json.loads(line)
                if isinstance(row, dict) and isinstance(row.get("s"), list):
                    dims[len(row["s"])] += 1
                error = _check(row)
                if not error:
                    json.dumps(row, allow_nan=False)
            except (ValueError, TypeError, OverflowError):
                error = "malformed_lines"
            if not error:
                identity = (row["session"], row["specialist"])
                if session_routes.get(row["session"], row.get("route")) != row.get("route"):
                    error = "stitch_errors"
                elif row["ts"] < last_end.get(row["session"], 0) or row["ts2"] - row["ts"] > max_gap_ms:
                    error = "timestamp_order_errors"
            if error:
                counts[error] += 1
                close()
                continue
            if episode:
                prev = episode[-1]
                if (prev["session"], prev["specialist"]) != identity or row["ts"] != prev["ts2"]:
                    close()
                elif any(abs(x-y) > 0.0011 for x,y in zip(prev["s2"], row["s"])):
                    counts["stitch_errors"] += 1
                    close()
            last_end[row["session"]] = row["ts2"]
            session_routes[row["session"]] = row.get("route")
            episode.append(row)
            if row["d"]:
                close()
    close()
    # Preserve gaps when the cleaned file is re-read. A cut is never an observed success.
    for i, ep in enumerate(episodes):
        if not ep[-1]["d"]:
            ep[-1].update(truncated=True, d=1, reason="DATA_CUT")
        for j, row in enumerate(ep):
            reasons[str(row.get("reason", "UNSPECIFIED"))] += 1
            row.update(episode_id=i, step_in_episode=j)
    if clean_out is not None:
        clean_out.parent.mkdir(parents=True, exist_ok=True)
        with clean_out.open("w", encoding="utf-8") as out:
            for ep in episodes:
                for row in ep:
                    out.write(json.dumps(row, separators=(",", ":"), allow_nan=False) + "\n")
    rewards = [row["r"] for ep in episodes for row in ep]
    n = len(rewards)
    return {
        "file": str(input_path), "total_lines": total, "valid_transitions": n,
        "rejected": total-n, "episode_count": len(episodes), "session_count": len(last_end),
        "episode_len_min": min(map(len, episodes), default=0), "episode_len_max": max(map(len, episodes), default=0),
        "episode_len_mean": round(n/max(1,len(episodes)),2),
        "state_dim_histogram": dict(dims), "termination_reasons": dict(reasons),
        "reward_mean": round(sum(rewards)/max(1,n), 5),
        "reward_min": min(rewards, default=0), "reward_max": max(rewards, default=0),
        **{key: counts[key] for key in ("malformed_lines", "dimension_errors", "non_finite_errors",
           "timestamp_order_errors", "stitch_errors", "action_bound_warnings", "missing_identity", "unobserved")},
        "is_clean": n > 0 and not sum(counts.values())
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs", type=Path, nargs="+")
    parser.add_argument("--clean-out", type=Path)
    args = parser.parse_args()
    if args.clean_out and len(args.inputs) != 1:
        parser.error("--clean-out requires one input file")
    reports = [validate_and_slice(path, args.clean_out) for path in args.inputs]
    print(json.dumps(reports, indent=2, ensure_ascii=False))
    if not all(r["is_clean"] for r in reports):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
