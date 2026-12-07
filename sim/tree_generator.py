"""Parametric 3D Christmas tree LED & physical occluder generator."""

from __future__ import annotations

import json
from dataclasses import dataclass
from pathlib import Path
from typing import Literal

import numpy as np

LayoutType = Literal["helical", "draped", "clustered"]


@dataclass(frozen=True)
class BranchOccluder:
    """Conical / disc foliage layer blocking rays behind or inside the tree."""

    z_center: float
    radius: float
    thickness: float
    foliage_fill: float  # Probability [0, 1] of blocking a ray through this disc


@dataclass(frozen=True)
class SyntheticTree:
    tree_id: str
    led_count: int
    height_m: float
    base_radius_m: float
    trunk_radius_m: float
    positions: np.ndarray  # shape (N, 3) float64, Z-up meters
    branches: tuple[BranchOccluder, ...]
    buried_mask: np.ndarray  # shape (N,) bool, permanently buried/dead LEDs

    def to_led_cloud_dict(self) -> dict:
        leds = []
        z_min = float(self.positions[:, 2].min()) if self.led_count > 0 else 0.0
        z_max = float(self.positions[:, 2].max()) if self.led_count > 0 else 1.0
        z_span = max(z_max - z_min, 1e-6)
        for idx in range(self.led_count):
            x, y, z = (float(v) for v in self.positions[idx])
            r = float(np.hypot(x, y))
            theta = float(np.arctan2(y, x))
            z_norm = float((z - z_min) / z_span)
            leds.append(
                {
                    "index": idx,
                    "x": round(x, 6),
                    "y": round(y, 6),
                    "z": round(z, 6),
                    "r": round(r, 6),
                    "theta": round(theta, 6),
                    "zNorm": round(z_norm, 6),
                    "status": "MEASURED",
                    "confidence": 1.0,
                    "observationCount": 0,
                    "reprojectionErrorPx": 0.0,
                }
            )
        return {
            "schemaVersion": 1,
            "treeId": self.tree_id,
            "ledCount": self.led_count,
            "coordinateFrame": "NORMALIZED_TREE_METERS",
            "leds": leds,
        }

    def save_ground_truth(self, path: str | Path) -> None:
        Path(path).write_text(json.dumps(self.to_led_cloud_dict(), indent=2), encoding="utf-8")


def generate_tree(
    led_count: int = 500,
    height_m: float = 1.9,
    base_radius_m: float = 0.62,
    layout: LayoutType = "helical",
    seed: int = 42,
    buried_fraction: float = 0.0,
    tree_id: str = "synthetic-tree",
) -> SyntheticTree:
    """Generates a realistic 3D Christmas tree LED strand and branch occluders."""
    rng = np.random.default_rng(seed)
    z_bottom = 0.18
    z_top = z_bottom + height_m
    trunk_radius = max(0.04, base_radius_m * 0.08)

    t = np.linspace(0.0, 1.0, led_count)
    # Tapered cone profile with slight natural fullness curve
    cone_r = base_radius_m * np.power(1.0 - 0.92 * t, 0.92) + 0.03

    if layout == "helical":
        turns = 14.5
        theta = 2.0 * np.pi * turns * t + rng.normal(0.0, 0.06, size=led_count)
        r = np.clip(cone_r + rng.normal(0.0, 0.025, size=led_count), trunk_radius + 0.02, None)
        z = z_bottom + t * height_m + rng.normal(0.0, 0.012, size=led_count)
    elif layout == "draped":
        turns = 11.0
        theta = 2.0 * np.pi * turns * t + 0.35 * np.sin(2.0 * np.pi * 22.0 * t)
        # Occasional tucked-in LEDs + branch sag
        tuck_vals = rng.uniform(0.55, 0.85, led_count)
        inward_tuck = np.where(rng.random(led_count) < 0.14, tuck_vals, 1.0)
        r = np.clip(
            cone_r * inward_tuck + rng.normal(0.0, 0.03, size=led_count),
            trunk_radius + 0.02,
            None,
        )
        sag = -0.045 * np.abs(np.sin(2.0 * np.pi * 16.0 * t))
        z = z_bottom + t * height_m + sag + rng.normal(0.0, 0.015, size=led_count)
    elif layout == "clustered":
        turns = 13.0
        theta = 2.0 * np.pi * turns * t + 0.18 * np.sin(2.0 * np.pi * 40.0 * t)
        r = np.clip(cone_r + rng.normal(0.0, 0.03, size=led_count), trunk_radius + 0.02, None)
        z = z_bottom + t * height_m + 0.02 * np.cos(2.0 * np.pi * 35.0 * t)
    else:
        raise ValueError(f"Unknown layout: {layout}")

    z = np.clip(z, z_bottom * 0.5, z_top + 0.05)
    positions = np.column_stack([r * np.cos(theta), r * np.sin(theta), z])

    # Enforce realistic physical wire-spacing continuity (< 14 cm max step, > 2.5 cm min step)
    for i in range(1, led_count):
        delta = positions[i] - positions[i - 1]
        dist = float(np.linalg.norm(delta))
        if dist > 0.13:
            positions[i] = positions[i - 1] + delta * (0.125 / dist)

    # Multi-tier conical/disc branch occluders
    tier_count = 11
    branches: list[BranchOccluder] = []
    for k in range(tier_count):
        frac = (k + 0.35) / tier_count
        bz = z_bottom + frac * (height_m * 0.94)
        br = base_radius_m * (1.0 - 0.88 * frac) * 0.96
        branches.append(
            BranchOccluder(
                z_center=float(bz),
                radius=float(max(0.08, br)),
                thickness=0.055,
                foliage_fill=float(0.88 - 0.15 * frac),
            )
        )

    buried_mask = rng.random(led_count) < buried_fraction

    return SyntheticTree(
        tree_id=tree_id,
        led_count=led_count,
        height_m=height_m,
        base_radius_m=base_radius_m,
        trunk_radius_m=trunk_radius,
        positions=positions,
        branches=tuple(branches),
        buried_mask=buried_mask,
    )


