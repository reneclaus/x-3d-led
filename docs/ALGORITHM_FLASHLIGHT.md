# Flashlight Algorithm: Finding the Phone by Search — `x-3d-led`

The **Flashlight** animation lights the tree like a flashlight from wherever the phone points. To do
that it must know where the phone is, in the tree's frame, while the viewer walks around. It
finds out from ordinary camera frames of the tree as it plays: the app knows which LEDs it lit
and the scanned map knows where they are, but not which spot in the image is which LED. This
document describes that **passive localization**: a search on every processed frame.

The newer [phone tracker](ALGORITHM_PHONE_TRACKER.md) (Flashlight 2 and the other animations that
follow the phone) tracks LED identities from frame to frame instead, and uses this search only to
find the phone when it is lost. The two run side by side until the phone tracker is proven on the
phone (DECISIONS.md P5).

Why it is built this way: [DECISIONS.md](DECISIONS.md) P1–P10. The measurements and the story
behind it: [HISTORY.md](HISTORY.md) 6.34–6.42, cited below as "HISTORY 6.xx". The map it works
from comes from the [scan](ALGORITHM_SCAN.md).

Code: `android/core/.../flashlight` (`PassiveLocalizer`, `PassiveTracker`, `SpotFinder`,
`PoseScorer`, `Hough`, `TreeCone`, `GlowBoost`, `FlashlightPose`), shared by the phone and the
desktop replay; `android/app/.../playback` (`FlashlightTracker`, `LumaCamera`, `GlPoseScorer`).

## Pipeline Overview

```mermaid
flowchart TD
    A["FlashlightAnimation: beam over a dim glow<br/>(frames recorded in SentFrames)"] --> W["WLED (DDP)"]
    W --> T["The tree"]
    T --> C["LumaCamera: 1280x960 luma, manual exposure"]
    C --> S["SpotFinder: round, isolated dots<br/>(2x downsampled)"]
    R["Game rotation vector (100 Hz)<br/>history, read 35 ms before mid-exposure"] --> L
    A --> LIT["Lit LEDs 0.03-0.5 s before the frame<br/>(and the beam's bright ones)"]
    S --> L["PassiveLocalizer.locate<br/>track / search near / full search"]
    LIT --> L
    L --> P["PassiveTracker: session heading, pitch retries,<br/>jump check, blending, tilt correction"]
    P --> F["FlashlightPose: sensor orientation led 50 ms by the gyro,<br/>position, heading and tilt eased in"]
    R --> F
    F --> A
    P --> G["GlowBoost: raise the glow until the tree is found"]
    G --> A
```

## 1. What is known and what is solved for

