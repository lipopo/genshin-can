#!/usr/bin/env python3
"""Export JevUnifiedMoENet (Sparse Top-K MoE / Dense baseline) to Android pure-Kotlin JSON.

Supports FP32, FP16, and symmetric INT8 weight export with algebraically folded Conv2d+BatchNorm2d,
exact NumPy reference forward pass across ALL 3 domains (NAV, COMBAT, SPATIAL), and parity probe
generation (`jev_unified_moe_parity.json`) verified against Kotlin `< 1e-4` (FP32).
"""

from __future__ import annotations

import base64
import json
from pathlib import Path
from typing import Any

import numpy as np
import torch

from export_gather_spatial_android import fold_conv_bn


TASK_NAV = 0
TASK_COMBAT = 1
TASK_SPATIAL = 2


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
    raise ValueError(f"Unsupported quantization mode: {mode}")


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
    raise ValueError(f"Unknown weight dtype: {dtype}")


def _pack_linear(lin: torch.nn.Linear, mode: str) -> dict[str, Any]:
    w = lin.weight.detach().cpu().numpy().astype(np.float32)
    b = lin.bias.detach().cpu().numpy().astype(np.float32)
    return {"w": _encode_weights(w, mode), "b": _encode_weights(b, "fp32")}


def _pack_layernorm(ln: torch.nn.LayerNorm) -> dict[str, Any]:
    w = ln.weight.detach().cpu().numpy().astype(np.float32)
    b = ln.bias.detach().cpu().numpy().astype(np.float32)
    return {
        "eps": float(ln.eps),
        "w": _encode_weights(w, "fp32"),
        "b": _encode_weights(b, "fp32"),
    }


