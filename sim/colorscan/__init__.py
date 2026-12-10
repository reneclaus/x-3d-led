"""Colour-code scan reference pipeline (DECISIONS.md 6.22).

Pose-free LED identification and reconstruction from always-on RGB-coded LEDs:

- ``colour``: halo-chromaticity features and the per-colour Gaussian classifier.
- ``tracker``: frame-to-frame blob tracking with gap bridging.
- ``decoder``: observation -> LED step mapping (latency, rolling shutter, guard bands) and
  windowed maximum-likelihood decoding against the sent symbol sequences.
- ``sfm``: incremental structure from motion with known correspondences plus bundle adjustment.
- ``take``: loads capture-lab takes (live ``blobs.bin`` or offline re-detection from video).
- ``__main__``: ``python -m sim.colorscan <take_dir> [...]`` runs the whole pipeline.

This is the reference the Kotlin implementation (``com.x3dled.core.colorscan``) is checked against.
"""
