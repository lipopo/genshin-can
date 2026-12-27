import base64
import json
import tempfile
import unittest
from pathlib import Path

import torch

from train_tiny_cnn_v5 import export_android_v5_json
from train_waypoint import WaypointNet, cell, read_labels


def fixture(folder):
    labels = []
    for route in ("fork", "bank", "bridge"):
        trace = folder / (route + ".jsonl")
        with trace.open("w", encoding="utf8") as out:
            for tick, shade in ((1, 0), (2, 255), (4, 127)):
                row = dict(tick=tick, session=route, version=1, mono_ms=tick * 900, outcome="applied",
                           heading_rad=0., route_rad=.3,
                           rgb48x28=base64.b64encode(bytes([shade]) * (48*28*3)).decode())
                print(json.dumps(row), file=out)
                labels.append(dict(trace=trace.name, tick=tick, route=route,
                                   point=None if tick == 4 else [.3, .7]))
    path = folder / "labels.jsonl"
    path.write_text("".join(json.dumps(row) + "\n" for row in labels), encoding="utf8")
    return path


class WaypointTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.path = fixture(self.root)

    def test_causal_stacks_and_cuts(self):
        a, b, c = read_labels(self.path, 3)["fork"]
        self.assertTrue((a[0] == -1).all())
        self.assertTrue((b[0][:6] == -1).all() and (b[0][6:] == 1).all())
        self.assertLess(c[0].abs().max(), .01)
        self.assertEqual(a[2], 51)
        self.assertEqual(c[2], 84)

    def test_cannot_split_same_session_or_guess_missing_labels(self):
        rows = self.path.read_text().splitlines()
        self.path.write_text(rows[0] + "\n" + json.dumps(dict(json.loads(rows[1]), route="other")))
        with self.assertRaisesRegex(ValueError, "session"):
            read_labels(self.path, 2)
        for bad in ([.5, .05], [float("nan"), .6], [], [1, .5]):
            with self.assertRaises(ValueError):
                cell(bad)

    def test_direction_and_export(self):
        net = WaypointNet(2).eval()
        with torch.no_grad():
            net.waypoint_context.weight[:, 96:].zero_()
            net.waypoint_context.weight[51, 96] = 10.
            net.waypoint_context.weight[56, 96] = -10.
            logits = net(torch.zeros(2, 6, 28, 48), torch.tensor([[1., 0.], [-1., 0.]]))
        self.assertEqual(tuple(logits.shape), (2, 85))
        self.assertEqual(logits.argmax(1).tolist(), [51, 56])
        path = self.root / "model.json"
        export_android_v5_json(net, 2, path)
        model = json.loads(path.read_text())
        self.assertEqual(model["version"], "jev-v5-waypoint-1")
        self.assertEqual(len(model["weights"]["waypoint_context"]["w"][0]), 98)
        self.assertEqual(len(model["weights"]["waypoint_spatial"]["w"][0]), 48)
