"""Unit tests for ml/waypoint_annotator.py schema audit & inspection."""
import base64
import json
from pathlib import Path
import tempfile
import unittest

import waypoint_annotator as wa


class AnnotatorTests(unittest.TestCase):
    def test_inspect_and_validate_clean_and_counterfactual_dataset(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            labels = []
            for route in ("bridge", "fork", "hill"):
                rdir = root / route
                rdir.mkdir()
                trace = rdir / "waypoints.jsonl"
                with trace.open("w", encoding="utf8") as out:
                    for tick in (1, 2, 3):
                        out.write(
                            json.dumps(
                                {
                                    "version": 1,
                                    "session": f"s_{route}",
                                    "tick": tick,
                                    "ts": tick * 1000,
                                    "mono_ms": tick * 900,
                                    "mode": "SHADOW",
                                    "outcome": "applied",
                                    "x": float(tick * 5),
                                    "y": 0.0,
                                    "heading_rad": 0.0,
                                    "route_rad": 0.2,
                                    "control_rad": 0.2,
                                    "state": "TRACK",
                                    "reason": "sector",
                                    "rgb48x28": base64.b64encode(bytes(48 * 28 * 3)).decode(),
                                }
                            )
                            + "\n"
                        )
                labels.append(
                    {"trace": f"{route}/waypoints.jsonl", "tick": 1, "route": route, "point": [0.32, 0.68], "scene": "fork"}
                )
                # Counterfactual intent on same frame (tick 1)
                labels.append(
                    {
                        "trace": f"{route}/waypoints.jsonl",
                        "tick": 1,
                        "route": route,
                        "route_rad": -0.65,
                        "points": [[0.72, 0.65], [0.65, 0.65]],
                        "scene": "fork",
                    }
                )
                labels.append(
                    {
                        "trace": f"{route}/waypoints.jsonl",
                        "tick": 3,
                        "route": route,
                        "point": None,
                        "scene": "under_bridge",
                        "failure_reason": "occluded_view",
                    }
                )
            labels_path = root / "labels.jsonl"
            labels_path.write_text("\n".join(json.dumps(r) for r in labels) + "\n", encoding="utf8")

            ins = wa.inspect_overland_dir(root)
            self.assertEqual(ins["session_count"], 3)
            self.assertEqual(ins["total_frames"], 9)

            rep = wa.validate_labels(labels_path)
            self.assertTrue(rep["is_clean"])
            self.assertEqual(rep["route_count"], 3)
            self.assertEqual(rep["valid_point_labels"], 6)
            self.assertEqual(rep["no_point_labels"], 3)
            self.assertEqual(rep["multi_candidate_labels"], 3)
            self.assertEqual(rep["counterfactual_intent_frames"], 3)


if __name__ == "__main__":
    unittest.main()
