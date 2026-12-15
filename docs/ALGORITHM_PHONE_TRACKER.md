# Phone Tracker Algorithm: Following the Phone Frame by Frame — `x-3d-led`

Several animations draw from where the phone is and where it points: **Flashlight 2** (a beam),
the **Projected GIF** (the picture is projected for the viewer's eye), **Depth Slice** (a slice
of light square to the view), and the beam games **Target Practice** and **Hide and Seek**. They
share one tracker (`LedAnimation.usesPhonePose`). It follows the phone on every camera frame from
the LEDs it has already identified, and falls back to the
[Flashlight's search](ALGORITHM_FLASHLIGHT.md) only to find the phone when it is lost.

The original Flashlight keeps its own search-every-frame tracker for comparison. Once this one
holds up on the phone, Flashlight 2 replaces it (DECISIONS.md P5). **Status**: the core algorithm
is tested in a simulator and on a real scan take; the phone side (camera, GPU pipeline, timing,
exposure, touch) is compile-checked only (HISTORY 6.43–6.45).

Why it is built this way: [DECISIONS.md](DECISIONS.md) P1–P10. The measurements and the story
behind it: [HISTORY.md](HISTORY.md) 6.43–6.45, cited below as "HISTORY 6.xx". The map it works
from comes from the [scan](ALGORITHM_SCAN.md).

Code: `android/core/.../phonetrack` (`TrackingEngine`, `IdentityTracker`, `ColorGate`,
`LatencyEstimator`, `PoseFilter`, `PhonePose`/`PhoneTracking`, `TrackingVisibility`, `Search`,
`SpotFrame`, `ShownFrames`, `ColorSpotFinder`, `FlashSim`), shared by the phone, the replays and
the simulator; `android/app/.../playback` (`PhoneTracker`, `SpotGlPipeline`) and the scan's
`ScanCamera`.

## Pipeline Overview

```mermaid
flowchart TD
    AN["Animation that follows the phone<br/>(+ its TrackingVisibility glow)"] --> W["WLED (DDP), frames recorded in SentFrames"]
    W --> T["The tree"]
    T --> C["ScanCamera: 60 fps, manual exposure"]
    C --> G["SpotGlPipeline (GPU): round dots on max(R,G,B),<br/>peak and halo color"]
    G --> U["SpotFrame: undistorted with the frame's own intrinsics,<br/>mid-exposure time, rotation at exposure"]
    U --> E["TrackingEngine.onFrame"]
    W --> L["LitInfo: what each LED showed during the exposure<br/>(LatencyEstimator's latency)"]
    L --> E
    E --> I["IdentityTracker: predict, project, pair (carried identities,<br/>color gate, rolling shutter), refine 6-DoF, accept"]
    I -->|lost| S["Search thread: the Flashlight's PassiveTracker"]
    S -->|adopt| I
    I --> F["PoseFilter: sensor orientation x correction,<br/>position eased in, led by the latency"]
    R["Game rotation vector + gyro (100 Hz)"] --> F
    F --> P["PhoneTracking.pose (sensor rate)"]
    P --> AN
```

## 1. What is solved for

As for the Flashlight, the map, the sent frames and the rotation sensor are known; the phone's
position and how the sensor's world frame sits in the tree's are not. Here every fix solves the
full camera pose, and keeps:

- the **eye** (camera center, tree frame) and its velocity;
- the **correction** `corr`, a rotation from the sensor's world frame to the tree's. The camera's
  axes in the tree frame are `corr · axes(rot)`. It absorbs the sensor's heading offset and its
  tilt error together.

Between fixes the orientation comes from the sensor turned by `corr`, so the pose updates at the
sensor's rate (DECISIONS.md P2).

## 2. Camera and spots

- **Camera** (`ScanCamera`, the scan's): 60 fps; a 4:3 size near 1440x1080 if the phone streams
  one at 60 fps, else 1920x1080. Manual exposure controlled as the Flashlight's (median spot
  between 70 and 200, 120 while lost; at most 8 ms, then ISO 800–3200; DECISIONS.md P10).
- **GPU** (`SpotGlPipeline`, one GL thread at display priority): the camera's OES texture is
  copied to RGBA in sensor orientation, reduced to a half-resolution max(R, G, B) image and
  blurred (binomial). The Flashlight's round-dot test runs on it (both Hessian eigenvalues
  strongly negative and alike, isolated, local maximum; DECISIONS.md P6). Each candidate gets its
  peak and its **halo color** (mean of the unsaturated pixels above half its height, as the
  scan's detector). The CPU keeps the strong ones (`ColorSpotFinder.select`).
  `ColorSpotFinder` is the CPU reference for tests, replays and the simulator.
- Results are read when the GPU's fence has signaled, polled every 2 ms; while all buffers are in
  flight a new frame is dropped (DECISIONS.md G6).
- **SpotFrame**: each spot is undistorted with the lens calibration the camera reports for that
  frame (the focal length breathes with focus). The frame's time is the middle row's
  mid-exposure. Its rotation is the sensor's at the first row's mid-exposure, interpolated in a
  64-reading history, with no further shift (DECISIONS.md P8).

## 3. What the tree showed (`LitInfo`, `ShownFrames`)

Per frame, from the frames recorded as sent and the current latency estimate (section 6):

- each LED's **level**: its brightest channel over the frame's exposure window (plus rolling
  readout and 8 ms of slack on each side), shifted by the latency. At least 6 counts as lit.
- its **color** at mid-exposure, marked **ambiguous** if it changed color or brightness during
  the window. Ambiguous LEDs skip the color gate and teach nothing.

## 4. Tracking one frame (`IdentityTracker.track`)

### 4.1 Predict

From the last fix: the eye carried along its velocity (for at most 0.15 s), and the orientation
`corr · axes(rot)` from this frame's sensor reading.

Two angular gates follow from it (normalized image units, i.e. radians):

- **inlier gate** = 1.5 mrad (detection and lens error) + 6 mm / distance (the map's error);
- **prediction gate** = the inlier gate + (1 cm + 0.8 m/s × time since the last fix, at most
  0.3 s) / distance + 4 mrad, capped at 80 mrad.

### 4.2 Project

The lit LEDs are projected into the frame (with a 5% margin around its edges). Each projection
is also:

- moved along the LED's predicted image velocity to its row's exposure time (**rolling shutter**:
  rows are read about 15–18 ms apart; the velocity comes from the gyro's turn rate and the
  tracker's velocity), and
- moved by that LED's recent **residual** (observed minus projected, blended 0.5 per fix and
  trusted for 0.5 s), which is mostly the map's own error and the same from frame to frame.

### 4.3 Pair

Spots are tracked frame to frame by the scan's `BlobTracker` (6 px tight, 60 px coarse radius,
3-frame gaps). A spot whose track had an LED **keeps it** while that LED projects within the
gate: a spot that was LED 312 stays LED 312, so a prediction that is off by more than the LEDs'
spacing cannot swap neighbors. Other spots pair with their nearest projected LED only if the
second nearest is at least 1.6× as far, and, once the color gate is on, only if the colors fit
(section 5). Each LED takes at most one spot.

If the prediction is uncertain (prediction gate over 2.5× the inlier gate, as after a search, a
fast turn or a step) and fewer than 20 spots carry an LED, a **shift vote** comes first: every
spot votes for its offsets to the projected LEDs within the gate, and the winning image shift
(the whole picture moves together) is applied before pairing, with the gate cut to 3× the inlier
gate.

### 4.4 Refine

Three rounds of pairing and 6-DoF Gauss-Newton (`Pnp.refine`, Huber), on the spots moved back to
mid-frame time:

1. at the prediction gate, carried identities first, new pairs only with a clearly nearest LED;
2. at 2–3× the inlier gate, carried first;
3. at the inlier gate.

The color gate applies in every round; if it leaves fewer than 6 pairs in the first, it is
dropped for the frame and pairing repeats on position alone.

Carried identities keep priority after refining too: pairing by nearest projection alone gave 25%
fewer fixes in the simulator.

### 4.5 Accept

| Test | Rule |
|---|---|
| Enough matches | at least 10 inliers |
| A fair share of the tree | at least 15% of the spots inside the tree's outline (the box around the projected lit LEDs, 4% larger) |
| Better than chance | inliers ≥ 2 × chance + 10 (chance as in the Flashlight, from the projected LED density) |
| Close to the prediction | orientation within 4°; position within 0.15 m + 2 m/s × time since the last fix (at most 0.5 s) |
| Plausible | outside the tree's cone (`TreeCone`, less 5 cm), at least 0.1 m and at most 8 m from the trunk axis |

The share is 15%, not the Flashlight's 20%: 25% rejected good frames in cluttered parts of the
scan take (5333 → 5536 fixes, still none wrong) (HISTORY 6.43).

On a fix, the inliers' tracks keep their LEDs, paired tracks that are not inliers lose theirs,
the residuals are updated, `corr` is re-measured from the refined pose, and the velocity is
blended (0.3 per fix, at most 2 m/s, when fixes are 5–150 ms apart).

After 5 frames without a fix, or 0.3 s, the tracker is **lost**.

## 5. Color gate (`ColorGate`)

Works for any animation, without knowing its colors in advance:

- It learns a 3x3 linear map from the sent color (linear light: WLED streams without gamma,
  DECISIONS.md W4) to the camera's color, by least squares over confirmed pairs, forgetting
  slowly (0.998 per pair) so it follows white balance and exposure.
- It turns itself on after 150 confirmed pairs once it would keep at least 92% of the recent ones,
  and then rejects pairings more than 0.09 apart in rg chromaticity.
- Saturated spots (any channel ≥ 245), LEDs sent dimmer than 10, and ambiguous LEDs are always
  allowed.
- If it leaves fewer than 6 pairs in a frame, that frame pairs by position alone: a gate learned
  under other colors must not stop tracking (HISTORY 6.44).

## 6. Latency (`LatencyEstimator`)

How long the tree takes to show a frame after it is sent, measured from the identified spots:

- When an LED's sent brightness changes (the beam moving over the tree), its spot's brightness
  follows that long later. Each identified LED's change in spot peak between consecutive
  observations is correlated with the change in what it was sent, at candidate latencies 0–150 ms
  in 5 ms steps. What all LEDs share (exposure, the phone moving) is taken out by the median
  change of the LEDs whose sent level did not change.
- It learns from every 3rd frame, forgets with a half-life of about 10 s, and needs 200
  informative changes. The default 35 ms holds unless another candidate correlates clearly better
  (by 0.04, and at least 0.2 overall).
- Correlating brightness across LEDs within a frame (the first version) favored long latencies:
  brightness depends on distance and saturation, and a slowly moving beam lit the same LEDs long
  before (HISTORY 6.43).

The pose is led by the latency plus 15 ms (`TrackingEngine.leadSec`).

## 7. When lost: the search

`TrackingEngine` hands a lost frame with at least 12 spots to the search if it is free. The search
(`LocalSearch`) is the Flashlight's `PassiveTracker` (Hough seeds, polish, refine, acceptance,
second agreeing fix; [ALGORITHM_FLASHLIGHT.md](ALGORITHM_FLASHLIGHT.md) 5–7) on the frame's
undistorted spots, seen through an ideal pinhole with the same focal length. On the phone it runs
on its own thread (`ThreadSearchRunner`, with its own performance hint), so tracking never waits
for it; it scores on the GPU (`HybridPoseScorer`), or on the CPU if the GPU scorer cannot be made.

