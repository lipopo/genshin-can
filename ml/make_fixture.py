"""Small deterministic offline examples for installation checks, not for model selection."""
import argparse
import json
from pathlib import Path


def make_fixture(folder, images=False):
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    if images:
        from PIL import Image
    examples = []
    rows = []
    for session in range(6):
        def state(i):
            x = [0.]*64
            x[1], x[17], x[19], x[20] = 1., .8, .9, 1.
            x[2] = (i-4)*.1
            x[44] = x[60] = .85 if i == 3 else .05
            return x
        for t in range(8):
            wall = t == 3
            rows.append(dict(session=f"demo-{session}", route=f"route-{session}", specialist="example",
                             ts=1+340*t, ts2=1+340*(t+1), s=state(t), s2=state(t+1), m=int(wall),
                             ly=.25 if wall else -1., rx=-.7 if wall else .1*t, lx=0., mask=0 if wall else 128,
                             rt=0., r=3. if t==7 else -.2, terminated=t==7, truncated=False, overridden=False))
            if images:
                name = f"{session}-{t}.png"
                Image.new("RGB", (48,28), (int(wall)*180, session*25, 22*t)).save(folder/name)
                if t>=2:
                    examples.append(dict(frames=[f"{session}-{j}.png" for j in (t-2,t-1,t)],
                                         target12=[float(not wall)]*8+[float(wall),0.,0.,0.],
                                         route=f"route-{session}", hard_negative=wall))
    for filename, items in [("sample.jsonl",rows),("visual.jsonl",examples)]:
        if items:
            (folder/filename).write_text("".join(json.dumps(row)+"\n" for row in items),encoding="utf8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out-dir",type=Path,default=Path("ml/artifacts/demo"))
    parser.add_argument("--images",action="store_true")
    args = parser.parse_args()
    make_fixture(args.out_dir,args.images)
