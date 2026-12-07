# Design Decisions Log — `x-3d-led`

This document records architectural and minor design decisions made during implementation, including options considered, the option selected, and the rationale.

---

## 1. Confirmed Major User Decisions

### 1.1 Background Animation Playback
- **Question**: How should 3D animation streaming behave when the phone screen locks or the user switches apps?
- **Options Considered**:
  1. **Foreground Service (`AnimationPlaybackService`) with persistent notification** (Play/Pause/Stop controls) — keeps streaming continuously at 30–60 FPS even when backgrounded or screen locked.
  2. **Stop streaming on background** — releases WLED override (`lor=0`) when the app leaves foreground.
- **Decision**: Option 1 (Foreground Service).
- **Android 14/15 Implementation Detail**: Use `foregroundServiceType="specialUse"` with `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, and `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" .../>` (plus `POST_NOTIFICATIONS` on API 33+), avoiding Bluetooth/USB runtime permission requirements of `connectedDevice` while streaming over local Wi-Fi UDP.

### 1.2 Saved Tree Profiles & Built-in Demo Mode
- **Question**: How should scanned tree maps be stored and managed in the app?
- **Options Considered**:
  1. **Multiple saved tree profiles + built-in Demo Mode** (JSON files in app storage, switchable active tree, rename/delete/export, plus virtual 500-LED demo tree and replayable synthetic scan).
  2. **Single active tree map only** (overwritten on each scan).
- **Decision**: Option 1 (Multiple saved tree profiles + Demo Mode). Allows seasonal/multi-tree profiles and instant offline exploration without physical WLED hardware.

---

## 2. Architecture & Protocol Decisions (Minor Decisions)

### 2.1 Dependency Injection
- **Options Considered**: Hilt/Dagger, Koin, or lightweight manual `AppContainer`.
- **Decision**: Manual `AppContainer` (`android/app/.../di/AppContainer.kt`).
- **Rationale**: Avoids KSP/annotation-processing build overhead, keeps Robolectric test substitution trivial (inject `FakeWledTransport` / `ReplayFramePoseSource` directly), and fits a 4-screen app cleanly.

### 2.2 Coordinate Frame & `CameraPose` Convention
- **Options Considered**: Y-up world vs Z-up world; world-to-camera vs camera-to-world pose storage.
- **Decision**: Right-handed **Z-up** world frame (`+Z` gravity up) and OpenCV optical camera frame (`+X` right, `+Y` down, `+Z` forward), storing **camera-to-world** `(tx, ty, tz, qx, qy, qz, qw)` in `CameraPose`.
- **Rationale**: Matches tree cylindrical coordinates `(r, theta, z)` directly without axis swapping and makes back-projected ray origin `o = t_c2w` immediate. Explicit conversion from ARCore (`Y`-up world, `-Z` forward) happens at the `ArCoreFramePoseSource` boundary.

### 2.3 `SPARSE_ECC_V1` Temporal Codebook Design
- **Options Considered**: Raw 10-bit binary, `(12, 8)` Hamming (`d_min = 3`), or extended `(13, 8)` Hamming coset code (`d_min = 4`) with `BLANK` + `ANCHOR_START` + `ANCHOR_END` slots.
- **Decision**: 4 interleaved spatial groups (`ledIndex % 4`, max 1024 LEDs), 16 slots per group cycle:
  - Slot `0`: `BLANK` (all OFF)
  - Slot `1`: `ANCHOR_START` (group ON)
  - Slots `2..14`: 13-bit `(13, 8, 4)` extended Hamming codeword XORed with `0x1555`
  - Slot `15`: `ANCHOR_END` (group ON)
- **Rationale**: `d_min = 4` guarantees 1-bit error correction AND 2-bit error detection without false ID aliasing; XOR with odd-weight `0x1555` eliminates all-zero (always dark) codewords; `BLANK` provides fresh pose-aligned local ambient background; start+end anchors bracket the window to stabilize short-window blob tracking during walking.

### 2.4 Pure-JVM `:core` Image Abstraction
- **Options Considered**: Passing `java.awt.image.BufferedImage` vs pure Kotlin `GrayscaleFrame(width, height, luma: ByteArray)`.
- **Decision**: `GrayscaleFrame` in `:core`; `javax.imageio.ImageIO` stays confined to the `:core` JVM CLI/test helpers (`ReconstructMain`), while `:app` converts ARCore Y-plane or Android `Bitmap` into `GrayscaleFrame`.
- **Rationale**: Android runtime lacks `java.awt.image.BufferedImage`, so keeping `:core` free of `java.awt` ensures identical execution on Android devices, Robolectric, and JVM CLI benchmarks.

### 2.5 3D Tree Preview Renderer
- **Options Considered**: OpenGL ES `GLSurfaceView` / Filament vs Jetpack Compose `Canvas` depth-sorted 3D point cloud.
- **Decision**: Jetpack Compose `Canvas` with perspective projection, touch-drag yaw/pitch orbit, zoom, and depth-sorted glowing LED dots.
- **Rationale**: For ~500 points, Compose `Canvas` renders at 60 FPS with zero native EGL context setup, works identically in Robolectric UI tests without GPU drivers, and integrates naturally with Material 3 theming.

### 2.6 ARCore Manifest Configuration
- **Options Considered**: `com.google.ar.core = "required"` vs `"optional"`.
- **Decision**: `"optional"` (`android:required="false"` on camera hardware feature as well).
- **Rationale**: Allows the app (WLED Control, Demo Scan, Replay, Saved Trees, 3D Animations) to install and run on devices or test environments without ARCore Services, while using ARCore when present and supported.
