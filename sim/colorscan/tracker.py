"""Frame-to-frame blob tracking for always-lit LEDs.

Each frame's motion is first estimated as one global image shift (median displacement of mutual
nearest neighbours within ``r_coarse``). Live tracks are predicted along the accumulated shift
since they were last seen and matched to the closest blob within ``r_tight`` (closest pair first,
one blob per track). A track survives ``max_gap`` frames without a blob, which bridges detection
drop-outs of dim colours.
"""

from __future__ import annotations

import numpy as np
from scipy.spatial import cKDTree


def global_shift(prev: np.ndarray | None, cur: np.ndarray, r_coarse: float = 40.0,
                 min_pairs: int = 8) -> np.ndarray:
    if prev is None or len(prev) < min_pairs or len(cur) < min_pairs:
        return np.zeros(2)
    d1, j1 = cKDTree(prev).query(cur, distance_upper_bound=r_coarse)
    _, j2 = cKDTree(cur).query(prev, distance_upper_bound=r_coarse)
    idx = np.where(d1 < r_coarse)[0]
    idx = idx[j2[j1[idx]] == idx]
    if len(idx) < min_pairs:
        return np.zeros(2)
    return np.median(cur[idx] - prev[j1[idx]], axis=0)


def track(frames: list[np.ndarray], r_tight: float = 5.0, r_coarse: float = 40.0,
          max_gap: int = 3) -> tuple[list[np.ndarray], np.ndarray]:
    """frames: per frame (n_f, 2) blob positions. Returns per-frame track ids and the (F, 2)
    global shifts."""
    n = len(frames)
    shifts = np.zeros((n, 2))
    cum = np.zeros((n, 2))
    a_id = np.zeros(0, np.int64)
    a_pos = np.zeros((0, 2))
    a_f = np.zeros(0, np.int64)
    nxt = 0
    prev = None
    out: list[np.ndarray] = []
    for f, P in enumerate(frames):
        P = np.asarray(P, dtype=np.float64).reshape(-1, 2)
        sh = global_shift(prev, P, r_coarse)
        shifts[f] = sh
        cum[f] = (cum[f - 1] if f else 0) + sh
        keep = a_f >= f - max_gap
        a_id, a_pos, a_f = a_id[keep], a_pos[keep], a_f[keep]
        new = -np.ones(len(P), np.int64)
        if len(P) and len(a_id):
            pred = a_pos + (cum[f] - cum[a_f])
            d, j = cKDTree(pred).query(P, distance_upper_bound=r_tight)
            cand = np.where(d < r_tight)[0]
            cand = cand[np.argsort(d[cand], kind='stable')]
            used = np.zeros(len(a_id), bool)
            for i in cand:
                if not used[j[i]]:
                    used[j[i]] = True
                    new[i] = j[i]
            hit = new >= 0
            a_pos[new[hit]] = P[hit]
            a_f[new[hit]] = f
            new[hit] = a_id[new[hit]]
        miss = new < 0
        k = int(miss.sum())
        new[miss] = np.arange(nxt, nxt + k)
        a_id = np.concatenate([a_id, new[miss]])
        a_pos = np.concatenate([a_pos, P[miss]])
        a_f = np.concatenate([a_f, np.full(k, f)])
        nxt += k
        out.append(new)
        if len(P):
            prev = P
    return out, shifts
