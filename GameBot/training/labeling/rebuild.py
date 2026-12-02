"""Re-apply my reviewed decisions to a video's candidates and write the YOLO dataset (labels in full-resolution frames).
usage: python3 rebuild.py <video_dir>    (needs <dir>/tiles.json from tilecand.py)"""
import json, os, random, shutil, sys
import numpy as np, cv2
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from teamcolor import team_color
SETS = {  # reviewed by eye on the review sheets; n1 uses the unfiltered candidate numbering, the others the "enemy-colour" subset numbering
 "n1": {"mode": "all", "TP": {1,2,4,10,11,17,18,20,21,22,23,24,25,26,29,31,32,34,35,36,37,38,39,40,41,43,45}, "FP": {5,6,7,8,9,14,16,28,33,42,46,47}, "AMB": {0,3,12,13,15,19,27,30,44}},
 "n2": {"mode": "E", "TP": {1,2,4,5,7,11,15,16,17,20,29}, "FP": {3,6,14,18,19,21,23,30,31,33,35,37,38,39,40}, "AMB": {0,8,9,10,12,13,22,24,25,26,27,28,32,34,36}},
 "n3": {"mode": "E", "TP": {3,4,7,16,18,22}, "FP": {8,9,12,17,19,23}, "AMB": {0,1,2,5,6,10,11,13,14,15,20,21}},
 "n4": {"mode": "E", "TP": {6,8,9,10,11,12,13,14,16,18,19,21,24,25,27,29}, "FP": {0,1,2,3,4,5,7,15,28}, "AMB": {17,20,22,23,26}},
 "n5": {"mode": "E", "TP": {0,3,11}, "FP": {6,8,10,15,21,24,25}, "AMB": {1,2,4,5,7,9,12,13,14,16,17,18,19,20,22,23,26,27,28,29,30,31,32}},
}
# (frame, score, box height px) of tiles I saw on the sheets, to prove the candidate numbering is identical after a rebuild
ANCHORS = {"n1": {1: ("0018", .86, 140), 4: ("0020", .83, 213), 17: ("0136", .80, 49), 43: ("0305", .82, 137), 47: ("0417", .28, 105)},
           "n2": {0: ("0009", .86, 296), 5: ("0037", .89, 174), 24: ("0229", .87, 166), 40: ("0337", .26, 250)},
           "n3": {3: ("0105", .68, 172), 16: ("0241", .74, 260)}, "n4": {6: ("0047", .76, 164), 29: ("0241", .78, 245)}, "n5": {0: ("0015", .88, 310), 11: ("0079", .77, 116)}}
def iou(a, b):
    ix = max(0, min(a[2], b[2]) - max(a[0], b[0])); iy = max(0, min(a[3], b[3]) - max(a[1], b[1])); i = ix * iy
    u = (a[2]-a[0])*(a[3]-a[1]) + (b[2]-b[0])*(b[3]-b[1]) - i
    return i / u if u > 0 else 0
def main(v, out="ds_new", quiet_n=40, seed=1):
    tiles = json.load(open(f"{v}/tiles.json")); items = [(k, b) for k, vv in sorted(tiles.items()) for b in vv if b[0] >= 0.25]
    cls = []; cache = {}
    for f, b in items:
        if f not in cache: cache.clear(); cache[f] = cv2.imread(f"{v}/{f}")
        cls.append(team_color(cache[f], b)[0])
    S = SETS[v]
    sub = [i for i in range(len(items))] if S["mode"] == "all" else [i for i, c in enumerate(cls) if c == "E"]
    # verify the numbering against what I reviewed
    ok = True
    for t, (fr, sc, hh) in ANCHORS[v].items():
        i = sub[t]; f, b = items[i]; H = cv2.imread(f"{v}/{f}").shape[0]
        got = (f[2:6], b[0], int((b[4] - b[2]) * H))
        if got[0] != fr or abs(got[1] - sc) > 0.015 or abs(got[2] - hh) > 3: ok = False; print("ANCHOR MISMATCH", v, t, "expected", (fr, sc, hh), "got", got)
    if not ok: print(v, "numbering differs from the reviewed one -> NOT building"); return None
    TP = {sub[t] for t in S["TP"]}; FP = {sub[t] for t in S["FP"]}; AMB = {sub[t] for t in S["AMB"]}
    if S["mode"] == "E":
        for i in range(len(items)):
            if i in set(sub): continue
            (FP if cls[i] == "A" else AMB).add(i)       # teammates -> negatives; unclear -> only matters at high confidence (frame dropped)
    random.seed(seed); byf = {}
    for k, (f, b) in enumerate(items): byf.setdefault(f, []).append((k, b))
    nfr = len([f for f in os.listdir(v) if f.startswith("f_") and f.endswith(".jpg")]); stats = {"pos": 0, "hardneg": 0, "quiet": 0, "dropped": 0, "boxes": 0}
    for sp in ("train", "valid"):
        os.makedirs(f"{out}/{sp}/images", exist_ok=True); os.makedirs(f"{out}/{sp}/labels", exist_ok=True)
    def put(f, boxes, kind):
        sp = "valid" if int(f[2:6]) > 0.85 * nfr else "train"; stem = f"{v}_{f[2:6]}"
        shutil.copy(f"{v}/{f}", f"{out}/{sp}/images/{stem}.jpg")
        with open(f"{out}/{sp}/labels/{stem}.txt", "w") as fh:
            for b in boxes: fh.write(f"0 {(b[1]+b[3])/2:.6f} {(b[2]+b[4])/2:.6f} {b[3]-b[1]:.6f} {b[4]-b[2]:.6f}\n")
        stats[kind] += 1; stats["boxes"] += len(boxes)
    for f, lst in byf.items():
        ks = {k for k, _ in lst}
        if any(k in AMB and b[0] >= 0.5 for k, b in lst): stats["dropped"] += 1; continue
        keep = []
        for b in sorted([b for k, b in lst if k in TP], key=lambda x: -x[0]):
            if all(iou(b[1:], c[1:]) < 0.45 for c in keep): keep.append(b)
        if keep: put(f, keep, "pos")
        elif ks & FP: put(f, [], "hardneg")
    quiet = [f for f, vv in tiles.items() if f not in byf and not any(b[0] >= 0.12 for b in vv)]
    random.shuffle(quiet)
    for f in quiet[:quiet_n]: put(f, [], "quiet")
    print(v, stats); return stats
if __name__ == "__main__": main(sys.argv[1])
