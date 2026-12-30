#!/usr/bin/env python3
"""Build a privacy-safe (desensitized) offline gather replay pack from local device captures.

Masks UID (bottom-right) and chat (bottom-left) regions before copying frames into
a local gitignored directory (e.g. build/gather-replay-desensitized/), and extracts
real gather_prompt / gather_press / gather_receipt transcripts into gather_receipts.jsonl
for offline replay via:

  ./gradlew :app:testDebugUnitTest -PdeviceFrames=build/gather-replay-desensitized --tests "*DeviceFrameProbeTest*"

Raw screenshots and UIDs are never written to the repository.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any

from PIL import Image, ImageDraw


UID_BOX = (0.82, 0.93, 1.00, 1.00)
CHAT_BOX = (0.00, 0.86, 0.22, 1.00)

PROMPT_RE = re.compile(r"gather_prompt=(.*?)\s+want=(\S+)\s+d=(\d+)(?:\s+climb=(\w+))?")
PRESS_RE = re.compile(r"gather_press\s+id=(\d+)\s+item=(\S+)(?:\s+climb=(\w+))?")
RECEIPT_RE = re.compile(
    r"gather_receipt\s+item=(\S+)\s+before=(\d+)\s+now=(\d+)\s+ms=(-?\d+)\s+lines=\[(.*?)\]"
)
RESULT_RE = re.compile(r"gather_result=(RECEIPT|UNVERIFIED|EMPTY|BLOCKED)\s+id=(\d+)\s+item=(\S+)")


def mask_frame(src: Path, dst: Path) -> dict[str, list[int]]:
    """Black-out UID and chat corners and save desensitized PNG."""
    with Image.open(src) as img:
        rgb = img.convert("RGB")
        w, h = rgb.size
        draw = ImageDraw.Draw(rgb)
        boxes: dict[str, list[int]] = {}
        for name, (x0, y0, x1, y1) in (("uid", UID_BOX), ("chat", CHAT_BOX)):
            rect = [int(w * x0), int(h * y0), int(w * x1), int(h * y1)]
            draw.rectangle(rect, fill=(0, 0, 0))
            boxes[name] = rect
        dst.parent.mkdir(parents=True, exist_ok=True)
        rgb.save(dst, format="PNG")
    return boxes


def parse_gather_log(log_path: Path, session_name: str) -> list[dict[str, Any]]:
    """Extract structured prompt and receipt verification episodes from TeyvatBrain log."""
    records: list[dict[str, Any]] = []
    if not log_path.is_file():
        return records

    pending_press: dict[str, Any] | None = None
    for raw_line in log_path.read_text(encoding="utf-8", errors="ignore").splitlines():
        m_prompt = PROMPT_RE.search(raw_line)
        if m_prompt:
            label = m_prompt.group(1).strip()
            want = m_prompt.group(2).strip()
            dist = int(m_prompt.group(3))
            climb = m_prompt.group(4) == "true"
            if label:
                records.append({
                    "kind": "prompt",
                    "session": session_name,
                    "row": label,
                    "want": want,
                    "distance": dist,
                    "climb": climb,
                })
            continue

        m_press = PRESS_RE.search(raw_line)
        if m_press:
            pending_press = {
                "kind": "receipt",
                "session": session_name,
                "node_id": int(m_press.group(1)),
                "item": m_press.group(2),
                "climb": m_press.group(3) == "true",
                "before_count": 0,
                "observations": [],
                "expected_result": None,
            }
            continue

        m_rc = RECEIPT_RE.search(raw_line)
        if m_rc and pending_press is not None and m_rc.group(1) == pending_press["item"]:
            lines_raw = m_rc.group(5).strip()
            lines = [s.strip() for s in lines_raw.split(", ") if s.strip()] if lines_raw else []
            if not pending_press["observations"]:
                pending_press["before_count"] = int(m_rc.group(2))
            pending_press["observations"].append({
                "before": int(m_rc.group(2)),
                "now": int(m_rc.group(3)),
                "ms": int(m_rc.group(4)),
                "lines": lines,
            })
            continue

        m_res = RESULT_RE.search(raw_line)
        if m_res and pending_press is not None and int(m_res.group(2)) == pending_press["node_id"]:
            pending_press["expected_result"] = m_res.group(1)
            records.append(pending_press)
            pending_press = None

    return records


def build_pack(input_dirs: list[Path], out_dir: Path, max_frames_per_dir: int = 3) -> dict[str, int]:
    out_dir.mkdir(parents=True, exist_ok=True)
    frame_rows: list[str] = []
    all_records: list[dict[str, Any]] = []
    frames_written = 0

    for run_dir in input_dirs:
        if not run_dir.is_dir():
            continue
        session = run_dir.name
        pngs = sorted(run_dir.glob("*.png"))
        # Sample evenly up to max_frames_per_dir
        if len(pngs) > max_frames_per_dir:
            step = max(1, len(pngs) // max_frames_per_dir)
            selected = pngs[::step][:max_frames_per_dir]
        else:
            selected = pngs
        for idx, png in enumerate(selected):
            out_name = f"frame_{session}_{idx:02d}.png"
            mask_frame(png, out_dir / out_name)
            frame_rows.append(f"{out_name},OPEN_WORLD_GAMEPAD")
            frames_written += 1

        all_records.extend(parse_gather_log(run_dir / "brain_live.log", session))

    # Write gather.csv only for gameplay frames if requested; write gather_receipts.jsonl always.
    receipts_path = out_dir / "gather_receipts.jsonl"
    with receipts_path.open("w", encoding="utf-8") as fh:
        for rec in all_records:
            fh.write(json.dumps(rec, ensure_ascii=False) + "\n")

    manifest = {
        "frames_desensitized": frames_written,
        "prompt_events": sum(1 for r in all_records if r["kind"] == "prompt"),
        "receipt_episodes": sum(1 for r in all_records if r["kind"] == "receipt"),
        "uid_box": list(UID_BOX),
        "chat_box": list(CHAT_BOX),
    }
    (out_dir / "manifest.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")
    return manifest


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Create desensitized gather replay pack for DeviceFrameProbeTest")
    parser.add_argument("--inputs", nargs="+", required=True, help="Local capture directories containing *.png and brain_live.log")
    parser.add_argument("--out", default="build/gather-replay-desensitized", help="Output directory (gitignored)")
    parser.add_argument("--max-frames", type=int, default=3, help="Max desensitized frames sampled per input directory")
    args = parser.parse_args(argv)

    manifest = build_pack([Path(p) for p in args.inputs], Path(args.out), args.max_frames)
    print(json.dumps(manifest, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
