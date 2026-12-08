"""Synthetic 360° handheld walk-around camera & WLED recording simulator."""

from __future__ import annotations

import argparse
import json
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np
from scipy.spatial.transform import Rotation

from sim.codec import (
    CALIBRATION_PREAMBLE,
    CALIBRATION_SLOT_DURATION_MS,
    CodecConfig,
    led_slot_state,
)
from sim.faults import FAULT_PROFILES, FaultProfile
from sim.tree_generator import SyntheticTree, compute_led_visibility, generate_tree


@dataclass(frozen=True)
class CameraIntrinsics:
    width: int = 640
    height: int = 480
    fx: float = 520.0
    fy: float = 520.0
    cx: float = 320.0
    cy: float = 240.0

    def to_dict(self) -> dict:
        return {
            "width": self.width,
            "height": self.height,
            "fx": self.fx,
            "fy": self.fy,
            "cx": self.cx,
            "cy": self.cy,
        }


def look_at_c2w(eye: np.ndarray, target: np.ndarray) -> np.ndarray:
    """Builds 3x3 camera-to-world matrix (`+X` right, `+Y` down, `+Z` forward, Z-up world)."""
    world_up = np.array([0.0, 0.0, 1.0], dtype=np.float64)
    z_axis = target - eye
    z_axis = z_axis / max(float(np.linalg.norm(z_axis)), 1e-9)
    x_axis = np.cross(z_axis, world_up)
    x_norm = float(np.linalg.norm(x_axis))
    if x_norm < 1e-6:
        x_axis = np.array([1.0, 0.0, 0.0], dtype=np.float64)
    else:
        x_axis = x_axis / x_norm
    y_axis = np.cross(z_axis, x_axis)
    y_axis = y_axis / max(float(np.linalg.norm(y_axis)), 1e-9)
    return np.column_stack([x_axis, y_axis, z_axis])


def stamp_gaussian_spots(
    img: np.ndarray,
    us: np.ndarray,
    vs: np.ndarray,
    intensities: np.ndarray,
    sigma_px: float,
) -> None:
    """Accumulates sub-pixel 2D Gaussian PSF spots into `img` (float32, HxW)."""
    h, w = img.shape
    radius = int(np.ceil(3.2 * sigma_px))
    inv_2sig2 = 1.0 / (2.0 * sigma_px * sigma_px)
    offsets = np.arange(-radius, radius + 1, dtype=np.float32)

    for u, v, amp in zip(us, vs, intensities, strict=True):
        if amp <= 0.5:
            continue
        u0 = int(np.floor(u + 0.5))
        v0 = int(np.floor(v + 0.5))
        if u0 + radius < 0 or u0 - radius >= w or v0 + radius < 0 or v0 - radius >= h:
            continue
        xs = u0 + offsets
        ys = v0 + offsets
        x_mask = (xs >= 0) & (xs < w)
        y_mask = (ys >= 0) & (ys < h)
        if not (np.any(x_mask) and np.any(y_mask)):
            continue
        xs_valid = xs[x_mask].astype(np.int32)
        ys_valid = ys[y_mask].astype(np.int32)
        gx = np.exp(-((xs[x_mask] - float(u)) ** 2) * inv_2sig2)
        gy = np.exp(-((ys[y_mask] - float(v)) ** 2) * inv_2sig2)
        patch = (amp * np.outer(gy, gx)).astype(np.float32)
        img[np.ix_(ys_valid, xs_valid)] += patch


def _led_state_at_time(
    t_cam_ms: float,
    events: list[dict],
    event_actual_times: np.ndarray,
    led_count: int,
    group_count: int,
    strip_skew_ms: float,
    transition_blur_ms: float,
) -> np.ndarray:
    """
    Computes continuous brightness [0, 1] for each LED observed at `t_cam_ms`,
    accounting for WLED latency, per-event jitter, WS281x strip scanout skew,
    and rolling-shutter transition mixing.
    """
    n = led_count
    led_idx = np.arange(n, dtype=np.float64)
    # Effective LED update time for LED i includes WS281x clock-out skew
    eff_cam_time = t_cam_ms - (led_idx / max(n - 1, 1)) * strip_skew_ms

    # Window samples for transition blur
    if transition_blur_ms > 0.5:
        sample_offsets = (-0.5 * transition_blur_ms, 0.0, 0.5 * transition_blur_ms)
    else:
        sample_offsets = (0.0,)

    accum = np.zeros(n, dtype=np.float32)
    for dt in sample_offsets:
        q_times = eff_cam_time + dt
        # Find active event index for each LED's query time
        ev_indices = np.searchsorted(event_actual_times, q_times, side="right") - 1
        # Map unique event indices present across LEDs
        unique_evs = np.unique(ev_indices)
        for ev_i in unique_evs:
            if ev_i < 0:
                continue
            ev = events[int(ev_i)]
            mask = ev_indices == ev_i
            if ev["phase"] == "CALIBRATION":
                if CALIBRATION_PREAMBLE[ev["slotIndex"]] == 1:
                    accum[mask] += 1.0
            else:
                slot = ev["slotIndex"]
                grp = ev["groupIndex"]
                indices_here = np.flatnonzero(mask)
                for idx in indices_here:
                    if led_slot_state(int(idx), slot, grp, group_count):
                        accum[idx] += 1.0

    return accum / float(len(sample_offsets))


