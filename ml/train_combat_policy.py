#!/usr/bin/env python3
"""
Dedicated PyTorch training & Android JSON export pipeline for the Jev Combat Policy
(decoupled from the 64D overland traversal policy).

Reads real combat experience JSONL recorded by `JevCombatReplayLogger`
(`/data/local/tmp/jev_combat_replay.jsonl`, schema `combat_v1`, 20D observation ->
7 discrete tactical actions + 3D continuous stick `(lx, ly, rx)`), splits strictly by
`session` (never leaking adjacent frames), trains either `mlp` or short-sequence `gru`
with class-balanced cross-entropy + SmoothL1 stick regression, exports Android-compatible
`jev_combat_policy.json`, `metrics.json`, `combat_parity.txt`, and `best.pt`/`latest.pt`.
"""
from __future__ import annotations

import argparse
import json
import math
import random
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

INPUT_DIM = 20
NUM_ACTIONS = 7
ACTION_NAMES = [
    "ATTACK_COMBO",
    "CAST_SKILL_E",
    "CAST_BURST_Q",
    "DODGE_IFRAME",
    "SHIELD_OR_HEAL_SKILL",
    "EMERGENCY_SWAP",
    "ROTATE_TEAMMATE",
]


def set_seed(seed: int) -> None:
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    if torch.cuda.is_available():
        torch.cuda.manual_seed_all(seed)


