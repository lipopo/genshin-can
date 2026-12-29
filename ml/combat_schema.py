"""Shared combat replay contract, deliberately independent of torch for Colab packaging."""
import json
import math
from pathlib import Path
from typing import Any

ACTION_NAMES = [
    "ATTACK_COMBO", "CAST_SKILL_E", "CAST_BURST_Q", "DODGE_IFRAME",
    "SHIELD_OR_HEAL_SKILL", "EMERGENCY_SWAP", "ROTATE_TEAMMATE",
]
V2_ACTION_NAMES = ACTION_NAMES + ["FACE_TARGET", "HOLD_SKILL_E", "WAIT_OBSERVE", "APPROACH_TARGET"]
SCHEMAS = {"combat_v1": (20, ACTION_NAMES), "combat_v2": (64, V2_ACTION_NAMES)}


def valid_row(row: Any) -> bool:
    if not isinstance(row, dict) or not isinstance(row.get("schema"), str) or row["schema"] not in SCHEMAS:
        return False
    dim, names = SCHEMAS[row["schema"]]
    obs, idx = row.get("obs"), row.get("action_idx")
    return (
        isinstance(row.get("session"), str) and bool(row["session"].strip())
        and type(row.get("mono_ms")) is int and type(row.get("encounter", 0)) is int
        and row.get("executed") is True and row.get("overridden", False) is False
        and isinstance(obs, list) and len(obs) == dim
        and all(type(v) in (int, float) and -1e6 <= v <= 1e6 and math.isfinite(v) for v in obs)
        and obs[17] < .5
        and type(idx) is int and 0 <= idx < len(names)
        and row.get("action", names[idx]) == names[idx]
        and all(type(row.get(k, 0)) in (int, float) and -1 <= row.get(k, 0) <= 1 for k in ("lx", "ly", "rx"))
    )


def load_combat_jsonl(paths: list[Path]) -> list[dict[str, Any]]:
    rows = []
    for p in paths:
        if not p.is_file():
            continue
        with p.open("r", encoding="utf-8-sig") as fh:
            segment = 0
            for line in fh:
                if not line.strip():
                    continue
                try:
                    rec = json.loads(line)
                except json.JSONDecodeError:
                    rec = None
                if not valid_row(rec):
                    segment += 1
                    continue
                if rows and rec["schema"] != rows[0]["schema"]:
                    raise ValueError("Train combat_v1 and combat_v2 separately")
                rec["_segment"] = (str(p), segment)
                rows.append(rec)
    return rows
