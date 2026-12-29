"""Offline calibration tests. No game captures or Colab session are required."""
import csv
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
import zipfile

import numpy as np
import colab_job
from train_hud_probe import load_data, score

try:
    import cv2
except ImportError:
    cv2 = None
else:
    from combat_hud import LAYOUTS, Calibrator, standard, crop
    from extract_star_swirl import annotations, features, write_switch_windows


@unittest.skipUnless(cv2, "Install requirements-hud.txt to run image tests")
class HudTest(unittest.TestCase):
    def setUp(self):
        self.blank = np.zeros((800, 1280, 3), np.uint8)
        rng = np.random.default_rng(4)
        self.refs = {}
        for layout, spec in LAYOUTS.items():
            frame = self.blank.copy()
            for box in spec["anchors"]:
                patch = crop(frame, box)
                patch[:] = rng.integers(0, 255, patch.shape, dtype=np.uint8)
            self.refs[layout] = frame
        self.cal = Calibrator(self.refs)

    def test_anchor_consensus_and_independent_icon_positions(self):
        for layout, (x, y) in {"gamepad": (1220, 572), "touch": (936, 700)}.items():
            frame = self.refs[layout].copy()
            crop(frame, LAYOUTS[layout]["anchors"][0])[:] = 0
            frame[y, x] = 255
            shifted = np.roll(frame, (-7, 4), axis=(0, 1))
            hit = self.cal.locate(shifted)
            self.assertEqual((layout, 4, -7, 2), (hit.layout, hit.dx, hit.dy, hit.support))
            icon = hit.icon(shifted, "E")
            self.assertEqual(255, icon[len(icon)//2, len(icon)//2, 0])
            if layout == "touch":
                self.assertEqual((702,), features(shifted, hit).shape)
            else:
                with self.assertRaises(ValueError):
                    features(shifted, hit)

    def test_missing_and_conflicting_controls(self):
        self.assertIsNone(self.cal.locate(self.blank))
        self.assertIsNone(self.cal.locate(np.maximum(*self.refs.values())))
        frame = self.refs["touch"].copy()
        for box in LAYOUTS["touch"]["anchors"][:2]:
            crop(frame, box)[:] = 0
        self.assertIsNone(self.cal.locate(frame))
        with self.assertRaises(ValueError):
            Calibrator(dict(self.refs, touch=self.blank))
        with self.assertRaises(ValueError):
            standard(self.blank[:720])
        with self.assertRaises(ValueError):
            standard(self.blank[::2, ::2])

    def test_reviewed_intervals_and_switch_gaps(self):
        rows = annotations(Path(__file__).with_name("star_swirl_labels.csv"))
        self.assertEqual(257, len(rows))
        self.assertEqual([0, 2, 2], rows["A", 214])
        self.assertEqual([0, 3, 0], rows["A", 220])
        self.assertEqual([2, -1, -1], rows["D", 170])
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "changes.csv"
            write_switch_windows([dict(clip=c, time_ms=t, hero=h) for c, t, h in
                                  [("A", 125, "a"), ("A", 375, "b"), ("A", 875, "a"),
                                   ("B", 1125, "b"), ("B", 1375, None), ("B", 1625, "c")]], path)
            with path.open() as f:
                self.assertEqual([["A", "a", "b", "125", "375"]], list(csv.reader(f))[1:])


class HudTrainingTest(unittest.TestCase):
    def test_missing_labels_are_masked(self):
        result = score(np.array([[0, 2, 1], [0, 2, 0]]), np.array([[0, -1, -1], [1, 2, 1]]))
        self.assertEqual(1, result["skill"]["n"])
        self.assertEqual(0, result["qi"]["correct"])
        self.assertEqual(.5, result["hero"]["balanced_acc"])

    def test_bundle_excludes_recordings_and_checks_shapes(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            data = directory / "hud.npz"
            (directory / "private.mp4").touch()
            args = SimpleNamespace(hud_data=data, backbone=None, resume=None, epochs=2, seed=42)
            np.savez(data, x=np.zeros((4, 702)), y=np.zeros((4, 3), int), clip=np.arange(4), ms=np.zeros(4, int))
            load_data(data)
            colab_job.package(args, directory / "bundle.zip")
            with zipfile.ZipFile(directory / "bundle.zip") as z:
                self.assertEqual({"requirements.txt", "train_hud_probe.py", "hud.npz"}, set(z.namelist()))
            self.assertEqual("train_hud_probe.py", colab_job.command(args)[0][0])
            np.savez(data, x=np.zeros((4, 3)), y=np.zeros((4, 3), int), clip=np.arange(4), ms=np.zeros(4, int))
            with self.assertRaises(ValueError):
                load_data(data)
