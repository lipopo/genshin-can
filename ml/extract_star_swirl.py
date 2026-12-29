"""Turn reviewed touch HUD observations into perception data. Never synthesize gamepad actions."""
import argparse
import csv
import json
import subprocess
from collections import Counter
from pathlib import Path

import cv2
import numpy as np

from combat_hud import Calibrator, standard, crop, LAYOUTS

HERE = Path(__file__).resolve().parent
HEROS = ("vesna", "voyanisha", "anastasia", "odetta")
STATES = ("base", "cooldown", "follow", "empty")
# Relative to the centre of the touch E button, never the Xbox RT centre.
DIAMONDS = ((-20, -44), (0, -50), (20, -44))


def annotations(path):
    out = {}
    with path.open(encoding="utf-8-sig") as f:
        for r in csv.DictReader(f):
            start, end = float(r["start_s"]) * 4, float(r["end_s"]) * 4
            if not (0 <= start < end and start.is_integer() and end.is_integer()):
                raise ValueError(r)
            hero = HEROS.index(r["hero"])
            skill = STATES.index(r["e_state"]) if r["e_state"] else -1
            qi = int(r["qi"]) if r["qi"] else -1
            if r["clip"] not in ("A", "B", "C", "D") or qi not in (-1, 0, 1, 2, 3):
                raise ValueError(r)
            if qi >= 0 and (hero != 0 or skill != (2 if qi > 0 else 3)):
                raise ValueError(r)
            for i in range(int(start), int(end)):
                key = (r["clip"], i)
                if key in out:
                    raise ValueError("Overlapping labels")
                out[key] = [hero, skill, qi]
    return out


def features(frame, match):
    if match.layout != "touch":
        raise ValueError("Touch labels do not apply to gamepad frames")
    # High-frequency responses in the three name strips; no UID, face or full frames.
    x, y = match.dx, match.dy
    parts = []
    for cy in (233, 309, 385):
        roi = crop(frame, (1135, cy, 104, 28), x, y)
        gray = cv2.cvtColor(roi, cv2.COLOR_BGR2GRAY).astype(np.float32)
        hp = gray - cv2.GaussianBlur(gray, (9, 9), 2)
        vec = cv2.resize(hp, (26, 7), interpolation=cv2.INTER_AREA).flatten()
        parts.append(vec / max(4., float(vec.std())))
    icon = match.icon(frame, "E")
    gray = cv2.cvtColor(icon, cv2.COLOR_BGR2GRAY).astype(np.float32)
    parts.append(cv2.resize(gray - cv2.GaussianBlur(gray, (21, 21), 5),
                            (12, 12), interpolation=cv2.INTER_AREA).flatten() / 32)
    b, g, r = icon.astype(np.float32).transpose(2, 0, 1)
    parts.append(np.array([gray.std()/40, (gray > 180).mean()*5,
                           ((g-r > 65) & (g > 185)).mean()*5]))
    ex, ey = LAYOUTS["touch"]["E"][:2]
    for dx, dy in DIAMONDS:
        patch = crop(frame, (ex+dx, ey+dy, 14, 14), x, y).astype(np.float32)
        b, g, r = patch[5:10, 5:10].mean(axis=(0, 1))
        parts.append(np.array([min(g,b)/200, (min(g,b)-r)/150,
                               (min(g,b)-patch[:, :, :2].mean())/90]))
    return np.concatenate(parts).astype(np.float32)


def samples(path):
    # The annotations were read from this exact 4 Hz FFmpeg grid. Use presentation time,
    # not frame_number / average_fps (Android recordings have variable frame rate).
    cmd = ["ffmpeg", "-v", "error", "-nostdin", "-i", str(path), "-vf", "fps=4",
           "-an", "-pix_fmt", "bgr24", "-f", "rawvideo", "-"]
    with subprocess.Popen(cmd, stdout=subprocess.PIPE) as proc:
        while True:
            buf = proc.stdout.read(1280*800*3)
            if not buf:
                break
            yield np.frombuffer(buf, dtype=np.uint8).reshape(800, 1280, 3)
        if proc.wait():
            raise RuntimeError(f"Could not decode {path}")


