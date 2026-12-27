"""Fit a small stall predictor from Jev v2 observations, never from imitation targets."""
import argparse
import collections
import json
import math
import random
from pathlib import Path


def features(s):
    return [1., min(1., abs(s[56]) * 4)]


def samples(rows, horizon=12):
    # Target is a proxy: almost no net change AND high local revisit in future observations.
    # Do not bridge scene resets or windows of missing telemetry.
    for i in range(0, len(rows) - horizon, 1):
        window = rows[i:i + horizon + 1]
        if any(a['ts2'] != b['ts'] or a['d'] or a['session'] != b['session']
               for a, b in zip(window, window[1:])):
            continue
        if any(len(a['s']) != 64 or not all(map(math.isfinite, a['s'])) for a in window):
            continue
        state = window[0]['s']
        if state[55] < .01:
            continue
        future = [a['s'] for a in window[-4:]]
        if all(s[55] >= .8 and abs(s[56]) < .09 for s in future):
            yield features(state), 1
        elif all(abs(s[56]) > .14 or s[55] < .65 for s in future):
            yield features(state), 0


def score(x, w):
    z = sum(a * b for a, b in zip(x, w))
    return 1 / (1 + math.exp(-max(-30., min(30., z))))


def fit(data):
    rng = random.Random(17)
    labels = [[x for x, y in data if y == k] for k in range(2)]
    if min(map(len, labels)) < 10:
        raise ValueError("Need both stalled and moving sequences")
    w = [0.] * len(data[0][0])
    for i in range(16000):
        y = i % 2
        x = rng.choice(labels[y])
        error = score(x, w) - y
        rate = .08 / (1 + i / 5000)
        w = [v - rate * (error * a + .002 * v) for v, a in zip(w, x)]
    return w


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('replay', type=Path)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    sessions = collections.defaultdict(list)
    for line in args.replay.read_text(encoding='utf-8-sig').splitlines():
        if line.strip():
            row = json.loads(line)
            sessions[row['session']].append(row)
    split = list(sessions.values())
    train = [pair for rows in split[:-1] for pair in samples(rows)]
    test = list(samples(split[-1]))
    weights = fit(train)
    print('training', collections.Counter(y for _, y in train))
    print('held-out session (label, prediction)', collections.Counter(
        (y, int(score(x, weights) >= .65)) for x, y in test))
    print(weights)
    if args.output:
        args.output.write_text(json.dumps(dict(version=1, weights=weights), indent=2) + '\n')


if __name__ == '__main__':
    main()
