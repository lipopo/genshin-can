#!/usr/bin/env python3
"""Collect and assemble privacy-desensitized spatial gather datasets from real device runs.

Reads local capture directories (screenshots + `brain_live.log`) and/or pulled on-device
`gather_spatial_replay.jsonl`, masks out UID, chat, party names, and the obtained-item toast
strip `[x < 18, y in 8..21]` on 48x28 context tensors so post-pickup receipts NEVER leak into
visual observation inputs (`docs/GATHER_3D_VISION.md`).
"""

from __future__ import annotations

import argparse
import base64
import csv
import json
import math
import re
from pathlib import Path
from typing import Any

from PIL import Image


GPS_RE = re.compile(r"GPS tick=(\d+)\s+pos=\((-?\d+),(-?\d+)\)\s+ncc=([\d.]+)\s+rem=(\d+)")
PLAN_POS_RE = re.compile(r"gather_plan\s+ms=\d+\s+pos=\((-?[\d.]+),(-?[\d.]+)\)\s+ncc=([\d.]+)")
TARGET_RE = re.compile(r"gather_target\s+(\S+)\s+#(\d+)\s+\((-?[\d.]+),(-?[\d.]+)\)")
GLINT_RE = re.compile(r"gather_glint\s+id=(\d+)\s+phase=(\S+)\s+fx=([\d.]+)\s+fy=([\d.]+).*?d=([\d.]+)")
PROMPT_RE = re.compile(r"gather_prompt=(.*?)\s+want=(\S+)\s+d=(\d+)(?:\s+climb=(\w+))?")
PRESS_RE = re.compile(r"gather_press\s+id=(\d+)\s+item=(\S+)(?:\s+climb=(\w+))?")
RECEIPT_RE = re.compile(r"gather_receipt\s+item=(\S+)\s+before=(\d+)\s+now=(\d+)\s+ms=(-?\d+)")
CLIMB_RE = re.compile(r"gather_climb=(\S+)\s+id=(\d+)\s+d=([\d.]+)")
PROBE_RE = re.compile(r"gather_probe\s+d=([\d.]+)\s+ncc=([\d.]+).*?phase=(\S+).*?att=(\S+)")

WALL_MATERIALS = {"慕风蘑菇", "琉璃袋", "清心", "劫波莲", "石珀", "夜泊石"}


def mask_context_48x28_without_toast(img: Image.Image) -> bytes:
    """Exact Python mirror of GatherSpatialReplayLogger.maskContext48x28WithoutToast."""
    rgb = img.convert("RGB").resize((48, 28), Image.Resampling.BILINEAR)
    px = rgb.load()
    out = bytearray(48 * 28 * 3)
    idx = 0
    for y in range(28):
        for x in range(48):
            masked_hud = (
                y < 4
                or y >= 23
                or x >= 39
                or x < 4
                or (x < 12 and y < 11)
                or (x < 18 and 8 <= y <= 21)
            )
            if not masked_hud:
                r, g, b = px[x, y]
                out[idx] = r
                out[idx + 1] = g
                out[idx + 2] = b
            idx += 3
    return bytes(out)


def extract_desensitized_roi_24x24(img: Image.Image, u: float, v: float) -> bytes:
    """Exact Python mirror of GatherSpatialReplayLogger.extractDesensitizedRoi24x24."""
    rgb = img.convert("RGB")
    w, h = rgb.size
    box = max(24, int(min(w, h) * 0.22))
    half = box // 2
    cx = int(min(0.9, max(0.1, u)) * w)
    cy = int(min(0.9, max(0.1, v)) * h)
    x0 = max(0, min(w - box, cx - half))
    y0 = max(0, min(h - box, cy - half))
    crop_w = min(box, w - x0)
    crop_h = min(box, h - y0)
    sub = rgb.crop((x0, y0, x0 + crop_w, y0 + crop_h)).resize((24, 24), Image.Resampling.BILINEAR)
    px = sub.load()
    out = bytearray(24 * 24 * 3)
    idx = 0
    for iy in range(24):
        for ix in range(24):
            gx = (x0 + (ix + 0.5) * crop_w / 24.0) / w
            gy = (y0 + (iy + 0.5) * crop_h / 24.0) / h
            sensitive = (
                gy < 0.12
                or gy > 0.84
                or gx > 0.81
                or (gx < 0.24 and gy < 0.36)
                or (gx < 0.38 and 0.28 <= gy <= 0.76)
            )
            if not sensitive:
                r, g, b = px[ix, iy]
                out[idx] = r
                out[idx + 1] = g
                out[idx + 2] = b
            idx += 3
    return bytes(out)


