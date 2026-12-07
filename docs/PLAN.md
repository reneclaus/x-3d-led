# Implementation Plan — `x-3d-led`

This document defines the phased roadmap for building, simulating, testing, and verifying the `x-3d-led` Android app and 3D LED mapping system.

## Design Principles

1. **Algorithm-first, simulation-verified**: The 3D reconstruction pipeline lives in a pure Kotlin/JVM module (`android/core`) so it runs identically inside fast JVM tests, offline simulator benchmarks, and on Android devices.
2. **Test without hardware**: Both the scanning algorithm and the Android UI/network stack must be fully testable inside the WSL2 devcontainer with no physical WLED hardware, no Christmas tree, and no Android emulator/KVM requirement.
3. **Resilience to real-world capture faults**: Every scanning algorithm choice must be stress-tested against synthetic branch occlusion, handheld shake, ARCore pose drift, WLED-to-camera latency/jitter, optical bloom, and ornament reflections.
4. **Record-and-replay debugging**: Real scans on a phone should be recordable to a compact session format (same schema as simulator output) so real-world edge cases can be replayed offline and turned into permanent regression tests.

---

## Phase 0: Environment, Tooling & Documentation (Current)

**Goal**: Establish the project plan, architecture docs, and verified local development toolchain.

- [x] Inspect devcontainer environment (JDK 17, Android SDK 35, Python 3.12, `uv`, WSL2/KVM constraints).
- [x] Install Gradle, `ktlint`, and Python simulation/testing dependencies (`numpy`, `scipy`, `opencv-python-headless`, `matplotlib`, `aiohttp`, `pytest`, `ruff`).
- [x] Configure `.gitignore`, `pyproject.toml`, and `scripts/verify-env.sh`.
- [x] Author project documentation (`README.md`, `docs/PLAN.md`, `docs/ARCHITECTURE.md`, `docs/ALGORITHMS.md`, `docs/TESTING_AND_SIMULATION.md`, `docs/DEV_SETUP.md`).

**Exit criteria**: `./scripts/verify-env.sh` passes with all required tools available.

---

## Phase 1: Android Multi-Module Scaffold & Headless Test Harness

**Goal**: Create a clean, compiling Android + Kotlin Gradle project with working headless JVM and Compose UI tests.

**Deliverables**:
- `android/` Gradle project using Version Catalog (`gradle/libs.versions.toml`) and Gradle Wrapper (`./gradlew`):
  - `:core` — pure Kotlin/JVM library (`kotlinx-coroutines`, `kotlinx-serialization-json`, JUnit 5).
  - `:app` — Android app (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, Jetpack Compose Material 3, Navigation Compose, ARCore SDK, Camera2/CameraX).
- Headless Android app test infrastructure in `:app`:
  - **Robolectric 4.14+** targeting API 35.
  - **Jetpack Compose UI tests** (`createComposeRule`) executing locally on JVM via Robolectric.
  - **MockWebServer + embedded local UDP listener** for testing WLED networking in `:app` and `:core`.
- Shared data models in `:core` (`LedCloud`, `LedPoint`, `ScanSession`, `CameraIntrinsics`, `CameraPose`, `WledDevice`).
- Verify `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` all pass inside the devcontainer.

**Exit criteria**: Green build, green `:core` unit tests, green `:app` Robolectric + Compose UI tests, and APK assembled locally.

---

## Phase 2: Recording Simulator & Mock WLED Server (`sim/`)

**Goal**: Build a realistic synthetic Christmas tree & handheld camera recording simulator plus a local mock WLED server before writing complex scanning heuristics.

**Deliverables**:
- **Synthetic Tree Generator** (`sim/tree_generator.py`):
  - Parametric 3D Christmas tree models (conical helix wrap, draped irregular strands, variable height 1.2–2.5 m, 500 LEDs, physical wire spacing constraints).
  - Geometric occluders: central trunk cylinder + layered conical/disc branch foliage shells.
- **Handheld Camera & Fault Simulator** (`sim/camera_sim.py`, `sim/faults.py`):
  - 360° walking trajectory generator with realistic walking bob, variable speed, handheld angular tremor, and optional ARCore-like pose noise & loop-closure drift.
  - Ray-cast visibility & partial-flicker occlusion against trunk/branches.
  - WLED-to-camera synchronization latency (constant offset 30–250 ms + per-frame Wi-Fi jitter) and transition-frame mixing (rolling shutter / exposure integration).
  - Synthetic frame renderer (OpenCV) with Gaussian PSF/bloom, saturation clipping, ambient background noise, ornament specular glints (false positives), and dropped frames.
  - Exports standardized `ScanSession` bundles readable directly by Kotlin `:core`.