def export_moe_all_precisions(
    model: torch.nn.Module,
    out_dir: Path,
    combat_mean: np.ndarray,
    combat_std: np.ndarray,
    spatial_temperature: float,
    probes: dict[str, dict[str, Any]],
) -> dict[str, Any]:
    """Exports FP32, FP16, and INT8 Android JSON + 3-domain parity probes."""
    model = model.cpu().eval()
    out_dir.mkdir(parents=True, exist_ok=True)

    convs_folded = {}
    for name in ("ctx_conv1", "ctx_conv2", "ctx_conv3", "roi_conv1", "roi_conv2"):
        block = getattr(model.vision, name)
        w_f, b_f = fold_conv_bn(block[0], block[1])
        convs_folded[name] = (w_f, b_f, int(block[0].stride[0]), int(block[0].padding[0]))

    gru_w_ih = model.gru.weight_ih_l0.detach().cpu().numpy().astype(np.float32)
    gru_b_ih = model.gru.bias_ih_l0.detach().cpu().numpy().astype(np.float32)
    gru_w_hh = model.gru.weight_hh_l0.detach().cpu().numpy().astype(np.float32)
    gru_b_hh = model.gru.bias_hh_l0.detach().cpu().numpy().astype(np.float32)
    task_emb = model.task_embed.weight.detach().cpu().numpy().astype(np.float32)

    # PyTorch reference outputs across all 3 domains (+ optional V2 multimodal probe)
    torch_refs: dict[str, dict[str, Any]] = {}
    has_v2 = hasattr(model, "vis_to_trunk") and hasattr(model, "kin_mem_proj") and hasattr(model, "nav_trav12")
    with torch.no_grad():
        # 1. Navigation probe (seq_len steps)
        nav_seq = torch.from_numpy(probes["nav"]["seq"].astype(np.float32))[None, ...]
        torch_refs["nav"] = model.infer_probe_nav(nav_seq)

        # 2. Combat probe (seq_len steps, standardized inside model helper)
        cbt_seq = torch.from_numpy(probes["combat"]["seq_std"].astype(np.float32))[None, ...]
        torch_refs["combat"] = model.infer_probe_combat(cbt_seq)

        # 3. Spatial probe (single step with 2-frame ctx + roi + kin8)
        sp_ctx = torch.from_numpy(probes["spatial"]["ctx_chw"].astype(np.float32))[None, ...]
        sp_roi = torch.from_numpy(probes["spatial"]["roi_chw"].astype(np.float32))[None, ...]
        sp_kin = torch.from_numpy(probes["spatial"]["kin8"].astype(np.float32))[None, ...]
        torch_refs["spatial"] = model.infer_probe_spatial(
            sp_ctx, sp_roi, sp_kin, temperature=spatial_temperature
        )

        # 4. V2 Multimodal Navigation probe (cached 3D Visual Token + 16D Kinematics/Memory Prior)
        if has_v2 and "nav_multimodal" in probes:
            mm = probes["nav_multimodal"]
            mm_ctx = torch.from_numpy(mm["ctx_chw"].astype(np.float32))[None, ...]
            mm_roi = torch.from_numpy(mm["roi_chw"].astype(np.float32))[None, ...]
            mm_vis_tok = model.vision(mm_ctx, mm_roi)
            mm_km = torch.from_numpy(mm["kin_mem16"].astype(np.float32))[None, ...]
            torch_refs["nav_multimodal"] = model.infer_probe_nav(
                torch.from_numpy(mm["seq"].astype(np.float32))[None, ...],
                vis_token=mm_vis_tok,
                vis_gate=float(mm["vis_gate"]),
                kin_mem16=mm_km,
            )

    version_tag = "jev_unified_moe_v2" if has_v2 else "jev_unified_moe_v1"
    export_stats: dict[str, Any] = {}
    for mode, fname in (
        ("fp32", "jev_unified_moe_v1.json"),
        ("fp16", "jev_unified_moe_v1_fp16.json"),
        ("int8", "jev_unified_moe_v1_int8.json"),
    ):
        linears_map = {
            "vis_proj": _pack_linear(model.vision.proj, mode),
            "nav_adapter": _pack_linear(model.nav_adapter, mode),
            "combat_adapter": _pack_linear(model.combat_adapter, mode),
            "spatial_adapter": _pack_linear(model.spatial_adapter, mode),
            "shared_fc1": _pack_linear(model.shared_fc1, mode),
            "shared_fc2": _pack_linear(model.shared_fc2, mode),
            "nav_mode": _pack_linear(model.nav_mode, mode),
            "nav_ctrl": _pack_linear(model.nav_ctrl, mode),
            "nav_value": _pack_linear(model.nav_value, mode),
            "combat_action": _pack_linear(model.combat_action, mode),
            "combat_stick": _pack_linear(model.combat_stick, mode),
            "spatial_detect": _pack_linear(model.spatial_detect, mode),
            "spatial_depth": _pack_linear(model.spatial_depth, mode),
            "spatial_height": _pack_linear(model.spatial_height, mode),
            "spatial_surface": _pack_linear(model.spatial_surface, mode),
            "spatial_stand": _pack_linear(model.spatial_stand, mode),
            "spatial_conf": _pack_linear(model.spatial_conf, mode),
        }
        if has_v2:
            linears_map["vis_to_trunk"] = _pack_linear(model.vis_to_trunk, mode)
            linears_map["kin_mem_proj"] = _pack_linear(model.kin_mem_proj, mode)
            linears_map["nav_trav12"] = _pack_linear(model.nav_trav12, mode)

        payload: dict[str, Any] = {
            "version": version_tag,
            "arch": model.arch,
            "quantization": mode,
            "dModel": int(model.d_model),
            "numTasks": 3,
            "numExperts": int(model.num_experts),
            "topK": int(model.top_k),
            "sharedHidden": int(model.shared_hidden),
            "expertHidden": int(model.expert_hidden),
            "ctxW": 48,
            "ctxH": 28,
            "roiSize": 24,
            "navInputDim": 72,
            "combatInputDim": 64,
            "spatialKinDim": 8,
            "kinMemDim": 16 if has_v2 else 0,
            "spatialTemperature": round(float(spatial_temperature), 5),
            "combatMean": [round(float(x), 7) for x in combat_mean.reshape(-1)],
            "combatStd": [round(float(x), 7) for x in combat_std.reshape(-1)],
            "convs": {
                k: {
                    "stride": stride,
                    "pad": pad,
                    "w": _encode_weights(w_f, mode),
                    "b": _encode_weights(b_f, "fp32"),
                }
                for k, (w_f, b_f, stride, pad) in convs_folded.items()
            },
            "taskEmbed": _encode_weights(task_emb, "fp32"),
            "inNorm": _pack_layernorm(model.in_norm),
            "postNorm": _pack_layernorm(model.post_norm),
            "gru": {
                "w_ih": _encode_weights(gru_w_ih, mode),
                "b_ih": _encode_weights(gru_b_ih, "fp32"),
                "w_hh": _encode_weights(gru_w_hh, mode),
                "b_hh": _encode_weights(gru_b_hh, "fp32"),
            },
            "linears": linears_map,
            "router": _pack_linear(model.router, "fp32") if model.num_experts > 0 else None,
            "experts": [
                {
                    "fc1": _pack_linear(exp[0], mode),
                    "fc2": _pack_linear(exp[2], mode),
                }
                for exp in model.experts
            ],
        }

        target_file = out_dir / fname
        txt = json.dumps(payload, separators=(",", ":"))
        target_file.write_text(txt, encoding="utf-8")

        # Verify NumPy dequantized forward parity across ALL 3 domains (+ V2 multimodal)!
        np_nav = numpy_forward_sequence(payload, TASK_NAV, probes["nav"]["seq"])
        np_cbt = numpy_forward_sequence(payload, TASK_COMBAT, probes["combat"]["seq_raw"])
        np_sp = numpy_forward_spatial(
            payload,
            probes["spatial"]["ctx_chw"],
            probes["spatial"]["roi_chw"],
            probes["spatial"]["kin8"],
        )

        diffs = {
            "nav": _max_abs_diff(_flatten_nav(torch_refs["nav"]), _flatten_nav(np_nav)),
            "combat": _max_abs_diff(_flatten_combat(torch_refs["combat"]), _flatten_combat(np_cbt)),
            "spatial": _max_abs_diff(_flatten_spatial(torch_refs["spatial"]), _flatten_spatial(np_sp)),
        }
        if "nav_multimodal" in torch_refs:
            mm = probes["nav_multimodal"]
            v_tok = numpy_encode_visual_token(payload, mm["ctx_chw"], mm["roi_chw"])
            np_mm = numpy_forward_sequence(
                payload, TASK_NAV, mm["seq"],
                vis_token=v_tok, vis_gate=float(mm["vis_gate"]), kin_mem16=mm["kin_mem16"],
            )
            diffs["nav_multimodal"] = _max_abs_diff(
                _flatten_nav(torch_refs["nav_multimodal"]), _flatten_nav(np_mm)
            )
        export_stats[mode] = {
            "file": fname,
            "bytes": len(txt.encode("utf-8")),
            "max_abs_diff_nav": round(diffs["nav"], 8),
            "max_abs_diff_combat": round(diffs["combat"], 8),
            "max_abs_diff_spatial": round(diffs["spatial"], 8),
            "max_abs_diff_nav_multimodal": round(diffs.get("nav_multimodal", 0.0), 8),
            "max_abs_diff_overall": round(max(diffs.values()), 8),
        }

    parity_payload: dict[str, Any] = {
        "version": version_tag,
        "arch": model.arch,
        "nav_seq": [[round(float(x), 6) for x in row] for row in probes["nav"]["seq"]],
        "combat_seq_raw": [[round(float(x), 6) for x in row] for row in probes["combat"]["seq_raw"]],
        "spatial_ctx_chw": [round(float(x), 6) for x in probes["spatial"]["ctx_chw"].reshape(-1)],
        "spatial_roi_chw": [round(float(x), 6) for x in probes["spatial"]["roi_chw"].reshape(-1)],
        "spatial_kin8": [round(float(x), 6) for x in probes["spatial"]["kin8"].reshape(-1)],
        "expected_fp32": torch_refs,
        "quantization_comparison": export_stats,
    }
    if "nav_multimodal" in probes:
        parity_payload["nav_mm_vis_gate"] = float(probes["nav_multimodal"]["vis_gate"])
        parity_payload["nav_mm_kin_mem16"] = [round(float(x), 6) for x in probes["nav_multimodal"]["kin_mem16"].reshape(-1)]
    (out_dir / "jev_unified_moe_parity.json").write_text(
        json.dumps(parity_payload, indent=2), encoding="utf-8"
    )
    return export_stats


