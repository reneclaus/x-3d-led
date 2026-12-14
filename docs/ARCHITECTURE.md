# System Architecture — `x-3d-led`

## High-Level System Overview

`x-3d-led` separates **platform-independent core logic** (`android/core`), the **Android UI and sensor host** (`android/app`) and the **Python reference and test tooling** (`sim/`).

```mermaid
flowchart LR
    subgraph Phone["Android App (:app)"]
        UI["Jetpack Compose UI<br/>(Connect, Scan, Play, Trees)"]
        Cam["Camera2 1080p60 + GPU blob detection<br/>(ScanCamera, ScanGlPipeline)"]
        IMU["Game rotation vector<br/>(ScanImuRecorder)"]
        NSD["Android NSD<br/>(mDNS Discovery)"]
        Store["Tree profiles<br/>(LedCloud JSON)"]
    end

    subgraph Core["Shared Kotlin Core (:core, pure JVM)"]
        WledClient["WLED Client<br/>(HTTP JSON + UDP DDP)"]
        Scan["Colour scan<br/>(code, track, decode, SfM, tree frame)"]
        Anim["3D Animation Engine"]
    end

    subgraph External["Hardware or local mock"]
        WLED["WLED controller<br/>(LED string on the tree)"]
        Mock["sim/wled_mock.py"]
    end

    UI --> WledClient
    UI --> Anim
    Cam --> Scan
    IMU --> Scan
    Scan -->|"RGB code frames"| WledClient
    Scan --> Store
    NSD --> UI
    Store --> Anim
    Anim --> WledClient

    WledClient <-->|"HTTP :80 + UDP DDP :4048"| WLED
    WledClient <-->|"HTTP + UDP DDP (local testing)"| Mock
```

---

## Module Structure

### 1. `android/core` (Pure Kotlin / JVM Module)
No Android framework dependencies. Builds and tests on JDK 17 in seconds; also runs the desktop replay CLI.