def simulate_scan_session(
    profile: FaultProfile,
    out_dir: str | Path,
    intrinsics: CameraIntrinsics | None = None,
    tree_seed: int | None = None,
) -> dict:
    """Generates a complete `ScanSession` directory with ground truth and rendered PNG frames."""
    out_path = Path(out_dir)
    frames_dir = out_path / "frames"
    frames_dir.mkdir(parents=True, exist_ok=True)

    intr = intrinsics or CameraIntrinsics()
    rng = np.random.default_rng(profile.seed)

    tree: SyntheticTree = generate_tree(
        led_count=profile.led_count,
        height_m=profile.height_m,
        base_radius_m=profile.base_radius_m,
        layout=profile.layout,
        seed=tree_seed if tree_seed is not None else profile.seed + 1000,
        buried_fraction=profile.buried_fraction,
        tree_id=f"sim-{profile.name}",
    )
    tree.save_ground_truth(out_path / "ground_truth.json")

    codec_cfg = CodecConfig(slot_duration_ms=profile.slot_duration_ms)
    t_start_ms = 1000.0

    # 1. Build WLED event schedule: Calibration preamble (~1.8 s) + Walk-around cycles
    events: list[dict] = []
    cur_t = t_start_ms
    for slot_idx in range(len(CALIBRATION_PREAMBLE)):
        events.append(
            {
                "sentTimestampMs": round(cur_t, 3),
                "slotIndex": slot_idx,
                "phase": "CALIBRATION",
                "groupIndex": 0,
                "cycleIndex": 0,
            }
        )
        cur_t += CALIBRATION_SLOT_DURATION_MS

    calib_end_ms = cur_t
    walk_end_ms = calib_end_ms + profile.walk_duration_s * 1000.0
    cycle_idx = 0
    while cur_t < walk_end_ms:
        group_idx = cycle_idx % codec_cfg.group_count
        for slot_idx in range(codec_cfg.code_length):
            events.append(
                {
                    "sentTimestampMs": round(cur_t, 3),
                    "slotIndex": slot_idx,
                    "phase": "ENCODING",
                    "groupIndex": group_idx,
                    "cycleIndex": cycle_idx,
                }
            )
            cur_t += codec_cfg.slot_duration_ms
        cycle_idx += 1

    # Actual arrival/latch time of each WLED event = sent + constant_delay + jitter
    sent_times = np.array([e["sentTimestampMs"] for e in events], dtype=np.float64)
    jitter = (
        rng.normal(0.0, profile.sync_jitter_ms, size=len(events))
        if profile.sync_jitter_ms > 0
        else 0.0
    )
    actual_times = sent_times + profile.sync_delay_ms + jitter
    # Keep monotonic ordering
    actual_times = np.maximum.accumulate(actual_times)

    # 2. Generate camera trajectory & frames
    dt_frame_ms = 1000.0 / profile.fps
    total_duration_ms = cur_t - t_start_ms + 150.0
    num_frames = int(np.floor(total_duration_ms / dt_frame_ms))
    tree_center = np.array([0.0, 0.0, 0.18 + profile.height_m * 0.48], dtype=np.float64)

    # Pre-create ambient background pattern (smooth room gradient) or 3D ray grid for lit walls
    yy, xx = np.mgrid[0 : intr.height, 0 : intr.width].astype(np.float32)
    ambient_bg = profile.ambient_level * (0.75 + 0.25 * np.sin(xx / 95.0) * np.cos(yy / 80.0))
    cam_rays_flat: np.ndarray | None = None
    if profile.bright_room_walls:
        nx_grid = (xx - float(intr.cx)) / float(intr.fx)
        ny_grid = (yy - float(intr.cy)) / float(intr.fy)
        cam_rays_flat = np.stack([nx_grid, ny_grid, np.ones_like(nx_grid)], axis=-1).reshape(-1, 3)

    # Random stationary reflective ornament coordinates on tree surface
    ornament_pos = np.empty((0, 3), dtype=np.float64)
    if profile.glints_per_frame > 0:
        n_orn = profile.glints_per_frame * 3
        o_t = rng.uniform(0.08, 0.92, n_orn)
        o_th = rng.uniform(-np.pi, np.pi, n_orn)
        o_r = (profile.base_radius_m * (1.0 - 0.85 * o_t) + 0.03) * rng.uniform(0.85, 1.05, n_orn)
        o_z = 0.18 + o_t * profile.height_m
        ornament_pos = np.column_stack([o_r * np.cos(o_th), o_r * np.sin(o_th), o_z])

    # Specular 3D reflectors (ornaments / glass / floor) mirroring nearest real LED's 16-slot code
    refl_pos = np.empty((0, 3), dtype=np.float64)
    refl_src_led = np.empty(0, dtype=np.int32)
    refl_gain = np.empty(0, dtype=np.float32)
    if profile.coded_reflections > 0:
        n_ref = profile.coded_reflections
        n_floor = n_ref // 2
        n_orn_ref = n_ref - n_floor
        r_pts = []
        if n_orn_ref > 0:
            rt = rng.uniform(0.10, 0.85, n_orn_ref)
            rth = rng.uniform(-np.pi, np.pi, n_orn_ref)
            rr = profile.base_radius_m * (1.0 - 0.80 * rt) + 0.04
            rz = 0.18 + rt * profile.height_m
            r_pts.append(np.column_stack([rr * np.cos(rth), rr * np.sin(rth), rz]))
        if n_floor > 0:
            rth_f = rng.uniform(-np.pi, np.pi, n_floor)
            rr_f = rng.uniform(0.65, 1.45, n_floor)
            rz_f = np.full(n_floor, 0.02)
            r_pts.append(np.column_stack([rr_f * np.cos(rth_f), rr_f * np.sin(rth_f), rz_f]))
        refl_pos = np.vstack(r_pts)
        dists = np.linalg.norm(
            refl_pos[:, None, :] - tree.positions[None, :, :],
            axis=2,
        )
        refl_src_led = np.argmin(dists, axis=1).astype(np.int32)
        refl_gain = rng.uniform(0.28, 0.52, size=n_ref).astype(np.float32)

    # Random-walk ARCore drift accumulators
    drift_pos = np.zeros(3, dtype=np.float64)
    drift_rot_vec = np.zeros(3, dtype=np.float64)
    walk_frames = max(int((walk_end_ms - calib_end_ms) / dt_frame_ms), 1)
    step_trans_sigma = profile.drift_trans_m / np.sqrt(walk_frames)
    step_rot_sigma = np.deg2rad(profile.drift_rot_deg) / np.sqrt(walk_frames)

    frames_meta: list[dict] = []
    saved_idx = 0

    for raw_i in range(num_frames):
        t_cam_ms = t_start_ms + raw_i * dt_frame_ms
        if t_cam_ms > calib_end_ms and profile.drop_frame_prob > 0.0:
            if rng.random() < profile.drop_frame_prob:
                continue

        # Orbit angle: stationary during calibration, smooth 360°+ walk during encoding
        if t_cam_ms <= calib_end_ms:
            walk_frac = 0.0
            theta = -np.pi * 0.5
        else:
            walk_frac = np.clip((t_cam_ms - calib_end_ms) / (walk_end_ms - calib_end_ms), 0.0, 1.0)
            # 1.08 revolutions with slight speed variation
            speed_mod = (
                profile.speed_variation
                * np.sin(2.0 * np.pi * 2.0 * walk_frac)
                / (2.0 * np.pi * 2.0)
            )
            theta = -np.pi * 0.5 + 2.0 * np.pi * 1.06 * (walk_frac + speed_mod)

        bob = (
            profile.walk_bob_m * np.sin(2.0 * np.pi * 1.8 * (t_cam_ms / 1000.0))
            if t_cam_ms > calib_end_ms
            else 0.0
        )
        radius = profile.orbit_radius_m + 0.08 * np.sin(2.0 * np.pi * 0.35 * walk_frac)
        true_eye = np.array(
            [
                radius * np.cos(theta),
                radius * np.sin(theta),
                tree_center[2] + bob + 0.06 * np.sin(2.0 * np.pi * walk_frac),
            ],
            dtype=np.float64,
        )
        true_rot = look_at_c2w(true_eye, tree_center)

        # Handheld multi-frequency angular tremor (3-8 Hz)
        if profile.shake_rms_deg > 0.0:
            ts = t_cam_ms / 1000.0
            amp = np.deg2rad(profile.shake_rms_deg)
            tremor_euler = amp * np.array(
                [
                    0.65 * np.sin(2.0 * np.pi * 3.7 * ts) + 0.35 * np.cos(2.0 * np.pi * 6.3 * ts),
                    0.65 * np.cos(2.0 * np.pi * 4.3 * ts + 0.7)
                    + 0.35 * np.sin(2.0 * np.pi * 7.1 * ts),
                    0.45 * np.sin(2.0 * np.pi * 3.1 * ts + 1.4),
                ]
            )
            true_rot = true_rot @ Rotation.from_rotvec(tremor_euler).as_matrix()

        # Reported ARCore pose = true pose + drift + per-frame measurement noise
        if t_cam_ms > calib_end_ms:
            if step_trans_sigma > 0.0:
                drift_pos += rng.normal(0.0, step_trans_sigma, size=3)
            if step_rot_sigma > 0.0:
                drift_rot_vec += rng.normal(0.0, step_rot_sigma, size=3)

        meas_eye = true_eye + drift_pos + rng.normal(0.0, profile.pose_trans_noise_m, size=3)
        noise_rot_vec = rng.normal(0.0, np.deg2rad(profile.pose_rot_noise_deg), size=3)
        meas_rot = Rotation.from_rotvec(drift_rot_vec + noise_rot_vec).as_matrix() @ true_rot
        meas_quat = Rotation.from_matrix(meas_rot).as_quat()  # (qx, qy, qz, qw)

        # Compute LED states and visibility from true camera pose
        led_on = _led_state_at_time(
            t_cam_ms=t_cam_ms,
            events=events,
            event_actual_times=actual_times,
            led_count=profile.led_count,
            group_count=codec_cfg.group_count,
            strip_skew_ms=profile.strip_skew_ms,
            transition_blur_ms=profile.transition_blur_ms,
        )
        vis_mask = compute_led_visibility(true_eye, tree, profile.occlusion_strength, rng)
        active_idx = np.flatnonzero((led_on > 0.01) & vis_mask)

        # Render frame
        if cam_rays_flat is not None:
            img = _render_bright_room_background(
                cam_rays_flat=cam_rays_flat,
                c2w=true_rot.astype(np.float32),
                eye=true_eye.astype(np.float32),
                height=intr.height,
                width=intr.width,
                tree_base_r=float(profile.base_radius_m),
                tree_height=float(profile.height_m),
            )
        else:
            img = ambient_bg.copy()

        vis_idx = np.flatnonzero(vis_mask)
        if vis_idx.size > 0:
            is_encoding = t_cam_ms > calib_end_ms
            if is_encoding:
                if profile.idle_glow_fraction > 0.0:
                    eff_level = np.maximum(
                        led_on[vis_idx] * float(profile.active_luma_scale),
                        float(profile.idle_glow_fraction),
                    )
                else:
                    eff_level = led_on[vis_idx] * float(profile.active_luma_scale)
            else:
                eff_level = led_on[vis_idx]
            lit_mask = eff_level > 0.01
            if np.any(lit_mask):
                lit_idx = vis_idx[lit_mask]
                pts_cam = (tree.positions[lit_idx] - true_eye[None, :]) @ true_rot
                in_front = pts_cam[:, 2] > 0.2
                if np.any(in_front):
                    pts_f = pts_cam[in_front]
                    us = intr.fx * (pts_f[:, 0] / pts_f[:, 2]) + intr.cx
                    vs = intr.fy * (pts_f[:, 1] / pts_f[:, 2]) + intr.cy
                    amps = eff_level[lit_mask][in_front] * profile.led_peak_intensity
                    stamp_gaussian_spots(img, us, vs, amps, profile.bloom_sigma_px)

        # Add codeword-coupled 3D specular reflections on ornaments/floor
        if refl_pos.shape[0] > 0:
            refl_levels = led_on[refl_src_led]
            refl_lit = refl_levels > 0.05
            if np.any(refl_lit):
                r_cam = (refl_pos[refl_lit] - true_eye[None, :]) @ true_rot
                r_front = r_cam[:, 2] > 0.3
                if np.any(r_front):
                    rf = r_cam[r_front]
                    ru = intr.fx * (rf[:, 0] / rf[:, 2]) + intr.cx
                    rv = intr.fy * (rf[:, 1] / rf[:, 2]) + intr.cy
                    r_amps = (
                        refl_levels[refl_lit][r_front]
                        * refl_gain[refl_lit][r_front]
                        * float(profile.active_luma_scale)
                        * profile.led_peak_intensity
                    )
                    stamp_gaussian_spots(img, ru, rv, r_amps, profile.bloom_sigma_px * 1.1)

        # Add false-positive ornament reflections blinking synchronously with nearby active LEDs
        if ornament_pos.shape[0] > 0 and active_idx.size > 0:
            orn_cam = (ornament_pos - true_eye[None, :]) @ true_rot
            orn_front = orn_cam[:, 2] > 0.3
            if np.any(orn_front):
                orn_sub = orn_cam[orn_front]
                ou = intr.fx * (orn_sub[:, 0] / orn_sub[:, 2]) + intr.cx
                ov = intr.fy * (orn_sub[:, 1] / orn_sub[:, 2]) + intr.cy
                # Pick up to glints_per_frame that reflect a nearby lit LED
                n_glint = min(profile.glints_per_frame, ou.size)
                sel = rng.choice(ou.size, size=n_glint, replace=False)
                g_amps = rng.uniform(90.0, 210.0, size=sel.size).astype(np.float32)
                stamp_gaussian_spots(img, ou[sel], ov[sel], g_amps, profile.bloom_sigma_px * 1.15)

        if profile.read_noise_std > 0.0:
            img += rng.normal(0.0, profile.read_noise_std, size=img.shape).astype(np.float32)

        img_u8 = np.clip(np.rint(img), 0, 255).astype(np.uint8)
        rel_path = f"frames/{saved_idx:05d}.png"
        cv2.imwrite(str(out_path / rel_path), img_u8)

        frames_meta.append(
            {
                "frameIndex": saved_idx,
                "timestampMs": round(t_cam_ms, 3),
                "pose": {
                    "tx": round(float(meas_eye[0]), 6),
                    "ty": round(float(meas_eye[1]), 6),
                    "tz": round(float(meas_eye[2]), 6),
                    "qx": round(float(meas_quat[0]), 6),
                    "qy": round(float(meas_quat[1]), 6),
                    "qz": round(float(meas_quat[2]), 6),
                    "qw": round(float(meas_quat[3]), 6),
                },
                "imagePath": rel_path,
                "meanLuma": round(float(img_u8.mean()), 4),
            }
        )
        saved_idx += 1

    session_dict = {
        "schemaVersion": 1,
        "ledCount": profile.led_count,
        "intrinsics": intr.to_dict(),
        "codec": {
            "type": codec_cfg.type,
            "slotDurationMs": codec_cfg.slot_duration_ms,
            "codeLength": codec_cfg.code_length,
            "groupCount": codec_cfg.group_count,
            "calibrationSlotDurationMs": codec_cfg.calibration_slot_duration_ms,
            "calibrationSlotCount": codec_cfg.calibration_slot_count,
        },
        "wledEvents": events,
        "frames": frames_meta,
    }
    (out_path / "session.json").write_text(json.dumps(session_dict, indent=2), encoding="utf-8")
    return {
        "profile": profile.name,
        "frame_count": saved_idx,
        "event_count": len(events),
        "true_sync_delay_ms": profile.sync_delay_ms,
        "out_dir": str(out_path),
    }


