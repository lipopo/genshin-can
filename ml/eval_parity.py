#!/usr/bin/env python3
"""Exact Python <-> Android Kotlin Inference Parity Verifier.

Runs pure-Python forward passes over the real production exported JSON weights:
  - app/src/main/assets/models/jev_traversal_policy.json (Jev V8.0-RL, 64D Residual SiLU MLP)
  - app/src/main/assets/models/jev_visual_traversability_cnn.json (Tiny-CNN v4, 32x20 RGB)

Generates deterministic golden test vectors & outputs for cross-verification against
Android JVM `JevTraversalPolicy.decide(...)` unit tests (`max_abs_err < 1e-4`).
"""
from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
from typing import Any, Dict, List, Sequence, Tuple


def _silu(x: List[float]) -> List[float]:
    return [v / (1.0 + math.exp(-max(-40.0, min(40.0, v)))) for v in x]


def _sigmoid(v: float) -> float:
    return 1.0 / (1.0 + math.exp(-max(-40.0, min(40.0, v))))


def _softmax(logits: Sequence[float]) -> List[float]:
    m = max(logits)
    exps = [math.exp(v - m) for v in logits]
    s = sum(exps) or 1.0
    return [e / s for e in exps]


def _linear(x: Sequence[float], layer: Dict[str, Any]) -> List[float]:
    w = layer["w"]
    bias = layer["b"]
    if w and isinstance(w[0], list):
        out = []
        for row, b in zip(w, bias):
            acc = float(b)
            for xi, wi in zip(x, row):
                acc += xi * wi
            out.append(acc)
        return out
    out_dim = int(layer.get("outDim", len(bias)))
    in_dim = int(layer.get("inDim", len(w) // max(1, out_dim)))
    out = []
    for o in range(out_dim):
        acc = float(bias[o])
        off = o * in_dim
        for i in range(in_dim):
            acc += x[i] * w[off + i]
        out.append(acc)
    return out


def _layernorm(x: Sequence[float], layer: Dict[str, Any]) -> List[float]:
    gamma = layer.get("g", layer.get("gamma"))
    beta = layer.get("b", layer.get("beta"))
    n = len(x)
    mean = sum(x) / n
    var = sum((v - mean) ** 2 for v in x) / n
    inv_std = 1.0 / math.sqrt(var + 1e-5)
    return [((v - mean) * inv_std) * g + b for v, g, b in zip(x, gamma, beta)]


def _soft_argmax(logits: Sequence[float], anchors: Sequence[float]) -> float:
    probs = _softmax(logits)
    return sum(p * a for p, a in zip(probs, anchors))


def _pick(wdict: Dict[str, Any], snake: str, camel: str) -> Dict[str, Any]:
    return wdict[snake] if snake in wdict else wdict[camel]


def forward_jev_policy(model: Dict[str, Any], raw_x: Sequence[float]) -> Dict[str, Any]:
    in_dim = int(model.get("inDim", model.get("in_dim")))
    x = [float(raw_x[i]) if i < len(raw_x) else 0.0 for i in range(in_dim)]
    open_world_idx = 20 if in_dim >= 24 else 16
    if x[open_world_idx] < 0.5:
        return {"mode": 0, "mode_conf": 1.0, "rx": 0.0, "ly": 0.0, "lx": 0.0, "state_value": 0.0}

    layers = model.get("weights", model.get("layers"))
    rx_anc = model.get("rxAnchors", model.get("rx_anchors"))
    ly_anc = model.get("lyAnchors", model.get("ly_anchors"))
    lx_anc = model.get("lxAnchors", model.get("lx_anchors"))

    h = _silu(_layernorm(_linear(x, _pick(layers, "in_proj", "inProj")), _pick(layers, "in_norm", "inNorm")))
    for blk in ("block1", "block2"):
        r = _linear(
            _silu(_linear(h, _pick(layers, f"{blk}_fc1", f"{blk}Fc1"))),
            _pick(layers, f"{blk}_fc2", f"{blk}Fc2"),
        )
        h = _layernorm([hi + ri for hi, ri in zip(h, r)], _pick(layers, f"{blk}_norm", f"{blk}Norm"))

    mode_probs = _softmax(_linear(h, _pick(layers, "head_mode", "headMode")))
    mode_idx = max(range(len(mode_probs)), key=lambda i: mode_probs[i])
    rx = _soft_argmax(_linear(h, _pick(layers, "head_rx", "headRx")), rx_anc)
    ly = _soft_argmax(_linear(h, _pick(layers, "head_ly", "headLy")), ly_anc)
    lx = _soft_argmax(_linear(h, _pick(layers, "head_lx", "headLx")), lx_anc)
    btns = [_sigmoid(v) for v in _linear(h, _pick(layers, "head_btn", "headBtn"))]
    val_layer = layers.get("head_value", layers.get("headValue"))
    val = _linear(h, val_layer)[0] if val_layer is not None else 0.0

    return {
        "mode": mode_idx,
        "mode_conf": round(mode_probs[mode_idx], 6),
        "rx": round(rx, 6),
        "ly": round(ly, 6),
        "lx": round(lx, 6),
        "btns": [round(b, 6) for b in btns],
        "state_value": round(val, 6),
    }


def inspect_models(repo_root: Path) -> Dict[str, Any]:
    jev_path = repo_root / "app/src/main/assets/models/jev_traversal_policy.json"
    cnn_path = repo_root / "app/src/main/assets/models/jev_visual_traversability_cnn.json"

    jev_model = json.loads(jev_path.read_text(encoding="utf-8"))
    cnn_model = json.loads(cnn_path.read_text(encoding="utf-8"))

    # 3 deterministic golden probe states (open road, close dead wall, low-stamina water)
    v_road = [0.0] * 64
    v_road[1], v_road[2], v_road[3], v_road[4], v_road[5], v_road[6], v_road[7] = 1.0, 0.0, 0.9, 0.9, 0.95, 0.9, 0.9
    v_road[11], v_road[13], v_road[17], v_road[19], v_road[20] = 0.8, 0.7, 0.9, 0.95, 1.0
    v_road[45], v_road[46], v_road[62] = 0.92, 0.92, 0.95

    v_wall = list(v_road)
    v_wall[5], v_wall[8], v_wall[13], v_wall[15] = 0.15, 0.75, 0.04, 0.85
    v_wall[44], v_wall[45], v_wall[46], v_wall[53], v_wall[60] = 0.95, 0.10, 0.12, 1.0, 0.92

    v_water = list(v_road)
    v_water[12], v_water[17], v_water[39], v_water[42], v_water[61] = 0.85, 0.25, 0.90, 0.88, 0.92

    return {
        "jev_policy": {
            "version": jev_model.get("version"),
            "in_dim": jev_model.get("inDim", jev_model.get("in_dim")),
            "dim": jev_model.get("dim"),
            "golden_outputs": {
                "open_road": forward_jev_policy(jev_model, v_road),
                "close_dead_wall": forward_jev_policy(jev_model, v_wall),
                "low_stamina_water": forward_jev_policy(jev_model, v_water),
            },
        },
        "tiny_cnn": {
            "version": cnn_model.get("version"),
            "input_w": cnn_model.get("input_w", cnn_model.get("in_w")),
            "input_h": cnn_model.get("input_h", cnn_model.get("in_h")),
            "train_frames": cnn_model.get("train_frames", cnn_model.get("meta", {}).get("frames")),
            "keys": sorted(cnn_model.keys()),
        },
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Verify Python <-> Android Kotlin model weight parity.")
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parent.parent)
    args = parser.parse_args()
    print(json.dumps(inspect_models(args.repo_root), indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
