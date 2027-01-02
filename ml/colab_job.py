"""Run V9 policy, V5 vision, or V5 visual waypoint experiments through Google Colab CLI."""
import argparse
import base64
import json
import math
from pathlib import Path
import shutil
import subprocess
import tempfile
import uuid
import zipfile

from data_validator import validate_and_slice
from combat_schema import load_combat_jsonl

HERE = Path(__file__).resolve().parent
SOURCES = (
    "requirements.txt",
    "data_validator.py",
    "checkpoint.py",
    "make_fixture.py",
    "train_jev_v9_temporal.py",
    "train_tiny_cnn_v5.py",
    "train_waypoint.py",
    "train_combat_policy.py",
    "combat_schema.py",
    "validate_gather_spatial_dataset.py",
    "build_gather_temporal_dataset.py",
    "export_gather_spatial_android.py",
    "train_gather_spatial_model.py",
    "evaluate_gather_spatial_model.py",
    "export_jev_moe_android.py",
    "self_supervised_rl.py",
    "train_jev_unified_moe.py",
)


def _valid_waypoint_cell(point) -> bool:
    if point is None:
        return True
    if not isinstance(point, list) or len(point) != 2:
        return False
    if not all(type(v) in (float, int) and math.isfinite(v) and 0 <= v < 1 for v in point):
        return False
    x, y = int(point[0] * 12), int(point[1] * 7)
    return 1 <= x <= 10 and 3 <= y <= 5


def add_frames(archive: zipfile.ZipFile, manifest: Path) -> None:
    """Only include explicitly referenced image files under the manifest directory."""
    root = manifest.resolve().parent
    names, lines, routes = {}, [], {}
    for i, line in enumerate(manifest.read_text(encoding="utf-8-sig").splitlines(), 1):
        if not line.strip():
            continue
        row = json.loads(line)
        if not isinstance(row, dict) or not isinstance(row.get("frames"), list) or len(row["frames"]) != 3:
            raise ValueError(f"Expected three frames on line {i}")
        route, target = row.get("route"), row.get("target12")
        hard = row.get("hard_negative", False)
        if (
            not isinstance(route, str)
            or not route.strip()
            or type(hard) is not bool
            or not isinstance(target, list)
            or len(target) != 12
            or not all(type(v) in (int, float) and 0 <= v <= 1 for v in target)
        ):
            raise ValueError(f"Invalid visual label on line {i}")
        images = []
        for relative in row["frames"]:
            path = (root / relative).resolve(strict=True)
            if (
                not path.is_relative_to(root)
                or not path.is_file()
                or path.suffix.lower() not in (".jpg", ".jpeg", ".png", ".webp")
            ):
                raise ValueError(f"Invalid frame path on line {i}")
            if routes.setdefault(path, route) != route:
                raise ValueError(f"Frame shared across routes on line {i}")
            if path not in names:
                names[path] = f"images/{len(names)}{path.suffix.lower()}"
                archive.write(path, names[path])
            images.append(names[path])
        if len(set(images)) != 3:
            raise ValueError(f"Duplicate frame on line {i}")
        lines.append(json.dumps(dict(route=route, frames=images, target12=target, hard_negative=hard)))
    if len(set(routes.values())) < 3:
        raise ValueError("Need at least three routes")
    archive.writestr("visual.jsonl", "\n".join(lines) + "\n")