- **Known**: the tree map (every LED's position, meters, z up; DECISIONS.md G5), which LEDs were
  lit and how brightly (the playback loop records every frame it sends in `SentFrames`), and the
  rotation sensor's orientation of the phone.
- **Not known**: the phone's position, and the sensor's heading. The game rotation vector's
  heading is arbitrary and changes on every start; its tilt (gravity) is good to a few degrees,
  worse while walking.
- **Solved for**: the eye position (azimuth `az` and distance `d` from the trunk, height `h`) and
  the heading offset `yaw` between the sensor's world frame and the tree's. Refinement then frees
  all six degrees of freedom, and what it finds beyond the sensor's tilt is kept as a **tilt
  correction**.

An LED's projection depends on all four unknowns at once, and with up to 600 LEDs lit, a spot's
nearest projected LED is usually the wrong one unless the pose is already within a few pixels.
So the search goes coarse to fine: seeds from a vote, a grid polish with a gate, then
nearest-neighbor refinement.

## 2. Camera and exposure

`LumaCamera`: the back camera's 4:3 stream nearest 1280 wide (1280x960), luma only, auto exposure
off. `FlashlightTracker` controls the exposure (DECISIONS.md P10):

- Starts at 6 ms, ISO 800. Every 400 ms (250 ms while lost) it looks at the median peak of the
  frame's spots (up to 300) and steps the light by 0.7× or 1.4× to keep it between 70 and 200
  (120 and 200 after a second without a fix).
- Exposure time stops at 8 ms (a waved phone smears longer ones); beyond that ISO rises to 3200.
- The median is mostly glow LEDs: the beam's few LEDs may saturate.

## 3. Spots

`SpotFinder` on the 2× box-downsampled luma image (DECISIONS.md P6):

1. A light blur (about one pixel).
2. The Hessian at each pixel: both eigenvalues strongly negative (the weaker at least 5 brightness
   units per pixel²) and alike (weaker/stronger ≥ 0.4). Edges and bars curve one way only.
3. Isolation: the ring 3 px out stays at least 30% of the contrast below the center (drops bar
   ends and bead strings).
4. A local maximum within 2 px, at least 8% of the frame's 98th-percentile strength.
5. At most 1,000 spots, strongest first.

In a daylight room this gives 100–500 spots, mostly LEDs (HISTORY 6.35).

## 4. Frame time, rotation and lit LEDs

- Each frame is paired with the rotation from a 64-reading history, interpolated at
  mid-exposure **minus 35 ms** (`ROT_DELAY_NS`). Replays fit best with that shift; reading the
  rotation at arrival was several degrees off for a waved phone (HISTORY 6.36, 6.42).
- The sensor's tilt is corrected by the current tilt correction (section 7).
- **Lit LEDs**: each LED's brightest channel over the frames sent 0.5 s to 0.03 s before the
  frame; at least 6 counts as lit.
- **Voters**: when a few LEDs are much brighter than the rest (the beam over the glow), only
  they vote in the Hough search: LEDs at half the top level or more, if there are at least 30,
  no more than 80% of the lit LEDs, and the top level is at least 8× the median of the other lit
  LEDs. Otherwise all lit LEDs vote (HISTORY 6.35, 6.40).

## 5. Locating one frame (`PassiveLocalizer.locate`)

Up to three stages, cheapest first; each stops as soon as a candidate passes the acceptance test
(section 6).

### 5.1 Tracking from the last fix

While the last raw fix is under 1.5 s old: a seed at the last eye and heading, under the sensor's
new orientation, is polished (5.5), and the three best distinct cells of the first round are each
refined (5.6). The one matching most spots wins. Tracking takes 3–10 ms on the phone.

### 5.2 Search near the last fix

While the last fix is under 4 s old: a Hough vote (5.3) restricted to azimuth ±30° around it,
distance within ×1.6, heading within ±8° of the session's. Its best 6 cells are polished and the
best 4 refined. With the tilt retry (5.7) if nothing passes.

### 5.3 Full search: Hough seeds

For an eye at azimuth `az` and distance `d` from the trunk, a spot `i` and an LED `j` can only be
the same light at one height and one heading:

- the spot's elevation `el_i` (known from the sensor's tilt, whatever the heading) fixes the
  height, `h = z_j - rho_j tan(el_i)`, with `rho_j` the LED's horizontal distance from the eye;
- the bearings fix the heading, `yaw = br_j - br_i`.

Every spot–LED pair votes, and at the right `(az, d)` the true pairs pile up in one `(h, yaw)`
cell. This works however much of the tree is in view (close up, only part of it is).

- Grid: azimuth every 3°; distance 0.2–5 m in steps of ×1.15; height −0.3 to 2.6 m every 6 cm;
  heading every 1.5°.
- At most the 100 strongest spots and 300 voters (an even sample).
- An LED only votes for eyes on its side of the tree: at most 5 cm behind the trunk as seen from
  there (most far-side LEDs are hidden by branches).
- Distances from which the whole tree would look smaller than the spots' spread (their middle
  80%, plus 4°) are skipped, and so are eye positions inside the tree's outline (`TreeCone`, 5.8).
- A cell's score is its best `(h, yaw)` bin compared with 14 heading bins on each side. The best
  16 cells, at most one per 4° of azimuth and ×1.22 of distance, become seeds.
- Once the session has a heading (section 7), only headings within ±15° of it are voted for.

### 5.4 Full search: whole-tree seeds

Six more seeds assume the whole tree is in view: for each azimuth (1° steps) the distance is set
from the spots' elevation spread, the height from their median elevation and the heading from
their median bearing, at 5 distance multipliers (0.86–1.15). These 1,800 hypotheses are scored
(5.9) with an 8 px gate, and the best 6, at most one per 4° of azimuth, are kept.

### 5.5 Polish

Around each seed, a grid of 3 azimuths × 5 distances × 5 heights × 5 headings (375 poses), scored
with a 5 px gate; then the same around the best cell at half the steps and a 3.5 px gate. Steps:
1.5° of azimuth (the heading turns with it), 4% of distance, 5 cm of height, 0.4° of heading. All
seeds' grids are scored in one batch per round, each pose with its own seed's gate (5.9).

Without the polish, refining straight from the seeds failed with every LED lit: matching from tens
of pixels off locks onto the wrong neighbors (HISTORY 6.34).

### 5.6 Refine

