"""Train offline V9 candidates. This file never installs a model on Android."""
import argparse
import copy
import json
import random
from pathlib import Path

import numpy as np
import torch
import torch.nn.functional as F
from torch import nn
from torch.utils.data import DataLoader, Dataset

from data_validator import stalled_targets, validate_and_slice
from checkpoint import TrainingState, fingerprint

BUTTON_BITS = (128, 1, 8, 2)  # RB, A, X, B. RT is the last binary channel.
AXES = ("rx", "ly", "lx")
ACT_DIM = 8
VISUAL_GOAL_DIM = 10
VISUAL_GOAL_FIELDS = (
    "routeBearingSin",
    "routeBearingCos",
    "waypointX",
    "waypointY",
    "waypointConfidence",
    "waypointRisk",
    "waypointWidth",
    "waypointAge",
    "waypointValid",
    "goalVisible",
)
LABELS = ("RB", "A", "X", "B", "RT")


def visual_goal_vector(row: dict) -> list[float]:
    """Extract 10D visual-goal features with explicit validity masks; never fabricate missing fields."""
    vg = row.get("visual_goal")
    if isinstance(vg, list) and len(vg) == VISUAL_GOAL_DIM:
        return [float(x) for x in vg]
    if isinstance(vg, dict):
        return [float(vg.get(k, 0.0)) for k in VISUAL_GOAL_FIELDS]
    # No real visual waypoint observed on this replay row -> zero vector with valid=0, goalVisible=0
    return [0.0] * VISUAL_GOAL_DIM


def split_groups(groups, seed):
    groups = sorted(set(groups))
    if len(groups) < 3:
        raise ValueError("Need at least 3 independent groups for train/validation/test")
    random.Random(seed).shuffle(groups)
    k = max(1, round(0.15 * len(groups)))
    return {"train": groups[2*k:], "val": groups[:k], "test": groups[k:2*k]}


def action(row):
    return [row[k] for k in AXES] + [float(bool(row["mask"] & bit)) for bit in BUTTON_BITS] + [float(row.get("rt", 0.) >= .5)]


class EpisodeWindowDataset(Dataset):
    """Inputs at t use executed actions only up to t-1. Windows reset at each cut."""

    def __init__(self, episodes, seq_len, gamma, require_terminal=False, include_visual_goal=False):
        self.include_visual_goal = include_visual_goal
        self.samples = []
        for ep in episodes:
            if require_terminal and not ep[-1]["terminated"]:
                continue  # no Monte Carlo return for an unfinished episode
            inputs = np.zeros((len(ep)+1, 64+ACT_DIM), dtype=np.float32)
            vgoals = np.zeros((len(ep)+1, VISUAL_GOAL_DIM), dtype=np.float32)
            discounted = 0.
            suppressed = stalled_targets(ep)
            for i in range(len(ep)-1, -1, -1):
                row = ep[i]
                inputs[i,:64] = row["s"]
                inputs[i+1,64:] = action(row)
                vgoals[i] = visual_goal_vector(row)
                discounted = row["r"] + gamma*discounted
                if i in suppressed:
                    continue  # Preserve the transition in history, never imitate a sustained failure.
                # A rule can change the movement without supplying a matching mode label.
                mode = row.get("exec_mode", -1 if row.get("overridden") else row["m"])
                self.samples.append((inputs, vgoals, i, mode, row["r"], float(row["terminated"]), discounted,
                                     float("rt" in row)))
            inputs[-1,:64] = ep[-1]["s2"]
        self.seq_len = seq_len

    def __len__(self):
        return len(self.samples)

    def __getitem__(self, i):
        inputs, vgoals, t, mode, reward, terminal, ret, rt_known = self.samples[i]
        window = np.zeros((self.seq_len+1, inputs.shape[1]), dtype=np.float32)
        frames = inputs[max(0,t-self.seq_len+1):t+2]
        window[-len(frames):] = frames
        base = (torch.from_numpy(window), torch.tensor(mode), torch.from_numpy(inputs[t+1,64:]),
                torch.tensor([reward, terminal, ret, rt_known], dtype=torch.float32))
        if not self.include_visual_goal:
            return base
        vwin = np.zeros((self.seq_len+1, VISUAL_GOAL_DIM), dtype=np.float32)
        vframes = vgoals[max(0,t-self.seq_len+1):t+2]
        vwin[-len(vframes):] = vframes
        return (*base, torch.from_numpy(vwin))