def write_switch_windows(rows, path):
    """Bracket changes by adjacent reviewed frames only. Never impute through gaps."""
    with path.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["clip", "previous", "next", "last_previous_ms", "first_next_ms"])
        for a, b in zip(rows, rows[1:]):
            if (a["clip"] == b["clip"] and b["time_ms"] - a["time_ms"] == 250
                    and a.get("hero") and b.get("hero") and a["hero"] != b["hero"]):
                writer.writerow([a["clip"], a["hero"], b["hero"], a["time_ms"], b["time_ms"]])


def extract(videos, refs, out):
    labels = annotations(HERE / "star_swirl_labels.csv")
    cal = Calibrator.from_dir(refs)
    out.mkdir(exist_ok=True, parents=True)
    with (HERE.parent / "docs/star_swirl_observations.csv").open(encoding="utf-8-sig") as f:
        segments = list(csv.DictReader(f))
    xs, ys, clips, ms, rows = [], [], [], [], []
    reasons = Counter()
    for clip, path in zip("ABCD", videos, strict=True):
        meta = subprocess.check_output(["ffprobe", "-v", "error", "-select_streams", "v:0",
             "-show_entries", "stream=width,height,duration", "-of", "json", str(path)])
        stream = json.loads(meta)["streams"][0]
        expected = max(float(r["end_s"]) for r in segments if r["clip"] == clip)
        if (stream["width"], stream["height"]) != (1280, 800) or abs(float(stream["duration"])-expected) > .1:
            raise ValueError(f"Wrong clip or layout for {clip}")
        for i, frame in enumerate(samples(path)):
            time = i * 250 + 125
            category = next((r["category"] for r in segments if r["clip"] == clip and
                             float(r["start_s"])*1000 <= time < float(r["end_s"])*1000), "excluded")
            target = labels.get((clip, i))
            match = cal.locate(frame) if target else None
            reason = "unreviewed" if target is None else "no_anchor" if not match else match.layout
            reasons[reason] += 1
            row = dict(clip=clip, time_ms=time, segment=category, status=reason)
            if reason == "touch":
                xs.append(features(frame, match))
                ys.append(target)
                clips.append("ABCD".index(clip))
                ms.append(time)
                hero, skill, qi = target
                row.update(hero=HEROS[hero], e=STATES[skill] if skill >= 0 else None,
                           qi=qi if qi >= 0 else None, match=round(match.score, 3),
                           offset=[match.dx, match.dy])
                icon_dir = out / "icons" / clip
                icon_dir.mkdir(exist_ok=True, parents=True)
                ex, ey = LAYOUTS["touch"]["E"][:2]
                context = crop(frame, (ex, ey-10, 124, 128), match.dx, match.dy)
                for k, image in (("E", match.icon(frame, "E")), ("Q", match.icon(frame, "Q")),
                                 ("E-context", context)):
                    if not cv2.imwrite(str(icon_dir / f"{time:05d}-{k}.png"), image):
                        raise IOError(f"Failed to save {clip} {time} {k}")
            rows.append(row)
    if set(clips) != set(range(4)):
        raise ValueError("No verified touch frames for at least one clip")
    np.savez_compressed(out / "hud.npz", x=np.stack(xs), y=np.array(ys), clip=np.array(clips), ms=np.array(ms))
    (out / "timeline.jsonl").write_text("".join(json.dumps(r)+"\n" for r in rows), encoding="utf-8")
    write_switch_windows(rows, out / "switch_windows.csv")
    print(json.dumps(dict(frames=dict(reasons), labels=len(labels), accepted=len(xs),
                          by_clip=dict(Counter(clips)), dims=len(xs[0]))))


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--videos", nargs=4, type=Path, required=True, metavar="MP4")
    p.add_argument("--references", type=Path, required=True)
    p.add_argument("--out", type=Path, required=True)
    args = p.parse_args()
    extract(args.videos, args.references, args.out)
