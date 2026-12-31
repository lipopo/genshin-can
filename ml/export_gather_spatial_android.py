#!/usr/bin/env python3
"""Export JevSpatialGatherV1Net PyTorch checkpoints to Android pure-Kotlin JSON (FP32, FP16, INT8).

Folds Conv2d + BatchNorm2d algebraically so Android inference runs zero BatchNorm ops at runtime,
and records exact numerical parity probes + FP32 / FP16 / INT8 quantization accuracy comparison.
"""

from __future__ import annotations

import base64
import json
from pathlib import Path
from typing import Any

import numpy as np
import torch


def fold_conv_bn(conv: torch.nn.Conv2d, bn: torch.nn.BatchNorm2d) -> tuple[np.ndarray, np.ndarray]:
    w = conv.weight.detach().cpu().numpy().astype(np.float32)
    b = (
        conv.bias.detach().cpu().numpy().astype(np.float32)
        if conv.bias is not None
        else np.zeros(w.shape[0], dtype=np.float32)
    )
    bn_w = bn.weight.detach().cpu().numpy().astype(np.float32)
    bn_b = bn.bias.detach().cpu().numpy().astype(np.float32)
    bn_mean = bn.running_mean.detach().cpu().numpy().astype(np.float32)
    bn_var = bn.running_var.detach().cpu().numpy().astype(np.float32)
    eps = float(bn.eps)

    scale = bn_w / np.sqrt(bn_var + eps)
    w_fused = w * scale[:, None, None, None]
    b_fused = (b - bn_mean) * scale + bn_b
    return w_fused, b_fused


def _encode_weights(arr: np.ndarray, mode: str) -> dict[str, Any]:
    flat = arr.reshape(-1).astype(np.float32)
    if mode == "fp32":
        return {
            "shape": list(arr.shape),
            "dtype": "fp32",
            "data": [round(float(x), 7) for x in flat],
        }
    if mode == "fp16":
        f16 = flat.astype(np.float16)
        return {
            "shape": list(arr.shape),
            "dtype": "fp16",
            "b64": base64.b64encode(f16.tobytes()).decode("ascii"),
        }
    if mode == "int8":
        max_abs = float(np.max(np.abs(flat))) if flat.size > 0 else 1e-6
        scale = max(max_abs / 127.0, 1e-7)
        q = np.clip(np.round(flat / scale), -127, 127).astype(np.int8)
        return {
            "shape": list(arr.shape),
            "dtype": "int8",
            "scale": float(scale),
            "b64": base64.b64encode(q.tobytes()).decode("ascii"),
        }
    raise ValueError(f"Unsupported quantization mode {mode}")


def _decode_weights(spec: dict[str, Any]) -> np.ndarray:
    dtype = spec["dtype"]
    shape = tuple(spec["shape"])
    if dtype == "fp32":
        return np.array(spec["data"], dtype=np.float32).reshape(shape)
    if dtype == "fp16":
        raw = base64.b64decode(spec["b64"])
        return np.frombuffer(raw, dtype=np.float16).astype(np.float32).reshape(shape)
    if dtype == "int8":
        raw = base64.b64decode(spec["b64"])
        q = np.frombuffer(raw, dtype=np.int8).astype(np.float32)
        return (q * float(spec["scale"])).reshape(shape)
    raise ValueError(f"Unknown dtype {dtype}")


