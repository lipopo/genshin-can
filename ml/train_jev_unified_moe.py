#!/usr/bin/env python3
"""Train JEV-MoE V1 (`JevUnifiedMoENet`) — Unified Sparse Mixture-of-Experts Embodied Model.

Unifies ALL three real `farmer-pad` embodied tasks into ONE checkpoint:
  0. Overland Traversal Navigation (64D state + 8D prev action -> 11 modes + 3 axes + 5 buttons + value)
  1. Autonomous Combat (`combat_v2` 64D -> 11 tactical actions + 3 continuous sticks)
  2. 3D Spatial Gather (2-frame 48x28 RGB + 24x24 ROI + 8D kin -> detect/anchor/depth/height/surface/stand/conf)

Architecture (`arch="moe"` vs matched `arch="dense"` ablation):
  - Shared Visual Stem (Conv-BN-SiLU x3 context + x2 ROI -> 128D, gated when vision is present)
  - Domain Adapters + Shared LayerNorm + Shared GRU(128) Temporal Backbone
  - DeepSeek-MoE Hybrid Layer: 1 Always-On Shared Generalist Expert (`128->192->128`) +
    N=6 Sparse Routed Specialized Experts (`128->128->128`, Top-K=2 active per step!) +
    Switch Transformer load-balancing loss + router z-loss.
  - Strict session-isolated (Nav/Combat) and session+36u-cluster-isolated (Spatial) splits.
"""

from __future__ import annotations

import argparse
from collections import Counter
import copy
import json
import random
from pathlib import Path
from typing import Any

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
from torch.utils.data import DataLoader, TensorDataset

from build_gather_temporal_dataset import stand_counts, training_splits
from combat_schema import load_combat_jsonl
from data_validator import validate_and_slice
from export_jev_moe_android import TASK_COMBAT, TASK_NAV, TASK_SPATIAL, export_moe_all_precisions
from self_supervised_rl import derive_nav_self_supervised_signals
from train_combat_policy import build_sequences as build_combat_sequences, split_by_session as split_combat_sessions
from train_gather_spatial_model import tensorize_records as tensorize_spatial_records
from train_jev_v9_temporal import EpisodeWindowDataset, split_groups as split_nav_groups
from validate_gather_spatial_dataset import validate_spatial_jsonl


def _conv_bn_silu(in_c: int, out_c: int) -> nn.Sequential:
    return nn.Sequential(
        nn.Conv2d(in_c, out_c, kernel_size=3, stride=2, padding=1, bias=True),
        nn.BatchNorm2d(out_c),
        nn.SiLU(),
    )


class UnifiedVisualStem(nn.Module):
    def __init__(self, d_model: int = 128, dropout: float = 0.15) -> None:
        super().__init__()
        self.dropout = float(dropout)
        self.ctx_conv1 = _conv_bn_silu(6, 16)
        self.ctx_conv2 = _conv_bn_silu(16, 32)
        self.ctx_conv3 = _conv_bn_silu(32, 48)
        self.roi_conv1 = _conv_bn_silu(3, 16)
        self.roi_conv2 = _conv_bn_silu(16, 32)
        self.proj = nn.Linear(96 + 32, d_model)

    def forward(self, ctx_chw: torch.Tensor, roi_chw: torch.Tensor) -> torch.Tensor:
        c = self.ctx_conv3(self.ctx_conv2(self.ctx_conv1(ctx_chw)))
        c_pool = F.adaptive_avg_pool2d(c, (1, 2)).flatten(1)
        r = self.roi_conv2(self.roi_conv1(roi_chw))
        r_pool = F.adaptive_avg_pool2d(r, (1, 1)).flatten(1)
        feat = F.silu(self.proj(torch.cat([c_pool, r_pool], dim=1)))
        return F.dropout(feat, p=self.dropout, training=self.training)