- **Evaluation Harness** (`sim/evaluate.py`):
  - Umeyama Sim(3)/SE(3) alignment against ground truth.
  - Metrics: recovery rate (%), median/P95 3D error (cm), false-ID/outlier rate (%), interpolation error on occluded LEDs.
- **Mock WLED Server + 3D Viewer** (`sim/wled_mock.py`):
  - Serves WLED HTTP JSON endpoints (`/json/info`, `/json/state`, `/json`) and listens on UDP DDP port `4048` (configurable port).
  - Optional local web/matplotlib 3D visualizer displaying real-time LED colors on the virtual 500-LED tree.

**Exit criteria**: `pytest` suite passes for simulator & mock WLED server; simulator generates reproducible benchmark datasets covering clean, nominal, and harsh fault profiles.

---

## Phase 3: WLED Discovery & High-FPS DDP Client

**Goal**: Reliable LAN discovery, device inspection, and 30–60 FPS per-LED streaming to WLED (500+ LEDs).

**Deliverables**:
- `WledTransport` & `WledClient` in `:core`:
  - HTTP JSON client (`GET /json/info`, `POST /json/state`) with timeouts, retries, and clean error reporting.
  - **UDP DDP encoder** (`port 4048`) handling multi-packet fragmentation (`<= 1440` RGB bytes per packet, `PUSH` flag on final packet, sequence counter) for arbitrary LED counts (tested at 100, 500, 1000 LEDs).
  - Clean disconnect / release of WLED realtime override mode (`lor` / timeout restore).
- Android LAN discovery in `:app`:
  - `NsdManager` discovery for `_wled._tcp` (with fallback `_http._tcp` filtering).
  - Manual IP/host entry + quick connection test (especially useful for local mock WLED server & subnets without mDNS).
- Tests:
  - Unit tests verifying DDP binary header layout, fragmentation boundaries, and JSON parsing.
  - Integration tests talking to an in-process mock WLED server (and verified against `sim/wled_mock.py`).
  - Compose UI tests for the WLED Discovery / Connection screen (loading, discovered list, manual IP entry, connection failure states).

**Exit criteria**: App connects to mock WLED server, reads LED count (500), and streams frames over DDP at 60 FPS with zero dropped/corrupted packets.

---

## Phase 4: 3D LED Reconstruction Pipeline (`:core`)

**Goal**: Implement the complete LED detection, temporal decoding, triangulation, refinement, and normalization pipeline in Kotlin `:core`, validated against the simulator benchmark suite.

**Deliverables**:
1. **Sync Latency Calibration**:
   - Known PRBS/chirp flash preamble (~1.5 s) cross-correlated against per-frame image brightness to estimate WLED-to-camera delay $\Delta t$ within $\le 15\text{ ms}$.
2. **LED Encoding & Decoding**:
   - Configurable `LedCodec` supporting:
     - **Sparse/Interleaved ECC Temporal Code** (primary): Hamming-distance $\ge 3$ codewords over a 512–1024 LED address space, interleaved across index groups to prevent adjacent-LED bloom overlap, with transition guard bands.
     - **Color-Augmented / Single-LED Verification Mode** (optional diagnostic/fallback mode).
3. **2D Blob Detection & Short-Window Tracking**:
   - Sub-pixel bright-spot centroid extraction (threshold + connected components + intensity-weighted centroid + bloom separation).
   - Pose-assisted short-window frame-to-frame blob tracking (using camera rotation/motion prediction + Hungarian/nearest-neighbor assignment) to read temporal codes while walking.
4. **Multi-View Triangulation & Robust Estimation**:
   - Back-projected 3D viewing rays from undistorted pixel centroids + camera poses.
   - Pairwise RANSAC + Huber-loss IRLS minimizing reprojection error, enforcing minimum parallax baseline angle.
5. **Global Refinement & Physical Strand Prior**:
   - Gauss-Newton / Levenberg-Marquardt bundle adjustment refinement (camera pose drift + 3D points).
   - Wire-continuity outlier rejection (flagging physically impossible jumps between LED $i$ and neighbors $i \pm 1$).
   - 3D spline/polyline interpolation for fully occluded LEDs, tagged with per-LED confidence (`MEASURED`, `INTERPOLATED`, `UNSEEN`).
6. **Tree Coordinate Normalization**:
   - Gravity-aligned vertical axis, trunk-centered $(x, y)$, normalized scale, and precomputed cylindrical coordinates $(r, \theta, z)$.

