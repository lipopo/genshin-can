#!/usr/bin/env python3
"""Pure-Python numerical parity reference generator & verifier for V9 (GRU/TCN/MLP) & V5 (Multi-Frame CNN).

Requires ZERO third-party dependencies (runs even without PyTorch installed!) so CI & local
machines can generate deterministic candidate JSON models + exact Python reference outputs
and cross-check Android JVM `JevTemporalPolicy` and `TinyVisualTraversabilityV5Net` to `< 1e-4`.
"""
from __future__ import annotations

import json
import math
import random
from pathlib import Path
from typing import Dict, List, Sequence


def _silu(v: float) -> float:
    return v / (1.0 + math.exp(-max(-40.0, min(40.0, v))))


def _sigmoid(v: float) -> float:
    return 1.0 / (1.0 + math.exp(-max(-40.0, min(40.0, v))))


def _softplus(v: float) -> float:
    return v if v > 20.0 else math.log1p(math.exp(max(-40.0, min(20.0, v))))


def _softmax(xs: Sequence[float]) -> List[float]:
    m = max(xs)
    es = [math.exp(max(-40.0, x - m)) for x in xs]
    s = sum(es) or 1.0
    return [e / s for e in es]


def _rand_mat(rng: random.Random, rows: int, cols: int, scale: float = 0.25) -> List[List[float]]:
    return [[round((rng.random() * 2.0 - 1.0) * scale, 4) for _ in range(cols)] for _ in range(rows)]


def _rand_vec(rng: random.Random, n: int, scale: float = 0.2) -> List[float]:
    return [round((rng.random() * 2.0 - 1.0) * scale, 4) for _ in range(n)]


def _lin(x: Sequence[float], layer: Dict) -> List[float]:
    return [sum(xi * wi for xi, wi in zip(x, row)) + b for row, b in zip(layer["w"], layer["b"])]


def _ln(x: Sequence[float], layer: Dict) -> List[float]:
    n = len(x)
    m = sum(x) / n
    v = sum((xi - m) ** 2 for xi in x) / n
    inv = 1.0 / math.sqrt(v + 1e-5)
    return [((xi - m) * inv) * g + b for xi, g, b in zip(x, layer["g"], layer["b"])]


