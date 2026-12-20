"""Incremental structure from motion with known correspondences (decoded LED IDs).

Input: keyframes ``{kf: (led_ids (m,), xn (m, 2))}`` in undistorted normalized camera
coordinates (several takes can be merged by giving their keyframes distinct ids; pairs for the
initialization are only taken within ``init_max_kf_gap``). Steps:

1. Initial pair: the pair with the most essential-matrix inliers times the median triangulation
   angle (capped at 8 deg).
2. Repeat until no keyframe registers: PnP RANSAC for every unregistered keyframe with >= 8
   known LEDs (accepted with >= max(8, 50%) inliers), triangulate LEDs seen in >= 2 registered
   keyframes (widest baseline pair, angle >= ``min_tri_angle_deg``, median reprojection error
   in all views <= ``tri_px``), bundle-adjust whenever the registered set grows by 30%.
3. Final bundle adjustment (Huber), drop LEDs with median residual > ``final_px``, drop single
   observations > 2 x ``final_px``, adjust again.

Camera convention: x_cam = R(rvec) X + t; the first keyframe of the initial pair is the origin
and the scale is arbitrary (baseline of the initial pair = 1).
"""

from __future__ import annotations

from dataclasses import dataclass, field

import cv2
import numpy as np
from scipy.optimize import least_squares
from scipy.sparse import lil_matrix


@dataclass
class SfmConfig:
    min_kf_leds: int = 12
    init_min_common: int = 30
    init_max_kf_gap: int = 60
    init_candidates: int = 600
    pnp_px: float = 4.0
    tri_px: float = 4.0
    min_tri_angle_deg: float = 2.0
    final_px: float = 3.0
    huber_px: float = 4.0
    seed: int = 0


@dataclass
class SfmResult:
    poses: dict = field(default_factory=dict)  # kf -> (rvec(3), tvec(3))
    points: dict = field(default_factory=dict)  # led -> X(3)
    residual_px: np.ndarray = None
    keyframes: int = 0

    def center(self, kf):
        rv, tv = self.poses[kf]
        return -cv2.Rodrigues(rv)[0].T @ tv


def _rotate(rv: np.ndarray, X: np.ndarray) -> np.ndarray:
    th = np.linalg.norm(rv, axis=1, keepdims=True) + 1e-12
    k = rv / th
    c, s = np.cos(th), np.sin(th)
    return X * c + np.cross(k, X) * s + k * (k * X).sum(1, keepdims=True) * (1 - c)


def project(rv, tv, X):
    Y = (cv2.Rodrigues(np.asarray(rv, np.float64))[0] @ np.atleast_2d(X).T).T + tv
    return Y[:, :2] / Y[:, 2:3], Y[:, 2]


def triangulate(P1, P2, x1, x2):
    X = cv2.triangulatePoints(P1, P2, np.asarray(x1, np.float64).T, np.asarray(x2, np.float64).T)
    return (X[:3] / X[3]).T


def ray_angle_deg(c1, c2, X):
    a, b = X - c1, X - c2
    cosang = (a * b).sum(-1) / (np.linalg.norm(a, axis=-1) * np.linalg.norm(b, axis=-1) + 1e-12)
    return np.degrees(np.arccos(np.clip(cosang, -1, 1)))


def bundle_adjust(poses, points, obs, huber, fix=None, max_nfev=60):
    """obs: list of (kf, led, xn). Updates poses/points in place; returns residual norms of the
    observations used (normalized units)."""
    kfs = sorted(poses)
    leds = sorted(points)
    kmap = {k: i for i, k in enumerate(kfs)}
    lmap = {k: i for i, k in enumerate(leds)}
    ob = [(kmap[k], lmap[led], x) for k, led, x in obs if k in kmap and led in lmap]
    if not ob:
        return np.zeros(0)
    ci = np.array([o[0] for o in ob])
    pi = np.array([o[1] for o in ob])
    xo = np.array([o[2] for o in ob])
    nc = len(kfs)
    x0 = np.concatenate([np.concatenate(poses[k]) for k in kfs] + [points[k] for k in leds])

    def fun(x):
        cams = x[: nc * 6].reshape(nc, 6)
        P = x[nc * 6 :].reshape(-1, 3)
        Y = _rotate(cams[ci, :3], P[pi]) + cams[ci, 3:]
        return (Y[:, :2] / Y[:, 2:3] - xo).ravel()

    A = lil_matrix((len(ci) * 2, len(x0)), dtype=int)
    i = np.arange(len(ci))
    for s in range(6):
        A[2 * i, ci * 6 + s] = 1
        A[2 * i + 1, ci * 6 + s] = 1
    for s in range(3):
        A[2 * i, nc * 6 + pi * 3 + s] = 1
        A[2 * i + 1, nc * 6 + pi * 3 + s] = 1
    if fix is not None and fix in kmap:
        A[:, kmap[fix] * 6 : kmap[fix] * 6 + 6] = 0
    res = least_squares(
        fun,
        x0,
        jac_sparsity=A,
        loss="huber",
        f_scale=huber,
        x_scale="jac",
        method="trf",
        max_nfev=max_nfev,
    )
    cams = res.x[: nc * 6].reshape(nc, 6)
    P = res.x[nc * 6 :].reshape(-1, 3)
    for k in kfs:
        poses[k] = (cams[kmap[k], :3].copy(), cams[kmap[k], 3:].copy())
    for k in leds:
        points[k] = P[lmap[k]].copy()
    return np.linalg.norm(fun(res.x).reshape(-1, 2), axis=1)


