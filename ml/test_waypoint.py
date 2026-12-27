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

    def test_multi_candidate_distribution_and_ablations(self):
        from train_waypoint import target_distribution

        primary, dist = target_distribution({"points": [[0.3, 0.65], [0.7, 0.65]]})
        self.assertAlmostEqual(float(dist.sum()), 1.0, places=5)
        self.assertEqual(int((dist > 0).sum()), 2)
        self.assertGreater(dist[primary], 0.49)

        # no_direction ignores direction vector completely
        net_nodir = WaypointNet(2, use_direction=False, use_spatial=True).eval()
        with torch.no_grad():
            a = net_nodir(torch.zeros(1, 6, 28, 48), torch.tensor([[1.0, 0.0]]))
            b = net_nodir(torch.zeros(1, 6, 28, 48), torch.tensor([[-1.0, 0.0]]))
        torch.testing.assert_close(a, b)

        # higher-resolution candidate (64x36) pools cleanly to 85 logits
        net_hr = WaypointNet(2, use_direction=True, use_spatial=True, in_w=64, in_h=36).eval()
        with torch.no_grad():
            out_hr = net_hr(torch.zeros(1, 6, 36, 64), torch.tensor([[0.0, 1.0]]))
        self.assertEqual(tuple(out_hr.shape), (1, 85))
