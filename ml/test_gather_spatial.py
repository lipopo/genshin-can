"""Stdlib unit tests for JEV Spatial Gather dataset validation, leak-free splitting, teacher rules,
motion calibration, and Colab job packaging."""

import base64
import json
from pathlib import Path
import tempfile
import unittest

import annotate_gather_depth
import calibrate_gather_motion
import colab_job
import evaluate_gather_motion
import replay_gather_spatial
from validate_gather_spatial_dataset import split_leak_free, validate_spatial_jsonl


def _sample_row(session: str, track: int, frame: int, ox: float, oy: float, **overrides):
    rgb = base64.b64encode(bytes([120, 150, 90]) * (48 * 28)).decode("ascii")
    row = {
        "schema": 1,
        "session": session,
        "frame": frame,
        "tMs": frame * 500,
        "mapId": 2,
        "layer": 0,
        "originXY": [ox, oy],
        "playerXY": [ox, oy],
        "ncc": 0.88,
        "yawRad": 0.1,
        "headingRad": 0.1,
        "posture": "GROUNDED",
        "track": track,
        "nodeId": 1000 + track,
        "ambiguous": False,
        "material": "风车菊",
        "anchorUV": [0.55, 0.64],
        "visibility": "VISIBLE",
        "occlusion": 0.0,
        "surface": "GROUND",
        "height": "SAME_LEVEL",
        "heightUnits": None,
        "relDepth": 0.35,
        "accessibility": "DIRECT_WALK",
        "scaleSource": "MINIMAP_PARALLAX",
        "targetXY": [4.5, 0.8],
        "standXY": [3.0, 0.5],
        "clearLength": 5.5,
        "halfWidth": 2.0,
        "confidence": 0.85,
        "error95": 1.1,
        "yawErrorRad": 0.05,
        "observedAtMs": frame * 500,
        "validUntilMs": frame * 500 + 800,
        "prompt": frame % 3 == 0,
        "pressedX": False,
        "receiptDelta": 1 if frame % 3 == 0 else None,
        "rgb48x28": rgb,
    }
    row.update(overrides)
    return row