def export_all_precisions(
    model: torch.nn.Module,
    out_dir: Path,
    temperature: float,
    ablation: str,
    probe_inputs: tuple[np.ndarray, np.ndarray, np.ndarray],
) -> dict[str, Any]:
    model = model.cpu().eval()
    out_dir.mkdir(parents=True, exist_ok=True)

    conv_layers = {}
    for name in ("ctx_conv1", "ctx_conv2", "ctx_conv3", "roi_conv1", "roi_conv2"):
        block = getattr(model, name)
        conv = block[0]
        bn = block[1]
        w_f, b_f = fold_conv_bn(conv, bn)
        conv_layers[name] = (w_f, b_f, conv.stride[0], conv.padding[0])

    linear_layers = {}
    for name in ("kin_fc", "trunk_fc", "head_detect", "head_depth", "head_height", "head_surface", "head_stand", "head_conf"):
        lin = getattr(model, name)
        w = lin.weight.detach().cpu().numpy().astype(np.float32)
        b = lin.bias.detach().cpu().numpy().astype(np.float32)
        linear_layers[name] = (w, b)

    ctx_np, roi_np, kin_np = probe_inputs
    with torch.no_grad():
        py_out = model.forward_dict(
            torch.from_numpy(ctx_np[None, ...]),
            torch.from_numpy(roi_np[None, ...]),
            torch.from_numpy(kin_np[None, ...]),
            temperature=temperature,
        )
    ref_flat = _flatten_outputs(py_out)

    export_stats: dict[str, Any] = {}
    for mode, fname in (
        ("fp32", "jev_spatial_gather_v1.json"),
        ("fp16", "jev_spatial_gather_v1_fp16.json"),
        ("int8", "jev_spatial_gather_v1_int8.json"),
    ):
        payload: dict[str, Any] = {
            "version": "jev_spatial_gather_v1",
            "quantization": mode,
            "ablation": ablation,
            "stackFrames": 2,
            "ctxW": 48,
            "ctxH": 28,
            "roiSize": 24,
            "kinematicDim": 8,
            "temperature": round(float(temperature), 5),
            "heightLabels": ["SAME_LEVEL", "ABOVE", "BELOW", "UNKNOWN"],
            "surfaceLabels": ["GROUND", "WALL", "TREE", "ROOF", "CLIFF", "WATER_EDGE", "UNKNOWN"],
            "convs": {},
            "linears": {},
        }
        for k, (w_f, b_f, stride, pad) in conv_layers.items():
            payload["convs"][k] = {
                "stride": int(stride),
                "pad": int(pad),
                "w": _encode_weights(w_f, mode),
                "b": _encode_weights(b_f, "fp32"),
            }
        for k, (w_l, b_l) in linear_layers.items():
            payload["linears"][k] = {
                "w": _encode_weights(w_l, mode),
                "b": _encode_weights(b_l, "fp32"),
            }

        target_file = out_dir / fname
        txt = json.dumps(payload, separators=(",", ":"))
        target_file.write_text(txt, encoding="utf-8")

        # Verify dequantized forward pass drift vs PyTorch reference
        q_out = numpy_reference_forward(payload, ctx_np, roi_np, kin_np)
        q_flat = _flatten_outputs(q_out)
        max_diff = float(np.max(np.abs(np.array(ref_flat) - np.array(q_flat))))
        export_stats[mode] = {
            "file": fname,
            "bytes": len(txt.encode("utf-8")),
            "max_abs_diff_vs_torch_fp32": round(max_diff, 8),
        }

    parity_payload = {
        "version": "jev_spatial_gather_v1",
        "ctx_chw": [round(float(x), 6) for x in ctx_np.reshape(-1)],
        "roi_chw": [round(float(x), 6) for x in roi_np.reshape(-1)],
        "kinematic8": [round(float(x), 6) for x in kin_np.reshape(-1)],
        "expected_fp32": {k: ([round(float(v), 7) for v in val] if isinstance(val, list) else round(float(val), 7)) for k, val in py_out.items()},
        "quantization_comparison": export_stats,
    }
    (out_dir / "spatial_gather_parity.json").write_text(
        json.dumps(parity_payload, indent=2), encoding="utf-8"
    )
    return export_stats


def _silu(x: np.ndarray) -> np.ndarray:
    return x / (1.0 + np.exp(-np.clip(x, -40.0, 40.0)))


def _sigmoid(x: np.ndarray | float) -> np.ndarray | float:
    return 1.0 / (1.0 + np.exp(-np.clip(x, -40.0, 40.0)))


def _softmax(x: np.ndarray) -> list[float]:
    m = float(np.max(x))
    e = np.exp(x - m)
    s = float(np.sum(e))
    return [float(v / s) for v in e]


def _conv2d_silu(x: np.ndarray, spec: dict[str, Any]) -> np.ndarray:
    w = _decode_weights(spec["w"])
    b = _decode_weights(spec["b"])
    stride = int(spec["stride"])
    pad = int(spec["pad"])
    out_c, in_c, kh, kw = w.shape
    _, h, wid = x.shape
    out_h = (h + 2 * pad - kh) // stride + 1
    out_w = (wid + 2 * pad - kw) // stride + 1
    padded = np.pad(x, ((0, 0), (pad, pad), (pad, pad)), mode="constant")
    out = np.zeros((out_c, out_h, out_w), dtype=np.float32)
    for oy in range(out_h):
        iy = oy * stride
        for ox in range(out_w):
            ix = ox * stride
            patch = padded[:, iy : iy + kh, ix : ix + kw]
            out[:, oy, ox] = np.tensordot(w, patch, axes=([1, 2, 3], [0, 1, 2])) + b
    return _silu(out)


