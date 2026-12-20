"""Color-code scan reference pipeline (docs/ALGORITHM_SCAN.md; HISTORY.md 6.22-6.23).

Pose-free LED identification and reconstruction from always-on RGB-coded LEDs:

- ``color``: halo-chromaticity features and the per-color Gaussian classifier.
- ``tracker``: frame-to-frame blob tracking with gap bridging.
- ``decoder``: observation -> LED step mapping (latency, rolling shutter, guard bands) and
  windowed maximum-likelihood decoding against the sent symbol sequences.
- ``sfm``: incremental structure from motion with known correspondences plus bundle adjustment.
- ``take_io``: binary/CSV readers for raw scan recordings and a quick summary CLI.
- ``take``: loads a recorded take (``blobs.bin`` + ``wled.bin`` + ``capture.csv``).
- ``synth``: synthetic takes for tests.
- ``__main__``: ``python -m sim.colorscan <take_dir> [...]`` runs the whole pipeline.

This is the reference the Kotlin implementation (``com.reneclaus.x3dled.core.colorscan``) is
checked against.
"""
