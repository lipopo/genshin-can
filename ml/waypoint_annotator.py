#!/usr/bin/env python3
"""Visual waypoint dataset annotation server, schema validator & statistics auditor.

Supports:
1. `validate`: Verify `labels.jsonl` + referenced `waypoints.jsonl` traces for schema compliance,
   cross-route leakage, class balance, scene coverage, and counterfactual route-intent pairs.
2. `inspect`: Summarize raw `build/overland/*/waypoints.jsonl` sessions (frame count, outcomes,
   spatial coverage, candidate/reject breakdown) ready for annotation.
3. `serve`: Launch a local zero-dependency web UI (masked 48x28 RGB + 12x7 grid + route bearing
   arrow + prev/next frames + multi-candidate & counterfactual route_rad tagging) writing directly
   into `labels.jsonl`.
"""
from __future__ import annotations

import argparse
import base64
from collections import Counter
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import math
from pathlib import Path
from urllib.parse import urlparse

SCENE_TYPES = (
    "road", "fork", "bend", "bridge_entry", "bridge_deck", "under_bridge",
    "waterside", "slope", "wall", "climbable", "obstacle", "cliff",
    "occluded", "night_weather", "statue", "spin_stall",
)

FAILURE_REASONS = (
    "", "wall_blocked", "water_hazard", "dropoff_cliff", "occluded_view",
    "under_bridge_mismatch", "spin_in_place", "stalled_escape", "missing_heading",
)


def valid_point(pt) -> bool:
    if pt is None:
        return True
    if not isinstance(pt, list) or len(pt) != 2:
        return False
    if not all(type(v) in (int, float) and math.isfinite(v) and 0 <= v < 1 for v in pt):
        return False
    x, y = int(pt[0] * 12), int(pt[1] * 7)
    return 1 <= x <= 10 and 3 <= y <= 5


def inspect_overland_dir(root: Path) -> dict:
    sessions = []
    total_frames = 0
    applied_frames = 0
    states = Counter()
    reasons = Counter()
    for wp_file in sorted(root.glob("**/waypoints.jsonl")):
        rows = [json.loads(l) for l in wp_file.read_text(encoding="utf-8-sig").splitlines() if l.strip()]
        if not rows:
            continue
        applied = sum(1 for r in rows if r.get("outcome") == "applied")
        xs = [r["x"] for r in rows if "x" in r]
        ys = [r["y"] for r in rows if "y" in r]
        for r in rows:
            states[str(r.get("state", "UNKNOWN"))] += 1
            reasons[str(r.get("reason", ""))] += 1
        total_frames += len(rows)
        applied_frames += applied
        sessions.append({
            "path": str(wp_file),
            "session": rows[0].get("session", ""),
            "mode": rows[0].get("mode", ""),
            "frames": len(rows),
            "applied": applied,
            "start_xy": [round(xs[0], 1), round(ys[0], 1)] if xs else None,
            "end_xy": [round(xs[-1], 1), round(ys[-1], 1)] if xs else None,
            "displacement": round(math.hypot(xs[-1] - xs[0], ys[-1] - ys[0]), 1) if len(xs) >= 2 else 0.0,
        })
    return {
        "root": str(root),
        "session_count": len(sessions),
        "total_frames": total_frames,
        "applied_frames": applied_frames,
        "states": dict(states),
        "reasons": dict(reasons),
        "sessions": sessions,
    }