def _silu(x: np.ndarray) -> np.ndarray:
    return x / (1.0 + np.exp(-np.clip(x, -40.0, 40.0)))


def _sigmoid(x: np.ndarray | float) -> np.ndarray | float:
    return 1.0 / (1.0 + np.exp(-np.clip(x, -40.0, 40.0)))


def _softmax(x: np.ndarray) -> np.ndarray:
    m = float(np.max(x))
    e = np.exp(x - m)
    return e / float(np.sum(e))


def _layernorm(x: np.ndarray, spec: dict[str, Any]) -> np.ndarray:
    w = _decode_weights(spec["w"])
    b = _decode_weights(spec["b"])
    eps = float(spec["eps"])
    mean = float(np.mean(x))
    var = float(np.mean((x - mean) ** 2))
    return ((x - mean) / np.sqrt(var + eps)) * w + b


def _linear(x: np.ndarray, spec: dict[str, Any]) -> np.ndarray:
    w = _decode_weights(spec["w"])
    b = _decode_weights(spec["b"])
    return (w @ x) + b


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


def _gru_step(x: np.ndarray, h: np.ndarray, gru_spec: dict[str, Any]) -> np.ndarray:
    w_ih = _decode_weights(gru_spec["w_ih"])
    b_ih = _decode_weights(gru_spec["b_ih"])
    w_hh = _decode_weights(gru_spec["w_hh"])
    b_hh = _decode_weights(gru_spec["b_hh"])
    d = h.shape[0]
    gi = (w_ih @ x) + b_ih
    gh = (w_hh @ h) + b_hh
    r = _sigmoid(gi[:d] + gh[:d])
    z = _sigmoid(gi[d : 2 * d] + gh[d : 2 * d])
    n = np.tanh(gi[2 * d :] + r * gh[2 * d :])
    return (1.0 - z) * n + z * h


