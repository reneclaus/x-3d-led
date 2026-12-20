# Testing & Simulation Strategy — `x-3d-led`

Algorithms are tuned on **recordings of the real tree**, replayed on the desktop through the same
Kotlin code the phone runs (DECISIONS.md G1, G2). The scan is also checked against a Python
reference pipeline; phone tracking also runs in a closed-loop simulator. Unit tests use synthetic
data; the Android UI is tested headlessly with Robolectric.

```mermaid
flowchart TB
    T["Real scan takes"] --> R1["Kotlin replay<br/>./gradlew :core:runColorScan"]
    T --> R2["Python reference<br/>python -m sim.colorscan"]
    T --> R3["Tracking on a scan take<br/>./gradlew :core:runTrackScan"]
    P["Phone tracking recordings"] --> R4["./gradlew :core:runTrackReplay"]
    F["Tracking simulator (FlashSim)"] --> R5["./gradlew :core:runTrackSim, TrackSimTest"]
    S["Synthetic takes (sim/colorscan/synth.py,<br/>ColorScanTest)"] --> U["Unit tests<br/>:core:test, pytest"]
    A["Robolectric + Compose UI tests<br/>:app:testDebugUnitTest"]
    M["Mock WLED server<br/>sim/wled_mock.py"]
```

---

## Layer 1: Real Scan Takes and Desktop Replay

> **Needs your own scans.** No scan takes are included in the repository (each is 200–600 MB
> and specific to one tree). To use these tools, record takes of your own tree with a debug
> build as described here.

Turn on the **record toggle** (the red dot at the top right of the scan page, debug builds; on by default). Each scan then leaves a take in
`files/scans/scan_<stamp>/` (format in [ARCHITECTURE.md](ARCHITECTURE.md)).

```bash
# Pull a take from the phone (into a folder outside the repo: takes are 200–600 MB)
adb exec-out run-as com.reneclaus.x3dled.debug tar cf - -C files/scans <name> | tar xf -

# Kotlin: decode + SfM + tree frame, exactly as on the phone
cd android && ./gradlew :core:runColorScan --args="<take> [<take> ...] --out pts.json --tree-out cloud.json [--dump diag.json]"

# Rescan on the desktop: store take A's keyframes, then add take B to them like the phone does
cd android && ./gradlew :core:runColorScan --args="<takeA> --keyframes-out a.kfs"
cd android && ./gradlew :core:runColorScan --args="<takeB> --keyframes-in a.kfs --tree-out ab.json"

# Live map as on the phone: per-update cost, lag, when and where each LED was localized; the final
# solve is seeded from it
cd android && ./gradlew :core:runColorScan --args="<take> --live-out live.json --tree-out cloud.json"

# A phone rescan as the phone runs it: the tree's keyframes, its map as the live map's start
cd android && ./gradlew :core:runColorScan --args="<take> --keyframes-in tree.kfs --prior-cloud tree.json --live"

# Pin the decoder's display latency (diagnosis)
cd android && ./gradlew :core:runColorScan --args="<take> --latency-ms 27"

# A slower controller or network: the tree shows every step 60 ms later than recorded (not with
# --simulate-off); the decoder should find the latency 60 ms higher
cd android && ./gradlew :core:runColorScan --args="<take> --live --extra-latency-ms 60"

# Decode with a color model fitted to the take's own blobs (as the start-of-scan calibration
# does); without it a take uses the model it was recorded with, or the default
cd android && ./gradlew :core:runColorScan --args="<take> --live --fit-colors"

# Simulate localized LEDs going dark (every 4th kept as an anchor)
cd android && ./gradlew :core:runColorScan --args="<take> --simulate-off --anchor-stride 4 --live-out live.json"
# Live map with and without geometry-gated decoding (A/B)
cd android && ./gradlew :core:runColorScan --args="<take> --live [--no-gate] --dump diag.json"

# Python reference; several takes are solved jointly, --truth scores against a reference
.venv/bin/python -m sim.colorscan <take> [<take> ...] --truth truth.json

# Quick health summary of a take (frame rates, exposure, blob counts, LED timing, IMU rates)
.venv/bin/python -m sim.colorscan.take_io <take>
```