class JevUnifiedMoENet(nn.Module):
    def __init__(
        self,
        arch: str = "moe",
        d_model: int = 128,
        num_experts: int = 6,
        top_k: int = 2,
        shared_hidden: int = 192,
        expert_hidden: int = 128,
        dropout: float = 0.15,
    ) -> None:
        super().__init__()
        self.arch = arch
        self.d_model = d_model
        self.num_experts = num_experts if arch == "moe" else 0
        self.top_k = top_k if arch == "moe" else 0
        self.shared_hidden = shared_hidden if arch == "moe" else (shared_hidden + 2 * expert_hidden)
        self.expert_hidden = expert_hidden
        self.dropout = float(dropout)

        self.vision = UnifiedVisualStem(d_model, dropout=self.dropout)
        self.nav_adapter = nn.Linear(72, d_model)
        self.combat_adapter = nn.Linear(64, d_model)
        self.spatial_adapter = nn.Linear(8, d_model)
        # V2 Zero-initialized multimodal adapters (strictly 0 when unobserved -> zero shift!)
        self.vis_to_trunk = nn.Linear(d_model, d_model)
        nn.init.zeros_(self.vis_to_trunk.weight)
        nn.init.zeros_(self.vis_to_trunk.bias)
        self.kin_mem_proj = nn.Linear(16, d_model)
        nn.init.zeros_(self.kin_mem_proj.weight)
        nn.init.zeros_(self.kin_mem_proj.bias)
        self.task_embed = nn.Embedding(3, d_model)

        self.in_norm = nn.LayerNorm(d_model)
        self.gru = nn.GRU(d_model, d_model, batch_first=True)

        # Always-on shared generalist expert (DeepSeek-MoE hybrid)
        self.shared_fc1 = nn.Linear(d_model, self.shared_hidden)
        self.shared_fc2 = nn.Linear(self.shared_hidden, d_model)

        # Sparse routed specialized experts
        if self.num_experts > 0:
            self.router = nn.Linear(d_model + 3, self.num_experts)
            self.experts = nn.ModuleList([
                nn.Sequential(
                    nn.Linear(d_model, expert_hidden),
                    nn.SiLU(),
                    nn.Linear(expert_hidden, d_model),
                )
                for _ in range(self.num_experts)
            ])
        else:
            self.router = None
            self.experts = nn.ModuleList()

        self.post_norm = nn.LayerNorm(d_model)

        # Domain heads
        self.nav_mode = nn.Linear(d_model, 11)
        self.nav_ctrl = nn.Linear(d_model + 11, 8)
        self.nav_value = nn.Linear(d_model, 1)
        # V2 Self-supervised 12D near-field traversability head (absorbs legacy V4 CNN!)
        self.nav_trav12 = nn.Linear(d_model, 12)
        # V2 Training-only Dual-Q Critics for Offline IQL RL (excluded from Android JSON)
        self.nav_q1 = nn.Sequential(nn.Linear(d_model + 8, d_model), nn.SiLU(), nn.Linear(d_model, 1))
        self.nav_q2 = nn.Sequential(nn.Linear(d_model + 8, d_model), nn.SiLU(), nn.Linear(d_model, 1))

        self.combat_action = nn.Linear(d_model, 11)
        self.combat_stick = nn.Linear(d_model, 3)

        self.spatial_detect = nn.Linear(d_model, 3)
        self.spatial_depth = nn.Linear(d_model, 2)
        self.spatial_height = nn.Linear(d_model, 4)
        self.spatial_surface = nn.Linear(d_model, 7)
        self.spatial_stand = nn.Linear(d_model, 4)
        self.spatial_conf = nn.Linear(d_model, 1)

    def nav_q_values(self, z: torch.Tensor, act8: torch.Tensor) -> tuple[torch.Tensor, torch.Tensor]:
        za = torch.cat([z, act8], dim=-1)
        return self.nav_q1(za).squeeze(-1), self.nav_q2(za).squeeze(-1)

    def _apply_moe(
        self, h: torch.Tensor, task_id: int
    ) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor]:
        """Returns (z, router_probs, top_idx, top_weights, z_loss)."""
        h_sh = F.dropout(F.silu(self.shared_fc1(h)), p=self.dropout, training=self.training)
        y_shared = self.shared_fc2(h_sh)
        b = h.shape[0]
        if self.num_experts <= 0 or self.router is None:
            z = self.post_norm(h + y_shared)
            empty_p = h.new_zeros((b, 0))
            empty_i = torch.zeros((b, 0), dtype=torch.long, device=h.device)
            return z, empty_p, empty_i, empty_p, h.new_zeros(())

        oh = h.new_zeros((b, 3))
        oh[:, task_id] = 1.0
        logits = self.router(torch.cat([h, oh], dim=-1))
        probs = F.softmax(logits, dim=-1)
        z_loss = (torch.logsumexp(logits, dim=-1) ** 2).mean()

        top_vals, top_idx = torch.topk(probs, k=self.top_k, dim=-1)
        top_w = top_vals / top_vals.sum(dim=-1, keepdim=True).clamp_min(1e-8)

        # Sparse expert dispatch (only runs active tokens per expert)
        y_routed = torch.zeros_like(h)
        for e_idx, expert in enumerate(self.experts):
            # Gather all (batch_row, k_slot) positions selecting expert e_idx
            hit_mask = top_idx == e_idx
            if not bool(hit_mask.any()):
                continue
            rows, slots = torch.nonzero(hit_mask, as_tuple=True)
            eh = F.dropout(F.silu(expert[0](h[rows])), p=self.dropout, training=self.training)
            e_out = expert[2](eh)
            weights = top_w[rows, slots].unsqueeze(-1)
            y_routed.index_add_(0, rows, e_out * weights)

        z = self.post_norm(h + y_shared + y_routed)
        return z, probs, top_idx, top_w, z_loss

    def forward_nav(
        self,
        nav_seq: torch.Tensor,
        vis_token: torch.Tensor | None = None,
        vis_gate: torch.Tensor | float = 0.0,
        kin_mem16: torch.Tensor | None = None,
    ) -> dict[str, torch.Tensor]:
        t_emb = self.task_embed.weight[TASK_NAV].view(1, 1, -1)
        base = self.nav_adapter(nav_seq) + t_emb
        if vis_token is not None:
            v_add = self.vis_to_trunk(vis_token)
            if v_add.ndim == 2:
                v_add = v_add.unsqueeze(1)
            g = vis_gate if isinstance(vis_gate, torch.Tensor) else nav_seq.new_tensor(float(vis_gate))
            if g.ndim == 1:
                g = g.view(-1, 1, 1)
            elif g.ndim == 2:
                g = g.unsqueeze(-1)
            base = base + g * v_add
        if kin_mem16 is not None:
            km = kin_mem16.unsqueeze(1) if kin_mem16.ndim == 2 else kin_mem16
            base = base + km[..., 15:16] * self.kin_mem_proj(km)
        x = F.silu(self.in_norm(base))
        out, _ = self.gru(x)
        h = out[:, -1, :]
        z, probs, top_idx, top_w, z_loss = self._apply_moe(h, TASK_NAV)
        mode_logits = self.nav_mode(z)
        ctrl = self.nav_ctrl(torch.cat([z, mode_logits.softmax(dim=-1)], dim=-1))
        return {
            "z": z,
            "mode_logits": mode_logits,
            "axes": ctrl[:, :3].tanh(),
            "button_logits": ctrl[:, 3:],
            "value": self.nav_value(z).squeeze(-1),
            "trav12_logits": self.nav_trav12(z),
            "router_probs": probs,
            "top_idx": top_idx,
            "top_w": top_w,
            "z_loss": z_loss,
        }

    def forward_combat(
        self,
        combat_seq: torch.Tensor,
        lengths: torch.Tensor | None = None,
        vis_token: torch.Tensor | None = None,
        vis_gate: torch.Tensor | float = 0.0,
        kin_mem16: torch.Tensor | None = None,
    ) -> dict[str, torch.Tensor]:
        if combat_seq.ndim == 2:
            combat_seq = combat_seq.unsqueeze(1)
        t_emb = self.task_embed.weight[TASK_COMBAT].view(1, 1, -1)
        base = self.combat_adapter(combat_seq) + t_emb
        if vis_token is not None:
            v_add = self.vis_to_trunk(vis_token)
            if v_add.ndim == 2:
                v_add = v_add.unsqueeze(1)
            g = vis_gate if isinstance(vis_gate, torch.Tensor) else combat_seq.new_tensor(float(vis_gate))
            if g.ndim == 1:
                g = g.view(-1, 1, 1)
            base = base + g * v_add
        if kin_mem16 is not None:
            km = kin_mem16.unsqueeze(1) if kin_mem16.ndim == 2 else kin_mem16
            base = base + km[..., 15:16] * self.kin_mem_proj(km)
        x = F.silu(self.in_norm(base))
        out, _ = self.gru(x)
        h = out[:, -1, :] if lengths is None else out[torch.arange(len(combat_seq), device=combat_seq.device), lengths - 1]
        z, probs, top_idx, top_w, z_loss = self._apply_moe(h, TASK_COMBAT)
        return {
            "z": z,
            "action_logits": self.combat_action(z),
            "stick": self.combat_stick(z).tanh(),
            "router_probs": probs,
            "top_idx": top_idx,
            "top_w": top_w,
            "z_loss": z_loss,
        }

    def forward_spatial(
        self, ctx_chw: torch.Tensor, roi_chw: torch.Tensor, kin8: torch.Tensor
    ) -> dict[str, torch.Tensor]:
        v_emb = self.vision(ctx_chw, roi_chw)
        k_emb = self.spatial_adapter(kin8)
        t_emb = self.task_embed.weight[TASK_SPATIAL].view(1, -1)
        x = F.silu(self.in_norm(k_emb + t_emb + v_emb)).unsqueeze(1)
        out, _ = self.gru(x)
        h = out[:, -1, :]
        z, probs, top_idx, top_w, z_loss = self._apply_moe(h, TASK_SPATIAL)
        return {
            "z": z,
            "vis_token": v_emb,
            "detect": self.spatial_detect(z),
            "depth": self.spatial_depth(z),
            "height": self.spatial_height(z),
            "surface": self.spatial_surface(z),
            "stand": self.spatial_stand(z),
            "conf": self.spatial_conf(z),
            "trav12_logits": self.nav_trav12(z),
            "router_probs": probs,
            "top_idx": top_idx,
            "top_w": top_w,
            "z_loss": z_loss,
        }

    @torch.no_grad()
    def infer_probe_nav(
        self,
        nav_seq: torch.Tensor,
        vis_token: torch.Tensor | None = None,
        vis_gate: float = 0.0,
        kin_mem16: torch.Tensor | None = None,
    ) -> dict[str, Any]:
        o = self.forward_nav(nav_seq, vis_token=vis_token, vis_gate=vis_gate, kin_mem16=kin_mem16)
        return {
            "mode_probs": [round(float(x), 7) for x in o["mode_logits"][0].softmax(-1).tolist()],
            "axes": [round(float(x), 7) for x in o["axes"][0].tolist()],
            "button_probs": [round(float(x), 7) for x in o["button_logits"][0].sigmoid().tolist()],
            "value": round(float(o["value"][0].item()), 7),
            "trav12_probs": [round(float(x), 7) for x in o["trav12_logits"][0].sigmoid().tolist()],
            "top_experts": [int(x) for x in o["top_idx"][0].tolist()],
            "gate_weights": [round(float(x), 7) for x in o["top_w"][0].tolist()],
        }

    @torch.no_grad()
    def infer_probe_combat(self, combat_seq_std: torch.Tensor) -> dict[str, Any]:
        o = self.forward_combat(combat_seq_std)
        return {
            "action_probs": [round(float(x), 7) for x in o["action_logits"][0].softmax(-1).tolist()],
            "stick": [round(float(x), 7) for x in o["stick"][0].tolist()],
            "top_experts": [int(x) for x in o["top_idx"][0].tolist()],
            "gate_weights": [round(float(x), 7) for x in o["top_w"][0].tolist()],
        }

    @torch.no_grad()
    def infer_probe_spatial(
        self, ctx_chw: torch.Tensor, roi_chw: torch.Tensor, kin8: torch.Tensor, temperature: float = 1.0
    ) -> dict[str, Any]:
        o = self.forward_spatial(ctx_chw, roi_chw, kin8)
        temp = max(0.25, min(4.0, float(temperature)))
        det = o["detect"][0]
        dep = o["depth"][0]
        hgt = F.softmax(o["height"][0] / temp, dim=-1)
        srf = F.softmax(o["surface"][0] / temp, dim=-1)
        std = o["stand"][0]
        unc = F.softplus(o["conf"][0, 0])
        conf = torch.clamp(1.0 / (1.0 + unc), 0.05, 0.99)
        return {
            "present_prob": round(float(torch.sigmoid(det[0] / temp).item()), 7),
            "anchor_uv": [round(float(torch.sigmoid(det[1]).item()), 7), round(float(torch.sigmoid(det[2]).item()), 7)],
            "rel_depth": round(float(torch.sigmoid(dep[0]).item()), 7),
            "approach_trend": round(float(torch.tanh(dep[1]).item()), 7),
            "height_probs": [round(float(x), 7) for x in hgt.tolist()],
            "surface_probs": [round(float(x), 7) for x in srf.tolist()],
            "stand_xy_corridor": [
                round(float(torch.tanh(std[0]).item() * 12.0), 7),
                round(float(torch.tanh(std[1]).item() * 12.0), 7),
                round(float(torch.sigmoid(std[2]).item() * 12.0), 7),
                round(float(0.8 + torch.sigmoid(std[3]).item() * 2.4), 7),
            ],
            "confidence": round(float(conf.item()), 7),
            "top_experts": [int(x) for x in o["top_idx"][0].tolist()],
            "gate_weights": [round(float(x), 7) for x in o["top_w"][0].tolist()],
        }


