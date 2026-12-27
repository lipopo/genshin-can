"""Offline regression tests. Run with python -m unittest discover -s ml."""
import json
import tempfile
import unittest
from pathlib import Path

import torch

from argparse import Namespace
from checkpoint import TrainingState
from data_validator import validate_and_slice
from make_fixture import make_fixture
from reward_engine import compute_transition_reward, verify_no_future_leakage
from train_jev_v9_temporal import EpisodeWindowDataset, JevV9TemporalNet, batch_loss, split_groups
from train_tiny_cnn_v5 import FrameStacks, read_manifest


class TrainingTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        make_fixture(self.root, images=True)
        self.source = self.root / "sample.jsonl"
        self.rows = [json.loads(s) for s in self.source.read_text().splitlines()]

    def validate(self, rows):
        self.source.write_text("".join(json.dumps(r)+"\n" for r in rows), encoding="utf8")
        clean = self.root / "cut.jsonl"
        report = validate_and_slice(self.source, clean)
        return report, [json.loads(s) for s in clean.read_text().splitlines()]

    def test_resume_restores_best_and_rejects_changed_dataset(self):
        model = torch.nn.Linear(2, 1)
        optimizer = torch.optim.AdamW(model.parameters())
        args = Namespace(epochs=3, resume=None, seed=42)
        state = TrainingState(self.root, args, "first", model, optimizer)
        state.save(1, .15)
        with torch.no_grad():
            model.bias.add_(1.)
        state.save(2, .3)
        args.resume = state.path
        restored = TrainingState(self.root, args, "first", model, optimizer)
        self.assertEqual(restored.best_epoch, 1)
        self.assertEqual(restored.epoch, 2)
        torch.testing.assert_close(restored.best_weights["bias"]+1, model.bias)
        with self.assertRaises(ValueError):
            TrainingState(self.root, args, "other", model, optimizer)

    def test_clean_groups_and_folds(self):
        report, rows = self.validate(self.rows)
        self.assertTrue(report["is_clean"])
        self.assertEqual(report["episode_count"], 6)
        groups = split_groups([r["route"] for r in rows], 42)
        self.assertEqual(len(set(sum(groups.values(), []))), 6)
        self.assertEqual(sum(map(len, groups.values())), 6)
        with self.assertRaises(ValueError):
            split_groups(["a","b","a"], 42)

    def test_reject_bad_rows_and_cut(self):
        for bad in (None, [], {"r":float("nan")}, {"lx":2}, {"mask":-1}, {"m":11},
                    {"ts2":1}, {"s2":[0]*44}, {"specialist":""}, {"executed":False},
                    {"next_observed":False}, {"truncated":True,"terminated":True}, {"route":[]},
                    {"session":" "}, {"overridden":1}, {"d":1}, {"rt":-.1}):
            with self.subTest(bad=bad):
                row = dict(self.rows[1], **bad) if isinstance(bad, dict) else bad
                report, clean = self.validate([self.rows[0], row, self.rows[2]])
                self.assertFalse(report["is_clean"])
                self.assertEqual(len(clean), 2)
                self.assertEqual(clean[0]["reason"], "DATA_CUT")
                self.assertNotEqual(clean[0]["episode_id"], clean[1]["episode_id"])
                self.assertEqual(len(EpisodeWindowDataset([clean], 4, .99, True)), 0)

    def test_state_or_route_change_cannot_stitch(self):
        for changed in ({"s":[0.]*64}, {"route":"other"}, {"ts":1,"specialist":"other"}):
            report, _ = self.validate([self.rows[0], dict(self.rows[1], **changed)])
            self.assertFalse(report["is_clean"])

    def test_left_padding_and_temporal_causality(self):
        row = dict(self.rows[0], overridden=True, rx=.9, rt=1.)
        x, label, action, info = EpisodeWindowDataset([[row]], 4, .99)[0]
        self.assertEqual(tuple(x.shape), (5,72))
        self.assertTrue((x[:-2] == 0).all())
        self.assertTrue((x[-2,64:] == 0).all())
        torch.testing.assert_close(x[-1,:64], torch.tensor(row["s2"]))
        torch.testing.assert_close(x[-1,64:], action)
        self.assertEqual(label.item(), -1)
        self.assertEqual(info[-1].item(), 1)
        self.assertEqual(action[-1].item(), 1)

    def test_td_uses_observed_next_state_only_when_not_terminal(self):
        torch.manual_seed(23)
        net = JevV9TemporalNet(16,"gru")
        x, label, action, info = [t.unsqueeze(0) for t in EpisodeWindowDataset([self.rows[:8]], 4, .99)[0]]
        changed = x.clone()
        changed[:,-1,:64] = torch.randn(64)
        def loss(window):
            return batch_loss(net, net, (window, label, action, info), "iql", .99).item()
        self.assertEqual(loss(x), loss(changed))
        info[:,1] = 0.
        self.assertNotAlmostEqual(loss(x), loss(changed))

    def test_visual_order_and_route_leakage(self):
        manifest = self.root / "visual.jsonl"
        groups = read_manifest(manifest, 3)
        image, target, _ = FrameStacks(groups["route-0"])[0]
        self.assertEqual(tuple(image.shape), (9,28,48))
        self.assertEqual(len(target), 12)
        self.assertLess(image[2,0,0], image[8,0,0])
        row = json.loads(manifest.read_text().splitlines()[0])
        with manifest.open("a") as f:
            f.write(json.dumps(dict(row, route="another"))+"\n")
        with self.assertRaisesRegex(ValueError, "multiple routes"):
            read_manifest(manifest, 3)

    def test_reward_no_future_action_and_completion(self):
        self.assertTrue(verify_no_future_leakage())
        s = self.rows[0]["s"]
        with self.assertRaises(ValueError):
            compute_transition_reward(s, 0., -1., None, s, terminated=True)
        b = compute_transition_reward(s, 0., -1., None, s, terminated=True, next_distance=10.)
        self.assertEqual(b.completion_bonus, 15.)
        self.assertEqual(compute_transition_reward(s, 0., -1., None, s).completion_bonus, 0.)

    def test_android_candidate_json_exports_valid_schema(self):
        from train_jev_v9_temporal import export_android_json
        from train_tiny_cnn_v5 import TinyVisualTraversabilityV5, export_android_v5_json

        for enc in ("gru", "tcn", "mlp"):
            net = JevV9TemporalNet(hidden_dim=16, encoder=enc).eval()
            out_p = self.root / f"v9_{enc}.json"
            export_android_json(net, seq_len=4, path=out_p)
            data = json.loads(out_p.read_text(encoding="utf8"))
            self.assertEqual(data["encoder"], enc)
            self.assertEqual(data["hidden_dim"], 16)
            self.assertIn("in_proj", data["weights"])
            if enc == "gru":
                self.assertIn("gru", data["weights"])
            elif enc == "tcn":
                self.assertIn("tcn_conv1", data["weights"])

        v5 = TinyVisualTraversabilityV5(stack_frames=3).eval()
        v5_p = self.root / "v5.json"
        export_android_v5_json(v5, stack_frames=3, path=v5_p)
        v5_data = json.loads(v5_p.read_text(encoding="utf8"))
        self.assertEqual(v5_data["stack_frames"], 3)
        self.assertIn("conv1", v5_data["weights"])
        self.assertIn("head_log_var", v5_data["weights"])

    def test_v9_visual_goal_branch_zero_init_invariance_and_export(self):
        from train_jev_v9_temporal import VISUAL_GOAL_DIM, export_android_json

        torch.manual_seed(7)
        base = JevV9TemporalNet(hidden_dim=16, encoder="gru", use_visual_goal=False).eval()
        vis = JevV9TemporalNet(hidden_dim=16, encoder="gru", use_visual_goal=True).eval()
        vis.load_state_dict(base.state_dict(), strict=False)
        x = torch.randn(2, 4, 72)
        vg = torch.randn(2, 4, VISUAL_GOAL_DIM)
        vg[..., 8] = 1.0  # waypointValid=1
        with torch.no_grad():
            o_base = base(x)
            o_vis_zero = vis(x, vg)
            for a, b in zip(o_base, o_vis_zero):
                torch.testing.assert_close(a, b, atol=1e-6, rtol=0)
            # With non-zero visual_proj and valid=0 mask, output must STILL match baseline identically
            vis.visual_proj.weight.fill_(0.5)
            vg_invalid = vg.clone()
            vg_invalid[..., 8] = 0.0
            for a, b in zip(o_base, vis(x, vg_invalid)):
                torch.testing.assert_close(a, b, atol=1e-6, rtol=0)
        out_p = self.root / "v9_visual.json"
        export_android_json(vis, seq_len=4, path=out_p)
        data = json.loads(out_p.read_text(encoding="utf8"))
        self.assertEqual(data["visual_goal_dim"], VISUAL_GOAL_DIM)
        self.assertIn("visual_proj", data["weights"])


if __name__ == "__main__":
    unittest.main()
