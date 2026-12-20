"""Synthetic color-scan takes for tests: a generated tree, a camera walking an arc around it,
always-on random RGB symbols, pinhole projection, occlusion, color noise and dropped detections.

The output is a ``Take`` like a recorded scan take (sensor timestamps, exposure, 1080p
intrinsics, send times, symbols, per-frame blobs ``u, v, r, g, b``), so the whole pipeline runs
on it unchanged.
"""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np

from sim.colorscan.color import ColorModel
from sim.colorscan.take import Take
from sim.tree_generator import compute_led_visibility, generate_tree


@dataclass
class SynthConfig:
    led_count: int = 150
    seconds: float = 12.0
    fps: float = 59.94  # not a multiple of the step rate, so frames drift through steps
    step_hz: float = 30.0
    latency_ms: float = 23.0
    exposure_ms: float = 1.0
    radius_m: float = 2.2
    arc_deg: float = 200.0
    height_m: float = 1.1
    occlusion: float = 0.4
    px_noise: float = 0.3
    detect_drop: float = 0.03
    fx: float = 1415.0
    seed: int = 3


Z_UP = np.array([0.0, 0.0, 1.0])


def look_at(eye: np.ndarray, target: np.ndarray, up: np.ndarray = Z_UP):
    """World->camera rotation (rows: camera x right, y down, z forward) and translation."""
    z = target - eye
    z /= np.linalg.norm(z)
    x = np.cross(z, up)
    x /= np.linalg.norm(x)
    y = np.cross(z, x)
    R = np.stack([x, y, z])
    return R, -R @ eye


def synth_take(cfg: SynthConfig | None = None) -> tuple[Take, np.ndarray]:
    """Returns (take, true LED positions (n, 3))."""
    cfg = cfg or SynthConfig()
    rng = np.random.default_rng(cfg.seed)
    tree = generate_tree(led_count=cfg.led_count, height_m=1.6, base_radius_m=0.55, seed=cfg.seed)
    P = tree.positions
    n_frames = int(cfg.seconds * cfg.fps)
    t0 = 10_000_000_000
    frame_t = t0 + (np.arange(n_frames) * 1e9 / cfg.fps).astype(np.int64)
    n_steps = int(cfg.seconds * cfg.step_hz) + 4
    send = t0 - 50_000_000 + (np.arange(n_steps) * 1e9 / cfg.step_hz).astype(np.int64)
    symbols = rng.integers(1, 4, size=(n_steps, cfg.led_count)).astype(np.int8)
    model = ColorModel()
    chol = np.linalg.cholesky(model.cov)
    K = np.array([[cfg.fx, 0, 960.0], [0, cfg.fx, 540.0], [0, 0, 1]])
    center = np.array([0.0, 0.0, 0.9])
    blobs = []
    for f in range(n_frames):
        a = np.radians(cfg.arc_deg) * f / n_frames
        eye = np.array([cfg.radius_m * np.cos(a), cfg.radius_m * np.sin(a), cfg.height_m])
        R, t = look_at(eye, center)
        Y = P @ R.T + t
        uv = (Y[:, :2] / Y[:, 2:3]) * cfg.fx + K[:2, 2]
        vis = compute_led_visibility(eye, tree, cfg.occlusion, rng)
        vis &= (Y[:, 2] > 0.1) & (uv[:, 0] > 5) & (uv[:, 0] < 1915) & (uv[:, 1] > 5)
        vis &= uv[:, 1] < 1075
        vis &= rng.random(cfg.led_count) > cfg.detect_drop
        idx = np.where(vis)[0]
        # symbol on show at the middle of the exposure
        k = np.searchsorted(send + cfg.latency_ms * 1e6, frame_t[f] + cfg.exposure_ms * 5e5) - 1
        sym = symbols[np.clip(k, 0, n_steps - 1), idx] - 1
        ch = model.mu[sym] + np.einsum("nij,nj->ni", chol[sym], rng.normal(size=(len(idx), 2)))
        ch = np.clip(ch, 0.01, 0.98)
        b = np.clip(1 - ch.sum(1), 0.01, None)
        rgb = np.column_stack([ch, b]) * 200
        uvn = uv[idx] + rng.normal(0, cfg.px_noise, size=(len(idx), 2))
        blobs.append(np.column_stack([uvn, rgb]))
    take = Take(
        name="synthetic",
        meta={"camera": {"highSpeed": False, "fps": cfg.fps}},
        frame_t_ns=frame_t,
        frame_exposure_ns=np.full(n_frames, cfg.exposure_ms * 1e6),
        frame_K=np.repeat(K[None], n_frames, axis=0),
        dist=np.zeros(5),
        skew_ns=0.0,
        blobs=blobs,
        send_ns=send,
        symbols=symbols,
        source="synthetic",
    )
    return take, P