def load_catalog_ambiguity(catalog_csv: Path, radius: float = 6.0) -> set[int]:
    """Identify catalog nodes that have another same-material node within `radius` world units."""
    if not catalog_csv.is_file():
        return set()
    by_mat: dict[str, list[tuple[int, float, float]]] = {}
    with catalog_csv.open(encoding="utf-8") as fh:
        for row in csv.reader(fh):
            if len(row) < 4:
                continue
            try:
                nid, mat, x, y = int(row[0]), row[1], float(row[2]), float(row[3])
            except ValueError:
                continue
            by_mat.setdefault(mat, []).append((nid, x, y))

    ambiguous_ids: set[int] = set()
    for pts in by_mat.values():
        for i in range(len(pts)):
            id_a, ax, ay = pts[i]
            for j in range(i + 1, len(pts)):
                id_b, bx, by = pts[j]
                if math.hypot(ax - bx, ay - by) <= radius:
                    ambiguous_ids.add(id_a)
                    ambiguous_ids.add(id_b)
    return ambiguous_ids


def collect_from_run_dirs(
    run_dirs: list[Path],
    catalog_csv: Path,
    existing_jsonl: list[Path] | None = None,
) -> list[dict[str, Any]]:
    ambiguous_nodes = load_catalog_ambiguity(catalog_csv)
    collected: list[dict[str, Any]] = []

    for jp in existing_jsonl or []:
        if jp.is_file():
            for line in jp.read_text(encoding="utf-8").splitlines():
                if line.strip():
                    collected.append(json.loads(line))

    for run_dir in run_dirs:
        log_path = run_dir / "brain_live.log"
        if not log_path.is_file():
            continue
        session = run_dir.name
        pngs = sorted(run_dir.glob("t*s.png"), key=lambda p: int(re.sub(r"\D", "", p.stem) or "0"))
        if not pngs:
            continue

        cur_mat = "风车菊"
        cur_node = 0
        cur_tx, cur_ty = 0.0, 0.0
        last_px, last_py, last_ncc = 0.0, 0.0, 0.0
        has_gps = False
        track_id = 0
        events: list[dict[str, Any]] = []

        for line in log_path.read_text(encoding="utf-8", errors="ignore").splitlines():
            m_t = TARGET_RE.search(line)
            if m_t:
                cur_mat = m_t.group(1)
                cur_node = int(m_t.group(2))
                cur_tx, cur_ty = float(m_t.group(3)), float(m_t.group(4))
                track_id += 1
                continue
            m_plan = PLAN_POS_RE.search(line)
            if m_plan:
                last_px = float(m_plan.group(1))
                last_py = float(m_plan.group(2))
                last_ncc = float(m_plan.group(3))
                has_gps = True
                continue
            m_gps = GPS_RE.search(line)
            if m_gps:
                last_px = float(m_gps.group(2))
                last_py = float(m_gps.group(3))
                last_ncc = float(m_gps.group(4))
                has_gps = True
                continue
            if not has_gps:
                continue
            m_g = GLINT_RE.search(line)
            if m_g and cur_node > 0:
                events.append({
                    "kind": "glint",
                    "track": max(1, track_id),
                    "node": cur_node,
                    "mat": cur_mat,
                    "tx": cur_tx,
                    "ty": cur_ty,
                    "px": last_px,
                    "py": last_py,
                    "ncc": last_ncc,
                    "u": float(m_g.group(3)),
                    "v": float(m_g.group(4)),
                    "dist": float(m_g.group(5)),
                    "climb": False,
                    "prompt": False,
                    "receipt": None,
                })
                continue
            m_p = PROMPT_RE.search(line)
            if m_p and cur_node > 0 and m_p.group(1).strip() == cur_mat:
                events.append({
                    "kind": "prompt",
                    "track": max(1, track_id),
                    "node": cur_node,
                    "mat": cur_mat,
                    "tx": cur_tx,
                    "ty": cur_ty,
                    "px": last_px,
                    "py": last_py,
                    "ncc": last_ncc,
                    "u": 0.52,
                    "v": 0.62 if m_p.group(4) != "true" else 0.42,
                    "dist": float(m_p.group(3)),
                    "climb": m_p.group(4) == "true",
                    "prompt": True,
                    "receipt": None,
                })
                continue
            m_rc = RECEIPT_RE.search(line)
            if m_rc and events:
                delta = int(m_rc.group(3)) - int(m_rc.group(2))
                if delta > 0:
                    events[-1]["receipt"] = delta
                continue
            m_c = CLIMB_RE.search(line)
            if m_c and cur_node > 0:
                events.append({
                    "kind": "climb_stall",
                    "track": max(1, track_id),
                    "node": cur_node,
                    "mat": cur_mat,
                    "tx": cur_tx,
                    "ty": cur_ty,
                    "px": last_px,
                    "py": last_py,
                    "ncc": last_ncc,
                    "u": None,
                    "v": None,
                    "dist": float(m_c.group(3)),
                    "climb": True,
                    "prompt": False,
                    "receipt": None,
                })
                continue
            m_pr = PROBE_RE.search(line)
            if m_pr and cur_node > 0:
                events.append({
                    "kind": f"probe_{m_pr.group(3)}",
                    "track": max(1, track_id),
                    "node": cur_node,
                    "mat": cur_mat,
                    "tx": cur_tx,
                    "ty": cur_ty,
                    "px": last_px,
                    "py": last_py,
                    "ncc": float(m_pr.group(2)),
                    "u": None,
                    "v": None,
                    "dist": float(m_pr.group(1)),
                    "climb": False,
                    "prompt": False,
                    "receipt": None,
                })

        # Pair extracted events with available desensitized session frames
        for idx, ev in enumerate(events):
            png = pngs[min(idx * len(pngs) // max(1, len(events)), len(pngs) - 1)]
            with Image.open(png) as im:
                ctx_bytes = mask_context_48x28_without_toast(im)
                u, v = ev["u"], ev["v"]
                roi_bytes = extract_desensitized_roi_24x24(im, u, v) if u is not None and v is not None else None

            node_id = ev["node"]
            is_amb = node_id in ambiguous_nodes
            is_wall = ev["mat"] in WALL_MATERIALS
            if ev["prompt"] and not ev["climb"]:
                surface, height = "GROUND", "SAME_LEVEL"
            elif ev["prompt"] and ev["climb"] and is_wall:
                surface, height = "WALL", "SAME_LEVEL"
            elif ev["kind"] == "climb_stall" and not is_wall:
                # Character climbed statue/fence, NOT evidence target is ABOVE!
                surface, height = "UNKNOWN", "UNKNOWN"
            elif is_wall and u is not None and v is not None and v < 0.42:
                surface, height = "WALL", "ABOVE"
            elif not is_wall and u is not None and v is not None and v >= 0.50:
                surface, height = "GROUND", "SAME_LEVEL"
            else:
                surface, height = "UNKNOWN", "UNKNOWN"

            dx = ev["tx"] - ev["px"]
            dy = ev["ty"] - ev["py"]
            dist = math.hypot(dx, dy)
            yaw = math.atan2(dy, dx) if dist > 0.1 else 0.0
            metric_ok = (not is_amb) and ev["ncc"] >= 0.72 and dist <= 18.0 and u is not None
            scale_src = "MINIMAP_PARALLAX" if metric_ok else ("UNSCALED_RELATIVE" if u is not None else "NONE")

            stand_xy = None
            target_xy = None
            if metric_ok:
                target_xy = [round(dx, 4), round(dy, 4)]
                if ev["prompt"] and surface == "GROUND":
                    stand_xy = [0.0, 0.0]
                elif dist > 1.6 and surface == "GROUND" and height == "SAME_LEVEL":
                    backoff = 1.55
                    stand_xy = [round(dx - backoff * math.cos(yaw), 4), round(dy - backoff * math.sin(yaw), 4)]

            t_ms = (idx + 1) * 800
            row: dict[str, Any] = {
                "schema": 1,
                "session": session,
                "frame": idx + 1,
                "tMs": t_ms,
                "mapId": 2,
                "layer": 0,
                "originXY": [round(ev["px"], 3), round(ev["py"], 3)],
                "playerXY": [round(ev["px"], 3), round(ev["py"], 3)],
                "ncc": round(ev["ncc"], 4),
                "yawRad": round(yaw, 4),
                "headingRad": round(yaw, 4),
                "posture": "CLIMBING" if ev["climb"] else "GROUNDED",
                "track": ev["track"],
                "nodeId": None if is_amb else node_id,
                "ambiguous": is_amb,
                "material": ev["mat"],
                "anchorUV": [round(u, 4), round(v, 4)] if u is not None and v is not None else None,
                "visibility": "VISIBLE" if u is not None else "NOT_VISIBLE",
                "occlusion": 0.0 if u is not None else 1.0,
                "surface": surface,
                "height": height,
                "heightUnits": None,
                "relDepth": round(min(0.95, max(0.05, dist / 20.0)), 4) if u is not None else None,
                "accessibility": "CLIMB_REQUIRED" if surface == "WALL" else ("DIRECT_WALK" if surface == "GROUND" else "UNKNOWN"),
                "scaleSource": scale_src,
                "catalogOffsetXY": [round(dx, 4), round(dy, 4)],
                "targetXY": target_xy,
                "standXY": stand_xy,
                "clearLength": round(max(1.2, min(10.0, dist)), 3) if surface == "GROUND" else 0.0,
                "halfWidth": 2.1 if surface == "GROUND" else 0.0,
                "confidence": 0.88 if ev["prompt"] else (0.72 if u is not None else 0.25),
                "error95": 1.25 if metric_ok else None,
                "yawErrorRad": 0.06,
                "observedAtMs": t_ms,
                "validUntilMs": t_ms + 750,
                "prompt": ev["prompt"],
                "pressedX": ev["receipt"] is not None,
                "receiptDelta": ev["receipt"],
                "rgb48x28": base64.b64encode(ctx_bytes).decode("ascii"),
            }
            if roi_bytes is not None:
                row["roi24x24"] = base64.b64encode(roi_bytes).decode("ascii")
            collected.append(row)

    return collected


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Collect desensitized spatial gather dataset")
    parser.add_argument("--run-dirs", nargs="*", default=[], help="Local field-run capture directories")
    parser.add_argument("--replay-jsonl", nargs="*", default=[], help="On-device gather_spatial_replay.jsonl files")
    parser.add_argument("--catalog", default="app/src/main/assets/map/gather_surface.csv")
    parser.add_argument("--out", required=True, help="Output JSONL path")
    args = parser.parse_args(argv)

    rows = collect_from_run_dirs(
        [Path(d) for d in args.run_dirs],
        Path(args.catalog),
        [Path(j) for j in args.replay_jsonl],
    )
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w", encoding="utf-8") as fh:
        for r in rows:
            fh.write(json.dumps(r, ensure_ascii=False) + "\n")
    print(json.dumps({"written": len(rows), "out": str(out)}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