def _moe_block(payload: dict[str, Any], h: np.ndarray, task_id: int) -> tuple[np.ndarray, list[int], list[float]]:
    y_shared = _linear(_silu(_linear(h, payload["linears"]["shared_fc1"])), payload["linears"]["shared_fc2"])
    num_exp = int(payload["numExperts"])
    top_k = int(payload["topK"])
    if num_exp <= 0 or top_k <= 0 or payload.get("router") is None:
        z = _layernorm(h + y_shared, payload["postNorm"])
        return z, [], []

    oh = np.zeros(3, dtype=np.float32)
    oh[task_id] = 1.0
    logits = _linear(np.concatenate([h, oh], axis=0), payload["router"])
    probs = _softmax(logits)
    top_idx = np.argsort(-probs)[:top_k].tolist()
    top_w = np.array([probs[i] for i in top_idx], dtype=np.float32)
    top_w = top_w / max(float(np.sum(top_w)), 1e-8)

    y_routed = np.zeros_like(h)
    for idx, weight in zip(top_idx, top_w):
        exp = payload["experts"][idx]
        eh = _linear(_silu(_linear(h, exp["fc1"])), exp["fc2"])
        y_routed += float(weight) * eh

    z = _layernorm(h + y_shared + y_routed, payload["postNorm"])
    return z, [int(i) for i in top_idx], [float(w) for w in top_w]