def load_combat_jsonl(paths: list[Path]) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    for p in paths:
        if not p.is_file():
            continue
        with p.open("r", encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if not line:
                    continue
                try:
                    rec = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if rec.get("schema") != "combat_v1":
                    continue
                obs = rec.get("obs")
                if not isinstance(obs, list) or len(obs) != INPUT_DIM:
                    continue
                if not all(isinstance(v, (int, float)) and math.isfinite(float(v)) for v in obs):
                    continue
                if not rec.get("executed", True):
                    continue
                act = int(rec.get("action_idx", -1))
                if not (0 <= act < NUM_ACTIONS):
                    continue
                rows.append(rec)
    return rows


def split_by_session(rows: list[dict[str, Any]], val_ratio: float, seed: int) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    by_sess: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for r in rows:
        by_sess[str(r.get("session", "unknown"))].append(r)
    for sess_rows in by_sess.values():
        sess_rows.sort(key=lambda r: int(r.get("mono_ms", 0)))
    sessions = sorted(by_sess.keys())
    rng = random.Random(seed)
    rng.shuffle(sessions)
    if len(sessions) <= 1:
        # Single-session fallback: tail block split (no interleaved leakage)
        all_rows = by_sess[sessions[0]] if sessions else []
        cut = max(1, int(len(all_rows) * (1.0 - val_ratio)))
        return all_rows[:cut], all_rows[cut:]
    n_val = max(1, int(round(len(sessions) * val_ratio)))
    val_set = set(sessions[:n_val])
    train_rows: list[dict[str, Any]] = []
    val_rows: list[dict[str, Any]] = []
    for s in sessions:
        (val_rows if s in val_set else train_rows).extend(by_sess[s])
    return train_rows, val_rows


def build_sequences(rows: list[dict[str, Any]], seq_len: int) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    by_sess: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for r in rows:
        by_sess[str(r.get("session", "unknown"))].append(r)
    xs, ys_act, ys_stick = [], [], []
    for sess_rows in by_sess.values():
        sess_rows.sort(key=lambda r: int(r.get("mono_ms", 0)))
        obs_arr = np.asarray([r["obs"] for r in sess_rows], dtype=np.float32)
        for idx, r in enumerate(sess_rows):
            if seq_len <= 1:
                xs.append(obs_arr[idx])
            else:
                start = max(0, idx - seq_len + 1)
                win = obs_arr[start : idx + 1]
                if len(win) < seq_len:
                    pad = np.repeat(win[:1], seq_len - len(win), axis=0)
                    win = np.concatenate([pad, win], axis=0)
                xs.append(win)
            ys_act.append(int(r["action_idx"]))
            ys_stick.append([float(r.get("lx", 0.0)), float(r.get("ly", 0.0)), float(r.get("rx", 0.0))])
    return (
        np.asarray(xs, dtype=np.float32),
        np.asarray(ys_act, dtype=np.int64),
        np.asarray(ys_stick, dtype=np.float32),
    )


class CombatMlpNet(nn.Module):
    def __init__(self, input_dim: int = INPUT_DIM, hidden_dim: int = 64, num_actions: int = NUM_ACTIONS):
        super().__init__()
        self.fc1 = nn.Linear(input_dim, hidden_dim)
        self.fc2 = nn.Linear(hidden_dim, hidden_dim)
        self.act_head = nn.Linear(hidden_dim, num_actions)
        self.stick_head = nn.Linear(hidden_dim, 3)

    def forward(self, x: torch.Tensor) -> tuple[torch.Tensor, torch.Tensor]:
        if x.ndim == 3:
            x = x[:, -1, :]
        h = F.silu(self.fc1(x))
        h = F.silu(self.fc2(h))
        return self.act_head(h), torch.tanh(self.stick_head(h))


class CombatGruNet(nn.Module):
    def __init__(self, input_dim: int = INPUT_DIM, hidden_dim: int = 64, num_actions: int = NUM_ACTIONS):
        super().__init__()
        self.in_proj = nn.Linear(input_dim, hidden_dim)
        self.gru = nn.GRU(hidden_dim, hidden_dim, batch_first=True)
        self.act_head = nn.Linear(hidden_dim, num_actions)
        self.stick_head = nn.Linear(hidden_dim, 3)

    def forward(self, x: torch.Tensor) -> tuple[torch.Tensor, torch.Tensor]:
        if x.ndim == 2:
            x = x.unsqueeze(1)
        emb = F.silu(self.in_proj(x))
        out, _ = self.gru(emb)
        h = out[:, -1, :]
        return self.act_head(h), torch.tanh(self.stick_head(h))


def export_android_json(
    model: nn.Module,
    arch: str,
    mean: np.ndarray,
    std: np.ndarray,
    hidden_dim: int,
    out_path: Path,
) -> dict[str, Any]:
    sd = {k: v.detach().cpu().numpy() for k, v in model.state_dict().items()}
    if arch == "gru":
        weights = {
            "in_w": sd["in_proj.weight"].tolist(),
            "in_b": sd["in_proj.bias"].tolist(),
            "gru_w_ih": sd["gru.weight_ih_l0"].tolist(),
            "gru_b_ih": sd["gru.bias_ih_l0"].tolist(),
            "gru_w_hh": sd["gru.weight_hh_l0"].tolist(),
            "gru_b_hh": sd["gru.bias_hh_l0"].tolist(),
            "act_w": sd["act_head.weight"].tolist(),
            "act_b": sd["act_head.bias"].tolist(),
            "stick_w": sd["stick_head.weight"].tolist(),
            "stick_b": sd["stick_head.bias"].tolist(),
        }
    else:
        weights = {
            "fc1_w": sd["fc1.weight"].tolist(),
            "fc1_b": sd["fc1.bias"].tolist(),
            "fc2_w": sd["fc2.weight"].tolist(),
            "fc2_b": sd["fc2.bias"].tolist(),
            "act_w": sd["act_head.weight"].tolist(),
            "act_b": sd["act_head.bias"].tolist(),
            "stick_w": sd["stick_head.weight"].tolist(),
            "stick_b": sd["stick_head.bias"].tolist(),
        }
    payload = {
        "schema": "jev_combat_policy_v1",
        "arch": arch,
        "input_dim": INPUT_DIM,
        "hidden_dim": hidden_dim,
        "num_actions": NUM_ACTIONS,
        "action_names": ACTION_NAMES,
        "mean": mean.tolist(),
        "std": std.tolist(),
        "weights": weights,
    }
    out_path.write_text(json.dumps(payload, separators=(",", ":")), encoding="utf-8")
    return payload


def write_parity_probe(
    model: nn.Module,
    arch: str,
    mean: np.ndarray,
    std: np.ndarray,
    probe_obs: np.ndarray,
    out_path: Path,
) -> None:
    model.eval()
    norm = np.clip((probe_obs - mean) / np.where(std > 1e-6, std, 1.0), -8.0, 8.0)
    with torch.no_grad():
        if arch == "gru":
            # Feed step-by-step sequence to match Kotlin stateful predict()
            seq = torch.from_numpy(norm.astype(np.float32)).unsqueeze(0)
            emb = F.silu(model.in_proj(seq))
            out, _ = model.gru(emb)
            logits = model.act_head(out[0])
            sticks = torch.tanh(model.stick_head(out[0]))
            probs = F.softmax(logits, dim=-1).cpu().numpy()
            sticks_np = sticks.cpu().numpy()
        else:
            x = torch.from_numpy(norm.astype(np.float32))
            logits, sticks = model(x)
            probs = F.softmax(logits, dim=-1).cpu().numpy()
            sticks_np = sticks.cpu().numpy()
    lines = []
    for i in range(len(probe_obs)):
        obs_str = ",".join(f"{v:.6f}" for v in probe_obs[i])
        prob_str = ",".join(f"{v:.6f}" for v in probs[i])
        stick_str = ",".join(f"{v:.6f}" for v in sticks_np[i])
        lines.append(f"{obs_str}|{prob_str}|{stick_str}")
    out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def train(args: argparse.Namespace) -> dict[str, Any]:
    set_seed(args.seed)
    rows = load_combat_jsonl([Path(p) for p in args.data])
    if len(rows) < 8:
        raise SystemExit(f"Need >= 8 valid combat_v1 rows, found {len(rows)}")
    train_rows, val_rows = split_by_session(rows, args.val_ratio, args.seed)
    seq_len = args.seq_len if args.arch == "gru" else 1
    x_tr, y_tr, s_tr = build_sequences(train_rows, seq_len)
    x_va, y_va, s_va = build_sequences(val_rows, seq_len) if val_rows else (x_tr, y_tr, s_tr)

    flat_tr = x_tr.reshape(-1, INPUT_DIM)
    mean = flat_tr.mean(axis=0).astype(np.float32)
    std = np.maximum(flat_tr.std(axis=0), 1e-3).astype(np.float32)

    def norm_fn(arr: np.ndarray) -> torch.Tensor:
        return torch.from_numpy(np.clip((arr - mean) / std, -8.0, 8.0).astype(np.float32))

    device = torch.device("cuda" if torch.cuda.is_available() and not args.cpu else "cpu")
    model: nn.Module = (
        CombatGruNet(INPUT_DIM, args.hidden_dim, NUM_ACTIONS)
        if args.arch == "gru"
        else CombatMlpNet(INPUT_DIM, args.hidden_dim, NUM_ACTIONS)
    ).to(device)

    counts = Counter(y_tr.tolist())
    cls_weights = torch.tensor(
        [len(y_tr) / max(1, counts.get(c, 0) * NUM_ACTIONS) for c in range(NUM_ACTIONS)],
        dtype=torch.float32,
        device=device,
    ).clamp(0.25, 4.0)

    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-4)
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    x_tr_t, y_tr_t, s_tr_t = norm_fn(x_tr).to(device), torch.from_numpy(y_tr).to(device), torch.from_numpy(s_tr).to(device)
    x_va_t, y_va_t, s_va_t = norm_fn(x_va).to(device), torch.from_numpy(y_va).to(device), torch.from_numpy(s_va).to(device)

    best_val_loss = float("inf")
    best_metrics: dict[str, Any] = {}
    history = []

    for epoch in range(1, args.epochs + 1):
        model.train()
        perm = torch.randperm(len(x_tr_t), device=device)
        tr_loss_sum = 0.0
        steps = 0
        for start in range(0, len(x_tr_t), args.batch_size):
            idx = perm[start : start + args.batch_size]
            logits, sticks = model(x_tr_t[idx])
            loss_act = F.cross_entropy(logits, y_tr_t[idx], weight=cls_weights)
            loss_stk = F.smooth_l1_loss(sticks, s_tr_t[idx])
            loss = loss_act + 0.5 * loss_stk
            opt.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
            opt.step()
            tr_loss_sum += float(loss.item())
            steps += 1

        model.eval()
        with torch.no_grad():
            va_logits, va_sticks = model(x_va_t)
            va_loss_act = float(F.cross_entropy(va_logits, y_va_t).item())
            va_loss_stk = float(F.smooth_l1_loss(va_sticks, s_va_t).item())
            va_loss = va_loss_act + 0.5 * va_loss_stk
            va_acc = float((va_logits.argmax(dim=-1) == y_va_t).float().mean().item())
            va_mae = float((va_sticks - s_va_t).abs().mean().item())

        row_m = {
            "epoch": epoch,
            "train_loss": round(tr_loss_sum / max(1, steps), 5),
            "val_loss": round(va_loss, 5),
            "val_acc": round(va_acc, 4),
            "val_stick_mae": round(va_mae, 4),
        }
        history.append(row_m)
        torch.save({"model": model.state_dict(), "arch": args.arch, "mean": mean, "std": std, "epoch": epoch}, out_dir / "latest.pt")
        if va_loss < best_val_loss:
            best_val_loss = va_loss
            best_metrics = row_m
            torch.save({"model": model.state_dict(), "arch": args.arch, "mean": mean, "std": std, "epoch": epoch}, out_dir / "best.pt")

    best_ckpt = torch.load(out_dir / "best.pt", map_location="cpu", weights_only=False)
    model.to("cpu").load_state_dict(best_ckpt["model"])
    export_android_json(model, args.arch, mean, std, args.hidden_dim, out_dir / "jev_combat_policy.json")
    probe_raw = np.asarray([r["obs"] for r in (val_rows or train_rows)[:6]], dtype=np.float32)
    write_parity_probe(model, args.arch, mean, std, probe_raw, out_dir / "combat_parity.txt")

    summary = {
        "schema": "combat_train_v1",
        "arch": args.arch,
        "seed": args.seed,
        "hidden_dim": args.hidden_dim,
        "seq_len": seq_len,
        "total_rows": len(rows),
        "train_rows": len(train_rows),
        "val_rows": len(val_rows),
        "action_distribution": {ACTION_NAMES[k]: int(v) for k, v in sorted(counts.items())},
        "best": best_metrics,
        "device": str(device),
        "history_tail": history[-5:],
    }
    (out_dir / "metrics.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print(json.dumps(summary, indent=2))
    return summary


def main() -> None:
    p = argparse.ArgumentParser(description="Train Jev Combat Policy (MLP / GRU) and export Android JSON")
    p.add_argument("--data", nargs="+", required=True, help="One or more combat_v1 JSONL files")
    p.add_argument("--out-dir", required=True, help="Output directory for checkpoints, metrics, and JSON")
    p.add_argument("--arch", choices=["mlp", "gru"], default="gru")
    p.add_argument("--hidden-dim", type=int, default=64)
    p.add_argument("--seq-len", type=int, default=6)
    p.add_argument("--epochs", type=int, default=30)
    p.add_argument("--batch-size", type=int, default=32)
    p.add_argument("--lr", type=float, default=1.5e-3)
    p.add_argument("--val-ratio", type=float, default=0.2)
    p.add_argument("--seed", type=int, default=42)
    p.add_argument("--cpu", action="store_true")
    train(p.parse_args())


if __name__ == "__main__":
    main()
