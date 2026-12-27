#!/usr/bin/env python3
"""Run reproducible real-data Jev V9 Temporal benchmark (GRU/TCN/MLP, BC/IQL, 3-seed + Visual-Goal branch)."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import statistics
import subprocess
import sys


def run_one(dataset: Path, out_dir: Path, encoder: str, algo: str, seed: int, epochs: int,
            extra: list[str] | None = None) -> dict:
    argv = [
        sys.executable, "-u", str(Path(__file__).resolve().parent / "train_jev_v9_temporal.py"),
        "--dataset", str(dataset),
        "--out-dir", str(out_dir),
        "--group-by", "session",
        "--encoder", encoder,
        "--algo", algo,
        "--seq-len", "8",
        "--hidden-dim", "192",
        "--epochs", str(epochs),
        "--batch-size", "128",
        "--seed", str(seed),
        *(extra or []),
    ]
    print(">>>", " ".join(argv), flush=True)
    subprocess.run(argv, check=True)
    folder = out_dir / f"{encoder}_{algo}_{seed}"
    return json.loads((folder / "metrics.json").read_text(encoding="utf8"))


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--dataset", type=Path, required=True)
    p.add_argument("--out-dir", type=Path, default=Path("ml/artifacts/v9_real_64d_v2"))
    p.add_argument("--epochs", type=int, default=25)
    args = p.parse_args()
    args.out_dir.mkdir(parents=True, exist_ok=True)

    runs = {}
    # 1. Multi-seed GRU+BC baseline on real farmer-pad 64D v2 sessions
    for seed in (42, 7, 13):
        runs[f"gru_bc_s{seed}"] = run_one(args.dataset, args.out_dir, "gru", "bc", seed, args.epochs)
    # 2. Encoder architecture comparison (TCN & MLP vs GRU, identical seed=42 & split)
    runs["tcn_bc_s42"] = run_one(args.dataset, args.out_dir, "tcn", "bc", 42, args.epochs)
    runs["mlp_bc_s42"] = run_one(args.dataset, args.out_dir, "mlp", "bc", 42, args.epochs)
    # 3. Offline RL comparison (IQL vs BC on GRU, identical seed=42 & split)
    runs["gru_iql_s42"] = run_one(args.dataset, args.out_dir, "gru", "iql", 42, args.epochs)
    # 4. V9 + 10D Zero-Init Visual-Goal Residual Branch (loaded from GRU+BC seed=42 backbone, frozen trunk)
    vis_out = args.out_dir / "visual_branch"
    vis_out.mkdir(parents=True, exist_ok=True)
    runs["gru_bc_visual_s42"] = run_one(
        args.dataset,
        vis_out,
        "gru",
        "bc",
        42,
        max(5, args.epochs // 5),
        extra=[
            "--visual-goal-branch",
            "--freeze-backbone",
            "--backbone", str(args.out_dir / "gru_bc_42" / "policy.pt"),
        ],
    )

    # Aggregate 3-seed GRU+BC mean/std
    gru_scores = [runs[f"gru_bc_s{s}"]["metrics"]["test"]["score"] for s in (42, 7, 13)]
    gru_btn = [runs[f"gru_bc_s{s}"]["metrics"]["test"]["button_accuracy"] for s in (42, 7, 13)]
    gru_rx = [runs[f"gru_bc_s{s}"]["metrics"]["test"]["axis_mae"]["rx"] for s in (42, 7, 13)]
    gru_ly = [runs[f"gru_bc_s{s}"]["metrics"]["test"]["axis_mae"]["ly"] for s in (42, 7, 13)]

    summary = {
        "dataset": str(args.dataset),
        "epochs": args.epochs,
        "gru_bc_3seed_summary": {
            "seeds": [42, 7, 13],
            "test_score_mean": round(statistics.mean(gru_scores), 5),
            "test_score_std": round(statistics.stdev(gru_scores), 5),
            "test_button_acc_mean": round(statistics.mean(gru_btn), 5),
            "test_rx_mae_mean": round(statistics.mean(gru_rx), 5),
            "test_ly_mae_mean": round(statistics.mean(gru_ly), 5),
        },
        "runs": {
            k: {
                "best_epoch": v["best_epoch"],
                "train_samples": v["train_samples"],
                "groups": v["groups"],
                "val": v["metrics"]["val"],
                "test": v["metrics"]["test"],
            }
            for k, v in runs.items()
        },
    }
    (args.out_dir / "benchmark_summary.json").write_text(
        json.dumps(summary, indent=2, allow_nan=False), encoding="utf8"
    )
    print("=== REAL V9 BENCHMARK SUMMARY ===")
    print(json.dumps(summary["gru_bc_3seed_summary"], indent=2))
    for k, v in summary["runs"].items():
        t = v["test"]
        print(
            f"{k:18s} | best_ep={v['best_epoch']:2d} | n_test={t['samples']:4d} | "
            f"rx_mae={t['axis_mae']['rx']:.4f} | ly_mae={t['axis_mae']['ly']:.4f} | "
            f"lx_mae={t['axis_mae']['lx']:.4f} | btn_acc={t['button_accuracy']:.4f} | "
            f"mode_acc={t['mode_accuracy']} | score={t['score']:.4f}"
        )


if __name__ == "__main__":
    main()