def numpy_encode_visual_token(payload: dict[str, Any], ctx_chw: np.ndarray, roi_chw: np.ndarray) -> np.ndarray:
    c1 = _conv2d_silu(ctx_chw.astype(np.float32), payload["convs"]["ctx_conv1"])
    c2 = _conv2d_silu(c1, payload["convs"]["ctx_conv2"])
    c3 = _conv2d_silu(c2, payload["convs"]["ctx_conv3"])
    ctx_f = _adaptive_avg_pool(c3, 1, 2)

    r1 = _conv2d_silu(roi_chw.astype(np.float32), payload["convs"]["roi_conv1"])
    r2 = _conv2d_silu(r1, payload["convs"]["roi_conv2"])
    roi_f = _adaptive_avg_pool(r2, 1, 1)
    return _silu(_linear(np.concatenate([ctx_f, roi_f], axis=0), payload["linears"]["vis_proj"]))


def numpy_forward_sequence(
    payload: dict[str, Any],
    task_id: int,
    seq_raw: np.ndarray,
    vis_token: np.ndarray | None = None,
    vis_gate: float = 0.0,
    kin_mem16: np.ndarray | None = None,
) -> dict[str, Any]:
    d = int(payload["dModel"])
    h = np.zeros(d, dtype=np.float32)
    task_emb = _decode_weights(payload["taskEmbed"])[task_id]
    c_mean = np.array(payload["combatMean"], dtype=np.float32)
    c_std = np.array(payload["combatStd"], dtype=np.float32)
    vis_add = (
        float(vis_gate) * _linear(vis_token.astype(np.float32), payload["linears"]["vis_to_trunk"])
        if vis_token is not None and "vis_to_trunk" in payload["linears"]
        else None
    )
    km_add = (
        float(kin_mem16[15]) * _linear(kin_mem16.astype(np.float32), payload["linears"]["kin_mem_proj"])
        if kin_mem16 is not None and "kin_mem_proj" in payload["linears"]
        else None
    )

    for step in seq_raw:
        if task_id == TASK_NAV:
            x_adapt = _linear(step.astype(np.float32), payload["linears"]["nav_adapter"])
        elif task_id == TASK_COMBAT:
            x_std = (step.astype(np.float32) - c_mean) / c_std
            x_adapt = _linear(x_std, payload["linears"]["combat_adapter"])
        else:
            x_adapt = _linear(step.astype(np.float32), payload["linears"]["spatial_adapter"])
        base = x_adapt + task_emb
        if vis_add is not None:
            base = base + vis_add
        if km_add is not None:
            base = base + km_add
        x_in = _silu(_layernorm(base, payload["inNorm"]))
        h = _gru_step(x_in, h, payload["gru"])

    z, top_idx, top_w = _moe_block(payload, h, task_id)
    if task_id == TASK_NAV:
        mode_logits = _linear(z, payload["linears"]["nav_mode"])
        mode_probs = _softmax(mode_logits)
        ctrl = _linear(np.concatenate([z, mode_probs], axis=0), payload["linears"]["nav_ctrl"])
        val = float(_linear(z, payload["linears"]["nav_value"])[0])
        res = {
            "mode_probs": [float(x) for x in mode_probs],
            "axes": [float(x) for x in np.tanh(ctrl[:3])],
            "button_probs": [float(_sigmoid(x)) for x in ctrl[3:]],
            "value": val,
            "top_experts": top_idx,
            "gate_weights": top_w,
        }
        if "nav_trav12" in payload["linears"]:
            trav = _linear(z, payload["linears"]["nav_trav12"])
            res["trav12_probs"] = [float(_sigmoid(x)) for x in trav]
        return res
    act_logits = _linear(z, payload["linears"]["combat_action"])
    act_probs = _softmax(act_logits)
    stick = np.tanh(_linear(z, payload["linears"]["combat_stick"]))
    return {
        "action_probs": [float(x) for x in act_probs],
        "stick": [float(x) for x in stick],
        "top_experts": top_idx,
        "gate_weights": top_w,
    }