def add_waypoint_labels(archive: zipfile.ZipFile, labels_path: Path) -> dict:
    """Validate and package waypoint labels + referenced trace JSONL files only."""
    root = labels_path.resolve().parent
    trace_map: dict[Path, str] = {}
    trace_ticks: dict[Path, dict[int, str]] = {}
    session_routes: dict[str, str] = {}
    route_counts: dict[str, int] = {}
    has_point = False
    has_no_point = False
    rewritten = []

    for i, line in enumerate(labels_path.read_text(encoding="utf-8-sig").splitlines(), 1):
        if not line.strip():
            continue
        row = json.loads(line)
        if not isinstance(row, dict):
            raise ValueError(f"Expected JSON object on line {i}")
        route = row.get("route")
        tick = row.get("tick")
        rel_trace = row.get("trace")
        if not isinstance(route, str) or not route.strip():
            raise ValueError(f"Missing route group on line {i}")
        if type(tick) is not int or tick < 0:
            raise ValueError(f"Invalid tick on line {i}")
        if not isinstance(rel_trace, str) or not rel_trace.strip():
            raise ValueError(f"Missing trace path on line {i}")
        if "points" in row and row["points"] is not None:
            pts = row["points"]
            if not isinstance(pts, list) or not pts or not all(
                p is not None and _valid_waypoint_cell(p) for p in pts
            ):
                raise ValueError(f"Invalid multi-candidate points on line {i}")
            has_point = True
        else:
            if "point" not in row or not _valid_waypoint_cell(row["point"]):
                raise ValueError(f"Invalid waypoint point on line {i}")
            if row["point"] is None:
                has_no_point = True
            else:
                has_point = True
        if "route_rad" in row:
            rr = row["route_rad"]
            if type(rr) not in (int, float) or not math.isfinite(rr):
                raise ValueError(f"Invalid route_rad on line {i}")

        trace_path = (root / rel_trace).resolve(strict=True)
        if not trace_path.is_relative_to(root) or not trace_path.is_file() or trace_path.suffix.lower() != ".jsonl":
            raise ValueError(f"Invalid trace path on line {i}")
        if trace_path not in trace_map:
            # Validate chronological single-session trace integrity & rgb48x28 bytes
            ticks_in_file: dict[int, str] = {}
            sess_id = None
            prev_tick = None
            for tline_no, tline in enumerate(trace_path.read_text(encoding="utf-8-sig").splitlines(), 1):
                if not tline.strip():
                    continue
                trow = json.loads(tline)
                if trow.get("version") != 1:
                    raise ValueError(f"{trace_path.name}:{tline_no} unsupported trace version")
                s = trow.get("session")
                tk = trow.get("tick")
                if not isinstance(s, str) or not s.strip() or type(tk) is not int:
                    raise ValueError(f"{trace_path.name}:{tline_no} invalid session/tick")
                if sess_id is None:
                    sess_id = s
                elif sess_id != s:
                    raise ValueError(f"{trace_path.name}:{tline_no} multiple sessions in one trace")
                if prev_tick is not None and tk <= prev_tick:
                    raise ValueError(f"{trace_path.name}:{tline_no} non-increasing tick")
                raw = base64.b64decode(trow["rgb48x28"], validate=True)
                if len(raw) != 48 * 28 * 3:
                    raise ValueError(f"{trace_path.name}:{tline_no} invalid rgb48x28 size")
                ticks_in_file[tk] = sess_id
                prev_tick = tk
            if not ticks_in_file:
                raise ValueError(f"{trace_path.name} has no frames")
            arc_name = f"traces/t{len(trace_map)}.jsonl"
            archive.write(trace_path, arc_name)
            trace_map[trace_path] = arc_name
            trace_ticks[trace_path] = ticks_in_file

        if tick not in trace_ticks[trace_path]:
            raise ValueError(f"Tick {tick} not found in {rel_trace} (line {i})")
        sess = trace_ticks[trace_path][tick]
        if session_routes.setdefault(sess, route) != route:
            raise ValueError(f"Session {sess} shared across multiple route groups (line {i})")
        route_counts[route] = route_counts.get(route, 0) + 1
        out_row = dict(row)
        out_row["trace"] = trace_map[trace_path]
        rewritten.append(json.dumps(out_row, ensure_ascii=False))

    if len(route_counts) < 3:
        raise ValueError("Need at least three independent route groups for waypoint training")
    if not (has_point and has_no_point):
        raise ValueError("Waypoint dataset must contain both reachable points and explicit null (no-point) labels")
    archive.writestr("labels.jsonl", "\n".join(rewritten) + "\n")
    return {"labels": len(rewritten), "routes": len(route_counts), "traces": len(trace_map)}


