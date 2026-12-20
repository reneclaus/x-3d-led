"""Color symbols and the halo-chromaticity classifier.

Symbols: 0 = off, 1 = red, 2 = green, 3 = blue (the scan's RGB code uses 1..3).
A blob's color is taken from its unsaturated above-half-level pixels ("halo"): the clipped core
reads white whatever the LED color. Chromaticity = (r, g) / (r + g + b).
"""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np

# Fit on the 2026-12-09 strip-timing take (whole strip one color, 1080p, AWB locked, Pixel 8a,
# WS2812 at level 110, green gain 0.55): 0.28% error on 400k clean observations.
DEFAULT_MU = np.array([[0.7086, 0.1493], [0.1714, 0.5121], [0.1004, 0.0967]])
DEFAULT_COV = np.array(
    [
        [[0.003398, -0.001618], [-0.001618, 0.000949]],
        [[0.008446, -0.010770], [-0.010770, 0.015454]],
        [[0.003009, 0.002684], [0.002684, 0.003381]],
    ]
)


def chroma(rgb: np.ndarray) -> np.ndarray:
    """(n, 3) color (any scale) -> (n, 2) chromaticity (r, g) shares."""
    rgb = np.asarray(rgb, dtype=np.float64)
    s = rgb.sum(axis=1, keepdims=True)
    return rgb[:, :2] / np.maximum(s, 1e-9)


@dataclass
class ColorModel:
    mu: np.ndarray = None  # (3, 2)
    cov: np.ndarray = None  # (3, 2, 2)

    def __post_init__(self):
        if self.mu is None:
            self.mu = DEFAULT_MU.copy()
        if self.cov is None:
            self.cov = DEFAULT_COV.copy()

    @staticmethod
    def fit(x: np.ndarray, labels: np.ndarray) -> ColorModel:
        """x: (n, 2) chromaticity, labels 0..2 (R, G, B)."""
        mu = np.array([x[labels == c].mean(0) for c in range(3)])
        cov = np.array([np.cov(x[labels == c].T) + 1e-6 * np.eye(2) for c in range(3)])
        return ColorModel(mu, cov)

    def loglik(self, x: np.ndarray) -> np.ndarray:
        out = np.empty((len(x), 3))
        for c in range(3):
            ic = np.linalg.inv(self.cov[c])
            d = x - self.mu[c]
            out[:, c] = -0.5 * np.einsum("ni,ij,nj->n", d, ic, d) - 0.5 * np.log(
                np.linalg.det(self.cov[c])
            )
        return out

    def log_posterior(self, x: np.ndarray, outlier: float = 0.02) -> np.ndarray:
        """(n, 3) log P(symbol R/G/B | blob), with an outlier floor so one bad frame cannot veto."""
        ll = self.loglik(x)
        ll -= ll.max(axis=1, keepdims=True)
        p = np.exp(ll)
        p /= p.sum(axis=1, keepdims=True)
        return np.log((1 - outlier) * p + outlier / 3)

    def classify(self, x: np.ndarray) -> np.ndarray:
        """1..3 symbol per row."""
        return self.loglik(x).argmax(axis=1) + 1


def symbols_from_rgb(rgb: np.ndarray) -> np.ndarray:
    """(steps, leds, 3) sent bytes -> (steps, leds) int8 symbols (0 off, 1 R, 2 G, 3 B; a mixed
    color maps to its largest channel)."""
    s = np.zeros(rgb.shape[:2], np.int8)
    lit = rgb.sum(axis=2) > 0
    s[lit] = 1 + np.argmax(rgb[lit], axis=1)
    return s
