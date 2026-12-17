# Scan Algorithm: 3D LED Mapping — `x-3d-led`

The scan finds the 3D position of every LED on the tree from one handheld walk around it. Every
LED shows its own sequence of red, green and blue at once (a word of an error-correcting code). The phone films the tree,
works out which blob is which LED from the color sequences alone, and then solves for both the
camera poses and the LED positions from those identifications. No AR tracking is used: the
identified LEDs are the features for structure from motion.

Why it is built this way: [DECISIONS.md](DECISIONS.md) S1–S15. The measurements and the story
behind it: [HISTORY.md](HISTORY.md) 6.21–6.32, cited below as "HISTORY 6.xx". The Kotlin
implementation is `android/core/.../colorscan` (shared by the phone and the desktop replay
CLI). `sim/colorscan` is the Python reference it was ported from. The other algorithms that use
the map this scan produces: [ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md).

## Pipeline Overview

```mermaid
flowchart TD
    N["Calibration: all red, green, blue<br/>(drive levels, color model)"] --> A
    A["WLED: every LED on a 30 Hz RGB code (DDP)"] --> C
    B["Camera2 1080p60, 1 ms exposure, ISO 400<br/>(or the nearest the camera offers)"] --> D["GPU blob detection<br/>(position, halo color)"]
    D --> E["Frame-to-frame blob tracking"]
    E --> C["Per-track color decoding<br/>(latency self-calibration, 11-step windows,<br/>geometry-gated decoding)"]
    C --> F["Keyframes: identified LEDs per frame (10/s)"]
    G["Game rotation vector (IMU)"] --> H["Coverage: view spread per LED"]
    F --> H
    F --> I["Structure from motion<br/>(essential matrix, PnP, robust triangulation, bundle adjustment)"]
    I --> J["Strand-assisted placement"]
    J --> K["Tree frame: gravity up, scale from LED spacing"]
    G --> K
    K --> L["Gap filling along the strand + TreeNormalizer"]
    L --> M["LedCloud (saved tree profile)"]
```

## 1. Camera

A normal Camera2 session at 1920x1080 and 60 fps with manual exposure of 1 ms at ISO 400,
continuous autofocus, daylight white balance and OIS off (`ScanCamera`, `ColorScanSettings`).

- Short exposure keeps LEDs from saturating and spreading glow onto the foliage, and keeps
  motion blur small while walking. Code errors grow with exposure: 0.6–2.3% at 1 ms, 1.8–7.4% at
  2 ms, 5.5–12% at 8 ms (HISTORY 6.22).
- High-speed 120/240 fps sessions ignore the exposure request, so they are not used.
- Every capture result also gives the exposure time, rolling-shutter skew and the per-frame
  intrinsics (focus breathing), which the decoder and the SfM use.
- **Other cameras** (`CameraPlan`, HISTORY 6.73): the camera's capabilities are read when the
  preview opens. The stream falls back to the largest size of the same aspect that keeps 60 fps
  (at least 640 wide), else the asked size at the fastest rate it has. Exposure and ISO are
  clamped to the camera's ranges. Without manual sensor control auto exposure runs at its
  lowest compensation; without a daylight white balance mode auto white balance is locked when
  the scan starts. Autofocus, OIS, video stabilization, edge enhancement and noise reduction are
  set only where offered. Each fallback that can cost LEDs puts a warning on the scan page, and
  so does a camera without lens intrinsics (a 70° view is assumed). Sensor timestamps not on
  the elapsedRealtimeNanos clock are moved onto it, as the send times are.

## 2. LED Code

`ColorCodePattern`: every step, each LED shows red, green or blue. Steps are sent over DDP at
30 Hz (`ScanLedDriver`).

- **Golay code** (HISTORY 6.32, default): each LED has its own word of the cyclic ternary Golay code
  [11,6,5] (729 words) and shows `word[step mod 11]`. Because the code is cyclic, any 11
  consecutive steps of two LEDs differ in at least 5 places, wherever they start, so 11 steps
  identify an LED.
