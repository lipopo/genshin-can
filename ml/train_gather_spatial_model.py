#!/usr/bin/env python3
"""Train JEV Spatial Gather V1 multi-task lightweight student network (`train_gather_spatial_model.py`).

Architecture (`JevSpatialGatherV1Net`, ~38.4K parameters):
- Context branch: 2-frame stacked 48x28 toast-masked RGB (`[6, 28, 48]`) -> 3x Conv-BN-SiLU -> Pool(1,2) -> 96D
- High-res ROI branch: 24x24 target crop (`[3, 24, 24]`) -> 2x Conv-BN-SiLU -> Pool(1,1) -> 32D
- Ego-kinematic branch: 8D vector -> Linear(8, 16) + SiLU -> 16D
- Shared trunk: Linear(144, 96) + SiLU -> 6 masked heads (Detection+Anchor, Depth+Ranking, Height,
  Attachment, Stand+Corridor, Confidence).
"""

from __future__ import annotations

import argparse
import base64
import json
import random
from pathlib import Path
from typing import Any

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

from build_gather_temporal_dataset import stand_counts, training_splits
from export_gather_spatial_android import export_all_precisions
from validate_gather_spatial_dataset import validate_spatial_jsonl


def _conv_bn_silu(in_c: int, out_c: int) -> nn.Sequential:
    return nn.Sequential(
        nn.Conv2d(in_c, out_c, kernel_size=3, stride=2, padding=1, bias=True),
        nn.BatchNorm2d(out_c),
        nn.SiLU(),
    )


class JevSpatialGatherV1Net(nn.Module):
    def __init__(self, ablation: str = "full") -> None:
        super().__init__()
        self.ablation = ablation
        self.ctx_conv1 = _conv_bn_silu(6, 16)
        self.ctx_conv2 = _conv_bn_silu(16, 32)
        self.ctx_conv3 = _conv_bn_silu(32, 48)
        self.roi_conv1 = _conv_bn_silu(3, 16)
        self.roi_conv2 = _conv_bn_silu(16, 32)
        self.kin_fc = nn.Linear(8, 16)
        self.trunk_fc = nn.Linear(96 + 32 + 16, 96)

        self.head_detect = nn.Linear(96, 3)
        self.head_depth = nn.Linear(96, 2)
        self.head_height = nn.Linear(96, 4)
        self.head_surface = nn.Linear(96, 7)
        self.head_stand = nn.Linear(96, 4)
        self.head_conf = nn.Linear(96, 1)

    def forward(
        self,
        ctx_chw: torch.Tensor,
        roi_chw: torch.Tensor,
        kin8: torch.Tensor,
    ) -> dict[str, torch.Tensor]:
        if self.ablation == "single_frame":
            ctx_chw = torch.cat([ctx_chw[:, 3:], ctx_chw[:, 3:]], dim=1)
        elif self.ablation == "no_roi":
            roi_chw = torch.zeros_like(roi_chw)
        elif self.ablation == "no_kinematic":
            kin8 = torch.zeros_like(kin8)

        c = self.ctx_conv3(self.ctx_conv2(self.ctx_conv1(ctx_chw)))
        c_pool = F.adaptive_avg_pool2d(c, (1, 2)).flatten(1)
        r = self.roi_conv2(self.roi_conv1(roi_chw))
        r_pool = F.adaptive_avg_pool2d(r, (1, 1)).flatten(1)
        k = F.silu(self.kin_fc(kin8))
        trunk = F.silu(self.trunk_fc(torch.cat([c_pool, r_pool, k], dim=1)))

        return {
            "detect": self.head_detect(trunk),
            "depth": self.head_depth(trunk),
            "height": self.head_height(trunk),
            "surface": self.head_surface(trunk),
            "stand": self.head_stand(trunk),
            "conf": self.head_conf(trunk),
        }

    def forward_dict(
        self,
        ctx_chw: torch.Tensor,
        roi_chw: torch.Tensor,
        kin8: torch.Tensor,
        temperature: float = 1.0,
    ) -> dict[str, Any]:
        out = self.forward(ctx_chw, roi_chw, kin8)
        temp = max(0.25, min(4.0, float(temperature)))
        det = out["detect"][0]
        dep = out["depth"][0]
        hgt = F.softmax(out["height"][0] / temp, dim=-1)
        srf = F.softmax(out["surface"][0] / temp, dim=-1)
        std = out["stand"][0]
        unc = F.softplus(out["conf"][0, 0])
        conf = torch.clamp(1.0 / (1.0 + unc), 0.05, 0.99)
        return {
            "present_prob": float(torch.sigmoid(det[0] / temp).item()),
            "anchor_uv": [float(torch.sigmoid(det[1]).item()), float(torch.sigmoid(det[2]).item())],
            "rel_depth": float(torch.sigmoid(dep[0]).item()),
            "approach_trend": float(torch.tanh(dep[1]).item()),
            "height_probs": [float(x) for x in hgt.tolist()],
            "surface_probs": [float(x) for x in srf.tolist()],
            "stand_xy_corridor": [
                float(torch.tanh(std[0]).item() * 12.0),
                float(torch.tanh(std[1]).item() * 12.0),
                float(torch.sigmoid(std[2]).item() * 12.0),
                float(0.8 + torch.sigmoid(std[3]).item() * 2.4),
            ],
            "confidence": float(conf.item()),
        }


