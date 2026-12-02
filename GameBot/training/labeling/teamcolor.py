import cv2, numpy as np
def counts(im, b):
    H, W = im.shape[:2]
    x1, y1, x2, y2 = b[1] * W, b[2] * H, b[3] * W, b[4] * H; w, h = x2 - x1, y2 - y1; cx = (x1 + x2) / 2
    rx1, rx2 = int(max(0, cx - 1.4 * w - 8)), int(min(W, cx + 1.4 * w + 8)); ry1, ry2 = int(max(0, y1 - 0.6 * h - 10)), int(min(H, y1 + 0.05 * h))
    if rx2 - rx1 < 4 or ry2 - ry1 < 4: return 0, 0
    hsv = cv2.cvtColor(im[ry1:ry2, rx1:rx2], cv2.COLOR_BGR2HSV); hh, s, v = hsv[..., 0], hsv[..., 1], hsv[..., 2]
    m = (s > 110) & (v > 150)
    return int((m & ((hh <= 20) | (hh >= 168))).sum()), int((m & (hh >= 85) & (hh <= 112)).sum())
def team_color(im, b):
    """Name/marker colour above a candidate: E = red/orange (enemy), A = cyan/blue (teammate), ? = unclear."""
    red, cyan = counts(im, b)
    if cyan >= 20 and red < 20: return "A", red, cyan
    if red >= 60 and cyan < 20: return "E", red, cyan
    return "?", red, cyan
