"""Test the Colab CLI orchestration without creating cloud resources."""
import contextlib
import io
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import colab_job
from make_fixture import make_fixture


class ColabTests(unittest.TestCase):
    def commands(self, args, fail=False):
        calls = []
        def invoke(argv, check):
            self.assertTrue(check)
            calls.append(argv)
            if argv[1] == "exec":
                source = Path(argv[-1]).read_text()
                compile(source, "remote", "exec")
                if fail:
                    raise subprocess.CalledProcessError(1, argv)
            if argv[1] == "download":
                Path(argv[-1]).write_text('{"best_epoch":1}')
            if argv[1] == "upload":
                with zipfile.ZipFile(argv[-2]) as z:
                    self.assertIn("checkpoint.py", z.namelist())
                    self.assertNotIn("secret.txt", z.namelist())
                    self.assertIsNone(z.testzip())
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            make_fixture(root)
            (root / "secret.txt").write_text("never upload")
            params = ["colab_job", "--dataset", str(root/"sample.jsonl"), "--out-dir", tmp, *args]
            with patch("sys.argv", params), patch("shutil.which", return_value="/bin/colab"), \
                    patch("subprocess.run", side_effect=invoke), contextlib.redirect_stdout(io.StringIO()):
                if fail:
                    with self.assertRaises(subprocess.CalledProcessError):
                        colab_job.main()
                else:
                    colab_job.main()
        return calls

    def test_created_session_always_released(self):
        calls = self.commands([])
        self.assertEqual([a[1] for a in calls], ["new","upload","exec"]+["download"]*5+["stop"])
        self.assertEqual(len(set(a[3] for a in calls)), 1)

    def test_reuse_and_dry_run(self):
        calls = self.commands(["--session","existing"])
        self.assertTrue(all(c[3] == "existing" and c[1] not in {"stop","new"} for c in calls))
        self.assertEqual(self.commands(["--dry-run"]), [])

    def test_recover_checkpoint_on_training_error(self):
        calls = self.commands([], fail=True)
        self.assertEqual([a[1] for a in calls], ["new","upload","exec","download","stop"])
        self.assertTrue(calls[-2][-1].endswith("latest.pt"))
