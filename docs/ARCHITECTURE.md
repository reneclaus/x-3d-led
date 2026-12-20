# System Architecture — `x-3d-led`

## High-Level System Overview

`x-3d-led` separates **platform-independent core logic** (`android/core`), the **Android UI, camera, GPU and sensor host** (`android/app`) and the **Python reference and test tooling** (`sim/`). The same core code runs on the phone, in the desktop replay and simulator CLIs, and in the unit tests (DECISIONS.md G1).

```mermaid
flowchart LR
    subgraph Phone["Android App (:app)"]
        UI["Jetpack Compose UI<br/>(Connect, Trees + Scan page, Play)"]
        Cam["Camera2 + GPU compute<br/>(scan blobs, tracker spots, pose scoring)"]
        IMU["Game rotation vector + gyro"]
        NSD["Android NSD<br/>(mDNS Discovery)"]
        Store["Tree profiles, keyframes,<br/>animation settings, GIFs"]
        Play["PlaybackController<br/>+ AnimationPlaybackService"]
    end

    subgraph Core["Shared Kotlin Core (:core, pure JVM)"]
        WledClient["WLED Client<br/>(HTTP JSON + UDP DDP)"]
        Scan["Color scan<br/>(code, track, decode, SfM, tree frame)"]
        Track["Phone pose<br/>(phone tracker, search)"]
        Anim["3D animations"]
    end

    subgraph External["Hardware or local mock"]
        WLED["WLED controller<br/>(LED string on the tree)"]
        Mock["sim/wled_mock.py"]
    end

    UI --> Play
    Cam --> Scan
    IMU --> Scan
    Cam --> Track
    IMU --> Track
    Scan -->|"RGB code frames"| WledClient
    Scan --> Store
    NSD --> UI
    Store --> Anim
    Track -->|"phone pose"| Anim
    Play --> Anim
    Play -->|"frames (also SentFrames)"| WledClient
    Play -.->|"what was lit"| Track

    WledClient <-->|"HTTP :80 + UDP DDP :4048"| WLED
    WledClient <-->|"HTTP + UDP DDP (local testing)"| Mock
```

How each algorithm works: [ALGORITHM_SCAN.md](ALGORITHM_SCAN.md), [ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md); the animations and Play page: [ANIMATIONS.md](ANIMATIONS.md).

---

## Module Structure

### 1. `android/core` (Pure Kotlin / JVM Module)
No Android framework dependencies. Builds and tests on JDK 17 in seconds; also runs the desktop replay and simulator CLIs.

