"""Tests for Umeyama alignment and evaluation metrics."""

import json
from pathlib import Path

import numpy as np
from scipy.spatial.transform import Rotation

from sim.evaluate import evaluate_clouds, umeyama_align
from sim.tree_generator import generate_tree


def test_umeyama_recovers_exact_rigid_transform():
    rng = np.random.default_rng(3)
    src = rng.normal(size=(100, 3))
    r_true = Rotation.from_euler("xyz", [12.0, -25.0, 48.0], degrees=True).as_matrix()
    t_true = np.array([0.45, -0.32, 1.1])
    dst = src @ r_true.T + t_true[None, :]

    scale, r_est, t_est = umeyama_align(src, dst, with_scale=False)
    assert abs(scale - 1.0) < 1e-9
    assert np.allclose(r_est, r_true, atol=1e-6)
    assert np.allclose(t_est, t_true, atol=1e-6)


def test_evaluate_clouds_metrics(tmp_path: Path):
    tree = generate_tree(led_count=100, seed=9)
    gt_path = tmp_path / "gt.json"
    rec_path = tmp_path / "rec.json"
    tree.save_ground_truth(gt_path)

    rec = tree.to_led_cloud_dict()
    # Perturb 5 points slightly and mark 2 as interpolated, 1 as outlier
    rec["leds"][0]["x"] += 0.25  # 25 cm outlier
    rec["leds"][1]["status"] = "INTERPOLATED"
    rec["leds"][2]["status"] = "INTERPOLATED"
    rec_path.write_text(json.dumps(rec), encoding="utf-8")

    metrics = evaluate_clouds(gt_path, rec_path)
    assert metrics.led_count == 100
    assert metrics.measured_count == 98
    assert metrics.interpolated_count == 2
    assert metrics.total_coverage_pct == 100.0
    assert metrics.median_error_cm < 0.01
    assert metrics.outlier_rate_pct > 0.5