The best 4 polished cells: match each spot to the nearest projected lit LED within a gate, solve
the full 6-DoF pose by Gauss-Newton (`Pnp.refine`, Huber), repeat with gates 8, 5, 4 and 4 px.

**Close up the gates widen**: the map is good to about 8 mm, which is more pixels the closer the
camera is, so every gate is scaled by `fx · 8 mm / distance / 4 px`, between 1× and 2.5×.

### 5.7 Tilt retry

The polish holds the sensor's tilt. With a tilt a degree or more off, close up, it moves the eye
to make up for it, and the refinement's gates then hold the wrong match set. So when no candidate
passes, the best polished cell is polished and refined again from 8 tilts 2° off the sensor's
(a fix found this way reports "…, tilted"). With a GPU scorer, the best 4 cells are retried from
two rings of tilts (2° and 4°) (HISTORY 6.40, 6.41).

### 5.8 Where the eye may be

`TreeCone`: per eighth of the tree's height, the radius that 90% of its LEDs lie within. The eye
must be at least that radius less 5 cm from the trunk axis at its own height, at least 0.1 m, and
at most 8 m (HISTORY 6.40).

### 5.9 Scoring many poses (`PoseScorer`)

The search's inner loop scores thousands of poses: for each pose, how many spots have a lit LED
projecting near them.

- The frame becomes a **label map** at 2 px cells: each cell within the gate of a spot holds that
  spot and its distance to it. Scoring a pose is one projection and one lookup per lit LED, with
  a bit set per pose so each spot counts once. Because each label carries its distance, poses can
  be scored with gates of their own (at most the map's) in one batch.
- `GlPoseScorer` runs one GLES 3.1 work group per pose; `HybridPoseScorer` sends batches of 300
  or more to the GPU and smaller ones to `CpuPoseScorer` on one thread. The app uses the hybrid
  scorer, and the CPU scorer alone if the GPU one cannot be made (HISTORY 6.54). Tests and
  replays score on the CPU (`PL_WIDE=1` searches as the GPU scorer does), except the debug
  APK's `HoughBench` and `PoseScorerBench`.
- The Hough vote has a GPU version too (`GlPoseScorer.vote`): one work group per `(az, d)` cell
  with the `(h, yaw)` accumulator in shared memory as 16-bit counters, for up to 320 voters.
- GPU results are polled, never waited on (DECISIONS.md G6).

## 6. Accepting a fix

The best candidate (most inliers, then lowest RMS) is accepted only if (DECISIONS.md P3):

| Test | Rule |
|---|---|
| Enough matches | at least 12 spots within the inlier gate (4 px, widened close up) |
| A fair share of the tree | at least 20% of the spots inside the tree's outline (the box around the projected lit LEDs, 4% larger) |
| Better than chance | inliers ≥ 2.5 × chance + 12, where chance = spots in the outline × (projected LEDs in view × gate area / outline area) |
| Unambiguous | the best pose more than 0.6 m away has at most 80% of the inliers |
| Tight | RMS ≤ 3 px (scaled with the gate) |
| Plausible | the eye is outside the tree's cone and within 8 m (5.8) |

The accepted pose's eye is then moved to where, with the sensor's tilt and the fix's heading, the
camera still looks at the same point of the tree: the beam and the next frame's tracking use the
sensor's tilt, and a tilt trades against the eye's height. The horizontal rotation between the
sensor's tilt and the refined pose is reported as the fix's tilt.

## 7. The session (`PassiveTracker`)

Per frame: find spots, work out the lit LEDs and voters, then try in order: tracking and the
search near the last fix at the sensor's pitch, then again 3° up and 3° down (only with at least
30 spots); then the full search, which takes the three pitches in turn, one per frame, so a
frame costs no more (HISTORY 6.38a).

- **Session heading**: once found, searches only look within ±15° of the smoothed heading. Every
  4th failed search looks everywhere, in case the first fix was wrong.
- **Stricter retries**: a fix from a pitch retry or from the search near the last fix must
  explain 30% of the spots in the outline (not 20%): more tries give wrong poses more chances
  (HISTORY 6.38a, 6.38b).
- **Jumps**: a fix more than 0.5 m from the current position (while the last fix is under 1.5 s
  old), or with a heading more than 15° off, is held until a second fix agrees with it (within
  0.3 m and 15°).
- **Blending** (DECISIONS.md P4): each fix moves the position 0.7 of the way and the heading 0.5.
  The first fix, a confirmed jump, or a fix after more than 1.5 s without one sets the position
  outright (and the heading too, for the first fix or a heading jump).
