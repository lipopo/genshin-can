"""Stdlib unit tests for JEV-MoE V1 Colab packaging, validation, and dry-run pipeline."""

import base64
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

import colab_job


def _write_mini_datasets(tmp: Path) -> tuple[Path, Path, Path]:
    # 1. Mini 64D nav replay across 3 sessions
    nav_p = tmp / "nav.jsonl"
    nav_rows = []
    for s_idx in range(3):
        for step in range(4):
            nav_rows.append({
                "s": [0.1 * step] * 64,
                "s2": [0.1 * (step + 1)] * 64,
                "m": step % 11,
                "rx": 0.1,
                "ly": -0.8,
                "lx": 0.0,
                "mask": 0,
                "rt": 0.0,
                "r": 0.5,
                "terminated": step == 3,
                "truncated": False,
                "session": f"nav_s{s_idx}",
                "specialist": "traversal_jev",
                "ts": 1000 + step * 350,
                "ts2": 1000 + (step + 1) * 350,
            })
    nav_p.write_text("\n".join(json.dumps(r) for r in nav_rows) + "\n", encoding="utf-8")

    # 2. Mini combat_v2 replay across 3 sessions
    cbt_p = tmp / "combat.jsonl"
    cbt_rows = []
    for s_idx in range(3):
        for step in range(4):
            cbt_rows.append({
                "schema": "combat_v2",
                "session": f"cbt_s{s_idx}",
                "camp": "风起地",
                "mono_ms": 2000 + step * 400,
                "encounter": 1,
                "executed": True,
                "obs": [0.2] * 64,
                "action_idx": step % 11,
                "lx": 0.0,
                "ly": -0.5,
                "rx": 0.0,
                "terminated": step == 3,
            })
    cbt_p.write_text("\n".join(json.dumps(r) for r in cbt_rows) + "\n", encoding="utf-8")

    # 3. Mini schema-v1 spatial replay across 3 disjoint clusters/sessions
    sp_p = tmp / "spatial.jsonl"
    rgb = bytearray(48 * 28 * 3)
    for y in range(4, 23):
        for x in range(18, 39):
            i = (y * 48 + x) * 3
            rgb[i : i + 3] = bytes([110, 140, 80])
    rgb_b64 = base64.b64encode(bytes(rgb)).decode("ascii")
    sp_rows = []
    for s_idx in range(3):
        ox = s_idx * 150.0
        for fr in (1, 2, 3):
            sp_rows.append({
                "schema": 1,
                "session": f"sp_s{s_idx}",
                "frame": fr,
                "tMs": fr * 500,
                "mapId": 2,
                "layer": 0,
                "originXY": [ox, 100.0],
                "playerXY": [ox, 100.0],
                "ncc": 0.88,
                "yawRad": 0.0,
                "headingRad": 0.0,
                "posture": "GROUNDED",
                "track": 1,
                "nodeId": 100 + s_idx,
                "ambiguous": False,
                "material": "风车菊",
                "anchorUV": [0.55, 0.62],
                "visibility": "VISIBLE",
                "occlusion": 0.0,
                "surface": "GROUND",
                "height": "SAME_LEVEL",
                "heightUnits": None,
                "relDepth": 0.35,
                "accessibility": "DIRECT_WALK",
                "scaleSource": "UNSCALED_RELATIVE",
                "targetXY": None,
                "standXY": None,
                "clearLength": 4.0,
                "halfWidth": 2.0,
                "confidence": 0.82,
                "error95": None,
                "yawErrorRad": 0.06,
                "observedAtMs": fr * 500,
                "validUntilMs": fr * 500 + 800,
                "prompt": False,
                "pressedX": False,
                "receiptDelta": None,
                "rgb48x28": rgb_b64,
            })
    sp_p.write_text("\n".join(json.dumps(r) for r in sp_rows) + "\n", encoding="utf-8")
    return nav_p, cbt_p, sp_p


class UnifiedMoEJobTests(unittest.TestCase):
    def test_colab_unified_moe_packaging_and_command(self):
        with tempfile.TemporaryDirectory() as tmp_str:
            tmp = Path(tmp_str)
            nav_p, cbt_p, sp_p = _write_mini_datasets(tmp)

            class DummyArgs:
                hud_data = None
                dataset = None
                manifest = None
                waypoint_labels = None
                combat_data = None
                spatial_gather = None
                unified_moe = True
                moe_nav = nav_p
                moe_combat = cbt_p
                moe_spatial = sp_p
                moe_arch = "moe"
                moe_experts = 6
                moe_top_k = 2
                demo = None
                backbone = None
                resume = None
                epochs = 12
                batch_size = 32
                seq_len = 8
                seed = 42

            args = DummyArgs()
            bundle = tmp / "moe_job.zip"
            colab_job.package(args, bundle)
            self.assertTrue(bundle.is_file())
            with zipfile.ZipFile(bundle) as zf:
                names = set(zf.namelist())
                self.assertIn("train_jev_unified_moe.py", names)
                self.assertIn("export_jev_moe_android.py", names)
                self.assertIn("moe_nav.jsonl", names)
                self.assertIn("moe_combat.jsonl", names)
                self.assertIn("moe_spatial.jsonl", names)

            params, folder, files = colab_job.command(args)
            self.assertEqual("train_jev_unified_moe.py", params[0])
            self.assertIn("jev_unified_moe_v1_int8.json", files)
            self.assertIn("jev_unified_moe_parity.json", files)
            self.assertEqual("jev_moe_v2_moe_iql_e6k2_42", folder)
            self.assertIn("--rl-algo", params)

    def test_self_supervised_rl_derives_physical_walkable_wall_and_water_labels(self):
        import self_supervised_rl as ssrl

        s0 = [0.0] * 64
        s_walk = [0.0] * 64
        s_walk[13] = 0.25  # motionFlow
        s_walk[17] = 0.90  # stamina
        sig_walk = ssrl.derive_nav_self_supervised_signals({"s": s0, "s2": s_walk, "ly": -0.9, "rx": 0.0, "r": 0.1})
        self.assertTrue(sig_walk["valid"])
        self.assertEqual(1.0, sig_walk["targets12"][7])
        self.assertEqual(0.0, sig_walk["targets12"][8])
        self.assertGreater(sig_walk["intrinsic_r"], 0.1)

        s_wall = [0.0] * 64
        s_wall[13] = 0.01
        s_wall[15] = 0.80  # stuck
        s_wall[23] = 1.0   # climbing
        s_wall[17] = 0.10  # low stamina
        sig_wall = ssrl.derive_nav_self_supervised_signals({"s": s0, "s2": s_wall, "ly": -0.9, "rx": 0.0, "r": 0.0})
        self.assertEqual(0.0, sig_wall["targets12"][7])
        self.assertEqual(1.0, sig_wall["targets12"][8])
        self.assertLess(sig_wall["intrinsic_r"], 0.0)


if __name__ == "__main__":
    unittest.main()