def build_and_eval_v9_fixture(encoder: str, seed: int = 123) -> Dict:
    rng = random.Random(seed)
    seq_len, state_dim, act_dim, h = 4, 64, 8, 8
    in_dim = state_dim + act_dim
    weights = {
        "in_proj": {"w": _rand_mat(rng, h, in_dim, 0.15), "b": _rand_vec(rng, h, 0.1)},
        "in_norm": {"g": [1.0] * h, "b": [0.0] * h},
        "res_fc1": {"w": _rand_mat(rng, h, h), "b": _rand_vec(rng, h)},
        "res_fc2": {"w": _rand_mat(rng, h, h), "b": _rand_vec(rng, h)},
        "res_norm": {"g": [1.0] * h, "b": [0.0] * h},
        "head_mode": {"w": _rand_mat(rng, 11, h), "b": _rand_vec(rng, 11)},
        "ctrl_fc1": {"w": _rand_mat(rng, h, h + 11), "b": _rand_vec(rng, h)},
        "ctrl_fc2": {"w": _rand_mat(rng, 8, h), "b": _rand_vec(rng, 8)},
        "head_value": {"w": _rand_mat(rng, 1, h), "b": _rand_vec(rng, 1)},
    }
    if encoder == "gru":
        weights["gru"] = {
            "w_ih": _rand_mat(rng, 3 * h, h),
            "w_hh": _rand_mat(rng, 3 * h, h),
            "b_ih": _rand_vec(rng, 3 * h),
            "b_hh": _rand_vec(rng, 3 * h),
        }
    elif encoder == "tcn":
        weights["tcn_conv1"] = {
            "w": [[_rand_vec(rng, 3, 0.25) for _ in range(h)] for _ in range(h)],
            "b": _rand_vec(rng, h),
            "kernel": 3,
        }
        weights["tcn_conv2"] = {
            "w": [[_rand_vec(rng, 3, 0.25) for _ in range(h)] for _ in range(h)],
            "b": _rand_vec(rng, h),
            "kernel": 3,
        }

    window = [[round((rng.random() * 2.0 - 1.0) * 0.5, 4) for _ in range(in_dim)] for _ in range(seq_len)]
    window[-1][20] = 1.0  # openWorld = 1

    # Exact forward
    proj = [[_silu(v) for v in _ln(_lin(row, weights["in_proj"]), weights["in_norm"])] for row in window]
    if encoder == "gru":
        g = weights["gru"]
        st = [0.0] * h
        for x in proj:
            gx = [sum(xi * wi for xi, wi in zip(x, row)) + b for row, b in zip(g["w_ih"], g["b_ih"])]
            gh = [sum(si * wi for si, wi in zip(st, row)) + b for row, b in zip(g["w_hh"], g["b_hh"])]
            nxt = []
            for i in range(h):
                r = _sigmoid(gx[i] + gh[i])
                z = _sigmoid(gx[h + i] + gh[h + i])
                n = math.tanh(gx[2 * h + i] + r * gh[2 * h + i])
                nxt.append((1.0 - z) * n + z * st[i])
            st = nxt
        enc_last = st
    elif encoder == "tcn":
        def conv1d(seq, layer, dil):
            t_len = len(seq)
            pad_l = 2 * dil
            out = [[0.0] * h for _ in range(t_len)]
            for t in range(t_len):
                for oc in range(h):
                    s = layer["b"][oc]
                    for ic in range(h):
                        for k in range(3):
                            src = t - pad_l + k * dil
                            if 0 <= src < t_len:
                                s += layer["w"][oc][ic][k] * seq[src][ic]
                    out[t][oc] = _silu(s)
            return out
        enc_last = conv1d(conv1d(proj, weights["tcn_conv1"], 1), weights["tcn_conv2"], 2)[-1]
    else:
        enc_last = proj[-1]

    r = _lin([_silu(v) for v in _lin(enc_last, weights["res_fc1"])], weights["res_fc2"])
    z = _ln([a + b for a, b in zip(enc_last, r)], weights["res_norm"])
    m_probs = _softmax(_lin(z, weights["head_mode"]))
    m_idx = max(range(11), key=lambda i: m_probs[i])
    ctrl = _lin([_silu(v) for v in _lin(z + m_probs, weights["ctrl_fc1"])], weights["ctrl_fc2"])
    val = _lin(z, weights["head_value"])[0]
    model = {
        "version": f"jev-v9-{encoder}-parity-fixture",
        "encoder": encoder,
        "seq_len": seq_len,
        "state_dim": state_dim,
        "act_dim": act_dim,
        "hidden_dim": h,
        "weights": weights,
    }
    expected = {
        "mode": m_idx,
        "rx": round(math.tanh(ctrl[0]), 6),
        "ly": round(math.tanh(ctrl[1]), 6),
        "lx": round(math.tanh(ctrl[2]), 6),
        "rb": round(_sigmoid(ctrl[3]), 6),
        "a": round(_sigmoid(ctrl[4]), 6),
        "x": round(_sigmoid(ctrl[5]), 6),
        "b": round(_sigmoid(ctrl[6]), 6),
        "rt": round(_sigmoid(ctrl[7]), 6),
        "value": round(val, 6),
    }
    return {"model": model, "window": window, "expected": expected}