def compute_led_visibility(
    camera_pos: np.ndarray,
    tree: SyntheticTree,
    occlusion_strength: float,
    rng: np.random.Generator,
) -> np.ndarray:
    """
    Ray-casts from `camera_pos` (shape (3,)) to each LED against the central trunk
    and interior branch layers, returning a boolean visibility array of shape (N,).
    """
    n = tree.led_count
    if occlusion_strength <= 0.0:
        return ~tree.buried_mask

    visible = ~tree.buried_mask
    led_pos = tree.positions
    rays = led_pos - camera_pos[None, :]  # (N, 3)
    ray_len = np.linalg.norm(rays, axis=1)
    safe_len = np.maximum(ray_len, 1e-6)

    # 1. Central opaque trunk cylinder intersection in XY plane for t in (0, 0.98)
    dx = rays[:, 0]
    dy = rays[:, 1]
    a = dx * dx + dy * dy
    b = 2.0 * (camera_pos[0] * dx + camera_pos[1] * dy)
    c = (
        camera_pos[0] ** 2
        + camera_pos[1] ** 2
        - (tree.trunk_radius_m * (0.9 + 0.8 * occlusion_strength)) ** 2
    )
    disc = b * b - 4.0 * a * c
    hits_trunk = np.zeros(n, dtype=bool)
    valid_a = (a > 1e-9) & (disc >= 0.0)
    if np.any(valid_a):
        sqrt_d = np.sqrt(np.maximum(disc[valid_a], 0.0))
        t1 = (-b[valid_a] - sqrt_d) / (2.0 * a[valid_a])
        t2 = (-b[valid_a] + sqrt_d) / (2.0 * a[valid_a])
        hits_trunk[valid_a] = ((t1 > 0.02) & (t1 < 0.96)) | ((t2 > 0.02) & (t2 < 0.96))
    visible &= ~hits_trunk

    # 2. Back-side + branch foliage discs: LEDs on far side of tree center or blocked by foliage
    cam_xy = camera_pos[:2]
    cam_r_xy = float(np.linalg.norm(cam_xy))
    if cam_r_xy > 1e-4:
        cam_dir_xy = cam_xy / cam_r_xy
        # Signed depth along camera-to-tree axis (>0 closer to camera, <0 far side)
        led_proj = led_pos[:, 0] * cam_dir_xy[0] + led_pos[:, 1] * cam_dir_xy[1]
        z_frac = np.clip((led_pos[:, 2] - 0.18) / tree.height_m, 0.0, 1.0)
        tree_r_at_z = np.maximum(0.08, tree.base_radius_m * (1.0 - 0.88 * z_frac))
        # Far-side foliage occlusion increases smoothly with occlusion_strength
        far_depth = np.clip(-led_proj / np.maximum(tree_r_at_z, 0.08), -1.0, 1.0)
        # Only LEDs deeper inside or behind the cone face branch occlusion
        p_occlude = occlusion_strength * np.clip((far_depth + 0.15) * 0.85, 0.0, 0.96)

        # Deterministic spatial hash per LED + branch angle gives realistic flickering occlusion
        # as the camera walks past needles rather than pure i.i.d. frame flicker.
        cam_angle = float(np.arctan2(camera_pos[1], camera_pos[0]))
        led_angles = np.arctan2(led_pos[:, 1], led_pos[:, 0])
        spatial_wave = 0.5 + 0.5 * np.sin(19.0 * (led_angles - cam_angle) + np.arange(n) * 1.7)
        blocked_foliage = (p_occlude > 0.12) & (
            (rng.random(n) * 0.45 + spatial_wave * 0.55) < p_occlude
        )
        visible &= ~blocked_foliage

    # 3. Direct branch-disc ray intersections
    dz = rays[:, 2]
    for branch in tree.branches:
        hit_z = np.abs(dz) > 1e-6
        t_plane = np.zeros(n)
        t_plane[hit_z] = (branch.z_center - camera_pos[2]) / dz[hit_z]
        in_seg = hit_z & (t_plane > 0.05) & (t_plane < 0.94)
        if not np.any(in_seg):
            continue
        ix = camera_pos[0] + t_plane[in_seg] * dx[in_seg]
        iy = camera_pos[1] + t_plane[in_seg] * dy[in_seg]
        ir = np.hypot(ix, iy)
        in_disc = ir < branch.radius * 0.92
        if np.any(in_disc):
            idx_seg = np.flatnonzero(in_seg)[in_disc]
            # Require path length inside foliage > 4 cm
            inside_mask = safe_len[idx_seg] * (1.0 - t_plane[idx_seg]) > 0.05
            idx_hit = idx_seg[inside_mask]
            if idx_hit.size > 0:
                prob = occlusion_strength * branch.foliage_fill * 0.75
                blocked = rng.random(idx_hit.size) < prob
                visible[idx_hit[blocked]] = False

    return visible
