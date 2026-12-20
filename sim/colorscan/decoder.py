"""Step mapping and windowed maximum-likelihood decoding of RGB symbol sequences.

Timing model: LED step k is shown during ``[send_k + latency, send_{k+1} + latency)`` on every LED
at once. A blob on sensor row ``v`` integrates ``[t + f * v / H * skew, ... + exposure)`` where
``t`` is the frame timestamp, ``skew`` the reported rolling-shutter skew and ``f`` an effective
fraction (0.6 fits the Pixel 8a at 1080p60). An observation counts only when that window lies
inside one step with ``guard`` to spare on both sides; the rest straddle a change.

Decoding: per (track, step) the mean color log-posterior; a window of ``window`` consecutive
observed steps of one track is scored against every LED's sent symbols (an LED that was sent
'off' scores ``log_eps_off``); the best LED is accepted when it beats the runner-up by
``min_margin`` nats.
"""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np


@dataclass
class DecodeConfig:
    window: int = 16
    min_margin: float = 10.0
    latency_ms: float = 23.0
    row_skew_fraction: float = 0.6
    guard_ms: float = 3.0
    log_eps_off: float = float(np.log(0.003))
    frame_height: int = 1080


WINDOW_DTYPE = [
    ("tid", "i8"),
    ("k0", "i8"),
    ("k1", "i8"),
    ("nsteps", "i8"),
    ("led", "i8"),
    ("margin", "f8"),
    ("score", "f8"),
]


def sample_start_ns(
    frame_t_ns: np.ndarray, v: np.ndarray, skew_ns: float | np.ndarray, cfg: DecodeConfig
) -> np.ndarray:
    return (
        np.asarray(frame_t_ns, np.float64)
        + cfg.row_skew_fraction * np.asarray(v, np.float64) / cfg.frame_height * skew_ns
    )


def observation_steps(
    start_ns: np.ndarray,
    exposure_ns: np.ndarray | float,
    send_ns: np.ndarray,
    cfg: DecodeConfig,
    latency_ms: float | None = None,
) -> np.ndarray:
    """Step index each observation cleanly shows, or -1."""
    lat = (cfg.latency_ms if latency_ms is None else latency_ms) * 1e6
    g = cfg.guard_ms * 1e6
    a = np.asarray(start_ns, np.float64)
    b = a + exposure_ns
    starts = np.asarray(send_ns, np.float64) + lat
    k = np.searchsorted(starts, a - g, "right") - 1
    kc = np.clip(k, 0, len(starts) - 2)
    ok = (k >= 0) & (k < len(starts) - 1) & (a - g >= starts[kc]) & (b + g < starts[kc + 1])
    return np.where(ok, kc, -1)


def step_evidence(tid: np.ndarray, step: np.ndarray, logp: np.ndarray):
    """Mean log-posterior per (track, step) over clean observations.
    Returns (track ids, steps, evidence (m, 3)) sorted by track then step."""
    m = step >= 0
    key = tid[m].astype(np.int64) * 10_000_000 + step[m]
    uk, inv = np.unique(key, return_inverse=True)
    E = np.zeros((len(uk), 3))
    np.add.at(E, inv, logp[m])
    E /= np.bincount(inv)[:, None]
    return uk // 10_000_000, uk % 10_000_000, E


def decode_windows(
    tid: np.ndarray,
    step: np.ndarray,
    logp: np.ndarray,
    symbols: np.ndarray,
    cfg: DecodeConfig,
    window: int | None = -1,
) -> np.ndarray:
    """Windows of ``window`` consecutive observed steps per track (``None`` = whole track;
    a trailing partial window shorter than 4 steps is dropped)."""
    window = cfg.window if window == -1 else window
    ts_tid, ts_k, E = step_evidence(tid, step, logp)
    ext = np.concatenate([np.full((len(E), 1), cfg.log_eps_off), E], axis=1)
    res = []
    if len(ts_tid) == 0:
        return np.array(res, dtype=WINDOW_DTYPE)
    bounds = np.flatnonzero(np.diff(ts_tid)) + 1
    for g in np.split(np.arange(len(ts_tid)), bounds):
        if len(g) < 4:
            continue
        segs = [g] if window is None else [g[s : s + window] for s in range(0, len(g), window)]
        for sg in segs:
            if len(sg) < (4 if window is None else window):
                continue
            ks = ts_k[sg]
            sc = np.take_along_axis(ext[sg], symbols[ks].astype(np.int64), axis=1).sum(0)
            o = np.argpartition(-sc, 1)[:2]
            o = o[np.argsort(-sc[o])]
            res.append(
                (
                    ts_tid[sg[0]],
                    ks[0],
                    ks[-1],
                    len(sg),
                    int(o[0]),
                    float(sc[o[0]] - sc[o[1]]),
                    float(sc[o[0]]),
                )
            )
    return np.array(res, dtype=WINDOW_DTYPE)


def blob_leds(
    tid: np.ndarray, step: np.ndarray, windows: np.ndarray, min_margin: float
) -> tuple[np.ndarray, np.ndarray]:
    """Per observation: LED of the accepted window covering its step (-1 if none), and margin.
    Observations of an identified track that straddle steps inherit the nearest window."""
    led = -np.ones(len(tid), np.int64)
    marg = np.zeros(len(tid))
    w = windows[windows["margin"] >= min_margin]
    if len(w) == 0:
        return led, marg
    order = np.argsort(tid, kind="stable")
    st = tid[order]
    for r in w:
        a, b = np.searchsorted(st, r["tid"]), np.searchsorted(st, r["tid"], "right")
        idx = order[a:b]
        s = step[idx]
        sel = idx[((s >= r["k0"]) & (s <= r["k1"])) | ((s < 0) & (led[idx] < 0))]
        led[sel] = r["led"]
        marg[sel] = r["margin"]
    return led, marg


def calibrate_latency(
    tid,
    frame_t_ns,
    v,
    skew_ns,
    exposure_ns,
    logp,
    send_ns,
    symbols,
    cfg: DecodeConfig,
    grid_ms=None,
) -> tuple[float, list]:
    """Latency that maximizes the number of accepted windows (ties: larger median margin)."""
    grid_ms = np.arange(10.0, 42.0, 2.0) if grid_ms is None else grid_ms
    st = sample_start_ns(frame_t_ns, v, skew_ns, cfg)
    scores = []
    for lat in grid_ms:
        k = observation_steps(st, exposure_ns, send_ns, cfg, latency_ms=lat)
        w = decode_windows(tid, k, logp, symbols, cfg)
        good = w["margin"] >= cfg.min_margin
        scores.append((int(good.sum()), float(np.median(w["margin"])) if len(w) else 0.0, lat))
    best = max(scores)
    return best[2], scores
