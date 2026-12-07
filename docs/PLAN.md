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

## Phase 1: Android Multi-Module Scaffold & Headless Test Harness (Completed)

**Goal**: Create a clean, compiling Android + Kotlin Gradle project with working headless JVM and Compose UI tests.

**Deliverables**:
- [x] `android/` Gradle project using Version Catalog (`gradle/libs.versions.toml`) and Gradle Wrapper (`./gradlew`):
  - `:core` — pure Kotlin/JVM library (`kotlinx-coroutines`, `kotlinx-serialization-json`, JUnit 5).
  - `:app` — Android app (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, Jetpack Compose Material 3, Navigation Compose, ARCore SDK, Camera2/CameraX).
- [x] Headless Android app test infrastructure in `:app`:
  - **Robolectric 4.14+** targeting API 35.
  - **Jetpack Compose UI tests** (`createComposeRule`) executing locally on JVM via Robolectric.
  - **MockWebServer + embedded local UDP listener** for testing WLED networking in `:app` and `:core`.
- [x] Shared data models in `:core` (`LedCloud`, `LedPoint`, `ScanSession`, `CameraIntrinsics`, `CameraPose`, `WledDevice`).
- [x] Verify `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` all pass inside the devcontainer.

**Exit criteria**: Green build, green `:core` unit tests, green `:app` Robolectric + Compose UI tests, and APK assembled locally.

---

## Phase 2: Recording Simulator & Mock WLED Server (`sim/`) (Completed)

**Goal**: Build a realistic synthetic Christmas tree & handheld camera recording simulator plus a local mock WLED server before writing complex scanning heuristics.

**Deliverables**:
- [x] **Synthetic Tree Generator** (`sim/tree_generator.py`):
  - Parametric 3D Christmas tree models (conical helix wrap, draped irregular strands, variable height 1.2–2.5 m, 500 LEDs, physical wire spacing constraints).
  - Geometric occluders: central trunk cylinder + layered conical/disc branch foliage shells.
- [x] **Handheld Camera & Fault Simulator** (`sim/camera_sim.py`, `sim/faults.py`):
  - 360° walking trajectory generator with realistic walking bob, variable speed, handheld angular tremor, and optional ARCore-like pose noise & loop-closure drift.
  - Ray-cast visibility & partial-flicker occlusion against trunk/branches.
  - WLED-to-camera synchronization latency (constant offset 30–250 ms + per-frame Wi-Fi jitter) and transition-frame mixing (rolling shutter / exposure integration).
  - Synthetic frame renderer (OpenCV) with Gaussian PSF/bloom, saturation clipping, ambient background noise, ornament specular glints (false positives), and dropped frames.
  - Exports standardized `ScanSession` bundles readable directly by Kotlin `:core`.
- [x] **Evaluation Harness** (`sim/evaluate.py`):
  - Umeyama Sim(3)/SE(3) alignment against ground truth.
  - Metrics: recovery rate (%), median/P95 3D error (cm), false-ID/outlier rate (%), interpolation error on occluded LEDs.
- [x] **Mock WLED Server + 3D Viewer** (`sim/wled_mock.py`):
  - Serves WLED HTTP JSON endpoints (`/json/info`, `/json/state`, `/json`) and listens on UDP DDP port `4048` (configurable port).
  - Optional local web/matplotlib 3D visualizer displaying real-time LED colors on the virtual 500-LED tree.

**Exit criteria**: `pytest` suite passes for simulator & mock WLED server; simulator generates reproducible benchmark datasets covering clean, nominal, and harsh fault profiles.

---

## Phase 3: WLED Discovery & High-FPS DDP Client (Completed)

**Goal**: Reliable LAN discovery, device inspection, and 30–60 FPS per-LED streaming to WLED (500+ LEDs).