class JevV9TemporalNet(nn.Module):
    def __init__(self, hidden_dim=192, encoder="gru", use_visual_goal=False):
        super().__init__()
        self.kind = encoder
        self.use_visual_goal = use_visual_goal
        self.input = nn.Sequential(nn.Linear(64+ACT_DIM, hidden_dim), nn.LayerNorm(hidden_dim), nn.SiLU())
        if use_visual_goal:
            # Zero-initialized linear residual injected before temporal encoder:
            # x_t = base_t + enabled_t * W_visual(goal_features_10_t)
            self.visual_proj = nn.Linear(VISUAL_GOAL_DIM, hidden_dim)
            nn.init.zeros_(self.visual_proj.weight)
            nn.init.zeros_(self.visual_proj.bias)
        else:
            self.visual_proj = None
        if encoder == "gru":
            self.temporal = nn.GRU(hidden_dim, hidden_dim, batch_first=True)
        elif encoder == "tcn":
            self.temporal = nn.Sequential(
                nn.ConstantPad1d((2,0), 0.), nn.Conv1d(hidden_dim, hidden_dim, 3), nn.SiLU(),
                nn.ConstantPad1d((4,0), 0.), nn.Conv1d(hidden_dim, hidden_dim, 3, dilation=2), nn.SiLU())
        else:
            self.temporal = nn.Identity()
        self.residual = nn.Sequential(nn.Linear(hidden_dim, hidden_dim), nn.SiLU(), nn.Linear(hidden_dim, hidden_dim))
        self.norm = nn.LayerNorm(hidden_dim)
        self.mode = nn.Linear(hidden_dim, 11)
        self.control = nn.Sequential(nn.Linear(hidden_dim+11, hidden_dim), nn.SiLU(), nn.Linear(hidden_dim, ACT_DIM))
        self.value = nn.Linear(hidden_dim, 1)
        def critic():
            return nn.Sequential(nn.Linear(hidden_dim+ACT_DIM, hidden_dim), nn.SiLU(), nn.Linear(hidden_dim, 1))
        self.q1, self.q2 = critic(), critic()

    def forward(self, window, visual_goal=None):
        h = self.input(window)
        if self.visual_proj is not None and visual_goal is not None:
            # Explicit validity gate from waypointValid (index 8)
            enabled = visual_goal[..., 8:9].clamp(0.0, 1.0)
            h = h + enabled * self.visual_proj(visual_goal)
        if self.kind == "gru":
            h = self.temporal(h)[0]
        elif self.kind == "tcn":
            h = self.temporal(h.transpose(1,2)).transpose(1,2)
        z = h[:,-1]
        z = self.norm(z+self.residual(z))
        mode = self.mode(z)
        control = self.control(torch.cat([z, mode.softmax(-1)], -1))
        return z, mode, control[:,:3].tanh(), control[:,3:], self.value(z).squeeze(-1)

    def q(self, z, act):
        x = torch.cat([z, act], -1)
        return torch.stack([self.q1(x), self.q2(x)], -1).squeeze(1)