def validate_labels(labels_path: Path) -> dict:
    root = labels_path.resolve().parent
    traces_cache: dict[Path, dict[int, dict]] = {}
    session_routes: dict[str, str] = {}
    route_counts = Counter()
    scene_counts = Counter()
    failure_counts = Counter()
    frame_intents: dict[tuple[str, int], set[float]] = {}
    errors: list[str] = []
    valid_points = 0
    no_points = 0
    multi_points = 0
    total = 0

    for lineno, line in enumerate(labels_path.read_text(encoding="utf-8-sig").splitlines(), 1):
        if not line.strip():
            continue
        total += 1
        try:
            row = json.loads(line)
        except json.JSONDecodeError as exc:
            errors.append(f"line {lineno}: malformed JSON ({exc})")
            continue
        route = row.get("route")
        tick = row.get("tick")
        rel_trace = row.get("trace")
        if not isinstance(route, str) or not route.strip():
            errors.append(f"line {lineno}: missing route")
            continue
        if type(tick) is not int or tick < 0:
            errors.append(f"line {lineno}: invalid tick")
            continue
        if not isinstance(rel_trace, str) or not rel_trace.strip():
            errors.append(f"line {lineno}: missing trace")
            continue
        trace_path = (root / rel_trace).resolve()
        if not trace_path.is_file():
            errors.append(f"line {lineno}: trace not found ({rel_trace})")
            continue
        if trace_path not in traces_cache:
            tdict = {}
            for tl in trace_path.read_text(encoding="utf-8-sig").splitlines():
                if tl.strip():
                    tr = json.loads(tl)
                    tdict[tr["tick"]] = tr
            traces_cache[trace_path] = tdict
        if tick not in traces_cache[trace_path]:
            errors.append(f"line {lineno}: tick {tick} missing from {rel_trace}")
            continue
        trow = traces_cache[trace_path][tick]
        sess = trow.get("session", "")
        if session_routes.setdefault(sess, route) != route:
            errors.append(f"line {lineno}: session {sess} leaked across multiple routes")
            continue

        if "points" in row and row["points"] is not None:
            pts = row["points"]
            if not isinstance(pts, list) or not pts or not all(p is not None and valid_point(p) for p in pts):
                errors.append(f"line {lineno}: invalid points array")
                continue
            multi_points += 1
            valid_points += 1
        elif "point" not in row or not valid_point(row["point"]):
            errors.append(f"line {lineno}: invalid point")
            continue
        elif row["point"] is None:
            no_points += 1
        else:
            valid_points += 1

        route_counts[route] += 1
        scene_counts[str(row.get("scene", "untagged"))] += 1
        if row.get("failure_reason"):
            failure_counts[str(row["failure_reason"])] += 1
        intent_rad = round(float(row.get("route_rad", trow.get("route_rad", 0.0))), 3)
        frame_intents.setdefault((rel_trace, tick), set()).add(intent_rad)

    counterfactual_frames = sum(1 for intents in frame_intents.values() if len(intents) >= 2)
    return {
        "labels_file": str(labels_path),
        "total_labels": total,
        "valid_point_labels": valid_points,
        "no_point_labels": no_points,
        "multi_candidate_labels": multi_points,
        "route_count": len(route_counts),
        "routes": dict(route_counts),
        "scenes": dict(scene_counts),
        "failure_reasons": dict(failure_counts),
        "counterfactual_intent_frames": counterfactual_frames,
        "is_clean": len(errors) == 0 and len(route_counts) >= 3 and valid_points > 0 and no_points > 0,
        "errors": errors[:25],
    }


