"""Route-conditioned V5 image waypoint trainer with checkpointing, ablations & Android export.

Only explicit human labels are targets. Supports:
- Single point (`"point": [u, v]`), explicit no-safe-waypoint (`"point": null`),
  and optional multi-candidate reachable set (`"points": [[u1, v1], ...]`).
- Ablations: `full` (spatial + direction), `no_direction`, `no_spatial`, `calibrated` (val temperature scaling),
  plus configurable `--stack-frames` (1..8) and `--in-w/--in-h` resolution candidates.
- Resumable `latest.pt` epoch checkpoints (`checkpoint.TrainingState`) and best `waypoint.pt`.
- Exact Android export (`jev_waypoint_v5.json`) + deterministic 85-prob parity probe (`waypoint_parity.txt`).
"""
from __future__ import annotations

import argparse
import base64
import copy
import json
import math
from pathlib import Path

import numpy as np
import torch
from torch import nn
from torch.utils.data import DataLoader

from checkpoint import TrainingState, fingerprint
from train_jev_v9_temporal import split_groups
from train_tiny_cnn_v5 import TinyVisualTraversabilityV5, export_android_v5_json

GRID_W = 12
GRID_H = 7
NUM_CELLS = GRID_W * GRID_H  # 84
NO_POINT_CLASS = NUM_CELLS   # 84


class WaypointNet(TinyVisualTraversabilityV5):
    def __init__(
        self,
        stack_frames: int = 3,
        use_direction: bool = True,
        use_spatial: bool = True,
        in_w: int = 48,
        in_h: int = 28,
    ):
        super().__init__(stack_frames)
        self.use_direction = use_direction
        self.use_spatial = use_spatial
        self.in_w = in_w
        self.in_h = in_h
        self.waypoint_context = nn.Linear(98, 85)
        self.waypoint_spatial = nn.Linear(48, 1)
        if not use_spatial:
            nn.init.zeros_(self.waypoint_spatial.weight)
            nn.init.zeros_(self.waypoint_spatial.bias)
            self.waypoint_spatial.requires_grad_(False)

    def forward(self, frames: torch.Tensor, direction: torch.Tensor) -> torch.Tensor:
        spatial, context = self.encode(frames)
        dir_in = direction if self.use_direction else torch.zeros_like(direction)
        logits = self.waypoint_context(torch.cat([context, dir_in], dim=1))
        if self.use_spatial:
            if spatial.shape[-2:] != (GRID_H, GRID_W):
                spatial = nn.functional.adaptive_avg_pool2d(spatial, (GRID_H, GRID_W))
            local = self.waypoint_spatial(spatial.flatten(2).transpose(1, 2)).squeeze(-1)
            return torch.cat([logits[:, :NUM_CELLS] + local, logits[:, NUM_CELLS:]], dim=1)
        return logits


def cell(point) -> int:
    if point is None:
        return NO_POINT_CLASS
    if not isinstance(point, list) or len(point) != 2 or not all(
        type(v) in (float, int) and math.isfinite(v) and 0 <= v < 1 for v in point
    ):
        raise ValueError("Expected normalized [u,v] or explicit null")
    x, y = int(point[0] * GRID_W), int(point[1] * GRID_H)
    if not (1 <= x <= 10 and 3 <= y <= 5):
        raise ValueError("Point outside the ground cells accepted by Android")
    return y * GRID_W + x


def target_distribution(label: dict) -> tuple[int, np.ndarray]:
    """Build primary class id + 85-dim target distribution supporting single or multi-candidate labels."""
    dist = np.zeros(85, dtype=np.float32)
    points = label.get("points")
    if points is not None:
        if not isinstance(points, list) or not points:
            raise ValueError("points must be a non-empty list of [u,v] coordinates")
        cells = [cell(pt) for pt in points]
        if any(c == NO_POINT_CLASS for c in cells):
            raise ValueError("points cannot contain null")
        unique_cells = list(dict.fromkeys(cells))
        for c in unique_cells:
            dist[c] = 1.0 / len(unique_cells)
        return unique_cells[0], dist
    primary = cell(label["point"])
    dist[primary] = 1.0
    return primary, dist


