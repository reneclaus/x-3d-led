# Phone Tracker Algorithm: Following the Phone Frame by Frame — `x-3d-led`

Several animations draw from where the phone is and where it points: the **Flashlight** (a beam),
the **Projected GIF** (the picture is projected for the viewer's eye), **Depth Slice** (a slice
of light square to the view), and the beam games **Target Practice** and **Hide and Seek**. They
share one tracker (`LedAnimation.usesPhonePose`). It follows the phone on every camera frame from
the LEDs it has already identified, and falls back to a search (section 7) only to find the
phone when it is lost.

The search is what the first Flashlight ran on every frame (HISTORY 6.34–6.42). Tracking
identities replaced that, and the search-every-frame Flashlight was removed once the tracker
worked well on the phone (DECISIONS.md P5, HISTORY 6.58).

Why it is built this way: [DECISIONS.md](DECISIONS.md) P1–P10. The measurements and the story
behind it: [HISTORY.md](HISTORY.md) 6.34–6.45, cited below as "HISTORY 6.xx". The map it works
from comes from the [scan](ALGORITHM_SCAN.md).

Code: `android/core/.../phonetrack` (`TrackingEngine`, `IdentityTracker`, `ColorGate`,
`LatencyEstimator`, `PoseFilter`, `PhonePose`/`PhoneTracking`, `TrackingVisibility`, `SpotFrame`,
`ShownFrames`/`SentFrames`, `SpotFinder`/`ColorSpotFinder`, `FlashSim`; the search: `Search`,
`PassiveTracker`, `PassiveLocalizer`, `Hough`, `PoseScorer`, `Pnp`, `TreeCone`), shared by the phone, the replays and the simulator;
`android/app/.../playback` (`PhoneTracker`, `SpotGlPipeline`, `GlPoseScorer`) and
the scan's `ScanCamera`.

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
    I -->|lost| S["Search thread: PassiveTracker<br/>(Hough seeds, polish, refine)"]
    S -->|adopt| I
    I --> F["PoseFilter: sensor orientation x correction,<br/>position eased in, led by the latency"]
    R["Game rotation vector + gyro (100 Hz)"] --> F
    F --> P["PhoneTracking.pose (sensor rate)"]
    P --> AN