- Every step passes all LEDs' symbols through one color permutation drawn per step. Distances
  are unchanged, but each LED's sequence looks random. Without it a track decoded one step off
  (a wrong latency candidate) would match a shifted word, which is another LED's word, and LEDs
  whose words are mostly one symbol would trip the steady-light filter.
- **Dual code at the end**: once at most 240 LEDs are lit (a rescan from the start, or a scan
  once most localized LEDs are dark), the lit LEDs move to words of the dual subcode [11,5,6]
  (243 words, at least 6 apart). An LED already on a dual word keeps it.
- **Random code**: a pseudo-random symbol per (seed, step, LED). Takes before 6.32 used it, and
  strings with more than 729 LEDs still do. `meta.json` records the code (`code`), and replay
  picks the decoder by it.

- Always-on color keeps every LED visible in every frame, so blobs can be tracked without
  poses. Binary on/off codes break tracks on every off step (HISTORY 6.22).
- 30 Hz: the controller is capped at about 42 fps, and 3–4% of steps arrive late or not at all
  over Wi-Fi. Late steps cost a little decode margin; they do not mislabel.
- Levels are calibrated at the start of each scan so the three colors look equally bright to
  the camera (below); before the first calibration they are 110 with green at 0.55 gain.

### Calibration at the start (HISTORY 6.73)

`ColorCalibration`, run by `ScanController` after Start, before the code:

1. White balance is locked (when not fixed by a daylight mode), and the tree shows every LED at
   one color's drive value: red, then green, then blue, about 0.6 s each. Blobs from 0.2 s to
   0.5 s into the phase count, once the tree has switched.
2. A blob counts for the color when that channel is the largest and at least 45% of its (halo)
   color, so white room lights and sun glints drop out.
3. The median blurred peak of a color's blobs should be 150 (±15%). Otherwise its drive value
   is scaled by (150 / median)^2.2, clamped to [1/3, 3], or cut to a third when the median is
   saturated (230 or more), and the color is shown again: at most 3 rounds.
4. The color model (section 4) is fitted from each color's last phase.

The levels and the model go into the take's `meta.json` (`settings`, and a `calibration`
record with the sample counts, median peaks and rounds) and into the tree profile
(`scanColors`), and start the next scan: the tree's own for a rescan, else the last scan's.
Under 40 blobs of a color (the tree not in view) keeps the starting levels and the default
model, with a warning on the scan page; a color still too dim at full drive is warned about too.

## 3. Blob Detection (GPU)

`ScanGlPipeline` (OpenGL ES 3.1 compute) per frame:

1. Copies the camera's OES texture into an RGBA8 texture in sensor orientation.
2. Computes a 5x5 box-blurred max(R, G, B) brightness image.
3. Finds 7x7 local maxima above the background by a contrast threshold, and writes a 13-float
   record per blob to an SSBO: position, peak, blurred peak, background, mean color, area,
   saturated pixel count and the **halo color** (mean color of the unsaturated above-half-level
   pixels). A saturated core reads white whatever the LED color, so the halo carries the color.
4. Reads the SSBO back a few frames later to avoid GPU stalls.

## 4. Tracking and Color Classification

- `BlobTracker`: each frame's motion is one global image shift (median displacement of mutual
  nearest neighbors). Tracks are predicted along it and take the closest blob within a few
  pixels; a track survives 3 missed frames. Frames more than 1 s apart (a paused scan) end every
  track, so a blob near an old track's place after the pause starts a new one.
- `ColorModel`: a Gaussian per color on the halo chromaticity (r, g) / (r + g + b) gives each
  blob a log-posterior for red, green and blue. Each scan fits its own at the start (section 2):
  per color the median chromaticity, and the covariance of the 80% of samples nearest it,
  scaled by 1.67 for the trimming (the inner 80% of a 2D Gaussian holds 0.6 of its variance),
  plus 0.0005 on the diagonal because one view of the tree is not the whole walk. The defaults
  were fitted on one Pixel 8a take.

