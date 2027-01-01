"""Stdlib unit tests for JEV Spatial Gather dataset validation, leak-free splitting, teacher rules,
motion calibration, and Colab job packaging."""

import base64
import json
from pathlib import Path
import tempfile
import unittest

import annotate_gather_depth
from audit_gather_shadow import audit, audit_logs, ground_corridor_evidence
import calibrate_gather_motion
import colab_job
from build_gather_temporal_dataset import build_temporal_records, stand_counts, training_splits
import evaluate_gather_motion
import replay_gather_spatial
from validate_gather_spatial_dataset import split_leak_free, validate_spatial_jsonl


def _sample_row(session: str, track: int, frame: int, ox: float, oy: float, **overrides):
    rgb = base64.b64encode(bytes(
        (x * 13 + y * 7 + c) % 256 if 18 <= x < 39 and 4 <= y < 23 else 0
        for y in range(28) for x in range(48) for c in range(3)
    )).decode("ascii")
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
    def test_calibration_uses_confirmed_pulses_and_high_ncc_only(self):
        rows = [_sample_row("motion", 1, i, x, 0, headingObserved=True, hazard=False,
                            yawRad=0, action={"mode": "SPATIAL_SHADOW", "lx": 1.0, "dtMs": 999})
                for i,x in [(1,0), (2,4)]]
        measured = ["gather_shadow_input track=1 frame=1 lx=0 ly=-0.92 rx=0 ms=460"]
        extract = calibrate_gather_motion.extract_shadow_sweeps
        self.assertEqual([], extract(rows, []))
        self.assertEqual([dict(mag=.92, dt_ms=460, dir="forward", disp_units=4)], extract(rows, measured))
        rows[1]["ncc"] = .6
        self.assertEqual([], extract(rows, measured))

    def test_shadow_peak_report_uses_only_paired_accepted_fixes(self):
        lines = [f"gather_peak frame={i} track=2 grid={g} peak={p} accepted={ok} ncc=0.9"
                 for i, (g, p, ok) in enumerate([(4, 3.6, "true"), (1, 4, "true"), (25, 23, "false")])]
        report = audit_logs(lines)["paired_residual_units"]
        self.assertEqual((2, 1), (report["accepted"], report["rejected"]))
        self.assertEqual((1, 1), (report["crossed_up"], report["crossed_down"]))
        self.assertEqual(2.5, report["grid"]["p50"])
        self.assertEqual(4, report["refined"]["p95"])
        with self.assertRaises(ValueError):
            audit_logs([lines[0].replace("0.9", "NaN")])

    def test_corridor_evidence_excludes_receipts_and_includes_collision_radius(self):
        row = _sample_row("a", 1, 1, 10, 20, neighbors=1, proposedStandXY=[4, 1],
                          halfWidth=1.75, error95=1.35)
        values = ground_corridor_evidence([row, dict(row, prompt=True), dict(row, halfWidth=2.5),
                                           dict(row, clearLength=0), dict(row, neighbors=2)], .65)
        self.assertEqual(3, values["metric_stand_candidates"])
        self.assertEqual(2, values["nonempty_corridors"])
        self.assertEqual(1, values["too_narrow_even_before_motion_error"])

    def test_shadow_audit_requires_real_proposals_and_exposes_missing_coverage(self):
        self.assertEqual(audit_logs(["gather_shadow frame=2 id=null reason=TTL_EXPIRED dt=0",
                                     "gather_shadow_guard reason=POSTURE posture=CLIMBING",
                                     "gather_shadow_input track=2 frame=3 lx=0.5"]),
                         {"decisions": 1, "reasons": {"TTL_EXPIRED": 1}, "early_guards": {"CLIMBING": 1}})
        self.assertFalse(audit([])["has_positive_control"])
        action = dict(mode="SPATIAL_SHADOW", proposalOnly=True, sched="PREDICT", dtMs=130, ly=-.4)
        row = _sample_row("ground", 1, 1, 5, 8, action=action, modelUsed=True,
                          headingObserved=True, neighbors=1, hazard=False)
        report = audit([row])
        self.assertTrue(report["has_positive_control"])
        self.assertFalse(audit([dict(row, action=dict(action, ly=0))])["has_positive_control"])
        self.assertFalse(audit([dict(row, action={**action, "ly": 0, "dtMs": 0}),
                                dict(row, track=2, modelUsed=False)])["has_positive_control"])
        self.assertEqual(0, report["illegal_proposals"])
        self.assertEqual(0, report["prohibited_frames"]["posture"])
        for override in ({"nodeId": None}, {"neighbors": 2}, {"posture": "CLIMBING"},
                         {"hazard": True}, {"tMs": 5000}, {"headingObserved": False}):
            self.assertEqual(1, audit([dict(row, **override)])["illegal_proposals"])

    def test_holdout_excludes_transitive_session_and_spatial_neighbors(self):
        rows = [_sample_row(s, i, i, x, 100) for i, (s, x) in enumerate(
            [("a", 0), ("a", 500), ("b", 536), ("c", 800)])]
        parts = split_leak_free(rows, holdout_bbox=(-1, 90, 1, 110))
        self.assertEqual(rows[:3], parts["holdout_region"])
        self.assertEqual(rows[3:], parts["train"])

    def test_training_blocks_empty_or_unsupervised_splits_before_upload(self):
        rows = [_sample_row(str(i), i, 1, i * 100, 0, _can_supervise_stand=i > 1) for i in range(5)]
        with self.assertRaisesRegex(ValueError, "three disjoint"):
            training_splits(rows[:2])
        with self.assertRaisesRegex(ValueError, "nonzero"):
            training_splits(rows, 100)
        self.assertEqual([1, 1, 1], [c["nonzero"] for c in stand_counts(training_splits(rows, 3)).values()])
        rows[-1]["standXY"] = [0, 0]
        with self.assertRaisesRegex(ValueError, "nonzero"):
            training_splits(rows, 3)

    def test_hud_leaks_and_ambiguous_metric_targets_fail_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "invalid.jsonl"
            for patch in ({"ambiguous": True}, {"nodeId": None}, {"neighbors": 2},
                          {"metadata": [{"game_uid": "test"}]}, {"access_token": "test"},
                          {"rawFrame": "test"},
                          {"rgb48x28": base64.b64encode(bytes([9]) * 4032).decode()},
                          {"roi24x24": base64.b64encode(bytes([9]) * 1728).decode(),
                           "roiGeometry": [0, 0, 120, 120, 960, 600]}):
                path.write_text(json.dumps(_sample_row("s", 1, 1, 0, 0, **patch)))
                self.assertFalse(validate_spatial_jsonl(path)["is_clean"], patch)

    def test_only_verified_contiguous_approach_provides_metric_supervision(self):
        def frame(i, x, **kw):
            return _sample_row("s", 1, i, x, 0, standXY=None, proposedStandXY=[99, 99],
                               standSource="UNVERIFIED", captureMs=min(4, i) * 600, neighbors=1,
                               headingObserved=True, hazard=False, **kw)
        seq = [frame(1, 0), frame(2, 4), frame(3, 4, prompt=False), frame(4, 8, prompt=True),
               frame(5, 8, prompt=True, pressedX=True, receiptDelta=1, flags={"success": True})]
        for field, bad in (("receiptDelta", 0), ("nodeId", None), ("ncc", .3), ("hazard", True),
                           ("material", "慕风蘑菇"), ("material", "鸟蛋")):
            invalid = [dict(r) for r in seq]
            invalid[-1][field] = bad
            annotate_gather_depth._label_verified_approach(invalid)
            self.assertTrue(all(r["standXY"] is None for r in invalid))
        annotate_gather_depth._label_verified_approach(seq)
        self.assertEqual([[8, 0], None, [4, 0], [0, 0], None], [r["standXY"] for r in seq])

    def test_replay_inference_never_supervises_its_own_predictions(self):
        raw = _sample_row("a", 1, 1, 0, 0, standSource="UNVERIFIED", standXY=None)
        verified = _sample_row("a", 1, 2, 4, 0, standSource="VERIFIED_RECEIPT", _can_supervise_stand=True)
        a, b = build_temporal_records([raw, verified])
        self.assertFalse(any(a["masks"].values()))
        self.assertEqual(["stand"], [k for k, v in b["masks"].items() if v])
        self.assertEqual(raw["rgb48x28"], b["prev_rgb48x28"])
        self.assertEqual([b], split_leak_free([a, b])["train"])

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
