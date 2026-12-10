"""Colour-scan reference pipeline (sim/colorscan) on synthetic data."""

import numpy as np
import pytest

from sim.colorscan.colour import ColourModel, chroma, symbols_from_rgb
from sim.colorscan.decoder import DecodeConfig, decode_windows, observation_steps
from sim.colorscan.pipeline import decode_take, keyframes
from sim.colorscan.sfm import align_to, reconstruct
from sim.colorscan.synth import SynthConfig, synth_take
from sim.colorscan.tracker import track


def test_colour_model_classifies_its_own_means():
    m = ColourModel()
    rgb = np.array([[0.7, 0.15, 0.15], [0.17, 0.51, 0.32], [0.1, 0.1, 0.8]]) * 200
    assert list(m.classify(chroma(rgb))) == [1, 2, 3]


def test_symbols_from_rgb():
    rgb = np.array([[[0, 0, 0], [110, 0, 0], [0, 61, 0], [0, 0, 110]]], dtype=np.uint8)
    assert symbols_from_rgb(rgb).tolist() == [[0, 1, 2, 3]]


def test_tracker_follows_shifting_points_through_dropouts():
    rng = np.random.default_rng(0)
    base = rng.uniform(50, 1000, size=(60, 2))
    frames = []
    for f in range(40):
        pts = base + np.array([3.0 * f, -1.5 * f])
        keep = np.ones(60, bool)
        keep[(np.arange(60) + f) % 7 == 0] = False  # every point misses some frames
        frames.append(pts[keep])
    ids, shifts = track(frames, max_gap=3)
    np.testing.assert_allclose(shifts[5], [3.0, -1.5], atol=0.01)
    # map back: each original point should keep one id across all its frames
    owner = {}
    for f in range(40):
        keep = (np.arange(60) + f) % 7 != 0
        for p, tid in zip(np.where(keep)[0], ids[f], strict=True):
            owner.setdefault(p, set()).add(int(tid))
    assert all(len(s) == 1 for s in owner.values())


def test_observation_steps_respects_guard_and_latency():
    cfg = DecodeConfig(latency_ms=20.0, guard_ms=3.0, row_skew_fraction=0.0)
    send = np.array([0, 33_000_000, 66_000_000, 99_000_000])
    starts = np.array([21e6, 24e6, 40e6, 50e6, 52e6])
    k = observation_steps(starts, 1e6, send, cfg)
    # display of step 0: [20, 53) ms -> guarded [23, 50)
    assert k.tolist() == [-1, 0, 0, -1, -1]


def test_decode_windows_finds_the_sent_led():
    rng = np.random.default_rng(1)
    sym = rng.integers(1, 4, size=(40, 500)).astype(np.int8)
    led = 123
    steps = np.arange(40)
    logp = np.full((40, 3), np.log(0.01))
    logp[steps, sym[steps, led] - 1] = np.log(0.98)
    w = decode_windows(np.zeros(40, np.int64), steps, logp, sym, DecodeConfig(window=16))
    assert len(w) == 2
    assert (w['led'] == led).all() and (w['margin'] > 10).all()


@pytest.fixture(scope='module')
def synthetic():
    take, truth = synth_take(SynthConfig())
    return take, truth


def test_synthetic_decode_is_correct(synthetic):
    take, _ = synthetic
    dec = decode_take(take, DecodeConfig(), calibrate=True, log=lambda *_: None)
    assert abs(dec.latency_ms - 23.0) <= 4.0
    good = dec.windows[dec.windows['margin'] >= 10]
    assert dec.stats['leds_identified'] > 0.8 * take.symbols.shape[1]
    # synthetic track ids are not LED ids; check each identified observation against geometry
    # instead via the end-to-end test. Here: no track decodes to two different LEDs.
    per_track = {}
    for r in good:
        per_track.setdefault(int(r['tid']), set()).add(int(r['led']))
    multi = sum(len(s) > 1 for s in per_track.values())
    assert multi <= 0.01 * len(per_track)


def test_synthetic_end_to_end_matches_truth(synthetic):
    take, truth = synthetic
    dec = decode_take(take, DecodeConfig(), calibrate=False, log=lambda *_: None)
    res = reconstruct(keyframes(dec), take.fx, log=lambda *_: None)
    assert res is not None
    ref = {i: truth[i] for i in range(len(truth))}
    e, ids, _ = align_to(res.points, ref, inlier_m=0.03)
    assert len(ids) > 0.8 * len(truth)
    assert np.median(e) < 0.01
    assert np.mean(e < 0.03) > 0.97
