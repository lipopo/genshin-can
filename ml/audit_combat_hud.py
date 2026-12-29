"""Compare reviewed 16:10 touch and controller frames. Output excludes the UID strip."""
import argparse
from pathlib import Path

import cv2
import numpy as np

from combat_hud import Calibrator, LAYOUTS, standard


def panel(raw, cal, expected):
    frame = standard(raw)
    match = cal.locate(frame)
    if not match or match.layout != expected:
        raise ValueError(f"Cannot confirm {expected} controls")
    h, w = raw.shape[:2]
    scale = h / 800
    result = np.full((415, 580, 3), (34, 26, 20), dtype=np.uint8)
    result[58:388, 10:570] = frame[440:770, 720:]
    title = f'{expected.upper()}    {w} x {h}    anchors {match.support}/3'
    cv2.putText(result, title, (18, 36), 0, .65, (245, 245, 245), 1, cv2.LINE_AA)
    for key, colour, col in (('E', (62, 238, 255), 15), ('Q', (227, 250, 93), 185),
                             ('attack', (255, 181, 227), 355)):
        x, y, width, height = LAYOUTS[expected][key]
        x, y = x+match.dx, y+match.dy
        cx, cy = round(scale*x), round(scale*y)
        # Local independent circle check in native pixels. A failure is not a new calibration.
        size = round(scale*width)
        d = round(size*.66)
        roi = raw[cy-d:cy+d, cx-d:cx+d]
        circles = cv2.HoughCircles(cv2.cvtColor(roi, cv2.COLOR_BGR2GRAY),
                                   cv2.HOUGH_GRADIENT, 1.2, 20, param1=64, param2=20,
                                   minRadius=int(size*.35), maxRadius=int(size*.56))
        measured = None
        if circles is not None:
            measured = np.round(circles[0, 0, :2] + [cx-d, cy-d], 1)
        print(expected, key, 'expected', (cx, cy), 'circle', measured)
        x, y = x-710, y-382
        cv2.rectangle(result, (x-width//2, y-height//2), (x+width//2, y+height//2), colour, 2)
        cv2.putText(result, key, (x-width//2, y-height//2-7), 0, .56, colour, 2, cv2.LINE_AA)
        cv2.putText(result, f'{key} ({cx},{cy})', (col, 407), 0, .47, colour, 1, cv2.LINE_AA)
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--references', required=True, type=Path)
    parser.add_argument('--touch', required=True, type=Path)
    parser.add_argument('--gamepad', required=True, type=Path)
    parser.add_argument('--out', required=True, type=Path)
    args = parser.parse_args()
    cal = Calibrator.from_dir(args.references)
    panels = [panel(cv2.imread(str(getattr(args, layout))), cal, layout) for layout in LAYOUTS]
    args.out.parent.mkdir(parents=True, exist_ok=True)
    if not cv2.imwrite(str(args.out), np.hstack(panels)):
        raise IOError(args.out)
