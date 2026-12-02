import sys, glob, json, os, time
import numpy as np, cv2
from ai_edge_litert.interpreter import Interpreter
d, tmax = sys.argv[1], float(sys.argv[2]); conf_thr = 0.2
it = Interpreter(model_path="enemy_vision.tflite", num_threads=4); it.allocate_tensors()
ind, outd = it.get_input_details()[0], it.get_output_details()[0]; S = ind["shape"][1]
out_path = f"{d}/tiles.json"
res = json.load(open(out_path)) if os.path.exists(out_path) else {}
def nms(b, s, thr=0.5):
    idx = np.argsort(-s); keep = []
    while len(idx):
        i = idx[0]; keep.append(i)
        if len(idx) == 1: break
        r = idx[1:]
        xx1 = np.maximum(b[i, 0], b[r, 0]); yy1 = np.maximum(b[i, 1], b[r, 1]); xx2 = np.minimum(b[i, 2], b[r, 2]); yy2 = np.minimum(b[i, 3], b[r, 3])
        inter = np.maximum(0, xx2 - xx1) * np.maximum(0, yy2 - yy1)
        a = (b[i, 2] - b[i, 0]) * (b[i, 3] - b[i, 1]); c = (b[r, 2] - b[r, 0]) * (b[r, 3] - b[r, 1])
        idx = r[inter / (a + c - inter + 1e-9) < thr]
    return keep
def run(canvas):
    it.set_tensor(ind["index"], (canvas.astype(np.float32) / 255.0)[None]); it.invoke()
    o = it.get_tensor(outd["index"])[0]; m = o[4] > conf_thr; dd = o[:, m]
    if not dd.shape[1]: return np.zeros((0, 4)), np.zeros(0)
    xywh = dd[:4] * S
    return np.stack([xywh[0] - xywh[2] / 2, xywh[1] - xywh[3] / 2, xywh[0] + xywh[2] / 2, xywh[1] + xywh[3] / 2], 1), dd[4]
def detect(im):
    H, W = im.shape[:2]; boxes = []; scores = []
    rgb = cv2.cvtColor(im, cv2.COLOR_BGR2RGB)
    sc = S / max(W, H); nw, nh = int(round(W * sc)), int(round(H * sc)); px, py = (S - nw) // 2, (S - nh) // 2
    cv = np.full((S, S, 3), 114, np.uint8); cv[py:py + nh, px:px + nw] = cv2.resize(rgb, (nw, nh), interpolation=cv2.INTER_AREA)
    b, s = run(cv)
    for bb, ss in zip(b, s): boxes.append([(bb[0] - px) / sc, (bb[1] - py) / sc, (bb[2] - px) / sc, (bb[3] - py) / sc]); scores.append(ss)
    xs = np.linspace(0, W - S, max(2, int(np.ceil(W / (S * 0.85))))).astype(int) if W > S else [0]
    for x0 in xs:
        tile = rgb[:, x0:x0 + S]; th, tw = tile.shape[:2]
        cv = np.full((S, S, 3), 114, np.uint8); oy = (S - th) // 2; cv[oy:oy + th, :tw] = tile
        b, s = run(cv)
        for bb, ss in zip(b, s): boxes.append([bb[0] + x0, bb[1] - oy, bb[2] + x0, bb[3] - oy]); scores.append(ss)
    if not boxes: return []
    boxes = np.array(boxes); scores = np.array(scores); k = nms(boxes, scores, 0.4)
    return [[round(float(scores[i]), 3)] + [round(float(boxes[i][0] / W), 5), round(float(boxes[i][1] / H), 5), round(float(boxes[i][2] / W), 5), round(float(boxes[i][3] / H), 5)] for i in k[:15]]
t0 = time.time(); files = sorted(glob.glob(f"{d}/f_*.jpg"))[::2]; done = 0
for f in files:
    k = f.split("/")[-1]
    if k in res: continue
    res[k] = detect(cv2.imread(f)); done += 1
    if time.time() - t0 > tmax: break
json.dump(res, open(out_path, "w"))
rem = sum(1 for f in files if f.split("/")[-1] not in res)
print(d, "processed", done, "remaining", rem, "s/frame", round((time.time() - t0) / max(1, done), 2))
