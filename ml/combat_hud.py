"""Offline calibration for the farmer-pad 16:10 HUD. No input or device access."""
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np


# Centres measured separately at 1280x800. Regions are (cx, cy, width, height).
# Calibration NEVER uses an E/Q glyph as an anchor; those change during combat.
LAYOUTS = {
    "touch": {
        "anchors": [(1058, 632, 92, 92), (1180, 700, 64, 64), (1180, 552, 60, 62)],
        "E": (936, 700, 96, 96), "Q": (824, 728, 84, 84),
        "attack": (1058, 632, 124, 124),
    },
    "gamepad": {
        "anchors": [(1256, 500, 28, 20), (1256, 572, 28, 22), (1165, 672, 54, 54)],
        "E": (1220, 572, 48, 48), "Q": (1154, 618, 58, 58),
        "attack": (1220, 672, 58, 58),
    },
}


def standard(frame):
    if frame is None or frame.ndim != 3 or frame.shape[2] != 3:
        raise ValueError("Expected BGR frame")
    h, w = frame.shape[:2]
    if w * 5 != h * 8 or h < 600:
        raise ValueError(f"Uncalibrated aspect or resolution: {w}x{h}")
    if h == 800:
        return frame
    return cv2.resize(frame, (1280, 800), interpolation=cv2.INTER_AREA if h > 800 else cv2.INTER_LINEAR)


def crop(frame, box, dx=0, dy=0):
    cx, cy, w, h = box
    x, y = cx + dx - w // 2, cy + dy - h // 2
    if x < 0 or y < 0 or y+h > frame.shape[0] or x+w > frame.shape[1]:
        raise ValueError("HUD crop out of frame")
    return frame[y:y+h, x:x+w]


def detail(frame):
    gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY).astype(np.float32)
    return gray - cv2.GaussianBlur(gray, (13, 13), 2.5)


@dataclass(frozen=True)
class Match:
    layout: str
    score: float
    dx: int
    dy: int
    support: int

    def icon(self, frame, key):
        return crop(frame, LAYOUTS[self.layout][key], self.dx, self.dy)


class Calibrator:
    def __init__(self, references):
        if set(references) != set(LAYOUTS):
            raise ValueError("Need one reviewed reference per layout")
        self.templates = {}
        for mode, ref in references.items():
            roi = detail(standard(ref))
            self.templates[mode] = [crop(roi, b).copy() for b in LAYOUTS[mode]["anchors"]]
            if any(t.std() < 1.0 for t in self.templates[mode]):
                raise ValueError(f"Missing anchor detail for {mode}")

    @classmethod
    def from_dir(cls, folder: Path):
        return cls({k: cv2.imread(str(folder / (k + ".png"))) for k in LAYOUTS})

    def locate(self, frame):
        """Consensus from two or more independent controls. Abstain on conflicting layouts."""
        if frame.shape[:2] != (800, 1280):
            raise ValueError("Normalize before matching")
        # Avoid filtering the entire scene.
        area = detail(frame[420:, 970:])
        results = []
        for mode, templates in self.templates.items():
            maps = []
            for (x, y, w, h), template in zip(LAYOUTS[mode]["anchors"], templates):
                x, y = x - 970 - w // 2, y - 420 - h // 2
                # Keep the common search range inside the right border, including RB/RT.
                region = area[y-20:y+h+20, x-20:x+w+10]
                maps.append(cv2.matchTemplate(region, template, cv2.TM_CCOEFF_NORMED))
            scores = np.stack(maps)
            consensus = np.sort(scores, axis=0)[-2]
            _, score, _, (x, y) = cv2.minMaxLoc(consensus)
            results.append(Match(mode, score, x-20, y-20, int((scores[:, y, x] >= .38).sum())))
        results.sort(key=lambda r: r.score, reverse=True)
        best, other = results
        if best.score < .38 or best.score - other.score < .10:
            return None
        return best
