#!/usr/bin/env python3
"""V5 frame-stack training with held-out route evaluation."""
from __future__ import annotations

import argparse
import numpy as np
from PIL import Image
from train_jev_v9_temporal import split_groups
from checkpoint import TrainingState, fingerprint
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
    """Multi-frame 2D CNN with 12D traversability + 1D uncertainty head."""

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

    def encode(self, x: torch.Tensor):
        h = F.silu(self.bn1(self.conv1(x)))
        spatial = F.silu(self.bn2(self.conv2(h)))
        h = F.silu(self.bn3(self.conv3(spatial)))
        h = self.pool(h).flatten(1)
        return spatial, F.silu(self.fc(h))

    def forward(self, x: torch.Tensor):
        _, h = self.encode(x)
        trav = torch.sigmoid(self.head_trav(h) / torch.clamp(self.temperature, 0.25, 4.0))
        uncertainty = F.softplus(self.head_log_var(h)).squeeze(-1)
        return trav, uncertainty


class FrameStacks(torch.utils.data.Dataset):
    def __init__(self, rows):
        self.rows = rows

    def __len__(self):
        return len(self.rows)

    def __getitem__(self, i):
        frames, target, hard = self.rows[i]
        stack = []
        for path in frames:
            with Image.open(path) as im:
                rgb = im.convert("RGB").resize((48,28), Image.Resampling.BILINEAR)
                stack.append(torch.from_numpy(np.array(rgb)).permute(2,0,1).float()/127.5-1.)
        return torch.cat(stack), torch.tensor(target,dtype=torch.float32), float(hard)


def read_manifest(path, k):
    groups = {}
    routes = {}
    for i,line in enumerate(path.read_text(encoding="utf-8-sig").splitlines(),1):
        if not line.strip():
            continue
        row = json.loads(line)
        if not isinstance(row, dict) or type(row.get("hard_negative", False)) is not bool:
            raise ValueError(f"line {i}: expected an object and optional boolean hard_negative")
        route = row.get("route")
        frames = row.get("frames", [])
        target = row.get("target12", [])
        if (not isinstance(route, str) or not route.strip() or not isinstance(frames, list)
                or not isinstance(target, list) or len(frames) != k or len(target) != 12
                or not all(isinstance(f, str) and f.strip() for f in frames)):
            raise ValueError(f"line {i}: route, {k} frames and 12 targets required")
        if not all(type(v) in (int,float) and 0<=v<=1 for v in target):
            raise ValueError(f"line {i}: targets must be finite numbers within [0,1]")
        paths = [(path.parent/f).resolve(strict=True) for f in frames]
        if len(set(paths)) != k or not all(f.is_file() for f in paths):
            raise ValueError(f"line {i}: supply {k} distinct frame files")
        for f in paths:
            if routes.setdefault(f,route)!=route:
                raise ValueError(f"line {i}: frame appears in multiple routes")
        groups.setdefault(route,[]).append((paths,target,row.get("hard_negative") is True))
    if not groups:
        raise ValueError("Empty training manifest")
    return groups


@torch.no_grad()
def metrics(model, loader, device):
    model.eval()
    pred, target = [], []
    for x,y,_ in loader:
        pred.append(model(x.to(device))[0].cpu())
        target.append(y)
    p,y = torch.cat(pred), torch.cat(target)
    return {"samples":len(y), "mae":(p-y).abs().mean().item(),
            "mse":(p-y).square().mean().item(),
            "per_channel_mae":(p-y).abs().mean(0).tolist(),
            "sector_hit_pm1":((p[:,:7].argmax(1)-y[:,:7].argmax(1)).abs()<=1).float().mean().item()}


