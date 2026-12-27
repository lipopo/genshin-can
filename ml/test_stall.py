import unittest
from data_validator import stalled_targets
from train_stall import samples


def row(t):
    s = [0.] * 64
    s[55] = 1.
    return dict(s=s, ts=t, ts2=t+1, session="a", d=0, overridden=True,
                lx=0., ly=.1, rx=.84, r=-1., terminated=False)


class StallTest(unittest.TestCase):
    def test_repeated_failure_is_not_a_target(self):
        rows = [row(t) for t in range(20)]
        rows[8]["r"] = 2.
        rows[-1]["terminated"] = True
        self.assertEqual(stalled_targets(rows), set(range(8)) | set(range(9, 19)))
        for r in rows:
            r["s"][23] = 1
        self.assertFalse(stalled_targets(rows))

    def test_no_target_across_cut(self):
        rows = [row(t) for t in range(13)]
        self.assertEqual(len(list(samples(rows))), 1)
        rows[6]["ts2"] += 5
        self.assertFalse(list(samples(rows)))
        rows[6] = row(6)
        rows[6]["session"] = "b"
        self.assertFalse(list(samples(rows)))

    def test_moving_examples_are_kept(self):
        rows = [row(t) for t in range(13)]
        for r in rows:
            r.update(ly=-1., rx=0.)
            r["s"][56] = .35
        self.assertFalse(stalled_targets(rows))
        self.assertEqual(list(samples(rows))[0][1], 0)
