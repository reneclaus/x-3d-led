# Testing & Simulation Strategy — `x-3d-led`

Testing a physical-world computer vision + IoT Android app requires decoupling hardware dependencies without losing realism. We use a **four-layer local testing strategy** so both the **3D reconstruction algorithms** and the **Android app itself** are rigorously tested right inside the WSL2 devcontainer.

```mermaid
flowchart TB
    L1["Layer 1: Recording Process Simulator (sim/)<br/>Synthetic 3D Trees + Fault Injection -> ScanSession"]
    L2["Layer 2: Algorithm & Protocol JVM Tests (:core:test)<br/>Codec, DDP, Triangulation, BA, Animations, Benchmarks"]
    L3["Layer 3: Headless Android App Tests (:app:testDebugUnitTest)<br/>Robolectric API 35 + Compose UI + Mock WLED + Replay"]
    L4["Layer 4: Live Mock WLED Server & Device Tests<br/>sim/wled_mock.py (3D Viewer) + ADB androidTest"]

    L1 -->|"Standardized ScanSession JSON + Frames"| L2
    L1 -->|"ReplayFixture"| L3
    L2 --> L3
    L3 --> L4
```

---

## Layer 1: Synthetic Recording Process Simulator (`sim/`)

The Python simulator generates realistic synthetic scans of a 500-LED Christmas tree with **known ground truth** and **tunable real-world failure modes**, writing standardized `ScanSession` bundles consumed directly by the Kotlin `:core` reconstruction pipeline.

### 1. Synthetic Tree & Environment Models (`sim/tree_generator.py`)
- **Tree Geometry**:
  - Configurable height ($1.2\text{–}2.5\text{ m}$), base radius ($0.4\text{–}0.9\text{ m}$), and LED count (default `500`, also tested at `200` and `800`).
  - **Strand Layouts**:
    - *Helical wrap* (regular spiral from bottom to top with realistic radial/vertical jitter).
    - *Draped / organic wrap* (irregular vertical zig-zags, inward-tucked LEDs, variable wire slack).
    - *Clustered / dense spots* (intentionally close LEDs testing bloom separation).
- **Physical Occluders**:
  - Solid opaque trunk cylinder along the central axis.
  - Multi-tier conical/disc branch layers + random foliage patches creating realistic **per-view occlusion** (30–65% hidden in any single frame) and **flickering partial occlusion** as the camera moves past needles.

### 2. Configurable Fault Injection Matrix (`sim/faults.py`)

Every real-world failure mode mentioned in our design can be toggled individually or combined into stress profiles:

| Fault Category | Simulated Physics / Mechanism | Test Ranges |
|---|---|---|
| **Occlusion** | Ray-vs-trunk + ray-vs-branch/needle discs; optional permanent dead/deep-buried LEDs | 0% (clean) -> 45% (nominal) -> 65% (harsh) |
| **Camera Shaking** | High-frequency angular tremor (3–8 Hz Perlin/sinusoidal roll/pitch/yaw) + walking vertical bob + variable walking speed / pauses | 0° -> 1.5° RMS -> 4.0° RMS |
| **Pose Noise & Drift** | Additive per-frame Gaussian pose noise + cumulative ARCore-like random-walk drift around the 360° loop | 0 cm -> 3 cm drift -> 8 cm + 3° drift |
| **Sync Delay & Jitter** | Constant WLED-to-camera latency $\Delta t$ + per-packet Wi-Fi jitter + WS281x 15 ms strip scanline skew + frame transition mixing (rolling shutter) | 0 ms -> 120 ± 15 ms -> 250 ± 30 ms |
| **Optical Bloom & Clipping** | Per-LED Gaussian Point Spread Function (PSF) with halo; overlapping LEDs add linearly and clip at 255 | $\sigma = 1.2\text{ px}$ -> $3.5\text{ px}$ |
| **Noise & False Positives** | Ambient room texture, sensor read/shot noise, specular ornament glints (false blobs blinking synchronously with nearby LEDs!), dropped frames (2–10%) | 0 -> 15 glints/frame, 10% drops |

### 3. Standardized Benchmark Profiles & Evaluation (`sim/evaluate.py`)
After running Kotlin `:core` reconstruction on a simulated `ScanSession`, the evaluator performs Umeyama Sim(3)/SE(3) alignment against ground truth and checks:
- **Measured Recovery Rate**: % of 500 LEDs successfully triangulated.
- **Total Coverage**: % recovered after physical strand interpolation.
- **Median & P95 3D Error (cm)**: Euclidean distance to ground truth.
- **False-ID / Gross Outlier Rate**: % of measured LEDs with error $> 10\text{ cm}$.
- **Sync Calibration Error (ms)**: $|\hat{\Delta t} - \Delta t_{\text{true}}|$.
- **Diagnostics**: Generates 3D overlay plots (ground truth vs. reconstructed vs. error vectors) saved under `sim/output/` for visual debugging!

