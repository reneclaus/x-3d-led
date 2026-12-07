# x-3d-led

An Android application and local simulation/testing suite for **3D spatial mapping of ~500 individually addressable Christmas tree LEDs** controlled via **WLED**, followed by **real-time 3D volumetric animations**.

## Overview

1. **Connect to WLED**: Discover a WLED controller on the local Wi-Fi network via mDNS/NSD (or manual IP), query LED count via HTTP JSON, and stream per-LED frames at 30–60 FPS over **UDP DDP** (port `4048`, supporting 500+ LEDs natively).
2. **Guided 360° Walk-Around Scan**: Using **ARCore** 6-DoF camera tracking and locked camera exposure, the app controls the LEDs with a latency-calibrated, error-correcting temporal pattern while the user walks around the tree.
3. **3D Point Cloud Reconstruction**: Multi-view ray triangulation, robust outlier rejection, drift refinement, and physical wire-continuity interpolation recover accurate 3D coordinates `(x, y, z)` for all ~500 LEDs — even under branch occlusion, handheld shake, and Wi-Fi synchronization delays.
4. **3D Volumetric Animations**: Select and customize 3D animations (rainbow planes, spirals, expanding spheres, volumetric noise, snowfall, fire, radar) with an interactive on-device 3D tree preview streamed live to WLED.

## Planned Repository Structure

```text
x-3d-led/
├── README.md
├── pyproject.toml                  # Python simulator & evaluation toolkit environment
├── scripts/
│   └── verify-env.sh               # One-command toolchain verification
├── docs/
│   ├── PLAN.md                     # Phased implementation roadmap & milestones
│   ├── ARCHITECTURE.md             # System, Android module, data model & WLED protocol design
│   ├── ALGORITHMS.md               # 3D LED encoding, sync calibration, triangulation & priors
│   ├── TESTING_AND_SIMULATION.md   # Recording simulator, fault injection & Android app testing
│   └── DEV_SETUP.md                # Devcontainer, WSL2, ADB & local tooling guide
├── android/                        # Android Gradle multi-module project (Phase 1+)
│   ├── core/                       # Pure Kotlin/JVM: WLED client, 3D reconstruction, animations
│   └── app/                        # Android Jetpack Compose + ARCore + Camera UI & Robolectric tests
└── sim/                            # Python simulator, fault injection, mock WLED server & benchmarks
```

## Documentation

- [**Implementation Plan**](docs/PLAN.md) — Phased roadmap, deliverables, and acceptance criteria.
- [**System Architecture**](docs/ARCHITECTURE.md) — Module layout, interfaces, data models, and WLED DDP/JSON protocol.
- [**3D Mapping Algorithms**](docs/ALGORITHMS.md) — Latency calibration, LED coding, tracking, triangulation, and strand priors.
- [**Testing & Simulation Strategy**](docs/TESTING_AND_SIMULATION.md) — Synthetic recording simulator, fault-injection benchmarks, mock WLED server, and headless Android UI/unit testing.
- [**Developer Setup (WSL2 & Devcontainer)**](docs/DEV_SETUP.md) — Installed tools, environment verification, and ADB/device workflows.

## Quick Verification

Verify all installed tools (Java, Android SDK, Gradle, ktlint, Python `.venv`):

```bash
./scripts/verify-env.sh
```