def package(args, path: Path) -> None:
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as archive:
        if getattr(args, "hud_data", None):
            if args.backbone or args.resume or args.hud_data.suffix != ".npz":
                raise ValueError("HUD probe expects just the extracted numerical hud.npz")
            archive.write(HERE / "requirements.txt", "requirements.txt")
            archive.write(HERE / "train_hud_probe.py", "train_hud_probe.py")
            archive.write(args.hud_data, "hud.npz")
            return
        for name in SOURCES:
            archive.write(HERE / name, name)
        if args.dataset:
            report = validate_and_slice(args.dataset)
            print(json.dumps(report, ensure_ascii=False))
            if not report["is_clean"]:
                raise ValueError("Fix replay errors before uploading")
            groups = {}
            with args.dataset.open(encoding="utf-8-sig") as src:
                for line in src:
                    if line.strip():
                        row = json.loads(line)
                        key = row.get(args.group_by)
                        if not key:
                            raise ValueError(f"Missing {args.group_by}")
                        groups[key] = groups.get(key, False) or row["terminated"]
            if len(groups) < 3:
                raise ValueError("Need at least three independent groups")
            if args.algo == "awr" and not any(groups.values()):
                raise ValueError("AWR requires observed terminal episodes")
            archive.write(args.dataset, "sample.jsonl")
        if args.manifest:
            add_frames(archive, args.manifest)
        if args.waypoint_labels:
            summary = add_waypoint_labels(archive, args.waypoint_labels)
            print(json.dumps({"waypoint_bundle": summary}, ensure_ascii=False))
        if getattr(args, "combat_data", None):
            combat_path = args.combat_data
            rows = load_combat_jsonl([combat_path])
            sessions = {row["session"] for row in rows}
            valid = len(rows)
            if valid < 8 or len(sessions - {""}) < 2:
                raise ValueError("Combat dataset needs >= 8 valid rows across >= 2 sessions")
            archive.write(combat_path, "combat.jsonl")
            print(json.dumps({"combat_bundle": {"rows": valid, "sessions": len(sessions)}}, ensure_ascii=False))
        if getattr(args, "spatial_gather", None):
            from validate_gather_spatial_dataset import validate_spatial_jsonl
            from build_gather_temporal_dataset import stand_counts, training_splits
            rep = validate_spatial_jsonl(args.spatial_gather)
            if not rep["is_clean"]:
                raise ValueError(f"Spatial gather dataset failed validation: {rep['errors_preview']}")
            sessions = {str(r["session"]) for r in rep["rows"]}
            if len(rep["rows"]) < 8 or len(sessions) < 2:
                raise ValueError("Spatial gather dataset needs >= 8 valid rows across >= 2 sessions")
            splits = training_splits(rep["rows"], getattr(args, "min_stand", 0))
            archive.write(args.spatial_gather, "spatial_gather.jsonl")
            print(json.dumps({
                "spatial_gather_bundle": {
                    "stand_counts": stand_counts(splits),
                    "rows": rep["valid_rows"],
                    "sessions": len(sessions),
                    "metric_stand_eligible": rep["metric_stand_eligible"],
                }
            }, ensure_ascii=False))
        if getattr(args, "unified_moe", False):
            from validate_gather_spatial_dataset import validate_spatial_jsonl
            from build_gather_temporal_dataset import stand_counts, training_splits
            nav_p, cbt_p, sp_p = getattr(args, "moe_nav", None), getattr(args, "moe_combat", None), getattr(args, "moe_spatial", None)
            if not (nav_p and cbt_p and sp_p):
                raise ValueError("--unified-moe requires --moe-nav, --moe-combat, and --moe-spatial")
            nav_rep = validate_and_slice(nav_p)
            if not nav_rep["is_clean"]:
                raise ValueError("Fix navigation replay errors before uploading MoE bundle")
            cbt_rows = load_combat_jsonl([cbt_p])
            cbt_sessions = {r["session"] for r in cbt_rows if r.get("session")}
            if len(cbt_rows) < 8 or len(cbt_sessions) < 2:
                raise ValueError("MoE combat dataset needs >= 8 valid rows across >= 2 sessions")
            sp_rep = validate_spatial_jsonl(sp_p)
            if not sp_rep["is_clean"]:
                raise ValueError(f"MoE spatial dataset invalid: {sp_rep['errors_preview']}")
            sp_splits = training_splits(sp_rep["rows"], min_stand=0)
            archive.write(nav_p, "moe_nav.jsonl")
            archive.write(cbt_p, "moe_combat.jsonl")
            archive.write(sp_p, "moe_spatial.jsonl")
            print(json.dumps({
                "unified_moe_bundle": {
                    "arch": getattr(args, "moe_arch", "moe"),
                    "nav_transitions": nav_rep["valid_transitions"],
                    "combat_rows": len(cbt_rows),
                    "spatial_rows": sp_rep["valid_rows"],
                    "spatial_stand_counts": stand_counts(sp_splits),
                }
            }, ensure_ascii=False))
        if args.backbone:
            archive.write(args.backbone, "backbone.pt")
        if args.resume:
            archive.write(args.resume, "resume.pt")