## 5. Decoding

`ColorCodeDecoder` maps each observation to the LED step it shows and decodes per track:

- **Timing**: step k shows during [send_k + L, send_k+1 + L) on every LED at once. A blob on
  sensor row v is exposed from t + 0.6 · v / H · skew for the exposure time. Observations within
  a guard band of a step edge are dropped.
- **Latency self-calibration**: a decoder state runs per candidate latency L (15–119 ms in 4 ms
  steps). The one with the largest summed margin of accepted windows leads. Once enough windows
  are in, candidates under half the leader's margin are dropped, and the rest after 300
  accepted windows. Real scans lock at 23–35 ms; the wide range is for slower controllers and
  networks.
- **Reports wait for a clear leader**: a candidate about one step (33 ms) off the truth still
  accepts some windows, mostly wrong LEDs. Labels are only reported once the leader has 20
  accepted windows and leads every candidate more than 10 ms away by the lock factor.
- **Windows**: every 11 observed steps of a track (16 with the random code) are scored against
  every LED's sent symbols. The best LED is accepted when it leads the runner-up by 10 nats of
  log-likelihood.
- A track's label holds for all of its frames, including those before the window completed
  (`ColorScanSession` resolves keyframes lazily).

### Geometry-gated decoding (HISTORY 6.32)

Once the live map has a keyframe's pose, it knows where the lit localized LEDs (the anchors)
appear in that keyframe. It also knows roughly where each LED not yet localized must be: within
wire reach of its nearest placed strand neighbor on each side (1.25 spacings per step plus
0.32 spacing, neighbors up to 8 steps away). For every blob of the keyframe that is not identified,
`LiveMapper.gateRequests` lists:

- the anchors projecting within 15 px of the blob;
- the unlocalized LEDs whose region the blob's viewing ray passes through.

Lists longer than 6 LEDs are dropped. An unlocalized LED with no placed neighbor in reach can
be anywhere and joins every list, so early in a scan nothing is gated.

The worker then decodes the blob's track against its list (`ColorCodeDecoder.decodeGated`),
scoring its last 8–16 steps against every LED as a window is. It accepts when:

- the best LED overall is on the list;
- it leads the rest of the list by 4 nats and every other LED by 1 nat, so a reflection of an
  LED that is not on the list, or a light that is no LED, is not pinned on a candidate;
- at most 1 step in 8 disagrees with its code.

Tracks not yet identified keep their steps for 6 s for this, once ended. A track that ended with
fewer than 8 steps can never be gated (track ids are never reused), so it is dropped 1 s after it
was last seen. In sunlight thousands of glints a second each make a track a frame or two long, and
keeping them for 6 s held up to 100,000 tracks of 1.5 KB each. A track's step arrays are also only
allocated at its first finished step (HISTORY 6.64). A gated track is labeled like a
decoded one, and its observations go into the keyframes the map already has
(`ColorScanSfm.addObservations`).

Distinguishing among a handful of LEDs needs far fewer steps than among 600. In simulation on
real color data, a track seen for 8 steps was identified 74–94% of the time with gating (0–46%
without). Replayed on five real scans:

- 190–430 extra tracks were identified per scan.
- 5–11 more LEDs were localized during the walk.
- Fewer LEDs needed views in three of the five scans.
- Against the reference map, 0–2 gated tracks per scan were wrong, and those look like
  reflections of the right LED.

## 6. Keyframes and Coverage

`ColorScanSession` stores a keyframe every 100 ms: the identified LEDs in undistorted normalized
camera coordinates, plus the camera orientation from the game rotation vector.

Coverage, shown live on the progress bar, as colored dots and dashed rings on the camera, and in
the guide views below:

- Per LED, the widest angle between its world viewing rays (rotation from the IMU, direction from
  the image). This is parallax: panning while standing still does not add to it.
