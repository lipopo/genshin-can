#!/usr/bin/env python3
"""Evaluate exported JevSpatialGatherV1 JSON models (FP32 / FP16 / INT8) on held-out spatial JSONL."""

from __future__ import annotations

import argparse
import json
import math
import time
from pathlib import Path
from typing import Any

from build_gather_temporal_dataset import build_temporal_records
from export_gather_spatial_android import numpy_reference_forward
from train_gather_spatial_model import _decode_rgb_chw
from validate_gather_spatial_dataset import split_leak_free, validate_spatial_jsonl
import numpy as np


def evaluate_exported_json(model_json: Path, data_jsonl: Path, seed: int = 42) -> dict[str, Any]:
    payload = json.loads(model_json.read_text(encoding="utf-8"))
    val_rep = validate_spatial_jsonl(data_jsonl)
    temporal = build_temporal_records(val_rep["rows"])
    splits = split_leak_free(temporal, cluster_radius_units=36.0, seed=seed)
    eval_rows = splits["test"] or splits["val"] or splits["train"]

    latencies_ms = []
    pres_correct = 0
    height_correct = 0
    height_total = 0
    surface_correct = 0
    surface_total = 0
    stand_errs = []

    for r in eval_rows:
        ctx = np.concatenate(
            [_decode_rgb_chw(r.get("prev_rgb48x28"), 28, 48), _decode_rgb_chw(r.get("cur_rgb48x28"), 28, 48)],
            axis=0,
        )
        roi = _decode_rgb_chw(r.get("roi24x24"), 24, 24)
        kin = np.array(r["kinematic8"], dtype=np.float32)

        t0 = time.perf_counter()
        out = numpy_reference_forward(payload, ctx, roi, kin)
        latencies_ms.append((time.perf_counter() - t0) * 1000.0)

        lbl = r["labels"]
        if (1.0 if out["present_prob"] >= 0.5 else 0.0) == float(lbl["present"]):
            pres_correct += 1
        if int(lbl["height_idx"]) != 3:
            height_total += 1
            if int(np.argmax(out["height_probs"])) == int(lbl["height_idx"]):
                height_correct += 1
        if int(lbl["surface_idx"]) != 6:
            surface_total += 1
            if int(np.argmax(out["surface_probs"])) == int(lbl["surface_idx"]):
                surface_correct += 1
        if float(r["masks"]["stand"]) > 0.5:
            sx, sy = out["stand_xy_corridor"][0], out["stand_xy_corridor"][1]
            stand_errs.append(math.hypot(sx - float(lbl["stand_dx"]), sy - float(lbl["stand_dy"])))

    latencies_ms.sort()
    n = max(1, len(eval_rows))
    return {
        "model_file": model_json.name,
        "quantization": payload.get("quantization", "fp32"),
        "samples": len(eval_rows),
        "present_acc": round(pres_correct / n, 4),
        "height_acc": round(height_correct / max(1, height_total), 4) if height_total else None,
        "surface_acc": round(surface_correct / max(1, surface_total), 4) if surface_total else None,
        "stand_xy_err_units": round(sum(stand_errs) / len(stand_errs), 4) if stand_errs else None,
        "numpy_ref_p50_ms": round(latencies_ms[len(latencies_ms) // 2], 3) if latencies_ms else 0.0,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Evaluate exported JevSpatialGatherV1 JSON model")
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args(argv)
    print(json.dumps(evaluate_exported_json(args.model, args.data, args.seed), indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