def batch_loss(model, target, batch, algo, gamma):
    x, label, act, info = batch[:4]
    vg = batch[4] if len(batch) > 4 else None
    r, terminal, returns, rt_known = info.unbind(-1)
    vg_cur = vg[:, :-1] if vg is not None else None
    vg_nxt = vg[:, 1:] if vg is not None else None
    z, mode, axes, logits, v = model(x[:,:-1], vg_cur)
    value_loss = v.new_zeros(())
    advantage = torch.zeros_like(r)
    if algo == "awr":
        advantage = returns-v.detach()
        value_loss = F.smooth_l1_loss(v, returns)
    elif algo in ("iql", "cql"):
        q = model.q(z, act)
        with torch.no_grad():
            old_z, _, _, _, _ = target(x[:,:-1], vg_cur)
            old_q = target.q(old_z, act).amin(-1)
            next_z, _, next_axes, next_btn, next_v = target(x[:,1:], vg_nxt)
            if algo == "cql":
                next_act = torch.cat([next_axes, next_btn.sigmoid()], -1)
                next_v = target.q(next_z, next_act).amin(-1)
            td = r + gamma * (1-terminal) * next_v
        diff = old_q - v
        expectile = torch.where(diff > 0, .7, .3)
        value_loss = (expectile * diff.square()).mean() + F.smooth_l1_loss(q, td[:,None].expand_as(q))
        advantage = diff.detach()
        if algo == "cql":
            # Sampled conservative Q penalty with an advantage-weighted policy.
            rand = torch.rand((len(z), 10, ACT_DIM), device=z.device)
            rand[:,:,:3] = rand[:,:,:3]*2-1
            rand[:,:,3:] = rand[:,:,3:].round()
            zr = z[:,None,:].expand(-1,10,-1).reshape(-1,z.size(-1))
            qr = model.q(zr, rand.flatten(0,1)).reshape(len(z),10,2)
            value_loss = value_loss + .1*(torch.logsumexp(torch.cat([q[:,None],qr],1),1)-q).mean()
    weights = (2*advantage).clamp(-4,4).exp()
    weights = weights / weights.mean().clamp_min(1e-6)
    mode_loss = F.cross_entropy(mode, label, ignore_index=-1, reduction="none")
    axes_loss = F.smooth_l1_loss(axes, act[:,:3], reduction="none").mean(-1)
    btn_loss = F.binary_cross_entropy_with_logits(logits, act[:,3:], reduction="none")
    buttons = (btn_loss[:,:4].sum(-1)+btn_loss[:,4]*rt_known)/(4+rt_known)
    return ((mode_loss+axes_loss+buttons)*weights).mean() + .5*value_loss


@torch.no_grad()
def evaluate(model, loader, device):
    model.eval()
    n = labeled = correct = bit_hits = bit_count = 0
    axis_err = torch.zeros(3, device=device)
    for batch in loader:
        x, label, act, info = batch[:4]
        vg = batch[4][:, :-1].to(device) if len(batch) > 4 else None
        _, mode, axes, btn, _ = model(x[:,:-1].to(device), vg)
        n += len(x)
        label = label.to(device)
        act = act.to(device)
        labeled += (label >= 0).sum().item()
        correct += (mode.argmax(-1)==label).sum().item()
        axis_err += (axes-act[:,:3]).abs().sum(0)
        hits = (btn>=0) == (act[:,3:]>=.5)
        bit_hits += hits[:,:4].sum().item() + (hits[:,4].cpu()*info[:,3]).sum().item()
        bit_count += len(x)*4+info[:,3].sum().item()
    mae = (axis_err/n).tolist()
    return {"samples": n, "modes_labeled": labeled, "mode_accuracy": correct/labeled if labeled else None,
            "axis_mae": dict(zip(AXES, mae)), "button_accuracy": bit_hits/bit_count,
            "score": sum(mae)/3 + 1-bit_hits/bit_count + (1-correct/labeled if labeled else 0.)}


