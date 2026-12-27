"""Test the Colab CLI orchestration without creating cloud resources."""
import base64
import contextlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import colab_job
from make_fixture import make_fixture


def make_waypoint_fixture(root: Path) -> Path:
    labels = []
    for route in ("fork", "bank", "bridge", "hill"):
        trace = root / f"{route}.jsonl"
        with trace.open("w", encoding="utf8") as out:
            for tick, shade in ((1, 10), (2, 120), (3, 210), (4, 40)):
                row = dict(
                    tick=tick,
                    session=f"sess_{route}",
                    version=1,
                    mono_ms=tick * 800,
                    outcome="applied",
                    heading_rad=0.0,
                    route_rad=0.25 if tick % 2 else -0.25,
                    rgb48x28=base64.b64encode(bytes([shade]) * (48 * 28 * 3)).decode(),
                )
                out.write(json.dumps(row) + "\n")
                labels.append(
                    dict(
                        trace=trace.name,
                        tick=tick,
                        route=route,
                        point=None if tick == 4 else [0.35, 0.65],
                    )
                )
    labels_path = root / "labels.jsonl"
    labels_path.write_text("\n".join(json.dumps(x) for x in labels) + "\n", encoding="utf8")
    return labels_path


class ColabTests(unittest.TestCase):
    def commands(self, args, fail=False, mode="policy"):
        calls = []

        def invoke(argv, check):
            self.assertTrue(check)
            calls.append(argv)
            cmd = argv[3] if len(argv) > 3 and argv[1] == "--auth" else argv[1]
            if cmd == "exec":
                source = Path(argv[-1]).read_text()
                compile(source, "remote", "exec")
                if fail:
                    raise subprocess.CalledProcessError(1, argv)
            if cmd == "download":
                Path(argv[-1]).write_text('{"best_epoch":1}')
            if cmd == "upload":
                with zipfile.ZipFile(argv[-2]) as z:
                    self.assertIn("checkpoint.py", z.namelist())
                    self.assertIn("train_waypoint.py", z.namelist())
                    self.assertNotIn("secret.txt", z.namelist())
                    if mode == "waypoint":
                        self.assertIn("labels.jsonl", z.namelist())
                        self.assertTrue(any(n.startswith("traces/") for n in z.namelist()))
                    self.assertIsNone(z.testzip())

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "secret.txt").write_text("never upload")
            if mode == "waypoint":
                labels = make_waypoint_fixture(root)
                params = ["colab_job", "--waypoint-labels", str(labels), "--out-dir", tmp, *args]
            else:
                make_fixture(root)
                params = ["colab_job", "--dataset", str(root / "sample.jsonl"), "--out-dir", tmp, *args]
            with (
                patch("sys.argv", params),
                patch("shutil.which", return_value="/bin/colab"),
                patch("subprocess.run", side_effect=invoke),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                if fail:
                    with self.assertRaises(subprocess.CalledProcessError):
                        colab_job.main()
                else:
                    colab_job.main()
        return calls

    def test_created_session_always_released(self):
        calls = self.commands([])
        self.assertEqual([a[1] for a in calls], ["new", "upload", "exec"] + ["download"] * 5 + ["stop"])
        self.assertEqual(len(set(a[3] for a in calls)), 1)

    def test_reuse_and_dry_run(self):
        calls = self.commands(["--session", "existing"])
        self.assertTrue(all(c[3] == "existing" and c[1] not in {"stop", "new"} for c in calls))
        self.assertEqual(self.commands(["--dry-run"]), [])

    def test_recover_checkpoint_on_training_error(self):
        calls = self.commands([], fail=True)
        self.assertEqual([a[1] for a in calls], ["new", "upload", "exec", "download", "stop"])
        self.assertTrue(calls[-2][-1].endswith("latest.pt"))

    def test_waypoint_job_packages_downloads_and_supports_adc(self):
        calls = self.commands(["--auth", "adc", "--ablation", "calibrated", "--epochs", "5"], mode="waypoint")
        self.assertTrue(all(c[1:3] == ["--auth", "adc"] for c in calls))
        cmds = [c[3] for c in calls]
        self.assertEqual(cmds, ["new", "upload", "exec"] + ["download"] * 5 + ["stop"])
        downloaded = [Path(c[-1]).name for c in calls if c[3] == "download"]
        self.assertEqual(
            downloaded,
            ["latest.pt", "waypoint.pt", "metrics.json", "jev_waypoint_v5.json", "waypoint_parity.txt"],
        )

    def test_waypoint_job_dry_run_and_validation_rejects_bad_labels(self):
        self.assertEqual(self.commands(["--dry-run"], mode="waypoint"), [])
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            labels = make_waypoint_fixture(root)
            # Corrupt by putting same session in two different route groups
            lines = labels.read_text().splitlines()
            bad = json.loads(lines[1])
            bad["route"] = "leak_route"
            labels.write_text("\n".join([lines[0], json.dumps(bad)] + lines[2:]) + "\n")
            with self.assertRaisesRegex(ValueError, "shared across multiple route"):
                with zipfile.ZipFile(root / "out.zip", "w") as z:
                    colab_job.add_waypoint_labels(z, labels)

    def test_waypoint_recover_checkpoint_on_error(self):
        calls = self.commands(["--session", "gpu1"], fail=True, mode="waypoint")
        self.assertEqual([a[1] for a in calls], ["upload", "exec", "download"])
        self.assertTrue(calls[-1][-1].endswith("latest.pt"))