def reconstruct(
    per_kf: dict, fx: float, cfg: SfmConfig | None = None, log=print
) -> SfmResult | None:
    cfg = cfg or SfmConfig()
    per_kf = {
        k: (np.asarray(v[0], np.int64), np.asarray(v[1], np.float64))
        for k, v in per_kf.items()
        if len(v[0]) >= cfg.min_kf_leds
    }
    kf = sorted(per_kf)
    px = 1.0 / fx
    # ---- initial pair
    rng = np.random.default_rng(cfg.seed)
    cand = [
        (a, b)
        for i, a in enumerate(kf)
        for b in kf[i + 1 : i + 1 + cfg.init_max_kf_gap : 3]
        if b - a < 1_000_000
    ]
    rng.shuffle(cand)
    best = None
    for a, b in cand[: cfg.init_candidates]:
        la, xa = per_kf[a]
        lb, xb = per_kf[b]
        com, ia, ib = np.intersect1d(la, lb, return_indices=True)
        if len(com) < cfg.init_min_common:
            continue
        p1, p2 = xa[ia], xb[ib]
        if np.median(np.linalg.norm(p1 - p2, axis=1)) < 0.03:
            continue
        E, inl = cv2.findEssentialMat(p1, p2, np.eye(3), cv2.RANSAC, 0.999, 1.5 * px)
        if E is None or E.shape != (3, 3):
            continue
        _, R, t, inl2 = cv2.recoverPose(E, p1, p2, np.eye(3), mask=inl)
        good = inl2[:, 0] > 0
        if good.sum() < 25:
            continue
        X = triangulate(
            np.hstack([np.eye(3), np.zeros((3, 1))]), np.hstack([R, t]), p1[good], p2[good]
        )
        ang = np.median(ray_angle_deg(np.zeros(3), (-R.T @ t).ravel(), X))
        score = good.sum() * min(ang, 8.0)
        if best is None or score > best[0]:
            best = (score, a, b, R, t, com[good], X, ang)
    if best is None:
        log("sfm: no initial pair")
        return None
    _, a, b, R, t, com, X, ang = best
    log(f"sfm: init pair {a},{b}: {len(com)} LEDs, median angle {ang:.1f} deg")
    out = SfmResult(keyframes=len(kf))
    poses, pts = out.poses, out.points
    poses[a] = (np.zeros(3), np.zeros(3))
    poses[b] = (cv2.Rodrigues(R)[0].ravel(), t.ravel())
    for i, led in enumerate(com):
        pts[int(led)] = X[i]
    obs_all = [(f, int(led), x) for f in kf for led, x in zip(*per_kf[f], strict=True)]

    def try_triangulate():
        seen: dict[int, list] = {}
        for f in poses:
            for led, x in zip(*per_kf[f], strict=True):
                if int(led) not in pts:
                    seen.setdefault(int(led), []).append((f, x))
        centers = {f: out.center(f) for f in poses}
        for led, lst in seen.items():
            if len(lst) < 2:
                continue
            fs = [f for f, _ in lst]
            C = np.array([centers[f] for f in fs])
            dd = np.linalg.norm(C[:, None] - C[None], axis=2)
            i, j = np.unravel_index(np.argmax(dd), dd.shape)
            (fi, xi), (fj, xj) = lst[i], lst[j]
            Pi = np.hstack([cv2.Rodrigues(poses[fi][0])[0], poses[fi][1][:, None]])
            Pj = np.hstack([cv2.Rodrigues(poses[fj][0])[0], poses[fj][1][:, None]])
            Xl = triangulate(Pi, Pj, xi[None], xj[None])[0]
            if ray_angle_deg(C[i], C[j], Xl) < cfg.min_tri_angle_deg:
                continue
            errs = []
            for f, x in lst:
                p, depth = project(poses[f][0], poses[f][1], Xl)
                if depth[0] <= 0:
                    errs = None
                    break
                errs.append(np.linalg.norm(p[0] - x))
            if errs is None or np.median(errs) > cfg.tri_px * px:
                continue
            pts[led] = Xl

    try_triangulate()
    remaining = [f for f in kf if f not in poses]
    last_ba = len(poses)
    while remaining:
        reg = 0
        order = sorted(
            ((sum(int(led) in pts for led in per_kf[f][0]), f) for f in remaining), reverse=True
        )
        for nknown, f in order:
            if nknown < 8:
                break
            ls, xs = per_kf[f]
            m = np.array([int(led) in pts for led in ls])
            obj = np.array([pts[int(led)] for led in ls[m]])
            ok, rv, tv, inl = cv2.solvePnPRansac(
                obj,
                xs[m],
                np.eye(3),
                None,
                reprojectionError=cfg.pnp_px * px,
                iterationsCount=300,
                flags=cv2.SOLVEPNP_EPNP,
            )
            if not ok or inl is None or len(inl) < max(8, 0.5 * m.sum()):
                continue
            rv, tv = cv2.solvePnPRefineLM(obj[inl[:, 0]], xs[m][inl[:, 0]], np.eye(3), None, rv, tv)
            poses[f] = (rv.ravel(), tv.ravel())
            remaining.remove(f)
            reg += 1
            if reg % 10 == 0:
                try_triangulate()
        try_triangulate()
        if len(poses) > 1.3 * last_ba:
            bundle_adjust(poses, pts, obs_all, cfg.huber_px * px, fix=a)
            last_ba = len(poses)
        if reg == 0:
            break
    r = bundle_adjust(poses, pts, obs_all, cfg.huber_px * px, fix=a)
    per_led: dict[int, list] = {}
    for f, led, x in obs_all:
        if f in poses and led in pts:
            per_led.setdefault(led, []).append(
                np.linalg.norm(project(poses[f][0], poses[f][1], pts[led])[0][0] - x)
            )
    for led, es in per_led.items():
        if np.median(es) > cfg.final_px * px:
            del pts[led]
    kept = [
        (f, led, x)
        for f, led, x in obs_all
        if f in poses
        and led in pts
        and np.linalg.norm(project(poses[f][0], poses[f][1], pts[led])[0][0] - x)
        < 2 * cfg.final_px * px
    ]
    r = bundle_adjust(poses, pts, kept, cfg.huber_px * px, fix=a)
    out.residual_px = r * fx
    log(
        f"sfm: registered {len(poses)}/{len(kf)} keyframes, {len(pts)} LEDs, residual px "
        f"p50/p90 {np.percentile(out.residual_px, [50, 90]).round(2) if len(r) else '-'}"
    )
    return out