def _render_bright_room_background(
    cam_rays_flat: np.ndarray,
    c2w: np.ndarray,
    eye: np.ndarray,
    height: int,
    width: int,
    tree_base_r: float = 0.62,
    tree_height: float = 1.9,
) -> np.ndarray:
    """
    Renders 3D bright living-room walls, white bookshelf cubbies, floor, and an opaque
    foliage cone for the tree silhouette (dark pine needles in front of bright shelves).
    """
    rays_w = cam_rays_flat @ c2w.T
    rx, ry, rz = rays_w[:, 0], rays_w[:, 1], rays_w[:, 2]
    room_half = np.float32(3.1)
    ceil_z = np.float32(2.65)
    t_best = np.full(rx.shape[0], 20.0, dtype=np.float32)

    for coord, vel, bound in (
        (eye[0], rx, room_half),
        (eye[0], rx, -room_half),
        (eye[1], ry, room_half),
        (eye[1], ry, -room_half),
        (eye[2], rz, np.float32(0.0)),
        (eye[2], rz, ceil_z),
    ):
        valid = np.abs(vel) > 1e-5
        t = np.where(valid, (bound - coord) / np.where(valid, vel, 1.0), 20.0)
        mask = (t > 0.2) & (t < t_best)
        t_best = np.where(mask, t, t_best)

    wx = eye[0] + t_best * rx
    wy = eye[1] + t_best * ry
    wz = eye[2] + t_best * rz

    # Floor (z near 0): darker warm wood ~45-65; Ceiling (z near ceil_z): bright ~180
    bg = np.full(rx.shape[0], 175.0, dtype=np.float32)
    floor_mask = wz < 0.05
    ceil_mask = wz > ceil_z - 0.05
    bg = np.where(floor_mask, 48.0 + 10.0 * np.sin(wx * 5.0), bg)
    bg = np.where(ceil_mask, 185.0, bg)

    # Walls with crisp high-contrast white bookshelf cubbies (simulating living-room shelving)
    wall_mask = ~(floor_mask | ceil_mask)
    along = np.where(np.abs(wx) > np.abs(wy), wy, wx)
    shelf_band = (np.abs(along) < 1.65) & (wz > 0.15) & (wz < 1.75)
    cubby_u = np.mod(along + 1.65, 0.36)
    cubby_v = np.mod(wz - 0.15, 0.36)
    divider = (cubby_u < 0.03) | (cubby_v < 0.03)
    interior_box = (cubby_u > 0.12) & (cubby_u < 0.28) & (cubby_v > 0.05) & (cubby_v < 0.22)
    shelf_luma = np.where(divider, 215.0, np.where(interior_box, 80.0, 175.0))
    wall_luma = np.where(shelf_band, shelf_luma, 165.0 + 18.0 * np.sin(along * 1.4))
    bg = np.where(wall_mask, wall_luma, bg)

    # Opaque pine foliage cone occluding the bright room wall behind the tree
    # Cone: r(z) = r0 - k * z' where z' = z - 0.18 in [0, H], r0 = tree_base_r * 1.04
    r0 = np.float32(tree_base_r * 1.06)
    k = np.float32((0.88 * tree_base_r) / max(tree_height, 0.5))
    ez = eye[2] - np.float32(0.18)
    a = rx * rx + ry * ry - k * k * rz * rz
    b = np.float32(2.0) * (eye[0] * rx + eye[1] * ry + k * (r0 - k * ez) * rz)
    c = eye[0] * eye[0] + eye[1] * eye[1] - (r0 - k * ez) * (r0 - k * ez)
    disc = b * b - np.float32(4.0) * a * c
    valid_a = (np.abs(a) > 1e-6) & (disc >= 0.0)
    sqrt_disc = np.sqrt(np.maximum(disc, 0.0))
    inv_2a = np.where(valid_a, np.float32(0.5) / np.where(valid_a, a, 1.0), 0.0)
    t1 = (-b - sqrt_disc) * inv_2a
    t2 = (-b + sqrt_disc) * inv_2a
    t_cone = np.where((t1 > 0.2) & (t1 < t2), t1, t2)
    tz_hit = ez + t_cone * rz
    ang = np.arctan2(eye[1] + t_cone * ry, eye[0] + t_cone * rx)
    # Branch/needle foliage modulation covering full tree height up to tip
    in_cone = valid_a & (t_cone > 0.2) & (t_cone < t_best) & (tz_hit >= 0.0) & (
        tz_hit <= tree_height * np.float32(1.03)
    )
    pine_luma = np.float32(58.0) + np.float32(16.0) * np.sin(ang * 13.0 + tz_hit * 24.0)
    bg = np.where(in_cone, pine_luma, bg)

    return bg.reshape(height, width)


def main() -> None:
    parser = argparse.ArgumentParser(description="Simulate a 3D LED scan session.")
    parser.add_argument(
        "--profile",
        default="nominal_living_room",
        choices=sorted(FAULT_PROFILES.keys()),
        help="Fault injection profile preset",
    )
    parser.add_argument("--out", required=True, help="Output session directory")
    parser.add_argument("--leds", type=int, default=None, help="Override LED count")
    args = parser.parse_args()

    profile = FAULT_PROFILES[args.profile]
    if args.leds is not None:
        profile = FaultProfile(**{**profile.__dict__, "led_count": args.leds})

    summary = simulate_scan_session(profile, args.out)
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    main()