- **Tilt correction**: each fix moves the correction 0.7 of the way to its own tilt, capped at 8°;
  without fixes it fades with a 3 s time constant. The next frames' searches and the beam use it.
  It halves the tilt residual of later fixes (HISTORY 6.38a).

## 8. The beam (`FlashlightTracker`, `FlashlightPose`)

- A sensor thread reads the game rotation vector and gyroscope at 100 Hz and leads the rotation
  50 ms by the gyro's rate, for the time a frame takes to reach the LEDs. The beam's direction is
  the camera axis of that orientation, turned by the heading offset and tilt correction.
- A new position, heading or tilt from the camera is eased in with a 0.1 s time constant.
- Before the first fix there is no beam, only the glow ("Looking for the tree...").
- Off the tree, the last position holds and the beam follows the sensor, pointing away.
- Threads: sensors, camera and localizer each have their own; frames that arrive while the
  localizer is busy are dropped. The localizer runs at display priority with a performance hint
  session (DECISIONS.md G7).

### Glow while searching (`GlowBoost`)

The camera needs the glow to find the tree, but a bright glow drowns the beam (DECISIONS.md P9):

- Before the first fix: after 1 s, the glow rises at 0.4/s towards a neutral 110/255 per channel
  (times the brightness).
- After a fix it falls at 1/s. Once the tree has been found, it rises again only after 3 s
  without a fix, at 0.15/s, to half strength.
- The ramp is evaluated at every LED frame (not only on processed camera frames, which can be a
  second apart), each channel blends in gamma-encoded values, and each LED rounds at its own
  fixed dither threshold, so the tree brightens smoothly (HISTORY 6.40–6.42).

## 9. Performance and results

On the Pixel 8a (HISTORY 6.42), with the GPU scorer and voter:

- A full search takes 78–84 ms (median; p90 about 125 ms), against 144–200 ms on the CPU path.
  An open Hough vote over 960 cells takes 18–20 ms on the GPU (125 ms on one CPU thread).
- Tracking frames take about 8 ms. The mean time per frame was 20 ms.

Replays of ten phone takes: 1405 fixes, none wrong against pseudo-truth (fixes that agree across
frames, checked on overlays). While the phone is still, the beam agrees with each fix to about
0.3°; median beam error 1.1–2.1° across takes. Losses happen mostly close up while walking, when
searches are too slow to follow the phone; that is what the phone tracker addresses.

## Tools

- **Recording**: in debug builds, a long press on the tree locator light on the Flashlight page writes
  `files/flashlight/rec_<stamp>/`: `meta.json`, `tree.json`, `frames.bin.gz` (the downsampled
  image, exposure and rotation per processed frame), `sent.bin.gz` (every frame sent) and
  `outcomes.csv` (the phone's result per frame). Pull with
  `adb exec-out run-as com.x3dled.app tar cf - -C files/flashlight rec_<stamp> | tar xf -`.
- **Replay**: `./gradlew :core:runFlashlightReplay --args="<rec_dir> [--every N] [--frames a-b]
  [--threads N] [--hough-threads N] [--truth truth.json] [--out outcomes.csv] [--dump dir]"`.
  `--dump` writes per-frame images, spots, projected LEDs and the best pose for overlays.
- **Replay switches** (environment): `PL_DEBUG=1` stage timings and seeds; `PL_TILT=1` each fix's
  tilt residual; `PL_TILTSCAN=1` re-runs failed frames with the tilt turned ±2° and ±4°;
  `PL_BEAMLOG=1` beam error per frame; `PL_ROTSHIFT=<ms>` moves each frame's rotation in time;
  `PL_ROTERR=x,y` adds a sensor tilt error; `PL_WIDE=1` searches as with a GPU scorer;
  `PL_CFG=key=value,...` and `PL_LOC=key=value,...` override `PassiveTracker.Config` and
  `PassiveLocalizer.Config`.
- **On the phone**: `adb push` the debug APK and a recording to `/data/local/tmp`, then
  `CLASSPATH=/data/local/tmp/app-debug.apk app_process / com.x3dled.core.cli.FlashlightReplayMain
  /data/local/tmp/<rec> --out /data/local/tmp/o.csv` (prefix `taskset <mask>` to pin cores). The
  debug APK's `com.x3dled.app.bench.HoughBench <rec> [--check]` replays with the GPU scorer and
  voter and compares the vote with the CPU's.
- `adb logcat -s FlashlightTracker` prints frames, fixes, exposure and the last outcome every 2 s.
