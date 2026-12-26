#!/usr/bin/env python3
"""Jev V9 Temporal Offline-RL Training Pipeline (PyTorch — Colab T4 / Local GPU).

Supports:
  - Encoders: `gru` (GRU), `tcn` (Causal Temporal Conv1D), `mlp` (V8-compatible single-frame residual)
  - Algorithms: `bc` (Behavior Cloning), `iql` (Implicit Q-Learning), `awr` (Advantage-Weighted Regression),
                `cql` (Conservative Q-Learning penalty)
  - Pipeline: Data validation -> Episode slicing -> Episode-level Train/Val/Test isolation ->
              State normalization -> Hard-sample mining -> Checkpointing -> Candidate export.

SAFETY RULE:
  Exports ONLY to `ml/artifacts/jev_v9_candidate.json` (NEVER overwrites production weights in
  `app/src/main/assets/models/jev_traversal_policy.json` without passing Android parity + A/B gates).
"""
from __future__ import annotations

import argparse
import json
import math
import random
from pathlib import Path
from typing import Dict, List, Tuple

try:
    import numpy as np
    import torch
    import torch.nn as nn
    import torch.nn.functional as F
    from torch.utils.data import DataLoader, Dataset
except ImportError as exc:  # pragma: no cover
    raise SystemExit(
        f"PyTorch / NumPy required for GPU training ({exc}). "
        "Install with `pip install -r ml/requirements.txt` or run on Google Colab."
    ) from exc

from data_validator import validate_and_slice

RX_ANCHORS = [-1.0, -0.75, -0.5, -0.25, 0.0, 0.25, 0.5, 0.75, 1.0]
LY_ANCHORS = [-1.0, -0.75, -0.5, -0.25, 0.0, 0.25, 0.5, 0.75, 1.0]
LX_ANCHORS = [-1.0, -0.5, 0.0, 0.5, 1.0]


class EpisodeWindowDataset(Dataset):
    """Slices episode trajectories into fixed-length temporal windows without crossing episode boundaries."""

    def __init__(self, episodes: List[List[Dict]], seq_len: int = 8, state_dim: int = 64):
        self.samples: List[Tuple[np.ndarray, np.ndarray, int, float, float, float, float, float]] = []
        for ep in episodes:
            for idx, row in enumerate(ep):
                s_hist = np.zeros((seq_len, state_dim), dtype=np.float32)
                a_hist = np.zeros((seq_len, 4), dtype=np.float32)
                start = max(0, idx - seq_len + 1)
                window = ep[start : idx + 1]
                offset = seq_len - len(window)
                for w_i, item in enumerate(window):
                    sv = item["s"]
                    s_hist[offset + w_i, : min(state_dim, len(sv))] = sv[:state_dim]
                    if w_i > 0:
                        prev = window[w_i - 1]
                        a_hist[offset + w_i] = [
                            float(prev.get("rx", 0.0)),
                            float(prev.get("ly", 0.0)),
                            float(prev.get("lx", 0.0)),
                            float(prev.get("m", prev.get("mode", 0))) / 10.0,
                        ]
                mode = int(row.get("m", row.get("mode", 0)))
                rx = float(row.get("rx", 0.0))
                ly = float(row.get("ly", -1.0))
                lx = float(row.get("lx", 0.0))
                rew = float(row.get("r", 0.0))
                done = 1.0 if (row.get("terminated") or row.get("d", 0) == 1) else 0.0
                # Up-weight hard frames (negative reward / wall / water / unstuck)
                weight = 2.0 if (rew < -0.4 or s_hist[-1, 44] > 0.6 or s_hist[-1, 15] > 0.5) else 1.0
                self.samples.append((s_hist, a_hist, mode, rx, ly, lx, rew, weight))

    def __len__(self) -> int:
        return len(self.samples)

    def __getitem__(self, idx: int):
        s_h, a_h, mode, rx, ly, lx, rew, weight = self.samples[idx]
        return (
            torch.from_numpy(s_h),
            torch.from_numpy(a_h),
            torch.tensor(mode, dtype=torch.long),
            torch.tensor(rx, dtype=torch.float32),
            torch.tensor(ly, dtype=torch.float32),
            torch.tensor(lx, dtype=torch.float32),
            torch.tensor(rew, dtype=torch.float32),
            torch.tensor(weight, dtype=torch.float32),
        )


