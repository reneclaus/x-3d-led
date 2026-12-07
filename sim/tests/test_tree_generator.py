"""Tests for synthetic tree generator and occlusion model."""

import numpy as np

from sim.tree_generator import compute_led_visibility, generate_tree


def test_generate_tree_layouts_and_wire_spacing():
    for layout in ("helical", "draped", "clustered"):
        tree = generate_tree(led_count=500, height_m=1.9, base_radius_m=0.62, layout=layout, seed=7)
        assert tree.positions.shape == (500, 3)
        assert tree.positions[:, 2].min() >= 0.05
        assert tree.positions[:, 2].max() <= 2.3
        step_dists = np.linalg.norm(np.diff(tree.positions, axis=0), axis=1)
        assert float(step_dists.max()) <= 0.14
        cloud = tree.to_led_cloud_dict()
        assert cloud["ledCount"] == 500
        assert len(cloud["leds"]) == 500


def test_occlusion_hides_significant_backside_fraction():
    tree = generate_tree(led_count=500, layout="helical", seed=11)
    cam_pos = np.array([0.0, -2.1, 1.1])
    rng = np.random.default_rng(1)

    vis_clean = compute_led_visibility(cam_pos, tree, occlusion_strength=0.0, rng=rng)
    assert int(vis_clean.sum()) == 500

    vis_nom = compute_led_visibility(cam_pos, tree, occlusion_strength=0.56, rng=rng)
    hidden_frac = 1.0 - float(vis_nom.mean())
    assert 0.20 <= hidden_frac <= 0.65