def compute_switch_load_balance_loss(
    probs_list: list[torch.Tensor], top_idx_list: list[torch.Tensor], num_experts: int
) -> torch.Tensor:
    if num_experts <= 0 or not probs_list:
        return torch.tensor(0.0)
    all_probs = torch.cat(probs_list, dim=0)
    all_idx = torch.cat(top_idx_list, dim=0)
    # Fraction of tokens routed to each expert (across Top-K slots)
    one_hot = F.one_hot(all_idx, num_classes=num_experts).float().mean(dim=1)
    f_e = one_hot.mean(dim=0)
    p_e = all_probs.mean(dim=0)
    return float(num_experts) * torch.sum(f_e * p_e)


def nav_loss(
    model: JevUnifiedMoENet,
    target_model: JevUnifiedMoENet | None,
    out: dict[str, torch.Tensor],
    nx_full: torch.Tensor,
    mode_y: torch.Tensor,
    act_y: torch.Tensor,
    info: torch.Tensor,
    rl_algo: str = "bc",
    gamma: float = 0.99,
) -> tuple[torch.Tensor, torch.Tensor]:
    """Navigation policy + Offline RL (BC / AWR / IQL) + self-supervised 12D traversability loss."""
    r, terminal, returns, rt_known = info.unbind(-1)
    returns_c = returns.clamp(-20.0, 20.0)
    z = out["z"]
    v = out["value"]

    # Self-supervised 12D traversability pseudo-targets derived directly from (a_t -> s_{t+1})!
    s_next = nx_full[:, -1, :64]
    ly_exec = act_y[:, 1]
    rx_exec = act_y[:, 0]
    flow2 = s_next[:, 13]
    stuck2 = s_next[:, 15]
    climb2 = s_next[:, 23] >= 0.5
    swim2 = s_next[:, 24] >= 0.5
    pushed_fwd = (ly_exec <= -0.45) & (rx_exec.abs() <= 0.45)
    walkable_ok = pushed_fwd & (flow2 >= 0.12) & (~climb2) & (~swim2) & (stuck2 < 0.35)
    wall_hit = pushed_fwd & (((flow2 < 0.05) & (stuck2 >= 0.45)) | climb2)
    water_hit = pushed_fwd & swim2

    trav_y = torch.zeros_like(out["trav12_logits"])
    trav_m = torch.zeros_like(out["trav12_logits"])
    trav_y[walkable_ok, 2] = 1.0
    trav_y[walkable_ok, 7] = 1.0
    trav_m[walkable_ok, 2] = 1.0
    trav_m[walkable_ok, 7] = 1.0
    trav_m[walkable_ok, 8] = 1.0
    trav_y[wall_hit, 8] = 1.0
    trav_m[wall_hit, 2] = 1.0
    trav_m[wall_hit, 7] = 1.0
    trav_m[wall_hit, 8] = 1.0
    trav_y[water_hit, 9] = 1.0
    trav_m[water_hit, 9] = 1.0
    if bool((trav_m > 0.5).any()):
        l_trav = (F.binary_cross_entropy_with_logits(out["trav12_logits"], trav_y, reduction="none") * trav_m).sum() / trav_m.sum().clamp_min(1.0)
    else:
        l_trav = v.new_zeros(())

    # Offline RL Advantage Weighting (BC / AWR / IQL)
    if rl_algo == "iql" and target_model is not None:
        q1, q2 = model.nav_q_values(z, act_y)
        with torch.no_grad():
            o_old = target_model.forward_nav(nx_full[:, :-1])
            oq1, oq2 = target_model.nav_q_values(o_old["z"], act_y)
            old_q = torch.minimum(oq1, oq2)
            o_nxt = target_model.forward_nav(nx_full[:, 1:])
            td_target = (r + gamma * (1.0 - terminal) * o_nxt["value"]).clamp(-20.0, 20.0)
        diff = old_q - v
        expectile = torch.where(diff > 0, 0.7, 0.3)
        l_val = (expectile * diff.square()).mean() + 0.5 * (
            F.smooth_l1_loss(q1, td_target) + F.smooth_l1_loss(q2, td_target)
        )
        adv = diff.detach()
        weights = torch.exp((1.5 * adv).clamp(-2.5, 2.5))
        weights = weights / weights.mean().clamp_min(1e-6)
    elif rl_algo == "awr":
        l_val = F.smooth_l1_loss(v, returns_c)
        adv = (returns_c - v.detach())
        weights = torch.exp((0.75 * adv).clamp(-2.5, 2.5))
        weights = weights / weights.mean().clamp_min(1e-6)
    else:
        l_val = F.smooth_l1_loss(v, returns_c)
        weights = torch.ones_like(v)

    l_axes_raw = F.smooth_l1_loss(out["axes"], act_y[:, :3], reduction="none").mean(dim=-1)
    l_axes = (l_axes_raw * weights).mean()
    btn_mask = torch.ones_like(out["button_logits"])
    btn_mask[:, 4] = rt_known
    l_btn_raw = (F.binary_cross_entropy_with_logits(out["button_logits"], act_y[:, 3:], reduction="none") * btn_mask).sum(dim=-1) / btn_mask.sum(dim=-1).clamp_min(1.0)
    l_btn = (l_btn_raw * weights).mean()
    valid_m = mode_y >= 0
    if bool(valid_m.any()):
        l_mode_raw = F.cross_entropy(out["mode_logits"][valid_m], mode_y[valid_m], reduction="none")
        l_mode = (l_mode_raw * weights[valid_m]).mean()
    else:
        l_mode = l_axes.new_zeros(())
    return 1.5 * l_axes + 1.0 * l_btn + 0.5 * l_mode + 0.25 * l_val + 0.25 * l_trav, l_trav


