#!/usr/bin/env python3
"""Unit tests for ml/train_combat_policy.py (MLP & GRU training, session isolation, export)."""
from __future__ import annotations

import argparse
import json
import tempfile
import unittest
from pathlib import Path

from train_combat_policy import INPUT_DIM, NUM_ACTIONS, load_combat_jsonl, split_by_session, train


def _make_synthetic_combat_jsonl(path: Path, n_sessions: int = 4, steps_per_session: int = 12) -> None:
    lines = []
    for s in range(n_sessions):
        for t in range(steps_per_session):
            hp = max(0.15, 0.95 - 0.05 * t)
            water = 0.7 if t % 4 == 0 else 0.05
            act = 5 if hp < 0.35 else (1 if t == 0 else (3 if water > 0.5 else 0))
            obs = [
                hp, -0.04, 0.85, 0.0, 0.72, 1.0, 0.0, 1.0, 0.75,
                1.0, 0.75, 0.2 if t % 2 == 0 else -0.2, 1.0,
                1.0 if t == 0 else 0.0, 0.0, water, 0.0, 0.0, 0.85, t / 40.0,
            ]
            assert len(obs) == INPUT_DIM
            rec = {
                "schema": "combat_v1",
                "session": f"sess_{s}",
                "camp": "windrise_slimes",
                "mono_ms": 1000 + t * 400,
                "obs": obs,
                "action_idx": act,
                "action": "ATTACK_COMBO",
                "lx": 0.7 if water > 0.5 else 0.0,
                "ly": 0.25 if water > 0.5 else -0.7,
                "rx": 0.15,
                "executed": True,
                "overridden": False,
                "reward": 0.2,
                "next_hp": hp,
                "next_engaged": True,
                "next_indicator": True,
                "next_swimming": False,
                "terminated": t == steps_per_session - 1,
            }
            lines.append(json.dumps(rec))
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


class CombatPolicyTrainerTest(unittest.TestCase):
    def test_session_split_has_zero_overlap(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "combat.jsonl"
            _make_synthetic_combat_jsonl(p, n_sessions=5, steps_per_session=10)
            rows = load_combat_jsonl([p])
            self.assertEqual(len(rows), 50)
            tr, va = split_by_session(rows, val_ratio=0.2, seed=42)
            tr_sess = {r["session"] for r in tr}
            va_sess = {r["session"] for r in va}
            self.assertEqual(len(tr_sess & va_sess), 0)
            self.assertGreater(len(tr), 0)
            self.assertGreater(len(va), 0)

    def test_train_exports_android_json_and_parity_for_mlp_and_gru(self) -> None:
        for arch in ("mlp", "gru"):
            with tempfile.TemporaryDirectory() as td:
                data_path = Path(td) / "combat.jsonl"
                out_dir = Path(td) / f"out_{arch}"
                _make_synthetic_combat_jsonl(data_path)
                args = argparse.Namespace(
                    data=[str(data_path)],
                    out_dir=str(out_dir),
                    arch=arch,
                    hidden_dim=32,
                    seq_len=4,
                    epochs=4,
                    batch_size=16,
                    lr=2e-3,
                    val_ratio=0.25,
                    seed=42,
                    cpu=True,
                )
                summary = train(args)
                self.assertEqual(summary["arch"], arch)
                exported = json.loads((out_dir / "jev_combat_policy.json").read_text(encoding="utf-8"))
                self.assertEqual(exported["schema"], "jev_combat_policy_v1")
                self.assertEqual(exported["input_dim"], INPUT_DIM)
                self.assertEqual(exported["num_actions"], NUM_ACTIONS)
                self.assertTrue((out_dir / "combat_parity.txt").is_file())
                self.assertTrue((out_dir / "best.pt").is_file())
                self.assertTrue((out_dir / "latest.pt").is_file())


if __name__ == "__main__":
    unittest.main()
