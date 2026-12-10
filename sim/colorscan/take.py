"""Load a capture-lab take as a uniform blob stream for the colour-scan pipeline."""

from __future__ import annotations

import csv
import json
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from sim.colorscan.colour import symbols_from_rgb
from sim.colorscan.detect import FIELDS, align_video_time, detect, iter_video
from sim.lab_read import read_blobs, read_wled

ACTIVE_ARRAY_W, ACTIVE_ARRAY_H = 4624, 3472


@dataclass
class Take:
    name: str
    meta: dict
    frame_t_ns: np.ndarray        # (F,)
    frame_exposure_ns: np.ndarray  # (F,)
    frame_K: np.ndarray           # (F, 3, 3) 1080p intrinsics (focus breathing per frame)
    dist: np.ndarray              # OpenCV order k1, k2, p1, p2, k3
    skew_ns: float
    high_speed: bool
    blobs: list                   # per frame (n, 5): u, v, r, g, b (colour used for chroma)
    send_ns: np.ndarray           # (steps,)
    symbols: np.ndarray           # (steps, leds)
    source: str

    @property
    def fx(self) -> float:
        return float(np.median(self.frame_K[:, 0, 0]))


def _capture(path: Path) -> dict:
    rows = list(csv.DictReader(path.open()))
    out = {k: np.array([float(r[k]) if r[k] not in ('', None) else np.nan for r in rows])
           for k in ('exposureNs', 'rollingShutterSkewNs', 'fx', 'fy', 'cx', 'cy')}
    out['tNs'] = np.array([int(r['tNs']) for r in rows], dtype=np.int64)
    return out


def _intrinsics(cap: dict, j: np.ndarray, width: int, height: int) -> np.ndarray:
    """Active-array intrinsics -> stream intrinsics for a centred crop of the stream aspect."""
    s = width / ACTIVE_ARRAY_W
    crop_h = ACTIVE_ARRAY_W * height / width
    K = np.zeros((len(j), 3, 3))
    K[:, 0, 0] = cap['fx'][j] * s
    K[:, 1, 1] = cap['fy'][j] * s
    K[:, 0, 2] = cap['cx'][j] * s
    K[:, 1, 2] = (cap['cy'][j] - (ACTIVE_ARRAY_H - crop_h) / 2) * s
    K[:, 2, 2] = 1
    return K


def _nearest(sorted_t: np.ndarray, t: np.ndarray) -> np.ndarray:
    j = np.searchsorted(sorted_t, t).clip(1, len(sorted_t) - 1)
    return np.where(np.abs(sorted_t[j - 1] - t) < np.abs(sorted_t[j] - t), j - 1, j)


def video_blobs(d: Path, cache: Path) -> tuple[np.ndarray, list]:
    """Full-rate blobs from video.mp4 (cached)."""
    if cache.exists():
        # Read each member once: indexing an NpzFile decompresses the whole array every time.
        with np.load(cache) as z:
            t_ns, count, allb = z['t_ns'], z['count'], z['blobs']
        starts = np.concatenate([[0], np.cumsum(count)])
        return t_ns, [allb[starts[i]:starts[i + 1]] for i in range(len(count))]
    pts, per = [], []
    for _, p, fr in iter_video(d / 'video.mp4'):
        pts.append(p)
        per.append(detect(fr))
    live = read_blobs(d / 'blobs.bin')
    t_ns, corr = align_video_time(np.array(pts), np.array([len(b) for b in per]),
                                  np.array([f.t_ns for f in live.frames], dtype=np.int64),
                                  np.array([len(f.blobs) for f in live.frames]))
    cache.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(cache, t_ns=t_ns, count=np.array([len(b) for b in per]),
                        blobs=np.concatenate(per) if per else np.zeros((0, len(FIELDS))),
                        fields=np.array(FIELDS), align_corr=corr)
    return t_ns, per


def load_take(d: Path, source: str = 'auto', cache_dir: Path | None = None) -> Take:
    d = Path(d)
    meta = json.loads((d / 'meta.json').read_text())
    cam = meta['camera']
    width, height = cam.get('streamWidth', 1920), cam.get('streamHeight', 1080)
    cap = _capture(d / 'capture.csv')
    w = read_wled(d / 'wled.bin')
    if source == 'auto':
        source = 'video' if (d / 'video.mp4').exists() and cam.get('highSpeed') else 'live'
    if source == 'video':
        cache = (cache_dir or Path('sim/output/colorscan_cache')) / f'{d.name}_vblobs.npz'
        t_ns, raw = video_blobs(d, cache)
        names = FIELDS
    else:
        live = read_blobs(d / 'blobs.bin', meta.get('files', {}).get('blobFields'))
        t_ns = np.array([f.t_ns for f in live.frames], dtype=np.int64)
        raw = [f.blobs for f in live.frames]
        names = live.fields
    ix = {n: i for i, n in enumerate(names)}
    col = ['hr', 'hg', 'hb'] if 'hr' in ix else ['r', 'g', 'b']
    fallback = ['r', 'g', 'b']
    blobs = []
    for b in raw:
        c = b[:, [ix[k] for k in col]].astype(np.float64)
        bad = c.sum(1) <= 0  # every pixel saturated: fall back to the weighted mean colour
        c[bad] = b[bad][:, [ix[k] for k in fallback]]
        blobs.append(np.column_stack([b[:, ix['u']], b[:, ix['v']], c]))
    j = _nearest(cap['tNs'], t_ns)
    k1, k2, k3, p1, p2 = (cam.get('distortion') or [0, 0, 0, 0, 0])[:5]
    return Take(
        name=d.name, meta=meta, frame_t_ns=t_ns, frame_exposure_ns=cap['exposureNs'][j],
        frame_K=_intrinsics(cap, j, width, height), dist=np.array([k1, k2, p1, p2, k3]),
        skew_ns=float(np.nanmedian(cap['rollingShutterSkewNs'])),
        high_speed=bool(cam.get('highSpeed')), blobs=blobs,
        send_ns=w.send_start_ns.astype(np.int64), symbols=symbols_from_rgb(w.rgb),
        source=source)
