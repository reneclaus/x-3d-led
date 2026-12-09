# System Architecture — `x-3d-led`

## High-Level System Overview

`x-3d-led` is structured around a strict separation between **platform-independent core logic** (`android/core`), the **Android UI & sensor host** (`android/app`), and the **local simulation & evaluation toolkit** (`sim/`).

```mermaid
flowchart LR
    subgraph Phone["Android App (:app)"]
        UI["Jetpack Compose UI<br/>(Connect, Scan HUD, 3D Preview, Animations)"]
        AR["ARCore / Camera2<br/>(6-DoF Pose + Frames)"]
        NSD["Android NSD<br/>(mDNS Discovery)"]
        Store["Local Profile Store<br/>(Saved LedCloud JSON)"]
    end

    subgraph Core["Shared Kotlin Core (:core, Pure JVM)"]
        WledClient["WLED Client<br/>(HTTP JSON + UDP DDP)"]
        Codec["LED Temporal Codec<br/>& Sync Calibrator"]
        Recon["3D Reconstruction<br/>(Detect -> Track -> Triangulate -> BA -> Strand Prior)"]
        Anim["3D Animation Engine<br/>(30-60 FPS RGB Generator)"]
    end

    subgraph External["Hardware OR Local Simulator"]
        WLED["Physical WLED Controller<br/>(~500 LEDs on LAN)"]
        Sim["Python Simulator & Mock WLED<br/>(sim/)"]
    end

    UI --> WledClient
    UI --> Anim
    AR --> Recon
    NSD --> UI
    UI --> Store
    Codec --> WledClient
    Codec --> Recon
    Recon --> Store
    Anim --> WledClient

    WledClient <-->|"HTTP :80 + UDP DDP :4048"| WLED
    WledClient <-->|"HTTP + UDP DDP (Local Testing)"| Sim
    Sim -.->|"ScanSession JSON + Frames"| Recon
```

---

## Module Structure

### 1. `android/core` (Pure Kotlin / JVM Module)
Zero Android framework dependencies (`android.*`). Compiles and runs directly on JDK 17 in seconds.

| Package | Responsibility |
|---|---|
| `com.x3dled.core.model` | Immutable data structures (`LedCloud`, `LedPoint`, `CameraPose`, `CameraIntrinsics`, `ScanSession`, `RgbBuffer`, `WledDevice`). |
| `com.x3dled.core.wled` | `WledHttpClient` (JSON info/state), `DdpClient` (UDP DDP packetizer/sender), `WledTransport` interface for mocking. |
| `com.x3dled.core.scan` | Sync latency calibrator, LED temporal codebook encoder/decoder, 2D blob detector, short-window tracker. |
| `com.x3dled.core.recon` | Multi-view ray triangulation, RANSAC + Huber IRLS, bundle adjustment refinement, strand-continuity outlier filter & interpolation, tree-frame normalization. |
| `com.x3dled.core.anim` | `LedAnimation` interface, animation registry, 3D noise/color helpers, and built-in 3D animations. |

### 2. `android/app` (Android Application Module)
- **Target / Compile SDK**: API 35 (`Android 15`), **Min SDK**: API 26 (`Android 8.0`, broad ARCore compatibility).
- **UI**: Jetpack Compose + Material 3 + Navigation Compose + StateFlow ViewModels.
- **Camera & Pose**:
  - `FramePoseSource` interface abstracts camera frames + 6-DoF poses + timestamps.
  - `ArCoreFramePoseSource` (production): runs ARCore in shared-camera mode (the app opens the Camera2 device and capture session; ARCore owns the repeating request and auto-exposure) and pulls grayscale frames, `CameraIntrinsics`, world `Pose` and per-frame exposure/ISO. See DECISIONS.md 6.19.
  - `ReplayFramePoseSource` (testing & debugging): replays a recorded or simulated `ScanSession` through the exact same ViewModel and UI pipeline!
- **3D Viewer**: Lightweight interactive 3D point-cloud renderer in Compose `Canvas` (orthographic/perspective projection, touch-drag yaw/pitch rotation, depth-sorted glowing LED dots) — zero native OpenGL setup overhead and fully testable under Robolectric.

### 3. `sim/` (Python Simulator, Mock WLED & Evaluation Suite)
- **Synthetic Tree & Recording Simulator**: Models 3D trees, branch occlusion, handheld shake, ARCore drift, sync delays, rolling shutter, bloom, and reflections; outputs `ScanSession` bundles.
- **Evaluation CLI**: Compares Kotlin `:core` reconstructed `LedCloud` against ground truth and produces error metrics and diagnostic 3D plots.
- **Mock WLED Server**: Emulates a real WLED device over localhost HTTP + UDP DDP, with an optional live 3D visualizer.

---

## WLED Network Protocol Architecture

### Discovery
1. **Primary**: Android `NsdManager` browsing `_wled._tcp.` (and optionally `_http._tcp.` filtered by WLED signatures).
2. **Fallback**: Manual IP address / hostname entry (essential for VLANs, guest Wi-Fi with mDNS isolation, and connecting to a local mock WLED server during development).

### Control & Capabilities (HTTP JSON API)
- `GET http://<host>/json/info`
  - Reads `leds.count` (e.g., `500`), `name`, `ver`, `mac`, `udpport`.
  - Validates LED count before starting scan or animation playback.
- `POST http://<host>/json/state`
  - Powers on strip (`{"on": true, "bri": 255}`), configures scan brightness (e.g., moderate brightness during scan to avoid camera bloom), and disables/restores live override (`{"lor": 0}`) cleanly when done.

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
- **Scan-Mode Frame Updates**: Using DDP during scanning as well ensures uniform low-latency (<15 ms LAN) pattern updates for all 500 LEDs simultaneously.

---

## Core Data Models & Interchange Format

To enable seamless offline replay and cross-language testing between `sim/` (Python) and `android/core` (Kotlin), both share a versioned JSON schema:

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

### `ScanSession` (Simulator Output & On-Device Debug Recording)
```json
{
  "schemaVersion": 1,
  "ledCount": 500,
  "intrinsics": {
    "width": 640,
    "height": 480,
    "fx": 520.0,
    "fy": 520.0,
    "cx": 320.0,
    "cy": 240.0
  },
  "codec": {
    "type": "SPARSE_ECC_V1",
    "slotDurationMs": 120,
    "codeLength": 16,
    "groupCount": 4
  },
  "wledEvents": [
    { "sentTimestampMs": 1000.0, "slotIndex": 0, "phase": "CALIBRATION" }
  ],
  "frames": [
    {
      "frameIndex": 0,
      "timestampMs": 1016.7,
      "pose": {
        "tx": 0.0, "ty": -2.1, "tz": 1.1,
        "qx": 0.707, "qy": 0.0, "qz": 0.0, "qw": 0.707
      },
      "imagePath": "frames/00000.png",
      "meanLuma": 18.4
    }
  ]
}
```

Having a single `ScanSession` format means:
1. `sim/` can generate synthetic sessions with full ground truth for automated benchmarking.
2. The Kotlin `:core` pipeline ingests `ScanSession` directly in JVM unit tests and CLI benchmarks.
3. Real scans recorded on an Android phone can be pulled via `adb pull` and replayed locally to debug tricky living-room captures.