The search's spots are ordered for its Hough vote, which pairs the strongest spots with the
brightest LEDs: when the beam is on and the color gate is active, spots of the beam's color come
first.

When a search finishes and the tracker is still lost, its pose is **adopted**: tracking resumes
from it on the next frame, with no carried identities.

## 8. The pose for animations (`PoseFilter`, `PhoneTracking`)

- A sensor thread reads the game rotation vector and gyroscope at 100 Hz. `PoseFilter.pose` gives
  the orientation as the sensor's reading, led by the gyro for the lead time (latency + 15 ms),
  turned by `corr`.
- Each fix sets a target for `corr` and the eye; both are eased in with a 0.06 s time constant. A
  fix more than 0.6 m from the current position (a re-acquisition) is taken at once. The position
  is carried along the fix's velocity for up to 0.2 s, plus the lead and the easing's own lag.
- `PhoneTracker` publishes the result in `PhoneTracking` at sensor rate as a `PhonePose`: eye,
  device-to-tree rotation (view, up and right directions), velocity and the time since the last
  fix, with a state: **off** (no tracker), **searching** (no fix yet), **tracking** (a recent
  fix), **holding** (the last position holds, the orientation follows the sensor).
- `PlaybackController` runs the tracker while an animation with `usesPhonePose` plays, and keeps
  it running, with its fix, when switching between two of them.