def cell_center_uv(idx: int) -> tuple[float, float]:
    return (idx % GRID_W + 0.5) / GRID_W, (idx // GRID_W + 0.5) / GRID_H


def load_trace(path: Path, k: int) -> dict[int, tuple[dict, list[np.ndarray]]]:
    history: list[np.ndarray] = []
    rows: dict[int, tuple[dict, list[np.ndarray]]] = {}
    session = previous = None
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        if not line.strip():
            continue
        row = json.loads(line)
        session = session or row["session"]
        tick = row["tick"]
        if (
            not session
            or row["version"] != 1
            or session != row["session"]
            or type(tick) is not int
            or (previous and previous["tick"] >= tick)
        ):
            raise ValueError("Expected one chronological waypoint session per file")
        if (
            previous is None
            or previous["tick"] + 1 != tick
            or previous["outcome"] != "applied"
            or not 0 < row["mono_ms"] - previous["mono_ms"] <= 2000
        ):
            history.clear()
        rgb = np.frombuffer(base64.b64decode(row["rgb48x28"], validate=True), dtype=np.uint8)
        history.append(rgb.reshape(28, 48, 3))
        history = history[-k:]
        rows[tick] = (row, [history[0]] * (k - len(history)) + history)
        previous = row
    return rows


def read_labels(
    path: Path,
    k: int,
    in_w: int = 48,
    in_h: int = 28,
    return_distributions: bool = False,
):
    traces: dict[Path, dict[int, tuple[dict, list[np.ndarray]]]] = {}
    sessions: dict[str, str] = {}
    groups: dict[str, list] = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        if not line.strip():
            continue
        label = json.loads(line)
        route = label["route"]
        if not isinstance(route, str) or not route.strip():
            raise ValueError("Each label needs an independent route group")
        trace = (path.parent / label["trace"]).resolve(strict=True)
        if trace not in traces:
            traces[trace] = load_trace(trace, k)
        row, stack = traces[trace][label["tick"]]
        if sessions.setdefault(row["session"], route) != route:
            raise ValueError("One session cannot appear in multiple route groups")
        delta = label.get("route_rad", row["route_rad"]) - row["heading_rad"]
        if not math.isfinite(delta):
            raise ValueError("Invalid bearing")
        angle = torch.tensor([math.sin(delta), math.cos(delta)], dtype=torch.float32)
        chw = np.concatenate([x.transpose(2, 0, 1) for x in stack], axis=0)
        tensor = torch.from_numpy(chw).float() / 127.5 - 1.0
        if (in_w, in_h) != (48, 28):
            tensor = nn.functional.interpolate(
                tensor.unsqueeze(0), size=(in_h, in_w), mode="bilinear", align_corners=False
            ).squeeze(0)
        primary, dist = target_distribution(label)
        if return_distributions:
            groups.setdefault(route, []).append((tensor, angle, primary, torch.from_numpy(dist)))
        else:
            groups.setdefault(route, []).append((tensor, angle, primary))
    return groups


def _soft_cross_entropy(logits: torch.Tensor, target_dist: torch.Tensor, no_point_weight: float = 1.0) -> torch.Tensor:
    log_probs = nn.functional.log_softmax(logits, dim=1)
    per_sample = -(target_dist * log_probs).sum(dim=1)
    if no_point_weight != 1.0:
        weights = torch.where(target_dist[:, NO_POINT_CLASS] > 0.5, no_point_weight, 1.0)
        return (per_sample * weights).mean()
    return per_sample.mean()


@torch.no_grad()
def evaluate(net: WaypointNet, loader: DataLoader, device: torch.device, temperature: float = 1.0) -> dict:
    net.eval()
    n = top1_hits = top3_hits = no_point_total = no_point_hits = missed_no_point = false_no_point = 0
    valid_point_count = 0
    coord_err_sum = 0.0
    loss_sum = 0.0
    for batch in loader:
        frames, direction, y = batch[0].to(device), batch[1].to(device), batch[2].to(device)
        dist = batch[3].to(device) if len(batch) > 3 else None
        logits = net(frames, direction) / temperature
        if dist is not None:
            loss_sum += float(_soft_cross_entropy(logits, dist).item()) * len(y)
        else:
            loss_sum += float(nn.functional.cross_entropy(logits, y).item()) * len(y)
        pred_top3 = logits.topk(3, dim=1).indices.cpu()
        pred1 = pred_top3[:, 0]
        y_cpu = y.cpu()
        for i in range(len(y_cpu)):
            yi = int(y_cpu[i])
            p1 = int(pred1[i])
            p3 = pred_top3[i].tolist()
            if dist is not None and yi != NO_POINT_CLASS:
                valid_set = set(torch.nonzero(dist[i, :NUM_CELLS] > 0).squeeze(-1).cpu().tolist())
                if p1 in valid_set:
                    top1_hits += 1
                if any(c in valid_set for c in p3):
                    top3_hits += 1
            else:
                if p1 == yi:
                    top1_hits += 1
                if yi in p3:
                    top3_hits += 1
            if yi == NO_POINT_CLASS:
                no_point_total += 1
                if p1 == NO_POINT_CLASS:
                    no_point_hits += 1
                else:
                    missed_no_point += 1
            else:
                valid_point_count += 1
                if p1 == NO_POINT_CLASS:
                    false_no_point += 1
                    coord_err_sum += 0.5
                else:
                    pu, pv = cell_center_uv(p1)
                    yu, yv = cell_center_uv(yi)
                    coord_err_sum += math.hypot(pu - yu, pv - yv)
        n += len(y_cpu)
    no_point_pred_total = no_point_hits + false_no_point
    return {
        "n": n,
        "loss": loss_sum / max(1, n),
        "top1": top1_hits / max(1, n),
        "top3": top3_hits / max(1, n),
        "mean_coord_err": coord_err_sum / max(1, valid_point_count) if valid_point_count else None,
        "no_point": no_point_total,
        "no_point_recall": no_point_hits / no_point_total if no_point_total else None,
        "no_point_precision": no_point_hits / no_point_pred_total if no_point_pred_total else None,
        "missed_no_point": missed_no_point,
        "danger_forward_rate": missed_no_point / no_point_total if no_point_total else None,
    }


def calibrate_temperature(net: WaypointNet, val_loader: DataLoader, device: torch.device) -> float:
    candidates = (0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 2.5, 3.0)
    best_t, best_loss = 1.0, float("inf")
    for t in candidates:
        loss = evaluate(net, val_loader, device, temperature=t)["loss"]
        if loss < best_loss:
            best_t, best_loss = t, loss
    return best_t


def apply_temperature_to_waypoint_heads(net: WaypointNet, temperature: float) -> None:
    """Fold softmax temperature directly into linear waypoint heads so Android schema stays identical."""
    if abs(temperature - 1.0) < 1e-6:
        return
    with torch.no_grad():
        net.waypoint_context.weight.div_(temperature)
        net.waypoint_context.bias.div_(temperature)
        if net.use_spatial:
            net.waypoint_spatial.weight.div_(temperature)
            net.waypoint_spatial.bias.div_(temperature)


def _android_mask_bool(h: int, w: int, device: torch.device) -> torch.Tensor:
    """Exact boolean mask matching Android WaypointSession.maskedFrame() (True = masked black)."""
    ys = torch.arange(h, device=device).float() * (28.0 / h)
    xs = torch.arange(w, device=device).float() * (48.0 / w)
    yy, xx = torch.meshgrid(ys, xs, indexing="ij")
    return (yy < 4) | (yy >= 23) | (xx >= 40) | (xx < 5) | ((xx < 15) & (yy < 12))


def augment_waypoint_batch(
    frames: torch.Tensor,
    direction: torch.Tensor,
    dist: torch.Tensor,
    do_augment: bool = True,
    spatial_smooth: float = 0.0,
) -> tuple[torch.Tensor, torch.Tensor, torch.Tensor]:
    """Physically faithful training-only augmentation:
    1. Mask-preserving horizontal mirror flip (flips sin(delta) and mirrors col -> 11 - col).
    2. Genshin time-of-day color temperature / white-balance & brightness jitter (day/sunset/night).
    3. Optional horizontal spatial smoothing across adjacent valid road cells (never smears no_point).
    """
    b, c_all, h, w = frames.shape
    device = frames.device
    frames = frames.clone()
    direction = direction.clone()
    dist = dist.clone()

    if do_augment:
        mask = _android_mask_bool(h, w, device)  # [H, W]

        # 1. Horizontal mirror flip (p=0.5 per sample)
        flip_flags = torch.rand(b, device=device) < 0.5
        if flip_flags.any():
            idx = torch.nonzero(flip_flags, as_tuple=False).squeeze(-1)
            frames[idx] = torch.flip(frames[idx], dims=[-1])
            direction[idx, 0] = -direction[idx, 0]  # sin(-delta) = -sin(delta)
            grid = dist[idx, :NUM_CELLS].reshape(-1, GRID_H, GRID_W)
            dist[idx, :NUM_CELLS] = torch.flip(grid, dims=[-1]).reshape(-1, NUM_CELLS)

        # 2. Time-of-day RGB color temperature + brightness jitter (uniform across stacked frames of each sample)
        k_frames = c_all // 3
        f01 = (frames + 1.0) * 0.5
        rgb_gain = torch.empty((b, 3, 1, 1), device=device).uniform_(0.78, 1.24)
        temp_shift = torch.empty((b, 1, 1, 1), device=device).uniform_(-0.14, 0.14)
        rgb_gain[:, 0:1] = (rgb_gain[:, 0:1] + temp_shift).clamp(0.68, 1.35)
        rgb_gain[:, 2:3] = (rgb_gain[:, 2:3] - temp_shift).clamp(0.68, 1.35)
        bright = torch.empty((b, 1, 1, 1), device=device).uniform_(-0.12, 0.12)
        gain_rep = rgb_gain.repeat(1, k_frames, 1, 1)
        f01 = (f01 * gain_rep + bright).clamp(0.0, 1.0)
        frames = f01 * 2.0 - 1.0
        frames[:, :, mask] = -1.0

    # 3. Optional horizontal spatial smoothing for reachable labels (col 1..10, row 3..5)
    if spatial_smooth > 0.0:
        eps = min(0.30, max(0.0, float(spatial_smooth)))
        reachable = dist[:, NO_POINT_CLASS] < 0.5
        if reachable.any():
            r_idx = torch.nonzero(reachable, as_tuple=False).squeeze(-1)
            g = dist[r_idx, :NUM_CELLS].reshape(-1, GRID_H, GRID_W)
            smooth = g * (1.0 - eps)
            # Spread eps/2 to col-1 (valid col >= 1) and col+1 (valid col <= 10)
            smooth[:, 3:6, 1:10] += (eps * 0.5) * g[:, 3:6, 2:11]
            smooth[:, 3:6, 2:11] += (eps * 0.5) * g[:, 3:6, 1:10]
            # Renormalize strictly to sum to 1.0
            smooth = smooth / smooth.sum(dim=(1, 2), keepdim=True).clamp(min=1e-6)
            dist[r_idx, :NUM_CELLS] = smooth.reshape(-1, NUM_CELLS)

    return frames, direction, dist


def main():
    parser = argparse.ArgumentParser(description="Train route-conditioned V5 visual waypoint model")
    parser.add_argument("--labels", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--backbone", type=Path, help="Optional V5 vision.pt with matching frame count")
    parser.add_argument("--stack-frames", type=int, default=3, choices=range(1, 9))
    parser.add_argument("--epochs", type=int, default=20)
    parser.add_argument("--batch-size", type=int, default=32)
    parser.add_argument("--lr", type=float, default=3e-4)
    parser.add_argument("--no-point-weight", type=float, default=1.0,
                        help="Upweight no-safe-waypoint loss to reduce dangerous forward predictions")
    parser.add_argument("--ablation", choices=("full", "no_direction", "no_spatial", "calibrated"), default="full")
    parser.add_argument("--in-w", type=int, default=48)
    parser.add_argument("--in-h", type=int, default=28)
    parser.add_argument("--augment", action="store_true",
                        help="Enable training-only horizontal mirror flip & Genshin day/sunset/night color jitter")
    parser.add_argument("--spatial-smooth", type=float, default=0.0,
                        help="Horizontal adjacent-cell label smoothing for reachable targets (e.g. 0.15)")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--resume", type=Path, help="Resume from latest.pt checkpoint")
    args = parser.parse_args()
    if min(args.epochs, args.batch_size, args.in_w, args.in_h) < 1 or (
        Path(__file__).resolve().parents[1] / "app"
    ) in args.out_dir.resolve().parents:
        parser.error("Use positive sizes/epochs and a candidate directory outside app")

    torch.manual_seed(args.seed)
    np.random.seed(args.seed)

    groups = read_labels(args.labels, args.stack_frames, args.in_w, args.in_h, return_distributions=True)
    split = split_groups(groups, args.seed)
    rows = {key: [s for route in routes for s in groups[route]] for key, routes in split.items()}
    if {y == NO_POINT_CLASS for _, _, y, _ in rows["train"]} != {False, True}:
        parser.error("Training routes require both reachable and no-point examples")

    loaders = {
        key: DataLoader(values, batch_size=args.batch_size, shuffle=key == "train")
        for key, values in rows.items()
    }
    use_direction = args.ablation != "no_direction"
    use_spatial = args.ablation != "no_spatial"
    net = WaypointNet(
        stack_frames=args.stack_frames,
        use_direction=use_direction,
        use_spatial=use_spatial,
        in_w=args.in_w,
        in_h=args.in_h,
    )
    if args.backbone and not args.resume:
        backbone = TinyVisualTraversabilityV5(args.stack_frames)
        backbone.load_state_dict(torch.load(args.backbone, map_location="cpu", weights_only=True))
        net.load_state_dict(backbone.state_dict(), strict=False)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    net.to(device)
    optim = torch.optim.AdamW(filter(lambda p: p.requires_grad, net.parameters()), lr=args.lr)

    # Collect exact trace paths for checkpoint dataset fingerprint
    trace_paths = sorted({
        (args.labels.parent / json.loads(line)["trace"]).resolve(strict=True)
        for line in args.labels.read_text(encoding="utf-8-sig").splitlines()
        if line.strip()
    })
    folder = args.out_dir
    folder.mkdir(parents=True, exist_ok=True)
    state = TrainingState(folder, args, fingerprint([args.labels, *trace_paths]), net, optim)

    history = []
    for epoch in range(state.epoch + 1, args.epochs + 1):
        net.train()
        train_loss_sum = 0.0
        train_n = 0
        for frames, direction, _, dist in loaders["train"]:
            frames_b, dir_b, dist_b = frames.to(device), direction.to(device), dist.to(device)
            if args.augment or args.spatial_smooth > 0.0:
                frames_b, dir_b, dist_b = augment_waypoint_batch(
                    frames_b, dir_b, dist_b, do_augment=args.augment, spatial_smooth=args.spatial_smooth
                )
            logits = net(frames_b, dir_b)
            loss = _soft_cross_entropy(logits, dist_b, no_point_weight=args.no_point_weight)
            optim.zero_grad(set_to_none=True)
            loss.backward()
            nn.utils.clip_grad_norm_(net.parameters(), 1.0, error_if_nonfinite=True)
            optim.step()
            train_loss_sum += float(loss.item()) * len(frames)
            train_n += len(frames)
        val_m = evaluate(net, loaders["val"], device)
        # TrainingState minimizes score -> use composite (1 - top1) + 0.1 * val_loss
        score = (1.0 - val_m["top1"]) + 0.1 * val_m["loss"]
        state.save(epoch, score)
        rec = {
            "epoch": epoch,
            "train_loss": round(train_loss_sum / max(1, train_n), 5),
            "val_loss": round(val_m["loss"], 5),
            "val_top1": round(val_m["top1"], 4),
            "val_top3": round(val_m["top3"], 4),
            "val_no_point_recall": val_m["no_point_recall"],
        }
        history.append(rec)
        print(
            f"epoch={epoch}/{args.epochs} train_loss={rec['train_loss']:.4f} "
            f"val_loss={rec['val_loss']:.4f} val_top1={rec['val_top1']:.4f} val_top3={rec['val_top3']:.4f}",
            flush=True,
        )

    net.load_state_dict(state.best_weights)
    if not use_direction:
        with torch.no_grad():
            net.waypoint_context.weight[:, 96:].zero_()

    temperature = 1.0
    if args.ablation == "calibrated":
        temperature = calibrate_temperature(net, loaders["val"], device)
        apply_temperature_to_waypoint_heads(net, temperature)

    val_final = evaluate(net, loaders["val"], device)
    test_final = evaluate(net, loaders["test"], device)
    torch.save(net.state_dict(), folder / "waypoint.pt")

    android_compatible = (args.in_w, args.in_h) == (48, 28)
    if android_compatible:
        export_android_v5_json(net, args.stack_frames, folder / "jev_waypoint_v5.json")
        # Device-free parity probe. This deterministic pattern contains no gameplay data.
        x = torch.arange(3 * args.stack_frames * 28 * 48).remainder(256).reshape(1, -1, 28, 48).float()
        with torch.no_grad():
            probs = net.cpu().eval()(x / 127.5 - 1, torch.tensor([[math.sin(0.4), math.cos(0.4)]]))
        (folder / "waypoint_parity.txt").write_text(
            " ".join(map(str, probs.softmax(1)[0].tolist())), encoding="utf8"
        )

    report = {
        "config": state.signature,
        "ablation": args.ablation,
        "stack_frames": args.stack_frames,
        "input_size": [args.in_w, args.in_h],
        "android_compatible": android_compatible,
        "device": str(device),
        "epochs": args.epochs,
        "best_epoch": state.best_epoch,
        "temperature": temperature,
        "groups": split,
        "counts": {k: len(v) for k, v in rows.items()},
        "val_top1": val_final["top1"],
        "val": val_final,
        "test": test_final,
        "history": history,
    }
    (folder / "metrics.json").write_text(json.dumps(report, indent=2, allow_nan=False), encoding="utf8")
    print(json.dumps({"best_epoch": state.best_epoch, "val": val_final, "test": test_final}, ensure_ascii=False))


if __name__ == "__main__":
    main()