```

## 1. What is solved for

Known: the tree map (every LED's position, meters, z up; DECISIONS.md G5), which LEDs were lit
and how brightly (the playback loop records every frame it sends in `SentFrames`), and the
rotation sensor's orientation of the phone. Not known: the phone's position, and how the sensor's
world frame sits in the tree's (the game rotation vector's heading is arbitrary and changes on
every start; its tilt is good to a few degrees, worse while walking). Here every fix solves the
full camera pose, and keeps:

- the **eye** (camera center, tree frame) and its velocity;
- the **correction** `corr`, a rotation from the sensor's world frame to the tree's. The camera's
  axes in the tree frame are `corr · axes(rot)`. It absorbs the sensor's heading offset and its
  tilt error together.

Between fixes the orientation comes from the sensor turned by `corr`, so the pose updates at the
sensor's rate (DECISIONS.md P2).

## 2. Camera and spots

- **Camera** (`ScanCamera`, the scan's): 60 fps; a 4:3 size near 1440x1080 if the phone streams
  one at 60 fps, else 1920x1080. Manual exposure: every 400 ms (250 ms while lost) the median
  peak of the strongest spots (up to 300; mostly glow LEDs, as the beam's few may saturate) is
  stepped by 0.7× or 1.4× to stay between 70 and 200 (120 and 200 while lost). Exposure time
  stops at 8 ms (a waved phone smears longer ones), then ISO rises from 800 to 3200
  (DECISIONS.md P10).
- **Camera lost**: Android takes the camera away while the app is off screen or another app
  claims it. `CameraWatchdog` reopens it (same GPU pipeline, same exposure, the engine keeps
  its last fix) when it reports an error or sends no frame for 1.5 s: attempts 1 s apart,
  doubling to 4 s, and at once when the camera manager reports the camera free or access
  priorities changed. Meanwhile the pose follows the rotation sensor (DECISIONS.md P11).
- **GPU** (`SpotGlPipeline`, one GL thread at display priority): the camera's OES texture is
  copied to RGBA in sensor orientation, reduced to a half-resolution max(R, G, B) image and
  blurred (binomial). The round-dot test (`SpotFinder`, DECISIONS.md P6) runs on it: both
  Hessian eigenvalues strongly negative (the weaker at least 5 brightness units per pixel²) and
  alike (weaker/stronger ≥ 0.4), since edges and bars curve one way only; isolated (the ring 3 px
  out stays at least 30% of the contrast below the center, which drops bar ends and bead
  strings); a local maximum within 2 px, at least 8% of the frame's 98th-percentile strength; at
  most 1,000 spots, strongest first. Each candidate gets its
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
| Better than chance | inliers ≥ 2 × chance + 10 (chance as in the search, 7.6, from the projected LED density) |
| Close to the prediction | orientation within 4°; position within 0.15 m + 2 m/s × time since the last fix (at most 0.5 s) |
| Plausible | outside the tree's cone (`TreeCone`, less 5 cm), at least 0.1 m and at most 8 m from the trunk axis |

The share is 15%, not the search's 20%: 25% rejected good frames in cluttered parts of the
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
(`LocalSearch`) runs a `PassiveTracker` on the frame's undistorted spots, seen through an ideal
pinhole with the same focal length. On the phone it runs on its own thread (`ThreadSearchRunner`,
with its own performance hint), so tracking never waits for it; it scores on the GPU
(`HybridPoseScorer`), or on the CPU if the GPU scorer cannot be made.

The search's spots are ordered for its Hough vote, which pairs the strongest spots with the
brightest LEDs: when the beam is on and the color gate is active, spots of the beam's color come
first.

When a search finishes and the tracker is still lost, its pose is **adopted**: tracking resumes
from it on the next frame, with no carried identities.

The search does not know which spot is which LED. It solves for the eye (azimuth `az` and
distance `d` from the trunk, height `h`) and the heading offset `yaw` between the sensor's world
frame and the tree's; refinement then frees all six degrees of freedom. An LED's projection
depends on all four unknowns at once, and with up to 600 LEDs lit, a spot's nearest projected LED
is usually the wrong one unless the pose is already within a few pixels. So it goes coarse to
fine: seeds from a vote, a grid polish with a gate, then nearest-neighbor refinement.

### 7.1 Lit LEDs and voters

Each LED's level is its brightest channel while the frame was taken (section 3); at least 6
counts as lit. When a few LEDs are much brighter than the rest (the beam over the glow), only they
vote in the Hough search: LEDs at half the top level or more, if there are at least 30, no more
than 80% of the lit LEDs, and the top level is at least 8× the median of the other lit LEDs.
Otherwise all lit LEDs vote (HISTORY 6.35, 6.40).

### 7.2 Stages (`PassiveLocalizer.locate`)

Up to three stages, cheapest first; each stops as soon as a candidate passes the acceptance test
(7.6).

- **From the last fix**: while the search's last fix is under 1.5 s old, a seed at that eye and
  heading, under the sensor's new orientation, is polished (7.4), and the three best distinct
  cells of the first round are each refined (7.5).
- **Near the last fix**: while it is under 4 s old, a Hough vote restricted to azimuth ±30°
  around it, distance within ×1.6, heading within ±8° of the session's. Its best 6 cells are
  polished and the best 4 refined.
- **Full search**: Hough seeds and whole-tree seeds (7.3), polished and refined.

### 7.3 Seeds

**Hough vote.** For an eye at azimuth `az` and distance `d` from the trunk, a spot `i` and an LED
`j` can only be the same light at one height and one heading:

- the spot's elevation `el_i` (known from the sensor's tilt, whatever the heading) fixes the
  height, `h = z_j - rho_j tan(el_i)`, with `rho_j` the LED's horizontal distance from the eye;
- the bearings fix the heading, `yaw = br_j - br_i`.

Every spot–LED pair votes, and at the right `(az, d)` the true pairs pile up in one `(h, yaw)`
cell. This works however much of the tree is in view.

- Grid: azimuth every 3°; distance 0.2–5 m in steps of ×1.15; height −0.3 to 2.6 m every 6 cm;
  heading every 1.5°.
- At most the 100 strongest spots and 300 voters (an even sample).
- An LED only votes for eyes on its side of the tree: at most 5 cm behind the trunk as seen from
  there (most far-side LEDs are hidden by branches).
- Distances from which the whole tree would look smaller than the spots' spread (their middle
  80%, plus 4°) are skipped, and so are eye positions inside the tree's outline (7.7).
- A cell's score is its best `(h, yaw)` bin compared with 14 heading bins on each side. The best
  16 cells, at most one per 4° of azimuth and ×1.22 of distance, become seeds.
- Once the session has a heading (7.8), only headings within ±15° of it are voted for.
- On the GPU (`GlPoseScorer.vote`): one work group per `(az, d)` cell with the `(h, yaw)`
  accumulator in shared memory as 16-bit counters, for up to 320 voters.

**Whole-tree seeds.** Six more seeds assume the whole tree is in view: for each azimuth (1° steps)
the distance is set from the spots' elevation spread, the height from their median elevation and
the heading from their median bearing, at 5 distance multipliers (0.86–1.15). These 1,800
hypotheses are scored with an 8 px gate, and the best 6, at most one per 4° of azimuth, are kept.

### 7.4 Polish

Around each seed, a grid of 3 azimuths × 5 distances × 5 heights × 5 headings (375 poses), scored
with a 5 px gate; then the same around the best cell at half the steps and a 3.5 px gate. Steps:
1.5° of azimuth (the heading turns with it), 4% of distance, 5 cm of height, 0.4° of heading. All
seeds' grids are scored in one batch per round, each pose with its own seed's gate.

Without the polish, refining straight from the seeds failed with every LED lit: matching from tens
of pixels off locks onto the wrong neighbors (HISTORY 6.34).

**Scoring many poses** (`PoseScorer`): the frame becomes a label map at 2 px cells, each cell
within the gate of a spot holding that spot and its distance to it. Scoring a pose is one
projection and one lookup per lit LED, with a bit set per pose so each spot counts once; because
each label carries its distance, poses can be scored with gates of their own in one batch.
`GlPoseScorer` runs one GLES 3.1 work group per pose; `HybridPoseScorer` sends batches of 300 or
more to the GPU and smaller ones to `CpuPoseScorer` on one thread. Tests, replays and the
simulator score on the CPU. GPU results are polled, never waited on (DECISIONS.md G6).

### 7.5 Refine and tilt retry

The best 4 polished cells: match each spot to the nearest projected lit LED within a gate, solve
the full 6-DoF pose by Gauss-Newton (`Pnp.refine`, Huber), repeat with gates 8, 5, 4 and 4 px.
Close up the gates widen: the map is good to about 8 mm, which is more pixels the closer the
camera is, so every gate is scaled by `fx · 8 mm / distance / 4 px`, between 1× and 2.5×.

The polish holds the sensor's tilt. With a tilt a degree or more off, close up, it moves the eye
to make up for it, and the refinement's gates then hold the wrong match set. So when no candidate
passes, the best polished cell is polished and refined again from 8 tilts 2° off the sensor's;
with a GPU scorer, the best 4 cells are retried from two rings of tilts (2° and 4°)
(HISTORY 6.40, 6.41).

### 7.6 Accepting a search's fix

The best candidate (most inliers, then lowest RMS) is accepted only if (DECISIONS.md P3):

| Test | Rule |
|---|---|
| Enough matches | at least 12 spots within the inlier gate (4 px, widened close up) |
| A fair share of the tree | at least 20% of the spots inside the tree's outline (the box around the projected lit LEDs, 4% larger) |
| Better than chance | inliers ≥ 2.5 × chance + 12, where chance = spots in the outline × (projected LEDs in view × gate area / outline area) |
| Unambiguous | the best pose more than 0.6 m away has at most 80% of the inliers |
| Tight | RMS ≤ 3 px (scaled with the gate) |
| Plausible | the eye is outside the tree's cone and within 8 m (7.7) |

### 7.7 Where the eye may be (`TreeCone`)

Per eighth of the tree's height, the radius that 90% of its LEDs lie within. The eye must be at
least that radius less 5 cm from the trunk axis at its own height, at least 0.1 m, and at most
8 m (HISTORY 6.40). The tracker's own acceptance (4.5) uses the same cone.

### 7.8 The search session (`PassiveTracker`)

One `PassiveTracker` lives as long as the phone tracker runs, so what one search learned narrows
the next:

- Each search tries the stages near the last fix at the sensor's pitch, then 3° up and 3° down
  (only with at least 30 spots); the full search takes the three pitches in turn, one per search.
- **Session heading**: once found, searches only look within ±15° of the smoothed heading. Every
  4th failed search looks everywhere, in case the first fix was wrong.
- **Stricter retries**: a fix from a pitch retry or from the search near the last fix must
  explain 30% of the spots in the outline (not 20%): more tries give wrong poses more chances.
- **Jumps**: a fix more than 0.5 m from the session's position (while its last fix is under
  1.5 s old), or with a heading more than 15° off, is held until a second search agrees with it
  (within 0.3 m and 15°).
- **Tilt correction**: each fix moves a correction 0.7 of the way to the tilt it measured, capped
  at 8°, fading with a 3 s time constant; later searches start from it.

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
| Flashlight, Target Practice, Hide and Seek | the find ramp alone, raising their own glow (the Glow parameters) |
| Projected GIF | below 60 lit LEDs, 35% of the LEDs keep a floor of 22 in the glow's color, rising to 70 while lost |
| Depth Slice | below 80 lit LEDs, 60% of the LEDs outside the slice glow at 40 in the glow's color, up to 90 while lost |

Every one of these also has its own Glow (brightness and color, ANIMATIONS.md), drawn always,
also in the 3D view: the floors above only add to it when the picture lights too few LEDs.

## 10. Lock view

The projected GIF's "Lock view" button takes the tracker's current position for the phone as the
picture's eye and stops the tracker until **Unlock view** (HISTORY 6.70). The radar-sweep lock
that used to find the phone for it (HISTORY 6.33) was removed then.

## 11. Results

**Simulator** (`FlashSim`; 20 s per scenario: mixed, which turns away from the tree; wave; walk;
close; fast; HISTORY 6.43–6.45): 54–60 fixes per second, eye error 0.3–0.7 cm (median), beam miss
while walking 0.7° (median), no wrong fixes. Under Depth Slice, GIF, Target Practice and Hide and
Seek content the results are the same. The search-every-frame Flashlight it replaced managed
28–30 fixes per second, 1.1–2.5 cm and 3.6° in the same runs.

**Real camera data**: scan take 105600 (114 s at 60 fps; real spots, rotation sensor, per-frame
intrinsics and sent frames; truth from the scan's keyframes registered to the map), with 5 mm of
noise added to the map:

- 5536 frames fixed (48 a second), 655 of 708 truth keyframes, eye error 0.5 cm median (p90 1.0).
  None wrong. (The search on every frame: 2140 frames, 357 keyframes, 1.6 cm.)
- With 30% of spots dropped, 40 false spots per frame and 3° of tilt error: 3865 fixes, 0.6 cm,
  none wrong.

Desktop time per frame: 1.5–2 ms (2–5 ms in the simulator, with more spots). A search on the
Pixel 8a takes about 80 ms with the GPU scorer and voter (HISTORY 6.42).

**On the phone**: the user found it worked well (HISTORY 6.58).

## Tools

The real scan take and phone recording tools **need your own scans** (no recordings are in the
repository). The simulator runs on any tree map, such as
`android/core/src/test/resources/phonetrack/tree-dec10.json`.

- **Simulator**: `./gradlew :core:runTrackSim --args="<tree.json> [--scenario mixed|wave|walk|close|fast|all]
  [--seconds S] [--seeds N] [--fps F] [--no-color] [--search-delay ms|measured]
  [--tilt deg] [--map-err m] [--latency ms] [--content flashlight|slice|gif|target|seek]"`.
  The real tree map, a Pixel-like lens, rolling shutter, latency jitter, a sensor with heading
  offset, tilt error and lag, color crosstalk, occlusion, clutter, flicker, auto-exposure and
  saturation; the animation's frames are rendered and fed back.