HTML_UI = """<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8"/>
<title>Jev V5 Visual Waypoint Annotator</title>
<style>
  body { background:#0f1420; color:#e6edf7; font-family:system-ui,sans-serif; margin:16px; }
  .row { display:flex; gap:16px; align-items:flex-start; flex-wrap:wrap; }
  .card { background:#182032; border:1px solid #2b3854; border-radius:10px; padding:12px; }
  canvas { image-rendering:pixelated; border:1px solid #4a608a; cursor:crosshair; }
  button, select, input { background:#24304a; color:#eef3fb; border:1px solid #3f527a; border-radius:6px; padding:6px 10px; margin:2px; }
  button.primary { background:#c6922c; color:#111; font-weight:700; }
  button.danger { background:#9b2836; }
  .meta { font-family:monospace; font-size:12px; color:#9eb2d4; white-space:pre-wrap; }
</style>
</head>
<body>
<h2>Jev V5 脱敏视觉航点标注台 (48×28 RGB · 12×7 Ground Grid)</h2>
<div class="row">
  <div class="card">
    <canvas id="main" width="576" height="336"></canvas>
    <div style="margin-top:8px;">
      <button onclick="step(-1)">← 上一帧</button>
      <button onclick="step(1)">下一帧 →</button>
      <button class="danger" onclick="markNoPoint()">标记无安全航点 (null)</button>
      <button onclick="addCounterfactual()">添加反向路线意图对照</button>
      <button class="primary" onclick="saveLabel()">保存标注</button>
    </div>
    <div style="margin-top:8px;">
      <span>前序/后续帧对比:</span><br/>
      <canvas id="prev2" width="144" height="84"></canvas>
      <canvas id="prev1" width="144" height="84"></canvas>
      <canvas id="next1" width="144" height="84"></canvas>
    </div>
  </div>
  <div class="card" style="min-width:320px;">
    <div>Route 分组: <input id="route" value="route_01" size="18"/></div>
    <div>场景类别: <select id="scene"></select></div>
    <div>失败原因: <select id="failure"></select></div>
    <div>路线方位偏移 (deg, 可选对照): <input id="routeOffset" type="number" value="0" step="15" style="width:70px"/></div>
    <div id="pts" class="meta" style="margin-top:8px;">点击画布内绿框 [col 1..10, row 3..5] 标记主航点；Shift+点击追加多候选点。</div>
    <div id="info" class="meta" style="margin-top:8px;"></div>
  </div>
</div>
<script>
const SCENES = __SCENES__;
const FAILURES = __FAILURES__;
let FRAMES = [], IDX = 0, SELECTED = [];
for (const s of SCENES) { const o = document.createElement('option'); o.value=s; o.textContent=s; document.getElementById('scene').appendChild(o); }
for (const f of FAILURES) { const o = document.createElement('option'); o.value=f; o.textContent=f||'(无)'; document.getElementById('failure').appendChild(o); }

function drawRgb(canvas, b64, overlay) {
  const ctx = canvas.getContext('2d');
  ctx.clearRect(0, 0, canvas.width, canvas.height);
  if (!b64) return;
  const bin = atob(b64);
  const off = document.createElement('canvas'); off.width=48; off.height=28;
  const octx = off.getContext('2d');
  const img = octx.createImageData(48, 28);
  for (let i=0, j=0; i<bin.length; i+=3, j+=4) {
    img.data[j]=bin.charCodeAt(i); img.data[j+1]=bin.charCodeAt(i+1); img.data[j+2]=bin.charCodeAt(i+2); img.data[j+3]=255;
  }
  octx.putImageData(img, 0, 0);
  ctx.imageSmoothingEnabled = false;
  ctx.drawImage(off, 0, 0, canvas.width, canvas.height);
  if (!overlay) return;
  const cw = canvas.width / 12, ch = canvas.height / 7;
  ctx.strokeStyle = 'rgba(255,255,255,0.22)';
  for (let x=0; x<=12; x++) { ctx.beginPath(); ctx.moveTo(x*cw,0); ctx.lineTo(x*cw,canvas.height); ctx.stroke(); }
  for (let y=0; y<=7; y++) { ctx.beginPath(); ctx.moveTo(0,y*ch); ctx.lineTo(canvas.width,y*ch); ctx.stroke(); }
  ctx.strokeStyle = '#38d399'; ctx.lineWidth = 2;
  ctx.strokeRect(1*cw, 3*ch, 10*cw, 3*ch);
  // Route bearing arrow
  const f = FRAMES[IDX];
  const offRad = (parseFloat(document.getElementById('routeOffset').value)||0) * Math.PI / 180;
  let d = (f.route_rad + offRad) - f.heading_rad;
  while (d > Math.PI) d -= 2*Math.PI; while (d < -Math.PI) d += 2*Math.PI;
  const ax = canvas.width/2, ay = canvas.height*0.88;
  ctx.strokeStyle = '#ffd166'; ctx.lineWidth = 3;
  ctx.beginPath(); ctx.moveTo(ax, ay); ctx.lineTo(ax + Math.sin(d)*110, ay - Math.cos(d)*90); ctx.stroke();
  for (const pt of SELECTED) {
    ctx.fillStyle = '#ff4d6d';
    ctx.beginPath(); ctx.arc(pt[0]*canvas.width, pt[1]*canvas.height, 7, 0, 2*Math.PI); ctx.fill();
  }
}

function render() {
  if (!FRAMES.length) return;
  const f = FRAMES[IDX];
  drawRgb(document.getElementById('main'), f.rgb48x28, true);
  drawRgb(document.getElementById('prev2'), FRAMES[IDX-2]?.rgb48x28, false);
  drawRgb(document.getElementById('prev1'), FRAMES[IDX-1]?.rgb48x28, false);
  drawRgb(document.getElementById('next1'), FRAMES[IDX+1]?.rgb48x28, false);
  document.getElementById('info').textContent =
    `Frame ${IDX+1}/${FRAMES.length} | tick=${f.tick} | xy=(${f.x.toFixed(1)},${f.y.toFixed(1)})\\n` +
    `state=${f.state} reason=${f.reason} outcome=${f.outcome}\\n` +
    `heading=${(f.heading_rad*180/Math.PI).toFixed(1)}° route=${(f.route_rad*180/Math.PI).toFixed(1)}°`;
  document.getElementById('pts').textContent = SELECTED.length ? JSON.stringify(SELECTED) : '当前: 无安全航点 (null) 或等待点击';
}

document.getElementById('main').addEventListener('click', (e) => {
  const r = e.target.getBoundingClientRect();
  const u = (e.clientX - r.left) / r.width, v = (e.clientY - r.top) / r.height;
  const gx = Math.floor(u*12), gy = Math.floor(v*7);
  if (gx < 1 || gx > 10 || gy < 3 || gy > 5) return alert('请点击绿色有效地面区域 [col 1..10, row 3..5]');
  const pt = [Number(u.toFixed(4)), Number(v.toFixed(4))];
  if (e.shiftKey) SELECTED.push(pt); else SELECTED = [pt];
  render();
});
function step(d) { IDX = Math.max(0, Math.min(FRAMES.length-1, IDX+d)); SELECTED = []; render(); }
function markNoPoint() { SELECTED = []; saveLabel(true); }
function addCounterfactual() { document.getElementById('routeOffset').value = (parseFloat(document.getElementById('routeOffset').value)||0) >= 0 ? -45 : 45; render(); }
async function saveLabel(forceNull=false) {
  const f = FRAMES[IDX];
  const offRad = (parseFloat(document.getElementById('routeOffset').value)||0) * Math.PI / 180;
  const payload = {
    tick: f.tick, route: document.getElementById('route').value,
    scene: document.getElementById('scene').value,
    failure_reason: document.getElementById('failure').value || undefined,
    point: (forceNull || !SELECTED.length) ? null : SELECTED[0],
  };
  if (!forceNull && SELECTED.length > 1) payload.points = SELECTED;
  if (Math.abs(offRad) > 1e-4) payload.route_rad = Number((f.route_rad + offRad).toFixed(4));
  await fetch('/api/label', {method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(payload)});
  step(1);
}
fetch('/api/frames').then(r=>r.json()).then(d=>{ FRAMES=d.frames; document.getElementById('route').value=d.default_route; render(); });
</script>
</body></html>
"""