def export_android_json(model: JevV9TemporalNet, seq_len: int, path: Path) -> None:
    """Export candidate weights in the exact JSON schema read by Android JevTemporalPolicy.kt."""
    def lin(layer: nn.Linear):
        return {"w": layer.weight.detach().cpu().tolist(), "b": layer.bias.detach().cpu().tolist()}
    def ln(layer: nn.LayerNorm):
        return {"g": layer.weight.detach().cpu().tolist(), "b": layer.bias.detach().cpu().tolist()}

    weights = {
        "in_proj": lin(model.input[0]),
        "in_norm": ln(model.input[1]),
        "res_fc1": lin(model.residual[0]),
        "res_fc2": lin(model.residual[2]),
        "res_norm": ln(model.norm),
        "head_mode": lin(model.mode),
        "ctrl_fc1": lin(model.control[0]),
        "ctrl_fc2": lin(model.control[2]),
        "head_value": lin(model.value),
    }
    if model.kind == "gru":
        weights["gru"] = {
            "w_ih": model.temporal.weight_ih_l0.detach().cpu().tolist(),
            "w_hh": model.temporal.weight_hh_l0.detach().cpu().tolist(),
            "b_ih": model.temporal.bias_ih_l0.detach().cpu().tolist(),
            "b_hh": model.temporal.bias_hh_l0.detach().cpu().tolist(),
        }
    elif model.kind == "tcn":
        weights["tcn_conv1"] = {
            "w": model.temporal[1].weight.detach().cpu().tolist(),
            "b": model.temporal[1].bias.detach().cpu().tolist(),
            "kernel": 3,
        }
        weights["tcn_conv2"] = {
            "w": model.temporal[4].weight.detach().cpu().tolist(),
            "b": model.temporal[4].bias.detach().cpu().tolist(),
            "kernel": 3,
        }
    if model.visual_proj is not None:
        weights["visual_proj"] = lin(model.visual_proj)
    payload = {
        "version": f"jev-v9-{model.kind}-{'visual-' if model.visual_proj is not None else ''}candidate",
        "encoder": model.kind,
        "seq_len": seq_len,
        "state_dim": 64,
        "act_dim": ACT_DIM,
        "visual_goal_dim": VISUAL_GOAL_DIM if model.visual_proj is not None else 0,
        "hidden_dim": model.input[0].out_features,
        "weights": weights,
    }
    path.write_text(json.dumps(payload, separators=(",", ":"), allow_nan=False), encoding="utf8")


class Export(nn.Module):
    def __init__(self, net):
        super().__init__()
        self.net = net

    def forward(self, x):
        _, mode, axes, buttons, _ = self.net(x)
        return mode.softmax(-1), axes, buttons.sigmoid()