def _decode_rgb_chw(b64_str: str | None, h: int, w: int) -> np.ndarray:
    if not b64_str:
        return np.zeros((3, h, w), dtype=np.float32)
    raw = np.frombuffer(base64.b64decode(b64_str), dtype=np.uint8)
    expected = h * w * 3
    if raw.size != expected:
        return np.zeros((3, h, w), dtype=np.float32)
    hwc = raw.reshape((h, w, 3)).astype(np.float32) / 127.5 - 1.0
    return np.transpose(hwc, (2, 0, 1))


def tensorize_records(records: list[dict[str, Any]]) -> dict[str, torch.Tensor]:
    n = len(records)
    ctx = np.zeros((n, 6, 28, 48), dtype=np.float32)
    roi = np.zeros((n, 3, 24, 24), dtype=np.float32)
    kin = np.zeros((n, 8), dtype=np.float32)

    y_present = np.zeros(n, dtype=np.float32)
    y_uv = np.zeros((n, 2), dtype=np.float32)
    y_depth = np.zeros((n, 2), dtype=np.float32)
    y_height = np.zeros(n, dtype=np.int64)
    y_surface = np.zeros(n, dtype=np.int64)
    y_stand = np.zeros((n, 4), dtype=np.float32)
    masks = np.zeros((n, 7), dtype=np.float32)

    for i, r in enumerate(records):
        ctx[i, :3] = _decode_rgb_chw(r.get("prev_rgb48x28"), 28, 48)
        ctx[i, 3:] = _decode_rgb_chw(r.get("cur_rgb48x28"), 28, 48)
        roi[i] = _decode_rgb_chw(r.get("roi24x24"), 24, 24)
        kin[i] = np.array(r["kinematic8"], dtype=np.float32)

        lbl = r["labels"]
        msk = r["masks"]
        y_present[i] = float(lbl["present"])
        y_uv[i] = [float(lbl["anchor_u"]), float(lbl["anchor_v"])]
        y_depth[i] = [float(lbl["rel_depth"]), float(lbl["approach_trend"])]
        y_height[i] = int(lbl["height_idx"])
        y_surface[i] = int(lbl["surface_idx"])
        y_stand[i] = [
            float(lbl["stand_dx"]),
            float(lbl["stand_dy"]),
            float(lbl["clear_len"]),
            float(lbl["half_width"]),
        ]
        masks[i] = [
            float(msk["detect"]),
            float(msk["anchor"]),
            float(msk["depth"]),
            float(msk["height"]),
            float(msk["surface"]),
            float(msk["stand"]),
            float(msk["corridor"]),
        ]

    return {
        "ctx": torch.from_numpy(ctx),
        "roi": torch.from_numpy(roi),
        "kin": torch.from_numpy(kin),
        "y_present": torch.from_numpy(y_present),
        "y_uv": torch.from_numpy(y_uv),
        "y_depth": torch.from_numpy(y_depth),
        "y_height": torch.from_numpy(y_height),
        "y_surface": torch.from_numpy(y_surface),
        "y_stand": torch.from_numpy(y_stand),
        "masks": torch.from_numpy(masks),
    }


