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
- **Finding on Pixel 8a**: While connected to WLED, `PlaybackController.pause()` sent `ACTION_PAUSE` to `AnimationPlaybackService.onStartCommand()`, which called `controller.pause()` back, re-sending `ACTION_PAUSE` in an infinite loop (~160 starts/sec) and immediately cancelling any subsequent `play()`.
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
  1. Extended [camera_sim.py](file:///workspaces/x-3d-led/sim/camera_sim.py) & [faults.py](file:///workspaces/x-3d-led/sim/faults.py) with ray-projected 3D lit walls and white bookshelf cubbies (`bright_room_walls`), 3D specular reflections coupled to the nearest LED's 16-slot codeword (`coded_reflections`), idle glow (`idle_glow_fraction`), and active-flash luma scaling (`active_luma_scale`), adding a new `living_room_bright` benchmark profile.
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
  3. `CloudMerger` drops the interpolated-position gate and the merge-time chord rule. Agreeing LEDs (<= 10 cm) are fused. Conflicts keep the position that better fits the strand-length bound (`|p_i - p_j| <= spacing * |i - j| + tolerance`, spacing = 1.15 x p90 of consecutive measured distances, tolerance = max(5 cm, 3 x alignment RMS)) against the nearest two rescanned neighbours per side; ties go to the rescan. Rescan-only LEDs are accepted unless they break that bound with their nearest neighbour on every side or with most checked neighbours (worst offender removed first, iteratively). `StrandPriorProcessor` then only interpolates. `MergeResult.correctedBaseCount` reports replaced base positions.
  4. `:core:test` now includes the JUnit vintage engine: `RescanGuidanceTest` and `AnimationEngineTest` use JUnit 4 annotations and had silently never run. One stale expectation in `freshScanDriftAnchorsAreSpatiallySpacedAndOtherSaturatedLedsTurnOff` was corrected (`totalLockedLeds` counts `TARGET_LOCKED`).
- **Result (Tree6 rescan merged onto the phone-like fresh cloud, scored against the independent desktop reconstruction)**: measured 524 -> 550, LEDs within 10 cm 433 -> 454, LEDs off by > 20 cm 44 -> 43, newly measured LEDs within 10 cm 32 -> 50 (3 new ones > 20 cm off). Onto the clean 567-LED fresh cloud: 582 -> 584. This recording predates brackets, so their effect is covered only by unit tests until the next real rescan.

### 6.19 Exposure Experiments: Shared Camera, LED Brightness Calibration & Short-Exposure Captures
- **Problem**: ARCore's auto-exposure produces bright frames (LED blobs saturate and bloom, room highlights survive background subtraction), and ARCore gives no exposure control. Replacing ARCore with IMU-only tracking is not viable: a single 1.9 s decode cycle needs ~6 px (≈1.8 cm at 1.5 m) relative accuracy, and accelerometer double integration drifts 5–10× more than that.
- **Decision (permanent)**: `ArCoreFramePoseSource` runs ARCore with `Session.Feature.SHARED_CAMERA`. The app opens the camera and capture session (following ARCore's shared-camera sample) and ARCore takes over the repeating request and auto-exposure once resumed. Every live frame records ARCore's `exposureTimeNs` / `sensitivityIso` in `ScanFrameMeta`, and `session.json` carries an `experiments` record.
- **Experiments (opt-in switches on the Scan screen, persisted in `ScanExperimentSettings`)**. Each is self-contained so it can be deleted or made permanent:
  1. **LED brightness calibration** (`LedBrightnessCalibration.kt`; `ScanOrchestrator.runBrightnessCalibration`). Runs after the sync preamble, before encoding (~10–20 s; the user holds still). It waits for the live sync estimate and keeps the LEDs off for at least 600 ms so the sync window only sees the preamble. Then, for each flash color class (`WHITE` for the gray anchors, `ORANGE`, `MAGENTA`, `GREEN`) and two lit-LED densities (`SPARSE` = N/16, `DENSE` = min(240, N/3)), it alternates 240 ms all-OFF / subset-ON holds. Each ON window is measured as LED blobs in ON minus dilated-max OFF, with raw peak luma taken as the median over the ON frames. A bisection over a ½-stop ladder (1.0 … 0.06) finds the brightest level with ≤ 5% of blobs at ≥ 250 and p90 ≤ 240, rejecting levels that lose more than half the full-brightness blobs. A class's cap is the lowest conclusive level over its two densities. `BrightnessCaps` then dims each active flash color to its class cap; idle glows are unchanged. Every step (frame indices, peaks, saturation, median exposure/ISO, outcome) is stored in `session.brightnessCalibration`. Removal: delete the file, the orchestrator function and its two call sites, and the record.
  2. **Short-exposure captures** (`ShortExposureCapturer.kt`, `ShortExposurePoses.kt`). Every 1 s, a `captureBurst()` of manual-exposure requests (−2 and −4 EV relative to ARCore's latest exposure × ISO product, ISO kept where possible) targets an app `ImageReader` only, never ARCore's surfaces. Crop region, focus distance, OIS and distortion-correction mode are copied from ARCore's latest result so ARCore's intrinsics still apply. Images are matched to requests by sensor timestamp. Frames are saved to `short_frames/` with their metadata in `session.shortExposureFrames`, and each gets a pose interpolated (slerp) between the neighbouring tracked ARCore frames. They are not yet used by reconstruction; inspect recordings first (each burst steals ARCore frames, so check ARCore frame gaps and tracking state around `burstId`s). Removal: delete the two files, the collector in `ScanOrchestrator`, `shortExposureFrames` on `FramePoseSource`/`ScanSession`, and the `ImageReader` setup in `ArCoreFramePoseSource`.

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
