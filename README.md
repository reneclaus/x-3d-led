# x-3d-led

An Android app that maps the **3D positions of a Christmas tree's individually addressable LEDs** (controlled by **WLED**) with the phone camera, then plays **real-time 3D volumetric animations** on them.

## Overview

1. **Connect to WLED**: Discover a WLED controller on the local Wi-Fi network via mDNS/NSD (or manual IP), read the LED count over HTTP JSON, and stream per-LED frames over **UDP DDP** (port `4048`, any LED count).
2. **Colour scan**: every LED shows its own red/green/blue code (an error-correcting Golay code) at 30 Hz while the user walks once around the tree filming it (Camera2 1080p60, 1 ms exposure, GPU blob detection). The phone identifies each LED from its colour sequence live and builds the 3D map as the user walks; once the map knows the camera pose, briefly seen blobs are decoded against just the few LEDs that can be there. LEDs it has placed go dark, except every 4th, which stays lit as a tracking anchor. On stop it refines camera poses and LED positions together (structure from motion on the identified LEDs, no AR tracking).
3. **Tree map**: gravity from the IMU gives up, the LED spacing gives scale, and LEDs that were not seen are placed along the strand. On a 600-LED tree a 1.5-minute walk places 594–597 LEDs to within about 3 cm.
4. **3D Volumetric Animations**: Select and customize 3D animations (rainbow planes, spirals, expanding spheres, volumetric noise, snowfall, fire, radar) with an interactive on-device 3D tree preview streamed live to WLED.

## Repository Structure

```text
x-3d-led/
├── README.md
├── pyproject.toml                  # Python reference pipeline & tooling environment
├── scripts/
│   └── verify-env.sh               # One-command toolchain verification
├── docs/
│   ├── PLAN.md                     # What is done and what is next
│   ├── ARCHITECTURE.md             # System, Android module, data model & WLED protocol design
│   ├── ALGORITHM_SCAN.md           # Colour scan: code, decoding, SfM, tree frame
│   ├── ALGORITHM_FLASHLIGHT.md     # Flashlight: finding the phone by search on every frame
│   ├── ALGORITHM_PHONE_TRACKER.md  # Phone tracker: following the phone frame by frame
│   ├── DECISIONS.md                # Design decisions in force, and why
│   ├── HISTORY.md                  # What was done when, with the measurements
│   ├── TESTING_AND_SIMULATION.md   # Take replay, unit tests, headless app tests, mock WLED
│   └── DEV_SETUP.md                # Devcontainer, WSL2, ADB & local tooling guide
├── android/                        # Android Gradle multi-module project
│   ├── core/                       # Pure Kotlin/JVM: WLED client, colour scan, animations, replay CLI
│   └── app/                        # Jetpack Compose UI, Camera2 + GPU scan pipeline, Robolectric tests
└── sim/                            # Python colour-scan reference, take reader, mock WLED server
```

## Documentation

- [**Implementation Plan**](docs/PLAN.md) — What is done and what comes next.
- [**System Architecture**](docs/ARCHITECTURE.md) — Module layout, interfaces, data models, and WLED DDP/JSON protocol.
- [**Scan Algorithm**](docs/ALGORITHM_SCAN.md) — LED code, blob detection, decoding with latency calibration, structure from motion, tree frame, rescan.
- [**Flashlight Algorithm**](docs/ALGORITHM_FLASHLIGHT.md) — Finding the phone from whatever the tree shows: spots, Hough search, refinement, acceptance, the beam.
- [**Phone Tracker Algorithm**](docs/ALGORITHM_PHONE_TRACKER.md) — Following the phone every frame from identified LEDs, for Flashlight 2, the projected GIF, Depth Slice and the beam games.
- [**Design Decisions**](docs/DECISIONS.md) — The decisions in force: what, why, and what was rejected.
- [**Project History**](docs/HISTORY.md) — The chronological record: experiments, real-tree measurements and changes.
- [**Testing & Simulation Strategy**](docs/TESTING_AND_SIMULATION.md) — Desktop replay of real scans, unit tests, mock WLED server, and headless Android UI testing.
- [**Developer Setup (WSL2 & Devcontainer)**](docs/DEV_SETUP.md) — Installed tools, environment verification, and ADB/device workflows.

## Quick Verification

Verify all installed tools (Java, Android SDK, Gradle, ktlint, Python `.venv`):

```bash
./scripts/verify-env.sh
```
