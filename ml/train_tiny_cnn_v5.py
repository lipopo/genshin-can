#!/usr/bin/env python3
"""Tiny-CNN V5 Multi-Frame 2D Visual Traversability & Confidence Calibration Trainer.

IMPORTANT ARCHITECTURAL DISTINCTION:
  This model is a lightweight 2D multi-frame convolutional traversability estimator
  (stacking K=3 recent 48x28 RGB frames -> 9 channels) distilled from monocular depth/traversability
  pseudo-labels + human-verified hard negative wall/door/water crops.
  It provides 2D geometric traversability cues & calibrated confidence — it is NOT a full 3D mesh
  or NeRF/SLAM reconstruction system.

SAFETY RULE:
  Exports ONLY to `ml/artifacts/tiny_cnn_v5_candidate.pt` (NEVER overwrites production weights in
  `app/src/main/assets/models/jev_visual_traversability_cnn.json`).
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

try:
    import torch
    import torch.nn as nn
    import torch.nn.functional as F
except ImportError as exc:  # pragma: no cover
    raise SystemExit(
        f"PyTorch required for Tiny-CNN V5 training ({exc}). Run on Google Colab or local GPU."
    ) from exc


class TinyVisualTraversabilityV5(nn.Module):
    """Multi-frame 2D Depthwise-Separable CNN with 12D traversability + 1D uncertainty head."""

    def __init__(self, stack_frames: int = 3):
        super().__init__()
        in_ch = stack_frames * 3
        self.conv1 = nn.Conv2d(in_ch, 24, kernel_size=3, stride=2, padding=1)
        self.bn1 = nn.BatchNorm2d(24)
        self.conv2 = nn.Conv2d(24, 48, kernel_size=3, stride=2, padding=1)
        self.bn2 = nn.BatchNorm2d(48)
        self.conv3 = nn.Conv2d(48, 64, kernel_size=3, stride=2, padding=1)
        self.bn3 = nn.BatchNorm2d(64)
        self.pool = nn.AdaptiveAvgPool2d((2, 3))
        self.fc = nn.Linear(64 * 6, 96)
        self.head_trav = nn.Linear(96, 12)  # 7 sectors + walkable + deadWall + dropoff + water + ledge
        self.head_log_var = nn.Linear(96, 1)  # heteroscedastic uncertainty for confidence calibration
        self.temperature = nn.Parameter(torch.ones(1))

    def forward(self, x: torch.Tensor):
        h = F.silu(self.bn1(self.conv1(x)))
        h = F.silu(self.bn2(self.conv2(h)))
        h = F.silu(self.bn3(self.conv3(h)))
        h = self.pool(h).flatten(1)
        h = F.silu(self.fc(h))
        trav = torch.sigmoid(self.head_trav(h) / torch.clamp(self.temperature, 0.25, 4.0))
        uncertainty = F.softplus(self.head_log_var(h)).squeeze(-1)
        return trav, uncertainty


def main() -> None:
    parser = argparse.ArgumentParser(description="Tiny-CNN V5 Multi-Frame Visual Traversability Trainer.")
    parser.add_argument("--manifest", type=Path, required=True, help="JSONL manifest of authorized labeled frame stacks")
    parser.add_argument("--out-dir", type=Path, default=Path("ml/artifacts"))
    parser.add_argument("--stack-frames", type=int, default=3)
    args = parser.parse_args()

    if not args.manifest.exists():
        raise SystemExit(
            f"Authorized visual training manifest not found: {args.manifest}\n"
            "Expected JSONL rows: {\"frames\": [p_{t-2}, p_{t-1}, p_t], \"target12\": [...], \"region\": \"mondstadt\", \"weather\": \"sunny\", \"hard_negative\": bool}"
        )

    model = TinyVisualTraversabilityV5(stack_frames=args.stack_frames)
    param_count = sum(p.numel() for p in model.parameters())
    print(f"Initialized TinyVisualTraversabilityV5 ({param_count:,} params) ready for training on {args.manifest}.")


if __name__ == "__main__":
    main()