def export_android_v5_json(model: TinyVisualTraversabilityV5, stack_frames: int, path: Path) -> None:
    """Export candidate weights in the exact JSON schema read by Android TinyVisualTraversabilityV5Net.kt."""
    def conv_bn(conv: nn.Conv2d, bn: nn.BatchNorm2d):
        return {
            "w": conv.weight.detach().cpu().tolist(),
            "b": conv.bias.detach().cpu().tolist(),
            "k": conv.kernel_size[0],
            "stride": conv.stride[0],
            "pad": conv.padding[0],
            "bn_w": bn.weight.detach().cpu().tolist(),
            "bn_b": bn.bias.detach().cpu().tolist(),
            "bn_mean": bn.running_mean.detach().cpu().tolist(),
            "bn_var": bn.running_var.detach().cpu().tolist(),
        }
    def lin(layer: nn.Linear):
        return {"w": layer.weight.detach().cpu().tolist(), "b": layer.bias.detach().cpu().tolist()}

    payload = {
        "version": "tiny-cnn-v5-multiframe-candidate",
        "stack_frames": stack_frames,
        "in_w": 48,
        "in_h": 28,
        "temperature": float(model.temperature.detach().cpu().item()),
        "weights": {
            "conv1": conv_bn(model.conv1, model.bn1),
            "conv2": conv_bn(model.conv2, model.bn2),
            "conv3": conv_bn(model.conv3, model.bn3),
            "fc": lin(model.fc),
            "head_trav": lin(model.head_trav),
            "head_log_var": lin(model.head_log_var),
        },
    }
    if hasattr(model, "waypoint_context"):
        payload["version"] = "jev-v5-waypoint-1"
        payload["weights"].update(waypoint_context=lin(model.waypoint_context),
                                  waypoint_spatial=lin(model.waypoint_spatial))
    path.write_text(json.dumps(payload, separators=(",", ":"), allow_nan=False), encoding="utf8")


def main():
    parser = argparse.ArgumentParser(description="Train an offline V5 visual candidate")
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, default=Path("ml/artifacts"))
    parser.add_argument("--stack-frames", type=int, default=3)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--epochs", type=int, default=20)
    parser.add_argument("--resume", type=Path)
    args = parser.parse_args()
    if min(args.stack_frames,args.epochs,args.batch_size)<1:
        parser.error("stack size, epochs and batch size must be positive")
    groups = read_manifest(args.manifest,args.stack_frames)
    split = split_groups(groups, args.seed)
    torch.manual_seed(args.seed)
    folder = args.out_dir/f"v5_{args.seed}"
    if (Path(__file__).resolve().parents[1]/"app").resolve() in folder.resolve().parents:
        parser.error("Use an output path outside the Android app")
    folder.mkdir(parents=True,exist_ok=True)
    loaders = {key: torch.utils.data.DataLoader(
        FrameStacks([row for g in ids for row in groups[g]]), batch_size=args.batch_size,
        shuffle=key=="train") for key,ids in split.items()}
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model = TinyVisualTraversabilityV5(args.stack_frames).to(device)
    model.temperature.requires_grad_(False)
    optimizer = torch.optim.AdamW(model.parameters(),lr=3e-4)
    frames = dict.fromkeys(f for rows in groups.values() for paths, _, _ in rows for f in paths)
    state = TrainingState(folder, args, fingerprint([args.manifest, *frames]), model, optimizer)
    ckpt = folder/"vision.pt"
    for epoch in range(state.epoch+1,args.epochs+1):
        model.train()
        for x,y,hard in loaders["train"]:
            pred,variance = model(x.to(device))
            variance = variance.clamp_min(1e-4)
            err = (pred-y.to(device)).square().mean(1)
            loss = ((err/variance + variance.log())*(1+hard.float().to(device))).mean()
            optimizer.zero_grad(set_to_none=True)
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(),1.,error_if_nonfinite=True)
            optimizer.step()
        score = metrics(model,loaders["val"],device)["mae"]
        print(f"epoch={epoch} val_mae={score:.5f}")
        state.save(epoch, score)
    model.load_state_dict(state.best_weights)
    # Calibrate on validation routes only, then evaluate untouched routes once.
    scores = {}
    for t in (.5,.75,1.,1.25,1.5,2.,3.,4.):
        model.temperature.fill_(t)
        scores[t] = metrics(model,loaders["val"],device)["mse"]
    temperature = min(scores,key=scores.get)
    model.temperature.fill_(temperature)
    report = {"config":state.signature, "epochs":args.epochs, "best_epoch":state.best_epoch, "device":str(device),
              "groups":split, "temperature":temperature, "val_mse":scores,
              "test":metrics(model,loaders["test"],device), "frames":args.stack_frames,
              "input":"oldest to newest, RGB 48x28, CHW, normalized [-1,1]"}
    torch.save(model.state_dict(),ckpt)
    export_android_v5_json(model, args.stack_frames, folder/"vision_android.json")
    example = next(iter(loaders["test"]))[0][:1]
    model = model.cpu().eval()
    export = torch.jit.trace(model,example)
    export.save(str(folder/"vision_ts.pt"))
    torch.testing.assert_close(model(example),torch.jit.load(str(folder/"vision_ts.pt"))(example))
    (folder/"metrics.json").write_text(json.dumps(report,indent=2,allow_nan=False),encoding="utf8")
    print(folder, report["test"])


if __name__ == "__main__":
    main()