def compute_multitask_loss(
    out: dict[str, torch.Tensor],
    batch: dict[str, torch.Tensor],
) -> tuple[torch.Tensor, dict[str, float]]:
    m = batch["masks"]
    det = out["detect"]
    dep = out["depth"]
    std = out["stand"]

    # 1. Detection + Anchor UV
    l_pres = F.binary_cross_entropy_with_logits(det[:, 0], batch["y_present"], reduction="none")
    l_detect = (l_pres * m[:, 0]).sum() / m[:, 0].sum().clamp_min(1.0)

    pred_uv = torch.sigmoid(det[:, 1:3])
    l_uv_raw = F.smooth_l1_loss(pred_uv, batch["y_uv"], reduction="none").mean(dim=1)
    l_anchor = (l_uv_raw * m[:, 1]).sum() / m[:, 1].sum().clamp_min(1.0)

    # 2. Relative depth + pairwise ranking loss + approach trend
    pred_d = torch.sigmoid(dep[:, 0])
    pred_tr = torch.tanh(dep[:, 1])
    l_dep_reg = (
        (F.smooth_l1_loss(pred_d, batch["y_depth"][:, 0], reduction="none")
         + 0.4 * F.smooth_l1_loss(pred_tr, batch["y_depth"][:, 1], reduction="none"))
        * m[:, 2]
    ).sum() / m[:, 2].sum().clamp_min(1.0)

    # Pairwise depth ranking across valid depth samples in batch
    valid_d = torch.nonzero(m[:, 2] > 0.5, as_tuple=False).squeeze(-1)
    if valid_d.numel() >= 2:
        pd = pred_d[valid_d]
        td = batch["y_depth"][valid_d, 0]
        diff_t = td[:, None] - td[None, :]
        pair_mask = (diff_t.abs() > 0.06).float()
        sign_t = torch.sign(diff_t)
        rank_margin = F.relu(0.04 - sign_t * (pd[:, None] - pd[None, :])) * pair_mask
        l_rank = rank_margin.sum() / pair_mask.sum().clamp_min(1.0)
    else:
        l_rank = torch.tensor(0.0, device=det.device)

    # 3. Height & Surface classification (masked)
    l_h_raw = F.cross_entropy(out["height"], batch["y_height"], reduction="none")
    l_height = (l_h_raw * m[:, 3]).sum() / m[:, 3].sum().clamp_min(1.0)

    l_s_raw = F.cross_entropy(out["surface"], batch["y_surface"], reduction="none")
    l_surface = (l_s_raw * m[:, 4]).sum() / m[:, 4].sum().clamp_min(1.0)

    # 4. Interaction Stand XY + Corridor (only when metrically verified & unambiguous!)
    pred_stand = torch.stack(
        [
            torch.tanh(std[:, 0]) * 12.0,
            torch.tanh(std[:, 1]) * 12.0,
            torch.sigmoid(std[:, 2]) * 12.0,
            0.8 + torch.sigmoid(std[:, 3]) * 2.4,
        ],
        dim=1,
    )
    components = F.smooth_l1_loss(pred_stand, batch["y_stand"], reduction="none")
    l_st_raw = (components[:, :2].mean(1) + m[:, 6] * components[:, 2:].mean(1)) / (1 + m[:, 6])
    l_stand = (l_st_raw * m[:, 5]).sum() / m[:, 5].sum().clamp_min(1.0)

    # 5. Epistemic/Aleatoric Confidence calibration (heteroscedastic NLL proxy)
    sample_err = (l_pres.detach() + l_h_raw.detach() * m[:, 3] * 0.4 + l_uv_raw.detach() * m[:, 1]).clamp(0.0, 4.0)
    unc = F.softplus(out["conf"][:, 0])
    conf_raw = sample_err / (unc + 0.15) + 0.25 * torch.log1p(unc)
    l_conf = (conf_raw * m[:, 0]).sum() / m[:, 0].sum().clamp_min(1.0)

    total = (
        1.0 * l_detect
        + 1.4 * l_anchor
        + 1.0 * (l_dep_reg + 0.8 * l_rank)
        + 1.1 * l_height
        + 1.1 * l_surface
        + 1.3 * l_stand
        + 0.35 * l_conf
    )
    parts = {
        "total": float(total.item()),
        "detect": float(l_detect.item()),
        "anchor": float(l_anchor.item()),
        "depth": float((l_dep_reg + l_rank).item()),
        "height": float(l_height.item()),
        "surface": float(l_surface.item()),
        "stand": float(l_stand.item()),
        "conf": float(l_conf.item()),
    }
    return total, parts