The maintainer's reference for their tree is the joint solve of its first two 2026-12-10 scans
(598/600 LEDs; not in the repo). New takes of a tree are compared to such a reference, a joint
solve of several of its own takes, after a similarity alignment.

## Layer 1b: Phone Tracking: Recordings, Scan Takes and the Simulator

The phone tracker has three ways to be tested off the phone (details and options in
[ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md), "Tools"). Phone recordings and scan
takes **need your own scans** of your own tree (none are in the repository). The simulator runs
on any tree map; the repository has one for trying it:
`android/core/src/test/resources/phonetrack/tree-dec10.json`.

```bash
# Phone recordings (debug builds: long-press the tree locator light on the Play page; formats in ARCHITECTURE.md)
adb exec-out run-as com.reneclaus.x3dled.debug tar cf - -C files/flashlight <track_dir> | tar xf -
cd android && ./gradlew :core:runTrackReplay --args="<track_dir> [--verbose]"

# A scan take as real camera data for tracking: real spots, rotation sensor, intrinsics and sent
# frames; truth from the scan dump's keyframes registered to the map.
cd android && ./gradlew :core:runColorScan --args="<take> --dump dump.json"
cd android && ./gradlew :core:runTrackScan --args="<take> dump.json [--map-err m] [--drop p] [--clutter n] [--tilt deg]"

# Closed-loop simulator on a tree map: scripted walks, sensor errors, latency, rolling shutter,
# clutter; the animation is rendered from the tracked pose and fed back.
cd android && ./gradlew :core:runTrackSim --args="<tree.json> --scenario all [--content flashlight|slice|gif|target|seek] [--beam deg] [--ambient glow]"
```

The search has environment switches for diagnosis (`PL_DEBUG`, `PL_TILT`, `PL_TRUTH`). The
debug APK's `PoseScorerBench` times the search on the phone itself through `app_process`, with
the GPU scorer. Judge tracking changes by fixes, wrong fixes against the scan's keyframes, eye
error and beam error, over several takes and all simulator scenarios.

---

## Layer 2: Pure JVM Unit Tests (`android/core`)

`./gradlew :core:test` (seconds, no Android dependencies):

- **WLED**: DDP header layout, sequence numbers and multi-packet fragmentation; JSON parsing and
  HTTP errors against a mock server.
- **Color scan** (`ColorScanTest`, `ColorCodePatternTest`, `ColorCalibrationTest`):
  - EJML helpers, the color model, the tracker through shifts and dropouts.
  - The decoder identifies tracks and calibrates latency on synthetic steps, at latencies up to
    113 ms without reporting a wrong LED first.
  - SfM recovers a synthetic tree; strand assist places narrow-view and ambiguous LEDs; the live
    map does not start from a pair of panned views (it would never grow).
  - The start-of-scan calibration brings a string with unusual brightness and colors to the
    target brightness and fits its colors; saturated, too-dim and not-in-view colors.
  - Tree frame: up and scale recovery, gravity from the rotation vector, gap filling.
  - Blob layout (halo color fallback), intrinsics from the active array, coverage hints.
  - Code determinism and color levels; take files round-trip through `TakeIo`/`TakeReplay`.
  - Rescan (`ScanKeyframesTest`): a second synthetic walk places LEDs the first never saw,
    keyframe files round-trip, earlier takes are thinned to the budget, prior coverage counts.
- **Phone tracker** (`TrackSimTest`, `ColorSpotFinderTest`, `ColorGateTest`,
  `LatencyEstimatorTest`, `PhonePoseTest`, `TrackingVisibilityTest`, `TrackingRecordingTest`,
  `PassiveLocalizerTest`, `SpotFinderTest`, `TreeConeTest`, `GlowBoostTest`, `QuantilesTest`,
  `FlashlightGlowTest`): short simulator runs under several contents, the
  detector, color gate and latency estimate, the pose and the visibility policies; the search on
  rendered and synthetic frames at several lit densities and its rejection of random lights; the
  glow ramp; recordings round-trip.