def build_and_eval_v5_fixture(seed: int = 321) -> Dict:
    rng = random.Random(seed)
    stack_frames, in_h, in_w = 3, 12, 16
    in_c = stack_frames * 3
    c1, c2, c3, fc_h = 4, 6, 8, 12
    temp = 1.25

    def mk_conv_bn(oc: int, ic: int) -> Dict:
        return {
            "w": [[[_rand_vec(rng, 3, 0.2) for _ in range(3)] for _ in range(ic)] for _ in range(oc)],
            "b": _rand_vec(rng, oc, 0.1),
            "k": 3, "stride": 2, "pad": 1,
            "bn_w": [round(0.8 + rng.random() * 0.4, 4) for _ in range(oc)],
            "bn_b": _rand_vec(rng, oc, 0.1),
            "bn_mean": _rand_vec(rng, oc, 0.1),
            "bn_var": [round(0.5 + rng.random() * 0.5, 4) for _ in range(oc)],
        }

    weights = {
        "conv1": mk_conv_bn(c1, in_c),
        "conv2": mk_conv_bn(c2, c1),
        "conv3": mk_conv_bn(c3, c2),
        "fc": {"w": _rand_mat(rng, fc_h, c3 * 6, 0.2), "b": _rand_vec(rng, fc_h, 0.1)},
        "head_trav": {"w": _rand_mat(rng, 12, fc_h, 0.25), "b": _rand_vec(rng, 12, 0.1)},
        "head_log_var": {"w": _rand_mat(rng, 1, fc_h, 0.25), "b": _rand_vec(rng, 1, 0.1)},
    }
    chw = [round((rng.random() * 2.0 - 1.0), 4) for _ in range(in_c * in_h * in_w)]

    def conv_bn(x: List[float], h: int, w: int, layer: Dict):
        oc, ic = len(layer["b"]), len(layer["w"][0])
        oh = (h + 2 - 3) // 2 + 1
        ow = (w + 2 - 3) // 2 + 1
        out = [0.0] * (oc * oh * ow)
        for o in range(oc):
            scale = layer["bn_w"][o] / math.sqrt(layer["bn_var"][o] + 1e-5)
            shift = layer["bn_b"][o] - layer["bn_mean"][o] * scale
            for oy in range(oh):
                for ox in range(ow):
                    s = layer["b"][o]
                    for i in range(ic):
                        for ky in range(3):
                            iy = oy * 2 - 1 + ky
                            if 0 <= iy < h:
                                for kx in range(3):
                                    ix = ox * 2 - 1 + kx
                                    if 0 <= ix < w:
                                        s += layer["w"][o][i][ky][kx] * x[i * h * w + iy * w + ix]
                    out[o * oh * ow + oy * ow + ox] = _silu(s * scale + shift)
        return out, oh, ow

    h1, h1h, h1w = conv_bn(chw, in_h, in_w, weights["conv1"])
    h2, h2h, h2w = conv_bn(h1, h1h, h1w, weights["conv2"])
    h3, h3h, h3w = conv_bn(h2, h2h, h2w, weights["conv3"])
    pooled = []
    for c in range(c3):
        for oh in range(2):
            hs = (oh * h3h) // 2
            he = ((oh + 1) * h3h + 1) // 2
            for ow in range(3):
                ws = (ow * h3w) // 3
                we = ((ow + 1) * h3w + 2) // 3
                vals = [h3[c * h3h * h3w + ih * h3w + iw] for ih in range(hs, he) for iw in range(ws, we)]
                pooled.append(sum(vals) / max(1, len(vals)))

    fc_act = [_silu(v) for v in _lin(pooled, weights["fc"])]
    trav = [round(_sigmoid(v / temp), 6) for v in _lin(fc_act, weights["head_trav"])]
    unc = round(_softplus(_lin(fc_act, weights["head_log_var"])[0]), 6)
    conf = round(max(0.05, min(0.99, 1.0 / (1.0 + unc))), 6)
    model = {
        "version": "tiny-cnn-v5-parity-fixture",
        "stack_frames": stack_frames,
        "in_w": in_w,
        "in_h": in_h,
        "temperature": temp,
        "weights": weights,
    }
    return {"model": model, "chw": chw, "expected": {"trav12": trav, "uncertainty": unc, "confidence": conf}}


def main() -> None:
    fixtures = {
        "v9_gru": build_and_eval_v9_fixture("gru", 123),
        "v9_tcn": build_and_eval_v9_fixture("tcn", 456),
        "v9_mlp": build_and_eval_v9_fixture("mlp", 789),
        "v5_cnn": build_and_eval_v5_fixture(321),
    }
    dst = Path("app/src/test/resources/parity_v9_v5_fixtures.json")
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_text(json.dumps(fixtures, separators=(",", ":")), encoding="utf8")
    summary = {k: v["expected"] for k, v in fixtures.items()}
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    main()