| Package | Responsibility |
|---|---|
| `com.reneclaus.x3dled.core.model` | `LedCloud`, `LedPoint`, `LedStatus`, `TreeNormalizer`, `ScanComparison` (what a rescan changed per LED), `Vec3`, `RgbBuffer`, WLED models. |
| `com.reneclaus.x3dled.core.wled` | `WledClient` (HTTP JSON info/state/cfg, live mode, frames rate-limited to 30/s, ping probe), `DdpPacketizer`, `LinkPacer` (paces playback by the link's round trip), `WledTransport` for tests. |
| `com.reneclaus.x3dled.core.colorscan` | The scan: `ColorCodePattern` (LED code: ternary Golay words, `TernaryGolay`), `BlobTracker`, `ColorModel`, `ColorCodeDecoder`, `ColorScanSession` (keyframes, coverage), `ColorScanSfm` / `ColorScanSolve` (also incremental, for the live map), `LiveMapper` (live localization, which LEDs go dark, candidate LEDs for gated decoding), `ScanGuide` (the live map upright, with the camera heading, for the scan page's guide views), `ColorScanTreeFrame` (meters, z up, gap filling), `ScanKeyframes` / `TreeSolve` (a tree's stored keyframes and the joint solve for rescans), `TakeIo` / `TakeReplay` (raw recordings), `CsMath` (small rotation helpers). See [ALGORITHM_SCAN.md](ALGORITHM_SCAN.md). |
| `com.reneclaus.x3dled.core.phonetrack` | The shared phone tracker: `TrackingEngine` (per-frame logic), `IdentityTracker`, `ColorGate`, `LatencyEstimator`, `PoseFilter`, `PhonePose` / `PhoneTracking` (the pose animations read), `TrackingVisibility` / `GlowBoost`, `SpotFrame`, `ShownFrames` / `SentFrames` (what the playback loop sent, with times), `SpotFinder` / `ColorSpotFinder` (round-dot detector; CPU reference of the GPU detector), `TrackingRecording`, `FlashSim` (closed-loop simulator). The search when lost: `Search` (inline or on a thread), `PassiveTracker` (search session), `PassiveLocalizer` (Hough seeds, polish, refine, acceptance), `PoseScorer` / `HybridPoseScorer` and `Hough` (inner loops, CPU versions), `TreeCone`, `Pnp` / `CamPose`, `CameraGeometry` / `CameraModel`. See [ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md). |
| `com.reneclaus.x3dled.core.anim` | `LedAnimation` / `TouchAnimation`, `AnimationRegistry`, `AnimationParams` / `ParamSpec`, `ColorPalette`, `SimplexNoise3D`, `PreviewBoost`, `TreeBounds`, and the 14 animations (`BeamGame` is shared by the two games). See [ANIMATIONS.md](ANIMATIONS.md). |
| `com.reneclaus.x3dled.core.gif` | `GifDecoder` (pure Kotlin), `GifFrames`, `DancingSanta` (the default picture). |
| `com.reneclaus.x3dled.core.cli` | Desktop tools, run through Gradle tasks: `runColorScan` (replay scan takes), `runTrackSim`, `runTrackScan`, `runTrackReplay` (the replay tools need your own scans), `runWledSmoke`, `runAnimSmoke`. See [TESTING_AND_SIMULATION.md](TESTING_AND_SIMULATION.md). |

### 2. `android/app` (Android Application Module)
- **Target / Compile SDK**: API 35, **Min SDK**: API 26.
- **UI** (`ui/`): Jetpack Compose + Material 3 + Navigation Compose + StateFlow ViewModels. No tabs: the app opens on **Play** (the animation strip and parameters; [ANIMATIONS.md](ANIMATIONS.md)), whose top bar has the animation picker, the Trees button and the connection button (green when connected, gray when not; rightmost, as on Trees). The connection button opens **Connect** (a list of remembered and discovered controllers, most recently connected first; NSD discovery each time it opens; controllers added by address) as a panel over the current page (Play, Trees or Scan). **Trees** (the saved trees, strip and 3D status views, status shown on the real tree, rename/delete, export to a JSON file, Rescan; titled "Saved Scans") opens over Play, with a back arrow (and the system back button) to return and, at its top right, Scan (a new tree), Import (an exported JSON file becomes a new, active tree, named after the file; it has no keyframes, so no Rescan) and the connection button. The **Scan** page is full screen, opened from Trees: the camera in the top two thirds (identified LEDs and dashed rings over it, a vertical progress bar on the left, back at the top left and the connection button, pulsing red while nothing is connected, plus the debug record toggle, at the top right), the side and top guide views of the live map below it, and Pause/Resume, Inspect and Start/Finish at the bottom (`ScanPage` is the page without its view model, for tests). It ends on a result page (`ScanResultPage`) that compares the new map with the tree's earlier one before saving: the 3D view takes the spare height, LEDs still missing are purple (as "Estimated" on the Trees page once saved), and a red Discard, which asks first, sits beside Save.
- **Scan (`scan/`)**:
  - `ScanController` runs a scan: camera, LED driver, IMU and live decoder; solves on stop (with the tree's earlier keyframes for a rescan); saves a new tree profile or updates the rescanned one; optionally writes the raw recording.
  - `ScanCamera`: Camera2 session with manual exposure (also used by the phone tracker).
  - `ScanGlPipeline`: OES camera texture → GLES 3.1 compute blob detection → blobs, plus the portrait preview.
  - `ScanLedDriver`: sends the RGB code over DDP at 30 Hz from a high-priority thread (white aiming frames when idle, or the Inspect colors); pauses and resumes the code with consecutive step numbers.
  - `ScanSolveService`: foreground service held during the solve, so it keeps running when the user switches apps.
  - `ScanImuRecorder`: game rotation vector (gravity, coverage) and, when recording, raw IMU.
  - `LiveColorScan`: feeds a `ColorScanSession` on a worker thread; hands settled keyframes to a `LiveMapper` on a second thread, whose per-LED drive states (full or off) go to `ScanLedDriver`; passes the map's candidate lists for unidentified blobs back for geometry-gated decoding; runs the final solve, seeded from the live map.
- **Playback and phone pose (`playback/`)**:
  - `PlaybackController`: the 60 fps render loop for the Play page and the tree, per-animation settings, Play/Stop, touches, the projected GIF's view lock, and when the phone tracker runs (while a `usesPhonePose` animation plays, except the GIF with its view locked).
  - `AnimationPlaybackService`: foreground service while streaming to WLED.
  - `PhoneTracker` (with `ScanCamera` and `SpotGlPipeline`, the GPU spot detector): the shared phone tracker; publishes `PhoneTracking.pose`.
  - `GlPoseScorer`: GLES 3.1 compute versions of the pose scorer and Hough vote, used by the search (CPU if they cannot be made).
- **Data (`data/`)**: `TreeProfileStore` (JSON profiles plus the demo tree from `assets/demo_tree.csv`; a scanned tree also keeps its scans' keyframes in `<id>.kfs` for a rescan), `AnimationSettingsStore` (`files/animation_settings.json`), `GifLibrary` (`files/gifs`).
- **WLED (`wled/`)**: `NsdWledDiscovery`, `WledRepository` (the active controller session).
- **3D views (`ui/components/`)**: `TreeMapView` (the tree map on the Trees and scan result pages: status colors on a round base before a curved back wall; drag to orbit, pinch to zoom and pan, double tap to reset), `Tree3DPreviewCanvas` (the Play page's tree in live colors) and `TreeDiorama` (the Play page's room around the tree), all Compose `Canvas` renderers that run under Robolectric.
- **Debug only** (`src/debug`): `PoseScorerBench`, run on the phone through `app_process`.

### 3. `sim/` (Python Reference and Test Tooling)
- **`sim/colorscan`**: Python reference of the scan pipeline (color model, tracker, decoder, SfM with SciPy bundle adjustment), synthetic takes, the raw-take reader (`take_io`) and a CLI that solves one or several recorded takes: `python -m sim.colorscan TAKE…`.
- **Mock WLED Server** (`sim/wled_mock.py`): emulates a WLED device over HTTP + UDP DDP, with an optional live 3D viewer of a generated tree (`sim/tree_generator.py`).

---

## WLED Network Protocol Architecture

### Discovery
1. **Primary**: Android `NsdManager` browsing `_wled._tcp.` (and optionally `_http._tcp.` filtered by WLED signatures).
2. **Fallback**: "Add controller" by IP address / hostname (essential for VLANs, guest Wi-Fi with mDNS isolation, and connecting to a local mock WLED server during development).
3. Both kinds share one list, remembered in `wled_devices.json` (`WledDeviceStore`) and sorted by most recent connection (DECISIONS W7).

### Control & Capabilities (HTTP JSON API)
- `GET http://<host>/json/info`
  - Reads `leds.count` (e.g., `500`), `name`, `ver`, `mac`, `udpport`.
  - The LED count sets the scan's code length and the animation frame size.
- `POST http://<host>/json/state`
  - Enables live mode for DDP streaming and releases the live override (`{"lor": 0}`) when done.

### Real-Time Per-LED Streaming (UDP DDP — Port `4048`)
Why **DDP (Distributed Display Protocol)** instead of WLED's older UDP `DRGB` (port `21324`) or HTTP JSON?
- **500+ LED Support**: `DRGB` is capped at **490 LEDs per packet** (1470 bytes + 2 header bytes). A 500-LED tree exceeds `DRGB`'s single-packet limit!
- **DDP handles arbitrary LED counts natively** via byte-offset fragmentation:
  - Header: **10 bytes** (flags, sequence `1..15`, data type `0x01` RGB 8-bit, destination ID `0x01`, 32-bit big-endian byte offset, 16-bit big-endian payload length).
  - Payload: up to **1440 bytes** (480 RGB LEDs) per UDP datagram.
  - For **500 LEDs** (`1500` bytes):
    - **Packet 1**: offset `0`, length `1440`, `PUSH = 0` (LEDs `0..479`)
    - **Packet 2**: offset `1440`, length `60`, `PUSH = 1` (LEDs `480..499`, latches entire frame atomically on WLED)
- **Rate**: `WledClient` sends at most 30 frames per second and drops the rest: the controller shows at most about 42 (DECISIONS.md W3). A 600-LED frame is 2 UDP packets.
- **Scan code frames**: the scan sends its RGB code over DDP too. A frame shows on all LEDs at once about 23–35 ms after it is sent; the decoder calibrates that latency itself.

---

## Core Data Models & Interchange Format

Tree profiles store an `LedCloud`; scans can also keep their raw streams for desktop replay.

### `LedCloud` (Saved Tree Map)
```json
{
  "schemaVersion": 1,
  "treeId": "living-room-2026",
  "ledCount": 500,
  "coordinateFrame": "NORMALIZED_TREE_METERS",
  "leds": [
    {
      "index": 0,
      "x": 0.312,
      "y": -0.104,
      "z": 0.145,
      "r": 0.329,
      "theta": -0.321,
      "zNorm": 0.081,
      "status": "MEASURED",
      "confidence": 0.94,
      "observationCount": 14,
      "reprojectionErrorPx": 1.2
    }
  ]
}
```

`status` is `MEASURED` (placed by the scan), `INTERPOLATED` (placed along the strand between or past measured neighbors) or `UNSEEN`.

### Raw Scan Recording (take)
With the record toggle on (debug builds), a scan writes `files/scans/scan_<yyyyMMdd_HHmmss>/` on the phone:

| File | Contents |
|---|---|
| `meta.json` | Schema `x3dled-take-v1`: `ColorScanSettings`, camera characteristics (stream size, sensor orientation, intrinsics, distortion, active array), WLED info/state/cfg, IMU sensors, blob field names, and a summary written at stop. |
| `blobs.bin` | Every processed frame's blobs (13 floats each), little-endian (`TakeIo`); none while paused. |
| `wled.bin` | Send times and RGB bytes of every LED code step. |
| `capture.csv` | Per frame: sensor timestamp, exposure, ISO, rolling-shutter skew, focus, AE/AF/AWB state, white-balance gains, intrinsics, crop. |
| `imu.csv` | Gyroscope, accelerometer and game rotation vector. |
| `events.csv` | Scan start, pause, resume and stop. |
| `colorscan.json`, `colorscan_cloud.json` | Written after the solve: decode stats, SfM points and tree-frame alignment; the tree-frame `LedCloud`. |

Takes are not in the repository; to replay one, record your own. Pull a take with `adb exec-out run-as com.reneclaus.x3dled.debug tar cf - -C files/scans <name> | tar xf -` and replay it with `./gradlew :core:runColorScan --args="<take> --tree-out cloud.json"` or `python -m sim.colorscan <take>`. Takes recorded by the earlier capture lab (`files/lab/lab_*`) use the same files and replay the same way.

### Phone-tracking recordings
In debug builds, a long press on the tree locator light on the Play page records for the animations that follow the phone. Recordings go to `files/flashlight/` on the phone and pull the same way as takes (`-C files/flashlight <name>`).

| Recording | Files | Replay |
|---|---|---|
| `track_<stamp>` (phone tracker) | `tree.json`, `spots.bin.gz` (every frame's GPU spots before undistortion, with timing, rotation and intrinsics), `sent.bin.gz` (every frame sent to the tree, with its time), `outcomes.csv` | `./gradlew :core:runTrackReplay --args="<dir>"` |

### Other app files
`files/trees/<id>.json` and `<id>.kfs` (tree profiles and their scans' keyframes), `files/animation_settings.json` (each animation's settings), `files/gifs/` (picked GIFs and `index.json`).
