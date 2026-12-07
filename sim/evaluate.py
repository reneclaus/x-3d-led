"""Evaluation harness comparing reconstructed LedCloud JSON against synthetic ground truth."""

from __future__ import annotations

import argparse
import json
import subprocess
from dataclasses import dataclass
from pathlib import Path

import numpy as np


@dataclass(frozen=True)
class EvaluationMetrics:
    led_count: int
    measured_count: int
    interpolated_count: int
    unseen_count: int
    measured_recovery_pct: float
    total_coverage_pct: float
    median_error_cm: float
    p95_error_cm: float
    outlier_rate_pct: float
    interpolated_median_error_cm: float
    alignment_scale: float

    def to_dict(self) -> dict:
        return {
            "ledCount": self.led_count,
            "measuredCount": self.measured_count,
            "interpolatedCount": self.interpolated_count,
            "unseenCount": self.unseen_count,
            "measuredRecoveryPct": round(self.measured_recovery_pct, 2),
            "totalCoveragePct": round(self.total_coverage_pct, 2),
            "medianErrorCm": round(self.median_error_cm, 3),
            "p95ErrorCm": round(self.p95_error_cm, 3),
            "outlierRatePct": round(self.outlier_rate_pct, 2),
            "interpolatedMedianErrorCm": round(self.interpolated_median_error_cm, 3),
            "alignmentScale": round(self.alignment_scale, 5),
        }


def umeyama_align(
    src: np.ndarray,
    dst: np.ndarray,
    with_scale: bool = False,
) -> tuple[float, np.ndarray, np.ndarray]:
    """
    Computes Umeyama alignment `dst ~ scale * R @ src + t` for paired `(N, 3)` point clouds.
    Returns `(scale, R (3x3), t (3,))`.
    """
    if src.shape != dst.shape or src.ndim != 2 or src.shape[1] != 3:
        raise ValueError(f"Expected matching (N, 3) arrays, got {src.shape} vs {dst.shape}")
    if src.shape[0] < 3:
        return 1.0, np.eye(3), np.mean(dst - src, axis=0) if src.shape[0] > 0 else np.zeros(3)

    mu_s = np.mean(src, axis=0)
    mu_d = np.mean(dst, axis=0)
    src_c = src - mu_s
    dst_c = dst - mu_d

    cov = (dst_c.T @ src_c) / float(src.shape[0])
    u, d_vals, vt = np.linalg.svd(cov)
    s_mat = np.eye(3)
    if np.linalg.det(u) * np.linalg.det(vt) < 0.0:
        s_mat[2, 2] = -1.0

    r_mat = u @ s_mat @ vt
    if with_scale:
        var_s = float(np.mean(np.sum(src_c * src_c, axis=1)))
        scale = float(np.trace(np.diag(d_vals) @ s_mat) / max(var_s, 1e-12))
    else:
        scale = 1.0

    t_vec = mu_d - scale * (r_mat @ mu_s)
    return scale, r_mat, t_vec


def evaluate_clouds(
    ground_truth_json: str | Path,
    reconstructed_json: str | Path,
    with_scale: bool = False,
    outlier_threshold_cm: float = 10.0,
) -> EvaluationMetrics:
    """Computes alignment and 3D error metrics between ground-truth and reconstructed LedClouds."""
    gt_data = json.loads(Path(ground_truth_json).read_text(encoding="utf-8"))
    rec_data = json.loads(Path(reconstructed_json).read_text(encoding="utf-8"))

    gt_by_idx = {led["index"]: led for led in gt_data["leds"]}
    rec_by_idx = {led["index"]: led for led in rec_data["leds"]}
    led_count = int(gt_data["ledCount"])

    measured_indices = [
        idx
        for idx, led in rec_by_idx.items()
        if led.get("status") == "MEASURED" and idx in gt_by_idx
    ]
    interp_indices = [
        idx
        for idx, led in rec_by_idx.items()
        if led.get("status") == "INTERPOLATED" and idx in gt_by_idx
    ]
    unseen_count = led_count - len(measured_indices) - len(interp_indices)

    if len(measured_indices) < 3:
        return EvaluationMetrics(
            led_count=led_count,
            measured_count=len(measured_indices),
            interpolated_count=len(interp_indices),
            unseen_count=unseen_count,
            measured_recovery_pct=100.0 * len(measured_indices) / max(led_count, 1),
            total_coverage_pct=(
                100.0 * (len(measured_indices) + len(interp_indices)) / max(led_count, 1)
            ),
            median_error_cm=999.0,
            p95_error_cm=999.0,
            outlier_rate_pct=100.0,
            interpolated_median_error_cm=999.0,
            alignment_scale=1.0,
        )

    src_m = np.array(
        [[rec_by_idx[i]["x"], rec_by_idx[i]["y"], rec_by_idx[i]["z"]] for i in measured_indices],
        dtype=np.float64,
    )
    dst_m = np.array(
        [[gt_by_idx[i]["x"], gt_by_idx[i]["y"], gt_by_idx[i]["z"]] for i in measured_indices],
        dtype=np.float64,
    )

    # Initial alignment + trimmed refinement (top 85% closest) so rare outliers don't skew pose fit
    scale, r_mat, t_vec = umeyama_align(src_m, dst_m, with_scale=with_scale)
    aligned_m = scale * (src_m @ r_mat.T) + t_vec[None, :]
    err_m_cm = np.linalg.norm(aligned_m - dst_m, axis=1) * 100.0
    if src_m.shape[0] >= 20:
        inlier_mask = err_m_cm <= max(np.percentile(err_m_cm, 85), 5.0)
        if np.sum(inlier_mask) >= 10:
            scale, r_mat, t_vec = umeyama_align(
                src_m[inlier_mask], dst_m[inlier_mask], with_scale=with_scale
            )
            aligned_m = scale * (src_m @ r_mat.T) + t_vec[None, :]
            err_m_cm = np.linalg.norm(aligned_m - dst_m, axis=1) * 100.0

    interp_err_cm = np.array([0.0])
    if interp_indices:
        src_i = np.array(
            [[rec_by_idx[i]["x"], rec_by_idx[i]["y"], rec_by_idx[i]["z"]] for i in interp_indices],
            dtype=np.float64,
        )
        dst_i = np.array(
            [[gt_by_idx[i]["x"], gt_by_idx[i]["y"], gt_by_idx[i]["z"]] for i in interp_indices],
            dtype=np.float64,
        )
        aligned_i = scale * (src_i @ r_mat.T) + t_vec[None, :]
        interp_err_cm = np.linalg.norm(aligned_i - dst_i, axis=1) * 100.0

    outliers = int(np.sum(err_m_cm > outlier_threshold_cm))
    return EvaluationMetrics(
        led_count=led_count,
        measured_count=len(measured_indices),
        interpolated_count=len(interp_indices),
        unseen_count=unseen_count,
        measured_recovery_pct=100.0 * len(measured_indices) / max(led_count, 1),
        total_coverage_pct=(
            100.0 * (len(measured_indices) + len(interp_indices)) / max(led_count, 1)
        ),
        median_error_cm=float(np.median(err_m_cm)),
        p95_error_cm=float(np.percentile(err_m_cm, 95)),
        outlier_rate_pct=100.0 * outliers / max(len(measured_indices), 1),
        interpolated_median_error_cm=float(np.median(interp_err_cm)),
        alignment_scale=scale,
    )