| Package | Responsibility |
|---|---|
| `com.x3dled.core.model` | `LedCloud`, `LedPoint`, `LedStatus`, `TreeNormalizer`, `Vec3`, `RgbBuffer`, WLED models. |
| `com.x3dled.core.wled` | `WledClient` (HTTP JSON info/state/cfg, live mode), `DdpPacketizer`, `WledTransport` for tests. |
| `com.x3dled.core.colorscan` | The scan: `ColorCodePattern` (LED code: ternary Golay words, `TernaryGolay`), `BlobTracker`, `ColorModel`, `ColorCodeDecoder`, `ColorScanSession` (keyframes, coverage), `ColorScanSfm` / `ColorScanSolve` (also incremental, for the live map), `LiveMapper` (live localisation, which LEDs go dark, candidate LEDs for gated decoding), `ColorScanTreeFrame` (metres, z up, gap filling), `ScanKeyframes` / `TreeSolve` (a tree's stored keyframes and the joint solve for rescans), `TakeIo` / `TakeReplay` (raw recordings). See [ALGORITHM_SCAN.md](ALGORITHM_SCAN.md). |
| `com.x3dled.core.anim` | `LedAnimation` interface, animation registry, palettes, 3D noise and the built-in animations. |
| `com.x3dled.core.cli` | `ColorScanMain` (replay recorded takes: `./gradlew :core:runColorScan`), WLED and animation smoke tests. |

### 2. `android/app` (Android Application Module)
- **Target / Compile SDK**: API 35, **Min SDK**: API 26.
- **UI**: Jetpack Compose + Material 3 + Navigation Compose + StateFlow ViewModels. Tabs: Connect, Scan, Play, Trees.
- **Scan (`com.x3dled.app.scan`)**:
  - `ScanController` runs a scan: camera, LED driver, IMU and live decoder; solves on stop (with the tree's earlier keyframes for a rescan); saves a new tree profile or updates the rescanned one; optionally writes the raw recording.
  - `ScanCamera`: Camera2 session with manual exposure.
  - `ScanGlPipeline`: OES camera texture → GLES 3.1 compute blob detection → blobs, plus the portrait preview.
  - `ScanLedDriver`: sends the RGB code over DDP at 30 Hz (white aiming frames when idle).
  - `ScanSolveService`: foreground service held during the solve, so it keeps running when the user switches apps.
  - `ScanImuRecorder`: game rotation vector (gravity, coverage) and, when recording, raw IMU.
  - `LiveColorScan`:
    - Feeds a `ColorScanSession` on a worker thread.
    - Hands settled keyframes to a `LiveMapper` on a second thread; its per-LED drive states (full or off) go to `ScanLedDriver`.
    - Passes the map's candidate lists for unidentified blobs back to the worker for geometry-gated decoding, and the gated identifications back into the map.
    - Runs the final solve, seeded from the live map.
- **Trees and playback**: `TreeProfileStore` (JSON profiles plus the demo tree; a scanned tree also keeps its scans' keyframes in `<id>.kfs` for a rescan), `PlaybackController` with `AnimationPlaybackService` (foreground service streaming DDP).
- **3D Viewer**: `Tree3DPreviewCanvas`, a Compose `Canvas` point-cloud renderer (drag to orbit, zoom, reference floor), testable under Robolectric.

### 3. `sim/` (Python Reference and Test Tooling)
- **`sim/colorscan`**: Python reference of the scan pipeline (colour model, tracker, decoder, SfM with SciPy bundle adjustment), synthetic takes, the raw-take reader (`take_io`) and a CLI that solves one or several recorded takes: `python -m sim.colorscan TAKE…`.
- **Mock WLED Server** (`sim/wled_mock.py`): emulates a WLED device over HTTP + UDP DDP, with an optional live 3D viewer of a generated tree (`sim/tree_generator.py`).

---

## WLED Network Protocol Architecture

### Discovery
1. **Primary**: Android `NsdManager` browsing `_wled._tcp.` (and optionally `_http._tcp.` filtered by WLED signatures).
2. **Fallback**: Manual IP address / hostname entry (essential for VLANs, guest Wi-Fi with mDNS isolation, and connecting to a local mock WLED server during development).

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
- **Performance**: 2 UDP packets/frame -> easily sustains **30–60 FPS** over Wi-Fi with minimal CPU and latency.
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

`status` is `MEASURED` (placed by the scan), `INTERPOLATED` (placed along the strand between or past measured neighbours) or `UNSEEN`.

### Raw Scan Recording (take)
With "Keep raw recording" on, a scan writes `files/scans/scan_<yyyyMMdd_HHmmss>/` on the phone:

| File | Contents |
|---|---|
| `meta.json` | Schema `x3dled-take-v1`: `ColorScanSettings`, camera characteristics (stream size, sensor orientation, intrinsics, distortion, active array), WLED info/state/cfg, IMU sensors, blob field names, and a summary written at stop. |
| `blobs.bin` | Every processed frame's blobs (13 floats each), little-endian (`TakeIo`). |
| `wled.bin` | Send times and RGB bytes of every LED code step. |
| `capture.csv` | Per frame: sensor timestamp, exposure, ISO, rolling-shutter skew, focus, AE/AF/AWB state, white-balance gains, intrinsics, crop. |
| `imu.csv` | Gyroscope, accelerometer and game rotation vector. |
| `events.csv` | Scan start and stop. |
| `colorscan.json`, `colorscan_cloud.json` | Written after the solve: decode stats, SfM points and tree-frame alignment; the tree-frame `LedCloud`. |

Pull a take with `adb exec-out run-as com.x3dled.app tar cf - -C files/scans <name> | tar xf -` and replay it with `./gradlew :core:runColorScan --args="<take> --tree-out cloud.json"` or `python -m sim.colorscan <take>`. Takes recorded by the earlier capture lab (`files/lab/lab_*`) use the same files and replay the same way.