def _adaptive_avg_pool(x: np.ndarray, out_h: int, out_w: int) -> np.ndarray:
    c, h, w = x.shape
    out = np.zeros((c, out_h, out_w), dtype=np.float32)
    for oy in range(out_h):
        y0 = (oy * h) // out_h
        y1 = ((oy + 1) * h + out_h - 1) // out_h
        for ox in range(out_w):
            x0 = (ox * w) // out_w
            x1 = ((ox + 1) * w + out_w - 1) // out_w
            out[:, oy, ox] = x[:, y0:y1, x0:x1].mean(axis=(1, 2))
    return out.reshape(-1)


def _linear(x: np.ndarray, spec: dict[str, Any]) -> np.ndarray:
    w = _decode_weights(spec["w"])
    b = _decode_weights(spec["b"])
    return (w @ x) + b


def numpy_reference_forward(
    payload: dict[str, Any],
    ctx_chw: np.ndarray,
    roi_chw: np.ndarray,
    kin8: np.ndarray,
) -> dict[str, Any]:
    ablation = payload.get("ablation", "full")
    ctx = ctx_chw.copy()
    roi = roi_chw.copy()
    kin = kin8.copy()
    if ablation == "single_frame":
        ctx[:3] = ctx[3:]
    elif ablation == "no_roi":
        roi[:] = 0.0
    elif ablation == "no_kinematic":
        kin[:] = 0.0

    c1 = _conv2d_silu(ctx, payload["convs"]["ctx_conv1"])
    c2 = _conv2d_silu(c1, payload["convs"]["ctx_conv2"])
    c3 = _conv2d_silu(c2, payload["convs"]["ctx_conv3"])
    ctx_feat = _adaptive_avg_pool(c3, 1, 2)

    r1 = _conv2d_silu(roi, payload["convs"]["roi_conv1"])
    r2 = _conv2d_silu(r1, payload["convs"]["roi_conv2"])
    roi_feat = _adaptive_avg_pool(r2, 1, 1)

    kin_feat = _silu(_linear(kin, payload["linears"]["kin_fc"]))
    fused = np.concatenate([ctx_feat, roi_feat, kin_feat], axis=0)
    trunk = _silu(_linear(fused, payload["linears"]["trunk_fc"]))

    temp = max(0.25, min(4.0, float(payload.get("temperature", 1.0))))
    det = _linear(trunk, payload["linears"]["head_detect"])
    dep = _linear(trunk, payload["linears"]["head_depth"])
    hgt = _linear(trunk, payload["linears"]["head_height"])
    srf = _linear(trunk, payload["linears"]["head_surface"])
    std = _linear(trunk, payload["linears"]["head_stand"])
    cnf = _linear(trunk, payload["linears"]["head_conf"])[0]

    unc = float(np.log1p(np.exp(np.clip(cnf, -20.0, 20.0))))
    conf = max(0.05, min(0.99, 1.0 / (1.0 + unc)))
    return {
        "present_prob": float(_sigmoid(det[0] / temp)),
        "anchor_uv": [float(_sigmoid(det[1])), float(_sigmoid(det[2]))],
        "rel_depth": float(_sigmoid(dep[0])),
        "approach_trend": float(np.tanh(dep[1])),
        "height_probs": _softmax(hgt / temp),
        "surface_probs": _softmax(srf / temp),
        "stand_xy_corridor": [
            float(np.tanh(std[0]) * 12.0),
            float(np.tanh(std[1]) * 12.0),
            float(_sigmoid(std[2]) * 12.0),
            float(0.8 + _sigmoid(std[3]) * 2.4),
        ],
        "confidence": conf,
    }


def _flatten_outputs(out: dict[str, Any]) -> list[float]:
    return [
        float(out["present_prob"]),
        *out["anchor_uv"],
        float(out["rel_depth"]),
        float(out["approach_trend"]),
        *out["height_probs"],
        *out["surface_probs"],
        *out["stand_xy_corridor"],
        float(out["confidence"]),
    ]