def save_diagnostic_plot(
    ground_truth_json: str | Path,
    reconstructed_json: str | Path,
    out_png: str | Path,
) -> None:
    """Saves a 3D comparison plot (ground truth vs aligned reconstructed LEDs)."""
    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    gt_data = json.loads(Path(ground_truth_json).read_text(encoding="utf-8"))
    rec_data = json.loads(Path(reconstructed_json).read_text(encoding="utf-8"))
    gt_pts = np.array([[p["x"], p["y"], p["z"]] for p in gt_data["leds"]])
    rec_pts = np.array([[p["x"], p["y"], p["z"]] for p in rec_data["leds"]])
    statuses = [p.get("status", "UNSEEN") for p in rec_data["leds"]]

    fig = plt.figure(figsize=(8, 7))
    ax = fig.add_subplot(111, projection="3d")
    ax.scatter(
        gt_pts[:, 0],
        gt_pts[:, 1],
        gt_pts[:, 2],
        s=8,
        c="#64748b",
        alpha=0.35,
        label="Ground Truth",
    )

    m_mask = np.array([s == "MEASURED" for s in statuses])
    i_mask = np.array([s == "INTERPOLATED" for s in statuses])
    if np.any(m_mask):
        ax.scatter(
            rec_pts[m_mask, 0],
            rec_pts[m_mask, 1],
            rec_pts[m_mask, 2],
            s=10,
            c="#22c55e",
            label="Measured",
        )
    if np.any(i_mask):
        ax.scatter(
            rec_pts[i_mask, 0],
            rec_pts[i_mask, 1],
            rec_pts[i_mask, 2],
            s=14,
            c="#f59e0b",
            label="Interpolated",
        )

    ax.set_xlabel("X (m)")
    ax.set_ylabel("Y (m)")
    ax.set_zlabel("Z (m)")
    ax.legend()
    plt.tight_layout()
    Path(out_png).parent.mkdir(parents=True, exist_ok=True)
    plt.savefig(out_png, dpi=150)
    plt.close(fig)


def run_kotlin_reconstruct(session_dir: Path, out_cloud_json: Path, android_dir: Path) -> None:
    """Invokes the Kotlin `:core` CLI `ReconstructMain` via Gradle."""
    cmd = [
        "./gradlew",
        ":core:runReconstruct",
        f"--args=--session {session_dir.resolve()} --out {out_cloud_json.resolve()}",
        "--quiet",
    ]
    subprocess.run(cmd, cwd=android_dir, check=True)


def main() -> None:
    parser = argparse.ArgumentParser(description="Evaluate reconstructed LedCloud vs ground truth.")
    parser.add_argument("--gt", required=True, help="Path to ground_truth.json")
    parser.add_argument("--rec", required=True, help="Path to reconstructed cloud.json")
    parser.add_argument("--scale", action="store_true", help="Allow Sim(3) scale alignment")
    parser.add_argument("--plot", default=None, help="Optional diagnostic 3D PNG output path")
    args = parser.parse_args()

    metrics = evaluate_clouds(args.gt, args.rec, with_scale=args.scale)
    print(json.dumps(metrics.to_dict(), indent=2))
    if args.plot:
        save_diagnostic_plot(args.gt, args.rec, args.plot)


if __name__ == "__main__":
    main()