**Target Quantitative Acceptance Benchmarks (on 500-LED synthetic trees)**:
| Scenario | Faults Injected | Recovery Rate | Median 3D Error | P95 3D Error | Outlier Rate |
|---|---|---|---|---|---|
| Clean | None | $\ge 99\%$ | $< 0.5\text{ cm}$ | $< 1.0\text{ cm}$ | $< 0.2\%$ |
| Nominal Living Room | 45% per-view occlusion, handheld shake, 120 ms sync delay ± 15 ms jitter, moderate bloom & noise | $\ge 95\%$ (measured) / $100\%$ (w/ interp) | $< 2.0\text{ cm}$ | $< 5.0\text{ cm}$ | $< 1.0\%$ |
| Harsh Stress | 60% occlusion, strong shake + ARCore loop drift, 220 ms delay ± 25 ms jitter, glints & dropped frames | $\ge 88\%$ (measured) / $100\%$ (w/ interp) | $< 3.5\text{ cm}$ | $< 8.0\text{ cm}$ | $< 2.5\%$ |

**Exit criteria**: Kotlin `:core` pipeline passes all simulator benchmark thresholds in automated tests.

---

## Phase 5: Android Scanning Mode (ARCore + Guided Walk UI)

**Goal**: Integrate live ARCore tracking, locked-exposure camera capture, WLED pattern playback, and guided walk UX into the Android app.

**Deliverables**:
- `PoseProvider` & `FrameSource` abstractions:
  - Production implementation: **ARCore** session (`CameraConfig` tuned for crisp LED capture + locked/low exposure compensation + real-time 6-DoF `Pose` and `CameraIntrinsics`).
  - Test/Replay implementation: `SimulatedFrameSource` playing back any `ScanSession` bundle directly through the Android ViewModel & Scan UI!
- **Guided Scan Screen (Jetpack Compose)**:
  - Live camera preview with overlaid detected LED dots (color-coded by decoded/triangulated status).
  - **360° Coverage Ring**: Visual indicator showing which angular sectors around the tree have been scanned vs still needed.
  - Real-time diagnostics: tracking quality warning ("Move slower", "Point at tree"), calibrated sync delay (ms), LEDs locked counter (`382 / 500`).
  - Optional **"Record raw session"** toggle saving scan metadata & downsampled frames to app storage for offline debugging.
- **Post-Scan Inspection & Save**:
  - Reconstruction progress screen -> interactive 3D point cloud preview (color-coded by confidence: measured vs interpolated) -> save tree profile to local storage (JSON).
- Tests:
  - Robolectric + Compose UI tests driving the full Scan ViewModel through calibration -> walking -> reconstruction -> result inspection using a mocked/replayed `ScanSession`.

**Exit criteria**: Full scan workflow runs end-to-end in Robolectric UI tests and builds cleanly as an installable debug APK.

---

## Phase 6: 3D Animation Engine & Live WLED Playback

**Goal**: Provide a rich, smooth 3D animation library with interactive phone preview and live WLED streaming.

**Deliverables**:
- **3D Animation Engine (`:core`)** — pure deterministic functions over `LedCloud`:
  1. **3D Rainbow Plane** (sweeping color wave along configurable 3D axis / rotating normal)
  2. **Helix / Barber-Pole Spiral** (cylindrical $(\theta, z)$ multi-ribbon twist)
  3. **3D Expanding Spheres / Ripples** (pulsing volumetric shells from shifting 3D centers)
  4. **Volumetric Simplex Noise Plasma** (smooth 3D color fields)
  5. **3D Snowfall & Twinkle** (falling 3D particles + random sparkle decay)
  6. **Volumetric Fire** (rising thermal turbulence from base to tip)
  7. **3D Radar Sweep** (rotating vertical slice with exponential trail)
  8. **3D Fireworks** (rising launch trails bursting into 3D spherical particles)
- **Animation Player & Preview Screen (`:app`)**:
  - Interactive rotatable 3D tree preview (Jetpack Compose Canvas with depth-sorted projected LED dots + touch drag orbit).
  - Animation gallery, speed/brightness/palette/scale sliders, Play/Pause toggle.
  - Background coroutine loop streaming 30–60 FPS DDP frames to WLED (with clean foreground/lifecycle handling).
- Tests:
  - Unit tests for every animation (bounds, no NaN/overflow, determinism, performance budget `< 2 ms` per 500-LED frame on JVM).
  - Compose UI tests for animation selection, parameter updates, and DDP frame streaming to mock WLED server.

**Exit criteria**: Animations render smoothly in preview, pass performance & UI tests, and drive `sim/wled_mock.py`'s 3D viewer at 60 FPS.

---

## Phase 7: End-to-End Verification & Real-Tree Field Tuning

**Goal**: Validate on physical Android hardware + real WLED Christmas tree, and close the loop on any real-world edge cases.

**Deliverables**:
- Physical device instrumented tests (`androidTest`) via wireless ADB / USB.
- Real-world scan recordings captured from a physical 500-LED tree, anonymized/saved into regression fixtures.
- Parameter tuning (exposure lock, WLED brightness during scan, guard-band duration, triangulation thresholds).
- Release APK build configuration & final documentation polish.