- **Real scan take**: `./gradlew :core:runTrackScan --args="<take> [dump.json] [--map-err m]
  [--drop p] [--clutter n] [--every k] [--tilt deg] [--rot-delay ms]"`.
- **Phone recordings**: a long press on the tree locator light on the Play page (debug builds,
  shown for the animations that follow the phone) writes
  `files/flashlight/track_<stamp>/` (`spots.bin.gz`: each frame's spots before undistortion with
  timing, rotation and intrinsics; `sent.bin.gz`; `tree.json`; `outcomes.csv`). Replay with
  `./gradlew :core:runTrackReplay --args="<dir> [--orientation 90] [--search-delay ms] [--verbose]"`.
- **Search diagnostics** (environment, for replays and the simulator): `PL_DEBUG=1` prints the
  search's stage timings and seeds, `PL_TILT=1` each fix's tilt residual, and
  `PL_TRUTH=az,d,h,yawDeg` what the Hough vote made of a known pose.
- **On the phone**: the debug APK's `com.reneclaus.x3dled.app.bench.PoseScorerBench` times the search with
  the CPU and GPU scorers (`adb push` the APK to `/data/local/tmp`, then
  `CLASSPATH=/data/local/tmp/app-debug.apk app_process / com.reneclaus.x3dled.app.bench.PoseScorerBench`).
- `adb logcat -s PhoneTracker` prints fps, track and search times, latency and mode.
- `TrackSimTest` runs the simulator in the unit tests.
