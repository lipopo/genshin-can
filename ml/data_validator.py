#!/usr/bin/env python3
"""Offline RL JSONL replay dataset validator, cleaner, and episode slicer.

Pure Python (zero external dependencies) so it can run on any developer laptop, CI runner,
or Google Colab GPU instance before training.
"""
from __future__ import annotations

import argparse
import json
import math
from collections import Counter
from pathlib import Path
from typing import Any, Dict, List, Tuple


def _is_finite_list(arr: Any) -> bool:
    if not isinstance(arr, list) or not arr:
        return False
    for v in arr:
        if not isinstance(v, (int, float)) or not math.isfinite(float(v)):
            return False
    return True


def validate_and_slice(
    input_path: Path,
    clean_out: Path | None = None,
    max_gap_ms: int = 10_000,
) -> Dict[str, Any]:
    total_lines = 0
    valid_transitions = 0
    malformed = 0
    non_finite = 0
    ts_order_errors = 0
    stitch_errors = 0
    action_bound_warnings = 0
    dim_hist: Counter[int] = Counter()
    reason_hist: Counter[str] = Counter()
    reward_vals: List[float] = []

    episodes: List[List[Dict[str, Any]]] = []
    cur_ep: List[Dict[str, Any]] = []
    last_session: str | None = None
    last_specialist: str | None = None
    last_ts2: int | None = None

    with input_path.open("r", encoding="utf-8") as fh:
        for raw_line in fh:
            line = raw_line.strip()
            if not line:
                continue
            total_lines += 1
            try:
                obj = json.loads(line)
            except json.JSONDecodeError:
                malformed += 1
                continue
            if not isinstance(obj, dict):
                malformed += 1
                continue

            s = obj.get("s")
            s2 = obj.get("s2")
            r = obj.get("r")
            rx = obj.get("rx")
            ly = obj.get("ly")
            if not isinstance(s, list) or not isinstance(s2, list) or len(s) != len(s2) or len(s) == 0:
                malformed += 1
                continue
            if r is None or rx is None or ly is None:
                malformed += 1
                continue
            if not (_is_finite_list(s) and _is_finite_list(s2)):
                non_finite += 1
                continue
            try:
                rf, rxf, lyf = float(r), float(rx), float(ly)
            except (TypeError, ValueError):
                non_finite += 1
                continue
            if not (math.isfinite(rf) and math.isfinite(rxf) and math.isfinite(lyf)):
                non_finite += 1
                continue

            if abs(rxf) > 1.05 or abs(lyf) > 1.05:
                action_bound_warnings += 1

            terminated = bool(obj.get("terminated", False))
            truncated = bool(obj.get("truncated", False))
            if terminated and truncated:
                stitch_errors += 1
                continue

            ts = obj.get("ts")
            ts2 = obj.get("ts2")
            session = obj.get("session")
            specialist = obj.get("specialist")

            start_new_episode = False
            if ts is not None and ts2 is not None:
                ts_i, ts2_i = int(ts), int(ts2)
                if ts2_i < ts_i:
                    ts_order_errors += 1
                    continue
                if last_ts2 is not None and session == last_session:
                    if ts_i < last_ts2:
                        ts_order_errors += 1
                        continue
                    if (ts_i - last_ts2) > max_gap_ms:
                        start_new_episode = True
                last_ts2 = ts2_i
            if session != last_session or specialist != last_specialist:
                start_new_episode = True
                last_session = session
                last_specialist = specialist

            if start_new_episode and cur_ep:
                episodes.append(cur_ep)
                cur_ep = []

            dim_hist[len(s)] += 1
            reason_hist[str(obj.get("reason", "LEGACY"))] += 1
            reward_vals.append(rf)
            valid_transitions += 1
            cur_ep.append(obj)

            if terminated or truncated or int(obj.get("d", 0)) == 1:
                episodes.append(cur_ep)
                cur_ep = []

    if cur_ep:
        episodes.append(cur_ep)

    if clean_out is not None:
        clean_out.parent.mkdir(parents=True, exist_ok=True)
        with clean_out.open("w", encoding="utf-8") as out_f:
            for ep_idx, ep in enumerate(episodes):
                for step_idx, row in enumerate(ep):
                    enriched = dict(row)
                    enriched["episode_id"] = ep_idx
                    enriched["step_in_episode"] = step_idx
                    out_f.write(json.dumps(enriched, separators=(",", ":")) + "\n")

    mean_r = sum(reward_vals) / len(reward_vals) if reward_vals else 0.0
    min_r = min(reward_vals) if reward_vals else 0.0
    max_r = max(reward_vals) if reward_vals else 0.0
    ep_lengths = [len(e) for e in episodes]

    return {
        "file": str(input_path),
        "total_lines": total_lines,
        "valid_transitions": valid_transitions,
        "malformed_lines": malformed,
        "non_finite_errors": non_finite,
        "timestamp_order_errors": ts_order_errors,
        "stitch_errors": stitch_errors,
        "action_bound_warnings": action_bound_warnings,
        "state_dim_histogram": dict(dim_hist),
        "termination_reasons": dict(reason_hist),
        "episode_count": len(episodes),
        "episode_len_min": min(ep_lengths) if ep_lengths else 0,
        "episode_len_max": max(ep_lengths) if ep_lengths else 0,
        "episode_len_mean": round(sum(ep_lengths) / len(ep_lengths), 2) if ep_lengths else 0.0,
        "reward_mean": round(mean_r, 4),
        "reward_min": round(min_r, 4),
        "reward_max": round(max_r, 4),
        "is_clean": valid_transitions > 0 and malformed == 0 and non_finite == 0 and ts_order_errors == 0 and stitch_errors == 0,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Validate and slice Jev RL JSONL replay datasets.")
    parser.add_argument("inputs", nargs="+", type=Path, help="Input JSONL replay files")
    parser.add_argument("--clean-out", type=Path, default=None, help="Optional output path for cleaned episode-sliced JSONL (single input)")
    args = parser.parse_args()

    reports = []
    for idx, p in enumerate(args.inputs):
        out_p = args.clean_out if (args.clean_out and idx == 0) else None
        reports.append(validate_and_slice(p, clean_out=out_p))
    print(json.dumps(reports, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