- **Captured** = localized by the live map (section 7) once that map is running. Before that,
  and if the map fails: identified in at least 5 keyframes with a spread of at least 12°
  (without IMU data: 5 keyframes over 2 s). Under about 3° an LED is not placed; 3–10° gives
  the 3–6 cm errors (HISTORY 6.25).
- Identified LEDs in the latest frame are green dots once localized (only anchors are lit by
  then) and yellow until they are. Dashed rings mark not-yet-captured LEDs in the image,
  interpolated between identified strand neighbors.

### Guide views (HISTORY 6.61)

Below the camera, two drawings of the live map show where LEDs are still missing (`ScanGuide`,
built by `LiveMapper.guide()` at most twice a second):

- **Tree frame**: the map's points (those most of whose views agree) turned so that up is z.
  Up is the gravity of the registered keyframes, rotated into the map by their poses and averaged
  (section 8); a rescan's map is already in the tree frame, so z serves until keyframes register.
  Meters once the LED spacing gives the scale; the origin is on the median axis at the
  2nd-percentile height. An LED without a point is placed along the strand between its nearest
  placed neighbors (linearly; only within 20 steps of one), so missing LEDs still show roughly
  where they are.
- **Heading**: the map lags the camera by a second or two, but the game rotation vector does not.
  For the latest 20 oriented, registered keyframes the camera's forward axis has an azimuth in
  the tree frame (from the pose) and one in the IMU's world (from the rotation vector); their
  circular mean difference turns every frame's IMU heading into a tree-frame azimuth. The IMU
  heading drifts slowly, and the offset follows it. On a replayed real take
  (`lab_20261210_105600`), an LED's offset to the viewer's right in the side view correlates
  0.95–0.995 with its place in the image along the IMU's horizontal right.
- **Side view**: orthographic from the direction the camera faces; near LEDs bright, far LEDs dim,
  not-yet-identified LEDs as dashed rings on top.
- **Top view**: from above, turned so that the camera faces up the screen; the user is the marker at
  the bottom of the outer ring, and the spokes are fixed to the tree, so they turn as the user walks.

### Pause and Inspect (HISTORY 6.61)

Pause stops the code (the tree shows the idle white) and ignores frames; the session, the live map
and the recording continue after Resume. The driver resumes with the next step number, so steps
stay consecutive with a gap in their send times, and frames are taken again only 150 ms after
Resume, when the first resumed step has shown. The gap in frames ends every track (section 4).
While paused, Inspect shows each LED's coverage on the tree: localized green, identified yellow,
not identified red.

## 7. Structure from Motion

`ColorScanSfm`, with known correspondences (the decoded LED ids):

1. **Initial pair**: 8-point essential matrix in RANSAC; the pair maximizing inliers x median
   triangulation angle (capped at 8°) wins.
2. **Registration**: PnP (DLT in RANSAC, then Gauss-Newton) for keyframes with at least 8 known
   LEDs. RANSAC is skipped when the neighboring keyframe's pose already explains 80% of the
   points.
3. **Triangulation**: random view pairs at 2° or more; the point that at least half the views
   agree with (within 4 px) is kept, so a few wrong observations cannot veto an LED.
4. **Bundle adjustment** (Huber, EJML) whenever the registered set grows by 30%, then a final
   adjustment over everything; LEDs with median residual over 3 px are dropped. When only some
   keyframes are free (at most 80), the others' observations stay in as fixed constraints:
   leaving them out let points drift from their other views and diverged on a scan where most
   LEDs went dark (HISTORY 6.30).
5. **Strand-assisted placement**: consecutive LEDs are never more than 1.1 median spacings apart
   (except at the joins between 50-LED strings). LEDs seen from a narrow range of directions are
   re-estimated with a prior at the position interpolated from their neighbors. LEDs whose views
   split into two consistent positions take the one next to a neighbor (HISTORY 6.25).