def combat_loss(
    out: dict[str, torch.Tensor], act_y: torch.Tensor, stick_y: torch.Tensor, class_weights: torch.Tensor
) -> torch.Tensor:
    l_act = F.cross_entropy(out["action_logits"], act_y, weight=class_weights, label_smoothing=0.05)
    l_stick = F.smooth_l1_loss(out["stick"], stick_y)
    return l_act + 1.2 * l_stick


def _augment_spatial_rgb(ctx: torch.Tensor, roi: torch.Tensor) -> tuple[torch.Tensor, torch.Tensor]:
    """Geometry-preserving photometric jitter for small-sample 3D spatial robustness."""
    b = ctx.shape[0]
    gain = torch.empty((b, 1, 1, 1), device=ctx.device).uniform_(0.88, 1.12)
    bias = torch.empty((b, 1, 1, 1), device=ctx.device).uniform_(-0.08, 0.08)
    ctx_aug = (ctx * gain + bias + torch.randn_like(ctx) * 0.025).clamp(-1.0, 1.0)
    roi_aug = (roi * gain + bias + torch.randn_like(roi) * 0.025).clamp(-1.0, 1.0)
    return ctx_aug, roi_aug


def spatial_loss(out: dict[str, torch.Tensor], batch: dict[str, torch.Tensor]) -> torch.Tensor:
    m = batch["masks"]
    det = out["detect"]
    dep = out["depth"]
    std = out["stand"]

    l_pres = F.binary_cross_entropy_with_logits(det[:, 0], batch["y_present"], reduction="none")
    l_detect = (l_pres * m[:, 0]).sum() / m[:, 0].sum().clamp_min(1.0)

    pred_uv = torch.sigmoid(det[:, 1:3])
    l_uv_raw = F.smooth_l1_loss(pred_uv, batch["y_uv"], reduction="none").mean(dim=1)
    l_anchor = (l_uv_raw * m[:, 1]).sum() / m[:, 1].sum().clamp_min(1.0)

    pred_d = torch.sigmoid(dep[:, 0])
    pred_tr = torch.tanh(dep[:, 1])
    l_dep = (
        (F.smooth_l1_loss(pred_d, batch["y_depth"][:, 0], reduction="none")
         + 0.4 * F.smooth_l1_loss(pred_tr, batch["y_depth"][:, 1], reduction="none"))
        * m[:, 2]
    ).sum() / m[:, 2].sum().clamp_min(1.0)

    valid_d = torch.nonzero(m[:, 2] > 0.5, as_tuple=False).squeeze(-1)
    if valid_d.numel() >= 2:
        pd = pred_d[valid_d]
        td = batch["y_depth"][valid_d, 0]
        diff_t = td[:, None] - td[None, :]
        pm = (diff_t.abs() > 0.06).float()
        l_rank = (F.relu(0.04 - torch.sign(diff_t) * (pd[:, None] - pd[None, :])) * pm).sum() / pm.sum().clamp_min(1.0)
    else:
        l_rank = det.new_zeros(())

    l_h_raw = F.cross_entropy(out["height"], batch["y_height"], reduction="none", label_smoothing=0.05)
    l_height = (l_h_raw * m[:, 3]).sum() / m[:, 3].sum().clamp_min(1.0)
    l_s_raw = F.cross_entropy(out["surface"], batch["y_surface"], reduction="none", label_smoothing=0.05)
    l_surface = (l_s_raw * m[:, 4]).sum() / m[:, 4].sum().clamp_min(1.0)

    pred_st = torch.stack([
        torch.tanh(std[:, 0]) * 12.0,
        torch.tanh(std[:, 1]) * 12.0,
        torch.sigmoid(std[:, 2]) * 12.0,
        0.8 + torch.sigmoid(std[:, 3]) * 2.4,
    ], dim=1)
    l_st_xy = F.smooth_l1_loss(pred_st[:, :2], batch["y_stand"][:, :2], reduction="none").mean(dim=1)
    l_stand = (l_st_xy * m[:, 5]).sum() / m[:, 5].sum().clamp_min(1.0) if bool((m[:, 5] > 0.5).any()) else det.new_zeros(())

    err_proxy = (l_pres.detach() + 0.4 * l_h_raw.detach() + l_uv_raw.detach() * m[:, 1]).clamp(0.0, 4.0)
    unc = F.softplus(out["conf"][:, 0])
    l_conf = (err_proxy / (unc + 0.15) + 0.25 * torch.log1p(unc)).mean()

    return 1.0 * l_detect + 1.4 * l_anchor + 1.0 * (l_dep + 0.8 * l_rank) + 1.1 * l_height + 1.1 * l_surface + 1.2 * l_stand + 0.35 * l_conf