## 9. Keeping the tree visible (`TrackingVisibility`)

The tracker needs a dozen or more lit LEDs in view to follow the phone, and more to find it. Each
animation owns a policy (DECISIONS.md P9):

- a **floor**: chosen LEDs keep a faint level while the tracker runs, optionally only when the
  picture lights fewer than `minLit` LEDs (eased in and out over 0.4 s);
- a **find glow** that rises while the tracker cannot find the tree (the `GlowBoost` ramp: to full
  before the first fix after a delay; after a loss, only after 3 s and to half) and falls quickly
  after a fix;
- on all LEDs or a scattered share; `MAX` or `ADD` blend; per-LED weight and tint;
- nothing while no tracker runs, so the 3D view and stills are untouched.

| Animation | Policy |
|---|---|
| Flashlight 2, Target Practice, Hide and Seek | the find ramp alone, raising their own background glow |
| Projected GIF | below 60 lit LEDs, 35% of the LEDs keep a neutral floor of 22, rising to 70 while lost |
| Depth Slice | below 80 lit LEDs, 60% of the LEDs outside the slice glow at 40 in the slice's colors, up to 90 while lost |

## 10. Lock view (the sweep)

The projected GIF's "Lock view" button plays a radar-style sweep (`LockSweep`) and reads it with
the camera (`LockTracker`, `LockDecoder`): after a dark lead-in, a beam turns clockwise and back,
then a plane rises and falls (1.5 s passes, 0.4 s dark gaps). Each image spot's peak times give
its LED's azimuth and height, which identify it; the forward/back pairs cancel the strip-to-camera
delay. PnP with RANSAC gives the pose. A lock sets the GIF's eye and **pins** the phone tracker
(`TrackingEngine.pin`) at that position and heading. HISTORY 6.33 records synthetic tests only.

