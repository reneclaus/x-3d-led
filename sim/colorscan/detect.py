"""Offline blob detection on capture-lab video frames.

Mirrors ``LabGlPipeline``'s GPU detector (5x5 box blur of max(R,G,B), 7x7 local maximum, contrast
gate against the radius-8 ring, half-level weighted centroid) and adds colour features:

- ``fr, fg, fb``: background-subtracted flux per channel over the 11x11 window;
- ``hr, hg, hb``: mean colour of the window's unsaturated above-half-level pixels (halo colour).

Video frames are matched to sensor time by correlating per-frame blob counts with ``blobs.bin``.
"""

from __future__ import annotations

from pathlib import Path

import cv2
import numpy as np
from scipy.spatial import cKDTree

RING = [(int(round(8 * np.cos(k * np.pi / 8))), int(round(8 * np.sin(k * np.pi / 8))))
        for k in range(16)]
FIELDS = ['u', 'v', 'peak', 'blurPeak', 'bg', 'r', 'g', 'b', 'area', 'satCount',
          'fr', 'fg', 'fb', 'hr', 'hg', 'hb']


def detect(frame_bgr: np.ndarray, thresh: float = 40.0) -> np.ndarray:
    """Sensor-orientation BGR uint8 frame -> (n, len(FIELDS)) float32."""
    f = frame_bgr.astype(np.float32)
    rgb = f[:, :, ::-1]
    m = f.max(axis=2)
    H, W = m.shape
    bl = cv2.blur(m, (5, 5), borderType=cv2.BORDER_REPLICATE)
    ring = np.zeros_like(bl)
    for dx, dy in RING:
        ring += cv2.warpAffine(bl, np.float32([[1, 0, -dx], [0, 1, -dy]]), (W, H),
                               borderMode=cv2.BORDER_REPLICATE)
    cand = (bl >= thresh) & ((bl - ring / 16) >= thresh)
    cand &= bl >= cv2.dilate(bl, np.ones((7, 7), np.uint8), borderType=cv2.BORDER_REPLICATE)
    ys, xs = np.nonzero(cand)
    if len(ys) == 0:
        return np.zeros((0, len(FIELDS)), np.float32)
    keep = np.ones(len(ys), bool)  # plateau duplicates: keep the first in raster order
    for i, j in cKDTree(np.column_stack([xs, ys])).query_pairs(3.01, p=np.inf):
        keep[max(i, j)] = False
    ys, xs = ys[keep], xs[keep]
    dy, dx = np.mgrid[-5:6, -5:6]
    py = np.clip(ys[:, None, None] + dy, 0, H - 1)
    px = np.clip(xs[:, None, None] + dx, 0, W - 1)
    pc = rgb[py, px]
    pm = pc.max(axis=3)
    c3 = (np.abs(dy) <= 1) & (np.abs(dx) <= 1)
    peak = pm[:, c3].max(axis=1)
    ry = np.clip(ys[:, None] + np.array([d[1] for d in RING]), 0, H - 1)
    rx = np.clip(xs[:, None] + np.array([d[0] for d in RING]), 0, W - 1)
    ringc = rgb[ry, rx]
    bg = ringc.max(axis=2).mean(axis=1)
    bgc = np.median(ringc, axis=1)
    half = bg + 0.5 * np.maximum(peak - bg, 0)
    w = np.maximum(pm - half[:, None, None], 0)
    sw = w.sum(axis=(1, 2)) + 1e-9
    su = (w * px).sum(axis=(1, 2)) / sw + 0.5
    sv = (w * py).sum(axis=(1, 2)) / sw + 0.5
    sc = (w[..., None] * pc).sum(axis=(1, 2)) / sw[:, None]
    above = pm >= half[:, None, None]
    area = above.sum(axis=(1, 2))
    sat = (pm >= 250).sum(axis=(1, 2))
    flux = np.maximum(pc - bgc[:, None, None, :], 0).sum(axis=(1, 2))
    hm = above & (pm < 250)
    hc = (pc * hm[..., None]).sum(axis=(1, 2)) / np.maximum(hm.sum(axis=(1, 2)), 1)[:, None]
    return np.column_stack([su, sv, peak, bl[ys, xs], bg, sc, area, sat, flux, hc]).astype(
        np.float32)


def iter_video(path: Path):
    """(index, pts_ms, frame) in sensor orientation (landscape)."""
    cap = cv2.VideoCapture(str(path))
    cap.set(cv2.CAP_PROP_ORIENTATION_AUTO, 0)
    i = 0
    while True:
        ok, fr = cap.read()
        if not ok:
            break
        if fr.shape[1] < fr.shape[0]:
            fr = cv2.rotate(fr, cv2.ROTATE_90_COUNTERCLOCKWISE)
        yield i, cap.get(cv2.CAP_PROP_POS_MSEC), fr
        i += 1


def align_video_time(pts_ms: np.ndarray, counts: np.ndarray, live_t_ns: np.ndarray,
                     live_counts: np.ndarray) -> tuple[np.ndarray, float]:
    """Sensor timestamps for video frames: offset that best correlates blob counts."""
    j0 = min(10, len(live_t_ns) - 1)
    pts_ns = np.round(pts_ms * 1e6).astype(np.int64)
    best = (-2.0, 0)
    for i in range(len(pts_ns)):
        off = live_t_ns[j0] - pts_ns[i]
        vt = pts_ns + off
        k = np.searchsorted(vt, live_t_ns).clip(1, len(vt) - 1)
        k = np.where(np.abs(vt[k - 1] - live_t_ns) < np.abs(vt[k] - live_t_ns), k - 1, k)
        ok = np.abs(vt[k] - live_t_ns) < 2e6
        if ok.sum() < 0.8 * len(live_t_ns):
            continue
        c = np.corrcoef(counts[k[ok]], live_counts[ok])[0, 1]
        if c > best[0]:
            best = (c, off)
    c, off = best
    vt = pts_ns + off
    k = np.searchsorted(vt, live_t_ns).clip(1, len(vt) - 1)
    k = np.where(np.abs(vt[k - 1] - live_t_ns) < np.abs(vt[k] - live_t_ns), k - 1, k)
    res = live_t_ns - vt[k]
    ok = np.abs(res) < 2e6
    return vt + int(np.median(res[ok])), float(c)