**Deliverables**:
- [x] `WledTransport` & `WledClient` in `:core`:
  - HTTP JSON client (`GET /json/info`, `POST /json/state`) with timeouts, retries, and clean error reporting.
  - **UDP DDP encoder** (`port 4048`) handling multi-packet fragmentation (`<= 1440` RGB bytes per packet, `PUSH` flag on final packet, sequence counter) for arbitrary LED counts (tested at 100, 500, 1000 LEDs).
  - Clean disconnect / release of WLED realtime override mode (`lor` / timeout restore).
- [x] Android LAN discovery in `:app`:
  - `NsdManager` discovery for `_wled._tcp` (with fallback `_http._tcp` filtering).
  - Manual IP/host entry + quick connection test (especially useful for local mock WLED server & subnets without mDNS).
- [x] Tests:
  - Unit tests verifying DDP binary header layout, fragmentation boundaries, and JSON parsing.
  - Integration tests talking to an in-process mock WLED server (and verified against `sim/wled_mock.py`).
  - Compose UI tests for the WLED Discovery / Connection screen (loading, discovered list, manual IP entry, connection failure states).

**Exit criteria**: App connects to mock WLED server, reads LED count (500), and streams frames over DDP at 60 FPS with zero dropped/corrupted packets.

---

## Phase 4: 3D LED Reconstruction Pipeline (`:core`) (Completed)

**Goal**: Implement the complete LED detection, temporal decoding, triangulation, refinement, and normalization pipeline in Kotlin `:core`, validated against the simulator benchmark suite.

**Deliverables**:
1. [x] **Sync Latency Calibration**:
   - Known PRBS/chirp flash preamble (~1.5 s) cross-correlated against per-frame image brightness to estimate WLED-to-camera delay $\Delta t$ within $\le 15\text{ ms}$.
2. [x] **LED Encoding & Decoding**:
   - Configurable `LedCodec` supporting `SPARSE_ECC_V1` (4 interleaved groups, `(13, 8, 4)` extended Hamming code XOR `0x1555`, `BLANK` + start/end anchors).
3. [x] **2D Blob Detection & Short-Window Tracking**:
   - Sub-pixel bright-spot centroid extraction + 1D epipolar/depth-parameterized short-window tracking (`ShortWindowTracker`) and top-down strand-guided recovery (`GuidedLedMatcher`).
4. [x] **Multi-View Triangulation & Robust Estimation**:
   - Back-projected 3D viewing rays from undistorted pixel centroids + camera poses.
   - Pairwise RANSAC + Huber-loss IRLS minimizing reprojection error, enforcing minimum parallax baseline angle.
5. [x] **Global Refinement & Physical Strand Prior**:
   - Schur-Complement Levenberg-Marquardt keyframe-spline bundle adjustment (`BundleAdjuster`) + adaptive local wire-continuity outlier rejection (`StrandPriorProcessor`) + Catmull-Rom interpolation (`MEASURED`, `INTERPOLATED`, `UNSEEN`).
6. [x] **Tree Coordinate Normalization**:
   - Gravity-aligned vertical axis, trunk-centered $(x, y)$, normalized scale, and precomputed cylindrical coordinates $(r, \theta, z)$.

**Target Quantitative Acceptance Benchmarks (on 500-LED synthetic trees — All 7 Profiles Passing)**:
| Scenario | Faults Injected | Recovery Rate | Median 3D Error | P95 3D Error | Outlier Rate |
|---|---|---|---|---|---|
| Clean | None | $\ge 99\%$ | $< 0.5\text{ cm}$ | $< 1.0\text{ cm}$ | $< 0.2\%$ |
| Nominal Living Room | 45% per-view occlusion, handheld shake, 120 ms sync delay ± 15 ms jitter, moderate bloom & noise | $\ge 95\%$ (measured) / $100\%$ (w/ interp) | $< 2.0\text{ cm}$ | $< 5.0\text{ cm}$ | $< 1.0\%$ |
| Harsh Stress | 60% occlusion, strong shake + ARCore loop drift, 220 ms delay ± 25 ms jitter, glints & dropped frames | $\ge 88\%$ (measured) / $100\%$ (w/ interp) | $< 3.5\text{ cm}$ | $< 8.0\text{ cm}$ | $< 2.5\%$ |