def _expert_histogram(top_idx_chunks: list[torch.Tensor], num_experts: int) -> list[float]:
    if num_experts <= 0 or not top_idx_chunks:
        return []
    cat = torch.cat(top_idx_chunks, dim=0).reshape(-1)
    counts = torch.bincount(cat, minlength=num_experts).float()
    total = float(counts.sum().item())
    return [round(float(c / max(total, 1.0)), 4) for c in counts.tolist()]


@torch.no_grad()
def evaluate_all_domains(
    model: JevUnifiedMoENet,
    nav_loader: DataLoader,
    combat_data: tuple[torch.Tensor, torch.Tensor, torch.Tensor, torch.Tensor],
    spatial_data: dict[str, torch.Tensor],
    device: torch.device,
) -> dict[str, Any]:
    model.eval()
    # 1. Navigation evaluation
    nav_rx_err, nav_ly_err, nav_lx_err, nav_btn_acc, nav_mode_acc = [], [], [], [], []
    nav_exp_chunks: list[torch.Tensor] = []
    for x, mode_y, act_y, info in nav_loader:
        x = x[:, :-1].to(device)
        mode_y = mode_y.to(device)
        act_y = act_y.to(device)
        out = model.forward_nav(x)
        if out["top_idx"].numel() > 0:
            nav_exp_chunks.append(out["top_idx"].cpu())
        err = (out["axes"] - act_y[:, :3]).abs()
        nav_rx_err.append(err[:, 0].cpu().numpy())
        nav_ly_err.append(err[:, 1].cpu().numpy())
        nav_lx_err.append(err[:, 2].cpu().numpy())
        pred_b = (out["button_logits"].sigmoid() >= 0.5).float()
        nav_btn_acc.append((pred_b[:, :4] == act_y[:, 3:7]).float().cpu().numpy())
        vm = mode_y >= 0
        if bool(vm.any()):
            nav_mode_acc.append((out["mode_logits"][vm].argmax(-1) == mode_y[vm]).float().cpu().numpy())

    rx_mae = float(np.concatenate(nav_rx_err).mean()) if nav_rx_err else 0.0
    ly_mae = float(np.concatenate(nav_ly_err).mean()) if nav_ly_err else 0.0
    lx_mae = float(np.concatenate(nav_lx_err).mean()) if nav_lx_err else 0.0
    btn_acc = float(np.concatenate(nav_btn_acc).mean()) if nav_btn_acc else 0.0
    nav_modes_labeled = int(sum(len(a) for a in nav_mode_acc))
    mode_acc = float(np.concatenate(nav_mode_acc).mean()) if nav_mode_acc else None
    nav_score = round(0.45 * rx_mae + 0.35 * ly_mae + 0.20 * lx_mae, 4)

    # 2. Combat evaluation
    cx, clen, cact, cstk = (t.to(device) for t in combat_data)
    cout = model.forward_combat(cx, clen)
    cbt_exp = [cout["top_idx"].cpu()] if cout["top_idx"].numel() > 0 else []
    cbt_acc = float((cout["action_logits"].argmax(-1) == cact).float().mean().item())
    cbt_stick_mae = float((cout["stick"] - cstk).abs().mean().item())
    cbt_loss = float(F.cross_entropy(cout["action_logits"], cact).item())

    # 3. Spatial evaluation
    sb = {k: v.to(device) for k, v in spatial_data.items()}
    sout = model.forward_spatial(sb["ctx"], sb["roi"], sb["kin"])
    sp_exp = [sout["top_idx"].cpu()] if sout["top_idx"].numel() > 0 else []
    m_det = sb["masks"][:, 0] > 0.5
    sp_pres_acc = float(((sout["detect"][m_det, 0].sigmoid() >= 0.5).float() == sb["y_present"][m_det]).float().mean().item()) if bool(m_det.any()) else 0.0
    m_uv = sb["masks"][:, 1] > 0.5
    sp_uv_mae = float((sout["detect"][m_uv, 1:3].sigmoid() - sb["y_uv"][m_uv]).abs().mean().item()) if bool(m_uv.any()) else None
    valid_d = torch.nonzero(sb["masks"][:, 2] > 0.5, as_tuple=False).squeeze(-1)
    sp_rank_acc = None
    if valid_d.numel() >= 2:
        pd = sout["depth"][valid_d, 0].sigmoid()
        td = sb["y_depth"][valid_d, 0]
        diff_t = td[:, None] - td[None, :]
        vp = diff_t.abs() > 0.06
        if bool(vp.any()):
            sp_rank_acc = float((torch.sign(pd[:, None] - pd[None, :]) == torch.sign(diff_t))[vp].float().mean().item())
    h_known = (sb["masks"][:, 3] > 0.5) & (sb["y_height"] != 3)
    sp_h_acc = float((sout["height"][h_known].argmax(-1) == sb["y_height"][h_known]).float().mean().item()) if bool(h_known.any()) else None
    s_known = (sb["masks"][:, 4] > 0.5) & (sb["y_surface"] != 6)
    sp_s_acc = float((sout["surface"][s_known].argmax(-1) == sb["y_surface"][s_known]).float().mean().item()) if bool(s_known.any()) else None

    sp_err = (
        0.25 * (1.0 - sp_pres_acc)
        + 0.45 * (sp_uv_mae if sp_uv_mae is not None else 0.15)
        + 0.30 * (1.0 - (sp_rank_acc if sp_rank_acc is not None else 0.5))
        + 0.25 * (1.0 - (sp_h_acc if sp_h_acc is not None else 0.5))
        + 0.25 * (1.0 - (sp_s_acc if sp_s_acc is not None else 0.5))
    )
    composite_score = round(
        nav_score
        + 0.45 * (1.0 - cbt_acc + cbt_stick_mae)
        + 0.40 * sp_err,
        5,
    )

    return {
        "composite_error": composite_score,
        "nav": {
            "n": int(sum(len(a) for a in nav_rx_err)),
            "modes_labeled": nav_modes_labeled,
            "rx_mae": round(rx_mae, 4),
            "ly_mae": round(ly_mae, 4),
            "lx_mae": round(lx_mae, 4),
            "score": nav_score,
            "button_acc": round(btn_acc, 4),
            "mode_acc": round(mode_acc, 4) if mode_acc is not None else None,
            "expert_usage": _expert_histogram(nav_exp_chunks, model.num_experts),
        },
        "combat": {
            "n": int(cx.shape[0]),
            "action_acc": round(cbt_acc, 4),
            "stick_mae": round(cbt_stick_mae, 4),
            "ce_loss": round(cbt_loss, 4),
            "expert_usage": _expert_histogram(cbt_exp, model.num_experts),
        },
        "spatial": {
            "n": int(sb["ctx"].shape[0]),
            "present_acc": round(sp_pres_acc, 4),
            "anchor_uv_mae": round(sp_uv_mae, 4) if sp_uv_mae is not None else None,
            "depth_rank_acc": round(sp_rank_acc, 4) if sp_rank_acc is not None else None,
            "height_acc": round(sp_h_acc, 4) if sp_h_acc is not None else None,
            "surface_acc": round(sp_s_acc, 4) if sp_s_acc is not None else None,
            "expert_usage": _expert_histogram(sp_exp, model.num_experts),
        },
    }


