"""Run one V9 or V5 experiment through the official Google Colab CLI."""
import argparse
import base64
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import uuid
import zipfile

from data_validator import validate_and_slice

HERE = Path(__file__).resolve().parent
SOURCES = ("requirements.txt", "data_validator.py", "checkpoint.py", "make_fixture.py",
           "train_jev_v9_temporal.py", "train_tiny_cnn_v5.py")


def add_frames(archive, manifest):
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
        if (not isinstance(route, str) or not route.strip() or type(hard) is not bool
                or not isinstance(target, list) or len(target) != 12
                or not all(type(v) in (int,float) and 0 <= v <= 1 for v in target)):
            raise ValueError(f"Invalid visual label on line {i}")
        images = []
        for relative in row["frames"]:
            path = (root / relative).resolve(strict=True)
            if (not path.is_relative_to(root) or not path.is_file()
                    or path.suffix.lower() not in (".jpg", ".jpeg", ".png", ".webp")):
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
    archive.writestr("visual.jsonl", "\n".join(lines)+"\n")


def package(args, path):
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as archive:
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
        if args.resume:
            archive.write(args.resume, "resume.pt")


def command(args):
    vision = bool(args.manifest or args.demo == "vision")
    if vision:
        params = ["train_tiny_cnn_v5.py", "--manifest", "visual.jsonl"]
        folder, prefix = f"v5_{args.seed}", "vision"
    else:
        params = ["train_jev_v9_temporal.py", "--dataset", "sample.jsonl", "--group-by", args.group_by,
                  "--encoder", args.encoder, "--algo", args.algo, "--seq-len", str(args.seq_len),
                  "--hidden-dim", str(args.hidden_dim)]
        folder, prefix = f"{args.encoder}_{args.algo}_{args.seed}", "policy"
    params += ["--epochs", str(args.epochs), "--batch-size", str(args.batch_size or (32 if vision else 128)),
               "--seed", str(args.seed), "--out-dir", "out"]
    if args.resume:
        params += ["--resume", "resume.pt"]
    return params, folder, ["latest.pt", "metrics.json", prefix+".pt", prefix+"_ts.pt", prefix+"_android.json"]


def remote_code(root, args, params):
    return f"""import sys, subprocess, zipfile
from pathlib import Path
job_dir = Path({root!r})
job_dir.mkdir(exist_ok=False)
with zipfile.ZipFile(str(job_dir)+'.zip') as archive:
    archive.extractall(job_dir)
def execute_job(argv):
    subprocess.run([sys.executable, '-u', *argv], cwd=job_dir, check=True)
execute_job(['-m', 'pip', 'install', '-q', '-r', 'requirements.txt'])
execute_job(['-c', 'import torch; print(torch.__version__, torch.cuda.get_device_name(0))'])
if {bool(args.demo)!r}:
    execute_job(['make_fixture.py', '--out-dir', '.', '--images'])
execute_job({params!r})
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--dataset", type=Path)
    inputs.add_argument("--manifest", type=Path)
    inputs.add_argument("--demo", choices=("policy","vision"))
    parser.add_argument("--algo", choices=("bc","awr","iql","cql"), default="bc")
    parser.add_argument("--encoder", choices=("gru","tcn","mlp"), default="gru")
    parser.add_argument("--group-by", choices=("session","route"), default="session")
    parser.add_argument("--epochs", type=int, default=1)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--batch-size", type=int)
    parser.add_argument("--seq-len", type=int, default=8)
    parser.add_argument("--hidden-dim", type=int, default=192)
    parser.add_argument("--resume", type=Path)
    parser.add_argument("--session", help="Use an existing GPU session and leave it running")
    parser.add_argument("--gpu", default="T4")
    parser.add_argument("--auth", choices=("oauth2", "adc"), default="oauth2")
    parser.add_argument("--out-dir", type=Path, default=HERE/"artifacts"/"colab")
    parser.add_argument("--dry-run", action="store_true", help="Check files and commands without network access")
    args = parser.parse_args()
    if min(args.epochs, args.seq_len, args.hidden_dim, args.batch_size if args.batch_size is not None else 1) < 1:
        parser.error("Epoch count, batch size, sequence length and hidden dimension must be positive")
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
        bundle = Path(tmp)/"job.zip"
        package(args, bundle)
        entry = Path(tmp)/"entry.py"
        source = remote_code(root, args, params)
        inline_demo = bool(args.demo and not args.resume)
        if inline_demo:
            # The CLI persists executed code in its history. Inline only public fixture generators.
            encoded = base64.b64encode(bundle.read_bytes()).decode("ascii")
            source = (f"import base64, pathlib\npathlib.Path({root+'.zip'!r}).write_bytes("
                      f"base64.b64decode({encoded!r}))\n" + source)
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
                run("upload", "-s", session, str(bundle), root+".zip")
            remote = root+"/out/"+folder+"/"
            try:
                run("exec", "-s", session, "--timeout", "1800", "-f", str(entry))
            except (subprocess.CalledProcessError, KeyboardInterrupt):
                # Try to rescue the latest complete epoch before releasing a temporary VM.
                try:
                    run("download", "-s", session, remote+"latest.pt", str(out/"latest.pt"))
                except subprocess.CalledProcessError:
                    print("No checkpoint retrieved")
                raise
            for name in files:
                run("download", "-s", session, remote+name, str(out/name))
            if not args.dry_run:
                report = json.loads((out/"metrics.json").read_text(encoding="utf8"))
                if not all((out/name).stat().st_size > 0 for name in files):
                    raise IOError("Empty result file")
                print("Best epoch", report["best_epoch"], "results", out)
        finally:
            if not args.session:
                run("stop", "-s", session)


if __name__ == "__main__":
    main()