class GatherSpatialPipelineTests(unittest.TestCase):
    def test_validator_rejects_unscaled_stand_and_deduplicates(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "bad.jsonl"
            bad = _sample_row("s1", 1, 1, 100.0, 200.0, scaleSource="UNSCALED_RELATIVE", standXY=[2.0, 1.0])
            p.write_text(json.dumps(bad) + "\n", encoding="utf-8")
            rep = validate_spatial_jsonl(p)
            self.assertFalse(rep["is_clean"])
            self.assertEqual(1, rep["error_count"])

            good_p = Path(tmp) / "good.jsonl"
            r1 = _sample_row("s1", 1, 1, 100.0, 200.0)
            r1_dup = _sample_row("s1", 1, 1, 100.0, 200.0)
            r_amb = _sample_row("s2", 2, 1, 500.0, 600.0, nodeId=None, ambiguous=True, standXY=None, scaleSource="UNSCALED_RELATIVE")
            good_p.write_text("\n".join(json.dumps(x) for x in (r1, r1_dup, r_amb)) + "\n", encoding="utf-8")
            rep2 = validate_spatial_jsonl(good_p)
            self.assertTrue(rep2["is_clean"])
            self.assertEqual(2, rep2["valid_rows"])
            self.assertEqual(1, rep2["duplicates_dropped"])
            self.assertEqual(1, rep2["metric_stand_eligible"])

    def test_leak_free_split_keeps_overlapping_spatial_clusters_together(self):
        # Sessions s1 and s2 occur at the exact same Windrise coordinates -> MUST land in the same split!
        rows = [
            _sample_row("s1", 1, 1, 500.0, 380.0),
            _sample_row("s2", 1, 1, 505.0, 382.0),  # 5.4u away from s1!
            _sample_row("s3", 2, 1, -200.0, 150.0),
            _sample_row("s4", 3, 1, 1200.0, -400.0),
            _sample_row("s5", 4, 1, -900.0, 950.0),
        ]
        splits = split_leak_free(rows, cluster_radius_units=36.0, seed=42)
        where = {}
        for split_name, items in splits.items():
            for it in items:
                where[it["session"]] = split_name
        self.assertEqual(where["s1"], where["s2"])

    def test_teacher_annotator_clears_statue_climb_false_above_and_unscaled_stand(self):
        with tempfile.TemporaryDirectory() as tmp:
            inp = Path(tmp) / "in.jsonl"
            out = Path(tmp) / "out.jsonl"
            statue_climb = _sample_row(
                "windrise", 1, 1, 512.0, 384.0,
                posture="CLIMBING", surface="UNKNOWN", height="ABOVE",
                prompt=False, scaleSource="CALIBRATED_MOTION", standXY=[2.0, 2.0]
            )
            pure_turn = _sample_row(
                "windrise", 1, 2, 512.1, 384.1,
                posture="GROUNDED", surface="GROUND", height="SAME_LEVEL",
                prompt=False, scaleSource="CALIBRATED_MOTION", standXY=[2.0, 2.0]
            )
            inp.write_text(json.dumps(statue_climb) + "\n" + json.dumps(pure_turn) + "\n", encoding="utf-8")
            rep = annotate_gather_depth.annotate_dataset(inp, out)
            self.assertEqual(2, rep["annotated_rows"])
            annotated = [json.loads(l) for l in out.read_text(encoding="utf-8").splitlines() if l.strip()]
            self.assertEqual("UNKNOWN", annotated[0]["height"])
            self.assertIsNone(annotated[1]["standXY"])
            self.assertEqual("UNSCALED_RELATIVE", annotated[1]["scaleSource"])

    def test_motion_calibration_and_colab_spatial_dry_run(self):
        sweeps = [
            {"mag": 0.35, "dt_ms": 1200, "disp_units": 3.9, "dir": "forward"},
            {"mag": 0.65, "dt_ms": 900, "disp_units": 6.4, "dir": "forward"},
            {"mag": 1.00, "dt_ms": 800, "disp_units": 8.4, "dir": "forward"},
        ]
        profile, _ = calibrate_gather_motion.fit_calibration_from_samples(sweeps)
        speeds = profile["speedTable"]["walkRunUnitsPerSec"]
        self.assertTrue(all(speeds[i] <= speeds[i + 1] for i in range(len(speeds) - 1)))

        eval_rep = evaluate_gather_motion.evaluate_motion_profile(
            Path(__file__).resolve().parent.parent / "app/src/main/assets/models/motion_calibration_v1.json"
        )
        self.assertTrue(eval_rep["endpoint_boundary_ok"])
        self.assertLess(eval_rep["quintic_mean_overshoot_u"], eval_rep["legacy_mean_overshoot_u"])

        with tempfile.TemporaryDirectory() as tmp:
            ds = Path(tmp) / "spatial.jsonl"
            rows = [_sample_row(f"sess_{i // 3}", i // 3, (i % 3) + 1, (i // 3) * 120.0, 100.0) for i in range(12)]
            ds.write_text("\n".join(json.dumps(r) for r in rows) + "\n", encoding="utf-8")
            abcd = replay_gather_spatial.replay_four_regimes(ds)
            self.assertGreater(abcd["d_vs_c_vision_call_reduction_pct"], 40.0)

            # Verify colab_job.py --spatial-gather packaging
            class DummyArgs:
                hud_data = None
                dataset = None
                manifest = None
                waypoint_labels = None
                combat_data = None
                spatial_gather = ds
                spatial_ablation = "full"
                demo = None
                backbone = None
                resume = None
                epochs = 10
                batch_size = 16
                seed = 42

            bundle = Path(tmp) / "job.zip"
            colab_job.package(DummyArgs(), bundle)
            self.assertTrue(bundle.is_file() and bundle.stat().st_size > 1000)


if __name__ == "__main__":
    unittest.main()
