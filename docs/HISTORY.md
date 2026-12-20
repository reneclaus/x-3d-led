# Project History — `x-3d-led`

The chronological record of the project: what was tried, what was measured on the real tree and
in simulation, and what changed as a result, in the order it happened. Entries are not edited
after the fact, so they describe the code as it was then; names, parameters and whole subsystems
in older entries may no longer exist.

- The decisions that apply now are in [DECISIONS.md](DECISIONS.md), which links back here for the
  measurements behind them.
- How the current algorithms work: [ALGORITHM_SCAN.md](ALGORITHM_SCAN.md) and
  [ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md).
- `<captures>/` is the maintainer's folder of recordings of their tree. It is not part of the
  repository.

This file was `DECISIONS.md` until 2026-12-14. Entry numbers are unchanged, so "DECISIONS 6.xx" in
older commit messages and comments means entry 6.xx here. New entries go at the end with the next
number (6.46, 6.47, ...) and a date; commit messages cite them as "HISTORY 6.xx".

**Timeline**

| Entries | Period | What |
|---|---|---|
| 1–6.20 | until 2026-12-09 | The ARCore scan (binary codes, ARCore poses, bundle adjustment, `CloudMerger`), the first animations, playback service and WLED fixes. The ARCore scan was removed in 6.26; of these entries only 1.1, 1.2, 2.1, 2.5, 4.3 (profile storage), 5.1, 5.2, 6.1, 6.5, 6.6 and 6.18 (item 4) still describe current code, in part. |
| 6.21–6.32 | 2026-12-09 – 12-10 | The color scan: capture lab, Phase 0 measurements, reference pipeline and Kotlin port, live scans, rescans, live map, LEDs going dark, Golay code, geometry-gated decoding. |
| 6.33–6.42 | 2026-12-11 – 12-12 | Finding the phone: projected GIF and lock sweep, then passive localization for the Flashlight, tuned on phone takes. Play page changes (6.37, 6.39). |
| 6.43–6.45 | 2026-12-14 | Flashlight 2 per-frame tracking, the shared phone tracker, Depth Slice, beam games. |
| 6.46–6.49 | 2026-12-15 | The Trees page map and stage; Play as the home page with a top bar, Connect as a panel, no bottom tabs; one device list; the tree locator badge. |

Two entries were numbered 6.38; they are 6.38a (walking around the tree) and 6.38b (beam drift)
below. Both were committed as "DECISIONS 6.38".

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

---

## 3. Reconstruction & Tracking Decisions (Phase 4 Minor Decisions)

### 3.1 Short-Window Epipolar/Depth-Parameterized Tracking
- **Options Considered**: 2D image-space nearest-neighbor linking between `ANCHOR_START`/`ANCHOR_END` slots vs 1D epipolar/depth-parameterized hypothesis search using calibrated camera poses.
- **Decision**: 1D ray-parameterized tracking (`ShortWindowTracker`): each anchor observation back-projects a 3D ray across depth hypotheses `[0.6 m .. 5.0 m]` (guided by estimated orbit radius), reprojected into all 16 slots of the cycle using exact calibrated poses.
- **Rationale**: During handheld walking with rolling shake, 2D nearest-neighbor tracking breaks when inter-frame motion exceeds LED spacing; projecting 1D depth candidates along camera rays follows camera rotation/translation naturally and suppresses unrelated adjacent LEDs and bloom glints.

### 3.2 Schur-Complement Levenberg-Marquardt Keyframe-Spline Bundle Adjustment
- **Options Considered**: Alternating coordinate descent / Gauss-Seidel (optimize landmarks then poses separately) vs exact Schur-Complement Levenberg-Marquardt over 6-DoF keyframe-spline pose knots (`stride = 20` frames).
- **Decision**: Exact Schur-Complement LM Bundle Adjustment (`BundleAdjuster`, 6 outer iterations).
- **Rationale**: 1D strand trees exhibit strong pose-landmark gauge coupling over ~800 frames; alternating optimization stalled at >3.5 cm median error under ARCore drift, whereas exact Schur elimination of landmark blocks achieves quadratic loop-closure convergence down to ~1.35 cm median error.

### 3.3 Two-Pass Reconstruction & Adaptive Local Strand Prior
- **Options Considered**: Single-pass bottom-up decode + global strand-spacing outlier filter (`sMax`) vs two-pass recovery (`GuidedLedMatcher`) with post-BA re-triangulation and adaptive local spacing (`localSMax`).
- **Decision**: Pass 1 strict bottom-up decode + Schur BA + `localSMax` strand clean -> post-BA re-triangulation + 2-pass inward-closing top-down `GuidedLedMatcher` -> final `StrandPriorProcessor`.
- **Rationale**: Post-BA refined poses allow recovering occluded/narrow-parallax LEDs inside a tight 30 px / `<= 0.11 m` spatial prior without false aliasing, while `localSMax` accounts for conical tree tapering (~12.5 cm base spacing vs ~3.9 cm tip spacing) so upper-tree ornament glints are cleanly rejected without dropping valid base LEDs.

---

## 4. Scanning & Multi-Tree Profile Decisions (Phase 5 Minor Decisions)

### 4.1 ARCore to Z-Up OpenCV Pose Boundary Conversion
- **Options Considered**: Adapting ARCore Y-up coordinates throughout the reconstruction pipeline vs converting poses once at `ArCoreFramePoseSource`.
- **Decision**: `ArCorePoseConverter` converts ARCore `camera.pose` (`Y`-up world, `-Z` camera forward) into `x-3d-led`'s Z-up world / OpenCV optical frame via `q_arWorld_to_zUp = Rx(+90°)` and `q_cvCam_to_arCam = Rx(180°)` (`t_zUp = (tx, -tz, ty)`).
- **Rationale**: Keeps `:core` geometry identical between Python simulator inputs and live ARCore captures, verified by `ArCorePoseConversionTest`.

### 4.2 Procedural In-Memory Demo Scan Generator
- **Options Considered**: Shipping large pre-rendered PNG asset zips inside the APK vs generating the synthetic `SPARSE_ECC_V1` scan procedurally at runtime (`DemoScanSessionGenerator`).
- **Decision**: Procedural in-memory generation (`64` LEDs on a mini conical tree, `152` `160x120` grayscale frames across 2 orbits with 60 ms simulated WLED latency).
- **Rationale**: Adds zero APK binary bloat while exercising the exact calibration, blob detection, short-window decoding, Schur BA, and strand prior pipeline on-device and in Robolectric tests.

### 4.3 Multi-Tree Profile Storage & 24-Bin Angular Coverage HUD
- **Options Considered**: Room SQLite database vs per-profile JSON files in `filesDir/trees/` (`TreeProfileStore`), and fixed compass UI vs centroid-relative 24-bin azimuth ring.
- **Decision**: Per-profile JSON persistence in `filesDir/trees/` (plus immutable built-in 500-LED Demo Tree) and centroid-relative 24-bin 360° coverage ring in `ScanOrchestrator` / `ScanPreviewCard`.
- **Rationale**: Human-readable JSON aligns directly with export/debugging workflows, and running centroid azimuth bins work from any starting walking angle around the tree.

---

## 5. 3D Animation Engine & Foreground Playback Decisions (Phase 6 Minor Decisions)

### 5.1 Deterministic Spatial Animation Interface & Preallocated `RgbBuffer`
- **Options Considered**: Stateful particle arrays mutated per delta-time vs pure functional `render(cloud, timeSec, params, outBuffer)` evaluation + preallocated `RgbBuffer` (`sim/fps` agnostic).
- **Decision**: Stateless deterministic `render(cloud, timeSec, params, outBuffer)` across all 8 spatial effects (`RainbowPlane`, `HelixSpiral`, `ExpandingSpheres`, `VolumetricPlasma`, `SnowfallTwinkle`, `VolumetricFire`, `RadarSweep`, `Fireworks3D`) with allocation-free 3D Perlin/simplex noise (`SimplexNoise3D`) and 7 curated palettes (`ColorPalette`).
- **Rationale**: Scrubbing or pausing/resuming at any `timeSec` produces identical bit-for-bit output across `:core` JVM tests and Android playback, while avoiding heap allocations keeps 500-LED frame evaluation well under 2 ms.

### 5.2 Shared `PlaybackController` + API 35 `specialUse` Foreground Service
- **Options Considered**: Putting the render loop exclusively inside `AnimationPlaybackService` (requiring service binding even for disconnected Demo Tree previews) vs owning the render loop in a shared `PlaybackController` bridged to `AnimationPlaybackService` when WLED streaming is active.
- **Decision**: `PlaybackController` owns `StateFlow<PlaybackState>` and the 60 FPS render loop; `AnimationPlaybackService` (`foregroundServiceType="specialUse"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`) keeps the process alive with a persistent Play/Pause/Stop notification while streaming to WLED and releases WLED live override (`lor=0`) on Stop/Destroy.
- **Rationale**: Disconnected preview works instantaneously without foreground notification clutter, while real WLED Wi-Fi streaming survives screen lock cleanly on Android 14/15.

---

## 6. Physical Hardware Field Fixes (Phase 7)

### 6.1 WLED `lor` ("Live Data Override") Semantics (`lor = 0` vs `lor = 1`)
- **Finding on Real WLED Controller**: In WLED's JSON API, `lor = 1` means *override (ignore) incoming realtime UDP/DDP packets*, whereas `lor = 0` permits incoming realtime DDP packets and `live = false` exits active realtime mode cleanly.
- **Decision**: Added `WledClient.enableLiveStream()` (`{"on":true,"lor":0}`) and updated `releaseLiveOverride()` to send `{"live":false,"lor":0}`, fixing both **Test Flash** and **Play** streaming on physical WLED controllers.

### 6.2 Disk-Backed Live Scan Frame Cache & Single-Cycle Streaming Decoding
- **Finding on Pixel 8a**: Holding all captured `640x480` frames in Java heap + retaining every cycle's images inside `CycleData` exhausted the Android heap (`OutOfMemoryError` at ~240 MB) during multi-minute tree scans.
- **Decision**: Stream live frames to raw binary files under `cacheDir/scan_cache/` during capture (`android:largeHeap="true"` enabled) and decode/recover one cycle at a time with cycle-by-cycle UI progress and `view.keepScreenOn` enabled while scanning or reconstructing.

### 6.3 Real-Tree Strand Spacing, Deferred PNG Recording & Sparse Snow/Fire
- **Finding on Real 600-LED Tree (`scan_1796625908536`)**: The user's real tree had `10.7 cm` median / `17.9 cm` P90 spacing between consecutive measured LEDs (so `StrandPriorProcessor`'s `0.145 m` clamp rejected ~200 valid LEDs), and inline PNG compression during capture slowed ARCore frame rate to ~15 FPS and mismatched recorded `session.json` paths.
- **Decisions**:
  1. Scaled `StrandPriorProcessor`'s upper spacing clamp dynamically with `globalP50` (`maxScaleCap = (0.145 + (globalP50 - 0.090).coerceAtLeast(0.0) * 4.0).coerceIn(0.145, 0.26)`) using clean neighbor pairs (`< 0.30 m`) so compact simulated trees keep `0.145 m` while sparser real trees (`p50 ~ 10.7 cm`) scale up smoothly, and capped `BundleAdjuster` spline knots at `<= 50`.
  2. Deferred `SessionRecorder` PNG compression to `stopAndReconstruct()` so live capture runs unblocked at full speed and `session.json` references valid `frames/frame_XXXX.png` files.
  3. Added a `Density` control (`5%..100%`, default `35%`) to `AnimationParams`/`PlayScreen`, removed the constant floor from `SnowfallTwinkleAnimation` via deterministic hash gating, and gave `VolumetricFireAnimation` a height-tapered black cutoff + ember sparks.