**Exit criteria**: Kotlin `:core` pipeline passes all simulator benchmark thresholds in automated tests.

---

## Phase 5: Android Scanning Mode (ARCore + Guided Walk UI) (Completed)

**Goal**: Integrate live ARCore tracking, locked-exposure camera capture, WLED pattern playback, and guided walk UX into the Android app.

**Deliverables**:
- [x] `FramePoseSource` abstractions (`ArCoreFramePoseSource`, `ArCorePoseConverter`, `ReplayFramePoseSource`, `DemoScanSessionGenerator`).
- [x] **Guided Scan Screen (Jetpack Compose)**:
  - Live/replay grayscale camera preview with detected LED blob overlay and **24-bin 360° Coverage Ring**.
  - Real-time diagnostics HUD (FPS, tracking health, coverage %, blob count).
  - Optional **"Record raw session"** toggle (`SessionRecorder`).
- [x] **Post-Scan Inspection & Multi-Tree Profiles**:
  - Reconstruction progress card -> interactive 3D confidence preview (`Tree3DPreviewCanvas`) -> save/switch/rename/delete/export profiles in `TreeProfileStore` + built-in 500-LED Demo Tree.
- [x] Tests: Robolectric + Compose UI tests (`ScanViewModelTest`, `ScanScreenTest`, `TreesScreenTest`, `TreeProfileStoreTest`, `ArCorePoseConversionTest`).

**Exit criteria**: Full scan workflow runs end-to-end in Robolectric UI tests and builds cleanly as an installable debug APK.

---

## Phase 6: 3D Animation Engine & Live WLED Playback (Completed)

**Goal**: Provide a rich, smooth 3D animation library with interactive phone preview and live WLED streaming.

**Deliverables**:
- [x] **3D Animation Engine (`:core`)** — pure deterministic functions over `LedCloud` (`RainbowPlane`, `HelixSpiral`, `ExpandingSpheres`, `VolumetricPlasma`, `SnowfallTwinkle`, `VolumetricFire`, `RadarSweep`, `Fireworks3D`).
- [x] **Animation Player & Preview Screen (`:app`)**:
  - Interactive rotatable 3D tree preview (`Tree3DPreviewCanvas` in `LIVE_RGB` mode).
  - Animation gallery, speed/brightness/palette/scale controls, Play/Pause/Stop.
  - Persistent `AnimationPlaybackService` (`foregroundServiceType="specialUse"`) for background 60 FPS DDP streaming + clean `releaseLiveOverride()`.
- [x] Tests: `:core` `AnimationEngineTest` (`< 2 ms` per 500-LED frame), `PlayViewModelTest`, `PlayScreenTest`, `AnimationPlaybackServiceTest`, and live 60 FPS DDP stream test against `sim/wled_mock.py`.

**Exit criteria**: Animations render smoothly in preview, pass performance & UI tests, and drive `sim/wled_mock.py` at 60 FPS.

---

## Phase 7: End-to-End Verification & Real-Tree Field Tuning (Device-Independent Readiness Complete)

**Goal**: Validate on physical Android hardware + real WLED Christmas tree, and close the loop on any real-world edge cases.

**Deliverables**:
- [x] Live-mode Robolectric thread-safety & raw recording test (`ScanOrchestratorLiveTest`).
- [x] GPU vs CPU compute-shader parity instrumented test (`GlBlobExtractorInstrumentedTest` compiling via `:app:assembleDebugAndroidTest`; target isolated Android Emulator AVD rather than user's physical Pixel).
- [x] Physical device instrumented smoke test (`AppSmokeInstrumentedTest`) compiling via `:app:assembleDebugAndroidTest`.
- [ ] Real-world scan recordings captured from a physical 500-LED tree on hardware (`androidTest` run via ADB).
- [ ] Field parameter tuning on physical tree (exposure lock, WLED brightness during scan, guard-band duration).
- [x] Release APK ProGuard configuration (`proguard-rules.pro`) & final documentation polish.