def train(args):
    if min(args.epochs, args.batch_size, args.seq_len, args.hidden_dim) < 1 or not 0 <= args.gamma < 1:
        raise ValueError("positive sizes and 0 <= gamma < 1 required")
    torch.manual_seed(args.seed)
    np.random.seed(args.seed)
    random.seed(args.seed)
    folder = args.out_dir / f"{args.encoder}_{args.algo}_{args.seed}"
    if (Path(__file__).resolve().parents[1]/"app").resolve() in folder.resolve().parents:
        raise ValueError("Use an output path outside the Android app")
    cleaned = folder/"cleaned_replay.jsonl"
    report = validate_and_slice(args.dataset, cleaned)
    if not report["is_clean"]:
        raise ValueError(f"Inspect rejected rows and episode cuts before training: {report}")
    episodes = {}
    with cleaned.open(encoding="utf8") as src:
        for line in src:
            row = json.loads(line)
            episodes.setdefault(row["episode_id"], []).append(row)
    group_key = "route" if args.group_by == "route" else "session"
    groups = {}
    for ep in episodes.values():
        keys = {row.get(group_key) for row in ep}
        if len(keys) != 1 or not all(isinstance(k,str) and k.strip() for k in keys):
            raise ValueError(f"Missing or inconsistent {group_key} in episode")
        groups.setdefault(ep[0][group_key], []).append(ep)
    split = split_groups(groups, args.seed)
    use_visual = bool(getattr(args, "visual_goal_branch", False))
    loaders = {}
    for key, ids in split.items():
        ds = EpisodeWindowDataset([ep for g in ids for ep in groups[g]], args.seq_len, args.gamma,
                                  require_terminal=args.algo == "awr" and key == "train",
                                  include_visual_goal=use_visual)
        if not len(ds):
            raise ValueError(f"Empty {key} split. AWR requires observed complete episodes.")
        loaders[key] = DataLoader(ds, batch_size=args.batch_size, shuffle=key == "train")
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    model = JevV9TemporalNet(args.hidden_dim, args.encoder, use_visual_goal=use_visual).to(device)
    if getattr(args, "backbone", None) and not args.resume:
        ckpt_weights = torch.load(args.backbone, map_location="cpu", weights_only=True)
        model.load_state_dict(ckpt_weights, strict=False)
    if getattr(args, "freeze_backbone", False) and use_visual:
        for name, param in model.named_parameters():
            if not name.startswith(("visual_proj", "mode", "control", "value", "q1", "q2")):
                param.requires_grad_(False)
    target = copy.deepcopy(model).eval().requires_grad_(False)
    optimizer = torch.optim.AdamW(filter(lambda p: p.requires_grad, model.parameters()), lr=args.lr)
    state = TrainingState(folder, args, fingerprint([args.dataset]), model, optimizer, target)
    for epoch in range(state.epoch+1, args.epochs+1):
        model.train()
        total = 0.
        for batch in loaders["train"]:
            batch = tuple(t.to(device) for t in batch)
            loss = batch_loss(model, target, batch, args.algo, args.gamma)
            if not torch.isfinite(loss):
                raise FloatingPointError("Non-finite loss")
            optimizer.zero_grad(set_to_none=True)
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(), 1., error_if_nonfinite=True)
            optimizer.step()
            with torch.no_grad():
                for old, new in zip(target.parameters(), model.parameters()):
                    old.lerp_(new, .01)
            total += loss.item()
        val = evaluate(model, loaders["val"], device)
        state.save(epoch, val["score"])
        print(f"epoch={epoch} loss={total/len(loaders['train']):.5f} val_score={val['score']:.5f}")
    model.load_state_dict(state.best_weights)
    torch.save(model.state_dict(), folder/"policy.pt")
    export_android_json(model, args.seq_len, folder/"policy_android.json")
    metrics = {k: evaluate(model, loaders[k], device) for k in ("val","test")}
    example = next(iter(loaders["test"]))[0][:1,:-1].contiguous()
    export = Export(model.cpu().eval())
    compiled = torch.jit.trace(export, example)
    compiled.save(str(folder/"policy_ts.pt"))
    replay = torch.jit.load(str(folder/"policy_ts.pt"))
    with torch.no_grad():
        outputs = export(example)
        for expected, actual in zip(outputs, replay(example)):
            torch.testing.assert_close(expected, actual)
    meta = {"version":"v9-candidate-1", "config":state.signature, "epochs":args.epochs, "device":str(device),
            "groups":split, "best_epoch":state.best_epoch, "train_samples":len(loaders["train"].dataset),
            "metrics":metrics, "input":"[batch, seq_len, 72] left zero-padded, s64 + previous action",
            "action_order":list(AXES)+list(LABELS), "output":"mode_probs, axes, button_probs",
            "probe":{"x":example.tolist(),"outputs":[o.tolist() for o in outputs]}}
    (folder/"metrics.json").write_text(json.dumps(meta, indent=2, allow_nan=False), encoding="utf8")
    print(folder, metrics["test"])
    return meta


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--dataset", type=Path, required=True)
    p.add_argument("--out-dir", type=Path, default=Path("ml/artifacts"))
    p.add_argument("--encoder", choices=("mlp","gru","tcn"), default="gru")
    p.add_argument("--algo", choices=("bc","awr","iql","cql"), default="bc")
    p.add_argument("--group-by", choices=("session","route"), default="session")
    p.add_argument("--seed", type=int, default=42)
    p.add_argument("--seq-len", type=int, default=8)
    p.add_argument("--epochs", type=int, default=30)
    p.add_argument("--batch-size", type=int, default=128)
    p.add_argument("--hidden-dim", type=int, default=192)
    p.add_argument("--lr", type=float, default=3e-4)
    p.add_argument("--gamma", type=float, default=.99)
    p.add_argument("--visual-goal-branch", action="store_true", help="Enable 10D zero-init visual-goal residual branch")
    p.add_argument("--backbone", type=Path, help="Optional pretrained V9 policy.pt backbone")
    p.add_argument("--freeze-backbone", action="store_true", help="Freeze reusable V9 trunk while training visual branch")
    p.add_argument("--resume", type=Path)
    train(p.parse_args())


if __name__ == "__main__":
    main()