### 4. Built-In Benchmark Suite
1. `clean_baseline`: Zero faults; verifies mathematical exactness (< 0.5 cm median error).
2. `sync_delay_sweep`: Sweeps constant delay from 0 ms to 300 ms + jitter; verifies automatic calibration + guard banding.
3. `heavy_shake_and_drift`: High angular tremor + ARCore loop drift; verifies pose-assisted tracking + bundle adjustment.
4. `heavy_occlusion`: 60% per-view branch occlusion + 5% permanently buried LEDs; verifies strand continuity interpolation.
5. `bloom_and_glints`: Dense tree + large PSF + ornament reflections; verifies interleaved coding + RANSAC + strand outlier rejection.
6. `nominal_living_room` & `harsh_stress`: Combined realistic & worst-case end-to-end profiles run in automated regression tests.

---

## Layer 2: Pure JVM Unit & Algorithm Tests (`android/core`)

Run via `./gradlew :core:test` (fast, < 5–10 seconds, zero Android dependencies):
- **WLED Protocol Tests**:
  - DDP packet byte layout, header flags (`VER1`, `PUSH`), sequence rollover (`1..15`), and multi-packet fragmentation for 1, 480, 481, 500, and 1000 LEDs.
  - JSON parsing of WLED `/json/info` and `/json/state` responses (including malformed payloads, timeouts, HTTP errors).
- **Codec & Sync Tests**:
  - Codebook minimum Hamming distance verification ($d_{\min} \ge 3$), 1-bit error tolerance, 2-bit error rejection.
  - Latency cross-correlation recovery across simulated shifts.
- **Reconstruction Tests**:
  - Direct Kotlin tests ingesting checked-in compact simulator fixtures (and optionally full rendered sessions) verifying accuracy thresholds.
- **Animation Engine Tests**:
  - Determinism, RGB bounds (`0..255`), NaN/Inf safety on degenerate clouds (0 LEDs, 1 LED, collinear LEDs), and frame-time performance (< 2 ms / 500 LEDs).

---

## Layer 3: Headless Android App Testing (`android/app`)

Because `/dev/kvm` is not writable in this devcontainer by default, our primary Android app test suite runs **100% headlessly on the JVM via Robolectric + Jetpack Compose UI Testing** (`./gradlew :app:testDebugUnitTest`):

1. **ViewModel & Repository Tests**:
   - Test `WledRepository` against an in-process **OkHttp `MockWebServer`** + **local ephemeral UDP socket** verifying real HTTP/UDP networking end-to-end.
   - Test `ScanViewModel` state machine (`Idle -> Calibrating -> Scanning -> Reconstructing -> Preview -> Saved`) driven by `ReplayFramePoseSource` feeding a real simulated `ScanSession`!
   - Test `AnimationViewModel` playback lifecycle (start, switch animation, adjust speed/brightness, pause, lifecycle stop releases WLED live mode).
2. **Jetpack Compose UI Tests (under Robolectric API 35)**:
   - Uses `createComposeRule()` with real Compose rendering & semantics tree assertions:
     - **Connect Screen**: displays discovered devices, handles manual IP entry, displays error banner when unreachable, navigates upon successful `/json/info`.
     - **Scan Screen**: displays calibration progress, 360° coverage ring updates as replayed frames arrive, shows LED lock count, transitions to 3D result preview.
     - **Animations Screen**: renders interactive 3D tree canvas without crashes, selects animations, updates parameters, verifies DDP frames are dispatched.
3. **Static Verification**:
   - `./gradlew :app:assembleDebug` (full APK compilation, resource linking, manifest merging, DEXing).
   - `./gradlew :app:lintDebug` (Android Lint checks for permissions, lifecycle, Compose, API level issues).
   - `ktlint` (Kotlin code style).

---

## Layer 4: Live Mock WLED Server & Physical Device Testing

### Mock WLED Server + 3D Visualizer (`sim/wled_mock.py`)
Run locally on the dev machine:
```bash
.venv/bin/python -m sim.wled_mock --leds 500 --http-port 8080 --ddp-port 4048 --viewer
```
- Responds to `GET /json/info` and `POST /json/state` just like a real ESP32 running WLED.
- Receives live UDP DDP frames on port `4048` and renders all 500 LEDs on a virtual 3D Christmas tree in real time!
- Lets you point the Android app (via `adb reverse` or LAN IP) at the mock server to manually test discovery, scanning commands, and 3D animations with zero physical LED hardware.

### Physical Android Device Instrumented Tests (`androidTest`)
When a real phone is connected via ADB (wireless ADB or `usbipd-win` in WSL2 — see [DEV_SETUP.md](DEV_SETUP.md)):
```bash
cd android && ./gradlew :app:connectedDebugAndroidTest
```
Validates real ARCore session initialization, camera permissions, NSD mDNS discovery, and UI flows on physical hardware.
