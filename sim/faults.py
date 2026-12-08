"""Configurable fault injection profiles matching `docs/TESTING_AND_SIMULATION.md`."""

from __future__ import annotations

from dataclasses import dataclass

from sim.tree_generator import LayoutType


@dataclass(frozen=True)
class FaultProfile:
    name: str
    led_count: int = 500
    layout: LayoutType = "helical"
    height_m: float = 1.9
    base_radius_m: float = 0.62
    orbit_radius_m: float = 2.15
    walk_duration_s: float = 28.0
    fps: float = 30.0
    slot_duration_ms: int = 120
    # Occlusion
    occlusion_strength: float = 0.0  # 0.0 (clean), 0.55 (nominal ~45%), 0.78 (harsh ~60%)
    buried_fraction: float = 0.0
    # Camera shaking & walk dynamics
    shake_rms_deg: float = 0.0
    walk_bob_m: float = 0.0
    speed_variation: float = 0.0
    # ARCore-like pose noise & drift
    pose_trans_noise_m: float = 0.0
    pose_rot_noise_deg: float = 0.0
    drift_trans_m: float = 0.0
    drift_rot_deg: float = 0.0
    # WLED-to-camera sync delay & jitter
    sync_delay_ms: float = 0.0
    sync_jitter_ms: float = 0.0
    strip_skew_ms: float = 0.0
    transition_blur_ms: float = 0.0
    # Optical bloom, ambient & false positives
    bloom_sigma_px: float = 1.2
    led_peak_intensity: float = 240.0
    ambient_level: float = 4.0
    read_noise_std: float = 1.0
    glints_per_frame: int = 0
    bright_room_walls: bool = False
    coded_reflections: int = 0
    idle_glow_fraction: float = 0.0
    active_luma_scale: float = 1.0
    drop_frame_prob: float = 0.0
    seed: int = 100


FAULT_PROFILES: dict[str, FaultProfile] = {
    "clean_baseline": FaultProfile(
        name="clean_baseline",
        walk_duration_s=26.0,
        bloom_sigma_px=1.25,
        led_peak_intensity=245.0,
        ambient_level=2.0,
        read_noise_std=0.5,
        seed=101,
    ),
    "sync_delay_sweep": FaultProfile(
        name="sync_delay_sweep",
        walk_duration_s=28.0,
        occlusion_strength=0.35,
        shake_rms_deg=1.0,
        sync_delay_ms=195.0,
        sync_jitter_ms=18.0,
        strip_skew_ms=15.0,
        transition_blur_ms=14.0,
        bloom_sigma_px=1.5,
        ambient_level=6.0,
        read_noise_std=2.0,
        seed=102,
    ),
    "heavy_shake_and_drift": FaultProfile(
        name="heavy_shake_and_drift",
        walk_duration_s=28.0,
        occlusion_strength=0.40,
        shake_rms_deg=3.2,
        walk_bob_m=0.045,
        speed_variation=0.30,
        pose_trans_noise_m=0.004,
        pose_rot_noise_deg=0.18,
        drift_trans_m=0.065,
        drift_rot_deg=2.4,
        sync_delay_ms=110.0,
        sync_jitter_ms=12.0,
        bloom_sigma_px=1.6,
        ambient_level=7.0,
        read_noise_std=2.5,
        seed=103,
    ),
    "heavy_occlusion": FaultProfile(
        name="heavy_occlusion",
        layout="draped",
        walk_duration_s=30.0,
        occlusion_strength=0.76,
        buried_fraction=0.05,
        shake_rms_deg=1.4,
        walk_bob_m=0.025,
        sync_delay_ms=100.0,
        sync_jitter_ms=12.0,
        bloom_sigma_px=1.6,
        ambient_level=7.0,
        read_noise_std=2.0,
        seed=104,
    ),
    "bloom_and_glints": FaultProfile(
        name="bloom_and_glints",
        layout="clustered",
        walk_duration_s=28.0,
        occlusion_strength=0.45,
        shake_rms_deg=1.3,
        sync_delay_ms=95.0,
        sync_jitter_ms=12.0,
        bloom_sigma_px=2.6,
        led_peak_intensity=280.0,
        ambient_level=10.0,
        read_noise_std=3.0,
        glints_per_frame=12,
        seed=105,
    ),
    "nominal_living_room": FaultProfile(
        name="nominal_living_room",
        layout="helical",
        walk_duration_s=28.0,
        occlusion_strength=0.56,
        buried_fraction=0.01,
        shake_rms_deg=1.5,
        walk_bob_m=0.025,
        speed_variation=0.20,
        pose_trans_noise_m=0.0025,
        pose_rot_noise_deg=0.12,
        drift_trans_m=0.025,
        drift_rot_deg=1.0,
        sync_delay_ms=120.0,
        sync_jitter_ms=15.0,
        strip_skew_ms=15.0,
        transition_blur_ms=12.0,
        bloom_sigma_px=1.7,
        led_peak_intensity=250.0,
        ambient_level=8.0,
        read_noise_std=2.5,
        glints_per_frame=5,
        drop_frame_prob=0.02,
        seed=106,
    ),
    "harsh_stress": FaultProfile(
        name="harsh_stress",
        layout="draped",
        walk_duration_s=32.0,
        occlusion_strength=0.75,
        buried_fraction=0.03,
        shake_rms_deg=3.2,
        walk_bob_m=0.04,
        speed_variation=0.30,
        pose_trans_noise_m=0.004,
        pose_rot_noise_deg=0.18,
        drift_trans_m=0.06,
        drift_rot_deg=2.2,
        sync_delay_ms=220.0,
        sync_jitter_ms=25.0,
        strip_skew_ms=15.0,
        transition_blur_ms=16.0,
        bloom_sigma_px=2.2,
        led_peak_intensity=265.0,
        ambient_level=12.0,
        read_noise_std=3.5,
        glints_per_frame=12,
        drop_frame_prob=0.08,
        seed=107,
    ),
    "living_room_bright": FaultProfile(
        name="living_room_bright",
        layout="helical",
        walk_duration_s=28.0,
        slot_duration_ms=95,
        occlusion_strength=0.56,
        buried_fraction=0.01,
        shake_rms_deg=2.0,
        walk_bob_m=0.03,
        speed_variation=0.22,
        pose_trans_noise_m=0.0025,
        pose_rot_noise_deg=0.12,
        drift_trans_m=0.025,
        drift_rot_deg=1.0,
        sync_delay_ms=25.0,
        sync_jitter_ms=10.0,
        strip_skew_ms=12.0,
        transition_blur_ms=10.0,
        bloom_sigma_px=1.6,
        led_peak_intensity=245.0,
        ambient_level=20.0,
        read_noise_std=2.5,
        glints_per_frame=5,
        bright_room_walls=True,
        coded_reflections=12,
        idle_glow_fraction=0.12,
        active_luma_scale=0.68,
        drop_frame_prob=0.02,
        seed=108,
    ),
}