def serve_annotator(trace_path: Path, labels_path: Path, route_name: str, port: int) -> None:
    frames = [json.loads(l) for l in trace_path.read_text(encoding="utf-8-sig").splitlines() if l.strip()]
    rel_trace = str(trace_path.resolve().relative_to(labels_path.resolve().parent))

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            p = urlparse(self.path).path
            if p == "/api/frames":
                body = json.dumps({"frames": frames, "default_route": route_name}).encode("utf-8")
                self.send_response(200); self.send_header("Content-Type", "application/json"); self.end_headers()
                self.wfile.write(body)
            else:
                html = HTML_UI.replace("__SCENES__", json.dumps(SCENE_TYPES)).replace("__FAILURES__", json.dumps(FAILURE_REASONS))
                self.send_response(200); self.send_header("Content-Type", "text/html; charset=utf-8"); self.end_headers()
                self.wfile.write(html.encode("utf-8"))

        def do_POST(self):
            if urlparse(self.path).path == "/api/label":
                length = int(self.headers.get("Content-Length", "0"))
                data = json.loads(self.rfile.read(length).decode("utf-8"))
                data["trace"] = rel_trace
                labels_path.parent.mkdir(parents=True, exist_ok=True)
                with labels_path.open("a", encoding="utf-8") as out:
                    out.write(json.dumps(data, ensure_ascii=False) + "\n")
                self.send_response(200); self.end_headers(); self.wfile.write(b'{"ok":true}')

    print(f"Serving Jev V5 Waypoint Annotator on http://127.0.0.1:{port} ({len(frames)} frames -> {labels_path})")
    HTTPServer(("127.0.0.1", port), Handler).serve_forever()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)
    p_ins = sub.add_parser("inspect", help="Audit raw overland waypoint sessions")
    p_ins.add_argument("overland_dir", type=Path)
    p_val = sub.add_parser("validate", help="Validate labels.jsonl dataset integrity and balance")
    p_val.add_argument("labels", type=Path)
    p_srv = sub.add_parser("serve", help="Start local browser annotation UI")
    p_srv.add_argument("--trace", type=Path, required=True)
    p_srv.add_argument("--labels", type=Path, required=True)
    p_srv.add_argument("--route", required=True)
    p_srv.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    if args.cmd == "inspect":
        print(json.dumps(inspect_overland_dir(args.overland_dir), indent=2, ensure_ascii=False))
    elif args.cmd == "validate":
        rep = validate_labels(args.labels)
        print(json.dumps(rep, indent=2, ensure_ascii=False))
        if not rep["is_clean"]:
            raise SystemExit(1)
    elif args.cmd == "serve":
        serve_annotator(args.trace, args.labels, args.route, args.port)


if __name__ == "__main__":
    main()