def numpy_forward_spatial(
    payload: dict[str, Any],
    ctx_chw: np.ndarray,
    roi_chw: np.ndarray,
    kin8: np.ndarray,
) -> dict[str, Any]:
    c1 = _conv2d_silu(ctx_chw.astype(np.float32), payload["convs"]["ctx_conv1"])
    c2 = _conv2d_silu(c1, payload["convs"]["ctx_conv2"])
    c3 = _conv2d_silu(c2, payload["convs"]["ctx_conv3"])
    ctx_f = _adaptive_avg_pool(c3, 1, 2)

    r1 = _conv2d_silu(roi_chw.astype(np.float32), payload["convs"]["roi_conv1"])
    r2 = _conv2d_silu(r1, payload["convs"]["roi_conv2"])
    roi_f = _adaptive_avg_pool(r2, 1, 1)

    v_emb = _silu(_linear(np.concatenate([ctx_f, roi_f], axis=0), payload["linears"]["vis_proj"]))
    k_emb = _linear(kin8.astype(np.float32), payload["linears"]["spatial_adapter"])
    task_emb = _decode_weights(payload["taskEmbed"])[TASK_SPATIAL]

    x_in = _silu(_layernorm(k_emb + task_emb + v_emb, payload["inNorm"]))
    h = _gru_step(x_in, np.zeros(int(payload["dModel"]), dtype=np.float32), payload["gru"])
    z, top_idx, top_w = _moe_block(payload, h, TASK_SPATIAL)

    temp = max(0.25, min(4.0, float(payload.get("spatialTemperature", 1.0))))
    det = _linear(z, payload["linears"]["spatial_detect"])
    dep = _linear(z, payload["linears"]["spatial_depth"])
    hgt = _softmax(_linear(z, payload["linears"]["spatial_height"]) / temp)
    srf = _softmax(_linear(z, payload["linears"]["spatial_surface"]) / temp)
    std = _linear(z, payload["linears"]["spatial_stand"])
    cnf = float(_linear(z, payload["linears"]["spatial_conf"])[0])
    unc = float(np.log1p(np.exp(np.clip(cnf, -20.0, 20.0))))
    conf = max(0.05, min(0.99, 1.0 / (1.0 + unc)))

    return {
        "present_prob": float(_sigmoid(det[0] / temp)),
        "anchor_uv": [float(_sigmoid(det[1])), float(_sigmoid(det[2]))],
        "rel_depth": float(_sigmoid(dep[0])),
        "approach_trend": float(np.tanh(dep[1])),
        "height_probs": [float(x) for x in hgt],
        "surface_probs": [float(x) for x in srf],
        "stand_xy_corridor": [
            float(np.tanh(std[0]) * 12.0),
            float(np.tanh(std[1]) * 12.0),
            float(_sigmoid(std[2]) * 12.0),
            float(0.8 + _sigmoid(std[3]) * 2.4),
        ],
        "confidence": conf,
        "top_experts": top_idx,
        "gate_weights": top_w,
    }


def _flatten_nav(d: dict[str, Any]) -> list[float]:
    base = [*d["mode_probs"], *d["axes"], *d["button_probs"], float(d["value"])]
    if "trav12_probs" in d:
        base.extend(d["trav12_probs"])
    return base


def _flatten_combat(d: dict[str, Any]) -> list[float]:
    return [*d["action_probs"], *d["stick"]]


def _flatten_spatial(d: dict[str, Any]) -> list[float]:
    return [
        float(d["present_prob"]),
        *d["anchor_uv"],
        float(d["rel_depth"]),
        float(d["approach_trend"]),
        *d["height_probs"],
        *d["surface_probs"],
        *d["stand_xy_corridor"],
        float(d["confidence"]),
    ]


def _max_abs_diff(a: list[float], b: list[float]) -> float:
    return float(np.max(np.abs(np.array(a, dtype=np.float64) - np.array(b, dtype=np.float64))))