@torch.no_grad()
def evaluate_split(model: JevSpatialGatherV1Net, data: dict[str, torch.Tensor], device: torch.device) -> dict[str, Any]:
    n = data["ctx"].shape[0]
    if n == 0:
        return {"n": 0}
    model.eval()
    batch = {k: v.to(device) for k, v in data.items()}
    out = model(batch["ctx"], batch["roi"], batch["kin"])
    loss, parts = compute_multitask_loss(out, batch)

    pres_pred = (torch.sigmoid(out["detect"][:, 0]) >= 0.5).float()
    def accuracy(pred, target, column):
        valid = batch["masks"][:, column] > .5
        return round(float((pred[valid] == target[valid]).float().mean().item()), 4) if valid.any() else None

    m_uv = batch["masks"][:, 1] > 0.5
    uv_mae = (
        float((torch.sigmoid(out["detect"][m_uv, 1:3]) - batch["y_uv"][m_uv]).abs().mean().item())
        if bool(m_uv.any())
        else None
    )


    # Pairwise depth ranking accuracy
    valid_d = torch.nonzero(batch["masks"][:, 2] > 0.5, as_tuple=False).squeeze(-1)
    rank_acc = None
    if valid_d.numel() >= 2:
        pd = torch.sigmoid(out["depth"][valid_d, 0])
        td = batch["y_depth"][valid_d, 0]
        diff_t = td[:, None] - td[None, :]
        valid_pairs = diff_t.abs() > 0.06
        if bool(valid_pairs.any()):
            agree = (torch.sign(pd[:, None] - pd[None, :]) == torch.sign(diff_t))[valid_pairs]
            rank_acc = float(agree.float().mean().item())

    m_st = batch["masks"][:, 5] > 0.5
    stand_mae_u = None
    if bool(m_st.any()):
        std = out["stand"][m_st]
        pred_xy = torch.stack([torch.tanh(std[:, 0]) * 12.0, torch.tanh(std[:, 1]) * 12.0], dim=1)
        stand_mae_u = float(torch.norm(pred_xy - batch["y_stand"][m_st, :2], dim=1).mean().item())

    return {
        "n": int(n),
        "loss": round(float(loss.item()), 5),
        "loss_parts": {k: round(v, 5) for k, v in parts.items()},
        "present_acc": accuracy(pres_pred, batch["y_present"], 0),
        "anchor_uv_mae": round(uv_mae, 4) if uv_mae is not None else None,
        "depth_rank_acc": round(rank_acc, 4) if rank_acc is not None else None,
        "height_acc": accuracy(out["height"].argmax(1), batch["y_height"], 3),
        "surface_acc": accuracy(out["surface"].argmax(1), batch["y_surface"], 4),
        "stand_xy_err_units": round(stand_mae_u, 4) if stand_mae_u is not None else None,
        "stand_n": int(m_st.sum().item()),
    }


