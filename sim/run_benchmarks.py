"""End-to-end benchmark runner: Python simulator -> Kotlin `:core:runReconstruct` -> evaluator."""

from __future__ import annotations

import argparse
import json
import time
from pathlib import Path

from sim.camera_sim import simulate_scan_session
from sim.evaluate import evaluate_clouds, run_kotlin_reconstruct, save_diagnostic_plot
from sim.faults import FAULT_PROFILES

THRESHOLDS = {
    "clean_baseline": {
        "min_measured_pct": 99.0,
        "max_median_cm": 0.5,
        "max_p95_cm": 1.0,
        "max_outlier_pct": 0.2,
    },
    "nominal_living_room": {
        "min_measured_pct": 95.0,
        "min_total_pct": 100.0,
        "max_median_cm": 2.0,
        "max_p95_cm": 5.0,
        "max_outlier_pct": 1.0,
    },
    "harsh_stress": {
        "min_measured_pct": 88.0,
        "min_total_pct": 100.0,
        "max_median_cm": 3.5,
        "max_p95_cm": 8.0,
        "max_outlier_pct": 2.5,
    },
    "living_room_bright": {
        "min_measured_pct": 89.0,
        "min_total_pct": 100.0,
        "max_median_cm": 2.5,
        "max_p95_cm": 6.0,
        "max_outlier_pct": 2.0,
    },
}


def run_suite(profiles: list[str], out_root: Path, android_dir: Path, plots: bool = False) -> bool:
    out_root.mkdir(parents=True, exist_ok=True)
    all_passed = True
    results = []

    for name in profiles:
        profile = FAULT_PROFILES[name]
        session_dir = out_root / name / "session"
        rec_path = out_root / name / "reconstructed.json"
        t0 = time.perf_counter()
        sim_summary = simulate_scan_session(profile, session_dir)
        t_sim = time.perf_counter() - t0

        t1 = time.perf_counter()
        run_kotlin_reconstruct(session_dir, rec_path, android_dir)
        t_rec = time.perf_counter() - t1

        metrics = evaluate_clouds(session_dir / "ground_truth.json", rec_path)
        if plots:
            save_diagnostic_plot(
                session_dir / "ground_truth.json",
                rec_path,
                out_root / name / "comparison.png",
            )

        passed = True
        failures = []
        if name in THRESHOLDS:
            th = THRESHOLDS[name]
            if metrics.measured_recovery_pct < th["min_measured_pct"]:
                passed = False
                failures.append(
                    f"measured {metrics.measured_recovery_pct:.1f}% < {th['min_measured_pct']}%"
                )
            if "min_total_pct" in th and metrics.total_coverage_pct < th["min_total_pct"]:
                passed = False
                failures.append(f"total {metrics.total_coverage_pct:.1f}% < {th['min_total_pct']}%")
            if metrics.median_error_cm >= th["max_median_cm"]:
                passed = False
                failures.append(
                    f"median {metrics.median_error_cm:.2f}cm >= {th['max_median_cm']}cm"
                )
            if metrics.p95_error_cm >= th["max_p95_cm"]:
                passed = False
                failures.append(f"p95 {metrics.p95_error_cm:.2f}cm >= {th['max_p95_cm']}cm")
            if metrics.outlier_rate_pct >= th["max_outlier_pct"]:
                passed = False
                failures.append(
                    f"outlier {metrics.outlier_rate_pct:.2f}% >= {th['max_outlier_pct']}%"
                )

        if not passed:
            all_passed = False

        row = {
            "profile": name,
            "frames": sim_summary["frame_count"],
            "simSec": round(t_sim, 2),
            "reconSec": round(t_rec, 2),
            **metrics.to_dict(),
            "passed": passed,
            "failures": failures,
        }
        results.append(row)
        status = "PASS" if passed else f"FAIL ({', '.join(failures)})"
        print(
            f"[{status}] {name:24s} "
            f"meas={metrics.measured_recovery_pct:5.1f}% "
            f"tot={metrics.total_coverage_pct:5.1f}% "
            f"med={metrics.median_error_cm:5.2f}cm "
            f"p95={metrics.p95_error_cm:5.2f}cm "
            f"out={metrics.outlier_rate_pct:4.2f}% "
            f"interpMed={metrics.interpolated_median_error_cm:5.2f}cm "
            f"({t_rec:.1f}s)"
        )

    (out_root / "benchmark_summary.json").write_text(
        json.dumps(results, indent=2), encoding="utf-8"
    )
    return all_passed


def main() -> None:
    parser = argparse.ArgumentParser(description="Run end-to-end 3D LED reconstruction benchmarks.")
    parser.add_argument(
        "--profiles",
        nargs="+",
        default=list(FAULT_PROFILES.keys()),
        choices=sorted(FAULT_PROFILES.keys()),
    )
    parser.add_argument("--out", default="sim/output/benchmarks")
    parser.add_argument("--android-dir", default="android")
    parser.add_argument("--plots", action="store_true")
    args = parser.parse_args()

    ok = run_suite(
        profiles=args.profiles,
        out_root=Path(args.out),
        android_dir=Path(args.android_dir),
        plots=args.plots,
    )
    raise SystemExit(0 if ok else 1)


if __name__ == "__main__":
    main()
