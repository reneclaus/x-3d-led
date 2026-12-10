# 3D LED Mapping Algorithms — `x-3d-led`

The scan finds the 3D position of every LED on the tree from one handheld walk around it. Every
LED shows a pseudo-random sequence of red, green and blue at once. The phone films the tree,
works out which blob is which LED from the colour sequences alone, and then solves for both the
camera poses and the LED positions from those identifications. No AR tracking is used: the
identified LEDs are the features for structure from motion.

The design and its measurements are in [DECISIONS.md](DECISIONS.md) 6.21–6.26. The Kotlin
implementation is `android/core/.../colorscan` (shared by the phone and the desktop replay
CLI). `sim/colorscan` is the Python reference it was ported from.

## Pipeline Overview

```mermaid
flowchart TD
    A["WLED: every LED on a 30 Hz RGB code (DDP)"] --> C
    B["Camera2 1080p60, 1 ms exposure, ISO 400"] --> D["GPU blob detection<br/>(position, halo colour)"]
    D --> E["Frame-to-frame blob tracking"]
    E --> C["Per-track colour decoding<br/>(latency self-calibration, 16-step windows)"]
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
  2 ms, 5.5–12% at 8 ms (6.22).
- High-speed 120/240 fps sessions ignore the exposure request, so they are not used.
- Every capture result also gives the exposure time, rolling-shutter skew and the per-frame
  intrinsics (focus breathing), which the decoder and the SfM use.

## 2. LED Code

`ColorCodePattern`: every step, each LED shows red, green or blue, a pure function of
(seed, step, LED index). Steps are sent over DDP at 30 Hz (`ScanLedDriver`).

- Always-on colour keeps every LED visible in every frame, so blobs can be tracked without
  poses. Binary on/off codes break tracks on every off step (6.22).
- 30 Hz: the controller is capped at about 42 fps, and 3–4% of steps arrive late or not at all
  over Wi-Fi. Late steps cost a little decode margin; they do not mislabel.
- Levels are 110 with green at 0.55 gain, so the three colours are about equally bright.

## 3. Blob Detection (GPU)

`ScanGlPipeline` (OpenGL ES 3.1 compute) per frame:

1. Copies the camera's OES texture into an RGBA8 texture in sensor orientation.
2. Computes a 5x5 box-blurred max(R, G, B) brightness image.
3. Finds 7x7 local maxima above the background by a contrast threshold, and writes a 13-float
   record per blob to an SSBO: position, peak, blurred peak, background, mean colour, area,
   saturated pixel count and the **halo colour** (mean colour of the unsaturated above-half-level
   pixels). A saturated core reads white whatever the LED colour, so the halo carries the colour.
4. Reads the SSBO back a few frames later to avoid GPU stalls.

## 4. Tracking and Colour Classification

- `BlobTracker`: each frame's motion is one global image shift (median displacement of mutual
  nearest neighbours). Tracks are predicted along it and take the closest blob within a few
  pixels; a track survives 3 missed frames.
- `ColorModel`: a Gaussian per colour on the halo chromaticity (r, g) / (r + g + b) gives each
  blob a log-posterior for red, green and blue.

## 5. Decoding

`ColorCodeDecoder` maps each observation to the LED step it shows and decodes per track:

- **Timing**: step k shows during [send_k + L, send_k+1 + L) on every LED at once. A blob on
  sensor row v is exposed from t + 0.6 · v / H · skew for the exposure time. Observations within
  a guard band of a step edge are dropped.
- **Latency self-calibration**: a decoder state runs per candidate latency L (15–43 ms). The one
  with the largest summed margin of accepted windows leads, and the others are dropped after 300
  accepted windows. Real scans lock at 31–35 ms.
- **Windows**: every 16 observed steps of a track are scored against every LED's sent symbols.
  The best LED is accepted when it leads the runner-up by 10 nats of log-likelihood.
- A track's label holds for all of its frames, including those before the window completed
  (`ColorScanSession` resolves keyframes lazily).

## 6. Keyframes and Coverage

`ColorScanSession` stores a keyframe every 100 ms: the identified LEDs in undistorted normalised
camera coordinates, plus the camera orientation from the game rotation vector.

Coverage, shown live as counts and yellow rings:

- Per LED, the widest angle between its world viewing rays (rotation from the IMU, direction from
  the image). This is parallax: panning while standing still does not add to it.
- **Captured** = localised by the live map (section 7) once that map is running. Before that,
  and if the map fails: identified in at least 5 keyframes with a spread of at least 12°
  (without IMU data: 5 keyframes over 2 s). Under about 3° an LED is not placed; 3–10° gives
  the 3–6 cm errors (6.25).
- Yellow rings mark not-yet-captured LEDs in the image, interpolated between identified strand
  neighbours.

## 7. Structure from Motion

`ColorScanSfm`, with known correspondences (the decoded LED ids):

1. **Initial pair**: 8-point essential matrix in RANSAC; the pair maximising inliers x median
   triangulation angle (capped at 8°) wins.
2. **Registration**: PnP (DLT in RANSAC, then Gauss-Newton) for keyframes with at least 8 known
   LEDs. RANSAC is skipped when the neighbouring keyframe's pose already explains 80% of the
   points.
3. **Triangulation**: random view pairs at 2° or more; the point that at least half the views
   agree with (within 4 px) is kept, so a few wrong observations cannot veto an LED.
4. **Bundle adjustment** (Huber, EJML) whenever the registered set grows by 30%, then a final
   adjustment over everything; LEDs with median residual over 3 px are dropped. When only some
   keyframes are free (at most 80), the others' observations stay in as fixed constraints:
   leaving them out let points drift from their other views and diverged on a scan where most
   LEDs went dark (6.30).
5. **Strand-assisted placement**: consecutive LEDs are never more than 1.1 median spacings apart
   (except at the joins between 50-LED strings). LEDs seen from a narrow range of directions are
   re-estimated with a prior at the position interpolated from their neighbours. LEDs whose views
   split into two consistent positions take the one next to a neighbour (6.25).
6. **Strand outliers**: an LED with at least two placed strand neighbours within 2 steps, none of
   them within 1.4 median spacings per step, is dropped. It is interpolated and listed as needing
   views. These are consistently mislabelled tracks (6.30).

### Live map (6.28)

The same SfM runs incrementally while the user walks (`ColorScanSfm.update`, driven by
`LiveMapper` on its own thread):

- A keyframe joins the map 1 s after capture, once its tracks have been decoded (labels arrive
  about 0.5 s after a track's first frame).
- The map initialises after 20 keyframes, then registers each new keyframe by PnP from its
  neighbour's pose and triangulates LEDs with new views. Each LED is re-triangulated robustly
  from all of its views whenever its view count doubles, so an early two-view point cannot stick.
- A local bundle adjustment every 5 registrations: the last 15 keyframes are free, with up to 30
  earlier keyframes fixed. A global adjustment every 150 registrations: 60 keyframes, 5
  iterations.
- **Localised** LEDs:
  - At least 8 views agree within 4 px, and they are at least 60% of the LED's views.
  - The views span at least 15°.
  - The RMS 3D uncertainty is at most 1 cm (1 px noise, poses taken as exact), converted to
    metres with the median strand spacing.
  - At least one strand neighbour within 2 steps passes the same checks and is no further than
    1.4 × 9.3 cm per step. This rejects tracks that are consistently mislabelled.
- On stop, a first scan's final solve starts from the live poses and the points most of whose
  views agree, if at least half the keyframes registered live. It does not initialise again:
  about 1–2 s instead of 6–9 s on the desktop (10 s on the phone). When LEDs went dark during the
  walk it is also more complete than a solve from scratch. If it places fewer than 95% of the
  live-localised LEDs, the solve is redone from scratch.
- In a rescan the live map starts from the tree's measured positions. New keyframes register
  against the lit anchors from the first second, and the LEDs that need views are localised in
  that frame. The final joint solve still runs from scratch, which was more accurate (6.30).
- Cost on the desktop, replaying the three 2026-12-10 takes: 2.2–2.4 s of CPU in total over
  79–114 s scans. Per update the median is 0.5 ms and the 95th percentile about 10 ms; global
  adjustments peak at 350 ms. That is a few percent of one core, so the phone's background
  thread keeps up without the GPU.
- Accuracy at the moment of localisation: median 0.3 cm, 95th percentile 1.0 cm, worst 5.2 cm
  against the reference.

### LEDs off, anchors stay lit (6.29, 6.31)

Once an LED is localised it only matters as a tracking feature:

- Every 4th LED along the strand stays lit as an anchor, at the full code level.
- The other localised LEDs go dark: the driver sends symbol 0, which the decoder already scores
  as "off".
- In a rescan, LEDs the earlier scans placed start out dark, except anchors.
- Anchors were dimmed to 40% at first so that the LEDs still to scan would stand out. On the
  real tree a dimmed anchor's blob kept about 93% of its full-level signal, because blobs
  saturate, and the user saw no difference, so dimming was removed (6.31).

Replay simulation (`runColorScan --simulate-off`):

- A first pass labels every blob.
- A second pass removes the blobs of LEDs that are off, from one step plus the display latency
  after the decision, together with unlabelled glow within 30 px.
- Results:
  - Anchor stride 2–6: 589–591 LEDs localised on take 1.
  - Stride 8: registration breaks down (556 LEDs placed).

### Steady lights (6.31)

Sunlight glinting off foliage, ornaments or wire makes blobs that hold one colour for seconds.
A window of such a track can match an LED's code by chance at the acceptance margin, and the
false identification then poisons that LED's views. The decoder skips a window (does not score
it) when at least 14 of its 16 steps have the same strongest channel. A real three-colour code
does that with probability about 2e-5 per window. Over the afternoon takes it skipped 2–4
thousand windows per take, and no real LED lost its identification.

## 8. Tree Frame

`ColorScanTreeFrame` turns the arbitrary SfM frame into metres with z up:

- **Up**: gravity from the game rotation vector at each keyframe, rotated into the world frame by
  the keyframe's pose and averaged (within 1° of the reference). Without IMU data, the normal of
  the plane through the camera centres, signed by the phone's portrait-up.
- **Scale**: the median distance between neighbouring LEDs on the strand equals the string's LED
  spacing (9.3 cm on our string).
- **Gap filling** (`fillGaps`): LEDs not placed lie on a Catmull-Rom curve through their measured
  neighbours (gaps up to 8) or on a line between them, marked `INTERPOLATED`. Up to 16 steps past
  either end are extrapolated along the last step; beyond that they are `UNSEEN`.
- **`TreeNormalizer`**: z = 0 at the 2nd percentile height, x/y centred on the median of the
  upper 70% of LEDs, and cylindrical coordinates (`r`, `theta`, `zNorm`) for the animations.

## 9. Rescan

A saved tree keeps the decoded keyframes of its scans (`ScanKeyframes`, `<id>.kfs` next to the
profile: LED ids, normalised image coordinates and gravity per keyframe, about 0.7 MB per scan).
"Rescan" on the Trees tab makes the next scan add to them:

- LEDs the earlier solve placed from their own views count as captured from the start, so the
  counts and yellow rings point only at the LEDs that still need views (not placed or
  strand-assisted). On the tree they start dark, except anchors.
- The live map starts from the tree's stored map, so the new walk registers from its first
  keyframes even though most LEDs are dark.
- On stop, the SfM runs on the old and new keyframes together (`TreeSolve`), exactly like a
  multi-take desktop solve, seeded from the live map (6.31). If the seeded solve places fewer
  than 95% of the live-localised LEDs or registers under 80% of the keyframes, it is redone
  from scratch and the better of the two is kept. Both walks see mostly the same LEDs, so they register into one frame
  without any point-cloud alignment. The result replaces the tree's map and its keyframes.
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
was off by more than 8 cm on 3.5% of the LEDs, where the colour scans agree with each other.