6. **Strand outliers**: an LED with at least two placed strand neighbors within 2 steps, none of
   them within 1.4 median spacings per step, is dropped. It is interpolated and listed as needing
   views. These are consistently mislabeled tracks (HISTORY 6.30).

### Live map (HISTORY 6.28)

The same SfM runs incrementally while the user walks (`ColorScanSfm.update`, driven by
`LiveMapper` on its own thread):

- A keyframe joins the map 1 s after capture, once its tracks have been decoded (labels arrive
  about 0.5 s after a track's first frame).
- The map initializes after 20 keyframes, from the best-scoring pair whose points have a median
  ray angle of at least 0.2° (a pair related mostly by rotation has image motion but no depth,
  and a map started from it never grows; HISTORY 6.73), then registers each new keyframe by PnP from its
  neighbor's pose and triangulates LEDs with new views. Each LED is re-triangulated robustly
  from all of its views whenever its view count doubles, so an early two-view point cannot stick.
- A local bundle adjustment every 5 registrations: the last 15 keyframes are free, with up to 30
  earlier keyframes fixed. A global adjustment every 150 registrations: 60 keyframes, 5
  iterations.
- **Localized** LEDs:
  - At least 8 views agree within 4 px, and they are at least 60% of the LED's views.
  - The views span at least 15°.
  - The RMS 3D uncertainty is at most 0.11 LED spacing (1 px noise, poses taken as exact), 1 cm
    on our 9.3 cm string. The spacing here is the median distance between placed strand
    neighbors in the map's own units, so the live map needs no scale (DECISIONS S15).
  - At least one strand neighbor within 2 steps passes the same checks and is no further than
    1.4 spacings per step. This rejects tracks that are consistently mislabeled.
- On stop, a first scan's final solve starts from the live poses and the points most of whose
  views agree, if at least half the keyframes registered live. It does not initialize again:
  about 1–2 s instead of 6–9 s on the desktop (10 s on the phone). When LEDs went dark during the
  walk it is also more complete than a solve from scratch. If it places fewer than 95% of the
  live-localized LEDs, the solve is redone from scratch.
- In a rescan the live map starts from the tree's measured positions. New keyframes register
  against the lit anchors from the first second, and the LEDs that need views are localized in
  that frame. The final joint solve is seeded from this map too, with a from-scratch fallback
  (section 9; a from-scratch-only rescan solve was unstable once most LEDs were dark, HISTORY
  6.31).
- Cost on the desktop, replaying the three 2026-12-10 takes: 2.2–2.4 s of CPU in total over
  79–114 s scans. Per update the median is 0.5 ms and the 95th percentile about 10 ms; global
  adjustments peak at 350 ms. That is a few percent of one core, so the phone's background
  thread keeps up without the GPU.
- Accuracy at the moment of localization: median 0.3 cm, 95th percentile 1.0 cm, worst 5.2 cm
  against the reference.

### LEDs off, anchors stay lit (HISTORY 6.29, 6.31)

Once an LED is localized it only matters as a tracking feature:

- Every 4th LED along the strand stays lit as an anchor, at the full code level.
- The other localized LEDs go dark: the driver sends symbol 0, which the decoder already scores
  as "off".
- In a rescan, LEDs the earlier scans placed start out dark, except anchors.
- Anchors were dimmed to 40% at first so that the LEDs still to scan would stand out. On the
  real tree a dimmed anchor's blob kept about 93% of its full-level signal, because blobs
  saturate, and the user saw no difference, so dimming was removed (HISTORY 6.31).

Replay simulation (`runColorScan --simulate-off`):

- A first pass labels every blob.
- A second pass removes the blobs of LEDs that are off, from one step plus the display latency
  after the decision, together with unlabeled glow within 30 px.
- Results:
  - Anchor stride 2–6: 589–591 LEDs localized on take 1.
  - Stride 8: registration breaks down (556 LEDs placed).

### Steady lights (HISTORY 6.31)

Sunlight glinting off foliage, ornaments or wire makes blobs that hold one color for seconds.
A window of such a track can match an LED's code by chance at the acceptance margin, and the
false identification then poisons that LED's views. The decoder skips a window (does not score
it) when at least 14 of its 16 steps have the same strongest channel. A real three-color code
does that with probability about 2e-5 per window. With the Golay code's 11-step windows the
limit is 10 of 11 (about 4e-4 per window). Over the afternoon takes it skipped 2–4
thousand windows per take, and no real LED lost its identification.