def command(args):
    if getattr(args, "unified_moe", False):
        arch = getattr(args, "moe_arch", "moe")
        n_exp = int(getattr(args, "moe_experts", 6)) if arch == "moe" else 0
        top_k = int(getattr(args, "moe_top_k", 2)) if arch == "moe" else 0
        rl_algo = str(getattr(args, "moe_rl_algo", "iql"))
        folder = f"jev_moe_v2_{arch}_{rl_algo}_e{n_exp}k{top_k}_{args.seed}"
        params = [
            "train_jev_unified_moe.py",
            "--nav-data", "moe_nav.jsonl",
            "--combat-data", "moe_combat.jsonl",
            "--spatial-data", "moe_spatial.jsonl",
            "--out-dir", f"out/{folder}",
            "--arch", arch,
            "--num-experts", str(n_exp),
            "--top-k", str(top_k),
            "--epochs", str(args.epochs),
            "--batch-size", str(args.batch_size or 48),
            "--seq-len", str(args.seq_len),
            "--lr", str(getattr(args, "moe_lr", 1e-3)),
            "--dropout", str(getattr(args, "moe_dropout", 0.10)),
            "--combat-every", str(getattr(args, "moe_combat_every", 1)),
            "--spatial-every", str(getattr(args, "moe_spatial_every", 5)),
            "--rl-algo", rl_algo,
            "--seed", str(args.seed),
        ]
        if getattr(args, "moe_freeze_experts", ""):
            params += ["--freeze-experts", str(args.moe_freeze_experts)]
        if args.resume:
            params += ["--resume-ckpt", "resume.pt"]
        files = [
            "latest.pt",
            "best.pt",
            "metrics.json",
            "jev_unified_moe_v1.json",
            "jev_unified_moe_v1_fp16.json",
            "jev_unified_moe_v1_int8.json",
            "jev_unified_moe_parity.json",
        ]
        return params, folder, files
    if getattr(args, "hud_data", None):
        folder = f"touch_hud_{args.seed}"
        return (["train_hud_probe.py", "--data", "hud.npz", "--out-dir", f"out/{folder}",
                 "--epochs", str(args.epochs), "--seed", str(args.seed)], folder, ["latest.pt", "metrics.json"])
    if getattr(args, "spatial_gather", None):
        sp_abl = getattr(args, "spatial_ablation", "full")
        folder = f"spatial_v1_{sp_abl}_{args.seed}"
        params = [
            "train_gather_spatial_model.py",
            "--data", "spatial_gather.jsonl",
            "--out-dir", f"out/{folder}",
            "--ablation", sp_abl,
            "--epochs", str(args.epochs),
            "--batch-size", str(args.batch_size or 32),
            "--seed", str(args.seed),
        ]
        if args.resume:
            params += ["--resume", "resume.pt"]
        if getattr(args, "min_stand", 0):
            params += ["--min-stand", str(args.min_stand)]
        files = [
            "latest.pt",
            "best.pt",
            "metrics.json",
            "jev_spatial_gather_v1.json",
            "jev_spatial_gather_v1_fp16.json",
            "jev_spatial_gather_v1_int8.json",
            "spatial_gather_parity.json",
        ]
        return params, folder, files
    is_combat = bool(getattr(args, "combat_data", None))
    is_waypoint = bool(args.waypoint_labels or args.demo == "waypoint")
    is_vision = bool(args.manifest or args.demo == "vision")
    if is_combat:
        arch = "gru" if args.encoder == "gru" else "mlp"
        folder = f"combat_{arch}_{args.seed}"
        params = [
            "train_combat_policy.py",
            "--data", "combat.jsonl",
            "--out-dir", f"out/{folder}",
            "--arch", arch,
            "--hidden-dim", str(min(args.hidden_dim, 128)),
            "--seq-len", str(args.seq_len),
            "--epochs", str(args.epochs),
            "--batch-size", str(args.batch_size or 32),
            "--seed", str(args.seed),
        ]
        files = ["latest.pt", "best.pt", "metrics.json", "jev_combat_policy.json", "combat_parity.txt"]
        return params, folder, files
    if is_waypoint:
        folder = f"waypoint_k{args.stack_frames}_{args.ablation}_{args.seed}"
        params = [
            "train_waypoint.py",
            "--labels", "labels.jsonl",
            "--out-dir", f"out/{folder}",
            "--stack-frames", str(args.stack_frames),
            "--ablation", args.ablation,
            "--no-point-weight", str(args.no_point_weight),
            "--in-w", str(args.in_w),
            "--in-h", str(args.in_h),
            "--epochs", str(args.epochs),
            "--batch-size", str(args.batch_size or 32),
            "--seed", str(args.seed),
        ]
        if getattr(args, "augment", False):
            params += ["--augment"]
        if getattr(args, "spatial_smooth", 0.0) > 0.0:
            params += ["--spatial-smooth", str(args.spatial_smooth)]
        if getattr(args, "unified_moe", False):
            from validate_gather_spatial_dataset import validate_spatial_jsonl
            from build_gather_temporal_dataset import stand_counts, training_splits
            nav_p, cbt_p, sp_p = getattr(args, "moe_nav", None), getattr(args, "moe_combat", None), getattr(args, "moe_spatial", None)
            if not (nav_p and cbt_p and sp_p):
                raise ValueError("--unified-moe requires --moe-nav, --moe-combat, and --moe-spatial")
            nav_rep = validate_and_slice(nav_p)
            if not nav_rep["is_clean"]:
                raise ValueError("Fix navigation replay errors before uploading MoE bundle")
            cbt_rows = load_combat_jsonl([cbt_p])
            cbt_sessions = {r["session"] for r in cbt_rows if r.get("session")}
            if len(cbt_rows) < 8 or len(cbt_sessions) < 2:
                raise ValueError("MoE combat dataset needs >= 8 valid rows across >= 2 sessions")
            sp_rep = validate_spatial_jsonl(sp_p)
            if not sp_rep["is_clean"]:
                raise ValueError(f"MoE spatial dataset invalid: {sp_rep['errors_preview']}")
            sp_splits = training_splits(sp_rep["rows"], min_stand=0)
            archive.write(nav_p, "moe_nav.jsonl")
            archive.write(cbt_p, "moe_combat.jsonl")
            archive.write(sp_p, "moe_spatial.jsonl")
            print(json.dumps({
                "unified_moe_bundle": {
                    "arch": getattr(args, "moe_arch", "moe"),
                    "nav_transitions": nav_rep["valid_transitions"],
                    "combat_rows": len(cbt_rows),
                    "spatial_rows": sp_rep["valid_rows"],
                    "spatial_stand_counts": stand_counts(sp_splits),
                }
            }, ensure_ascii=False))
        if args.backbone:
            params += ["--backbone", "backbone.pt"]
        if args.resume:
            params += ["--resume", "resume.pt"]
        files = ["latest.pt", "waypoint.pt", "metrics.json"]
        if (args.in_w, args.in_h) == (48, 28):
            files += ["jev_waypoint_v5.json", "waypoint_parity.txt"]
        return params, folder, files
    if is_vision:
        params = ["train_tiny_cnn_v5.py", "--manifest", "visual.jsonl"]
        folder, prefix = f"v5_{args.seed}", "vision"
    else:
        params = [
            "train_jev_v9_temporal.py",
            "--dataset", "sample.jsonl",
            "--group-by", args.group_by,
            "--encoder", args.encoder,
            "--algo", args.algo,
            "--seq-len", str(args.seq_len),
            "--hidden-dim", str(args.hidden_dim),
        ]
        if args.visual_goal_branch:
            params += ["--visual-goal-branch"]
        if args.freeze_backbone:
            params += ["--freeze-backbone"]
        if args.backbone:
            params += ["--backbone", "backbone.pt"]
        folder, prefix = f"{args.encoder}_{args.algo}_{args.seed}", "policy"
    params += [
        "--epochs", str(args.epochs),
        "--batch-size", str(args.batch_size or (32 if is_vision else 128)),
        "--seed", str(args.seed),
        "--out-dir", "out",
    ]
    if args.resume:
        params += ["--resume", "resume.pt"]
    return params, folder, ["latest.pt", "metrics.json", prefix + ".pt", prefix + "_ts.pt", prefix + "_android.json"]