## 11. Results

**Simulator** (`FlashSim`; 20 s per scenario: mixed, which turns away from the tree; wave; walk;
close; fast), against the original Flashlight run at its phone timings (HISTORY 6.43–6.45):

| | Flashlight | Phone tracker |
|---|---|---|
| Fixes per second | 28–30 | 54–60 |
| Eye error (median) | 1.1–2.5 cm | 0.3–0.7 cm |
| Beam miss, walking (median) | 3.6° | 0.7° |
| Wrong fixes | none | none |

Under Depth Slice, GIF, Target Practice and Hide and Seek content the phone tracker's results are
the same (54–60 fixes per second, 0.3–0.7 cm, none wrong).

**Real camera data**: scan take 105600 (114 s at 60 fps; real spots, rotation sensor, per-frame
intrinsics and sent frames; truth from the scan's keyframes registered to the map), with 5 mm of
noise added to the map:

- Flashlight: 2140 frames fixed (19 a second at its 30 fps), 357 of 708 truth keyframes, eye error
  1.6 cm median (p90 2.6).
- Phone tracker: 5536 frames (48 a second), 655 keyframes, 0.5 cm (p90 1.0). None wrong.
- With 30% of spots dropped, 40 false spots per frame and 3° of tilt error: 3865 fixes, 0.6 cm,
  none wrong.

Desktop time per frame: 1.5–2 ms (2–5 ms in the simulator, with more spots).

## Tools

- **Simulator**: `./gradlew :core:runTrackSim --args="<tree.json> [--scenario mixed|wave|walk|close|fast|all]
  [--seconds S] [--seeds N] [--fps F] [--both] [--old] [--no-color] [--search-delay ms|measured]
  [--tilt deg] [--map-err m] [--latency ms] [--content flashlight|slice|gif|target|seek]"`.
  The real tree map, a Pixel-like lens, rolling shutter, latency jitter, a sensor with heading
  offset, tilt error and lag, color crosstalk, occlusion, clutter, flicker, auto-exposure and
  saturation; the animation's frames are rendered and fed back. `--both` runs the original
  Flashlight beside it.
- **Real scan take**: `./gradlew :core:runTrackScan --args="<take> [dump.json] [--map-err m]
  [--drop p] [--clutter n] [--every k] [--tilt deg] [--rot-delay ms] [--old]"`.
- **Phone recordings**: a long press on the tree locator light on the Play page (debug builds,
  shown for the animations that follow the phone) writes
  `files/flashlight/track_<stamp>/` (`spots.bin.gz`: each frame's spots before undistortion with
  timing, rotation and intrinsics; `sent.bin.gz`; `tree.json`; `outcomes.csv`). Replay with
  `./gradlew :core:runTrackReplay --args="<dir> [--orientation 90] [--search-delay ms] [--verbose]"`.
- `TrackSimTest` runs the simulator in the unit tests.