## 8. Tree Frame

`ColorScanTreeFrame` turns the arbitrary SfM frame into meters with z up:

- **Up**: gravity from the game rotation vector at each keyframe, rotated into the world frame by
  the keyframe's pose and averaged (within 1° of the reference). Without IMU data, the normal of
  the plane through the camera centers, signed by the phone's portrait-up.
- **Scale**: the median distance between neighboring LEDs on the strand equals an LED spacing:
  the tree's own for a rescan, otherwise the last saved tree's (9.3 cm, our string, before any).
  The result page shows the height of the lights this gives (lowest LED, z = 0, to the
  99th-percentile measured height); a measured height typed over it scales the map, and the
  spacing it implies is saved with the tree and as the next scan's spacing (`TreeSize`,
  DECISIONS S15).
- **Gap filling** (`fillGaps`): LEDs not placed lie on a Catmull-Rom curve through their measured
  neighbors (gaps up to 8) or on a line between them, marked `INTERPOLATED`. Up to 16 steps past
  either end are extrapolated along the last step; beyond that they are `UNSEEN`.
- **`TreeNormalizer`**: z = 0 at the 2nd percentile height, x/y centered on the median of the
  upper 70% of LEDs, and cylindrical coordinates (`r`, `theta`, `zNorm`) for the animations.

## 9. Rescan

A saved tree keeps the decoded keyframes of its scans (`ScanKeyframes`, `<id>.kfs` next to the
profile: LED ids, normalized image coordinates and gravity per keyframe, about 0.7 MB per scan).
"Rescan" on the Trees page makes the next scan add to them:

- LEDs the earlier solve placed from their own views count as captured from the start, so the
  counts and dashed rings point only at the LEDs that still need views (not placed or
  strand-assisted). On the tree they start dark, except anchors.
- The live map starts from the tree's stored map, so the new walk registers from its first
  keyframes even though most LEDs are dark.
- On stop, the SfM runs on the old and new keyframes together (`TreeSolve`), exactly like a
  multi-take desktop solve, seeded from the live map (HISTORY 6.31). If the seeded solve places fewer
  than 95% of the live-localized LEDs or registers under 80% of the keyframes, it is redone
  from scratch and the better of the two is kept. Both walks see mostly the same LEDs, so they
  register into one frame without any point-cloud alignment. The result replaces the tree's map and its keyframes.
- The solve runs under a foreground service (`ScanSolveService`, HISTORY 6.32), so it keeps going at
  full speed if the user switches apps.
- At most 2400 keyframes (about three scans) are kept: the earlier scans are thinned evenly, the
  new one is kept whole. Solve time grows with keyframes, about 1.5x a single scan for a rescan.

## Accuracy (real tree, 600 LEDs)

| Scan | Placed | Agreement |
|---|---|---|
| 2026-12-10 take 1 (79 s) | 596 | worst 1.3 cm against the two-take reference |
| 2026-12-10 take 2 (91 s) | 594 | worst 2.9 cm |
| 2026-12-10 take 3 | 597 | median 0.1 cm, worst 3.4 cm (not part of the reference) |
| take 1, rescanned with take 3 | 599 | median 0.06 cm, worst 3.5 cm |

The reference is the joint solve of takes 1 and 2 (598 LEDs). The old ARCore-based Tree6 profile
was off by more than 8 cm on 3.5% of the LEDs, where the color scans agree with each other.