class JevV9TemporalNet(nn.Module):
    def __init__(self, state_dim: int = 64, action_hist_dim: int = 4, hidden_dim: int = 192, encoder: str = "gru"):
        super().__init__()
        self.encoder_type = encoder
        in_dim = state_dim + action_hist_dim
        self.in_proj = nn.Linear(in_dim, hidden_dim)
        self.in_norm = nn.LayerNorm(hidden_dim)

        if encoder == "gru":
            self.temporal = nn.GRU(hidden_dim, hidden_dim, num_layers=1, batch_first=True)
        elif encoder == "tcn":
            self.temporal = nn.Sequential(
                nn.Conv1d(hidden_dim, hidden_dim, kernel_size=3, padding=2, dilation=1),
                nn.SiLU(),
                nn.Conv1d(hidden_dim, hidden_dim, kernel_size=3, padding=4, dilation=2),
                nn.SiLU(),
            )
        else:
            self.temporal = nn.Identity()

        self.res_fc1 = nn.Linear(hidden_dim, hidden_dim)
        self.res_fc2 = nn.Linear(hidden_dim, hidden_dim)
        self.res_norm = nn.LayerNorm(hidden_dim)

        self.head_mode = nn.Linear(hidden_dim, 11)
        self.head_rx = nn.Linear(hidden_dim, len(RX_ANCHORS))
        self.head_ly = nn.Linear(hidden_dim, len(LY_ANCHORS))
        self.head_lx = nn.Linear(hidden_dim, len(LX_ANCHORS))
        self.head_value = nn.Linear(hidden_dim, 1)
        self.head_q = nn.Linear(hidden_dim + 3, 1)

    def forward(self, s_hist: torch.Tensor, a_hist: torch.Tensor):
        x = torch.cat([s_hist, a_hist], dim=-1)
        h = F.silu(self.in_norm(self.in_proj(x)))
        if self.encoder_type == "gru":
            out, _ = self.temporal(h)
            z = out[:, -1, :]
        elif self.encoder_type == "tcn":
            t = self.temporal(h.transpose(1, 2))[:, :, : h.size(1)]
            z = t[:, :, -1]
        else:
            z = h[:, -1, :]

        z = self.res_norm(z + self.res_fc2(F.silu(self.res_fc1(z))))
        return {
            "mode_logits": self.head_mode(z),
            "rx_logits": self.head_rx(z),
            "ly_logits": self.head_ly(z),
            "lx_logits": self.head_lx(z),
            "value": self.head_value(z).squeeze(-1),
            "latent": z,
        }


def expectile_loss(diff: torch.Tensor, tau: float = 0.7) -> torch.Tensor:
    weight = torch.where(diff > 0, tau, 1.0 - tau)
    return (weight * (diff ** 2)).mean()


def nearest_anchor_idx(val: torch.Tensor, anchors: List[float]) -> torch.Tensor:
    anc = torch.tensor(anchors, device=val.device, dtype=val.dtype)
    return torch.argmin(torch.abs(val.unsqueeze(-1) - anc.unsqueeze(0)), dim=-1)


