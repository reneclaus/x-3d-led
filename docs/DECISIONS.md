# Design Decisions — `x-3d-led`

The decisions that shape the project as it is now, and should be carried forward until they are
deliberately changed. Each entry says what was decided, why, and what was tried and rejected. The
measurements and the story behind each one are in [HISTORY.md](HISTORY.md), cited as
"HISTORY 6.xx".

How the algorithms work in detail: [ALGORITHM_SCAN.md](ALGORITHM_SCAN.md),
[ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md).

**Keeping this file current**

- When a decision changes, edit its entry in place so it describes the new state. Add the dated
  story (what was measured, what was tried) to HISTORY.md as a new entry and cite it here.
- Entries have stable IDs (G3, S5, ...). Code comments cite them as "DECISIONS.md S5". A
  decision that no longer applies is deleted, and its ID is not reused.
- Results that only describe one experiment belong in HISTORY.md, not here.

Areas: [G. Project-wide](#g-project-wide) · [W. WLED, playback and profiles](#w-wled-playback-and-profiles)
· [S. Scan](#s-scan) · [P. Phone pose](#p-phone-pose) · [A. Animations and the Play page](#a-animations-and-the-play-page)

---

## G. Project-wide

### G1. Shared pure-JVM core
- **Decision**: Scanning, phone tracking, WLED and animation code lives in `android/core`, a pure
  Kotlin/JVM module with no Android or `java.awt` dependencies. The phone, the desktop replay and
  simulator CLIs, and the unit tests all run the same code. `:app` only adds the camera, GPU
  pipelines, sensors, UI and services.
- **Why**: Real takes replay on the desktop through the code the phone runs (a desktop replay of
  a phone scan matched the phone's own solve), and algorithm changes are tested in seconds
  without a phone. (HISTORY 2.4, 6.23, 6.26)

### G2. Tune on real data, replayed; judge with paired comparisons
- **Decision**: Algorithm changes are made against recordings of the real tree (scan takes,
  phone-tracking recordings) replayed through the desktop CLIs, checked against a reference
  (the merged color-scan map; the scan's own keyframes), plus simulators for what recordings cannot show. A change is judged by paired
  before/after runs over several takes or seeds, not a single run.
- **Why**: Single runs are noisy (±1–2 LEDs per session in the old simulator, HISTORY 6.17), and
  simulator-only tuning chose gates that failed on real scans (HISTORY 6.20).
- **Practical**: recordings are large and personal to one tree, so they live in a folder
  outside the repo, not in it or in `/tmp` ([DEV_SETUP.md](DEV_SETUP.md)).

### G3. Linear algebra through EJML
- **Decision**: Decompositions (SVD, Cholesky, null spaces) use EJML (`org.ejml:ejml-ddense`),
  not hand-written code. Small fixed-size helpers (3x3 rotations) stay in `CsMath`.
- **Why**: Library linear algebra is tested and maintained; hand-rolled numerics are a liability.
  The user asked for this when the SfM was first written. (HISTORY 6.23)

### G4. Manual dependency injection
- **Decision**: A hand-written `AppContainer`, no Hilt/Dagger/Koin.
- **Why**: No annotation processing, trivial test substitution, a small app. (HISTORY 2.1)

### G5. Tree frame
- **Decision**: Tree maps and every pose are in one frame: meters, right-handed, z up (gravity),
  the trunk on x = y = 0, z = 0 near the lowest LEDs (`TreeNormalizer`). Animations also get
  cylindrical coordinates (`r`, `theta`, `zNorm`).
- **Why**: Animations work in the tree's own geometry (heights, angles around the trunk), and the
  phone's pose can be compared with the map directly. (HISTORY 2.2)

### G6. GPU work never blocks a CPU thread
- **Decision**: GPU results are read back once a fence has signaled, by polling
  (`glClientWaitSync` with a zero timeout) or a few frames later, never with a blocking wait.
  Applies to the scan's blob pipeline, the phone tracker's spot pipeline and the GPU pose scorer.
- **Why**: A thread blocked in the driver looks idle, and the phone then clocks the CPU down: on the
  Pixel 8a, code that never touched the GPU ran 6–8 times slower. Polling cut searches from
  290 ms to about 80 ms. (HISTORY 6.42)

### G7. Latency-bound worker threads ask for the fast cores
- **Decision**: Threads whose per-frame time matters (the phone tracker and its search, the phone
  tracker's GL thread, the color scan's worker) run at display priority and, on Android 12+,
  report their work to a performance hint session (`WorkHint`, 12 ms target per frame).
- **Why**: Bursty threads were scheduled on the small cores: a search took 650 ms in
  the app against 136 ms for the same work in `app_process` (about 600 ms when pinned to the
  small cores). (HISTORY 6.41) In sunlight the scan worker gets over 1,000 blobs a frame and fell
  behind with p90 frame times of 17–19 ms. (HISTORY 6.64)

### G8. Test layers
- **Decision**: `:core` unit tests on the JVM (JUnit 5 with the vintage engine, so JUnit 4 tests
  run too); app tests with Robolectric and Compose UI tests, no emulator; camera, GPU and timing
  checked with real takes on the phone. Instrumented tests never run on a phone with saved trees:
  `connectedAndroidTest` uninstalls the app and deletes the profiles.
- **Why**: Without the vintage engine two JUnit 4 suites had silently never run (HISTORY 6.18).
  Robolectric needs no emulator, and the original devcontainer could not run one. (HISTORY 6.10;
  [TESTING_AND_SIMULATION.md](TESTING_AND_SIMULATION.md))

---

## W. WLED, playback and profiles

### W1. Frames go over DDP
- **Decision**: LED frames (animations and the scan's code) are sent as UDP DDP to port 4048, split
  into 480-LED packets with the push flag on the last; HTTP JSON is only for info and state.
- **Why**: DDP handles any LED count; WLED's DRGB protocol tops out at 490 LEDs per packet.
  ([ARCHITECTURE.md](ARCHITECTURE.md))

### W2. Live mode with `lor = 0`
- **Decision**: Streaming starts with `{"on":true,"lor":0}` and ends with `{"live":false,"lor":0}`.
- **Why**: In WLED's JSON API `lor = 1` means "ignore incoming realtime data"; `lor = 0` accepts DDP.
  (HISTORY 6.1)

### W3. At most 30 frames per second to the controller
- **Decision**: `WledClient` rate-limits frames to 30 per second and drops the rest. The scan's code
  steps at 30 Hz for the same reason.
- **Why**: The controller shows at most about 42 frames per second (`hw.led.fps`); at 60 Hz 27% of
  steps were lost, and 3–4% are late or lost even at 15–50 Hz over Wi-Fi. (HISTORY 6.22)

### W4. LEDs are driven linearly
- **Decision**: Streamed values are linear light: WLED applies no gamma correction to realtime
  data. Code that blends or fades colors for the eye (the find glow) blends gamma-encoded values;
  code that models what the camera sees (the color gate) treats sent values as linear.
- **Why**: A straight blend of a dim channel jumps visibly (red 4 → 9 in the first 5% of a fade),
  and a color model that assumed gamma 2.2 rejected nearly every pairing for mixed hues.
  (HISTORY 6.29, 6.41, 6.44)

### W5. Playback owns the render loop; a foreground service only while streaming
- **Decision**: `PlaybackController` owns the render loop and its state. The loop runs while the
  Play page is on screen (for the 3D view) or while playing. Frames go to WLED only while playing,
  and Play needs a connected controller. While streaming, `AnimationPlaybackService`
  (`foregroundServiceType="specialUse"`) keeps the process alive with a Play/Pause/Stop
  notification and releases live mode on Stop. Calls from the service back into the controller
  pass `notifyService = false`. Playback pauses when the scan page opens.
- **Why**: The preview needs no service or notification; streaming survives the screen locking;
  without the flag, pause and the service called each other in a loop. `specialUse` avoids the
  Bluetooth/USB permissions of `connectedDevice`. (HISTORY 1.1, 5.2, 6.6, 6.37)

### W6. Tree profiles are JSON files
- **Decision**: Each tree is an `LedCloud` JSON file in `filesDir/trees/`, plus a built-in demo
  tree used by Play until a tree is scanned. A scanned tree also keeps its scans' keyframes in
  `<id>.kfs` (see S11). Unknown JSON keys are ignored, so older profiles keep loading.
- **Why**: Human-readable, easy to export and debug, no database. (HISTORY 1.2, 4.3, 6.26, 6.27)

### W7. One remembered list of controllers
- **Decision**: The Connect panel shows one list: controllers added by address and the ones
  discovery finds, most recently connected first. Tapping one connects. Added ones can be renamed
  and deleted; discovered ones renamed and hidden (with "Show hidden" to bring them back). The list
  lives in `filesDir/wled_devices.json`: added controllers, and discovered ones once connected,
  renamed or hidden, keyed by mDNS name so a new DHCP address is picked up. Discovery runs for 15 s
  each time the panel opens.
- **Why**: The panel is a dialog; the always-open address form left no room for discovered
  controllers, and the controller used last is nearly always the one wanted. (HISTORY 6.48)

### W8. Playback paces the stream by the link's round trip
- **Decision**: While playing, `PlaybackController` pings the controller twice a second and a
  `LinkPacer` decides which frames go out. A round trip more than 250 ms above the quickest seen
  (or no answer within 1 s) halves the frame rate, down to 5 frames/s; two in a row stop sending
  until a probe comes back. Each quick probe (within 80 ms of the quickest) adds 5 frames/s, up to
  30. Streaming more than 60 s after the last frame sent starts cold: nothing is sent until a ping
  answers (or 2 s pass), then the rate climbs from 10 frames/s. The Play button says when the link
  is holding the stream back. Where pings fail at once, playback streams as before. The scan is
  not paced (its code needs every step).
- **Why**: DDP has no backpressure. When the link to the controller cannot carry 30 frames/s, the
  frames queue in the phone and the access point and the tree falls seconds behind, and it keeps
  playing them after Stop or after the app closes. The controller's own `/json/info` showed it on a
  far mesh node at −86 dBm for hours on 2026-12-10, at −47 dBm on other days. (HISTORY 6.65)

---

## S. Scan

How it works: [ALGORITHM_SCAN.md](ALGORITHM_SCAN.md).

### S1. Camera2 at 1080p60 with a 1 ms manual exposure; no ARCore
- **Decision**: A normal Camera2 session, 1920x1080 at 60 fps, manual exposure 1 ms at ISO 400,
  daylight white balance, OIS off, continuous autofocus (`ColorScanSettings`, `ScanCamera`). Camera poses come from our own
  structure from motion on the identified LEDs (S7); ARCore is not used.
- **Why**: ARCore's 30 fps auto-exposure made LEDs saturate and bloom, needed ~95 ms code slots,
  and offered no exposure control. A short exposure keeps LEDs small and their color readable
  (code errors 0.6–2.3% at 1 ms, 5.5–12% at 8 ms). (HISTORY 6.19–6.22, 6.26)
- **Rejected**: High-speed 120/240 fps sessions ignore the exposure request and deliver only
  30 fps to live processing. IMU-only poses drift 5–10 times too much. (HISTORY 6.19, 6.22)
- **Other phones**: the camera's capabilities are read first (`CameraPlan`), and the scan uses the
  nearest it offers, with a warning on the scan page for each fallback that can cost LEDs: a
  smaller stream of the same aspect at 60 fps (else the asked size at the fastest rate it has),
  exposure and ISO clamped to the camera's range (warned when the shortest exposure is over 2 ms),
  auto exposure at its lowest compensation without manual sensor control, white balance locked
  at the scan's start without a daylight mode, and controls the camera lacks left alone. A
  camera without lens intrinsics gets a warning too: the scan assumes a 70° view. Sensor
  timestamps not on the realtime clock are moved onto it, as the LED send times are. (HISTORY 6.73)

### S2. Every LED always lit, on an RGB code at 30 Hz
- **Decision**: Each step, every LED shows red, green or blue, at drive levels calibrated at the
  scan's start (S16; level 110 with green at 0.55 gain before the first calibration).
- **Why**: Always-lit LEDs can be tracked from frame to frame without poses, so decoding needs no
  camera pose. (HISTORY 6.22)
- **Rejected**: Binary on/off codes: off steps break tracks (81 LEDs identified in 17 s against
  424 in 10 s with color). (HISTORY 6.22)

### S3. Error-correcting LED code
- **Decision**: Each LED shows its own word of the cyclic ternary Golay code [11,6,5], with all
  LEDs' symbols passed through one color permutation drawn per step. Once at most 240 LEDs are
  lit, the lit ones move to the dual subcode [11,5,6]. Strings over 729 LEDs and old takes use
  the random code. Each take records its code.
- **Why**: Any 11 consecutive steps identify an LED; short tracks are identified far more often
  (12-step tracks 40% → 78%). The permutation stops a one-step latency error from decoding as
  another LED's (shifted) word, and keeps codes from tripping the steady-light filter.
  (HISTORY 6.31, 6.32)
- **Rejected**: Two-color codes for the end of a scan (half the identification rate), and white
  as a symbol (no calibration at 1 ms; sun glints are near white). (HISTORY 6.31)

### S4. A blob's color is its halo
- **Decision**: Color is classified from the mean of the unsaturated above-half-level pixels of a
  blob, not its intensity-weighted mean. The GPU writes it per blob.
- **Why**: Saturated cores read white whatever the LED's color; the weighted mean was about twice
  as error-prone. (HISTORY 6.22, 6.23)

### S5. Pose-free decoding with a self-calibrated latency
- **Decision**: Blobs are tracked frame to frame by a global image shift, and each track's color
  sequence is scored against every LED. An LED is accepted at a 10-nat lead over the runner-up.
  The display latency is calibrated from the data (candidates 15–119 ms in 4 ms steps; once
  enough windows are in, candidates under half the leader's score are dropped). An LED is
  reported only once the leading latency has 20 accepted windows and leads every candidate more
  than 10 ms away by the lock factor. Windows where one color dominates (10 of 11 steps) are
  skipped.
- **Why**: No pose is needed to identify LEDs, so identifications can feed the SfM. Wrong labels
  were 0.00–0.09% of windows at this margin. The latency differs between sessions (23–35 ms).
  Sunlight glints held one color for seconds and matched codes by chance. A slower controller or
  network adds latency: the wider range decodes a take replayed up to 85 ms later than recorded
  (116 ms) with the same LEDs. Candidates about one step (33 ms) off the true latency accept
  wrong LEDs by chance before the lock, which is why reports wait for a clear leader.
  (HISTORY 6.22, 6.24, 6.31, 6.73)

### S6. Geometry-gated decoding for short tracks
- **Decision**: Once the live map knows a keyframe's pose, unidentified blobs are decoded against
  the few LEDs that can be there (at most 6), but accepted only if the best LED overall is on the
  list and leads it by 4 nats and every other LED by 1 nat.
- **Why**: Telling a handful of LEDs apart takes far fewer steps: 8-step tracks identified 74–94%
  of the time instead of 0–46%. (HISTORY 6.32)
- **Rejected**: Trusting the candidate list alone pinned 25–75% of reflections and stray lights on
  a candidate. (HISTORY 6.32)
- **Retention**: an ended, unidentified track is kept 6 s for gating only if it has at least the
  8 steps gating needs; shorter ones (sunlit glints, thousands a second) are dropped after 1 s.
  Replays of eight dark scans give the same result as keeping them all. (HISTORY 6.64)

### S7. Our own SfM on identified LEDs, robust to wrong labels
- **Decision**: `ColorScanSfm`: essential-matrix start, PnP registration, RANSAC triangulation that
  keeps an LED when at least half its views agree, Huber bundle adjustment. When only some
  keyframes are free in an adjustment, the others' observations stay in as fixed constraints.
  Afterwards, strand-assisted placement for narrow-view or split LEDs, and LEDs far from all
  placed strand neighbors are dropped as mislabeled.
- **Why**: A few wrong observations used to veto well-seen LEDs; leaving fixed keyframes'
  observations out diverged once most LEDs went dark; strand geometry (≤ 1.1 spacings between
  neighbors) fixes LEDs that views alone cannot. (HISTORY 6.24, 6.25, 6.30)

### S8. A live map on the CPU while the user walks
- **Decision**: The SfM runs incrementally on a background CPU thread (`LiveMapper`), and the final
  solve starts from it when at least half the keyframes registered live, falling back to a solve
  from scratch when the seeded one places too few LEDs.
- **Why**: A few percent of one core keeps up; the problem is small and irregular and GLES compute
  is fp32 only, so the GPU has nothing to win. Seeding makes the final solve several times faster
  (about 2 s against 6–9 s on the desktop) and more complete when LEDs have gone dark. (HISTORY 6.28, 6.30, 6.31)
- **Start**: the first pair of keyframes must have a median ray angle of at least 0.2° at its
  points. A pair related mostly by rotation passed the image-motion check and gave a map that
  never grew (stuck at about 40 keyframes, nothing localized): on the 2026-12-10 10:24 take, 7 of
  9 random seeds did that before, none after. (HISTORY 6.73)

### S9. Localized LEDs go dark; every 4th stays lit at full level
- **Decision**: Once the live map has localized an LED it goes dark, except every 4th along the
  strand, which stays lit on its code as a tracking anchor.
- **Why**: The LEDs still to find stand out, and a third of the clutter disappears. Stride 2–6
  localized the same; stride 8 broke registration. (HISTORY 6.29)
- **Rejected**: Dimming the anchors: a dimmed blob kept 93% of its signal because blobs saturate,
  and the user saw no difference. (HISTORY 6.31) Retiring LEDs for density before they are
  localized (Phase 2 scheduling) is deferred: it would remove the features that register poses.
  (HISTORY 6.23)

### S10. Coverage feedback
- **Decision**: An LED counts as captured once the live map localizes it; before the map runs, at
  least 5 keyframes with views spread over 12° or more. On the camera, identified LEDs are green
  (localized) or yellow, and dashed rings mark the LEDs not yet captured; a vertical bar counts
  localized, partial and unseen LEDs. Below the camera, a side view from where the phone is and a
  top view turned so the user is at the bottom show the live map with the missing LEDs
  (`ScanGuide`); they turn every frame with the IMU heading, tied to the map by the registered
  keyframes. The slow-down warning starts at 600 px/s of image motion.
- **Why**: Ray spread predicts placement quality (under 3° not placed); at 1 ms exposure decode
  yield only drops from 0.44 to 0.38 up to 700 px/s, so a 300 px/s warning was too strict.
  The map lags the camera by a second or two; the IMU heading does not. (HISTORY 6.24, 6.25,
  6.28, 6.61)

### S11. Rescan is a joint solve with stored keyframes
- **Decision**: A scanned tree keeps its keyframes (`ScanKeyframes`, at most 2400, earlier scans
  thinned). A rescan's live map starts from the tree's map, LEDs already placed start dark (except
  anchors), and the final solve runs on old and new keyframes together, seeded from the live map
  with a from-scratch fallback. A different LED count refuses the rescan.
- **Why**: Two walks register into one SfM frame without alignment (598–599/600 LEDs); the old
  point-cloud merge needed gates against drift and branch shifts. (HISTORY 6.27, 6.30, 6.31)

### S12. The solve runs under a foreground service
- **Decision**: `ScanSolveService` (`specialUse`, partial wake lock) is held from Stop until the
  solve ends.
- **Why**: A solve that took 11.5 s took 226 s when the user switched apps. (HISTORY 6.32)

### S13. Raw recordings on by default
- **Decision**: In debug builds, the record toggle at the scan page's top right (on by default) writes each scan as a take
  (`x3dled-take-v1`: blobs, LED frames, capture results, IMU) that replays with
  `:core:runColorScan` and `sim.colorscan`.
- **Why**: Every real scan can become a test case (G2). (HISTORY 6.26)

### S14. Pause keeps the scan; Inspect shows it on the tree
- **Decision**: Pause stops the code and ignores frames without ending the scan; Resume continues
  the code with the next step number (steps stay consecutive) and takes frames again 150 ms later.
  Frames more than 1 s apart end every track. While paused, Inspect lights the tree by coverage:
  localized green, identified yellow, not identified red (the Trees page's "Show on tree" colors).
- **Why**: The decoder needs consecutive steps, and a track carried across a pause would join two
  LEDs that happen to sit at the same image place before and after. Seeing the missing LEDs on the
  real tree tells the user where to point next. (HISTORY 6.61)

### S15. Size from a height given at saving; the live scan needs no scale
- **Decision**: The live map's thresholds are in LED spacings (the median distance between placed
  strand neighbors, in the map's own units): an LED is localized at an uncertainty of at most
  0.11 spacing, and a gated region reaches 1.25 spacings per step plus 0.32 spacing. Only the
  final solve uses meters: it scales the map to an LED spacing (the tree's own for a rescan,
  else the last saved tree's, 9.3 cm before any). The result page shows the height of the
  lights this gives; a measured height typed over it scales the map, and the spacing it implies
  is saved with the tree (for its rescans) and as the next scan's spacing (`TreeSize`).
- **Why**: Spacing differs between strings (60 LEDs/m strips are 1.7 cm), and a wrong spacing
  sized the map several times wrong, beyond the phone tracker's search ranges. A height is easy to
  measure; a spacing from the box is the wire length, longer than the straight distance the map
  measures. On a real take (2026-12-10 10:24, LEDs going dark simulated) the live map placed the
  same LEDs with the spacing 3x too small or 5x too large; at 54x it placed half. Expressed in
  spacings, the thresholds give our string the same result as before (568 localized live, 256
  gated, 592 placed). (HISTORY 6.72)
- **Rejected**: Measuring the height with ARCore before the scan: it needs ARCore back (removed,
  S1) and a supported phone, cannot hit-test the treetop, and measures to the floor or the
  topper rather than the lights.

### S16. Drive levels and color model calibrated at the scan's start
- **Decision**: After Start, before the code runs, the tree shows all-red, all-green, all-blue
  (about 0.6 s each; frames from 0.2 s to 0.5 s in, once the tree has switched), with white balance locked
  (`ColorCalibration`). Per color, the median blurred peak of the blobs mostly of that color
  should be 150 of 255 (±15%); otherwise the drive value is changed (gamma 2.2; a third when
  saturated) and the color shown again, at most 3 rounds. The color model is fitted per color
  from the last phase's blobs: median chromaticity, covariance of the 80% nearest scaled for
  the trimming, plus a 0.0005 variance floor. The levels and model are saved in the take's
  meta.json and with the tree, and start the next scan (the tree's own for a rescan, else the
  last scan's). Too few blobs of a color (under 40) keep the levels and the default model, with
  a warning on the scan page; so does a string too dim at full drive.
- **Why**: The defaults were fitted on one string and one phone (Pixel 8a, WS2812); another
  string's color balance or brightness or another camera's color response would decode worse or
  not at all. Fitted on the sunny 2026-12-16 take's own blobs, the model identified 575 LEDs
  (571 with the default) and placed 568 (562), though the live map localized 441 (465); on the
  lab take both placed all 596 (live 587 against 580).
  At level 110/0.55 the lab take's median blurred peaks were R 158, G 116, B 168 (about half
  the blobs had saturated pixels: the halo carries the color, S4).

---

## P. Phone pose

How it works: [ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md).

### P1. Find the phone from whatever the tree shows
- **Decision**: The phone's position comes from ordinary camera frames of the animation that is
  playing: the app knows which LEDs it lit and the map knows where they are. There is no lock
  sweep: the projected GIF's "Lock view" fixes the picture's eye where the tracker has the phone.
- **Why**: The sweep was slow and broke the mood; random LED positions make a wrong pose very
  unlikely to line up by chance. Once the tracker worked on its own the sweep was redundant.
  (HISTORY 6.33, 6.34, 6.70)

### P2. The rotation sensor gives the orientation; the camera corrects it
- **Decision**: The game rotation vector gives the orientation at sensor rate (100 Hz). Camera
  fixes give the position and a correction from the sensor's world to the tree (its heading
  offset, plus its tilt error). Each camera frame is paired with the rotation at its exposure,
  from a short history. The pose shown is led by the tree's latency using the gyro.
- **Why**: The camera's fixes come at a few to 60 per second, and late; the sensor is fast but its heading
  is arbitrary per session (26° → 101° between starts) and walking throws its tilt 2–4° off.
  Pairing frames with the arrival-time rotation was several degrees off for a waved phone.
  (HISTORY 6.35, 6.36, 6.38a, 6.43)

### P3. Never a confident wrong fix
- **Decision**: A fix must match well over what a wrong pose matches by chance (from the projected
  LED density), explain a fair share of the spots inside the tree's outline, and fit the tree's
  shape (eye outside the tree's cone). The search (when the tracker is lost) also needs a
  distinct runner-up to score clearly worse, a second agreeing fix for a jump, and stricter
  shares for retries; the tracker needs its fix close to its prediction.
- **Why**: A missed frame costs a few tens of milliseconds; a wrong fix throws the beam across the
  room. In replays since HISTORY 6.38b no take has had a wrong accepted fix. (HISTORY 6.34, 6.35,
  6.38a, 6.38b)

### P4. Little smoothing
- **Decision**: New fixes are taken in quickly: eased with a 0.06 s time constant, snapping
  beyond 0.6 m.
- **Why**: The state lagging real moves costs more than the fixes' noise: slow blending caused the
  beam to shift, then drift for 1–2 s. (HISTORY 6.38b)
- **Rejected**: More smoothing, turn-rate-gated blending and down-weighting fixes while turning all
  made the beam worse. (HISTORY 6.38b, 6.42)

### P5. One tracker that carries LED identities; search only when lost
- **Decision**: Every animation that follows the phone (`LedAnimation.usesPhonePose`: Flashlight,
  Projected GIF, Depth Slice, Target Practice, Hide and Seek) shares one `PhoneTracker`, which
  tracks LED identities every frame and falls back to the search (`PassiveTracker`) when lost.
- **Why**: Per-frame tracking gives about twice the fixes per second and a third of the eye error
  of searching every frame, in simulation and on a real scan take, and worked well on the phone.
  The search-every-frame Flashlight was kept beside it for an A/B in the app, then removed.
  (HISTORY 6.43, 6.44, 6.58)

### P6. Spots are round, isolated dots
- **Decision**: Spot detection uses the Hessian of a lightly blurred brightness image: both
  eigenvalues strongly negative and similar (roundness ≥ 0.4), and isolated from a ring around
  it. The phone tracker runs it on max(R, G, B) on the GPU, with each spot's halo color.
- **Why**: In a lit room a plain local-maximum detector filled its 1,000-spot cap with edges,
  bars, needles and garland. max(R, G, B) makes the blue glow about twice as bright as luma.
  (HISTORY 6.35, 6.43)

### P7. Search on the GPU when available
- **Decision**: The search's inner loops (Hough vote, pose scoring) have GPU compute versions
  (`GlPoseScorer`); `HybridPoseScorer` sends batches of 300+ poses to the GPU.
  The search uses it, falling back to one CPU thread (`CpuPoseScorer`) if the GPU
  scorer cannot be made; with a GPU scorer the search also tries more tilts.
- **Why**: With fence polling (G6) the GPU path made searches about twice as fast (78–84 ms against
  144–200 ms on the Pixel 8a). (HISTORY 6.41, 6.42, 6.54)
- **Rejected**: A brute-force search over every pose (about 10^13 poses). (HISTORY 6.41)

### P8. Rotation timing per camera
- **Decision**: The phone tracker, on the scan's camera, reads the rotation at the first row's
  mid-exposure with no shift (`ROT_DELAY_NS` = 0).
- **Why**: That made consecutive fixes most consistent in replays of the scan take. The rotation
  timing depends on the camera: the first Flashlight's own camera fit best 35 ms earlier.
  (HISTORY 6.42, 6.43)

### P9. Each animation keeps the tree visible its own way
- **Decision**: The tracker needs a dozen or more lit LEDs in view. Each animation that follows the
  phone owns a `TrackingVisibility` policy: a faint floor on some LEDs when its picture lights too
  few, and a find glow that rises while the tracker cannot find the tree (`GlowBoost` ramp: to full
  before the first fix; after a loss, only after 3 s and to half). Glows rise gamma-evenly (W4) and
  each LED rounds at its own dither threshold. Nothing changes while no tracker runs. Besides
  this, every one has a user Glow (brightness and color), always on, which the floors tint to.
- **Why**: A dark GIF frame or a thin slice leaves too few LEDs; a dim glow is invisible in a bright
  room; a bright glow drowns the beam, so it must go soon after a fix. (HISTORY 6.36, 6.38a,
  6.38b, 6.40, 6.42, 6.44, 6.59)

### P10. Manual exposure aimed at the typical spot
- **Decision**: Auto exposure off; the median spot is kept between 70 and 200 (120 while lost),
  exposure capped at 8 ms, then ISO up to 3200.
- **Why**: The many dim glow LEDs place the phone, so the beam's few LEDs may saturate; longer
  exposures smear while the phone is waved. (HISTORY 6.35, 6.36, 6.38b)
- **Rejected**: More gain or alternating exposures: failed frames had plenty of spots. (HISTORY
  6.40)

### P11. Off screen the camera is lost; the tracker reopens it
- **Decision**: The playback service stays a `specialUse` foreground service, so Android takes
  the camera away when the app leaves the screen (or another app claims it). The tracker keeps
  running: the pose follows the rotation sensor from the last fix, and `CameraWatchdog` reopens
  the camera when it reports an error or sends no frame for 1.5 s, retrying 1 s apart, doubling to
  4 s, and at once when the camera manager says the camera may be free (the app is back on
  screen). The engine and its last fix are kept.
- **Why**: Before, the tracker never saw a frame again until playback was stopped and started.
  A camera foreground service would keep tracking off screen, but nobody aims at the tree then,
  and it adds a camera service permission and the camera indicator while the app is hidden.
  (HISTORY 6.71)

---

## A. Animations and the Play page

### A1. Animations render per LED in the tree frame
- **Decision**: `LedAnimation.render(cloud, timeSec, params, out)` computes every LED's color from
  its position and the time, into a preallocated buffer. Most animations are stateless; stateful
  ones (Snowdrift, the beam games, and those holding a tracking glow) are cleared by `reset()`;
  the beam games advance on a fixed-step clock, so they play the same however often they are
  drawn.
- **Why**: Determinism makes tests and scrubbing reproducible; no allocation per frame.
  (HISTORY 5.1, 6.45)

### A2. Each animation declares its parameters and keeps its own settings
- **Decision**: Every animation lists the parameters it uses and its defaults. The Play page shows
  only those, keeps settings per animation and saves them to `files/animation_settings.json`.
  `AnimationParametersTest` fails if a listed parameter changes nothing or an unlisted one
  changes something.
- **Why**: Changing one animation's speed changed all of them; the panel showed settings that did
  nothing. (HISTORY 6.37, 6.39)

### A3. The 3D view is rendered for the screen, the tree for the room
- **Decision**: The Play page's view uses `renderPreview` at full brightness with `PreviewBoost`
  (hue kept, brightest channel lifted by a 0.45 power), drawn in a Compose `Canvas` diorama. The
  tree's frame is rendered with the settings exactly as set. A viewpoint-dependent animation
  (the projected GIF) renders the preview for the view's camera.
- **Why**: Faint effects were invisible on screen; a Compose `Canvas` needs no GL context and runs
  under Robolectric. (HISTORY 2.5, 6.39)

### A4. Interactive animations are played with a big round button
- **Decision**: While the tree plays, a `TouchAnimation` shows a big round button (its
  `buttonLabel`) on its Play page in place of the 3D view; stopped, it shows the preview like any
  other animation. `onPress(true)` comes the moment a finger goes down on the button and
  `onPress(false)` when it lifts; the button keeps the whole touch, so sliding while holding
  neither swipes the page nor lets go.
  Depth Slice pushes while held; Hide and Seek searches (or hides) on the press. The label may
  change as the game goes (Hide and Seek's Search turns to Hide once the ball is found): the render
  loop copies it into `PlaybackState.buttonLabel` every frame.
- **Why**: Touches on the tree view had to share it with the page's swipes, so a tap could only
  be known once the finger lifted, and a thumb that drifted while holding let go (or changed
  page). (HISTORY 6.44, 6.45, 6.66, 6.67, 6.70)

### A5. GIFs are decoded by our own code
- **Decision**: `GifDecoder` (LZW, interlace, local palettes, transparency, disposal) in `:core`;
  picked GIFs are kept in `files/gifs` with the recent list and the choice.
- **Why**: It runs the same on the phone and in tests (G1). (HISTORY 6.33, 6.39)
