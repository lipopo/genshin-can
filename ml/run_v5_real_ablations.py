"""Reproducible V5 2D visual waypoint ablation suite (A-F) and 3-seed stability runner.

Runs all ablations on the same route-isolated splits (train_waypoint.py) and writes a
unified summary JSON (`summary.json`) alongside each run's `metrics.json`, `waypoint.pt`,
`latest.pt`, `jev_waypoint_v5.json`, and `waypoint_parity.txt`.
"""
from __future__ import annotations

import argparse
import json
import statistics
import subprocess
import sys
from pathlib import Path


def run_one(
    labels: Path,
    out_dir: Path,
    stack_frames: int,
    ablation: str,
    seed: int,
    epochs: int,
    batch_size: int,
    no_point_weight: float = 1.0,
    in_w: int = 48,
    in_h: int = 28,
) -> dict:
    cmd = [
        sys.executable,
        str(Path(__file__).with_name("train_waypoint.py")),
        "--labels", str(labels),
        "--out-dir", str(out_dir),
        "--stack-frames", str(stack_frames),
        "--ablation", ablation,
        "--seed", str(seed),
        "--epochs", str(epochs),
        "--batch-size", str(batch_size),
        "--no-point-weight", str(no_point_weight),
        "--in-w", str(in_w),
        "--in-h", str(in_h),
    ]
    print(f"\n>>> RUN {out_dir.name}: {' '.join(cmd)}", flush=True)
    subprocess.run(cmd, check=True)
    return json.loads((out_dir / "metrics.json").read_text(encoding="utf-8"))


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--labels", type=Path, required=True)
    ap.add_argument("--out-dir", type=Path, required=True)
    ap.add_argument("--epochs", type=int, default=35)
    ap.add_argument("--batch-size", type=int, default=32)
    args = ap.parse_args()
    args.out_dir.mkdir(parents=True, exist_ok=True)

    experiments = [
        ("A_single_frame_s42",   dict(stack_frames=1, ablation="full",         seed=42, no_point_weight=1.0, in_w=48, in_h=28)),
        ("B_no_direction_s42",   dict(stack_frames=3, ablation="no_direction", seed=42, no_point_weight=1.0, in_w=48, in_h=28)),
        ("C_no_spatial_s42",     dict(stack_frames=3, ablation="no_spatial",   seed=42, no_point_weight=1.0, in_w=48, in_h=28)),
        ("D_full_s42",           dict(stack_frames=3, ablation="full",         seed=42, no_point_weight=1.0, in_w=48, in_h=28)),
        ("D_full_s7",            dict(stack_frames=3, ablation="full",         seed=7,  no_point_weight=1.0, in_w=48, in_h=28)),
        ("D_full_s13",           dict(stack_frames=3, ablation="full",         seed=13, no_point_weight=1.0, in_w=48, in_h=28)),
        ("E_calibrated_s42",     dict(stack_frames=3, ablation="calibrated",   seed=42, no_point_weight=1.5, in_w=48, in_h=28)),
        ("E_calibrated_s7",      dict(stack_frames=3, ablation="calibrated",   seed=7,  no_point_weight=1.5, in_w=48, in_h=28)),
        ("E_calibrated_s13",     dict(stack_frames=3, ablation="calibrated",   seed=13, no_point_weight=1.5, in_w=48, in_h=28)),
        ("F_highres_72x42_s42",  dict(stack_frames=3, ablation="calibrated",   seed=42, no_point_weight=1.5, in_w=72, in_h=42)),
    ]

    results = {}
    for name, cfg in experiments:
        m = run_one(args.labels, args.out_dir / name, epochs=args.epochs, batch_size=args.batch_size, **cfg)
        results[name] = {
            "config": cfg,
            "splits": m.get("splits"),
            "temperature": m.get("temperature"),
            "best_epoch": m.get("best_epoch"),
            "val": m.get("val"),
            "test": m.get("test"),
        }

    # Aggregate 3-seed summaries for D (full) and E (calibrated)
    agg = {}
    for prefix in ["D_full", "E_calibrated"]:
        runs = [results[f"{prefix}_s{s}"]["test"] for s in (42, 7, 13)]
        agg[prefix] = {
            metric: {
                "mean": round(statistics.mean(r[metric] for r in runs), 4),
                "std": round(statistics.stdev(r[metric] for r in runs), 4),
            }
            for metric in ["top1", "top3", "mean_coord_err", "no_point_recall", "danger_forward_rate", "loss"]
            if all(r.get(metric) is not None for r in runs)
        }

    summary = {"runs": results, "multi_seed_summary": agg}
    (args.out_dir / "summary.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    print("\n=== MULTI-SEED SUMMARY ===")
    print(json.dumps(agg, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