def remote_code(root: str, args, params: list[str]) -> str:
    demo_setup = ""
    if args.demo == "waypoint":
        demo_setup = "execute_job(['make_fixture.py', '--out-dir', '.', '--waypoints'])\n"
    elif args.demo:
        demo_setup = "execute_job(['make_fixture.py', '--out-dir', '.', '--images'])\n"
    return f"""import sys, subprocess, zipfile
from pathlib import Path
job_dir = Path({root!r})
job_dir.mkdir(exist_ok=False)
with zipfile.ZipFile(str(job_dir)+'.zip') as archive:
    archive.extractall(job_dir)
def execute_job(argv):
    p = subprocess.run([sys.executable, '-u', *argv], cwd=job_dir, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if p.stdout:
        print(p.stdout, end='', flush=True)
    if p.returncode != 0:
        raise subprocess.CalledProcessError(p.returncode, p.args)
execute_job(['-m', 'pip', 'install', '-q', '-r', 'requirements.txt'])
execute_job(['-c', 'import torch; print(torch.__version__, torch.cuda.get_device_name(0) if torch.cuda.is_available() else "cpu")'])
{demo_setup}execute_job({params!r})
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--hud-data", type=Path, help="Offline touch HUD features from extract_star_swirl.py")
    inputs.add_argument("--dataset", type=Path, help="64D V9 replay JSONL")
    inputs.add_argument("--manifest", type=Path, help="V5 12D visual traversability manifest JSONL")
    inputs.add_argument("--waypoint-labels", type=Path, help="V5 2D visual waypoint labels JSONL")
    inputs.add_argument("--combat-data", type=Path, help="combat_v1 (20D) or combat_v2 (64D) replay JSONL for JevCombatPolicy")
    inputs.add_argument("--spatial-gather", type=Path, help="Schema v1 3D spatial gather JSONL for JevSpatialGatherV1Net")
    inputs.add_argument("--unified-moe", action="store_true", help="Train unified JEV-MoE V1 across Nav + Combat + 3D Spatial")
    inputs.add_argument("--demo", choices=("policy", "vision", "waypoint"))
    parser.add_argument("--moe-nav", type=Path, help="64D navigation replay JSONL for --unified-moe")
    parser.add_argument("--moe-combat", type=Path, help="64D combat_v2 replay JSONL for --unified-moe")
    parser.add_argument("--moe-spatial", type=Path, help="Schema v1 spatial gather JSONL for --unified-moe")
    parser.add_argument("--moe-arch", choices=("moe", "dense"), default="moe")
    parser.add_argument("--moe-experts", type=int, default=6)
    parser.add_argument("--moe-top-k", type=int, default=2)
    parser.add_argument("--moe-lr", type=float, default=1e-3)
    parser.add_argument("--moe-dropout", type=float, default=0.10)
    parser.add_argument("--moe-combat-every", type=int, default=1)
    parser.add_argument("--moe-spatial-every", type=int, default=5)
    parser.add_argument("--moe-rl-algo", choices=("bc", "awr", "iql"), default="iql")
    parser.add_argument("--moe-freeze-experts", type=str, default="")
    parser.add_argument("--spatial-ablation", choices=("full", "single_frame", "no_roi", "no_kinematic"), default="full")
    parser.add_argument("--algo", choices=("bc", "awr", "iql", "cql"), default="bc")
    parser.add_argument("--encoder", choices=("gru", "tcn", "mlp"), default="gru")
    parser.add_argument("--group-by", choices=("session", "route"), default="session")
    parser.add_argument("--stack-frames", type=int, default=3, choices=range(1, 9))
    parser.add_argument("--ablation", choices=("full", "no_direction", "no_spatial", "calibrated"), default="full")
    parser.add_argument("--no-point-weight", type=float, default=1.0)
    parser.add_argument("--in-w", type=int, default=48)
    parser.add_argument("--in-h", type=int, default=28)
    parser.add_argument("--augment", action="store_true", help="Enable training-only V5 waypoint mirror flip & lighting jitter")
    parser.add_argument("--spatial-smooth", type=float, default=0.0, help="Optional horizontal label smoothing for V5 waypoint")
    parser.add_argument("--visual-goal-branch", action="store_true", help="Enable V9 10D visual-goal residual branch")
    parser.add_argument("--freeze-backbone", action="store_true", help="Freeze V9 backbone when training visual branch")
    parser.add_argument("--backbone", type=Path, help="Optional pretrained vision.pt or policy.pt")
    parser.add_argument("--epochs", type=int, default=1)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--batch-size", type=int)
    parser.add_argument("--seq-len", type=int, default=8)
    parser.add_argument("--hidden-dim", type=int, default=192)
    parser.add_argument("--resume", type=Path)
    parser.add_argument("--min-stand", type=int, default=0, help="Require spatial stand coverage before upload")
    parser.add_argument("--session", help="Use an existing GPU session and leave it running")
    parser.add_argument("--gpu", default="T4")
    parser.add_argument("--auth", choices=("oauth2", "adc"), default="oauth2")
    parser.add_argument("--out-dir", type=Path, default=HERE / "artifacts" / "colab")
    parser.add_argument("--dry-run", action="store_true", help="Check files and commands without network access")
    args = parser.parse_args()
    if args.min_stand < 0 or (args.min_stand and not args.spatial_gather):
        parser.error("--min-stand needs a spatial dataset and a nonnegative count")
    if min(args.epochs, args.seq_len, args.hidden_dim, args.in_w, args.in_h,
           args.batch_size if args.batch_size is not None else 1) < 1:
        parser.error("Epoch count, batch size, sequence length, resolution and hidden dimension must be positive")
    if args.seed < 0 or args.seed >= 2**32:
        parser.error("Use a seed between 0 and 4294967295")
    run_id = "jev-" + uuid.uuid4().hex[:12]
    session = args.session or run_id
    root = "/content/" + run_id
    params, folder, files = command(args)
    out = args.out_dir / run_id / folder
    cli = shutil.which("colab")
    local_cli = HERE.parent / "build/colab-venv/bin/colab"
    if not cli and local_cli.is_file():
        cli = str(local_cli)

    def run(*argv):
        if args.auth == "adc":
            argv = ("--auth", "adc", *argv)
        print("colab", *argv, flush=True)
        if not args.dry_run:
            subprocess.run([cli, *argv], check=True)

    with tempfile.TemporaryDirectory() as tmp:
        bundle = Path(tmp) / "job.zip"
        package(args, bundle)
        entry = Path(tmp) / "entry.py"
        source = remote_code(root, args, params)
        inline_demo = bool(args.demo and not args.resume and not args.backbone)
        if inline_demo:
            encoded = base64.b64encode(bundle.read_bytes()).decode("ascii")
            source = (
                f"import base64, pathlib\npathlib.Path({root+'.zip'!r}).write_bytes("
                f"base64.b64decode({encoded!r}))\n" + source
            )
        compile(source, "remote_job", "exec")
        entry.write_text(source, encoding="utf8")
        print(f"Job {run_id} · upload {bundle.stat().st_size} bytes · output {out}")
        print("Training arguments", params)
        if not args.dry_run:
            if not cli:
                parser.error("Install google-colab-cli in Linux or macOS and add colab to PATH")
            out.mkdir(parents=True, exist_ok=False)
        if not args.session:
            run("new", "-s", session, "--gpu", args.gpu)
        try:
            if not inline_demo:
                run("upload", "-s", session, str(bundle), root + ".zip")
            remote = root + "/out/" + folder + "/"
            try:
                run("exec", "-s", session, "--timeout", "1800", "-f", str(entry))
            except (subprocess.CalledProcessError, KeyboardInterrupt):
                try:
                    run("download", "-s", session, remote + "latest.pt", str(out / "latest.pt"))
                except subprocess.CalledProcessError:
                    print("No checkpoint retrieved")
                raise
            for name in files:
                run("download", "-s", session, remote + name, str(out / name))
            if not args.dry_run:
                report = json.loads((out / "metrics.json").read_text(encoding="utf8"))
                if not all((out / name).stat().st_size > 0 for name in files):
                    raise IOError("Empty result file")
                if args.hud_data:
                    print("HUD held-out scores", report["pooled"], "results", out)
                else:
                    best_ep = report.get("best_epoch") or report.get("best", {}).get("epoch")
                    print("Best epoch", best_ep, "results", out)
        finally:
            if not args.session:
                run("stop", "-s", session)


if __name__ == "__main__":
    main()
