"""End-to-end colour-scan pipeline on one or more takes: track -> decode -> SfM."""

from __future__ import annotations

from dataclasses import dataclass, field

import cv2
import numpy as np

from sim.colorscan.colour import ColourModel, chroma
from sim.colorscan.decoder import (
    DecodeConfig,
    blob_leds,
    calibrate_latency,
    decode_windows,
    observation_steps,
    sample_start_ns,
)
from sim.colorscan.sfm import SfmConfig, SfmResult, reconstruct
from sim.colorscan.take import Take
from sim.colorscan.tracker import track


@dataclass
class TakeDecode:
    take: Take
    frame: np.ndarray      # per observation frame index
    uv: np.ndarray         # (n, 2)
    flux: np.ndarray       # (n,) brightness proxy (colour sum)
    tid: np.ndarray
    step: np.ndarray
    windows: np.ndarray
    led: np.ndarray        # per observation, -1 if unidentified
    latency_ms: float
    shifts: np.ndarray
    stats: dict = field(default_factory=dict)


def decode_take(tk: Take, cfg: DecodeConfig | None = None, model: ColourModel | None = None,
                calibrate: bool = True, log=print) -> TakeDecode:
    cfg = cfg or DecodeConfig()
    if tk.high_speed:
        cfg.row_skew_fraction = 1.0
    model = model or ColourModel()
    ids, shifts = track([b[:, :2] for b in tk.blobs], max_gap=6 if tk.high_speed else 3)
    counts = np.array([len(b) for b in tk.blobs])
    frame = np.repeat(np.arange(len(tk.blobs)), counts)
    allb = np.concatenate(tk.blobs) if counts.sum() else np.zeros((0, 5))
    tid = np.concatenate(ids) if ids else np.zeros(0, np.int64)
    logp = model.log_posterior(chroma(allb[:, 2:5]))
    exp = tk.frame_exposure_ns[frame]
    t = tk.frame_t_ns[frame]
    lat = cfg.latency_ms
    if calibrate:
        lat, _ = calibrate_latency(tid, t, allb[:, 1], tk.skew_ns, exp, logp, tk.send_ns,
                                   tk.symbols, cfg)
    st = sample_start_ns(t, allb[:, 1], tk.skew_ns, cfg)
    step = observation_steps(st, exp, tk.send_ns, cfg, latency_ms=lat)
    windows = decode_windows(tid, step, logp, tk.symbols, cfg)
    led, _ = blob_leds(tid, step, windows, cfg.min_margin)
    good = windows[windows['margin'] >= cfg.min_margin]
    stats = dict(frames=len(tk.blobs), blobs=int(counts.sum()), latency_ms=float(lat),
                 clean_obs=float((step >= 0).mean()) if len(step) else 0.0,
                 windows=len(windows), accepted=len(good),
                 leds_identified=int(len(np.unique(good['led']))))
    log(f'{tk.name}: {stats}')
    return TakeDecode(tk, frame, allb[:, :2], allb[:, 2:5].sum(1), tid, step, windows, led,
                      float(lat), shifts, stats)


def keyframes(dec: TakeDecode, per_second: float = 10.0, offset: int = 0) -> dict:
    """Per keyframe: brightest identified blob per LED (coded glow on foliage is dimmer than the
    LED itself), undistorted to normalised coordinates."""
    tk = dec.take
    fps = len(tk.frame_t_ns) / max(1e-9, (tk.frame_t_ns[-1] - tk.frame_t_ns[0]) / 1e9)
    stride = max(1, int(round(fps / per_second)))
    m = (dec.led >= 0) & (dec.frame % stride == 0)
    out = {}
    idx = np.where(m)[0]
    order = np.lexsort((-dec.flux[idx], dec.led[idx], dec.frame[idx]))
    idx = idx[order]
    key = dec.frame[idx] * 10_000 + dec.led[idx]
    idx = idx[np.r_[True, key[1:] != key[:-1]]]
    for f in np.unique(dec.frame[idx]):
        q = idx[dec.frame[idx] == f]
        xn = cv2.undistortPoints(dec.uv[q].reshape(-1, 1, 2).astype(np.float64), tk.frame_K[f],
                                 tk.dist)[:, 0]
        out[offset + int(f)] = (dec.led[q], xn)
    return out


def run(takes: list[Take], cfg: DecodeConfig | None = None, sfm_cfg: SfmConfig | None = None,
        log=print) -> tuple[list[TakeDecode], SfmResult | None]:
    decs = [decode_take(tk, cfg, log=log) for tk in takes]
    per_kf = {}
    for i, dec in enumerate(decs):
        per_kf.update(keyframes(dec, offset=i * 1_000_000))
    fx = float(np.median([tk.fx for tk in takes]))
    return decs, reconstruct(per_kf, fx, sfm_cfg, log=log)