- **Models**: `LedCloud` JSON (including legacy profiles with extra keys) and `TreeNormalizer`.
- **Animations** (`AnimationEngineTest`, `AnimationParametersTest`, `NewAnimationsTest`,
  `PreviewRenderTest`, `ProjectionAnimationTest`, `DepthSliceAnimationTest`, `BeamGamesTest`,
  `GifTest`): determinism, RGB bounds, degenerate clouds and frame time; every listed parameter
  changes the picture and no other does; the preview boost; the projection and GIF decoding;
  Depth Slice's touch logic; the games' charging, bursts and shockwaves.

## Layer 3: Python Tests (`sim/`)

`.venv/bin/pytest` (about 15 s):

- `test_colorscan.py`: color model, tracker, decoder timing and windows, and a synthetic take
  decoded and reconstructed end to end against its ground truth.
- `test_take_io.py`: raw take readers and the summary.
- `test_tree_generator.py`, `test_wled_mock.py`: the generated tree and the mock WLED server.

---

## Layer 4: Headless Android App Tests (`android/app`)

App tests run on the JVM, with no emulator, with
**Robolectric (API 35) and Compose UI tests**: `./gradlew :app:testDebugUnitTest`.

- `WledRepositoryTest`: HTTP and UDP against `MockWebServer` and a local socket.
- `ConnectScreenTest`, `PlayScreenTest`, `PlayViewModelTest`, `AnimationPlaybackServiceTest`.
- `PlaybackPhoneTrackerTest`: the flashlight starts the phone tracker by itself; Lock view fixes
  the projection's eye where the tracker has the phone and stops the tracker (Unlock starts it
  again), and does nothing before the phone is tracked; the button label follows the selected
  animation.
- `PreviewRenderingTest`: the on-screen view ignores the brightness slider and is brighter than
  the tree, while the tree gets the settings as set; the view's camera matches the canvas.
- `GifLibraryTest`: the GIF list keeps the newest few, remembers the choice and refuses non-GIFs.
- `PlayScreenshotTest`: renders every animation's page with real graphics into
  `app/build/screenshots/` for eyeballing, and the tree locator badge in all three states
  (`tree_locator.png`).
- `TreesScreenshotTest`: the same for the Trees page, at the default view, turned, and from
  below the base (`TREE_CLOUD=<LedCloud json>` with a fresh Gradle daemon renders a real map).
- `TreeStageTest`: the tree map's stage fills the view, its wall is always the far half and its
  base hides when the camera goes below it.
- `ScanScreenTest`: without camera permission or WLED, Start is disabled and the screen points
  to Connect; the raw-recording switch persists; a rescan shows its banner and can be canceled;
  camera fallback warnings show before a scan, the calibrating notice while calibrating, and a
  calibration warning while scanning. `ScanScreenshotTest` renders the page's states, including
  `scan_camera_warnings.png` and `scan_calibrating.png`.
- `CameraPlanTest`: a Pixel-like camera gets the asked settings without warnings; a smaller
  stream or a lower frame rate, clamped exposure and ISO, no manual sensor, no daylight white
  balance, no lens calibration, and fixed focus each resolve as intended, with their warnings.
- `ScanResultPageTest`: a rescan's result offers Update or Save as new and its legend counts the
  changes; a first scan offers Save, and Discard asks to confirm.
- `TreesScreenTest`, `TreeProfileStoreTest`: Rescan is enabled only for trees with stored
  keyframes; keyframes are saved, updated by a rescan and deleted with the tree; a tree keeps its
  scan colors (levels and model) through a rescan without new ones.
- `ConnectScreenTest`, `WledDeviceStoreTest`: discovery runs when the panel opens; an added
  controller joins the list, connects on a tap, takes the controller's name, renames and deletes;
  discovered ones hide and unhide; the list puts the most recently connected first and survives a
  restart. `ConnectScreenshotTest` renders the panel to `build/screenshots/connect_list.png`.
- `MainActivityTest`: the app opens on Play; the connection button opens and closes the Connect
  panel; Trees opens from Play and its back arrow and the system back button return; the scan
  page opens from Trees and closes back to it.

Static checks: `./gradlew :app:assembleDebug :app:lintDebug`.

Under Robolectric the always-running Play preview keeps the main looper busy, so Compose tests
idle it (`ShadowLooper.idleMainLooper()`) while waiting on view-model state.

The cameras, GPU pipelines, sensors and live timing need a phone and the tree: they are checked
with real takes and recordings (Layers 1 and 1b).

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
