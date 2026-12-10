# Testing & Simulation Strategy — `x-3d-led`

The scan is tuned on **real takes of the real tree**, replayed on the desktop through the same
Kotlin code the phone runs, and checked against a Python reference pipeline. Unit tests use
synthetic data; the Android UI is tested headlessly with Robolectric.

```mermaid
flowchart TB
    T["Real takes (raw scan recordings)"] --> R1["Kotlin replay<br/>./gradlew :core:runColorScan"]
    T --> R2["Python reference<br/>python -m sim.colorscan"]
    S["Synthetic takes (sim/colorscan/synth.py,<br/>ColorScanTest)"] --> U["Unit tests<br/>:core:test, pytest"]
    A["Robolectric + Compose UI tests<br/>:app:testDebugUnitTest"]
    M["Mock WLED server<br/>sim/wled_mock.py"]
```

---

## Layer 1: Real Takes and Desktop Replay

Turn on **Keep raw recording** in the Scan tab (on by default). Each scan then leaves a take in
`files/scans/scan_<stamp>/` (format in [ARCHITECTURE.md](ARCHITECTURE.md)).

```bash
# Pull a take from the phone (keep large data on /wsl_storage, see DEV_SETUP.md)
adb exec-out run-as com.x3dled.app tar cf - -C files/scans <name> | tar xf -

# Kotlin: decode + SfM + tree frame, exactly as on the phone
cd android && ./gradlew :core:runColorScan --args="<take> [<take> ...] --out pts.json --tree-out cloud.json [--dump diag.json]"

# Rescan on the desktop: store take A's keyframes, then add take B to them like the phone does
cd android && ./gradlew :core:runColorScan --args="<takeA> --keyframes-out a.kfs"
cd android && ./gradlew :core:runColorScan --args="<takeB> --keyframes-in a.kfs --tree-out ab.json"

# Live map as on the phone: per-update cost, lag, when and where each LED was localised; the final
# solve is seeded from it
cd android && ./gradlew :core:runColorScan --args="<take> --live-out live.json --tree-out cloud.json"

# A phone rescan as the phone runs it: the tree's keyframes, its map as the live map's start
cd android && ./gradlew :core:runColorScan --args="<take> --keyframes-in tree.kfs --prior-cloud tree.json --live"

# Pin the decoder's display latency (diagnosis)
cd android && ./gradlew :core:runColorScan --args="<take> --latency-ms 27"

# Simulate localised LEDs going dark (every 4th kept as an anchor)
cd android && ./gradlew :core:runColorScan --args="<take> --simulate-off --anchor-stride 4 --live-out live.json"
# Live map with and without geometry-gated decoding (A/B)
cd android && ./gradlew :core:runColorScan --args="<take> --live [--no-gate] --dump diag.json"

# Python reference; several takes are solved jointly, --truth scores against a reference
.venv/bin/python -m sim.colorscan <take> [<take> ...] --truth truth.json

# Quick health summary of a take (frame rates, exposure, blob counts, LED timing, IMU rates)
.venv/bin/python -m sim.colorscan.take_io <take>
```

The current reference is the joint solve of the first two 2026-12-10 scans
(`/wsl_storage/one-wire-hub/captures/lab-2026-12-10/merged_colorscan_cloud.json`, 598/600 LEDs).
New takes are compared to it after a similarity alignment.

---

## Layer 2: Pure JVM Unit Tests (`android/core`)

`./gradlew :core:test` (seconds, no Android dependencies):

- **WLED**: DDP header layout, sequence numbers and multi-packet fragmentation; JSON parsing and
  HTTP errors against a mock server.
- **Colour scan** (`ColorScanTest`, `ColorCodePatternTest`):
  - EJML helpers, the colour model, the tracker through shifts and dropouts.
  - The decoder identifies tracks and calibrates latency on synthetic steps.
  - SfM recovers a synthetic tree; strand assist places narrow-view and ambiguous LEDs.
  - Tree frame: up and scale recovery, gravity from the rotation vector, gap filling.
  - Blob layout (halo colour fallback), intrinsics from the active array, coverage hints.
  - Code determinism and colour levels; take files round-trip through `TakeIo`/`TakeReplay`.
  - Rescan (`ScanKeyframesTest`): a second synthetic walk places LEDs the first never saw,
    keyframe files round-trip, earlier takes are thinned to the budget, prior coverage counts.
- **Models**: `LedCloud` JSON (including legacy profiles with extra keys) and `TreeNormalizer`.
- **Animations**: determinism, RGB bounds, degenerate clouds and frame time.

## Layer 3: Python Tests (`sim/`)

`.venv/bin/pytest` (about 15 s):

- `test_colorscan.py`: colour model, tracker, decoder timing and windows, and a synthetic take
  decoded and reconstructed end to end against its ground truth.
- `test_take_io.py`: raw take readers and the summary.
- `test_tree_generator.py`, `test_wled_mock.py`: the generated tree and the mock WLED server.

---

## Layer 4: Headless Android App Tests (`android/app`)

`/dev/kvm` is not writable in this devcontainer, so app tests run on the JVM with
**Robolectric (API 35) and Compose UI tests**: `./gradlew :app:testDebugUnitTest`.

- `WledRepositoryTest`: HTTP and UDP against `MockWebServer` and a local socket.
- `ConnectScreenTest`, `PlayScreenTest`, `PlayViewModelTest`, `AnimationPlaybackServiceTest`.
- `ScanScreenTest`: without camera permission or WLED, Start is disabled and the screen points
  to Connect; the raw-recording switch persists; a rescan shows its banner and can be cancelled.
- `TreesScreenTest`, `TreeProfileStoreTest`: Rescan is enabled only for trees with stored
  keyframes; keyframes are saved, updated by a rescan and deleted with the tree.
- `MainActivityTest`: the four tabs render and switch.

Static checks: `./gradlew :app:assembleDebug :app:lintDebug`, and `ktlint` for style.

The camera, GPU pipeline and live scan need a phone and the tree: they are checked with real
takes (Layer 1).

---

## Layer 5: Mock WLED Server and Device

### Mock WLED Server + 3D Viewer (`sim/wled_mock.py`)
```bash
.venv/bin/python -m sim.wled_mock --leds 500 --http-port 8080 --ddp-port 4048 --viewer
```
- Answers `GET /json/info` and `POST /json/state` like a real controller.
- Receives DDP frames and draws the LEDs on a generated 3D tree.
- Point the app at it (LAN IP or `adb reverse`) to test discovery and animations without
  hardware.

### Physical Device
Install with `./gradlew :app:assembleDebug` and `adb install -r app/build/outputs/apk/debug/app-debug.apk`
(see [DEV_SETUP.md](DEV_SETUP.md) for wireless ADB). `AppSmokeInstrumentedTest` checks that the
app launches with its tree profiles. Do not run `connectedAndroidTest` on a phone with saved
trees: it uninstalls the app afterwards, which deletes the profiles.