def train_spatial_model(
    data_jsonl: Path,
    out_dir: Path,
    ablation: str = "full",
    epochs: int = 35,
    batch_size: int = 32,
    lr: float = 1e-3,
    seed: int = 42,
    resume: Path | None = None,
    min_stand: int = 0,
) -> dict[str, Any]:
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    if torch.cuda.is_available():
        torch.cuda.manual_seed_all(seed)

    report = validate_spatial_jsonl(data_jsonl)
    if not report["is_clean"]:
        raise ValueError(f"Spatial dataset failed validation: {report['errors_preview']}")

    splits = training_splits(report["rows"], min_stand)
    val_records = splits["val"]
    test_records = splits["test"]

    train_t = tensorize_records(splits["train"])
    val_t = tensorize_records(val_records)
    test_t = tensorize_records(test_records)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model = JevSpatialGatherV1Net(ablation=ablation).to(device)
    param_count = sum(p.numel() for p in model.parameters())
    optimizer = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=1e-4)

    start_epoch = 1
    best_val_loss = float("inf")
    best_epoch = 1
    out_dir.mkdir(parents=True, exist_ok=True)

    if resume:
        ckpt = torch.load(resume, map_location=device, weights_only=True)
        if ckpt.get("data_sha256") != report["sha256"] or ckpt.get("split_seed") != 42:
            raise ValueError("Resume requires identical verified data and split. Use a fresh run on changed data.")
        model.load_state_dict(ckpt["model"])
        optimizer.load_state_dict(ckpt["optimizer"])
        start_epoch = int(ckpt["epoch"]) + 1
        if start_epoch > epochs:
            raise ValueError("Resume requires epochs greater than the checkpoint epoch")
        # A fresh Colab job has no best.pt. Score the loaded model as the initial candidate.
        best_val_loss = evaluate_split(model, val_t, device)["loss"]
        best_epoch = start_epoch - 1
        torch.save(dict(ckpt, best_val_loss=best_val_loss, best_epoch=best_epoch), out_dir / "best.pt")

    n_train = train_t["ctx"].shape[0]
    history: list[dict[str, Any]] = []

    for epoch in range(start_epoch, epochs + 1):
        model.train()
        perm = torch.randperm(n_train)
        epoch_losses = []
        for start in range(0, n_train, batch_size):
            idx = perm[start : start + batch_size]
            batch = {k: v[idx].to(device) for k, v in train_t.items()}
            optimizer.zero_grad()
            out = model(batch["ctx"], batch["roi"], batch["kin"])
            loss, _ = compute_multitask_loss(out, batch)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
            optimizer.step()
            epoch_losses.append(float(loss.item()))

        val_metrics = evaluate_split(model, val_t, device)
        val_loss = float(val_metrics["loss"])
        history.append({"epoch": epoch, "train_loss": round(sum(epoch_losses) / max(1, len(epoch_losses)), 5), "val_loss": val_loss})

        latest_payload = {
            "data_sha256": report["sha256"],
            "split_seed": 42,
            "epoch": epoch,
            "model": model.state_dict(),
            "optimizer": optimizer.state_dict(),
            "best_val_loss": min(best_val_loss, val_loss),
            "best_epoch": epoch if val_loss <= best_val_loss else best_epoch,
            "ablation": ablation,
            "seed": seed,
        }
        torch.save(latest_payload, out_dir / "latest.pt")

        if val_loss <= best_val_loss:
            best_val_loss = val_loss
            best_epoch = epoch
            torch.save(latest_payload, out_dir / "best.pt")

    # Reload best checkpoint & calibrate temperature on val split
    best_ckpt = torch.load(out_dir / "best.pt", map_location=device)
    model.load_state_dict(best_ckpt["model"])
    model.eval()

    best_temp = 1.0
    known = val_t["masks"][:, 3] > .5
    if known.sum() >= 4:
        with torch.no_grad():
            v_out = model(val_t["ctx"].to(device), val_t["roi"].to(device), val_t["kin"].to(device))
            best_nll = float("inf")
            for cand_t in (0.75, 0.90, 1.0, 1.15, 1.35, 1.60):
                nll = float(F.cross_entropy(v_out["height"][known.to(device)] / cand_t, val_t["y_height"][known].to(device)).item())
                if nll < best_nll:
                    best_nll = nll
                    best_temp = cand_t

    final_val = evaluate_split(model, val_t, device)
    final_test = evaluate_split(model, test_t, device)

    probe_sample = (
        test_t["ctx"][0].numpy(),
        test_t["roi"][0].numpy(),
        test_t["kin"][0].numpy(),
    )
    export_stats = export_all_precisions(model, out_dir, best_temp, ablation, probe_sample)

    metrics = {
        "schema": "jev_spatial_gather_train_v1",
        "split_seed": 42,
        "stand_counts": stand_counts(splits),
        "ablation": ablation,
        "seed": seed,
        "epochs": epochs,
        "best_epoch": best_epoch,
        "temperature": best_temp,
        "parameters": param_count,
        "device": str(device),
        "data_sha256": report["sha256"],
        "split_counts": {
            "train": len(splits["train"]),
            "val": len(splits["val"]),
            "test": len(splits["test"]),
        },
        "val": final_val,
        "test": final_test,
        "exports": export_stats,
        "history_tail": history[-5:],
    }
    (out_dir / "metrics.json").write_text(json.dumps(metrics, indent=2, ensure_ascii=False), encoding="utf-8")
    return metrics


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Train JEV Spatial Gather V1 student model")
    parser.add_argument("--data", type=Path, required=True, help="Validated/annotated spatial gather JSONL")
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--ablation", choices=("full", "single_frame", "no_roi", "no_kinematic"), default="full")
    parser.add_argument("--epochs", type=int, default=35)
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--lr", type=float, default=1e-3)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--resume", type=Path, default=None)
    parser.add_argument("--min-stand", type=int, default=0)
    args = parser.parse_args(argv)

    metrics = train_spatial_model(
        data_jsonl=args.data,
        out_dir=args.out_dir,
        ablation=args.ablation,
        epochs=args.epochs,
        batch_size=args.batch_size,
        lr=args.lr,
        seed=args.seed,
        resume=args.resume,
        min_stand=args.min_stand,
    )
    print(json.dumps({k: v for k, v in metrics.items() if k != "history_tail"}, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