### 6.4 ARCore Room Framing, Tail Extrapolation Cap, Tree Verification & Rescan Merge
- **Options Considered**: Keeping pure black void around 3D previews vs capturing ARCore detected `FLOOR`/`WALL` polygons (`RoomPlane`); extrapolating all trailing unmeasured indices indefinitely vs capping endpoint extrapolation (`MAX_ENDPOINT_EXTRAP_GAP = 16 -> UNSEEN`); always rescanning from scratch vs rigid similarity alignment + merge (`CloudMerger`).
- **Decisions**:
  1. Added `RoomPlane(SurfaceKind.FLOOR/WALL, polygon)` captured from ARCore `HORIZONTAL_AND_VERTICAL` plane tracking, shifted cleanly alongside LEDs in `TreeNormalizer`, and rendered behind LEDs in `Tree3DPreviewCanvas` (with a toggleable default reference floor grid for legacy/demo trees).
  2. Changed `INTERPOLATED` status color from amber to high-contrast **Magenta** (`#E879F9`), added the 1D `LedStripStatusBar` visualizer, and added **"Show Status on Tree"** in `TreesScreen` to push Green/Magenta/Red status frames directly to WLED.
  3. Capped `StrandPriorProcessor` head/tail extrapolation at `16` indices (`> 16 -> UNSEEN`) so configured excess WLED channels past the end of a strand aren't extrapolated into space.
  4. Added `CloudMerger` (Horn's 4x4 quaternion eigensolver + robust inlier refit) and **"Rescan Missing"** workflow to merge new scan angles into an existing saved tree profile.

### 6.5 Decoupled 3D Fireworks Size, Frequency & Size-Fade Controls
- **Decision**: Added `fireworkMaxSize` (`0.15f..1.20f`, default `0.55f`), `fireworkFrequency` (`0.3f..5.0f` bursts/s, default `1.5f`), and `fireworkFadeWithSize` (default `true`) to `AnimationParams`, backing up to 12 concurrent overlapping deterministic burst slots with per-burst launch jitter in `Fireworks3DAnimation` and conditionally shown inside `PlayScreen`'s Parameters card when 3D Fireworks is selected.
- **Rationale**: Decoupling expansion duration (`speed`) from launch frequency (`fireworkFrequency`) with jittered slots lets multiple fireworks ignite simultaneously, while `fireworkMaxSize` caps burst radius and `fireworkFadeWithSize` toggles between a high-intensity initial pop `(1 - age)^2.4` and steady plateau brightness as shells expand.

### 6.6 `AnimationPlaybackService` / `PlaybackController` Re-entrancy Guard (`notifyService = false`)
- **Finding on Pixel 8a**: While connected to WLED, `PlaybackController.pause()` sent `ACTION_PAUSE` to `AnimationPlaybackService.onStartCommand()`, which called `controller.pause()` back, re-sending `ACTION_PAUSE` in an infinite loop (~160 starts/sec) and immediately canceling any subsequent `play()`.
- **Decision**: Added `notifyService: Boolean = true` to `PlaybackController.play/pause/stop`, set `isPlaying` synchronously before launching the render loop, and passed `notifyService = false` when `AnimationPlaybackService.onStartCommand` delegates back to `PlaybackController`. Also switched the notification Play/Pause action to `PendingIntent.getForegroundService` on Android O+.

### 6.7 Rescan Missing-LED Emphasis, Dynamic Feedback & Branch-Shift-Tolerant Merge
- **Decision**:
  1. Added `RescanGuidance` / `LiveScanProgressTracker` (`:core`), `ShortWindowTracker.fastLiveMode`, and multi-tier RGB emission in `SparseEccCodec`: during rescanning, non-anchor already-measured LEDs stay OFF while up to `48` farthest-point-sampled anchors flash soft white and missing LEDs transition cleanly (`Red` unseen -> `Purple` partial -> `Green` localizable via live `Triangulator` parallax check -> solid steady green once saturated with `>= 6` inliers across `2+` cycles). Inactive-group targets emit a constant dim glow across slots `0..15` so `slot 0` background subtraction cancels it out while keeping status continuously visible.
  2. Upgraded `CloudMerger` from plain OLS + single trim to deterministic 3-point RANSAC rigid consensus followed by Huber IRLS weighted Horn alignment (`scale` clamped `0.94..1.06`) so localized branch shifts (e.g., from hanging ornaments) don't skew global registration.

### 6.8 Adaptive Dynamic Cycle Packing & Pure-Kotlin GLES 3.1 Compute Blob Extraction
- **Decision**:
  1. Added `ScanSession.cycleLedMap`, `SparseEccCodec.renderDynamicEncodingPattern`, and `LiveScanProgressTracker.buildNextRotationCycles(..., maxPerCycle = 180)`: rotations drop already-saturated LEDs (`4 -> 2 -> 1` groups automatically), reshuffle order every rotation, and greedily assign nearby missing LEDs to separate groups when 3D priors exist, alongside `95 ms` live slots (`ScanOrchestrator.LIVE_SLOT_DURATION_MS`).
  2. Added pure-Kotlin OpenGL ES 3.1 compute-shader `GlBlobExtractor` (`FrameBlobExtractor`, zero C++/NDK, immutable `glTexStorage2D` storage, mandatory startup synthetic self-test auto-falling back to optimized dark-skipping/buffer-reusing CPU `BlobDetector`) plus a 48-frame in-RAM ring cache (`liveFrameRing`) and off-main-thread (`Dispatchers.IO`) PNG export (`SAVING_RECORDING` progress stage) so recording never causes UI ANRs.

### 6.9 Monotonic `CloudMerger` & Sparse Rescan `StrandPriorProcessor`
- **Finding on Pixel 8a (`tree-a6157c6a.json`)**: `CloudMerger` re-ran `StrandPriorProcessor` across all combined points without protecting `base` `MEASURED` indices, causing tight/folded branches (`> 30 cm` steps) to be re-classified as `INTERPOLATED` on rescan, while sparse rescan supplements with `< 10` consecutive pairs were over-pruned by `StrandPriorProcessor`'s `sMax = 0.12 m` fallback.
- **Decision**: Added `protectedIndices` + `sparseMode` to `StrandPriorProcessor.process(...)`, protected all `base` `MEASURED` indices during `CloudMerger.merge`, filtered only wild supplement outliers relative to existing interpolated priors / nearest base anchors, computed `newlyMeasuredCount` post-prior, and forwarded `sparseRescanMode = isRescanSession` from `ScanOrchestrator` to `ReconstructionPipeline.run(...)`.

### 6.10 Testing Strategy: Live-Mode Robolectric Coverage & Isolated Emulator GPU Tests
- **Findings**:
  1. Robolectric unit tests previously exercised only `startDemoScan()` (`isDemoSession = true`), skipping live `SessionRecorder` PNG export paths and allowing main-thread I/O to go untested.
  2. Robolectric stubs `EGL14`/`GLES31`, so OpenGL ES 3.1 compute shaders (`glTexStorage2D` requirements, barrier visibility, SSBO readback) cannot be validated without a real GLES 3.1 driver.
- **Decisions**:
  1. Added `ScanOrchestratorLiveTest` (`:app:testDebugUnitTest`) driving `startLiveScan(..., recordRawSession = true)` with a synthetic `FramePoseSource` and asserting `SAVING_RECORDING` runs strictly off the main thread while writing `session.json` + PNGs.
  2. Added `GlBlobExtractorInstrumentedTest` (`:app/src/androidTest`) asserting exact centroid (`< 0.15 px`) and peak parity against CPU `BlobDetector` on `640×480` frames. Instrumented GPU/service tests should run on an **isolated Android Emulator AVD** (not against a daily physical Pixel holding saved tree profiles; `/dev/kvm` is available once the `emulator` and an x86_64 API 35 system-image package are installed via `sdkmanager`, e.g., `emulator -avd x3dled_api35 -no-window -gpu swiftshader_indirect`).

### 6.11 Unified Live Color Guidance, Gamma-Tuned Dim Green & Zero-Allocation `ShortWindowTracker`
- **Decisions**:
  1. Enabled the `Red` (unseen) -> `Purple` (partial/move) -> `Green` (3D-locked) -> dim steady green (saturated) live palette on **all scans** (both fresh and rescan), with `ScanScreen` showing the legend and live progress bar across both modes.
  2. Lowered saturated green PWM from `110/255` (`0x006E00`) to `10/255` (`0x000A00`) and locked green to `128/255` flash / `14/255` idle (`255` red/purple active) to match perceptual WS2812 ~2.2 gamma so finished LEDs look genuinely dim next to active targets.
  3. Replaced per-hypothesis `Quaternion.toRotationMatrix()`, `Vec3`, `TrackSample`, `groupBy`, and `List.sorted()` allocations inside `ShortWindowTracker.evaluate3DHypothesis` with cycle-cached `CachedFrameProj` scalars and reusable `EvalScratch` primitive arrays + inline insertion sort, eliminating the multi-hundred-MB GC churn during `"Detecting & decoding LEDs"`.

### 6.12 Saturated LED Shutoff, Fresh-Scan Drift Anchors, High-Luma Flash & 240-LED Packing
- **Decisions**:
  1. Turned `TARGET_SATURATED` LEDs completely off (`0x000000`) once saturated and dropped them from `buildNextRotationCycles()`, while preserving up to 24 spatially spaced (>= 25 cm apart) fresh-scan saturated LEDs as dim green `DRIFT_ANCHOR` (`0x006000` active, `0x000000` idle) tie points so `BundleAdjuster` keeps long-range drift constraints without keeping branch tips lit.
  2. Relaxed saturation thresholds slightly (`>= 2` cycles, `>= 5` inliers, `>= 6.5°` parallax, or single-cycle `>= 8` inliers & `>= 9°` parallax) so well-covered exterior LEDs retire sooner and collapse remaining active groups faster.
  3. Kept saturated red (`0x280000`) / purple (`0x240030`) idle glows for human guidance while raising active-flash luminance (`TARGET_UNSEEN` -> `0xFF7018`, `Y ≈ 145`; `TARGET_PARTIAL` -> `0xFF55FF`, `Y ≈ 155`) for ~1.6x–1.9x stronger monochrome camera detection through foliage.
  4. Raised `buildNextRotationCycles` `maxPerCycle` from `180` to `240` (within `CODEBOOK_13_8` 256-codeword limit) so 600-LED fresh scans begin at 3 groups (`3/4` rotation period) and collapse to `1g` sooner even when trailing or wall-facing LEDs stay unseen.

### 6.13 Bright-Room OOB Background Suppression, GPU SSBO Capacity & Strict Multi-Cycle Live Saturation
- **Diagnosis (`Tree4` recording `scan_1796664761423`)**:
  - Out-of-bounds pixels when warping the slot-0 blank frame initialized to `0` (`FloatArray` / GLSL `bg = 0.0`), turning panning bright white walls/shelves into massive `fg ~ 200` borders that flooded all `280` `maxBlobs` slots per frame (and overflowed the GPU `MAX_GPU_BLOBS = 512` SSBO in top-to-bottom order before sorting). Those artifacts crowded out real LEDs while generating thousands of Hamming-1 false decodes that caused `LiveScanProgressTracker` to prematurely saturate/shut off `216` LEDs before valid 3D measurements existed.
- **Decisions**:
  1. Replaced out-of-bounds `0.0` (and blanking `255.0`, which erased border LEDs under heavy shake) in both CPU (`ShortWindowTracker.warpBackground`) and GPU (`GlBlobExtractor` `WARP_DIFF_SHADER`) with a fast local 8-point radius-4 ring 75th-percentile fallback (`oobRing75`) on the current frame, suppressing flat/step bright room edges while still detecting point LEDs near frame borders and keeping simulator benchmarks (`nominal_living_room` `98.6%`, `harsh_stress` `88.6%`) green.
  2. Increased `GlBlobExtractor` SSBO capacity (`512 -> 2048`) and always sorted GPU blobs by `peakIntensity` descending before truncation so bright lower-frame LEDs are never dropped in scan order.
  3. Restricted `fastLiveMode` Step 1 epipolar pairing in `ShortWindowTracker` to strict Hamming-0 / zero-erasure / zero-unexpected-off decodes (`obs.weight >= 0.85`).
  4. Tightened `LiveScanProgressTracker` triangulation (`ransacThreshPx = 4.0`, `maxReprojPx = 2.8`), dropped single-cycle saturation shortcuts, and required `>= 2` verified inlier cycles before transitioning an LED to `TARGET_SATURATED` or `DRIFT_ANCHOR`.

### 6.14 Bright-Room Simulator (`living_room_bright`), Coded Reflections & Point-Energy Sync Calibration
- **Decisions**:
  1. Extended `sim/camera_sim.py` & `sim/faults.py` (since removed) with ray-projected 3D lit walls and white bookshelf cubbies (`bright_room_walls`), 3D specular reflections coupled to the nearest LED's 16-slot codeword (`coded_reflections`), idle glow (`idle_glow_fraction`), and active-flash luma scaling (`active_luma_scale`), adding a new `living_room_bright` benchmark profile.
  2. Running `living_room_bright` exposed that bright ceiling/floor tilt and room illumination during the calibration preamble could overwhelm whole-frame `meanLuma` cross-correlation (`85 ms` / `61 ms` vs `25 ms` true). Added `SyncLatencyCalibrator.computePointEnergy` (localized `c - 4neighborAvg - 25` high-pass energy) used automatically when `frameLoader` is supplied in both `ReconstructionPipeline` and `ScanOrchestrator` live calibration.
  3. Added a closed-loop multi-rotation bright-wall + reflection live tracker test in `RescanGuidanceTest` and a `> 512`-blob + panning OOB border parity test in `GlBlobExtractorInstrumentedTest`.

### 6.15 Long-Recording & Rescan Drift Resilience (`BundleAdjuster`, `RescanGuidance`, `Triangulator`)
- **Diagnosis**: Long multi-minute scans and rescans that showed mostly green LEDs during live capture could collapse to `< 50%` measured (or `+8` LEDs on rescan) because:
  1. `LiveScanProgressTracker` dropped `ANCHOR_LOCKED` rescan anchors from `buildNextRotationCycles()` once 16 locked (~15–20 s), leaving zero anchors flashing for the rest of a long rescan, while fresh scans only kept `24` dim `0x006000` `DRIFT_ANCHOR`s.
  2. `BundleAdjuster` capped spline knots at 50 without scaling smoothness by knot stride/density, lacked time/tracking-gap knot breaks, used a fixed `22 -> 7.5 px` gate + `±0.30 m` clamp without LM cost verification, and didn't anchor rescans to `baseCloud` 3D geometry.
  3. `ScanFrameMeta` did not record ARCore `TrackingHealth`, `ScanOrchestrator` polled the live palette mid-cycle, `ShortWindowTracker` had no upper cap on `minDepth`, and `StrandPriorProcessor` disabled `sparseMode` whenever `>= 10` consecutive pairs existed.
- **Decisions**:
  1. Kept up to `32` farthest-point `persistentRescanAnchors` active for the entire rescan (`ANCHOR_NEEDED = 0x808080`, `ANCHOR_LOCKED = 0x686868`) and raised fresh-scan `DRIFT_ANCHOR`s to `48` (`0x20B820`, `20 cm` spacing).
  2. Upgraded `BundleAdjuster` to up to `96` spline knots + tracking-gap breaks (`0.02×` smoothness), stride/density-scaled smoothness, adaptive coarse-to-fine gating (`120 -> 55 -> 24 -> 7.5 px` when `p75InitErrPx > 15` / gaps / anchor priors), Cholesky SPD solver with truncated-Huber LM cost backtracking, `±1.50 m` / `±0.85 rad` drift bounds, and Huber 3D `anchorPriorPoints` registration for rescans.
  3. Added `ScanFrameMeta.trackingValid` filtering, cycle-atomic palette snapshots in `ScanOrchestrator`, `minDepth` capped at `1.35 m` in `ShortWindowTracker`, `>= 5 cm` baseline + local-window pair sampling for long multi-pass `Triangulator` lists (`> 40` obs), and unconditional `sparseMode` in `StrandPriorProcessor`.

### 6.16 Exact `ShortWindowTracker` Decode Optimization & Frozen-Reference Parity Test
- **Finding**: Profiling `ReconstructMain` on the simulator showed decode cost growing superlinearly with blobs per frame (`living_room_bright`: ~8 s of ~14.5 s on desktop JVM): every hypothesis evaluation scanned all blobs in every cycle frame, epipolar pairing allocated `Vec3`/`Pair` objects per partner blob, and `StrictMath.hypot` dominated radius checks.
- **Decisions** (all output-preserving):
  1. Per-frame uniform-grid (16 px, CSR) blob index with the original "highest index wins ties" rule; allocation-free scalar epipolar pairing with cached per-blob world rays; memoized `(peak, background)` samples at blob centroids; squared-radius tests that defer to `hypot` within a `1e-9` relative band of the boundary; a two-pass hypothesis evaluation that skips image sampling when fewer than 4 distinct non-blank slots have any nearby blob (a necessary condition for acceptance).
  2. Independent cycles decode concurrently (`parallelism`, default `min(4, cores - 1)` in `ReconstructionPipeline`) and are merged in sequential order.
  3. Decoder knobs moved to `DecoderTuning`; `DecoderTuning.LEGACY` is pinned by `ShortWindowTrackerParityTest` against a frozen copy (`ReferenceShortWindowTracker`, test sources) on synthetic scenes, and optionally on simulator sessions via `X3DLED_SIM_SESSIONS=<dir>`, asserting bit-identical observations.
- **Result**: Identical observations and byte-identical reconstructed clouds on all 8 simulator profiles; decode-only time 1.6–2.5× faster single-threaded and 5–8.5× with 4 threads (`living_room_bright` full decode: ~4.4 s -> ~0.56 s on desktop JVM).

### 6.17 Simulator Retune: Per-Cycle Claim Resolution in `ShortWindowTracker`
- **Finding**: Scoring decoded observations against simulator ground truth showed that observations on a blob also claimed by another LED in the same frame were wrong far more often than observations on an unshared blob (exact decodes: 37% vs 17% off by >30 px; Hamming-1 corrected decodes: 73% vs 56%). The legacy decoder merges claims first-come: every candidate track that decodes to an LED adds its frames, so a wrong early track can shadow or mix with the right one, and one blob can back several LEDs.
- **Decision**: `DecoderTuning.DEFAULT` turns on `bestTrackPerLed`, `exclusiveBlobs` and `exclusiveMinKeepRatio = 0.6` (full reconstruction only; live guidance decoding keeps first-come claiming because the sim retune does not cover it). After all seeds in a cycle are decoded, candidates are ranked by Hamming distance, erasures, distinct matched slots, unexpected-OFF slots, matched-slot ratio, then contrast. Only the best track per LED is kept. A blob backs only the highest-ranked LED in its frame, and a candidate that keeps fewer than 60% of its observations is dropped. Seed skipping is unchanged. `DecoderTuning.LEGACY` still reproduces the old decoder bit-for-bit (parity test).
- **Rejected knobs**: Denser fallback depth sweeps, more epipolar hypotheses, other match radii and stricter, down-weighted or disabled Hamming-1 decodes were swept on 39 training sessions (seeds 0–2 for all profiles plus seeds 5–7 for the five hardest). None gave a consistent per-session gain over claim resolution. Disabling Hamming-1 decodes helps `living_room_bright` but breaks `harsh_stress` and `heavy_shake_and_drift`.
- **Result** (26 holdout sessions not used for tuning, seeds 3–4 for all profiles plus 8–9 for the hardest; means): measured recovery 94.72% -> 95.13%, p95 error 3.68 -> 3.40 cm, outliers 1.45% -> 1.40%, interpolated-LED median error 13.0 -> 8.9 cm, median error unchanged (0.97 cm). The composite score (missing + outlier %) moved more than 0.3 pp in 14 sessions: 9 better, 5 worse. On training: 16 better, 7 worse. The decode is also slightly faster. Per-session results are noisy (±1–2 LEDs swing individual metrics), so judge future retunes with paired multi-seed comparisons, not single runs.

### 6.18 GPU Blob Overflow, Rescan Gap Brackets & Strand-Length Rescan Merge
- **Diagnosis (`Tree6` recordings `scan_1796705640407` fresh + `scan_1796706457092` rescan, Pixel 8a)**:
  1. The phone reconstructed 483 measured LEDs from the fresh scan, while the identical code (d6e6634, confirmed by per-class dex checksums) reconstructed 569 from the same frames on the desktop CPU path. `GlBlobExtractor` stored at most 2048 candidates per frame, but auto-exposed bright frames produce 2,000–8,000 local maxima (88% of frames overflowed). Workgroups append in roughly top-to-bottom order, so the lower image rows were dropped before the peak sort: only 79.5% of blobs matched the CPU detector on-device. A CPU emulation of the overflow reproduced the phone result (486).
  2. The rescan itself measured 146–163 of the 165 LEDs it flashed, but `CloudMerger` kept only 25–40. Rescan-only LEDs had to lie within 0.45 m of the base's interpolated position (a straight chord across the gap, while the real wire can loop far from it), and the merge's non-sparse strand prior then dropped more with its chord-midpoint rule. On the CPU path, 22 of 30 checkable rejected LEDs agreed with an independent reconstruction within 10 cm (median 1.3 cm).
  3. Where both scans measured an LED but disagreed by > 15 cm (32 of 85), the base was wrong in 26 of 27 checkable cases, clustered at gap edges: LEDs bordering a hard to see stretch are only borderline visible themselves.
- **Decisions**:
  1. `GlBlobExtractor` reads the shader's atomic counter (which keeps counting past capacity). If a frame overflowed, it grows the SSBO (power of two, 8,192 initial, 65,536 max) and re-runs only the NMS pass, so detection is complete and deterministic. Peak ties are ordered by `(v, u)` to mirror the CPU scan order. On-device check against the CPU detector: 99.98% of blobs identical (worst frame 99.3%, peak ties at the 280 cutoff).
  2. Rescans flash gap brackets (`RescanGuidance.selectGapBrackets`): the `MEASURED` LEDs just before and after every non-measured run. They use the anchor role but stay lit until individually saturated, not merely localizable. Farthest-point anchors become a top-up (`48 - brackets`, at least 24) to keep the first rotation near one group.
  3. `CloudMerger` drops the interpolated-position gate and the merge-time chord rule. Agreeing LEDs (<= 10 cm) are fused. Conflicts keep the position that better fits the strand-length bound (`|p_i - p_j| <= spacing * |i - j| + tolerance`, spacing = 1.15 x p90 of consecutive measured distances, tolerance = max(5 cm, 3 x alignment RMS)) against the nearest two rescanned neighbors per side; ties go to the rescan. Rescan-only LEDs are accepted unless they break that bound with their nearest neighbor on every side or with most checked neighbors (worst offender removed first, iteratively). `StrandPriorProcessor` then only interpolates. `MergeResult.correctedBaseCount` reports replaced base positions.
  4. `:core:test` now includes the JUnit vintage engine: `RescanGuidanceTest` and `AnimationEngineTest` use JUnit 4 annotations and had silently never run. One stale expectation in `freshScanDriftAnchorsAreSpatiallySpacedAndOtherSaturatedLedsTurnOff` was corrected (`totalLockedLeds` counts `TARGET_LOCKED`).
- **Result (Tree6 rescan merged onto the phone-like fresh cloud, scored against the independent desktop reconstruction)**: measured 524 -> 550, LEDs within 10 cm 433 -> 454, LEDs off by > 20 cm 44 -> 43, newly measured LEDs within 10 cm 32 -> 50 (3 new ones > 20 cm off). Onto the clean 567-LED fresh cloud: 582 -> 584. This recording predates brackets, so their effect is covered only by unit tests until the next real rescan.

### 6.19 Exposure Experiments: Shared Camera, LED Brightness Calibration & Short-Exposure Captures
- **Problem**: ARCore's auto-exposure produces bright frames (LED blobs saturate and bloom, room highlights survive background subtraction), and ARCore gives no exposure control. Replacing ARCore with IMU-only tracking is not viable: a single 1.9 s decode cycle needs ~6 px (≈1.8 cm at 1.5 m) relative accuracy, and accelerometer double integration drifts 5–10× more than that.
- **Decision (permanent)**: `ArCoreFramePoseSource` runs ARCore with `Session.Feature.SHARED_CAMERA`. The app opens the camera and capture session (following ARCore's shared-camera sample) and ARCore takes over the repeating request and auto-exposure once resumed. Every live frame records ARCore's `exposureTimeNs` / `sensitivityIso` in `ScanFrameMeta`, and `session.json` carries an `experiments` record.
- **Experiments (opt-in switches on the Scan screen, persisted in `ScanExperimentSettings`)**. Each is self-contained so it can be deleted or made permanent:
  1. **LED brightness calibration** (`LedBrightnessCalibration.kt`; `ScanOrchestrator.runBrightnessCalibration`). Runs after the sync preamble, before encoding (~10–20 s; the user holds still). It waits for the live sync estimate and keeps the LEDs off for at least 600 ms so the sync window only sees the preamble. Then, for each flash color class (`WHITE` for the gray anchors, `ORANGE`, `MAGENTA`, `GREEN`) and two lit-LED densities (`SPARSE` = N/16, `DENSE` = min(240, N/3)), it alternates 240 ms all-OFF / subset-ON holds. Each ON window is measured as LED blobs in ON minus dilated-max OFF, with raw peak luma taken as the median over the ON frames. A bisection over a ½-stop ladder (1.0 … 0.06) finds the brightest level with ≤ 5% of blobs at ≥ 250 and p90 ≤ 240, rejecting levels that lose more than half the full-brightness blobs. A class's cap is the lowest conclusive level over its two densities. `BrightnessCaps` then dims each active flash color to its class cap; idle glows are unchanged. Every step (frame indices, peaks, saturation, median exposure/ISO, outcome) is stored in `session.brightnessCalibration`. Removal: delete the file, the orchestrator function and its two call sites, and the record.
  2. **Short-exposure captures** (`ShortExposureCapturer.kt`, `ShortExposurePoses.kt`). Every 1 s, a `captureBurst()` of manual-exposure requests (−2 and −4 EV relative to ARCore's latest exposure × ISO product, ISO kept where possible) targets an app `ImageReader` only, never ARCore's surfaces. Crop region, focus distance, OIS and distortion-correction mode are copied from ARCore's latest result so ARCore's intrinsics still apply. Images are matched to requests by sensor timestamp. Frames are saved to `short_frames/` with their metadata in `session.shortExposureFrames`, and each gets a pose interpolated (slerp) between the neighboring tracked ARCore frames. They are not yet used by reconstruction; inspect recordings first (each burst steals ARCore frames, so check ARCore frame gaps and tracking state around `burstId`s). Removal: delete the two files, the collector in `ScanOrchestrator`, `shortExposureFrames` on `FramePoseSource`/`ScanSession`, and the `ImageReader` setup in `ArCoreFramePoseSource`.

### 6.20 False-ID Decodes: Track Self-Residual Gate, Two-Cycle Live Confirmation, No Idle Glow
- **Diagnosis (`Tree7` `scan_1796829395131` normal, `Tree8` `scan_1796829583037` with both 6.19 experiments; the tree is unchanged since `Tree6`, so Tree6's 567 measured LEDs, similarity-aligned, served as ground truth)**:
  1. Only 21% (Tree7), 28% (Tree8) and 34% (Tree6) of the tracks `ShortWindowTracker` keeps per cycle belong to the LED they are decoded as. Wrong tracks sit 80–1000 px from the true LED. Most do not follow any single LED: the 3D hypothesis lies in empty space, and as the camera moves its projection sweeps past several blobs that fall inside the 6 px match radius. Idle-glowing and other scheduled LEDs supply the rest. When the true LED is hidden in a cycle, some other blob still claims its ID about 90% of the time.
  2. Tree6 survived because 50 cycles scheduled each LED about 19 times (about 4 correct tracks per LED to agree on). Tree7/Tree8 ran 24/29 cycles (8–10 schedules, about 1.5 correct tracks per LED). That is too few to outvote the wrong tracks, so most LEDs failed the strand filter (Tree7: 374 measured, 87 of them wrong).
  3. The live `TARGET_LOCKED` (green) state needed only one successful triangulation, and a wrong track triangulates cleanly because it is another real LED. A replay of Tree7 through the live decoder locked 451 LEDs, and 196 of them were wrong. The user stopped scanning because the tree looked about 3/4 green.
  4. Idle status glows (`0x280000`, `0x240030`, `0x000E00`) read on camera at about half the signal of an active flash (median 45 vs 100 above local background, 68% above the blob threshold). With camera motion they survive blank-slot subtraction as clutter.
- **Decisions**:
  1. Each full-mode candidate track gets a self-residual: the RMS reprojection error of its observations against their least-squares ray intersection, using the unrefined poses the decoder projects with. Correct tracks fit tightly (Tree7 median 1.8 px). Tracks stitched from several blobs do not (3.3 px). A hypothesis whose track exceeds the limit is rejected inside the seed search, so the search can still find a better hypothesis for that seed. The limit is per session: a pilot decodes 4 evenly spaced cycles ungated, and the limit is `max(2.5 px, 1.5 × p10 of pilot candidate residuals)`, so it loosens under pose noise (`DecoderTuning.relativeSelfResidualGate`, `selfResidualPilotQuantile`, `selfResidualGateFloorPx`; a fixed `maxTrackSelfResidualPx` also exists). Live decoding is not gated: it sees one frame per slot, and gating there cost confirmed LEDs in a replay.
  2. `LiveScanProgressTracker` shows `TARGET_LOCKED` only once a triangulation has inliers from at least two cycles (`confirmedByTri`). A single cycle leaves an LED at `TARGET_PARTIAL`. Saturation is unchanged. Rescan anchors still lock from one triangulation.
  3. All `LiveLedState` idle colors are now `0x000000`. LEDs only light during their own cycles, and the flash color still shows their state.
  4. The fresh-scan hint now asks for a slow walk until most LEDs are locked or done (usually 60–90 s), replacing 15–30 s.
- **Rejected**: A fixed 2.5 px gate gave the best real-scan results, but on the simulator it cost +29 pp composite on `harsh_stress` and +58 pp on `heavy_shake_and_drift`: their white per-frame pose noise pushes correct tracks to ~3.3 px. Fixed 3.0 px and a post-hoc per-cycle `k × median` gate also regressed, because simulated candidates are mostly correct, unlike real ones.
- **Results**:
  - Real scans, offline CPU, judged against the Tree6 reference:
    - Tree7: measured 374 → 430, correct 276 → 348, wrong 87 → 70.
    - Tree8: 439 → 463, correct 364 → 391, wrong 59 → 53.
    - Tree6: 567 → 578. Where Tree7/Tree8 could arbitrate between the old and new Tree6 positions, they sided with the new one 15 times and the old one 4 times.
  - Simulator (all 65 bench sessions; mean composite −0.13 pp, 18 better / 13 worse): measured 95.06% → 95.24%, outliers 1.33% → 1.38%, p95 error 3.23 → 3.43 cm, interpolated median error 8.7 → 9.7 cm.
  - Live replay of Tree7 with two-cycle confirmation: 110 LEDs locked, 103 of them correct (5 wrong, 2 without reference).
  - The idle-glow change needs a new recording to measure, because existing recordings have the glow baked in.

### 6.21 Capture Lab (Phase 0 of an ARCore-free scan redesign)
- **Context**: Tree6–Tree8 showed that the 30 fps / 33 ms auto-exposure ARCore camera sets the slot length. Frames are unreliable for about 40 ms around every LED change, so slots need about 95 ms. The long exposure saturates LEDs, which rules out color coding, and blurs them in motion. The proposed redesign drops ARCore: high-fps Camera2 color capture, LEDs that stay lit in one of several colors while coding (so they can be tracked frame to frame without poses), our own SfM on identified LEDs, adaptive LED density and retirement, and a tree-map scan UI. Phase 0 collects real data to test its assumptions before any rewrite. The Pixel 8a rear camera offers 1080p at 120/240 fps only as a constrained high-speed session (AE compensation and lock, no guaranteed manual exposure), 1080p60 with full manual control in a normal session, and sensor timestamps on the same clock as the IMU.
- **Decision**: A separate **Lab** tab records takes without touching the existing scan:
  - Camera2 sends a preview output to a `SurfaceTexture` on a dedicated GL thread (`LabGlPipeline`). Each frame is copied to RGBA8 in sensor orientation (SurfaceTexture's transform also rotates to portrait, so only its crop is used). A 5x5 blurred `max(R,G,B)` image feeds 7x7 local-maximum detection gated on contrast over a radius-8 ring, then each blob gets its centroid, peak, background, mean color, area and saturated-pixel count in an SSBO. Readback uses fences, two frames late, so the GL thread never waits on the GPU. About 30 fps of frames are also drawn into the rotated portrait preview.
  - While recording, the H.264 encoder's input surface is a second, direct camera output (PTS = sensor timestamp, MP4 rotation hint = sensor orientation). Measured on the Pixel 8a: in a high-speed session a preview-type output (`SurfaceTexture`) receives only about 90 of 120 fps (about 97 at 240 fps; 60 with the sensor timestamp base), and only the first frame of each batch (30 fps) once a video output is present. Only the encoder output receives every frame: a 25 s take decoded to 3016 frames at 119.2 fps with two gaps. So video is full rate and `blobs.bin` holds the live-processed subset (30 fps in HS modes, all frames at 60 fps). Full-rate blob extraction runs offline on the video, with `blobs.bin` as the compression-artifact check. Full-rate GPU processing on the phone would need an `ImageReader` (PRIVATE, video-encode usage) output imported into GL through JNI (`AHardwareBuffer` → `EGLImage`), not a `SurfaceTexture`.
  - Files per take in `files/lab/<name>/`: `meta.json` (settings, camera characteristics with derived 1080p intrinsics, WLED `/json/info`, `state` and `cfg`), `blobs.bin` (every live-processed frame), `video.mp4`, `capture.csv` (per-frame exposure, ISO, frame duration, rolling-shutter skew, focus, OIS, AE/AF/AWB state, WB gains, intrinsics, crop), `imu.csv` (gyro, accel, game rotation vector at the fastest rate), `wled.bin` (exact RGB bytes and send times of every LED frame) and `events.csv` (AE lock, exposure steps, LED segments, Far/Mid/Close distance tags and marks). Formats are in `LabRecordIo` and are read by `sim/lab_read.py`.
  - `LabLedDriver` sends DDP from its own high-priority thread (sleep, then spin to each deadline) and plays `LabPatternGenerator` schedules: strip timing (whole strip off/R/off/G/off/B/off/W), color code RGB (always lit), RGB+off, binary white, and static colors. Each takes an active-LED fraction redrawn every 5 s. Presets cover strip timing at 15–60 Hz, a manual exposure sweep at 60 fps, color-code walks at 120 and 60 fps (far lap, then close lap), density steps, a binary comparison and a 240 fps check. Advanced settings expose every knob.
- **Status**: Verified on the phone 2026-12-09; eight takes recorded against the real tree (results in 6.22).

### 6.22 Phase 0 Results: 1080p60 Manual Exposure + Always-On RGB Color Code + Own SfM
- **Data**: eight Lab takes of the real tree (2026-12-09, unchanged since Tree6), pulled to `<captures>/lab-2026-12-09/` with the analysis scripts in `analysis/scripts`. Every video frame was re-detected offline with a NumPy copy of the GPU detector plus extra color features. On frames both saw, the offline blobs match the live `blobs.bin` blobs one for one (median 0.13 px), so H.264 compression does not disturb positions. Video timestamps align to sensor time within 0.1–0.6 ms. Correctness was judged three ways: whole-strip colors (strip-timing takes), self-consistency (short decode windows against the same track's long decode) and 3D (our reconstruction aligned to Tree6).
- **Camera**:
  - High-speed sessions (120/240 fps) ignore the exposure request: auto exposure with −2 EV locks at the full frame time (8.05 ms at 120 fps, 4.0 ms at 240) and only lowers ISO. LEDs saturate (35–65% of bright blobs), glow spreads onto the foliage, and a walk detects about 450 blobs per frame for about 300 lit LEDs.
  - A normal 1080p60 session honors manual exposure exactly (0.24–8 ms at ISO 400), and the live GPU pipeline processes every frame (59.97 fps).
  - Rolling-shutter readout is 7.6 ms (HS 120) and 18.1 ms as reported (60 fps). The best timing fit uses 0.6× the reported 60 fps value.
  - White balance stayed locked at the same gains in every take.
- **WLED timing**:
  - A DDP frame shows 26 ms after it is sent at HS and 23 ms in the 60 fps takes, on all LEDs at once (no LED-index skew), with ±4 ms jitter.
  - Steps from 15 to 50 Hz mostly arrive, but 3–4% of color steps and about 11% of off steps show late or not at all (UDP over Wi-Fi). At 60 Hz, 27% of steps are lost: the controller is capped at 42 fps (`hw.led.fps`).
  - So 30 Hz steps with ±3 ms guard bands at step edges; observations inside the guard are dropped. The latency can be self-calibrated: total decode confidence peaks at the right value within ±4 ms.
- **Color**:
  - Classification uses a Gaussian per color on the chromaticity of each blob's unsaturated above-half-level pixels ("halo" color); the intensity-weighted mean color the GPU reports now is about twice as error-prone.
  - Strip-timing takes (the whole strip one color): 0.28% error at 8 ms and 0.21% at 4 ms. Green LEDs read as green with a third blue (0.10/0.59/0.31), well apart from white (0.31/0.24/0.45).
  - Per-LED codes in the still exposure sweep: the interior of a step is 0.4% wrong, and errors cluster within 4 ms of step edges. By exposure: 0.24 ms 0.9–1.3%, 0.5 ms 0.1–1.2%, 1 ms 0.6–2.3%, 2 ms 1.8–7.4%, 8 ms 5.5–12%. Longer exposures see more LEDs (148 → 361 labeled LEDs per frame) but spread more glow and crosstalk.
- **Decoding without poses**:
  - Blobs are tracked frame to frame with a global-shift prediction and 5 px matching, bridging up to 3 (60 fps) or 6 (120 fps) missed frames. Each track window of 16 clean steps is scored against all 600 sent symbol sequences, and the best LED is kept when it leads the runner-up by at least 10 nats of log-likelihood.
  - Against long-track labels, at a 10-nat margin: still 60 fps, 85–94% of windows kept with 0.02–0.09% wrong; walk at 60 fps, 2 ms, 20 Hz, 98% kept with 0.00% wrong; walk at HS 120, 30 Hz, 94% kept with 0.74% wrong.
  - Distinct LEDs identified: walk60 476 in 31 s, walk120 554 in 37 s, density120 (all LEDs lit) 553 in 13.5 s.
  - The binary white comparison (same tracker, on/off evidence) identified 81 LEDs in 17 s against 424 in the first 10 s of the color walk. Off steps break tracks, so binary codes need pose-guided association (today's design).
  - Decode yield falls with image speed. At 60 fps, the share of blobs decoded is 0.66 below 100 px/s, 0.43 at 200–300 px/s, 0.21 at 450–700 px/s and 0.13 above 700 px/s; about 300 px/s is 12°/s of rotation. HS 120 is lower at every speed (0.36 when slow), because of the glow clutter.
- **3D from decoded IDs alone (no ARCore, no IMU)**: essential-matrix initialization, PnP registration of keyframes (10/s), triangulation at 2° or more, and Huber bundle adjustment; the result is similarity-aligned to Tree6:
  - walk60 (31 s): 455 LEDs, median error 0.5 cm, 91% within 3 cm, 97% within 8 cm.
  - walk120 (37 s): 454 LEDs, 0.7 cm median, 97% within 8 cm.
  - All color takes merged (about 2 min of footage): 568 of 600 LEDs, 0.8 cm median, 96% within 8 cm. This includes the tip LEDs 34–45 that no ARCore scan has measured. Most of the 20 LEDs more than 8 cm off sit at the 9.2 cm strand spacing from their neighbors, while Tree6 puts them 15–20 cm from theirs, so Tree6 is the wrong one there. Real errors include LED 84 (96 cm) and LED 69.
  - The close-up laps registered poorly: they moved fast (350–800 px/s), and foliage near the camera carries coded glow.
- **Decision (approach going forward)**:
  - **Camera**: a normal Camera2 session at 1080p60 with manual exposure around 1 ms (0.5–2 ms), ISO 400, white balance and focus locked, and every frame processed on the GPU.
  - **LEDs**: always-on RGB code at 30 Hz.
  - **Pipeline**: pose-free tracking and decoding (16-step windows, 10-nat margin), with our own incremental SfM and bundle adjustment on the decoded IDs.
  - **UI**: should keep image motion under about 300 px/s.
  - High-speed 120/240 fps is dropped, because its exposure cannot be shortened and live processing only gets 30 fps. Binary codes are dropped for the new scan. ARCore is not needed for the geometry.
- **Next**:
  - Phase 1: the reference pipeline goes into `sim/colorscan` with tests and an evaluation CLI.
  - Phase 3: a Kotlin port in `core` (tracker, decoder, SfM) and a live color scan in the Lab tab.

### 6.23 Color Scan Phase 1 and 3: Reference Pipeline, Kotlin Port, Live Lab Scan
- **Phase 1 (offline reference)**: `sim/colorscan` (color model, tracker, decoder with latency self-calibration, incremental SfM with SciPy bundle adjustment, a synthetic take generator) with tests in `sim/tests/test_colorscan.py`. CLI: `python -m sim.colorscan TAKES… --truth truth.json`. On walk60 it gives 429 LEDs at 0.55 cm median against Tree6 from re-detected video blobs, and 404 LEDs at 0.72 cm from the live GPU blobs, which lack the halo color.
- **Kotlin port (`core/colorscan`)**: `BlobTracker`, `ColorModel`, `ColorCodeDecoder` (streaming, five latency hypotheses, locked after 300 accepted windows), `ColorScanSfm`, `ColorScanSession`, `ColorScanSolve` and `ColorScanTreeFrame`. Linear algebra uses EJML (`org.ejml:ejml-ddense`, SVD/Cholesky/null space) rather than hand-written decompositions. Desktop parity on walk60 with live blobs: 452 LEDs identified, 409 reconstructed, 0.49 cm median against Tree6, 93% within 3 cm. Decoding takes 0.8 s and SfM 6 s for the 31 s take. `./gradlew :core:runColorScan --args="<take>… --out pts.json --tree-out cloud.json"` replays recorded takes.
- **Tree frame**:
  - Up is gravity from the game rotation vector at each keyframe, rotated into the world frame by the keyframe pose and averaged. On walk60 it lies 1.05° from Tree6's up. Without IMU data, the normal of the plane through the camera centers is used, signed by the phone's portrait-up: 3.9°. Phone-up alone is about 9° off.
  - Scale comes from the median distance between neighboring LEDs (9.3 cm on the Tree6 string; walk60 is then 2% off).
  - The cloud then goes through `StrandPriorProcessor` and `TreeNormalizer`, like ARCore scans.
- **Halo color on the GPU**: `DETECT_CS` now also writes hr/hg/hb, the mean color of the unsaturated above-half-level pixels (0 when all are saturated). Blob records grow from 10 to 13 floats; readers take the count from the header and `blobFields`, so older takes still load.
- **Live Lab scan (Phase 3)**: the "Live color scan" preset runs 1080p60 with manual 1 ms exposure at ISO 400, continuous AF, all LEDs on the RGB code at 30 Hz, and no video. While recording:
  - The LED driver reports each sent step, and GPU blobs, capture results (exposure, rolling skew, per-frame intrinsics) and GRV samples feed one `ColorScan` worker thread.
  - The HUD banner shows LEDs identified, image speed (red above 300 px/s), latency and keyframes. Identified blobs get a white dot.
  - On Stop, the SfM runs on the phone and writes `colorscan.json` (stats, SfM points, alignment) and `colorscan_cloud.json` (a tree-frame `LedCloud`). "Save as tree profile" adds it to the Trees tab.
  - The usual recording files (blobs, wled, capture, imu) are still written, so every live take can be replayed on the desktop.
- **Phase 2 (LED scheduling) deferred**:
  - With every LED coded, density120 (HS 120, about 560 blobs per frame) still accepted 72% of windows with 0.23% wrong and identified 552 LEDs in 14 s. The take stopped before its 50%/25% steps, so there is no real-data comparison yet.
  - Retiring identified LEDs would remove the features that register poses.
  - The Lab's "Active LEDs" setting can A/B 100% against 50% with the live scan before any scheduler is built.
- **Not done yet**:
  - A live tree map or coverage guidance; the Lab shows counts and speed only.
  - The switch-over setting in the Scan tab and ARCore removal (Phase 4/5), until live scans have been tried on the phone.
  - Merging a color scan into an existing profile (`CloudMerger`).

### 6.24 First Live Color Scan (2026-12-10)
- **Take**: `lab_20261210_083837_colorscan`, 79 s, saved to `<captures>/lab-2026-12-10/`.
- **Result**:
  - On the phone: 598/600 LEDs identified, all 773 keyframes registered, 585 LEDs placed. The solve took 78 s (9 s on the desktop, with the same result).
  - Against Tree6: 0.41 cm median, 92% within 3 cm, 96.5% within 8 cm, scale 1% off, up 0.8° off.
  - Decode latency locked at 31 ms (32 ms by the Python grid search), not the 23 ms of Phase 0, so the candidate grid now runs 15–43 ms.
- **Speed warning was too strict**:
  - Median image speed was 200 px/s, and 29% of frames were above 300 px/s.
  - At 1 ms exposure, the share of blobs decoded only fell from 0.44 (100–200 px/s) to 0.38 (450–700 px/s); the collapse in 6.22 was at 2 ms.
  - The warning threshold is now 600 px/s.
- **Robust triangulation**:
  - 10 of the 15 missing LEDs had been seen in dozens of keyframes over 20–77 s. A few wrong observations vetoed them, because the widest-baseline pair and median-error gates were not robust to them.
  - Triangulation now tries random pairs (RANSAC) and keeps an LED when at least half its views agree; the final cleanup drops outlier views instead of the LED.
  - Replay: 595 LEDs placed with unchanged accuracy; the recovered LEDs are 0.2–3.5 cm from Tree6. walk60 went from 409 to 417 LEDs.
- **Coverage feedback during the scan**:
  - An LED is *captured* once it has been identified in ≥5 keyframes spread over ≥2 s.
  - The banner shows captured, "need more views" and "not found" counts.
  - Yellow rings mark not-yet-captured LEDs in the image, interpolated between their identified strand neighbors (or extrapolated one step past two of them).
  - On this take the rule flagged 9 LEDs, which include 4 of the 5 still unplaced; the fifth, LED 48, fails on view consistency, not on coverage.
  - The solve message lists the LEDs not placed.

### 6.25 Second Live Color Scan, Strand-Assisted Placement, View-Spread Coverage (2026-12-10)
- **Take**: `lab_20261210_102443_colorscan`, 91 s, with yellow coverage rings. On the phone: 594/600 identified, 771/771 keyframes registered, 585 LEDs placed in 70 s; 0.41 cm median against Tree6.
- **The two live scans agree better with each other than with Tree6**: aligned to each other, 92% of LEDs are within 1 cm and 99% within 3 cm, but both have the same 3.5% of LEDs more than 8 cm from Tree6. Tree6 is wrong there. The merged solve of both takes (598/600 LEDs) is the new reference: `merged_colorscan_cloud.json` (tree frame) next to the takes.
- **What was still wrong**:
  - Views from a narrow range of directions (under about 8°) fix an LED across its rays but not along them: LEDs 372 (take 1), 376 and 498 (take 2) were 5–7 cm off, and LEDs seen only from under 2° (316, 320, 443, 466, 471) were left out.
  - Views that split into two consistent positions, each with about half the views (LEDs 50, 83, 166, 246; one side is a reflection, glow spot or long mislabeled track showing the same code), failed the majority rule and were left out.
  - Never seen or seen in only a few frames: 463, 508 and 584 in both takes (bottom, under branches), and 20, 336 and 529 in take 2.
- **Strand-assisted placement** (`ColorScanSfm.strandAssist`, after the final bundle):
  - Consecutive LEDs on this tree are never more than 1.1 median spacings apart (99th percentile), except at the joins between 50-LED strings.
  - Narrow-view and single-direction LEDs are re-estimated from their rays plus a Gaussian prior (0.3 spacings) at the position interpolated from well-placed neighbors.
  - LEDs with split views take the split position that sits within 1.25 spacings of a neighbor, when it is clearly better supported than the other positions. A well-placed LED that fits neither neighbor gets the same check, in case a reflection had the majority.
  - Replay against the merged reference: take 1 places 596 LEDs (was 595) with worst error 1.3 cm (was 6.6); take 2 places 594 (was 585) with worst error 2.9 cm (was 5.8). Results list the assisted LEDs (`strandAssisted` in colorscan.json).
- **Solve speed**: PnP skips RANSAC when the neighboring keyframe's pose already explains 80% of the points, and the bundle adjustments during registration use at most 80 free keyframes and stop at 1e-4 relative improvement. Desktop SfM went from 8.0 to 5.1 s with the same accuracy; the phone should drop from about 70 s to about 45 s (not yet measured).
- **Coverage from view spread**:
  - Each frame now carries the camera orientation from the game rotation vector (`ColorScanTreeFrame.worldFromCamera`). Per LED the session tracks the widest angle between its world viewing rays, which is parallax: panning while standing still does not add to it.
  - Captured now means at least 5 keyframes and a spread of at least 12°. The 2 s time span is only the fallback without IMU data.
  - Offline, ray spread from the IMU predicts reconstruction quality: under 3° LEDs were not placed, and 3–10° covers the 3–6 cm errors.
  - On these two walks the new rule flags about the same LEDs as the time rule (11 and 28 against 9 and 25, catching the same unplaced LEDs), because the user kept walking. It matters when someone lingers in one place.
- **Not changed**: the decode itself. Long tracks with a single accepted window carry most of the wrong labels, but the rate of 3D-inconsistent views does not depend on a track's accepted/scored ratio, so there is no cheap decode-side filter. The remaining misses need views (coverage guidance), or a geometry-guided second decode that projects each missing LED's interpolated position into the frames and scores the blobs found there against its code.

### 6.26 Color Scan Replaces the ARCore Scan; Lab Tab Removed (2026-12-10)
- **Third live scan**: `lab_20261210_105600_colorscan`, pulled next to the first two. 597/600 identified, 834/837 keyframes registered, 597 LEDs placed (3 strand-assisted; 336, 508 and 509 not placed). Against the two-take reference (6.25), which it is not part of: 0.10 cm median, worst 3.4 cm (LED 320). Desktop replay matches the phone's own solve (0.01 cm median).
- **Switch-over**: after three scans the color scan is the app's only scan mode.
  - The Scan tab is the former Lab live scan without presets. Settings are fixed in `ColorScanSettings` (1080p60, 1 ms, ISO 400, 30 Hz code, level 110, green gain 0.55).
  - The flow is Start, walk, Stop, solve on the phone, then name and save the tree or discard it. Without a WLED connection, Start is disabled and the screen links to the Connect tab.
  - Live feedback is unchanged: white dots for identified LEDs, yellow rings for LEDs that still need views, and counts with a slow-down warning. Camera and LED timing numbers are behind "Show camera details".
  - **Keep raw recording** (on by default, remembered) writes the take to `files/scans/scan_<stamp>/` in the format the Lab used (`TakeIo`, meta schema `x3dled-take-v1`), so takes still replay with `:core:runColorScan` and `sim.colorscan`. With it off, nothing is written to disk.
- **Removed**:
  - ARCore: the dependency, manifest entry, ProGuard rules and the instrumented tests.
  - The ARCore scan pipeline: `core/scan` (codec, sync calibration, tracker), `core/recon` (triangulator, bundle adjuster, guided matcher, cloud merger, strand prior), the `ScanSession` and camera models, `ReconstructMain`, the old Scan screen and orchestrator, and `GlBlobExtractor`.
  - The Lab tab: presets, the exposure sweep, the video encoder, distance marks, and the binary and timing patterns.
  - The simulator for the old pipeline: `camera_sim`, `codec`, `faults`, `evaluate`, `run_benchmarks`. Also the offline video re-detection in `sim/colorscan`, because scans no longer record video.
  - Room planes in `LedCloud`. Profiles saved with them still load, because unknown keys are ignored; the 3D preview draws a plain reference floor.
- **Kept or moved**:
  - `TreeNormalizer` moved to `core/model`.
  - Gap filling, which `StrandPriorProcessor` used to do, is now `ColorScanTreeFrame.fillGaps`. Gaps of up to 8 LEDs get Catmull-Rom, longer ones are linear, and up to 16 steps are extrapolated past either end; anything beyond is `UNSEEN`.
  - `LabRecordIo` became `TakeIo`, `LabTakeReplay` became `TakeReplay`, `LabPatternGenerator` became `ColorCodePattern`, and `sim/lab_read.py` became `sim/colorscan/take_io.py`.
- **Dropped for now**: "Rescan Missing" on the Trees tab. Its `CloudMerger` merged ARCore point clouds. The color-scan equivalent is a joint solve with the earlier take's keyframes (two takes together placed 598/600, 6.25), which needs the keyframes stored with the profile.
- **Phone data**: earlier ARCore recordings (`files/recordings`) and Lab takes (`files/lab`) are left on the phone; the app no longer lists them.

### 6.27 Rescan as a Joint Solve with Stored Keyframes (2026-12-10)
- **Why not merge point clouds**: two color scans of the same tree, solved together, placed 598–599/600 LEDs with no alignment step, because both walks see mostly the same identified LEDs and register into one SfM frame. The old `CloudMerger` (6.4, 6.9, 6.18) needed gates against drift and branch shifts that this avoids.
- **Stored with each scanned tree**: `ScanKeyframes` in `files/trees/<id>.kfs` (gzip). It holds each keyframe's LED ids, undistorted normalized coordinates and gravity-up, plus the LEDs that still need views (not placed, or placed by strand assist). Keyframe ids are `take * 1,000,000 + id`. About 0.7 MB per scan. Trees saved before this change have none, so Rescan is disabled for them.
- **Flow**:
  - Trees tab, Rescan: the Scan tab shows a banner with the tree's measured count and the LEDs that still need views; "Scan a new tree instead" cancels.
  - During the scan, the LEDs the tree already has count as captured (`ColorScanSession.Config.priorCaptured`), so counts and yellow rings point at the rest.
  - On stop, `TreeSolve` runs the SfM on the earlier and new keyframes together. The result offers "Update <tree>" (the profile keeps its id and name and gets the new map and keyframes), "Save as new tree" or Discard.
  - A different LED count on the controller refuses the rescan.
- **Budget**: at most 2400 keyframes (about three scans). Earlier scans are thinned evenly and the new one is kept whole.
- **Desktop check** (`runColorScan --keyframes-in/--keyframes-out`):
  - Take 1 stored, then rescanned with take 3: 599 LEDs placed, identical to solving both takes directly (0.00 cm median), and 0.06 cm median / 3.5 cm worst against the reference. Take 1 alone placed 596. SfM took 9 s against 6 s for one take.
  - During the rescan replay, guidance flagged only LEDs 463 and 508.
  - Adding take 2 (thinned to 2400 keyframes) also gives 599 LEDs with the same accuracy, in 9.4 s.
- **Existing trees**: a keyframe file built from all three 2026-12-10 takes is at `<captures>/lab-2026-12-10/three_takes.kfs` (599 LEDs). It can be copied next to a profile of that tree to make it rescannable.

### 6.28 Real-Time 3D Localization During the Scan (2026-12-10)
- **Request**: localize in 3D while scanning, ideally on the GPU, so that the scan can act on what is already placed.
- **Profile of the batch solve** (take 1 on the desktop: 6.1 s SfM):
  - PnP RANSAC with DLT/SVD: 44% of the samples.
  - Bundle adjustment: 45%, most of it the dense Cholesky of the reduced camera system.
  - The bundle adjustment was rewritten with flat arrays and preallocated blocks; the result is identical.
- **Decision: incremental CPU SfM on a background thread, not the GPU.**
  - `ColorScanSfm.update()` registers new keyframes against the current map (PnP seeded from the neighboring keyframe) and triangulates new LEDs.
  - It re-triangulates an LED from all its views whenever its view count doubles.
  - Bundle adjustment: a local window (15 free keyframes plus 30 fixed) every 5 registrations, and a global pass (60 keyframes, 5 iterations) every 150.
  - `LiveMapper` feeds it keyframes 1 s after capture, once their labels have settled, and decides which LEDs are localized (ALGORITHM_SCAN.md 7). The final solve starts from the live poses and the well-supported points (`ColorScanSolve.Seed`).
  - The problem is small (at most a few hundred cameras and 600 points per adjustment) and irregular, and GLES compute is fp32 only. At a few percent of one desktop core there is nothing for the GPU to win.
- **Replay** (`runColorScan --live`, three 2026-12-10 takes):

  | | Take 1 | Take 2 | Take 3 |
  |---|---|---|---|
  | Live SfM CPU | 2.2 s over 79 s | 2.3 s over 91 s | 2.4 s over 114 s |
  | Update p95 / max | 9 / 171 ms | 11 / 132 ms | 10 / 353 ms |
  | Keyframes registered live | 755/756 | 760/769 | 834/834 |
  | Localized live | 591 | 566 | 590 |
  | Error at localization | median 0.31 cm, worst 2.7 cm | 0.30 cm, worst 2.0 cm | 0.32 cm, worst 5.2 cm |
  | Final solve | 2.2 s, 595 LEDs | 1.9 s, 594 LEDs | 1.9 s, 597 LEDs |

  - The first pose comes 3–4 s into the scan.
  - The map lags capture by the 1 s label delay.
  - Without the seed the final solve took about 6 s.
  - With the phone roughly 10× slower than the desktop, this should still be a fraction of one core. Phone timings are not yet measured: the snapshot carries `mapUpdateMs`, `mapLagMs` and registered/handed-over keyframe counts.
- **Strand check**: on take 1 with LEDs going dark, LED 320 was falsely localized 68 cm away (a consistently mislabeled track passes the view checks). A localized LED must now have a well-placed strand neighbor within 2 steps at most 1.4 × 9.3 cm per step away. That removed it, and nothing else changed.
- **Coverage**: once the map runs, CAPTURED means localized. The view-spread heuristic (6.25) is the fallback before the map initializes and if it fails. A failing map thread turns every LED back on.
- **Known gap**: a rescan's live map only sees the new take, so LEDs that need views are rarely localized live and stay lit, which is the safe side. The final joint solve still places them.

### 6.29 Localized LEDs Go Dark; Anchors Stay Lit, Dimmed (2026-12-10)
- **Request**: once LEDs are localized well enough, turn off those not needed for tracking, and evaluate dimming the tracking LEDs so the unscanned ones are easy to see.
- **Decision**:
  - `ColorScanSettings.anchorStride = 4`: every 4th LED along the strand is a tracking anchor.
  - Once localized, anchors are driven at `anchorLevel = 0.4` of the code level, with the same symbols. Other localized LEDs are off (symbol 0, which the decoder scores as off).
  - `ScanLedDriver` reads `LiveColorScan.ledStates()` before every step, and the session receives the symbols as sent.
  - In a rescan, LEDs placed earlier start dark or dimmed.
  - Stride 0 keeps every LED lit and dims all localized ones.
- **Simulation** (`runColorScan --simulate-off [--anchor-stride N] [--anchor-dim f]`):
  - A labeling pass, then a replay without the blobs of dark LEDs. This also removes their unlabeled glow within 30 px; on the tree the glow goes dark with the LED. Without that, the glow produced false identifications.
  - With `--anchor-dim`, dimmed anchors whose blob would fall below the detection threshold are removed too. LED output is linear: WLED's realtime `no-gc` is set.
  - About a third of all blob observations disappear.
  - Anchor stride at full level, take 1:

    | Stride | Localized live | Placed | Note |
    |---|---|---|---|
    | 2 | 591 | 595 | |
    | 3 | 589 | 595 | |
    | 4 | 589 | 596 | 0.32 cm median at localization, worst 2.1 cm |
    | 6 | 590 | 598 | |
    | 8 | 578 | 556 | registration fails: 531/645 keyframes |

  - Stride 4 on takes 2 and 3: 560 and 588 localized live; 589 and 596 placed.
  - A rescan (take 1's keyframes plus take 3) placed 598 LEDs, 0.06 cm median.
  - Take 2 kept one false identification (LED 318, 47 cm) in the final solve.
- **Dimming evaluation**:
  - Brightness headroom: in take 3 (313k identified LED observations; blob signal = blurred peak − background), the share above the detection threshold of 40 at anchor level 70/50/35/25/18% is 99/94/84/70/52%. Green, the weakest channel, keeps 97/87/70/50/32%. This is a lower bound: 58% of blobs have saturated pixels.
  - Color classification at reduced brightness is not a concern. The Phase-0 sweep at 0.24 ms (about 25% of the light) classified as well as 1 ms (6.22), and dimmer blobs saturate less.
  - Full pipeline at stride 4:

    | Anchor level | Take 1 localized / placed | Take 3 localized / placed |
    |---|---|---|
    | 50% | 587 / 597 | 590 / 597 |
    | 35% | 585 / 596 | 591 / 597 |
    | 25% | 582 / 595 (610/672 keyframes registered live) | 581 / 594 |

  - Stride 6 with dimmed anchors lost about 40 LEDs on take 1, or kept a 128 cm outlier on take 3.
  - Choice: stride 4 with anchors at 40%. Unscanned LEDs are 2.5× brighter than anchors, about 1.6× in perceived brightness for point sources. Most of the tree, the localized non-anchors, is dark.
  - WS2812 levels at 40%: red and blue 44, green 24.
  - The current limit (3 A at 55 mA per LED) probably throttles a full-tree code slightly; dark LEDs relax it. Not measured.
- **To verify on the phone**:
  - Map update times and lag.
  - Whether the dimmed anchors still decode at a distance.
  - Whether the remaining lit LEDs are easy to spot.

### 6.30 First Phone Scans with the Live Map: Rescan Solve Failure Fixed (2026-12-10)
- **What happened**: the user scanned a new tree (13:22, 69 s) and then rescanned it (13:24, 47 s). Both takes are in `<captures>/lab-2026-12-10/phone_1322/`, with the tree's profile and keyframes.
  - The first scan worked. 563 LEDs were localized live, and by the end only 175 LEDs were lit (150 anchors and 25 still to place). The seeded final solve took 10.2 s on the phone. 574 LEDs were placed, but LED 492 was 94 cm off, and the tip LEDs 37–45 were missing.
  - The rescan failed with "3D solve failed: Unexpected special floating-point value NaN".
- **Causes**:
  1. **Bundle adjustment on a keyframe subset.**
     - When more keyframes were registered than an adjustment frees (80), the observations from the other keyframes were left out.
     - Each point was then fitted to its few free views only, drifting away from its other views. A single fixed camera also leaves the scale free.
     - On scans with every LED lit this went unnoticed: keyframes saw hundreds of LEDs. With LEDs dark, keyframes saw 13–50, and the adjustment diverged (median residual 1 → 184 px). The final filter then dropped every LED.
     - Solved from scratch, the first scan gave 0 LEDs. The phone avoided this only because the live map seeded the solve.
     - Fix: the other keyframes' observations always stay in, as fixed constraints. The first scan unseeded now gives 574 LEDs; the reference takes are unchanged (594–597 LEDs, worst 1.3–3.5 cm).
  2. **Seeding from a weak live map.**
     - In the rescan most LEDs were dark from the start: 171 lit LEDs, 140 identified. The live map, built from the new walk alone, registered 33 of 210 keyframes and only from 21 s.
     - The joint solve, seeded from it, registered the old scan against a handful of points and placed 30 LEDs. With no residuals the result carried a NaN, and writing `colorscan.json` threw, which discarded the whole result.
     - Fixes:
       - Seed only when at least half the keyframes registered live.
       - Redo the solve from scratch when a seeded solve places fewer than 95% of the live-localized LEDs.
       - Write non-finite numbers as `null`; a failure while writing the take's result files no longer loses the solve.
- **Rescan live map starts from the tree's map** (`LiveMapper.priorPoints`, `ColorScanSfm.seedKnownPoints`): the tree profile's measured positions for the LEDs not needing views.
  - Replayed on the 13:24 rescan:
    - The first pose comes at 1 s, against 21 s.
    - 163 of 210 keyframes registered, against 33.
    - 9 of the 26 LEDs needing views were localized live, including tip LEDs 37–45.
  - If no keyframe registers within 100 keyframes (the tree was moved), the map falls back to building from the walk.
- **Rescan final solve runs from scratch.**
  - Seeded from the tree-started live map: 594 LEDs, 96.8% within 3 cm of the reference.
  - From scratch: 593 LEDs, 99.7% within 3 cm, 0.29 cm median, worst 5.2 cm. It takes about 6 s against 4 s on the desktop, so this is the choice.
  - A first scan keeps its seed: on the 13:22 scan, seeded gave 99.1% within 3 cm with all keyframes registered; from scratch gave 98.4% with 386 of 574 keyframes registered.
- **Strand outliers**:
  - LED 492 in the first scan's map and LED 529 in the rescan sat 60–98 cm from all of their placed strand neighbors.
  - The final solve now drops such LEDs (`ColorScanSfm.strandOutliers`), the same rule as the live strand check (6.28). They are interpolated and listed as needing views. On the reference takes this only removed take 1's LED 320.
- **Dimmed anchors on the real tree**:
  - `wled.bin` records the sent levels, so the same LEDs can be compared at full level and at 40%. Their median blob signal at 40% was 93% of the full-level signal (blobs saturate), and no dimmed observation was near the detection threshold.
  - The rescan's low identification count (140) is just the 171 lit LEDs, not a decoding failure. Its decoder did not lock the display latency with so few windows: 27 ms, against 23 ms in the first scan.
- **Still open**:
  - The tree saved from the first scan carries LED 492 at the wrong place. A new rescan replaces the map.
  - A first-scan solve from scratch, the fallback, registers only two-thirds of the keyframes on dark-LED takes. Batch PnP struggles with 13–14 LEDs per keyframe where the live map, registering in time order, does not.

### 6.31 Afternoon Rescans: Sunlight False IDs, Seeded Rescan Solve, Dimming Removed, Code Options (2026-12-10)
- **What happened**: two more rescans of the 13:22 tree, at 13:47 (48 s) and 13:49 (52 s), with afternoon sun falling near the tree. Takes and the resulting tree profile and keyframes are in `<captures>/lab-2026-12-10/phone_1347/`.
  - After the first rescan, 22 LEDs still needed views; the phone solve took 57 s.
  - The second rescan, filming the top, found no new LEDs. It left 63 LEDs needing views, and its phone solve took 148 s.
- **Causes**:
  1. **Sunlight**. Glints make blobs that hold one color for seconds: 742 of 1086 long tracks in the second rescan, against 266 of 5390 in the morning's 10:56 take. Some matched an LED's code by chance right at the 10-nat margin. For example, several glints were taken for LED 416, whose real views were then outvoted.
     - Fix: the decoder skips a window when at least 14 of its 16 steps have the same strongest channel (`ColorCodeDecoder.Config.maxSameClass`). A real three-color code does that with probability about 2e-5 per window. It skipped 2,206–4,376 windows per afternoon take; no real LED lost its identification.
  2. **The joint rescan solve from scratch** (chosen in 6.30) is unstable when most LEDs are dark. Batch PnP, ordered by how many known LEDs a keyframe sees, fails on keyframes that see only 13–40 LEDs. Replaying the first rescan from scratch registered 594 of 854 keyframes and placed 573 LEDs.
     - Fix: a rescan's final solve is seeded from its live map, which since 6.30 starts from the tree's map. The seeded solve is kept only if it places at least 95% of the live-localized LEDs and registers at least 80% of the keyframes. Otherwise it is redone from scratch, and the better result is kept.
     - Replayed as a chain with the steady filter: rescan 1 gives 597 LEDs with 843 of 844 keyframes registered, 99.7% within 3 cm of the reference, in 2.2 s on the desktop. Rescan 2 gives 598 LEDs, 99.7%, in 2.9 s. The 13:24 rescan gives 597 LEDs, 98.8%.
  3. **LEDs seen too briefly**. Several LEDs that needed views were in the frame but were never decoded. LED 416 matched its code 100% but only for 15 clean steps (a window is 16). LED 498's tracks were at most 7 steps. LEDs 508 and 565 had no blob at their place.
- **Dimming removed**. On the real tree a dimmed anchor's blob kept about 93% of its full-level signal (6.30), and the user saw no difference. Anchors are lit at full level again. `ColorScanSettings.anchorLevel`, the `DIM` drive state and `--anchor-dim` are gone. Localized non-anchors still go dark.
- **Two-color codes for the end of a scan** (user's proposal: green+white for anchors, red+white for the LEDs still to find). Simulated by decoding the 10:56 take's real color evidence with codes restricted to two symbols:
  - Anchors on green/blue identified 46–52% of windows, and red/blue 54–77%, against 88–95% with three colors. Two symbols carry about 1 bit per step against 1.58.
  - White is not usable: there is no calibration for white at 1 ms exposure, and sun glints are close to white.
  - Not adopted.
- **Error-correcting codes** (user's question: use more of the code for error correction in rescans or when few LEDs remain). Simulated on the same real color evidence, a track seen for only 12 steps is identified:
  - Full scan: 40% with the random code, 78% with a cyclic ternary Golay code [11,6,5] (729 codewords).
  - 190 LEDs lit: 63% random, 90% with its 243-word dual subcode [11,5,6].
  - At 11 steps: 21% against 75% (full), and 47% against 87% (190 lit).
  - Tracks of 16 steps or more: 91–92% against 87–88% (full), and 98–99% against 95–96% (endgame).
  - Wrong identifications are 0.09% in all cases.
  - Cyclic codes keep their minimum distance in a window that starts at any step. That lets the window shrink to 11–12 steps.
  - Codewords that are nearly one color throughout would trip the steady filter, so they are left out.
  - Not implemented yet (PLAN Next 4). It changes `ColorCodePattern` and the decoder's window length, and needs a phone scan to validate.

### 6.32 Golay LED Code, Geometry-Gated Decoding, Solve Under a Foreground Service (2026-12-10)
- **14:21 rescan** (`<captures>/lab-2026-12-10/phone_1421/`, build with 6.31): 599 of 600 LEDs placed, 0.15 cm median against the reference, including LED 508, which no earlier scan had placed. Only LED 463 is missing.
  - The phone solve took 226 s. The same seeded solve took 11.5 s on the phone run outside the app (`app_process`), with the app's 512 MB heap limit. The user had probably switched apps while it ran: Android then runs a background app on the slow cores and soon freezes it.
- **Foreground service for the solve** (`ScanSolveService`, `specialUse`): started when the solve starts (the app is in the foreground, the user just tapped Stop), stopped when it ends. It shows a notification and holds a partial wake lock. It is stopped through a stop action rather than `stopService`, so a very short solve cannot stop it before it has called `startForeground`.
- **Golay code** (`ColorCodePattern`, `TernaryGolay`; `ColorScanSettings.code`, default `golay11`):
  - Each LED gets its own word of the cyclic ternary Golay code [11,6,5]. Generator g(x) = 2 + x² + 2x³ + x⁴ + x⁵ over GF(3), 729 words, assigned in a seeded order. The LED shows `word[step mod 11]`.
  - Every step's symbols pass through one of the six color permutations, drawn per step and the same for all LEDs. Distances are unchanged.
    - Without it, the code's cyclic shifts are other LEDs' words, so a latency candidate one step off would identify tracks as the wrong LEDs with full margin.
    - It also makes every LED's sequence look random to the steady-light filter.
  - Once at most 240 LEDs are lit, the lit LEDs move to the dual subcode [11,5,6] (243 words, at least 6 apart; it is contained in the Golay code). This covers a rescan from its first steps, and a scan once most localized LEDs are dark. An LED already on a dual word keeps it. An LED lit again gets an unused word.
  - The decoder's window is 11 steps for this code (16 for the random code), with the steady limit at 10 of 11. `ColorCodeDecoder.Config.forCode` picks these.
  - `meta.json` records `code`. Older takes have none and replay as `random`.
  - Desktop replay cannot test the new code on old takes: the colors seen are those of the code that was sent. Evidence so far:
    - The simulation in 6.31, on real color data.
    - Unit tests: minimum distance over every 11-step window for all 600 LEDs (5; 6 among 200 lit LEDs after the switch), no LED matches another's sequence one step late, and a synthetic decode identifies 60 tracks with 11-step windows and calibrates the latency.
    - A phone scan is needed.
- **Geometry-gated decoding** (the user's proposal):
  - Once the live map has a keyframe's pose, `LiveMapper.gateRequests` lists for each unidentified blob the LEDs that can be there:
    - anchors projecting within 15 px;
    - LEDs not yet localized whose region the blob's ray crosses. The region is within 1.25 spacings per step plus 3 cm of the nearest placed strand neighbor on each side, up to 8 steps away.
  - Only lists of at most 6 LEDs are used.
  - `ColorCodeDecoder.decodeGated` scores the track's last 8–16 steps against every LED. It accepts when:
    - the best LED overall is on the list;
    - it leads the list by 4 nats and everyone else by 1 nat;
    - at most 1 step in 8 disagrees with its code.
  - Unidentified tracks keep their steps for 6 s. Gated observations are added to the keyframes already in the map (`ColorScanSfm.addObservations`), and the final solve gets them through the track labels.
  - **Simulation** (`gate.py`, `gate2.py`, the 10:56 take's real color evidence, 5 candidates, true LED on the list):
    - Trusting the list alone pinned 25–75% of foreign tracks (reflections, lights that are no LED) on a candidate.
    - With the guard against all other LEDs, foreign tracks were accepted 0.0–0.2% of the time.
    - Identification at 8 steps rose from 0–1% to 74–86% (random code) and to 84–94% with the Golay or dual code; at 11 steps, to 94–99%.
  - **Replay A/B** (`runColorScan --live [--no-gate]`), three rescans and two first scans (the 10:56 one with `--simulate-off`):

    | Take | Gated tracks | Live localized | Need views | Within 3 cm |
    |---|---|---|---|---|
    | 13:47 rescan | 364 | 584 → 592 | 19 → 14 | 99.7% → 99.7% (p95 0.60 → 0.46 cm) |
    | 13:49 rescan | 187 | 587 → 588 | 12 → 16 | 99.7% → 99.5% |
    | 14:21 rescan | 269 | 561 → 572 | 16 → 16 | 99.8% → 99.8% |
    | 13:22 scan | 417 | 576 → 585 | 22 → 16 | 99.1% → 99.8% (max 6.7 → 3.4 cm) |
    | 10:56 scan, LEDs off | 430 | 590 → 595 | 8 → 4 | 99.7% → 99.5% |

    - Checked against the reference map brought into each solve's frame, 0–2 gated tracks per take are more than 25 px off. They are LEDs 190, 230, 295 and 320 (320 is itself 3.4 cm off in the reference), and look like reflections of the right LED, which plain decoding also suffers from.
    - In the 13:49 rescan, four LEDs seen only in the earlier scans (59, 62, 69, 197) ended up strand-assisted. Their observations are identical in both runs: the gated live map seeded a slightly different final solve.

### 6.33 Projected GIF and the Lock Sweep (2026-12-11)

Not yet tried on a phone; everything below is from synthetic scenes in unit tests.

- **Projected GIF** (`ProjectionAnimation`): every LED shows the pixel of the picture on the line from the viewer's eye through that LED, so from the couch the tree is a screen.
  - Only the eye position matters (the picture plane is vertical, facing the trunk), so a lock needs the phone's position, not its orientation.
  - The picture's height spans the tree's projected height (times the Scale control), centered on the tree's projected bounding box. It is shrunk to at most 96 px a side first: LEDs are far coarser.
  - Default picture: a dancing Santa drawn in code (`DancingSanta`). "Choose GIF" opens the system picker; `GifDecoder` is our own (LZW, interlace, local palettes, transparency, disposal) so it runs the same on the phone and in tests.
- **Lock sweep** (`LockSweep`, `LockDecoder`): on Lock the tree plays a radar-style code and the camera reads it.
  - Dark lead-in (baseline), then four passes of 1.5 s with 0.4 s dark gaps: a beam turning clockwise, then back, then a plane rising, then falling. A pass lights an LED when the beam/plane reaches its azimuth/height (cos² profile, ±14° and ±10 cm).
  - The decoder keeps per pixel and pass when the brightness peaked (parabola through the neighboring frames), finds the lit spots as local maxima, and reads each spot's azimuth and height from its peak times.
  - The forward/back pairs cancel the strip-to-camera delay (measured as half the difference of the two readings, median over spots, within ±0.35 s).
  - Each spot goes to the LED with that azimuth and height (within 14° and 14 cm), `Pnp` (DLT in RANSAC, 12 px) gives the pose, then 5 rounds of project-every-LED, match-nearest, Gauss-Newton tighten it to 3 px gates. Success needs at least 14 matched spots and an RMS of at most 4 px.
  - The rotation sensor stabilizes frames against hand shake (rotation only), the camera is at a fixed 1 ms, ISO 400 so LEDs are small bright spots, and the stream is the 4:3 size nearest 1280 wide.
  - Synthetic results (450 LEDs, 640x480, noise, 0.4° shake, 120–200 ms delay): 222–245 spots matched, 0.9–1.4 px RMS, eye within a few cm, delay within 40 ms, sideways sensor too.
- **Flashlight calibration**: the same lock gives the phone's position and `yawRad`, the turn about the vertical between the rotation sensor's frame and the tree's (from matching a grid of rays). `FlashlightPose.calibrate` pins the position (the viewer sits still and waves the phone) and rotates the beam direction by the yaw, so the beam leaves from the phone and points where the phone points. Until a lock the old behavior stays: assume the phone starts 2.2 m from the tree facing it, refine with the lit tree's bounding box. After a lock the camera is not opened for the flashlight at all.
- The tracker stops the flashlight's camera before a lock (one client at a time) and restarts it after.
- To check on a phone: Play > Projected GIF > Lock view, watch the sweep, then see whether the picture reads from where you stand (`adb logcat -s LockTracker` prints frames and the result: spots, matched, RMS, delay). Likely trouble: exposure (spots saturated or lost in a bright room), the 30 fps frame rate vs the 1.5 s passes, a delay beyond the ±0.35 s the pairs can resolve.
- Not done: the flashlight does not yet track the phone's position while moving; the lock is not saved across app restarts.

### 6.34 Passive Localization: The Flashlight Finds the Phone From Whatever the Tree Shows (2026-12-11)

The lock sweep (6.33) is slow and breaks the mood. The flashlight now finds the phone from ordinary camera frames while it plays. The app knows which LEDs it lit, but not which spot in the image is which LED. Not yet tried on a phone: the results below come from synthetic frames of the real Dec 10 map (600 LEDs).

- **Why it works** (feasibility sim first, then the Kotlin tests): the rotation sensor fixes the camera's tilt and roll. What is left is the phone's position and the sensor's heading offset from the tree. The LEDs sit at random on the tree, so a wrong pose almost never lines up by accident.
  - At the true pose about 90% of spots fall on a lit LED; the best wrong pose gets 0–25%.
  - Real-world frames will be harder than these. Expect unmodeled occlusion, reflections and map error.
- **`PassiveLocalizer`** (core) has three stages:
  1. **Search**: one hypothesis per 1° of azimuth × 5 distances. The distance comes from the spots' elevation spread, the height from their median elevation, and the heading from their median bearing, all seen through the sensor's tilt. That is 1,800 hypotheses, each scored as the number of spots with a lit LED within 8 px.
  2. **Polish**: the best 16, at most one per 4° of azimuth, each get a 525-point grid over azimuth, distance, height and heading. This runs twice, at 5 px and then 3.5 px gates.
  3. **Refine**: the best 4 go through nearest-neighbor matching plus Gauss-Newton, with gates of 8, 5, 4 and 4 px.
  - **Acceptance**: at least 12 inliers within 4 px, at least half of the spots inside the solved tree's outline, RMS ≤ 3 px, and a pose more than 0.6 m away scoring at most 80% as well.
  - **Tracking**: given the last fix, it polishes around the old position and heading under the sensor's new orientation, then refines. The full search runs only if that fails.
  - Without the polish stage, refining straight from the coarse hypotheses failed with every LED lit. The spots are so dense that matching from tens of pixels off locks onto the wrong neighbors.
- **Synthetic results**: tests plus a stress run of 25 views per density at 2.2–4 m. Spots had far-side occlusion, merges within 5 px, 1.5 px noise and 5% stray lights. Position error is mostly under 3 cm (worst about 5 cm); heading within 3°.
  - All LEDs lit: 25/25.
  - 30% lit: 25/25.
  - 5% lit (about 20 spots): 17/25. The rest were rejected; none was confidently wrong.
  - No tree, only random lights: rejected.
  - A rendered frame through `SpotFinder` was located within 1 cm.
- **`PassiveTracker`** (core) is the per-frame loop, shared by the phone and replays. It runs `SpotFinder` on the 2×-downsampled frame and takes the lit set from `SentFrames` over the last 0.03–0.5 s.
  - Fixes are smoothed (blend 0.5).
  - A fix more than 0.5 m from the current position needs a second, agreeing fix.
  - The playback loop records every rendered frame into `SentFrames`.
- **`FlashlightTracker`** (app) needs no button. While the flashlight plays, the camera runs at 1280×960, ISO 800, with auto-exposure off.
  - Exposure starts at 6 ms and adapts (0.5–30 ms) so the median strong spot sits between 70 and 230.
  - Each fix calls `FlashlightPose.calibrate(eye, yaw)`. The sensor keeps the beam direction updated at sensor rate.
  - Off the tree, the last position holds and the beam simply points away.
  - The Flashlight page shows the tracker's status. The "Calibrate position" sweep button is gone from the flashlight; the projected GIF still uses the sweep.
- **Recording** (debug builds, the Record chip on the Flashlight page) writes to `files/flashlight/rec_<stamp>/`:
  - `meta.json` and `tree.json`;
  - `frames.bin.gz`: the downsampled brightness image, exposure and rotation per processed frame;
  - `sent.bin.gz`: every frame sent to the tree;
  - `outcomes.csv`: the phone's result per frame.
  - Pull a recording with `adb exec-out run-as com.x3dled.app tar cf - -C files/flashlight rec_<stamp> | tar xf -`.
  - Replay it with `./gradlew :core:runFlashlightReplay --args="rec_<stamp> [--out outcomes.csv]"`.
- **GPU**: `PoseScorer` is the search's inner loop: project the lit LEDs, look each one up in a spot-label map, and count distinct spots with a bit set per pose.
  - `GlPoseScorer` runs it as a GLES 3.1 compute shader, one work group per pose; `HybridPoseScorer` sends batches of 4,000 poses or more to the GPU and smaller ones to the CPU.
  - Measured on the Pixel 8a through `app_process` (`PoseScorerBench`, debug builds), scoring 18,600 poses takes about 10 ms on the GPU against about 73 ms on one CPU thread.
  - A whole search costs about the same either way: about 112 ms on the CPU, 106–146 ms hybrid and about 140 ms on the GPU alone. The other CPU work runs slower in the GPU runs, probably because the CPU clocks down while the thread waits on the GPU. Several CPU threads were slower still, though that may be peculiar to `app_process`.
  - On a desktop JVM the same search takes about 35 ms; tracking from a fix takes about 7 ms on the phone.
  - So the app defaults to one CPU thread. A debug-only "GPU" chip switches to the hybrid scorer, to compare on the phone in the real app (the debug line under the chips shows the time per frame and the scorer).
  - The GPU's spare capacity would pay off with a wider search: a finer grid or more candidates for sparse animations.
- **To check on a phone**: Play > Flashlight, point the phone at the tree, and see whether the status says "Found you". Turn on Record for a take to replay offline. `adb logcat -s FlashlightTracker` prints frames, fixes, exposure and the last outcome every 2 s.
  - Likely trouble: exposure (the dim glow is 12% of a cool blue, so it may be too faint next to the bright beam), the beam's bright LEDs blooming, reflections, and spots off the tree inflating the inside-the-outline count.
- **Not done**: the projected GIF and other animations still use the lock sweep. They can use the same tracker once the flashlight has been checked on the real tree.

### 6.35 Passive Localization on the Real Tree: First Takes and Fixes (2026-12-11)

The first three phone takes (morning, daylight room, tree `tree-7dacb5e8`) mostly failed: 11 fixes in 307 frames, and the beam was missing or loose. Replaying the takes showed why, and the fixes below bring the same takes to 187 fixes with none wrong.

- **What went wrong**:
  - `SpotFinder` returned its cap of 1,000 spots per frame. In a lit room it found crib bars, shelves, needles and garland, so no pose could explain half the spots in the tree's outline.
  - Close up, only part of the tree is in view, and the search seeds assumed the whole tree was visible.
  - After a correct fix (2.2 m, 260 of 294 spots matched at 1.8 px), the viewer walked a quarter-turn round the tree. The held position then aimed the beam past the tree, and the dim glow (16/255) was too faint to find the phone again.
  - When tracking restarted, the last lock's heading was re-applied. The game rotation vector starts from a new heading on every start (26° → 101° between takes), so the beam pointed nowhere for the whole third take.
  - Where the fix was right, the beam was centered on the camera axis. The default 20° cone lights 300–500 of 600 LEDs from 2.2 m, so it looks loose anyway.
- **Spots**: `SpotFinder` is now a blob detector. After a one-pixel blur, both Hessian eigenvalues must be strongly negative and of similar size (roundness ≥ 0.4), which rejects edges and bars. The ring 3 px out must stay below the center (isolation 0.3), which drops bar ends and bead strings. Daylight frames now give 100–500 spots, mostly LEDs.
- **Search seeds** (`PassiveLocalizer`):
  - A Hough vote works with any part of the tree in view. For each eye azimuth (3°) and distance (0.7–5 m, ×1.15), every spot–LED pair fixes the height (from the spot's elevation) and the heading (from the bearings). The right (h, yaw) cell stands out from its heading neighbors.
  - Six seeds still come from the whole-tree guess.
  - When the beam is on, only its bright LEDs vote: those with at least half the top level, if there are at least 30.
- **Gates and acceptance**:
  - Close up, the map's error (about 8 mm) spans more pixels, so the gates widen as `fx · 8 mm / distance`, up to 2.5×.
  - A fix must beat chance: inliers ≥ 2.5 × (the spots a wrong pose would match by luck, from the projected LED density) + 12.
  - It must also explain at least 20% of the spots in the outline, and beat the best distinct pose by 25%.
- **Session heading** (`PassiveTracker`):
  - Once found, the heading drifts only slowly, so later searches look within ±15° of it.
  - Every 4th failed search looks everywhere.
  - A fix with a different heading needs a second fix that agrees.
- **App** (`FlashlightTracker`):
  - No beam is shown until the first fix: glow only, status "Point the phone at the tree…". A guessed beam points anywhere.
  - Nothing carries over from an earlier start.
  - Exposure time stops at 8 ms (waving the phone smears longer exposures). Past that, ISO rises to 3200. The target median spot brightness is now 100–230.
- **Results**, replaying the three takes:
  - Take 2 (214 frames): 11 → 119 fixes.
  - Take 3 (85 frames): 0 → 68 fixes.
  - None wrong against a pseudo-truth built from fixes that agree across frames, several of them checked on overlays.
  - The misses are motion blur, frames off the tree, and close-ups under the 16/255 glow.
  - Synthetic stress: 25/25 all lit, 25/25 at 30%, 23/25 at 5%.
- **Sensor vs camera**: refined poses show a steady pitch offset of about 2° between the rotation sensor and the camera. The height absorbs it.
- **Timing**, measured on the Pixel 8a through `app_process` with one thread: a full search takes about 200 ms (Hough about 95 ms, whole-tree seeds about 11 ms, polish about 80–110 ms). Tracking from a fix takes 3–10 ms. Four Hough threads were slower than one under `app_process`.
- **Replay tools** (`runFlashlightReplay`):
  - `--frames a-b` replays a range of frames.
  - `--dump dir` writes, per frame, the image (`.pgm`), spots, projected LEDs and best pose, for overlays.
  - `--truth file` reports where a known pose ranked among the seeds.
  - `--threads` and `--hough-threads` set thread counts.
  - `PL_DEBUG=1` prints stage timings and seeds.
- **To check on the phone**: the beam should appear within about a second of pointing at the tree, also in daylight. Narrow the cone (Cone Width) to judge the aim.

### 6.36 Passive Localization: Glow Boost, Search Near the Last Fix, IMU-Led Beam (2026-12-11)

Two more phone takes. In the first (glow 16/255, daylight) the camera never found the tree: the dim blue glow did not show against the bright room, and the desktop replay also finds nothing. The second (glow raised to 39) found it at once, but the beam felt laggy. The app took about 1.5 fixes a second while the viewer moved: tracking worked at about 15 frames/s while the phone was still, then lost the phone once it moved. After that, each full search took 400–900 ms in the app, and by the time it finished the phone had moved on. The heading also wandered between fixes (51° → 62° → 69° → 54°), swinging the beam.

- **Glow boost** (`GlowBoost`, `FlashlightAnimation.findBoost`):
  - After 0.7 s without a fix, the glow rises at 0.5/s towards a neutral 110/255 per channel (times the brightness). The camera sees that far better than the dim blue glow.
  - Once found, the glow falls at 0.1/s, but only to half the level that found the tree. It settles there rather than dropping until the tree is lost again.
  - The status line says when it is brightening.
- **Search near the last fix** (`PassiveLocalizer.locate(near = …)`):
  - When tracking fails and a fix is less than 4 s old, a Hough search runs around it first: azimuth ±30°, distance within ×1.6, heading ±8° of the session's. Its best 6 cells are polished.
  - This costs a few tens of ms instead of a full search. On the earlier takes full searches fall from 43 to 23 (take 3) with the same fixes, and the mean time per frame drops from 55 to 37 ms.
- **Settled heading** (`PassiveTracker`):
  - Once 3 fixes in a row agree to within 6°, searches only look within ±6° of the heading. A fix further off then needs a second fix that agrees.
  - Each fix moves the heading by a quarter (it was a half).
- **Beam** (`FlashlightTracker`, `FlashlightPose`):
  - The orientation already came from the rotation sensor at sensor rate. Now it runs at 100 Hz on its own thread instead of sharing one with camera frames. It is also led 50 ms ahead by the gyro, to make up for the time a frame takes to reach the LEDs.
  - A new position or heading from the camera is eased in over about 0.25 s instead of jumping.
- **Frame orientation**:
  - Each camera frame is now paired with the rotation reading from the middle of its exposure, kept in a short history. Before, it used the reading when the frame arrived, 30–60 ms later. With a waved phone that is several degrees, enough to make tracking fail.
- **Exposure**:
  - The target is now the median of all spots (70–200), not of the brightest 60 (100–230).
  - With the beam on, the brightest spots are the beam's LEDs. Holding those unsaturated cut the exposure to 0.5–0.7 ms, which hid the glow LEDs that place the phone. The beam's LEDs may now saturate.
- **Results**, replaying all five takes:
  - Takes 2 and 3 give 118 and 67 fixes (were 119 and 68), none wrong.
  - Take 5 gives 32 fixes (was 34); the take was recorded at the old, too-short exposure.
  - The dim daylight take still gives none: that needs the boost, which a replay cannot add.
  - The frame-orientation, gyro-lead and exposure changes only show on the phone.

### 6.37 Play Page: Own Settings per Animation, Always-Live Preview, Wrap-Around Strip (2026-12-11)

- **Each animation keeps its own settings.** `PlaybackState.paramsById` holds an `AnimationParams` per animation id; `params` is the selected one's. Changing the speed of one animation no longer changes the others. The settings are saved to `files/animation_settings.json` (`AnimationSettingsStore`), 0.4 s after the last change, and read back at start.
- **Only the settings an animation uses are shown.** Every animation now lists its parameters explicitly (no shared default list). Density was dropped from Rainbow Plane, Expanding Spheres, Plasma and Radar, and the palette from Fire (it always uses the fire colors); Fire's density is labeled "Flame Height". `AnimationParametersTest` renders each animation at two settings of every parameter and fails if a listed one changes nothing or an unlisted one changes something. It found that Snowdrift's restart kept the emission remainder of the previous run; `start()` now resets it.
- **The 3D view always animates; Play only sends to the tree.** The render loop runs while the Play page is on screen (`setPreviewVisible`, from a `LifecycleStartEffect`) or while playing. Frames go to WLED (and into `SentFrames`, for the flashlight tracker) only while playing. `play()` needs a connected controller, and the button is disabled without one (it stays enabled to stop if the connection drops while playing). Stop no longer resets the animation clock. A lock without a connected controller says so instead of starting. The status line at the top of the page (tree name, "Ready: <controller>", FPS) is gone.
- **The strip wraps around.** The pager holds 2,000 copies of the list and starts in the middle. The dots are bigger (8 dp, 11 dp for the current one, in 22 × 28 dp touch targets). Tapping a dot swings straight to that animation: the neighboring page shows the target while it slides in, then the pager jumps, without a visible change, to the target's own page. The animations in between are never selected, so the tree does not flash through them.
- **Tests**: under Robolectric the always-running preview keeps the main looper busy, so the Compose tests idle it (`ShadowLooper.idleMainLooper()`) while waiting on view-model state.

### 6.38a Passive Localization: Walking Around the Tree, No Glow Boost After the First Fix (2026-12-12)

The third phone test (two takes, CPU and GPU scorer) found the viewer's position well, and the gyro-led beam felt right. Two problems remained. The glow boost made the whole tree bright and hid the beam: it rose before the first fix, and again whenever tracking was lost, and once found it stayed at half that level. And tracking was lost soon after the viewer walked up to or around the tree.

- **Why tracking was lost while walking**:
  - The failing frames were clean: 150–290 spots, almost all LEDs, little blur.
  - Re-running the search on them with the sensor's orientation turned a few degrees showed that the sensor's tilt was 2–4° off. Most frames then gave fixes with 110–170 inliers, where the sensor's own reading gave none.
  - Walking accelerations disturb the rotation sensor's gravity estimate. Its readings also lag the camera by about 25 ms: fitting the tilt error against the turn rate gives 20–30 ms in both takes. The refined (6-DoF) poses show this error.
  - Every search holds the tilt at the sensor's: the Hough vote uses each spot's elevation, and polishing only varies position and heading. At 3° off, the spots are about 25 px from where the LEDs should project.
  - The narrow ±6° heading window of 6.36 also hurt: the Hough scores a cell against its heading neighbors, and in a 9-bin window those are too few. It was removed.
- **Tilt correction** (`PassiveLocalizer.Fix.tilt`, `PassiveTracker.tiltAt`):
  - Each fix reports how far the sensor's tilt was off: a horizontal rotation C in the sensor's world frame, with the camera's axes at `C · axes(rot)`.
  - The tracker blends it in, half-way per fix, capped at 8°. It fades with a 3 s time constant once fixes stop.
  - The next frame's tracking and searches use the corrected axes. This halves the tilt residual of later fixes: the pitch component's median absolute error falls from 1.5–1.8° to about 1.0°.
  - The beam uses the same correction (`FlashlightPose.setTilt`, eased like position and heading).
- **Pitch retries**:
  - When a frame with at least 30 spots finds nothing, tracking and the search near the last fix are tried again with the pitch 3° up and 3° down.
  - Full searches take turns at 0°, +3° and −3°, one per frame, so a search costs no more per frame.
  - A fix found at a turned pitch must explain at least 25% of the spots in the tree outline. More tries give wrong poses more chances; replays showed one weak (22%) wrong fix without this rule.
- **Tracking**: it now refines the three best distinct cells of the polish grid around the last fix, not just the best one. With the whole tree lit, the first round's wide gate can favor a wrong cell 10–15 cm off.
- **Rotation timing**: the frame's rotation is now read 25 ms after mid-exposure (`ROT_DELAY_NS`), to match the fit above.
- **Glow boost**: it rises only until the first fix (after 1 s, at 0.4/s) and drops to nothing within half a second of it. After that the glow stays at the user's level, even when tracking is lost.
- **Results**, replaying all takes:
  - Take 2 (091135): 118 → 132 fixes, 119 of 127 pseudo-truth frames, none wrong.
  - Takes 194042 and 194117: 79 → 81 and 94 → 98 fixes.
  - Take 3 (091314): 66 fixes (was 67).
  - Trying all three pitches on every failing frame did better in replays (144, 86, 100), at three times the cost per frame. The replay cannot credit taking turns: in the app a cheaper frame means the next one comes sooner, so both make the same number of tries per second, and taking turns has less lag.
- **Tools**: `PL_TILT=1` prints each fix's tilt residual. `PL_TILTSCAN=1` re-runs failed frames with the tilt turned ±2° and ±4°. The replay also reports wall time per frame.

### 6.39 Play Page View: Boosted Brightness, Projection Faces the View's Camera, GIF Picker (2026-12-12)

- **The 3D view is rendered separately from the tree.** While the Play page shows, the loop renders the frame for the screen with `LedAnimation.renderPreview`, and renders the tree's frame with `render` only while playing. The tree's frame uses the settings exactly as set.
- **Brightness in the view.** The view ignores the Brightness slider (it renders at full brightness) and then applies `PreviewBoost`: each LED keeps its hue while its brightest channel is lifted to `255 · (m/255)^0.45`, so a faint ribbon or twinkle shows clearly and full-on LEDs stay as they are. In the diorama, unlit bulbs are now a floor that light adds to (it used to be a per-channel maximum, which hid dim colors), and lit LEDs get a glow and a bright core drawn over the front of the cone, as real lights shine through foliage. The stills of the pages beside the live one go through the same path (`PlaybackController.previewStill`).
- **The projected GIF faces the view's camera on the phone.** `ProjectionAnimation.renderPreview` projects the picture for the diorama's fixed camera (`TreeDiorama.cameraEye`: 7 m out at the diorama's bearing, looking 0.3 rad down at the tree's middle), so the screen shows the picture the right way round. The tree still shows it for the locked viewer, so the two differ, as intended.
- **Per-animation defaults.** `LedAnimation.defaults` gives the settings an animation starts with. Volumetric Plasma now starts at speed 2.0 and scale 0.7, as tuned on the phone (2026-12-11).
- **GIF picker in the parameters.** The projection's first parameter (`ParamKind.GIF`) shows the built-in Santa, up to 8 recently picked GIFs (newest first) and a + that opens the phone's file picker. `GifLibrary` keeps them in `files/gifs` (`<sha1>.gif` and `index.json` with the order and the choice), so the choice survives restarts; picking one again moves it to the front. The "Choose GIF" button on the page is gone; Lock view stays there.

### 6.38b Passive Localization: Beam Drift After Pointing, and Losing the Tree Close Up (2026-12-12)

The fourth phone test (narrow beam) found the tree quickly with no visible glow boost. Two problems remained. After the phone was pointed somewhere, the beam would shift, then drift to a new place over the next second or two. And close to the tree, especially while walking, tracking was lost and did not come back until the viewer stepped back.

- **Measuring the drift**: the recording holds the LED colors sent, so the beam's real position can be compared with where each frame's own fix says the camera points (`tools/beamcheck2.py`, scratch).
  - While the phone was held still after a move, the beam was 6–14° off, mostly vertically, and crept back over 0.8–1.4 s. The rotation sensor itself was within about 1° of the camera then.
  - So the error came from the correction:
    - weak fixes right after re-finding the tree put the eye 10–35 cm too low;
    - the tracker blended new fixes in slowly (half the position, a quarter of the heading, per fix);
    - `FlashlightPose` then eased that in over another 0.25 s.
  - The replay now scores this too. It compares the beam the state before each fix would give with that fix's camera axis (overall, and while the phone turns slower than 5°/s), and reports how far each update moves the beam.
  - Tried: more smoothing, and turn-rate-gated blending. Both made the error worse. The state lagging behind real changes costs more than the fixes' noise. Less smoothing is better.
- **Changes**:
  - The tracker blends 0.7 of each fix's position (was 0.5), 0.5 of its heading (was 0.25) and 0.7 of its tilt (was 0.5).
  - `FlashlightPose` eases fixes in over 0.1 s (was 0.25).
  - A fix from the search near the last fix, like one from a pitch retry, must explain 30% of the spots in the tree outline. Weak near-search fixes caused the low-eye starts, and two wrong fixes in replays.
  - On the latest take this cuts the still-phone beam error from p90 2.6° to 1.8°, and overall from 4.2° to 3.3°.
- **Close up**:
  - The search did not consider eye positions closer than 0.7 m to the trunk axis, and rejected fixes closer than 0.8 m. Both are now 0.4 m and 0.35 m. Some close-up frames now get fixes.
  - The rest showed only 60–100 faint glow spots: the beam pointed elsewhere (at the stale pose), and the exposure controller held ISO 1176 for 8 s.
  - After a second without a fix, the exposure now aims for a brighter typical spot (120 instead of 70) and adjusts every 250 ms.
  - The glow boost comes back after 2.5 s without a fix, but only to half strength, and goes within half a second of the next fix. By then the beam points at the wrong place anyway; before the first fix it still rises to full.
- **Results**: no wrong fixes on any of the six takes. The fix counts are 65 (take 3), 133 (take 2), 82, 99 and 183 (latest take, was 182).
- **Tools**: `PL_CFG=blend=…,yawBlend=…,tiltBlend=…,tiltFadeSec=…` overrides tracker settings in replays. `PL_BEAMLOG=1` prints the beam error per frame.

### 6.40 Passive Localization: Tilt Retries, Visible-Side Voting, Cone-Based Distance Limit, Smooth Glow Boost (2026-12-12)

- **Take analyzed**: one 91 s take (534 frames) of walking up to and around the tree. The tracker lost the tree for 6–13 s at a time, always within about 1 m of the trunk. Each loss brought the glow boost on, sometimes while the beam (held by the rotation sensor) still looked right.
- **Why close-up searches failed**:
  - The frames were fine: they had 150–330 spots. Searching them again with the sensor's tilt changed by 2° found most of them with 3–4 times the matches.
  - Feeding a known-good frame a sensor 1.1° off still put the right Hough cell first. The polish (azimuth, distance, height and heading, with the tilt held) then moved the eye to make up for the tilt. The 6-DoF refinement's gates held it there: the wrong match set agrees with itself.
  - Walking throws the sensor's gravity off by 2–4°, so close up this was the main cause of losses.
- **Tilt retry**:
  - When no candidate passes, the best polished cell is polished and refined again from 8 tilts 2° off the sensor's (`finishTilts`, `finishTiltDeg`, `tiltSeeds`). This costs about 12k extra pose scores, and only on failed searches.
  - A fix found this way ("…, tilted") must explain 30% of the spots in the tree outline, like the pitch retries.
  - Refining from tilted axes alone, without a new polish, did not help, and neither did wider refinement gates.
  - The pitch retries of the full search stay: dropping them cost fixes.
- **Bright voters only with real contrast**:
  - With the glow boosted, the beam is only about 4.6 times as bright as the glow (14 times normally). The camera's brightest 100 spots are then mostly glow LEDs, and voting with only the beam's LEDs failed.
  - The beam's LEDs now vote alone only when they are at least 8 times the median of the other lit LEDs (`minBrightRatio`).
- **Voting from the visible side**:
  - In the Hough search an LED votes for an eye only if it is not more than 5 cm behind the trunk as seen from there (`houghBackM`). Most far-side LEDs are hidden by the branches.
  - This also makes the search faster.
- **Skipping eyes the tree would look too small from**:
  - Distances from which the whole tree (radius and height from the map) would span less than the spots do (their middle 80%, plus 4°) are not searched (`houghSpanMarginDeg`).
  - This removed false peaks 3–5 m out when the tree filled the view.
- **Outer LEDs only (tested, not adopted)**:
  - Letting only LEDs at least half (or 0.35) of the tree's radius out vote helped the far takes and cost the close ones.
  - The fix totals over the 7 takes were within noise. It is left in as `houghInnerFrac`, off.
- **Distance limit from the tree's shape**:
  - `TreeCone` takes the radius that 90% of the LEDs lie within, per eighth of the tree's height.
  - The eye must be at least that radius less 5 cm from the trunk axis at its own height, and at least 0.1 m (was a flat 0.35 m). The Hough search starts at 0.2 m (was 0.4 m) and skips heights inside the cone.
  - Holding the phone at arm level beside the tree, inside the bottom's radius, is now allowed.
- **Glow boost**:
  - Processed frames come as seldom as once a second while the tracker searches. The boost was updated only on processed frames, so it rose in visible steps of up to 0.3.
  - `FlashlightAnimation.findBoost` is now the `GlowBoost` itself. Every LED frame reads `levelAt(now)`, which carries the ramp on between camera frames.
  - After the first fix it waits 3 s (was 2.5 s) and rises at 0.15/s (was 0.4/s) to half strength. It falls at 1/s (was 2/s).
- **Camera gain**:
  - In this take the controller was already at the 8 ms blur cap with ISO 800–3200 most of the time, and at ISO 3200 it still placed 83% of frames.
  - The failed frames had plenty of spots, so more gain, longer exposures or alternating short and long exposures would not have helped them. Not pursued.
- **Results**:
  - Fixes over seven takes rose from 1002 to 1061, with no wrong fixes (truth takes: 71/72 and 124/140 good, rest unverified).
  - On the new take: 429 fixes (was 410), the longest loss down from 12.8 s to about 7 s, and replay wall time 30 ms a frame (was 25).
  - Beam error while still: median 0.3°, p90 about 1.5°. Larger beam moves come after 0.5–1.5 s without a fix (median 4.6°), and from moving close up: the IMU gives no translation.
- **Tools**: `PL_LOC=finishTilts=…,houghBackM=…,houghInnerFrac=…,…` overrides localizer settings in replays. `PL_ROTERR=x,y` adds a sensor tilt error (degrees) to every frame. `PL_CFG` also takes `minBright`, `brightShare`, `minBrightRatio` and `cycle`.

### 6.41 Passive Localization: The Search Ran on the Small Cores; GPU Batches; Gamma-Even Glow Boost (2026-12-12)

- **Takes**: two short takes (42 s with the GPU scorer, 28 s without) walking up to the tree. There was less drift. The glow fade-in was gentler but still jumped at the start. Tracking was often lost close up.
- **The search was 5 times slower in the app than it can be on the phone**:
  - Searches took 650–670 ms (median) in the app, with the GPU scorer or without, and up to 1.6 s. Losses close up therefore got only 3–5 attempts each, every one on a frame already old.
  - Replaying the same take on the phone with `app_process` gave 136 ms per search. Pinned to the small cores (`taskset 0f`) it gave about 600 ms a frame; on the middle or big cores, 90 ms.
  - So the app's localizer thread ran mostly on the small cores. The scheduler sees a thread that works in bursts.
  - The thread now runs at display priority and reports each frame's time to a performance hint session (Android 12+, 30 ms target, not power-efficient). This is the documented way to get bursty latency-bound work onto the fast cores. It still needs checking in the app: the next take's `ms` column should drop towards 150 ms.
- **The GPU scorer was hardly used**:
  - `HybridPoseScorer` sends only batches of 4,000+ poses to the GPU, but the polish scored about 375 poses per call (one seed, one round).
  - Polishing now scores all seeds that share a gate in one batch per round (results unchanged), and the GPU threshold is 2,000.
  - With a GPU scorer (`PoseScorer.parallel`), the tilt retry polishes the best 4 cells from two rings of tilts (2° and 4°, `wideTiltRings`, `wideTiltSeeds`).
  - In replays, CPU searches made to act this way placed 1176 frames over nine takes, against 1162. One fix was a little off (091135), and the CPU time doubled; on the GPU the scoring is about 7 times cheaper.
  - CPU searches keep the single 2° ring.
- **Close-up frames**:
  - In the failed close-up frames, the camera saw 100–280 spots, mostly glow LEDs. When the beam has fewer than 30 LEDs, or is not 8 times brighter than the glow, all lit LEDs vote, so glow visibility is not the limit.
  - Most of these frames are found when the sensor's tilt is tried 2–4° off (`PL_TILTSCAN`). Tilting the whole search (Hough included) over a 5×5 grid is 25 searches: too much for the CPU.
- **Where an open search's time goes on the phone**: in the bench, about 370 of 450 ms is the Hough vote on the CPU, and 60–110 ms is pose scoring.
  - A brute-force search over every pose is out of reach even on the GPU. 2 cm and 0.3° steps over a 5 m circle, 2 m of height, every heading and ±3° of tilt is about 10^13 poses of 600 LEDs.
  - The Hough vote, though, is one independent accumulator per (azimuth, distance) cell, a good fit for a compute shader. Moving it to the GPU is the next step for searching every frame and over several tilts.
- **Glow boost**: LEDs are linear, so a straight blend took a dim channel (red at 4) to 9 within the first 5% of the boost, which looks like a jump. Each channel now blends in gamma-encoded values (γ 2.2).
- **Tools**: `PL_WIDE=1` makes replays search as with the GPU scorer. On the phone: `adb push` the debug APK and a recording to `/data/local/tmp`, then `CLASSPATH=/data/local/tmp/app-debug.apk app_process / com.x3dled.core.cli.FlashlightReplayMain /data/local/tmp/<rec> --out /data/local/tmp/o.csv` (prefix `taskset <mask>` to pin cores).

### 6.42 Passive Localization: Hough Vote on the GPU, Spinning on GPU Fences, Rotation Timing, Glow Fixes (2026-12-12)

- **Take** (49 s, GPU scorer): there was still drift, most of all from far away. Tracking was lost close up while walking from one side of the tree to the other. The glow was smoother but still stepped.
  - In the app, searches took a median of 567 ms (p90 1.1 s), against 650 ms before 6.41. Tracking frames took 21 ms.
- **Hough vote on the GPU** (`HoughVoter`, `HoughJob`, `HoughResult` in `Hough.kt`; `GlPoseScorer.vote`):
  - The vote moved out of the localizer into a voter. `CpuHoughVoter` is the old code, unchanged. `PoseScorer.hough` gives a device's voter.
  - The compute shader runs one work group per (azimuth, distance) cell, with the (height, heading) accumulator in shared memory as 16-bit counters. It handles up to 320 LEDs and falls back to the CPU otherwise.
  - It tries every spot–LED pair, even with a heading window. Picking out each LED's spots first, as the CPU does (binary searches and a prefix sum per cell), made it slower: the pairs outside the window are cheap to drop.
  - Votes per row are summed after voting, not counted with a second atomic per pair.
  - Compared with the CPU on the take (`HoughBench --check`), scores differ by more than 1 in 0.5% of cells, and the best bin differs in 3.6%. The causes are floats and ties. Fixes are the same.
  - Warm, on the phone: an open vote over 960 cells takes 18–20 ms (one CPU thread: 125 ms). A full search inside a heading window takes 5–9 ms (CPU: 17 ms). Small local votes (170 cells) take about 3 ms either way, which is the GPU's fixed cost.
- **Blocking on the GPU slowed the CPU work several times over**:
  - The GPU path's searches took 290 ms on the phone, against 144 ms for the CPU path. Code that does not touch the GPU ran 6–8 times slower in the GPU run: the median-seed hypotheses took 36 ms against 4.6 ms, and refinement 21 ms against 3.4 ms.
  - The cause: a thread that sleeps in the driver waiting for the GPU looks idle, so the CPU governor clocks it down.
  - `GlPoseScorer` now polls a fence (`glClientWaitSync` with zero timeout) instead of blocking. Searches on the phone dropped to 78–84 ms (median; p90 about 125 ms). The CPU path takes 144–200 ms. Mean time per frame went from 49 ms (CPU) to 20 ms.
  - With polling, small batches pay off too: `HybridPoseScorer` sends batches of 300 poses or more to the GPU (was 2,000). Tracking frames on the phone took 8 ms, against 11 ms.
- **Per-pose gates** (`PoseScorer.score(..., gates)`):
  - Each label now also carries the cell's distance to its spot (`PoseScorer.label`, `distCode`).
  - The polish scores all its seeds in one batch per round, each pose with its own seed's gate, on a label map built for the widest gate. A cell's nearest spot does not depend on the gate, so this matches separate maps up to rounding of the distance codes.
  - Close up, where every seed had its own gate, the polish used to make one 375-pose call per seed.
- **Median-seed hypotheses**: these used 1,080 sorts and 170,000 library `atan2`/`hypot` calls per search. They now use `fastAtan2`, `sqrt` and selection (`quantiles`, tested against sorting).
- **Far-away drift was mostly the camera-to-sensor timing**:
  - Beam logs (`PL_BEAMLOG`, now also showing the error across the view, distance, height and turn rate) show the beam agreeing with each fix to 0.3° while the phone is still.
  - After each turn, though, the fixes' heading offset and tilt correction jumped by 2–5° and then eased back over about a second. That is the "shift, then drift".
  - The offset tracks the turn rate, the sign of a timing error. `PL_ROTSHIFT=<ms>` replays with each frame's rotation moved in time, interpolated between frames.
  - Moving it 60 ms earlier made consecutive fixes steadier on every take:
    - Take 220607: heading steps p90 went from 1.58° to 0.84°, and tilt from 1.47° to 1.03°.
    - Median beam error went from 1.64° to 1.14° (091135), 1.98° to 1.32° (194117), and 3.56° to 2.05° (091314).
    - Fixes over the ten takes: 1405 against 1372.
    - Take 220607 found the tree again 5 s sooner after walking round it.
  - `ROT_DELAY_NS` goes from +25 ms to −35 ms. The 6.38a fit, made against the turn rate, likely had the sign the wrong way round.
  - Lowering a fix's weight while the phone turns (tested: `1/(1 + (turn/30°/s)²)`) made the beam worse (p90 up 0.2–0.6°): it lags real moves. Not kept.
- **Lost while walking round the tree**: in the take, only 8 frames were processed over the 6 s walk, because each search took up to 1.7 s. Neither tracking nor a near search can follow the phone across such gaps. The faster GPU path is the fix. Tracking already registers each frame against the LEDs from the last pose and the sensor's rotation, so it is the frame-to-frame camera motion. Carrying LED identities from frame to frame is the next step if the next take still loses track or jumps.
- **Glow**:
  - **Drop on a fix**: the boost was updated with the frame's time. A search can take most of a second, and the drawn glow kept rising meanwhile, so a fix set it back to the frame's level, which is a visible drop. It is now updated at `System.nanoTime()`.
  - **Steps**: each LED now rounds at its own fixed threshold (`FlashlightAnimation.dither`, a golden-ratio sequence). As the glow rises, LEDs step up one by one, scattered over the tree, instead of all together. A dim channel's single step is large: 4 to 5 is a quarter brighter. No LED flickers.
- **Replays**: with the CPU scorer and the recorded rotations, fixes over the ten takes were 1372 against 1382 (within run-to-run noise). None was a wrong truth frame. Core tests pass.
- **Tools**: `HoughBench` (debug APK) replays on the phone with the GPU scorer and voter: `CLASSPATH=/data/local/tmp/app-debug.apk app_process / com.x3dled.app.bench.HoughBench <rec> [--check] [--min-big N]`. After the replay it times the last vote against the CPU. `PL_DEBUG` prints per-stage times, including the vote. Replays print the steps between consecutive raw fixes.

### 6.43 Flashlight2: Tracking Every Frame From Known LEDs (2026-12-14)

- **Why**: the original Flashlight searches on most frames it processes (Hough vote, polish, refine: about 80 ms on the phone with the GPU) and takes 30 fps luma frames through an uncalibrated pinhole. Between searches the beam rides on the rotation sensor, so position and heading are corrected only a few times a second. Once the phone has been found, though, the next frame's LEDs are where the last pose and the gyro put them. A new animation, **Flashlight 2** (`Flashlight2Animation`, `Flashlight2Tracker`), tracks every frame instead, so the two can be compared in the app. If it holds up on the phone it replaces Flashlight.
- **Camera and GPU front end** (`SpotGlPipeline`, `ScanCamera`):
  - The scan's camera at 60 fps: a 4:3 size near 1440x1080 when the phone streams it at that rate, else 1920x1080. Manual exposure as Flashlight's (median spot between 70 and 200, at most 8 ms, then ISO; `ScanCamera.setExposure`).
  - On the GPU: OES -> RGBA, half-resolution max(R, G, B), binomial blur, SpotFinder's round-dot test (both Hessian eigenvalues, roundness, isolation), local maxima, each with its peak and halo color (as the scan's detector). The CPU keeps the strong ones (`ColorSpotFinder.select`). `ColorSpotFinder` is the CPU reference, used by tests, replays and the simulator.
  - Results are read when the GPU's fence has signaled, polled every 2 ms; the pipeline never waits on the GPU (6.42).
  - Each frame is undistorted with the lens calibration the camera reports for it (the focal length breathes with focus), and timed at mid-exposure of the middle row. The rotation is read as Flashlight does (35 ms earlier, 6.42), interpolated between sensor readings.
- **Tracking** (`IdentityTracker`, `Flashlight2Engine`), every frame:
  1. Predict the pose from the last fix, its velocity and the sensor's rotation turned by the measured correction (sensor world to tree, which absorbs the heading offset and tilt error).
  2. Project the LEDs that were lit while the frame was exposed (`LitInfo`, from the sent frames and the latency).
  3. Pair spots with LEDs. A spot keeps its LED from frame to frame (the scan's `BlobTracker` tracks) while that LED projects near it. Each LED's last residual (observed minus projected; mostly the map's error) is added to its prediction. Other spots pair with a clearly nearest LED, of the right color once the color gate is on. An uncertain prediction (just after a search, a fast turn) is first corrected by a vote over spot-LED offsets (a shift of the whole picture).
  4. Refine all six degrees of freedom (Gauss-Newton, three rounds with shrinking gates), then accept: enough inliers, 15% of the spots inside the tree's outline (25% rejected good frames in cluttered parts of the scan take: 5333 -> 5536 fixes, still none wrong), well over chance, and close to the prediction.
  - Lost for 5 frames (or 0.3 s): Flashlight's search runs on its own thread (`ThreadSearchRunner`, GPU scorer with the GPU switch) on the undistorted spots, and tracking resumes from its result.
- **Rolling shutter**: rows are read about 15-18 ms apart. Each lit LED's image velocity comes from the predicted motion (the gyro's turn rate, the tracker's velocity), and each spot is moved back to mid-frame by its row's time offset before refining. The simulator with rolling-shutter geometry at a 30 ms skew: eye error 1.3 -> 0.6 cm and gross misidentifications 1575 -> 358 (fast turns); 0.7 -> 0.4 cm close up.
- **Color gate** (`ColorGate`): learns a 3x3 map from sent colors to the camera's (linear light) from confirmed pairs, and rejects pairings more than 0.09 apart in rg chromaticity once it keeps 92% of confirmed pairs.
- **Latency** (`LatencyEstimator`): each identified LED's change in spot brightness between consecutive frames, against the change in what it was sent at candidate latencies (0-150 ms), with what all LEDs share (exposure, the phone moving) taken out by the median of the unchanged ones. Only LEDs whose sent level changed at some candidates and not at others count. The default (35 ms) holds unless another candidate correlates clearly better.
  - Correlating brightness across LEDs within a frame (the first version) favored long latencies: a spot's brightness depends on its distance and saturates in the beam, and while the beam moves slowly the LEDs lit now were also lit long ago.
  - The beam's lead is the estimated latency plus 15 ms, for the rotation and the position (`BeamFilter` carries the fix along its velocity). Walking in the simulator: beam miss 2.1 -> 0.7 degrees.
- **Simulator** (`FlashSim`, `runFlashlight2Sim`): the real tree map, a Pixel-like lens, rolling-shutter geometry, latency jitter, a sensor with heading offset, tilt error and lag, color crosstalk, occlusion, clutter and flicker, auto-exposure, saturation; the beam is rendered by the real animation and fed back. Five motion scenarios. The original runs in it too, at its phone timings (30 fps, 8 ms tracking, 80 ms searches), and fixes of both reach the beam only after their processing time.
  - A bug made earlier simulator runs show the tree as sent 1.035 s before (a time-base offset), not 35 ms. Tracking still worked because the glow lights every LED, but latency, color and lit-LED results before the fix were meaningless.
  - Results (20 s each, Flashlight -> Flashlight2): fixes per second 28-30 -> 54-60; beam miss median mixed 1.40 -> 1.03 degrees, wave 0.54 -> 0.47, walk 3.60 -> 0.72, close 1.62 -> 0.94, fast 1.40 -> 1.42; eye error 1.1-2.5 cm -> 0.3-0.7 cm; no wrong fixes in either.
- **Real camera data** (`runFlashlight2Scan`: scan take 105600, its spots, rotation sensor, per-frame intrinsics and sent frames; truth from the scan's keyframes registered to the map by PnP):
  - With 5 mm of noise added to the map, over the whole take (114 s, 60 fps): Flashlight fixed 2140 frames (19 a second, at its 30 fps and phone timings) and 357 of 708 truth keyframes, eye error median 1.6 cm (p90 2.6). Flashlight2 fixed 5536 frames (48 a second) and 655 keyframes, eye error 0.5 cm (p90 1.0). Neither made a wrong fix.
  - Flashlight2 with 30% of the spots dropped, 40 false spots per frame and 3 degrees of tilt error: 3865 fixes, 0.6 cm, none wrong. At 30 fps: 70% of frames, 0.5 cm.
  - Most rejections are frames with the tree out of view or crowded with other spots (the end of the take has 500-600 spots a frame); the LEDs blink the color code there, so a third of them are dark in any frame, harder than the flashlight's glow.
  - Rotation timing: read at the first row's mid-exposure, the take fixed 5333 frames; 15 ms earlier 5269, 15 ms later 5166, 35 ms earlier (Flashlight's 6.42 setting) 5124. Flashlight2 uses no shift with the scan's camera; Flashlight keeps its own.
  - Desktop time per frame: 1.5-2 ms (simulator: 2-5 ms with more spots).
- **Tools**: `runFlashlight2Sim <tree.json> [--scenario all] [--both] ...`, `runFlashlight2Scan <take> [dump.json] [--map-err m] [--drop p] [--clutter n] [--every k] [--tilt deg] [--old]`, and `runFlashlight2Replay <rec2_dir>` for recordings made with the Record switch on the phone (`files/flashlight/rec2_*`: spots, rotations, intrinsics, sent frames, outcomes).
- **Not yet run on the phone**: the GPU pipeline, camera size choice, timing and exposure control are compile-checked only.

### 6.44 One Phone Tracker for Every Animation; Depth Slice; the GIF Follows the Phone (2026-12-14)

- **Why**: Flashlight 2's tracking (6.43) needs only the tree map, the camera's spots, the rotation sensor and what the tree was sent, so it works for any picture, not just the beam. Other animations (the projected GIF, new interactive ones) want the phone's pose too. The tracker is now shared; the original Flashlight keeps its own tracker, unchanged, for comparison.
- **Renames**: core package `flashlight2` -> `phonetrack`; `Flashlight2Engine` -> `TrackingEngine`, `Flashlight2Recording` -> `TrackingRecording`, `BeamFilter` -> `PoseFilter`; app `Flashlight2Tracker` -> `PhoneTracker`; tools `runTrackSim`, `runTrackScan`, `runTrackReplay`; phone recordings `files/flashlight/track_*`. `Flashlight2Animation` keeps its name until it replaces Flashlight.
- **The pose** (`PhonePose`, `PhoneTracking`): `PoseFilter` now gives the whole pose, not just the beam: the eye, the device-to-tree rotation (view, up and right directions), the velocity and the time since the last fix, led by the measured latency (+15 ms) as the beam was. `PhoneTracker` publishes it to `PhoneTracking` at sensor rate, with its state (off, searching, tracking, holding). Animations read it while rendering.
- **Which animations**: `LedAnimation.usesPhonePose`. `PlaybackController` runs `PhoneTracker` while such an animation plays (Flashlight 2, Depth Slice, Projected GIF), and keeps it running, with its fix, when switching between two of them. A lock (`startLock`) is allowed for all of them and pins the tracker.
- **Keeping the tree visible** (`TrackingVisibility`): the tracker needs a dozen or more lit LEDs in view, and a dark GIF frame or a thin slice can leave too few. Each animation owns one with its own `Policy` and decides how to use it:
  - a floor every chosen LED keeps while the tracker runs, optionally only when the picture lights fewer than `minLit` LEDs (eased in and out);
  - a find glow that rises while the tracker cannot find the tree (the `GlowBoost` ramp, its timings per animation) and falls after a fix;
  - on all LEDs or a scattered `share`; `MAX` or `ADD` blend; scaled by brightness or not;
  - per LED, a `weight` (keep the glow off parts of the picture) and a `tint` (the glow's color).
  - `level()` gives the ramp alone for an animation that draws its own glow. Nothing happens while no tracker runs, so the 3D view and stills are untouched.
  - Flashlight 2: the ramp alone, raising its background glow as before. GIF: below 60 lit LEDs, a third of the LEDs keep a faint neutral glow (22), up to 70 while lost; bright frames are untouched. Depth Slice: below 80 lit LEDs, 60% of the LEDs outside the slice glow at 40 in the slice's colors, up to 90 while lost.
- **Depth Slice** (`DepthSliceAnimation`): a vertical slice of light square to where the phone points (its view direction flattened, turning towards the trunk as the phone tips up or down). Touching and holding the tree on the Play page (`TouchAnimation`, `PlaybackController.setTouch`) starts the slice in front of the tree and pushes it away at the set speed; letting go leaves it there. A swipe counts as letting go. It stays at its depth from the trunk as the user walks round. Parameters: brightness, thickness (3-60 cm), slide speed (5-150 cm/s), palette (color by height and depth), background glow. Without a tracker it sweeps by itself so it previews.
- **Projected GIF**: the eye follows the phone while the tracker has it and stays where it was last seen when the phone is put down. Lock still works (and pins the tracker).
- **Color gate fix**: `ColorGate` decoded the sent color with gamma 2.2, but the LEDs are linear (6.41). Fitting one 3x3 map then fails for mixed hues. In the simulator under Depth Slice, the gate, learned on the slice's colors, rejected nearly every pairing after the phone turned away and back: 41-43 fixes a second against 54 for the flashlight, 5 s without a fix. The sent value is now taken as linear. Tracking also pairs by position alone if the gate leaves fewer than 6 pairs (a gate learned under other colors or white balance must not stop tracking). Flashlight-content and scan-take results are unchanged (scan take: 5536 fixes, 655 keyframes, 0.5 cm, none wrong).
- **Simulator** (`runTrackSim --content flashlight|slice|gif`): the tree shows Depth Slice (pushed through from the tracked view every 6 s, parked in between) or the projected GIF for the tracked eye, each with its visibility glow. 20 s per scenario: under every content, fixes per second 54.4 (mixed, which turns away from the tree), 59.3-59.6 (wave, walk, close, fast); eye error median 0.3-0.7 cm; no wrong fixes. The flashlight's own results are as in 6.43. `TrackSimTest` covers slice (mixed, close) and GIF (walk).
- **Not yet run on the phone**: everything on the phone side (camera, GPU, timing, touch) is compile-checked only; unit tests cover the pose, the visibility helper, Depth Slice's touch logic and the GIF following the pose.

### 6.45 Beam Games: Target Practice and Hide and Seek (2026-12-14)

- **Why**: the shared phone tracker (6.44) makes the phone a pointer into the tree. Two games use it as a flashlight.
- **Shared** (`BeamGame`): the beam as a cone (the flashlight's soft edge), the background glow raised by the animation's `TrackingVisibility` find ramp (as Flashlight 2), where the beam's axis meets the tree (the nearest LED within 10 cm of the axis, or the LED closest to the axis if it misses), targets placed on an LED with several LEDs around it, off the bottom and top of the tree and at least 45 cm from the last one, and a fixed-step clock (1/30 s steps, so a game plays the same however often it is drawn; a clock that runs backwards restarts it). Without a tracker each game's own beam plays it, so it previews in the 3D view.
- **Target Practice** (`TargetPracticeAnimation`): a glowing ball (palette color, a new hue each time) in a dimmed warm-white beam. With the ball's nearest part within the inner half of the beam it charges over the aim time, pulsing faster (0.5 to 6 Hz), deeper, brighter and whiter, swelling a little; off the beam it drains at half that rate. At full charge it bursts: a white flash and 44 sparks flying out with drag and a little fall, twinkling in the palette's colors for 1-2 s; a new ball fades in 0.7 s later. Parameters: brightness, beam width (default 12 degrees), target size (6-30 cm), aim time (0.5-6 s), palette.
- **Hide and Seek** (`HideAndSeekAnimation`): the hidden ball is drawn like the rest of the tree. The beam's color goes blue, cyan, green, yellow, orange, red by exp(-d / hint range), d the ball's distance from the beam's axis. A tap (`TouchAnimation.onTap`) sends a whitish shell (1.4 m/s, fading over 2 s) out from where the beam meets the tree; if the ball was in the beam at the tap, it flickers into view (white-violet, apart from every beam color) when the shell reaches it, then throbs; the beam dims to 55% while it shows. A tap while it shows fades it out over 1 s and hides it somewhere new (no shockwave). Parameters: brightness, beam width (default 15 degrees), target size, hint range (15-100 cm).
- **Taps** (`PlayScreen.pressAndHold`, `PlaybackController.tap`): a touch that lifts within the long-press time without moving is a tap, reported after the lift; a swipe is not. `TouchAnimation.onPress` and `onTap` both default to nothing.
- **Simulator** (`runTrackSim --content target|seek`; Hide and Seek taps every 4 s): 20 s per scenario, the same as the other contents: fixes per second 54.7 (mixed), 59.3-59.6 (wave, walk, close, fast); eye error median 0.3-0.7 cm; no wrong fixes.
- **Not yet run on the phone**: unit tests cover charging, draining, the burst and the next ball, the beam warming, a shockwave finding a ball in the beam and missing one outside it, hiding again, and both previews playing by themselves.

### 6.46 Trees Page: The Map Fills the Page; a Stage for the Tree (2026-12-15)

- **Why**: the page had more text than map, and the 3D view was a fixed 260 dp box with zoom, reset and grid buttons over it.
- **Layout**: the page no longer scrolls. The tree's card takes the rest of the height and its 3D view all the spare. Order: name and date, the strip, the legend, the view, the buttons. Gone: the missing-LED headline ("All 600 LEDs found", "N missing of ..."), the Rescan explanation and the "Active tree" line (the chip's check mark says it). The disabled Show button reads "Connect" (one line, so both buttons stay aligned).
- **`TreeMapView`** (Trees and scan result pages; replaces `Tree3DPreviewCanvas`'s status mode, which is now the Play page's view only):
  - The fit: the stage (base disc and the tree's top) fills the view at the default angle (96% of the width or 94% of the height).
  - A curved back wall: rings on the half cylinder on the far side of the tree from the camera, recomputed as the view turns, fading towards the cut edges.
  - A round base with a dial (ticks every 5 degrees, longer every 45 and 90) 7% of the tree's height below the lowest LED, fading out when the camera goes below it.
  - Stage and orbit are centered on the LEDs' centroid, not the trunk: the 2026-12-10 lab map's lower branches sit about 15 cm off its trunk estimate.
  - Dots glow (radial gradient); LEDs that were not measured glow more and get a dashed ring. Farther dots are up to 30% dimmer.
  - Touch: one finger orbits (after the touch slop), two fingers zoom about their centroid and pan, a double tap resets. No buttons.

### 6.47 Play Is Home: No Bottom Tabs (2026-12-15)

- **Why**: the app is used from the Play page; the bottom bar (Connect, Play, Trees) took space from the tree view for pages that are rarely needed.
- **Play**: the app opens on Play. Its top bar has the animation's name at the left as a subtle dropdown of every animation by name (picking one jumps to it like a dot), and two buttons at the right: the connection button (Wi-Fi icon, green when connected, including Demo Mode; gray otherwise) and the Trees button. The animation's name is no longer repeated on each panel; the panel keeps the description.
- **Connect**: a panel (dialog) over the current page, opened by the connection button from Play, Trees or the scan page's "connect" link. Its view model is scoped to the activity, so the inputs and discovered devices stay between openings. "Go to Trees" closes it and opens Trees.
- **Trees**: opens over Play, with a back arrow at the top left (the system back button does the same) and the connection button at the top right.

### 6.48 Connect Panel: One Device List (2026-12-15)

- **Why**: as a panel, Connect had no room for discovered controllers under the always-open manual address form.
- **List**: one "Devices" list of added and discovered controllers, most recently connected first (`WledDeviceStore`, `wled_devices.json`). A tap connects; the connected one is highlighted with a check. Each has a ... menu: Rename (empty goes back to the controller's own name); Delete for added controllers, Hide/Unhide for discovered ones ("Show hidden (n)" under the list). An added controller is shown by its address until it first connects, then by the name the controller reports.
- **Add controller**: at the end of the list, opens a dialog for host, HTTP and DDP ports; the controller joins the list. Demo Mode sits beside it.
- **Discovery**: runs for 15 s each time the panel opens and stops when it closes; the refresh icon beside "Devices" runs it again (a spinner while it listens; tap to stop). No more mDNS wording.
- **Status**: "Not connected" lost its outdated explanation.
- **Top bar**: on Play the connection button is now rightmost, after Trees, where it sits on the Trees page.

### 6.49 Play Page: Tree Locator Badge (2026-12-15)

- **Why**: nothing on the page said that an animation follows the phone with the camera, or whether the tracker had found the tree; the status line in the caption is small and wordy.
- **Badge** (`TreeLocatorBadge`): a glowing pill above the page dots on every animation that follows the phone (the original Flashlight and every `usesPhonePose` animation), with a camera icon and a status light. Amber "Searching... Point phone at tree" until the tracker has a fix in the last 2 s (`AimStatus.located`, only while playing), then green "Tree Located". The amber light pulses while the animation plays (the tracker is actually looking) and stays still before Play. It fades in and out as the strip moves to or from such an animation.
- **Caption**: unchanged; it still carries the details (distance, brightening, camera problems) and the debug Record and GPU chips.
- **Waiting to connect**: without a connected WLED controller the badge is gray and says "Waiting to connect..." (nothing can play, so nothing is searched for).
- **Glow during the fade**: the glow was drawn outside the badge's bounds, and a fade draws the badge into a layer the size of its bounds, so the glow was cut off until the fade ended and then snapped in. The badge now has a margin for its glow inside its own bounds.

### 6.50 Demo Mode Removed (2026-12-15)

- **Why**: a demo controller was only ever a stand-in for hardware, and the connect screen offered it beside real controllers.
- **Removed**: the "Demo Mode" button, `WledRepository.connectDemo`, the in-memory `DemoWledTransport` (moved to the test sources as `FakeWledTransport` for the tests that need a connected controller), and `WledDevice.isDemo`. Scan no longer checks for it.
- **Connect**: the connected card has Flash and a red Disconnect button; "Go to Trees" is gone (the Trees icon is still in the top bar).
- **No tree selected**: Play still runs on the built-in demo tree, but instead of the "Demo tree. Scan yours to see it lit." line, the Trees icon in the top right glows red and pulses until a tree is scanned or chosen.

### 6.51 Snowfall & Twinkle Removed; Snowdrift Moved Up (2026-12-15)

- **Removed**: the Snowfall & Twinkle animation (`SnowfallTwinkleAnimation`) and its row in `docs/ANIMATIONS.md`. Nothing else depended on it: the density, palette and brightness parameters and `writeScaledRgb` are still used by the other animations.
- **Order**: Snowdrift now comes straight after Volumetric Fire in `AnimationRegistry`, so on the Play page it sits sixth, after Rainbow Plane, Helix, Spheres, Plasma and Fire; the docs table follows the same order.
- **Tests**: the registry count is 15; the snowfall density test became `volumetricFireHasBrightBaseAndFadesWithHeight`, keeping only its fire half.
- **README**: the animation count and list no longer mention snowfall.

### 6.52 Beam Games: Preview Beam Sweeps Smoothly (2026-12-15)

- **Why**: with no tracker, the preview's own beam in Target Practice and Hide and Seek snapped to a new place after each round: Target Practice dropped from the burst ball straight onto its wander path, and Hide and Seek jumped to the newly hidden ball and again when its 9 s cycle restarted.
- **Beam**: the preview's beam point (`BeamGame.DemoBeam`) now follows its goal on a critically damped spring (5 rad/s, stepped on the games' 1/30 s clock), so any change of goal becomes a smooth sweep. The goal is as before (wander, then home in on the ball); Hide and Seek's goal also lets go of the ball after the hiding tap, before the ball moves.
- **Phone**: unchanged; with a tracker the beam is the phone's.
- **Test**: `thePreviewBeamSweepsSmoothlyBetweenTargets` renders both previews frame by frame for 30 s (Target Practice through at least 3 bursts) and checks the beam point never moves faster than 2 m/s; with the point snapped to its goal (the old behavior) it fails.

### 6.53 Demo Tree: Branched 600-LED Tree from a Coordinate List (2026-12-15)

- **Why**: the demo tree was a 500-LED conical spiral, which looks nothing like a real tree's LEDs; a tree's lights hang on branches.
- **Data**: the demo tree is now a coordinate list, `app/src/main/assets/demo_tree.csv` (one `x,y,z` row per LED in meters, z up, rows in LED order, `#` comments). It was generated once by a seeded generator (seed 42, 1.75 m tall): 34 LEDs up the trunk, then 566 LEDs on 63 branches in 9 tiers from the top down (4 to 9 branches a tier, tiers turned by the golden angle), each branch arching out and back within a cone 0.56 m in radius at the base and 0.06 m at the top, with small random jitter. The generator was not kept: the list is the source, and replacing the demo tree means replacing the file.
- **Loading**: `TreeProfileStore.buildDemoTreeProfile(csv)` reads the asset and normalizes it like a scan (`TreeNormalizer`: the 2nd-percentile LED sits at z = 0, so the lowest few are just below). All LEDs are MEASURED. The id is now `demo-tree` and the name "Demo Tree (600 LEDs)"; the demo is never saved, so the old id needs no migration.
- **Tests**: `demoTreeIsABranchedConeFromItsCoordinateList` checks 600 LEDs in order, a 1.75 m span, the trunk on the axis and a wide bottom with a narrow top. `PlayViewModelTest` takes the preview's size from the tree's LED count instead of 500.

### 6.54 Searches Score on the GPU; GPU Chip Removed (2026-12-15)

- **Why**: the debug "GPU" chip on the Play page (6.34) switched the trackers' searches to the GPU scorer, to compare it with the CPU in the app. With fence polling (6.42) the GPU path made searches about twice as fast on the Pixel 8a (78–84 ms median against 144–200 ms), yet the CPU stayed the default.
- **Change**: both the original Flashlight's tracker (`FlashlightTracker`) and the shared `PhoneTracker` now always search with `HybridPoseScorer` (GPU pose scoring for batches of 300+, the GPU Hough vote, the wider tilt retry), made on the search's thread on first use. If `GlPoseScorer.create()` fails they fall back to `CpuPoseScorer` on one thread.
  - Every-frame tracking in `PhoneTracker` is unchanged; only its search after a loss (or at the start) uses the scorer.
  - `AimSource.setUseGpu`, `PlaybackController.setFlashlightGpu` and the `flashlightGpu` state are gone. Debug builds keep the Record chip and the line showing the time per frame and the scorer in use (`gpu+cpu x1`, or `cpu x1` after a fallback).
- **Not yet checked on the phone**: the phone tracker's search sharing the GPU with its spot pipeline (`SpotGlPipeline`) has not been measured. Tests and replays score on the CPU, so they are unaffected.

### 6.55 Long-Press the Locator Light to Record (2026-12-15)

- **Why**: the debug Record chip sits in the caption at the top; the tree locator badge at the bottom is where the eye already is while pointing the phone at the tree.
- **Gesture**: in debug builds, a long press on the status light at the right end of the `TreeLocatorBadge` toggles the same recording as the Record chip (`setFlashlightRecording`), with a haptic tick. The light turns red while recording is on and breathes while frames are actually being captured (`AimStatus.recording`). Accessibility services get it as a long-click action ("Record" / "Stop recording"). The Record chip is still there.
- **Other gestures**: only the 18 dp light takes touches; the rest of the pill still passes every touch through to the strip. The light's detector consumes nothing until the long press fires, so a swipe up that starts on it still opens the parameters, and a quick tap does nothing. Two side effects: a sideways swipe that starts exactly on the light does not change animation (siblings in Compose do not share touches), and holding the light in Depth Slice or Hide and Seek no longer counts as touching the tree. Once the long press fires, the rest of that touch is consumed so it cannot also end as a swipe.
- **Test**: `longPressingTheLocatorLightTogglesRecordingWithoutBlockingTheSwipeUp` (tap does nothing, long press on and off, swipe up from the light opens the parameters).

### 6.56 Play Page Tree: LED Light Adds, Never Darkens (2026-12-15)

- **Why**: in the Play page's diorama, dim LEDs showed as dark spots on the cone, walls and presents. Each lit LED's core was painted over the cone in its own color at 50–100% opacity, so a dim LED (say a fading radar trail, or the dark red top of the fire) put a near-black dot on top of everything; the unlit bulbs, a solid gray, were also darker than the floor, rug and wall trim behind them.
- **Change** (`Tree3DPreviewCanvas`, diorama only): bulbs and light are drawn with additive blending (`BlendMode.Plus`), so they can only brighten what is behind them. An unlit bulb is a faint gray glint added to the scene; a lit LED adds its glow (30% at 2.6× the bulb's size) and core, both its full-brightness hue scaled by its level, so the core adds exactly the LED's color. With nothing painted over, the depth sort is skipped in the diorama. The non-diorama view (unused) is unchanged.
- **Checked**: `PlayScreenshotTest` renders of Radar Sweep and Volumetric Fire before and after: the dark dots are gone, the sweep's beam still stands out from its trail. A square-root lift of dim levels was tried and dropped: it made the trail nearly as bright as the beam.

### 6.57 Clearer Descriptions for the Phone-Tracking Animations (2026-12-15)

- **Why**: the descriptions of the animations that follow the phone opened with instructions ("Point your phone at the tree…"), said "torch", and were followed by more text that repeated them: "Press play, then point the phone at the tree." before playing, a separate touch hint for Depth Slice and Hide and Seek, and the debug Record chip in the middle of it all.
- **Descriptions**: each now starts with a sentence on the idea, then, only where needed, how to play (Depth Slice, Target Practice, Hide and Seek). "Flashlight" replaces "torch"; nothing says to press Play or point the phone.
- **Removed**: the Record chip (recording is the long press on the tree locator light, 6.55); the pre-play "Press play…" line (the tracker status line now shows only while playing); `TouchAnimation.touchHint` and its caption line, now folded into the descriptions. The trackers' searching status reads "Looking for the tree..." instead of "Point the phone at the tree to find where you are."
- **Docs**: ANIMATIONS.md's "Adding an animation" says how to write a description.

### 6.58 Original Flashlight Removed; Flashlight 2 Is the Flashlight (2026-12-16)

- **Why**: on the phone, Flashlight 2 (the shared phone tracker, 6.43–6.45) works well, so the search-every-frame Flashlight it was built to replace (6.34–6.42) is no longer needed (DECISIONS.md P5).
- **Animation**: `FlashlightAnimation` is now the phone-tracker flashlight (what `Flashlight2Animation` was): id `flashlight`, name "Flashlight", `usesPhonePose`, its own `TrackingVisibility` glow; the beam drawing is unchanged. The "Flashlight 2" entry is gone (14 animations). Settings saved under the old `flashlight2` id are not carried over; the Flashlight starts from whatever was saved for the old Flashlight (the same three settings).
- **Removed**: the app's `FlashlightTracker` (its own camera, sensor and localizer threads); `FlashlightPose` (the beam's pose filter) and `TreeBlobDetector`; `FlashlightRecording` (the `rec_*` luma-frame recordings) and `runFlashlightReplay`; the debug `HoughBench` (it replayed `rec_*` recordings) with `HoughCheck`, and the localizer's replay-only `debugTruth`/`debugRanks`; `--old`/`--both` in `runTrackSim` and `--old` in `runTrackScan`; `PassiveTracker.process` (its own spot finding from a luma image), `csv` and the unused fields. `PlaybackController` has one tracker (`phoneTracker`); `AimSource`/`AimStatus` moved to their own file. `docs/ALGORITHM_FLASHLIGHT.md` is deleted.
- **Kept**: the search (`PassiveTracker`, `PassiveLocalizer`, Hough, pose scorers, `TreeCone`, `Pnp`), which the phone tracker runs when lost, and the lock sweep. The package `com.x3dled.core.flashlight` was merged into `com.x3dled.core.phonetrack` (with its tests and the `tree-dec10.json` test resource). ALGORITHM_PHONE_TRACKER.md section 7 now describes the search in full (seeds, polish, scoring, refine, acceptance, session), and section 2 the spot test and exposure, which it used to cite from the Flashlight document.
- **Checked**: unit and app tests pass; `runTrackSim` (mixed, 20 s, `tree-dec10.json`) gives the same result before and after (1088 fixes, eye error 0.5 cm, none wrong, 5 searches).

### 6.59 Phone Animations: Beam, Glow and Game Parameters in Sections; Slice Fixed Once Sent; Search Sphere From the Phone (2026-12-16)

- **Why**: the phone-tracking animations had few, loosely described settings: a beam width given as a half-angle up to 60°, a flashlight "warmth", a fixed glow color, and the games' colors and sizes built in. The Depth Slice turned with the phone even after it was sent, and Hide and Seek's shell started where the beam met the tree rather than at the player.
- **Beam** (Flashlight, Target Practice, Hide and Seek; `TrackingParams`, `BeamGame.Beam`): a **Cylindrical Beam** switch chooses a cone or a straight beam, and the panel shows only the width that applies (`ParamSpec.showIf`). **Beam Angle** is now the full angle, edge to edge, 1–20° in 0.5° steps (`ParamSpec.step`), 5° by default in all three (it was a half-angle: 20° for the Flashlight, 12° and 15° for the games). **Beam Diameter** is a share of the tree's height, 2–50%, 12.5% by default, shown in cm for the tree in use. **Beam Brightness** and **Beam Color** replace the Flashlight's warmth and the games' fixed warm white (defaults keep the old looks); Hide and Seek has no beam color, its color being the hint. Target Practice's "on the ball" (inner half of the beam) and Hide and Seek's "in the beam" use whichever shape is chosen.
- **Glow** (all five phone animations): **Glow Brightness** and **Glow Color** replace the Flashlight's background glow, Depth Slice's glow in the slice's colors, and the games' fixed cool glow. The Projected GIF gets one too: always on (also in the 3D view), showing where the picture is darker; its and Depth Slice's tracking floors (`TrackingVisibility`) are now tinted with the glow color.
- **Color picker** (`ParamKind.COLOR`): a hue slider and a saturation slider, each over a gradient of its colors, and a swatch; stored as `<key>Hue` and `<key>Saturation`.
- **Sections**: the five panels group their parameters (Overall; Beam; Target and Explosion, or Revealed Ball and Search Sphere, or Slice, or Picture; Glow), each with a description for that animation. Other animations are unchanged.
- **Target Practice**: Target Brightness, Target Palette (the old palette), Explosion Size (how far the sparks fly, 50 cm by default; it used to follow the target's size), Explosion Brightness, Explosion Palette (`explosionPaletteId`, Rainbow by default).
- **Hide and Seek**: Ball Size (the target size), Ball Brightness, Ball Color (white-violet by default); the search sphere's Brightness, Color (whitish) and Speed (1.5 m/s; it was 1.4). The sphere now grows from the phone and lives until it has passed the farthest LED, fading to 30% across the tree (it used to start where the beam met the tree and die after 2 s). The ball shows when the sphere reaches it, so finds take about a second longer.
- **Depth Slice**: a touch fixes the slice's direction (square to the phone's view at the touch) until the next touch; before the first touch it still turns with the phone.
- **Settings**: renamed or removed keys (`flashlightConeDeg`, `flashlightAmbient`, `flashlightWarmth`, `sliceGlow`) are dropped from saved settings, and `AnimationSettingsStore` now fills a setting missing from the file with the animation's own default (it used to take `AnimationParams()`'s).
- **Simulator**: `FlashSim` plays each content with its animation's defaults; `--beam` sets the beam angle and `--ambient` the glow brightness. `runTrackSim` (mixed, 20 s, `tree-dec10.json`): Flashlight with the new 5° beam 1094 fixes, eye error 0.5 cm, none wrong; with a 40° beam (the old default) 1088; target, seek, slice and gif 1088–1094, none wrong.
- **Tests**: `AnimationParametersTest` tries a conditional parameter under its condition and every unlisted one with a cylinder too; new tests for the cylinder's constant width, the beam angle's range and steps, sections and glow in every phone animation, the search sphere centered on the phone and the reveal when it arrives, the games' color and brightness settings, the slice staying fixed once sent, settings loading with missing keys, and the panel (sections, angle/diameter swap, color picker, explosion palette). `PlayScreenshotTest` also writes each phone animation's panel (`params_<id>.png`).
- **Not yet checked on the phone**.

### 6.60 Tree Locator: "Tracking starts on Play" Before Play (2026-12-16)

- **Why**: connected but not playing, the badge said "Searching... Point phone at tree" in amber, though the tracker only runs while the animation plays.
- **Change**: a new `LocatorState.READY`: gray (as "Waiting to connect...") and "Tracking starts on Play", shown while connected and not playing. "Searching..." (amber, its light pulsing) now shows only while playing without a fix, so the badge's `searching` argument is gone: the light pulses whenever it searches.
- **Tests**: `phoneAnimationsShowWhetherTheTreeIsLocated` expects the new text before Play and after Stop; `PlayScreenshotTest` renders all four badges.

### 6.61 Scan Page Redesign: Guide Views, Progress Bar, Pause and Inspect (2026-12-16)

- **Why**: the scan page showed a text banner of counts over the camera and a scrolling list of controls and debug switches below it; nothing told the user which side of the tree still needed a view. The user drew a new layout: the camera in the top two thirds with a vertical progress bar, two drawings of the tree below it, and three buttons.
- **Layout** (`ScanPage`, `ScanGuideViews.kt`): the camera (9:16) fills the top two thirds; the back arrow is at its top left (only when not scanning) and the connection button at its top right, as on the other pages, with the debug record toggle (the old "Keep raw recording" switch) beside it. The camera statistics and "Show camera details" are gone. While scanning, a chip at the top shows the scan time (without pauses), and pills over the bottom of the camera say "Slow down", "Syncing with the tree…", "Phone is falling behind" or an error.
- **On the camera**: identified LEDs are green once localized, yellow until then (they were all white dots); LEDs not yet captured are dashed rings (they were yellow rings).
- **Progress bar**: on the left, green from the bottom for localized LEDs and yellow above it for identified ones, the percentage localized on top, and the three counts (Localized, Partial, Unseen) written along the bar.
- **Guide views** (`ScanGuide`, built by `LiveMapper.guide()` twice a second): the live map turned upright by the registered keyframes' gravity and scaled to meters; LEDs without a point are placed along the strand between placed neighbors (within 20 steps). The side view is orthographic from the direction the camera faces, near LEDs bright, far ones dim, unseen LEDs as dashed rings on top. The top view is turned so the camera faces up the screen, with the user as a marker at the bottom and spokes fixed to the tree. Both turn every frame with the game rotation vector's heading, tied to the map by the mean heading offset of the latest 20 registered keyframes (the map itself lags by a second or two). Before the map has an up direction the cards say so; a rescan's map starts upright.
- **Buttons**: Pause/Resume, Inspect, Start/Finish.
  - **Pause** stops the code (the tree shows the idle white) and ignores frames; the session, map and recording continue on Resume. `ScanLedDriver.resumeCode` continues with the next step number (the decoder requires consecutive steps), and frames are used again 150 ms after Resume, once the first resumed step shows. `ColorScanSession` ends every track when frames are more than 1 s apart (`Config.trackBreakNs`, `BlobTracker.reset`), so a blob near an old track's place after the pause is not taken for the same LED. `events.csv` logs pause and resume; `meta.json`'s summary adds `scanningSec`.
  - **Inspect** (only while paused) lights the tree by coverage, through the driver's new `idleFrame`: localized green, identified yellow, not identified red (green and red as on the Trees page's "Show on tree").
- **Also**: connecting from the scan page's connection panel now starts the LED driver without reopening the camera (it used to need the page reopened).
- **Checked**: unit tests for the guide (strand filling, up and foot, the heading offset; `LiveMapper` on a simulated walk with a turned IMU heading: heights in proportion, each LED's offset to the viewer's right within 2 cm of the truth's), the track break, the Inspect colors and the buttons. Replaying the real take `lab_20261210_105600` through the live map: the guide stands 1.54–1.59 m tall, and an LED's right offset in the side view correlates 0.95–0.995 with its place in the image along the IMU's horizontal right, all through the walk (so neither mirrored nor turned). `ScanScreenshotTest` renders the page before a scan, scanning and inspecting with a made-up half-walked scan of the demo tree.
- **Not yet checked on the phone**.

### 6.61 Defaults From the Phone; Beam Angle Up to 40° (2026-12-16)

- **Why**: the user tried 6.59/6.60 on the tree and asked for a wider beam range and for the settings they had chosen on the phone to become the defaults.
- **Beam**: Beam Angle runs 1–40° (was 20°), 10° by default (was 5°). Target Practice and Hide and Seek start with a cylindrical beam; the Flashlight keeps the cone.
- **Defaults** (from the phone's `animation_settings.json`, values rounded): Target Practice target size 16.4 cm, Fire palette, explosion size 1 m, glow 6.7% (beam brightness and color as before); Hide and Seek ball 17.9 cm, ball color red (hue 0°, saturation 81%), glow 6.5%; Depth Slice thickness 7.5 cm; Projected GIF size 0.66x; Snowdrift speed 0.58x, snowfall 15%. Everything else on the phone already matched the defaults (the phone's stale `flashlight2` entry is ignored).
- **Checked**: unit and app tests; `runTrackSim` (mixed, 20 s) for flashlight, target and seek: 1094 fixes each, eye error 0.5 cm, none wrong.

### 6.62 Scan Result Page: Bigger 3D View, Red Discard Beside Save, Missing LEDs Purple (2026-12-16)

- **Why**: on the result page the 3D view was a fixed 280 dp in a scrolling column, Discard was a small text button under the save buttons, and missing LEDs were red although the saved tree shows them purple ("Estimated", placed along the strand).
- **Change** (`ScanResultPage`): the page no longer scrolls; the 3D view takes all the height the rest leaves. Discard is a red button in one row with Save tree (or, for a rescan, with Save as new tree, under the full-width Update button); it still asks for confirmation, now with a red Discard in the dialog. `LedChangeColors.Missing` is `LedStatusColors.Estimated` (purple), in the 3D view, the strip and the legend.
- **Tests**: `ScanResultPageTest` runs on a 411×800 dp screen (the 3D view needs the height); missing is purple; `ScanScreenshotTest` also renders the result page (`scan_result.png`).

### 6.63 Scan Page: Connection Button Pulses Red; No Camera Left Behind When Leaving (2026-12-16)

- **Connection**: without a WLED controller, the scan page's connection button pulses red as the Trees button does with no saved tree (`ConnectButton(glowing)`, sharing `RedGlow` with `TreesButton`; the pulse animation runs only while glowing). The red notice and the "Go to Connect" button are gone, and with them `ScanScreen`'s `onOpenConnect`.
- **Leaving**: the camera preview is a `SurfaceView`, which the navigation fade-out does not dim, so after Close (or Back) it stayed on screen over the next page until the fade ended. Closing now removes the camera at once and the rest of the page fades. Saving a result had two problems: the save (the keyframes file and reloading every tree's JSON) ran on the main thread, freezing the page, and clearing the result brought the scan page with its camera back during the fade. `ScanViewModel.saveResult` and `updateRescannedTree` now save on an IO thread and report back; the result page stays on screen with its buttons disabled until the save is done and the page has faded, and the camera is not shown again.
- **Tests**: `ScanScreenTest` checks the glowing connection button instead of the notice, and that Close removes the camera view immediately; `ScanScreenshotTest` adds `scan_not_connected.png`.
- **Not yet checked on the phone**.

### 6.64 Sunlit Scans: Short Tracks Dropped Early, Scan Worker on the Fast Cores (2026-12-16)

- **Problem**: a daytime scan (scan_20261216_143018, sun on the area around the tree) showed "phone falling behind". Frames had a median of 712 blobs and up to 1,680 (251 and 701 in the dark scans of 2026-12-10), mostly sunlit glints, and 3,000–19,000 new tracks started every second. The decoder kept every unidentified track for 6 s in case geometry-gated decoding asked for it, at about 1.5 KB per track: up to 102,000 tracks at once. On the phone the worker's frame time reached p90 17–19 ms against a 16.7 ms frame period, with blocking garbage-collection waits of 65–260 ms.
- **Short tracks** (`ColorCodeDecoder`): an ended track with fewer steps than gating needs (8) can never be gated, because track ids are never reused, so it is now dropped 1 s after it was last seen instead of 6 s. A track's window and history arrays are allocated at its first finished step, so a track seen for a frame or two costs about 150 bytes. On the sunny take the most tracks held at once fell from 102,000 to 46,000, of which 17,000 have arrays, and the replay allocated 12.5 GB instead of 30 GB.
- **Fast cores** (DECISIONS G7): the color scan's worker thread reports each frame's processing time to a performance hint session with a 12 ms target, as the phone tracker does. The session code moved from `PhoneTracker` into a shared `WorkHint`.
- **No change on dark scans**: replays (`runColorScan --live`) of eight dark takes (three lab takes and five phone takes from 2026-12-10) and of the sunny take give identical output and identical point clouds before and after.
- **Tests**: `ColorScanTest.endedTracksTooShortToGateAreDroppedAndTheRestKeptForGating` (fails with the old retention).
- **Not yet checked on the phone** in a scan (the build is installed).

### 6.65 Playback Paces the Stream by the Link's Round Trip; Warm-Up After 60 s Idle (2026-12-16)

- **Problem**: on 2026-12-15, after a few days away, the tree lagged visibly behind the app, kept lagging across animation changes, and went on playing the late frames after Stop and after the app was closed, until WLED fell back to its own effect. A restart of the app later worked fine, and so did the next day.
- **Where the frames waited**: not in the app. The render loop sends each frame as it is rendered (at most 30 per second, extra frames dropped, W3) with a blocking UDP send, and keeps nothing back. Frames that outlive the app can only be in the network's queues: the phone's socket and Wi-Fi driver, and the access point's queue for the controller. They fill when the link to the controller carries fewer than the 30 frames/s × 2 packets (600 LEDs) sent. The controller's `/json/info` in the scan takes shows why that can happen: it is on a mesh network and stays on whichever node it joined. On 2026-12-10 it was on 6C:C4:9F:1B:CB:82 (channel 11) at −85 to −88 dBm for at least six hours, and on other days on D0:4D:C6:… nodes at −47 to −53 dBm (today −47 dBm, pings 8–22 ms from the phone). WiFi sleep is already off on the controller (`cfg.wifi.sleep = false`), so it is not the radio dozing; a warm-up alone would only have covered the first seconds of a link that was slow for minutes.
- **Change** (DECISIONS W8): `LinkPacer` (core) decides which frames go out; `PlaybackController` pings the controller twice a second while playing (`WledClient.probeLatencyMs`, `WledTransport.ping`: on Android `InetAddress.isReachable`, an ICMP echo, checked on the phone with `app_process`). A round trip more than 250 ms above the quickest seen, or none within 1 s, halves the rate (floor 5 frames/s); two in a row stop sending until a ping comes back, so the queue drains and the tree stays within a second or two of the app (and of Stop). Quick pings add 5 frames/s back, up to 30. Streaming that starts more than 60 s after the last frame sent warms up first: nothing goes out until a ping answers (at most 2 s), then the rate climbs from 10 frames/s to 30 in two seconds. If pinging fails at once, playback streams as before; if pings never answer, the rate still climbs to 30. The Play button shows a line under Stop while the link holds the stream back ("Waking the tree's Wi-Fi…", "Slow Wi-Fi to the tree: 15 frames/s", "The tree's Wi-Fi is behind: waiting for it to catch up"). Rate changes are logged under the `WledLink` tag. The scan is not paced.
- **Tests**: `LinkPacerTest` (warm and cold starts, warm-up timeout, no ping, halving, pausing, recovery); `PlaybackLinkTest` runs playback against a fake controller whose pings are slow or unanswered (nothing sent until the first ping answers, about 30 frames/s once ramped up, nothing sent while pings go unanswered).
- **Not yet checked on the tree** with a slow link.

### 6.66 Depth Slice and Hide and Seek Get a Big Round Button; Both Respond at Once (2026-12-17)

- **Why**: the user found the press in Depth Slice and Hide and Seek laggy, and suggested replacing the tree view with a big button if the lag was not a bug.
- **Where the lag was**: not in the touch or the stream. A touch reached the animation on the next 60 fps frame, and the tree shows a frame about 25–35 ms after it is sent (ARCHITECTURE.md, scan latency). The delay was in what the animations did with it:
  - **Hide and Seek**: the tap fired when the finger lifted (it had to wait to tell a tap from a page swipe), and the search sphere then grew from the phone at 1.5 m/s, lighting nothing until it crossed the air to the tree: about 0.8–1.2 s of nothing with the phone 1.2–1.8 m away.
  - **Depth Slice**: the press acted at once, but the slice started a soft edge in front of the tree's nearest LEDs, so the first LEDs lit only after it had moved 2–6 cm (0.05–0.16 s at the default 35 cm/s). A thumb that drifted by twice the touch slop while holding counted as letting go, or swiped to the next animation.
- **Button** (DECISIONS A4): the two animations' Play pages show a big round button (Hold to push, Search) instead of the 3D view. It acts the moment a finger goes down, with a vibration tick, lights up while held, and keeps the whole touch, so a finger sliding while holding neither swipes the page nor lets go. It is grayed out ("Press Play to start") and ignores touches while the tree is not playing. `TouchAnimation` is now `buttonLabel` and `onPress(down)`; `onTap` is gone, and Hide and Seek acts on the press.
- **Hide and Seek**: the search sphere is still centered on the phone but starts just short of the tree's nearest LEDs (one shell width), so it lights the front of the tree on the next frame; the ball still shows when the shell reaches it.
- **Depth Slice**: a press starts the slice centered on the tree's nearest LEDs, so they light at once.
- **Tests**: `PlayScreenTest.aButtonAnimationShowsItsButtonInsteadOfTheTreeAndHoldsWithoutSwiping` (no tree view, disabled until playing, held from the finger going down, a slide while holding keeps the page and the hold); `PlayScreenshotTest` adds `press_button_playing.png` and `press_button_held.png`; the core tests check the sphere lights the tree on the next frame and the slice lights the front at once. `DepthSliceAnimationTest`'s "stays put" check compares the lit LEDs rather than every byte (the glow under the soft edges follows the wall clock while the tracker has no fix). `AnimationParametersTest` films one more moment, 0.3 s after Hide and Seek's preview sends a sphere, which no longer lingers on its way to the tree.
- **Not yet checked on the phone**.

### 6.67 The Button Shows Only While Playing (2026-12-17)

- **Why**: the user wanted the preview scene (tree in the diorama) back on Depth Slice and Hide and Seek while stopped, with the button appearing once Play is pressed.
- **Change** (`PlayScreen`, DECISIONS A4): those pages show the 3D preview while stopped (each animation's own preview plays by itself: the slice sweeps, the demo beam searches) and the button while the tree plays. A page sliding in while playing shows the button without taking touches. The grayed-out "Press Play to start" state is gone. Stop while holding lets go.
- **Tests**: `PlayScreenTest.aButtonAnimationShowsItsButtonInsteadOfTheTreeWhilePlayingAndHoldsWithoutSwiping` checks the tree and no button while stopped, the button and no tree while playing, and the tree again after Stop.
- **Not yet checked on the phone**.

### 6.68 Deeper Blue for New LEDs, Darker Green for Found LEDs (2026-12-17)

- **Why**: on the rescan 3D view the new LEDs' blue (sky blue, `#38BDF8`) was almost indistinguishable from the green found LEDs (`#22C55E`).
- **Change**: found/measured green is one step darker (`#16A34A`, `LedStatusColors.Measured`), which also changes the tree strip, the 3D tree map, the Trees page legend and the scan guide views. Newly found blue is a deeper blue (`#2563EB`, `LedChangeColors.New`), used on the rescan result page. Estimated purple, relocated amber and not-found red are unchanged.
- **Tests**: `ScanResultPageTest`, `ScanScreenTest` and `TreesScreenTest` pass.
- **Not yet checked on the phone** in a rescan.

### 6.69 Rescan Result: Changed LEDs Drawn Larger and on Top, Already Found LEDs Dark (2026-12-17)

- **Why**: even after 6.68 the user found the new LEDs hard to see on the rescan result's 3D view. Rendering that page from the phone's last three takes (2026-12-16 16:56, 16:58 and 17:05; the 16:58 rescan found 6 new and 3 relocated among 589 already found) showed why: each LED's core is drawn 35% toward white, which turned both the green and the blue into similar pale dots of the same size, and the few blue ones were drawn behind the greens in front of them.
- **Change**: on a rescan, already found LEDs use a darker green (`#15803D`, `LedChangeColors.KeptOnRescan`) in the 3D view, the strip and the legend. `TreeMapView` takes a `highlight`: the rescan page highlights new and relocated LEDs, which are drawn 1.5× larger with a wide glow, on top of all the others; the rest are drawn flat (no whitening, faint glow). The first scan's result page and the other views are unchanged (the user found them fine).
- **Tests**: `ScanResultPageTest.alreadyFoundLedsAreDarkerOnARescanThanOnAFirstScan`; `ScanScreenshotTest` adds `scan_rescan_result.png` (a made-up rescan of the demo tree). All app unit tests pass.
- **Not yet checked on the phone** in a rescan (the build is installed).

### 6.70 Hide and Seek's Button Turns to Hide; Depth Slice Waits Dark; GIF Lock Uses the Tracker; GIF Last (2026-12-17)

- **Hide and Seek**: once a search has found the ball, the button reads **Hide** instead of **Search**, since a press then hides a new one; it goes back to Search once the new ball is hidden. `TouchAnimation.buttonLabel` may now change while playing: the render loop copies it into `PlaybackState.buttonLabel` every frame and the Play page shows that (DECISIONS A4).
- **Depth Slice**: before the first press the tree shows only the glow. The slice no longer turns with the phone through the trunk while waiting. The 3D preview, with no tracker, still sweeps by itself.
- **Projected GIF**: **Lock view** now fixes the picture's eye where the phone tracker has the phone at that moment, and stops the tracker (camera off) while locked. **Unlock view** makes the picture follow the phone again. Before the tracker has placed the phone, Lock says so and changes nothing. The radar-sweep lock is gone: `LockSweep`, `LockDecoder`, `LockState`, `LockTracker`, `LumaCamera`, the sweep's frames in every phone animation, `AimSource.calibrate`, `TrackingEngine.pin` and the `IdentityTracker.adopt` overload it used (DECISIONS P1, ALGORITHM_PHONE_TRACKER.md 10).
- **Order**: Projected GIF is the last animation on the Play page.
- **Tests**: `BeamGamesTest` checks the label (Search, Hide once found, Search after hiding); `DepthSliceAnimationTest` checks there is no slice and only the glow before a press, wherever the phone points; `ProjectionAnimationTest.lockingKeepsThePictureWhereThePhoneWasUntilUnlocked`; `PlaybackLockTest` became `PlaybackPhoneTrackerTest` (lock and unlock, lock before tracking, the label in the state). `LockDecoderTest` was removed with the code. All core and app unit tests pass.
- **Not yet checked on the phone** (the build is installed).

### 6.71 Phone Tracker Reopens the Camera After It Is Lost (2026-12-17)

- **Problem** (phone, take `track_20261216_172219`): after switching to another app and back, a phone animation kept moving with the rotation sensor but never found the tree again until Stop and Play. In the take, camera frames stop at 24.4 s while frames sent to the tree are recorded until Stop at 34 s. The playback service is a `specialUse` foreground service, so Android takes the camera away when the app leaves the screen. `ScanCamera` reported the error, `PhoneTracker` only showed it, and `start()` does nothing while it runs, so nothing reopened the camera. The take's two earlier losses (6–13 s and from 16.7 s) are the phone tilted 37–55° down, away from the tree: the first recovered by itself as soon as the phone pointed back.
- **Fix**: `CameraWatchdog` (new) decides when to reopen: on a camera error, or when no frame has come for 1.5 s; failing attempts back off from 1 s to 4 s; the camera manager's availability callback (camera free, access priorities changed, as when the app comes back on screen) allows an attempt at once. `PhoneTracker` reopens the camera on the same GPU pipeline with the current exposure, keeping the engine and its last fix; logcat `PhoneTracker` says `camera lost` and `reopening the camera`. The camera is not kept running off screen (DECISIONS P11, ALGORITHM_PHONE_TRACKER.md 2).
- **Tests**: `CameraWatchdogTest` (a streaming camera is left alone; an error reopens at once; a stall after 1.5 s; backoff 0, 1, 3, 7, 11, 15 s; a nudge retries at once and a frame resets; a nudge does nothing while the camera works). All app unit tests pass (81).
- **Not yet checked on the phone.**

### 6.72 Tree Height at Saving; the Live Scan Needs No Scale (2026-12-17)

- **Why**: the LED spacing (9.3 cm, measured on the user's string) was fixed in the code. On another string the map came out the wrong size by the ratio of the spacings, which also moves the live map's two thresholds that were in meters (1 cm uncertainty to count an LED localized, 3 cm slack in geometry-gated decoding).
- **Experiment** (replay of `lab_20261210_102443_colorscan` with `--simulate-off`, the live map told a different spacing): with 3 cm, 9.3 cm, 20 cm and 50 cm it localized 566, 568, 567 and 568 LEDs live; gated tracks were 139, 256, 283 and 284; the final map placed 590–592. At 5 m (54x) it localized 267 and gated none, while the final map still placed 593.
- **Change** (DECISIONS S15, ALGORITHM_SCAN.md 5, 7 and 8):
  - `LiveMapper`: `maxSigmaSpacings` 0.11 and `gateSlackSpacings` 0.32 replace `maxSigmaM` and `gateSlackM`; the strand check compares in spacings. `spacingUnits` (one spacing in SfM units) replaces the stored `metersPerUnit`, which is now derived from `neighborSpacingM` for the guide views only.
  - `TreeSize` (core): `heightM` (the height of the lights, as the result page showed it) and `resize` (scales the map to a typed height and gives the spacing it implies); `LedCloud.scaled`.
  - The final solve scales with the rescanned tree's spacing (`TreeProfile.neighborSpacingM`; older profiles used 9.3 cm) or else the last saved tree's (`TreeProfileStore.lastNeighborSpacingM`, 9.3 cm before any).
  - Result page: a **Height (m)** field next to the name, filled with the estimate; a typed height (comma or point, 0.1–50 m) sizes the saved or updated tree, one out of range disables saving, and one left as estimated keeps the map. The height left the headline. Saving stores the spacing with the tree and as the last spacing. The take's `colorscan.json` records `neighborSpacingM`.
- **Verification**: the same replay with the new thresholds gives 568 localized, 256 gated, 592 placed, as before. `LiveMapperTest.theLiveMapDecidesTheSameWhateverLedSpacingItIsGiven` (same localized LEDs and gate lists with the spacing 5x off; it fails on the old code); `TreeSizeTest`; `TreeProfileStoreTest.savedSpacingIsKeptPerTreeAndAsTheNextScansGuess`; `ScanResultPageTest` (typed height passed on, left as estimated passes none, out of range disables saving, parsing). All core and app unit tests pass.
- **Not yet checked on the phone.**

### 6.73 Scan Calibrates Its Colors; Camera Fallbacks; Wider Latency Range; Live Map Start Needs Depth (2026-12-17)

- **Why**: several scan settings were tuned to one setup (the user's WS2812 string, a Pixel 8a, a fast controller): drive levels 110 with green at 0.55, a color model fitted on one take, fixed camera settings with no capability check, a 70° view assumed silently without lens calibration, and display latency candidates of 15–43 ms. Another, compatible setup could decode worse or not at all.
- **Change** (DECISIONS S1, S2, S5, S8, new S16; ALGORITHM_SCAN.md 1, 2, 4, 5, 7):
  - **Color calibration** (`ColorCalibration`, core): after Start the tree shows all red, green, blue (about 0.6 s each, white balance locked; blobs from 0.2–0.5 s in). Each color's median blurred peak is brought to 150 ±15% (gamma 2.2, a third when saturated, at most 3 rounds) and the color model is fitted from the last phase (median, covariance of the nearest 80% scaled ×1.67, plus 0.0005). Stored in the take's `meta.json` (`settings.colorModel`, a `calibration` record), in the tree profile (`scanColors`), and in the preferences as the next scan's start (a rescan starts from the tree's). Too few blobs of a color (under 40) keep the levels and the default model; that and a string too dim at full drive warn on the scan page. `ColorLevels.of`/`drive`, `ColorModelParams`, `ScanColors`; `ScanLedDriver.setColors`.
  - **Camera fallbacks** (`CameraPlan`, `CameraCaps`, app): capabilities read when the preview opens; a smaller same-aspect stream at 60 fps (else the asked size at its fastest rate), exposure and ISO clamped, auto exposure at its lowest compensation without manual sensor control, white balance locked at the start without a daylight mode, other controls set only where offered. Each fallback, and a camera without lens calibration, shows an amber warning on the scan page before Start. Sensor timestamps not on the realtime clock get an offset onto it (`ScanGlPipeline.clockOffsetNs`). `meta.json` records the warnings and the offset.
  - **Latency** (`ColorCodeDecoder`): candidates 15–119 ms in 4 ms steps (27). Once enough windows are in, candidates under half the leader's margin are dropped. A label is reported only once the leader has 20 accepted windows and leads every candidate more than 10 ms away by the lock factor: in a synthetic Golay test at 113 ms, a candidate one step (33 ms) off reported track 25 as LED 390 before the lock.
  - **Live map start** (`ColorScanSfm`): the initial pair needs a median ray angle of at least 0.2° at its points (below).
  - Replay tool: `--extra-latency-ms X` (the tree shows each step X ms later than recorded) and `--fit-colors` (the model fitted from the take's blobs); the live line prints when the latency locked.
- **Live map start, found while testing the latency range**: at +65 and +85 ms the live map registered 38 of 766 keyframes and localized nothing, although the decoder's labels were the same as at the true latency (same identifications per track, give or take 59 short tracks), and with the latency pinned it worked. Varying only the SfM's random seed on the unshifted take (`lab_20261210_102443_colorscan`), 7 of seeds 0–8 failed the same way, and seeds 1 and 3 failed on the commit before 6.72 too: an old fault, not the new range. The failing start was a pair related mostly by rotation (median ray angle 0.04°, against 1.1° for a good start); it passes the image-motion check, fixes no depth, and the map never grows past about 40 keyframes. With a 0.5° minimum every lab seed worked, but the sunny take started later (436–466 localized live over 5 seeds, against 465–474); with 0.2° every lab seed works and the sunny take is unchanged across 5 seeds; the other two lab takes are unchanged.
- **Verification** (replays, `--live`):
  - Lab take: 596 identified, 580 localized live, 596 placed, as before. With the tree 40, 65, 75, 85 ms later: latency 71, 95, 103, 115 ms; 596 identified; 576–580 localized live; 595–596 placed. With LEDs going dark simulated: 568 localized live, 592 placed, as before.
  - Sunny 2026-12-16 take: 571 identified, 465 localized live, 562 placed, as before.
  - Color model fitted from the take's blobs: lab mu (0.591, 0.197), (0.149, 0.516), (0.139, 0.122) against the default (0.709, 0.149), (0.171, 0.512), (0.100, 0.097); lab 596 identified and placed either way (587 localized live against 580); sunny 575 identified (571) and 568 placed (562), but 441 localized live (465). This fit pools the whole walk's blobs, sun glints included, unlike a calibration at the start.
  - Tests: `ColorCalibrationTest` (a string with green 3x as bright and shifted colors reaches the target and its colors are fitted; saturation; too few blobs; too dim), `ColorScanTest.decoderFindsLatenciesUpToAboutATenthOfASecond` (87 and 113 ms, no wrong LED first), `ColorScanTest.liveMapWaitsForRealParallaxWhenTheScanStartsByPanning` (130 of 130 registered; 33 without the angle check), `CameraPlanTest`, `ScanScreenTest.cameraFallbacksShowBeforeTheScanAndTheCalibrationWhileItRuns`, `TreeProfileStoreTest.scanColorsAreKeptWithTheTreeAndThroughARescanWithoutNewOnes`; screenshots `scan_camera_warnings.png`, `scan_calibrating.png`. All core and app unit tests pass; the debug APK builds.
- **Not yet checked on the phone**: the calibration's timing (phases, settle time) and its levels on the real string, the camera plan on the Pixel 8a (expected: no warnings), and the scan start, now about 2–6 s later because of the calibration.


### 6.74 Ready for Open Source: MIT License, User README, Setup Script, New Application ID (2026-12-20)

- **Why**: the repository is to be published on GitHub. It had no license, its README was written for developers, its setup docs assumed the maintainer's devcontainer and data disk, and the application ID (`com.x3dled.app`) used a domain the project does not own.
- **Change**:
  - `LICENSE`: MIT. `pyproject.toml` declares it.
  - `README.md` is now for people using the app: what it does, a flashing-lights warning (the scan's 30 Hz RGB code and strobing animations), what is needed, WLED setup, scanning and playing, privacy (nothing leaves the phone and the local network), status. The developer README moved to `docs/README.md`, with a short contributing section.
  - `scripts/setup.sh` checks for and, asking first, installs JDK 17 (apt, Homebrew or a Temurin download), the Android SDK (command-line tools, platform-tools, android-35, build-tools 35.0.0; Google's licenses shown for acceptance) and uv with `.venv`; `--check` only reports, `--yes` installs without asking. It replaces `scripts/verify-env.sh`. `DEV_SETUP.md` is rewritten around it, for Linux, macOS and WSL2, with USB and wireless ADB.
  - Application ID `com.reneclaus.x3dled`; Kotlin packages `com.reneclaus.x3dled.app` and `com.reneclaus.x3dled.core` (namespace `com.reneclaus.x3dled.app`). `adb run-as` commands in the docs and the scan page use the new ID. Installed on a phone, this is a new app beside the old one; trees saved in the old app stay there.
  - Docs: the maintainer's data paths are replaced (`<captures>/` in this file); the replay tools are labeled as needing your own scans (none are in the repository; the simulator runs on the bundled `tree-dec10.json`); ktlint, which was never enforced, is no longer mentioned; `CLAUDE.md` became the untracked `CLAUDE.local.md`.
- **Verification**: all core and app unit tests pass after the rename, Android Lint passes, the debug APK builds; pytest and ruff pass (`ruff format` applied to `sim/`, 11 files, formatting only). `setup.sh --check` reports everything on the devcontainer, and `setup.sh --yes` installed a working Android SDK into an empty folder; the Temurin 17 download it uses unpacks to a working JDK.

### 6.75 Release Script: Signed APKs, Version File, Debug Builds Beside Releases (2026-12-20)

- **Why**: releases are to be published as APKs on GitHub. There was no signing, the version was hard-coded in the build file, and a release could not be installed on a phone that had a debug build (different signing keys cannot update each other).
- **Change** (docs/RELEASING.md):
  - `scripts/release.sh <version>` checks (clean tree, new tag, version not lower), unlocks the keystore, runs the core and app unit tests and lint, builds `:app:assembleRelease` signed with the release key, checks the APK (signer is the key in `android/release-signing-cert.txt`, package, version, not debuggable), copies it to `dist/x3dled-<version>.apk` with a SHA-256 file and drafted release notes, commits `android/version.properties` as `Release <version>` and tags `v<version>`, and, after asking, pushes and creates the GitHub release with `gh`. `--dry-run` stops before the commit; `--init-key` creates the key (RSA 4096 PKCS12, about 27 years) at a place the user picks outside the repository, with a password the script never stores; `android/keystore.properties` (gitignored) records where it is. A missing keystore after releases were made is refused unless a new key is confirmed.
  - Version in `android/version.properties`; `-Px3dled.versionName`/`-Px3dled.versionCode` override it, so the script writes the file only after the build succeeded.
  - Gradle signs the release only when `X3DLED_KEYSTORE` is set; otherwise it builds an unsigned APK.
  - Debug builds: application ID suffix `.debug` and the launcher name "x-3d-led debug", so they install beside a release. The scan page's `run-as` hint uses `BuildConfig.APPLICATION_ID`; the docs' `run-as` commands use `com.reneclaus.x3dled.debug`.
  - The README's Install section points at the latest release.
- **Verification** (in a scratch clone with a throwaway key): `--init-key` created the keystore, `keystore.properties` and the certificate file; `release.sh 0.1.0` passed the tests and lint, built a 12 MB APK signed with that key (apksigner) as `com.reneclaus.x3dled` 0.1.0, committed and tagged, and without a terminal declined to publish; after another commit, a 0.2.0 dry run built versionCode 2 with that commit in the notes and left the tree clean. Refused as intended: an existing tag, a lower version, a wrong password, a different keystore, uncommitted changes, and a missing keystore once a release exists. The debug APK is `com.reneclaus.x3dled.debug` labeled "x-3d-led debug"; without the environment, `assembleRelease` gives an unsigned APK. Not yet done: a real key, a release installed on the phone, publishing to GitHub.

### 6.76 Screenshots for the README (2026-12-20)

- **Why**: the public README described the app's pages without showing them.
- **Change**: `docs/screenshots/` holds phone screenshots of the current build (Pixel 8a, debug build of 4c73909, the Dec 16 tree): Play (3D Rainbow Plane, 3D Fireworks), the animation settings panel, Flashlight, Projected GIF, Trees, the Scan page before Start, and the WLED Controller panel. Status bar and gesture bar cropped, scaled to 540 px wide. The README shows Play, settings, Flashlight and Trees in a row under the flashing-lights warning.
- **Verification**: images checked by eye; the README renders them from relative paths.

### 6.77 Release Script Publishes Tagged Releases (2026-12-20)

- **Why**: the first real release (0.1.0) was committed and tagged, then stopped because `gh` was not logged in; running the script again refused, since the tag existed, and there was no way to finish it short of undoing the tag.
- **Change** (docs/RELEASING.md):
  - `scripts/release.sh --publish <version>` finishes a tagged release: it reads the version code and the release certificate from the tag, uses `dist/x3dled-<version>.apk` if it checks out as that release (signer, package, version, not debuggable), else builds it again from the tag in a temporary git worktree, keeps edited release notes, and after asking pushes the tag (skipped if origin already has it on the same commit; refused if origin's tag is a different commit) and the current branch if it contains the tag, then creates the GitHub release. A release GitHub already has is left alone.
  - A new release checks `gh` before it commits: if `gh` is missing or not logged in it says the release can be tagged but not published and asks whether to continue. The tag-exists error and the not-published message point to `--publish`.
  - Building, checking the APK, notes and publishing are now shared functions.
- **Verification** (scratch clone, throwaway key, a local bare repository as origin and a stand-in `gh`): a release with `gh` logged out warned, committed and tagged, and said how to publish; the rerun's tag error pointed to `--publish`. `--publish` used the existing APK, pushed the branch and the tag and created the release; with the tag already on origin it pushed only the branch; with a different tag on origin it stopped; with the release already on GitHub it did nothing; logged out it exited with the hint; with `dist/` removed it rebuilt a matching APK from the tag and removed the worktree afterwards. The real `dist/x3dled-0.1.0.apk` here matches its tag (signer and version), so `--publish 0.1.0` will use it.

### 6.78 Release Script Pushes With gh's Login (2026-12-20)

- **Why**: `release.sh --publish 0.1.0` stopped at its first contact with origin: "Error retrieving credentials: Post http://localhost:12049/git-credentials: connection refused", then "could not read Username for 'https://github.com'". In the dev container git's credential helper is VS Code's, which forwards to the editor; that link was down, while `gh` was logged in with `repo` scope.
- **Change**: `ls-remote` and `push` to origin run through `origin_git`, which makes `gh auth git-credential` the only credential helper for that command and turns off terminal prompts. The script already requires `gh` to be logged in before it publishes. docs/RELEASING.md says so.
- **Verification**: `bash -n` passes. In this container `git ls-remote origin` with VS Code's helper hangs (killed after 20 s); through `origin_git` it answers at once (origin's `main` is 631ef0a, no tags). The push itself is not tested here: it would publish.
