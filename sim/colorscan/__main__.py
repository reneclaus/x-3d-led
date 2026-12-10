"""Run the colour-scan pipeline on capture-lab takes.

Usage:
    python -m sim.colorscan TAKE_DIR [TAKE_DIR ...] [--source auto|live|video]
                            [--truth truth.json] [--out positions.json] [--no-calibrate]

Several takes are merged into one reconstruction (keyframes from all of them). ``--truth`` is a
JSON ``{led: [x, y, z]}`` in metres; the result is similarity-aligned to it and scored.
"""
# ruff: noqa: E402  (thread limits must be set before NumPy is imported)

from __future__ import annotations

import os

# Bundle adjustment through SciPy otherwise starts one BLAS thread per core (32 here), which
# oversubscribes the machine for little gain. Must be set before NumPy is imported.
for _var in ('OMP_NUM_THREADS', 'OPENBLAS_NUM_THREADS', 'MKL_NUM_THREADS'):
    os.environ.setdefault(_var, '4')

import argparse
import json
from pathlib import Path

import numpy as np

from sim.colorscan.decoder import DecodeConfig
from sim.colorscan.pipeline import decode_take, keyframes
from sim.colorscan.sfm import align_to, reconstruct
from sim.colorscan.take import load_take


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument('takes', nargs='+', type=Path)
    ap.add_argument('--source', default='auto', choices=['auto', 'live', 'video'])
    ap.add_argument('--truth', type=Path)
    ap.add_argument('--out', type=Path)
    ap.add_argument('--no-calibrate', action='store_true')
    ap.add_argument('--cache-dir', type=Path)
    a = ap.parse_args(argv)
    takes = [load_take(d, a.source, a.cache_dir) for d in a.takes]
    per_kf = {}
    for i, tk in enumerate(takes):
        dec = decode_take(tk, DecodeConfig(), calibrate=not a.no_calibrate)
        per_kf.update(keyframes(dec, offset=i * 1_000_000))
    res = reconstruct(per_kf, float(np.median([tk.fx for tk in takes])))
    if res is None:
        return 1
    report = {'leds': len(res.points), 'keyframes_registered': len(res.poses),
              'keyframes': res.keyframes}
    pts = res.points
    if a.truth:
        ref = {int(k): np.array(v) for k, v in json.loads(a.truth.read_text()).items()}
        e, ids, (s, R, t) = align_to(pts, ref)
        pts = {k: s * R @ v + t for k, v in pts.items()}
        report.update(with_truth=len(ids), median_cm=round(float(np.median(e)) * 100, 2),
                      within_3cm=round(float(np.mean(e < 0.03)), 3),
                      within_8cm=round(float(np.mean(e < 0.08)), 3),
                      without_truth=sorted(int(k) for k in set(res.points) - set(ref)))
    print(json.dumps(report))
    if a.out:
        a.out.write_text(json.dumps({int(k): [float(x) for x in v] for k, v in pts.items()}))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