def umeyama(A: np.ndarray, B: np.ndarray):
    """Similarity (s, R, t) with B ~ s R A + t."""
    ma, mb = A.mean(0), B.mean(0)
    A0, B0 = A - ma, B - mb
    U, S, Vt = np.linalg.svd(B0.T @ A0 / len(A))
    D = np.eye(3)
    if np.linalg.det(U @ Vt) < 0:
        D[2, 2] = -1
    R = U @ D @ Vt
    s = np.trace(np.diag(S) @ D) / A0.var(0).sum()
    return s, R, mb - s * R @ ma


def align_to(points: dict, ref: dict, inlier_m: float = 0.05, iters: int = 500, seed: int = 1):
    """RANSAC similarity from our points to reference points (shared LED ids).
    Returns (errors (n,), ids (n,), (s, R, t))."""
    ids = np.array(sorted(set(points) & set(ref)))
    if len(ids) < 4:
        raise ValueError("need at least 4 shared LEDs")
    A = np.array([points[i] for i in ids])
    B = np.array([ref[i] for i in ids])
    rng = np.random.default_rng(seed)
    best = None
    for _ in range(iters):
        s = rng.choice(len(ids), 4, replace=False)
        sim = umeyama(A[s], B[s])
        e = np.linalg.norm(sim[0] * A @ sim[1].T + sim[2] - B, axis=1)
        n = int((e < inlier_m).sum())
        if best is None or n > best[0]:
            best = (n, sim)
    sim = best[1]
    for _ in range(3):
        e = np.linalg.norm(sim[0] * A @ sim[1].T + sim[2] - B, axis=1)
        sim = umeyama(A[e < inlier_m], B[e < inlier_m])
    e = np.linalg.norm(sim[0] * A @ sim[1].T + sim[2] - B, axis=1)
    return e, ids, sim
