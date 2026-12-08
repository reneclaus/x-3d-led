"""Tests for synthetic camera scan session generator."""

import json
from pathlib import Path

import cv2
import numpy as np

from sim.camera_sim import simulate_scan_session
from sim.faults import FAULT_PROFILES, FaultProfile


def test_simulate_scan_session_writes_valid_bundle(tmp_path: Path):
    profile = FaultProfile(
        **{
            **FAULT_PROFILES["nominal_living_room"].__dict__,
            "led_count": 120,
            "walk_duration_s": 4.0,
            "fps": 15.0,
        }
    )
    out_dir = tmp_path / "session"
    summary = simulate_scan_session(profile, out_dir)
    assert summary["frame_count"] > 60

    session = json.loads((out_dir / "session.json").read_text(encoding="utf-8"))
    gt = json.loads((out_dir / "ground_truth.json").read_text(encoding="utf-8"))

    assert session["schemaVersion"] == 1
    assert session["ledCount"] == 120
    assert gt["ledCount"] == 120
    assert len(session["wledEvents"]) > 24
    assert len(session["frames"]) == summary["frame_count"]

    first_frame = out_dir / session["frames"][0]["imagePath"]
    assert first_frame.exists()
    img = cv2.imread(str(first_frame), cv2.IMREAD_GRAYSCALE)
    assert img is not None
    assert img.shape == (480, 640)
    mean_lumas = [f["meanLuma"] for f in session["frames"]]
    assert max(mean_lumas) > min(mean_lumas) + 1.0
    bright_idx = int(np.argmax(mean_lumas))
    bright_path = out_dir / session["frames"][bright_idx]["imagePath"]
    bright_img = cv2.imread(str(bright_path), cv2.IMREAD_GRAYSCALE)
    assert float(np.max(bright_img)) > 150.0


def test_bright_room_walls_and_coded_reflections(tmp_path: Path):
    profile = FaultProfile(
        **{
            **FAULT_PROFILES["living_room_bright"].__dict__,
            "led_count": 80,
            "walk_duration_s": 3.0,
            "fps": 10.0,
        }
    )
    out_dir = tmp_path / "bright_session"
    summary = simulate_scan_session(profile, out_dir)
    assert summary["frame_count"] > 20
    session = json.loads((out_dir / "session.json").read_text(encoding="utf-8"))
    # Lit room walls + white shelving keep frame-wide mean luminance bright (>= 50 luma)
    assert min(f["meanLuma"] for f in session["frames"]) > 50.0
    # Calibration frame 0 (blank/all-off) already contains bright wall/shelf borders (> 180)
    f0 = cv2.imread(str(out_dir / session["frames"][0]["imagePath"]), cv2.IMREAD_GRAYSCALE)
    assert float(np.percentile(f0, 95)) > 180.0
