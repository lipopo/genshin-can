"""Route-conditioned V5 image waypoint candidate. Only explicit human labels are targets."""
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

from train_jev_v9_temporal import split_groups
from train_tiny_cnn_v5 import TinyVisualTraversabilityV5, export_android_v5_json


class WaypointNet(TinyVisualTraversabilityV5):
    def __init__(self, stack_frames):
        super().__init__(stack_frames)
        self.waypoint_context = nn.Linear(98, 85)
        self.waypoint_spatial = nn.Linear(48, 1)

    def forward(self, frames, direction):
        spatial, context = self.encode(frames)
        local = self.waypoint_spatial(spatial.flatten(2).transpose(1, 2)).squeeze(-1)
        logits = self.waypoint_context(torch.cat([context, direction], dim=1))
        return torch.cat([logits[:, :84] + local, logits[:, 84:]], dim=1)


def cell(point):
    if point is None:
        return 84
    if not isinstance(point, list) or len(point) != 2 or not all(
            type(v) in (float, int) and math.isfinite(v) and 0 <= v < 1 for v in point):
        raise ValueError("Expected normalized [u,v] or explicit null")
    x, y = int(point[0] * 12), int(point[1] * 7)
    if not (1 <= x <= 10 and 3 <= y <= 5):
        raise ValueError("Point outside the ground cells accepted by Android")
    return y * 12 + x


def load_trace(path, k):
    history, rows = [], {}
    session = previous = None
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        row = json.loads(line)
        session = session or row["session"]
        tick = row["tick"]
        if (not session or row["version"] != 1 or session != row["session"] or
                type(tick) is not int or (previous and previous["tick"] >= tick)):
            raise ValueError("Expected one chronological waypoint session per file")
        if (previous is None or previous["tick"] + 1 != tick or previous["outcome"] != "applied"
                or not 0 < row["mono_ms"] - previous["mono_ms"] <= 2000):
            history.clear()
        rgb = np.frombuffer(base64.b64decode(row["rgb48x28"], validate=True), dtype=np.uint8)
        history.append(rgb.reshape(28, 48, 3))
        history = history[-k:]
        rows[tick] = (row, [history[0]] * (k - len(history)) + history)
        previous = row
    return rows


def read_labels(path, k):
    traces, sessions, groups = {}, {}, {}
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
        groups.setdefault(route, []).append((torch.from_numpy(chw).float() / 127.5 - 1,
                                             angle, cell(label["point"])))
    return groups


@torch.no_grad()
def evaluate(net, loader, device):
    net.eval()
    n = correct = rejected = missed_rejections = 0
    for frames, direction, y in loader:
        pred = net(frames.to(device), direction.to(device)).argmax(1).cpu()
        correct += int((pred == y).sum())
        rejected += int((y == 84).sum())
        missed_rejections += int(((y == 84) & (pred != 84)).sum())
        n += len(y)
    return dict(n=n, top1=correct / n, no_point=rejected, missed_no_point=missed_rejections)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--labels", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--backbone", type=Path, help="Optional V5 vision.pt with matching frame count")
    parser.add_argument("--stack-frames", type=int, default=3, choices=range(1, 9))
    parser.add_argument("--epochs", type=int, default=20)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()
    if args.epochs < 1 or (Path(__file__).resolve().parents[1] / "app") in args.out_dir.resolve().parents:
        parser.error("Use positive epochs and a candidate directory outside app")
    torch.manual_seed(args.seed)
    groups = read_labels(args.labels, args.stack_frames)
    split = split_groups(groups, args.seed)
    rows = {key: [s for route in routes for s in groups[route]] for key, routes in split.items()}
    if {y == 84 for _, _, y in rows["train"]} != {False, True}:
        parser.error("Training routes require both reachable and no-point examples")
    loaders = {key: DataLoader(values, batch_size=32, shuffle=key == "train") for key, values in rows.items()}
    net = WaypointNet(args.stack_frames)
    if args.backbone:
        backbone = TinyVisualTraversabilityV5(args.stack_frames)
        backbone.load_state_dict(torch.load(args.backbone, map_location="cpu", weights_only=True))
        net.load_state_dict(backbone.state_dict(), strict=False)
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    net.to(device)
    optim = torch.optim.AdamW(net.parameters(), lr=3e-4)
    best = -1
    for epoch in range(args.epochs):
        net.train()
        for frames, direction, y in loaders["train"]:
            loss = nn.functional.cross_entropy(net(frames.to(device), direction.to(device)), y.to(device))
            optim.zero_grad(set_to_none=True)
            loss.backward()
            nn.utils.clip_grad_norm_(net.parameters(), 1., error_if_nonfinite=True)
            optim.step()
        score = evaluate(net, loaders["val"], device)["top1"]
        if score > best:
            best, weights, best_epoch = score, copy.deepcopy(net.state_dict()), epoch + 1
    net.load_state_dict(weights)
    report = dict(groups=split, best_epoch=best_epoch, val_top1=best, test=evaluate(net, loaders["test"], device))
    folder = args.out_dir
    folder.mkdir(parents=True, exist_ok=True)
    export_android_v5_json(net, args.stack_frames, folder / "jev_waypoint_v5.json")
    # Device-free parity probe. This deterministic pattern contains no gameplay data.
    x = torch.arange(3 * args.stack_frames * 28 * 48).remainder(256).reshape(1, -1, 28, 48).float()
    with torch.no_grad():
        probs = net.cpu().eval()(x / 127.5 - 1, torch.tensor([[math.sin(.4), math.cos(.4)]]))
    (folder / "waypoint_parity.txt").write_text(" ".join(map(str, probs.softmax(1)[0].tolist())), encoding="utf8")
    (folder / "metrics.json").write_text(json.dumps(report, indent=2), encoding="utf8")
    print(report)


if __name__ == "__main__":
    main()