def train_unified_moe(
    nav_jsonl: Path,
    combat_jsonl: Path,
    spatial_jsonl: Path,
    out_dir: Path,
    arch: str = "moe",
    num_experts: int = 6,
    top_k: int = 2,
    epochs: int = 35,
    batch_size: int = 48,
    seq_len: int = 8,
    lr: float = 1e-3,
    weight_decay: float = 5e-4,
    dropout: float = 0.10,
    combat_every: int = 1,
    spatial_every: int = 5,
    rl_algo: str = "iql",
    resume_ckpt: Path | None = None,
    freeze_experts: list[int] | None = None,
    balance_weight: float = 0.02,
    seed: int = 42,
) -> dict[str, Any]:
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    if torch.cuda.is_available():
        torch.cuda.manual_seed_all(seed)

    # 1. Load & leak-free split Navigation (64D + 8D)
    out_dir.mkdir(parents=True, exist_ok=True)
    cleaned_nav = out_dir / "cleaned_nav_replay.jsonl"
    nav_rep = validate_and_slice(nav_jsonl, cleaned_nav)
    if not nav_rep["is_clean"]:
        raise ValueError(f"Nav dataset invalid: {nav_rep}")
    nav_ep_map: dict[str, list[dict[str, Any]]] = {}
    with cleaned_nav.open(encoding="utf-8") as src:
        for line in src:
            if not line.strip():
                continue
            row = json.loads(line)
            nav_ep_map.setdefault(str(row["episode_id"]), []).append(row)
    nav_groups: dict[str, list[list[dict[str, Any]]]] = {}
    for ep in nav_ep_map.values():
        sess = str(ep[0].get("session", ""))
        if not sess:
            raise ValueError("Missing session id in navigation replay episode")
        nav_groups.setdefault(sess, []).append(ep)
    nav_split_ids = split_nav_groups(nav_groups, seed=42)
    nav_train_ds = EpisodeWindowDataset([e for g in nav_split_ids["train"] for e in nav_groups[g]], seq_len, 0.99)
    nav_val_ds = EpisodeWindowDataset([e for g in nav_split_ids["val"] for e in nav_groups[g]], seq_len, 0.99)
    nav_test_ds = EpisodeWindowDataset([e for g in nav_split_ids["test"] for e in nav_groups[g]], seq_len, 0.99)

    nav_train_loader = DataLoader(nav_train_ds, batch_size=batch_size, shuffle=True, drop_last=False)
    nav_val_loader = DataLoader(nav_val_ds, batch_size=128, shuffle=False)
    nav_test_loader = DataLoader(nav_test_ds, batch_size=128, shuffle=False)

    # 2. Load & leak-free split Combat (`combat_v2`, 64D)
    combat_rows = load_combat_jsonl([combat_jsonl])
    cbt_train_val, cbt_test_rows = split_combat_sessions(combat_rows, val_ratio=0.15, seed=42)
    cbt_train_rows, cbt_val_rows = split_combat_sessions(cbt_train_val, val_ratio=0.18, seed=42)

    tr_lens, va_lens, te_lens = [], [], []
    cx_tr, cy_tr, cs_tr = build_combat_sequences(cbt_train_rows, seq_len, tr_lens)
    cx_va, cy_va, cs_va = build_combat_sequences(cbt_val_rows, seq_len, va_lens)
    cx_te, cy_te, cs_te = build_combat_sequences(cbt_test_rows, seq_len, te_lens)

    # Standardize combat features strictly on training split!
    flat_tr = cx_tr.reshape(-1, cx_tr.shape[-1])
    combat_mean = flat_tr.mean(axis=0).astype(np.float32)
    combat_std = np.where(flat_tr.std(axis=0) > 1e-4, flat_tr.std(axis=0), 1.0).astype(np.float32)

    cx_tr_std = (cx_tr - combat_mean) / combat_std
    cx_va_std = (cx_va - combat_mean) / combat_std
    cx_te_std = (cx_te - combat_mean) / combat_std

    # Sqrt-capped inverse-frequency class weights [0.5, 2.5]
    cnt = Counter(cy_tr.tolist())
    max_c = max(cnt.values()) if cnt else 1
    cls_w = np.ones(11, dtype=np.float32)
    for k in range(11):
        if cnt[k] > 0:
            cls_w[k] = float(np.clip(np.sqrt(max_c / cnt[k]), 0.5, 2.5))

    cbt_train_ds = TensorDataset(
        torch.from_numpy(cx_tr_std),
        torch.tensor(tr_lens, dtype=torch.long),
        torch.from_numpy(cy_tr),
        torch.from_numpy(cs_tr),
    )
    cbt_train_loader = DataLoader(cbt_train_ds, batch_size=32, shuffle=True)
    cbt_val_tuple = (torch.from_numpy(cx_va_std), torch.tensor(va_lens, dtype=torch.long), torch.from_numpy(cy_va), torch.from_numpy(cs_va))
    cbt_test_tuple = (torch.from_numpy(cx_te_std), torch.tensor(te_lens, dtype=torch.long), torch.from_numpy(cy_te), torch.from_numpy(cs_te))

    # 3. Load & leak-free split 3D Spatial Gather
    sp_rep = validate_spatial_jsonl(spatial_jsonl)
    if not sp_rep["is_clean"]:
        raise ValueError(f"Spatial dataset invalid: {sp_rep['errors_preview']}")
    sp_splits = training_splits(sp_rep["rows"], min_stand=0)
    sp_stand_counts = stand_counts(sp_splits)
    sp_train_t = tensorize_spatial_records(sp_splits["train"])
    sp_val_t = tensorize_spatial_records(sp_splits["val"])
    sp_test_t = tensorize_spatial_records(sp_splits["test"])

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model = JevUnifiedMoENet(
        arch=arch,
        d_model=128,
        num_experts=num_experts,
        top_k=top_k,
        shared_hidden=192,
        expert_hidden=128,
        dropout=dropout,
    ).to(device)
    if resume_ckpt is not None and resume_ckpt.is_file():
        prev_ckpt = torch.load(resume_ckpt, map_location=device, weights_only=False)
        prev_sd = prev_ckpt["model"] if isinstance(prev_ckpt, dict) and "model" in prev_ckpt else prev_ckpt
        model.load_state_dict(prev_sd, strict=False)
    frozen_ids: list[int] = []
    if freeze_experts and model.num_experts > 0:
        for e_id in freeze_experts:
            if 0 <= e_id < model.num_experts:
                for p in model.experts[e_id].parameters():
                    p.requires_grad_(False)
                frozen_ids.append(int(e_id))

    target_model = copy.deepcopy(model).eval().requires_grad_(False) if rl_algo == "iql" else None
    critic_params = sum(p.numel() for p in model.nav_q1.parameters()) + sum(p.numel() for p in model.nav_q2.parameters())
    total_params = sum(p.numel() for p in model.parameters()) - critic_params
    active_non_vision_params = (
        total_params
        - sum(p.numel() for p in model.vision.parameters())
        - (max(0, model.num_experts - model.top_k) * sum(p.numel() for p in model.experts[0].parameters()) if model.num_experts > 0 else 0)
    )

    optimizer = torch.optim.AdamW(
        [p for p in model.parameters() if p.requires_grad], lr=lr, weight_decay=weight_decay
    )
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, T_max=max(1, epochs))
    cls_w_t = torch.from_numpy(cls_w).to(device)

    out_dir.mkdir(parents=True, exist_ok=True)
    best_val_err = float("inf")
    best_epoch = 1
    history: list[dict[str, Any]] = []

    n_sp_train = sp_train_t["ctx"].shape[0]
    cbt_iter = iter(cbt_train_loader)
    cbt_stride = max(1, int(combat_every))
    sp_stride = max(1, int(spatial_every))

    for epoch in range(1, epochs + 1):
        model.train()
        ep_nav_l, ep_cbt_l, ep_sp_l, ep_bal_l, ep_trav_l = [], [], [], [], []
        for step_idx, nav_batch in enumerate(nav_train_loader):
            nx, nmode, nact, ninfo = (t.to(device) for t in nav_batch)

            optimizer.zero_grad()
            o_nav = model.forward_nav(nx[:, :-1])
            l_nav, l_trav = nav_loss(model, target_model, o_nav, nx, nmode, nact, ninfo, rl_algo=rl_algo)
            total_loss = 1.0 * l_nav

            r_probs = [o_nav["router_probs"]]
            r_idxs = [o_nav["top_idx"]]
            z_terms = [o_nav["z_loss"]]

            if step_idx % cbt_stride == 0:
                try:
                    cbt_batch = next(cbt_iter)
                except StopIteration:
                    cbt_iter = iter(cbt_train_loader)
                    cbt_batch = next(cbt_iter)
                cx, clen, cact, cstk = (t.to(device) for t in cbt_batch)
                o_cbt = model.forward_combat(cx, clen)
                l_cbt = combat_loss(o_cbt, cact, cstk, cls_w_t)
                total_loss = total_loss + 0.90 * l_cbt
                r_probs.append(o_cbt["router_probs"])
                r_idxs.append(o_cbt["top_idx"])
                z_terms.append(o_cbt["z_loss"])
                ep_cbt_l.append(float(l_cbt.item()))

            if step_idx % sp_stride == 0:
                sp_idx = torch.randint(0, n_sp_train, (min(16, n_sp_train),))
                sp_batch = {k: v[sp_idx].to(device) for k, v in sp_train_t.items()}
                ctx_aug, roi_aug = _augment_spatial_rgb(sp_batch["ctx"], sp_batch["roi"])
                o_sp = model.forward_spatial(ctx_aug, roi_aug, sp_batch["kin"])
                l_sp = spatial_loss(o_sp, sp_batch)
                total_loss = total_loss + 0.85 * l_sp
                r_probs.append(o_sp["router_probs"])
                r_idxs.append(o_sp["top_idx"])
                z_terms.append(o_sp["z_loss"])
                ep_sp_l.append(float(l_sp.item()))

            if model.num_experts > 0:
                l_bal = compute_switch_load_balance_loss(r_probs, r_idxs, model.num_experts)
                l_z = sum(z_terms) / float(len(z_terms))
            else:
                l_bal = l_nav.new_zeros(())
                l_z = l_nav.new_zeros(())

            total_loss = total_loss + balance_weight * l_bal + 0.001 * l_z
            total_loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
            optimizer.step()
            if target_model is not None:
                with torch.no_grad():
                    for tp, mp in zip(target_model.parameters(), model.parameters()):
                        tp.lerp_(mp, 0.01)

            ep_nav_l.append(float(l_nav.item()))
            ep_bal_l.append(float(l_bal.item()))
            ep_trav_l.append(float(l_trav.item()))

        scheduler.step()
        val_m = evaluate_all_domains(model, nav_val_loader, cbt_val_tuple, sp_val_t, device)
        val_err = float(val_m["composite_error"])
        history.append({
            "epoch": epoch,
            "train_nav": round(sum(ep_nav_l) / max(1, len(ep_nav_l)), 4),
            "train_combat": round(sum(ep_cbt_l) / max(1, len(ep_cbt_l)), 4),
            "train_spatial": round(sum(ep_sp_l) / max(1, len(ep_sp_l)), 4),
            "train_balance": round(sum(ep_bal_l) / max(1, len(ep_bal_l)), 4),
            "val_composite_error": val_err,
            "val_nav_score": val_m["nav"]["score"],
            "val_combat_acc": val_m["combat"]["action_acc"],
            "val_spatial_rank": val_m["spatial"]["depth_rank_acc"],
        })

        ckpt = {
            "epoch": epoch,
            "arch": arch,
            "num_experts": num_experts,
            "top_k": top_k,
            "seed": seed,
            "model": model.state_dict(),
            "combat_mean": combat_mean,
            "combat_std": combat_std,
            "best_val_err": min(best_val_err, val_err),
            "best_epoch": epoch if val_err <= best_val_err else best_epoch,
        }
        torch.save(ckpt, out_dir / "latest.pt")
        if val_err <= best_val_err:
            best_val_err = val_err
            best_epoch = epoch
            torch.save(ckpt, out_dir / "best.pt")
        if epoch == 1 or epoch % 5 == 0 or epoch == epochs:
            print(
                f"[epoch {epoch:02d}/{epochs}] arch={arch} nav={val_m['nav']['score']:.4f} "
                f"cbt_acc={val_m['combat']['action_acc']:.3f} sp_pres={val_m['spatial']['present_acc']:.3f} "
                f"comp={val_err:.4f} best={best_val_err:.4f}@{best_epoch}",
                flush=True,
            )

    best_ckpt = torch.load(out_dir / "best.pt", map_location=device, weights_only=False)
    model.load_state_dict(best_ckpt["model"])
    model.eval()

    # Spatial temperature calibration on val split
    best_temp = 1.0
    if sp_val_t["ctx"].shape[0] >= 4:
        with torch.no_grad():
            vo = model.forward_spatial(sp_val_t["ctx"].to(device), sp_val_t["roi"].to(device), sp_val_t["kin"].to(device))
            best_nll = float("inf")
            for cand_t in (0.75, 0.90, 1.0, 1.15, 1.35, 1.60):
                nll = float(F.cross_entropy(vo["height"] / cand_t, sp_val_t["y_height"].to(device)).item())
                if nll < best_nll:
                    best_nll = nll
                    best_temp = cand_t

    final_val = evaluate_all_domains(model, nav_val_loader, cbt_val_tuple, sp_val_t, device)
    final_test = evaluate_all_domains(model, nav_test_loader, cbt_test_tuple, sp_test_t, device)

    # Extract fixed 3-domain + V2 multimodal probes from held-out test splits
    nav_probe_seq = nav_test_ds[0][0][:-1].numpy()
    cbt_len0 = int(te_lens[0])
    cbt_probe_raw = cx_te[0, :cbt_len0]
    cbt_probe_std = cx_te_std[0, :cbt_len0]
    kin_mem_probe = np.array([
        0.35, -0.15, 0.05, 0.82, 0.12,
        0.92, 0.39, 0.80,
        0.10, 0.25, 0.05, 0.30,
        0.42, 0.0, 0.88, 1.0,
    ], dtype=np.float32)
    probes = {
        "nav": {"seq": nav_probe_seq},
        "nav_multimodal": {
            "seq": nav_probe_seq,
            "ctx_chw": sp_test_t["ctx"][0].numpy(),
            "roi_chw": sp_test_t["roi"][0].numpy(),
            "vis_gate": 0.85,
            "kin_mem16": kin_mem_probe,
        },
        "combat": {"seq_raw": cbt_probe_raw, "seq_std": cbt_probe_std},
        "spatial": {
            "ctx_chw": sp_test_t["ctx"][0].numpy(),
            "roi_chw": sp_test_t["roi"][0].numpy(),
            "kin8": sp_test_t["kin"][0].numpy(),
        },
    }
    export_stats = export_moe_all_precisions(model, out_dir, combat_mean, combat_std, best_temp, probes)

    metrics = {
        "schema": "jev_unified_moe_train_v2",
        "arch": arch,
        "rl_algo": rl_algo,
        "frozen_experts": frozen_ids,
        "resumed_from": str(resume_ckpt) if resume_ckpt else None,
        "num_experts": model.num_experts,
        "top_k": model.top_k,
        "seed": seed,
        "epochs": epochs,
        "best_epoch": best_epoch,
        "training_recipe": {
            "lr": lr,
            "weight_decay": weight_decay,
            "dropout": dropout,
            "combat_every": cbt_stride,
            "spatial_every": sp_stride,
            "rl_algo": rl_algo,
            "balance_weight": balance_weight,
        },
        "spatial_temperature": best_temp,
        "total_parameters": total_params,
        "active_non_vision_parameters": active_non_vision_params,
        "device": str(device),
        "datasets": {
            "nav_transitions": len(nav_train_ds) + len(nav_val_ds) + len(nav_test_ds),
            "nav_splits": {"train": len(nav_train_ds), "val": len(nav_val_ds), "test": len(nav_test_ds)},
            "combat_transitions": len(combat_rows),
            "combat_splits": {"train": int(cx_tr.shape[0]), "val": int(cx_va.shape[0]), "test": int(cx_te.shape[0])},
            "spatial_rows": sp_rep["valid_rows"],
            "spatial_splits": {k: len(v) for k, v in sp_splits.items() if k in ("train", "val", "test")},
            "spatial_stand_counts": sp_stand_counts,
            "spatial_stand_head_supervised": all(c["nonzero"] > 0 for c in sp_stand_counts.values()),
        },
        "val": final_val,
        "test": final_test,
        "exports": export_stats,
        "history_tail": history[-5:],
    }
    (out_dir / "metrics.json").write_text(json.dumps(metrics, indent=2, ensure_ascii=False), encoding="utf-8")
    return metrics


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Train JEV-MoE V1 Unified Multi-Task Model")
    parser.add_argument("--nav-data", type=Path, required=True)
    parser.add_argument("--combat-data", type=Path, required=True)
    parser.add_argument("--spatial-data", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--arch", choices=("moe", "dense"), default="moe")
    parser.add_argument("--num-experts", type=int, default=6)
    parser.add_argument("--top-k", type=int, default=2)
    parser.add_argument("--epochs", type=int, default=35)
    parser.add_argument("--batch-size", type=int, default=48)
    parser.add_argument("--seq-len", type=int, default=8)
    parser.add_argument("--lr", type=float, default=1e-3)
    parser.add_argument("--weight-decay", type=float, default=5e-4)
    parser.add_argument("--dropout", type=float, default=0.10)
    parser.add_argument("--combat-every", type=int, default=1)
    parser.add_argument("--spatial-every", type=int, default=5)
    parser.add_argument("--rl-algo", choices=("bc", "awr", "iql"), default="iql")
    parser.add_argument("--resume-ckpt", type=Path, default=None)
    parser.add_argument("--freeze-experts", type=str, default="")
    parser.add_argument("--balance-weight", type=float, default=0.02)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args(argv)
    frozen = [int(tok.strip()) for tok in args.freeze_experts.split(",") if tok.strip().isdigit()]

    metrics = train_unified_moe(
        nav_jsonl=args.nav_data,
        combat_jsonl=args.combat_data,
        spatial_jsonl=args.spatial_data,
        out_dir=args.out_dir,
        arch=args.arch,
        num_experts=args.num_experts,
        top_k=args.top_k,
        epochs=args.epochs,
        batch_size=args.batch_size,
        seq_len=args.seq_len,
        lr=args.lr,
        weight_decay=args.weight_decay,
        dropout=args.dropout,
        combat_every=args.combat_every,
        spatial_every=args.spatial_every,
        rl_algo=args.rl_algo,
        resume_ckpt=args.resume_ckpt,
        freeze_experts=frozen,
        balance_weight=args.balance_weight,
        seed=args.seed,
    )
    print(json.dumps({k: v for k, v in metrics.items() if k != "history_tail"}, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
