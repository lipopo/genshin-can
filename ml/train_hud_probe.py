"""Touch perception experiment, not an executable action policy."""
import argparse
import json
from pathlib import Path

import numpy as np
import torch
from torch import nn
import torch.nn.functional as F


HEADS = {"hero": ["vesna", "voyanisha", "anastasia", "odetta"],
         "skill": ["base", "cooldown", "follow", "empty"], "qi": ["0", "1", "2", "3"]}


def load_data(path):
    with np.load(path, allow_pickle=False) as z:
        x, y, clips, ms = (z[k] for k in ("x", "y", "clip", "ms"))
    n = len(x)
    if x.shape != (n, 702) or y.shape != (n, 3) or clips.shape != (n,) or ms.shape != (n,):
        raise ValueError("Wrong touch feature schema")
    if not np.isfinite(x).all() or any(a.dtype.kind not in "iu" for a in (y, clips, ms)):
        raise ValueError("Invalid features or labels")
    if set(clips) != set(range(4)) or len(set(zip(clips, ms))) != n:
        raise ValueError("Expected four clips with unique timestamps")
    if (y < -1).any() or (y > 3).any() or (y[:, 0] < 0).any():
        raise ValueError("Invalid target")
    return x, y, clips, ms


class Probe(nn.Module):
    def __init__(self):
        super().__init__()
        self.shared = nn.Sequential(nn.Linear(702, 48), nn.SiLU(), nn.Dropout(.15))
        self.out = nn.Linear(48 + 12, 12)

    def forward(self, x):
        joint = torch.cat([self.shared(x), x[:, -12:]], dim=1)
        return self.out(joint).reshape(-1, 3, 4)


def fit(x, y, epochs, seed):
    torch.manual_seed(seed)
    mean = x.mean(0)
    std = x.std(0, unbiased=False).clamp_min(.12)
    model = Probe()
    opt = torch.optim.AdamW(model.parameters(), lr=.004)
    counts = torch.stack([torch.bincount(t[t >= 0], minlength=4) for t in y.T])
    if (counts.sum(1) == 0).any():
        raise ValueError("Missing supervised head")
    weights = counts.clamp_min(1).float().rsqrt()
    for _ in range(epochs):
        out = model(((x-mean)/std).clamp(-5, 5))
        loss = sum(F.cross_entropy(out[:, j], y[:, j], weight=weights[j], ignore_index=-1)
                   for j in range(3))
        opt.zero_grad()
        loss.backward()
        opt.step()
    return model.eval(), mean, std


def score(pred, truth):
    out = {}
    for i, key in enumerate(HEADS):
        mask = truth[:, i] >= 0
        mat = np.zeros((4, 4), dtype=int)
        np.add.at(mat, (truth[mask, i], pred[mask, i]), 1)
        t = mat.sum(1)
        out[key] = {"n": int(t.sum()), "correct": int(mat.trace()),
                    "acc": round(float(mat.trace()/t.sum()), 4) if t.sum() else None,
                    "balanced_acc": round(float((mat.diagonal()[t>0]/t[t>0]).mean()), 4) if t.sum() else None,
                    "confusion": mat.tolist()}
    return out


def train(data, directory, epochs=60, seed=42):
    if epochs < 1:
        raise ValueError("Need positive epochs")
    torch.set_num_threads(2)
    raw, labels, clips, ms = load_data(data)
    x = torch.tensor(raw, dtype=torch.float32)
    y = torch.tensor(labels, dtype=torch.long)
    pred = np.full_like(labels, -1)
    report = {"schema": "touch_hud_v1", "seed": seed, "epochs": epochs,
              "labels": HEADS, "folds": {}, "n": len(x)}
    # B, C and D share one boss encounter. Never random-split neighbouring frames.
    for name, test in (("field_A", clips == 0), ("boss_BCD", clips != 0)):
        model, mean, std = fit(x[~test], y[~test], epochs, seed)
        with torch.no_grad():
            pred[test] = model(((x[test]-mean)/std).clamp(-5, 5)).argmax(2).numpy()
        report["folds"][name] = score(pred[test], labels[test])
    report["pooled"] = score(pred, labels)
    qi = labels[:, 2] >= 0
    # Conditional baseline only when the diamonds are actually visible.
    dots = (raw[qi, -8::3] > .65).sum(1)
    report["visible_dot_baseline"] = {"n": int(qi.sum()), "correct": int((dots == labels[qi, 2]).sum())}
    report["errors"] = [dict(clip="ABCD"[clip], ms=int(t), target=a.tolist(), pred=b.tolist())
                        for clip, t, a, b in zip(clips, ms, labels, pred) if ((a >= 0) & (a != b)).any()]
    directory.mkdir(exist_ok=True, parents=True)
    # Refit for offline replay only. All reported metrics above are out of fold.
    model, mean, std = fit(x, y, epochs, seed)
    torch.save({"schema": report["schema"], "state": model.state_dict(), "mean": mean,
                "std": std, "labels": HEADS}, directory / "latest.pt")
    (directory / "metrics.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps(report["pooled"]))


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--data", type=Path, required=True)
    p.add_argument("--out-dir", type=Path, required=True)
    p.add_argument("--epochs", type=int, default=60)
    p.add_argument("--seed", type=int, default=42)
    args = p.parse_args()
    train(args.data, args.out_dir, args.epochs, args.seed)