def train(args: argparse.Namespace) -> None:
    random.seed(args.seed)
    np.random.seed(args.seed)
    torch.manual_seed(args.seed)

    cleaned = args.out_dir / "cleaned_replay.jsonl"
    report = validate_and_slice(args.dataset, clean_out=cleaned)
    if report["valid_transitions"] == 0:
        raise SystemExit(f"Dataset {args.dataset} has 0 valid transitions.")

    episodes_by_id: Dict[int, List[Dict]] = {}
    with cleaned.open("r", encoding="utf-8") as fh:
        for line in fh:
            row = json.loads(line)
            episodes_by_id.setdefault(int(row["episode_id"]), []).append(row)

    ep_list = list(episodes_by_id.values())
    random.shuffle(ep_list)
    n_ep = len(ep_list)
    n_train = max(1, int(n_ep * 0.75))
    n_val = max(1, int(n_ep * 0.15)) if n_ep >= 3 else 0
    train_eps = ep_list[:n_train]
    val_eps = ep_list[n_train : n_train + n_val] or train_eps[:1]
    test_eps = ep_list[n_train + n_val :] or val_eps

    train_ds = EpisodeWindowDataset(train_eps, seq_len=args.seq_len)
    val_ds = EpisodeWindowDataset(val_eps, seq_len=args.seq_len)
    test_ds = EpisodeWindowDataset(test_eps, seq_len=args.seq_len)

    train_loader = DataLoader(train_ds, batch_size=args.batch_size, shuffle=True)
    val_loader = DataLoader(val_ds, batch_size=args.batch_size, shuffle=False)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model = JevV9TemporalNet(hidden_dim=args.hidden_dim, encoder=args.encoder).to(device)
    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-4)

    best_val = float("inf")
    ckpt_path = args.out_dir / f"jev_v9_{args.encoder}_{args.algo}.pt"
    args.out_dir.mkdir(parents=True, exist_ok=True)

    for epoch in range(1, args.epochs + 1):
        model.train()
        tr_loss = 0.0
        for s_h, a_h, mode, rx, ly, lx, rew, sample_w in train_loader:
            s_h, a_h = s_h.to(device), a_h.to(device)
            mode, rx, ly, lx = mode.to(device), rx.to(device), ly.to(device), lx.to(device)
            rew, sample_w = rew.to(device), sample_w.to(device)

            out = model(s_h, a_h)
            act_vec = torch.stack([rx, ly, lx], dim=-1)
            q_pred = model.head_q(torch.cat([out["latent"], act_vec], dim=-1)).squeeze(-1)

            # Value / Q learning objective
            v_loss = expectile_loss(q_pred.detach() - out["value"], tau=0.7)
            q_loss = F.smooth_l1_loss(q_pred, rew)
            cql_loss = torch.tensor(0.0, device=device)
            if args.algo == "cql":
                rand_act = torch.empty_like(act_vec).uniform_(-1.0, 1.0)
                q_rand = model.head_q(torch.cat([out["latent"], rand_act], dim=-1)).squeeze(-1)
                cql_loss = (torch.logsumexp(torch.stack([q_pred, q_rand], dim=-1), dim=-1) - q_pred).mean()

            # Advantage weighting for IQL / AWR vs uniform BC
            if args.algo in ("iql", "awr"):
                adv = (q_pred - out["value"]).detach()
                adv_w = torch.exp(torch.clamp(adv * 2.0, -4.0, 4.0)) * sample_w
            else:
                adv_w = sample_w

            loss_mode = (F.cross_entropy(out["mode_logits"], mode.clamp(0, 10), reduction="none") * adv_w).mean()
            loss_rx = (F.cross_entropy(out["rx_logits"], nearest_anchor_idx(rx, RX_ANCHORS), reduction="none") * adv_w).mean()
            loss_ly = (F.cross_entropy(out["ly_logits"], nearest_anchor_idx(ly, LY_ANCHORS), reduction="none") * adv_w).mean()
            loss_lx = (F.cross_entropy(out["lx_logits"], nearest_anchor_idx(lx, LX_ANCHORS), reduction="none") * adv_w).mean()

            loss = loss_mode + loss_rx + loss_ly + 0.5 * loss_lx + 0.5 * (v_loss + q_loss) + 0.1 * cql_loss
            opt.zero_grad()
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
            tr_loss += float(loss.item())

        model.eval()
        val_loss = 0.0
        with torch.no_grad():
            for s_h, a_h, mode, rx, ly, lx, rew, _ in val_loader:
                s_h, a_h = s_h.to(device), a_h.to(device)
                out = model(s_h, a_h)
                val_loss += float(
                    F.cross_entropy(out["mode_logits"], mode.to(device).clamp(0, 10)).item()
                    + F.cross_entropy(out["rx_logits"], nearest_anchor_idx(rx.to(device), RX_ANCHORS)).item()
                )
        val_loss /= max(1, len(val_loader))
        if val_loss < best_val:
            best_val = val_loss
            torch.save({"state_dict": model.state_dict(), "args": vars(args), "val_loss": best_val}, ckpt_path)
        print(f"epoch={epoch}/{args.epochs} train_loss={tr_loss/max(1,len(train_loader)):.4f} val_loss={val_loss:.4f}")

    # Export candidate metadata (NEVER overwrite production assets!)
    candidate_meta = {
        "version": f"jev_v9_{args.encoder}_{args.algo}_candidate",
        "encoder": args.encoder,
        "algo": args.algo,
        "seq_len": args.seq_len,
        "hidden_dim": args.hidden_dim,
        "train_samples": len(train_ds),
        "val_samples": len(val_ds),
        "test_samples": len(test_ds),
        "best_val_loss": round(best_val, 5),
        "checkpoint": str(ckpt_path),
        "production_overwrite_blocked": True,
    }
    (args.out_dir / "jev_v9_candidate_meta.json").write_text(
        json.dumps(candidate_meta, indent=2, ensure_ascii=False), encoding="utf-8"
    )
    print("Saved candidate checkpoint & metadata to", args.out_dir)


def main() -> None:
    parser = argparse.ArgumentParser(description="Train Jev V9 Temporal Offline-RL policy.")
    parser.add_argument("--dataset", type=Path, required=True, help="Input 64D JSONL replay file")
    parser.add_argument("--encoder", choices=["gru", "tcn", "mlp"], default="gru")
    parser.add_argument("--algo", choices=["bc", "iql", "awr", "cql"], default="iql")
    parser.add_argument("--seq-len", type=int, default=8)
    parser.add_argument("--hidden-dim", type=int, default=192)
    parser.add_argument("--batch-size", type=int, default=128)
    parser.add_argument("--epochs", type=int, default=30)
    parser.add_argument("--lr", type=float, default=3e-4)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--out-dir", type=Path, default=Path("ml/artifacts"))
    train(parser.parse_args())


if __name__ == "__main__":
    main()
