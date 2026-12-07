# 3D LED Mapping Algorithms — `x-3d-led`

Mapping ~500 individually addressable LEDs on a Christmas tree while walking around it with a handheld smartphone presents four core engineering challenges:

1. **Speed vs. Continuous Motion**: Lighting 1 LED at a time (500 slots per view) is far too slow for a handheld walk-around and yields poor multi-view overlap.
2. **Dense Tree Bloom & Reflections**: Lighting all 500 LEDs brightly at once causes neighboring LEDs to merge into saturated white blobs and produces false reflections on shiny ornaments.
3. **Occlusion**: From any single angle, 40–60% of LEDs are blocked by the trunk, branches, and needles — and visibility flickers as the user walks.
4. **Synchronization Delay & Jitter**: Wi-Fi packet transmission, WLED frame latching, WS281x strip refresh (~15 ms for 500 LEDs at 800 kHz), and camera rolling shutter/exposure create an unknown offset $\Delta t$ (typically 40–200 ms) plus ±10–25 ms jitter between when the app sends a DDP packet and when the phone camera observes it.

This document defines the multi-stage pipeline designed to handle all four challenges robustly.

---

## End-to-End Pipeline Overview

```mermaid
flowchart TD
    A["1. Camera Lock<br/>(Low ISO, Fast Shutter, Fixed WB)"] --> B["2. Latency Calibration Preamble<br/>(~1.5 s PRBS Flash -> Solve Delta-t)"]
    B --> C["3. Guided 360° Walk Capture<br/>(Interleaved Sparse ECC Pattern + ARCore 6-DoF Pose)"]
    C --> D["4. Frame Alignment & Guard Banding<br/>(Shift by Delta-t, Discard Transition Frames)"]
    D --> E["5. 2D Blob Detection & Short-Window Tracking<br/>(Pose-Guided Motion Prediction + Temporal Decoding)"]
    E --> F["6. Multi-View Triangulation<br/>(RANSAC + Huber IRLS + Min Parallax Filter)"]
    F --> G["7. Global Refinement (Bundle Adjustment)<br/>(Correct ARCore Loop-Closure Drift)"]
    G --> H["8. Physical Strand Prior<br/>(Wire-Spacing Outlier Filter + Occluded LED Spline Interp)"]
    H --> I["9. Tree Coordinate Normalization<br/>(Gravity-Aligned Z, Trunk Center, Cylindrical Coords)"]
```

---

## Stage 1: Camera Exposure & Gain Lock

Before scanning starts, the app configures Camera2 / ARCore capture settings:
- **Reduced WLED scan brightness** (e.g., 25–40% brightness during scanning) to keep LEDs as crisp pinpoints rather than overexposed blooms.
- **Locked short exposure / low exposure compensation** (e.g., EV `-2` to `-3` or manual shutter 1/120–1/250 s) and locked white balance.
- **Why**: Dim room clutter and faint ornament reflections fall near zero intensity, while direct LEDs stay bright and unsaturated with minimal motion blur during walking.

---

## Stage 2: Automatic Synchronization Latency Calibration

Before asking the user to walk, the app runs a **~1.5-second stationary preamble** while pointed at the tree:
1. Send a known binary pseudorandom (PRBS / maximum-length sequence) or chirp ON/OFF sequence across all LEDs at a fast slot rate (e.g., 20 slots × 75 ms = 1.5 s), recording exact monotonic send timestamps $t_{\text{send}}$.
2. Record camera frame timestamps $t_{\text{cam}}$ and compute per-frame mean brightness $L(t_{\text{cam}})$ (after high-pass / background subtraction).
3. Cross-correlate the observed luminance signal $L(t)$ against the transmitted sequence $S(t - \Delta t)$ over $\Delta t \in [0, 400\text{ ms}]$ at 2 ms resolution (with parabolic peak refinement).
4. **Output**:
   - Calibrated sync offset $\hat{\Delta t}$ (typically accurate to $\le 10\text{ ms}$).
   - Correlation confidence score (if too low — e.g., user not pointing at tree or WLED unreachable — prompt before starting the walk).

> **Note on WS281x Physics**: A single strip of 500 WS2812B LEDs takes $500 \times 30\,\mu\text{s} = 15\text{ ms}$ just to clock out data from LED 0 to LED 499! The calibration absorbs the mean latency, and the guard band absorbs both Wi-Fi jitter and strip clock-out skew.

---

## Stage 3: LED Temporal Encoding (`LedCodec`)

### Why Interleaved Sparse Error-Correcting Codes?
For $N \le 1024$ LEDs, raw binary identification requires 10 bits. Naive binary codes fail on dense trees because:
- ~50% of all 500 LEDs (250 LEDs) are lit simultaneously, increasing optical bloom merging.
- A single occluded frame or bit flip silently produces a **wrong valid LED index** (a catastrophic false match!).
- While walking, an LED must stay trackable across the codeword window.

Our primary codec (**`SPARSE_ECC_V1`**) solves all three:

1. **Interleaved Spatial Grouping ($G = 4$ groups)**:
   - Partition LEDs by index modulo $G$: group $g = i \bmod 4$.
   - Adjacent LEDs on the physical wire (`i` and `i+1`) belong to **different groups** and are never lit in the same cycle!
   - Each group has at most ~125 LEDs active, reducing visual density by 4× and dramatically cutting bloom overlap.
2. **Error-Correcting Codebook (Minimum Hamming Distance $d_{\min} \ge 3$)**:
   - Within each group of up to 256 LEDs ($8$ payload bits), encode each local index using an extended **(12, 8) or (15, 11) Hamming / BCH-like balanced code** (or constant-weight subset) with $d_{\min} \ge 3$ (or $d_{\min} \ge 4$ with overall parity):
     - **Any 1-bit error** (e.g., brief needle occlusion or glitch) is detected or corrected safely.
     - **Any 2-bit error** is rejected rather than mis-decoded as another LED!
   - Include a brief **anchor / all-group-ON reference slot** at the start and end of each codeword (duration ~100–120 ms per slot) to anchor blob positions and verify visibility continuity across the window.
3. **Timing Budget**:
   - Slot duration $T_{\text{slot}} = 100\text{–}120\text{ ms}$ (~3–4 camera frames at 30 FPS per slot).
   - **Guard Band**: Discard camera frames whose delay-corrected timestamp falls within $\pm 30\text{ ms}$ of a slot transition, eliminating rolling-shutter split frames and Wi-Fi jitter.
   - One group cycle of 14 slots takes **~1.5 seconds**; all 4 groups complete in **~6 seconds**.
   - During a leisurely **25–35 second 360° walk** around the tree, every group completes **4–6 full cycles** from widely separated camera angles!

*(Alternative codec `COLOR_ECC_V1` using Red/Green/Blue ternary states + parity can be benchmarked side-by-side in the simulator to compare decode rate vs. hue clipping under real lighting.)*

---

## Stage 4 & 5: 2D Blob Detection & Short-Window Tracking

### 2D Blob Detection (Per Valid Non-Guard-Band Frame)
1. Compute local background subtraction (difference from running minimum or morphological opening) to suppress steady ambient lights.
2. Adaptive thresholding + connected components (or Difference-of-Gaussians local maxima for closely spaced LEDs).
3. Sub-pixel intensity-weighted centroid $(u, v)$, peak luminance, area, and circularity score (rejecting large non-point glare blobs).

### Pose-Assisted Short-Window Tracking (Handling Walking & Shake)
Because the user is walking and the camera is shaking during the ~1.5 s codeword window:
- Each frame $k$ has a known 6-DoF ARCore pose $(R_k, \mathbf{t}_k)$ and intrinsics $K$.
- Even before knowing an LED's exact depth $d$, we know the approximate tree distance $d_{\text{tree}} \approx 1.5\text{–}2.5\text{ m}$ (from the ARCore plane/hit-test or orbit radius around the tree center).
- **Rotation + Approximate-Depth Warping**: Project a tracked blob's pixel $(u_{k-1}, v_{k-1})$ into frame $k$ using exact camera rotation $R_k R_{k-1}^\top$ plus approximate parallax translation at depth $d_{\text{tree}}$:
  $$\tilde{\mathbf{p}}_k \propto K \left( R_k R_{k-1}^\top (d_{\text{tree}} K^{-1} \mathbf{p}_{k-1}) + R_k (\mathbf{t}_{k-1} - \mathbf{t}_k) \right)$$
  - This cancels **nearly 100% of handheld angular camera shake** (pure rotation is depth-independent!) and most walking parallax!
- Match predicted positions to detected blobs using gated nearest-neighbor / Hungarian matching (e.g., 12–18 px gate).
- Because an LED turns OFF during `0`-bit slots, maintain its predicted track across OFF slots using the anchor frames and pose prediction, sampling luminance at the predicted pixel in every slot to read the full bit vector `[b_0, ..., b_{L-1}]`!
- Decode the bit vector via the ECC codebook. Keep only observations with Hamming distance $\le 1$ (or exact match when strict) and strong ON/OFF contrast ratio.

---

## Stage 6: Multi-View Triangulation & Outlier Rejection

Each decoded observation of LED $i$ in frame $k$ yields a world-space ray:
- Origin: camera center $\mathbf{o}_k = \mathbf{t}_k$
- Unit direction: $\mathbf{d}_{i,k} = \frac{R_k^\top K^{-1} [u_{i,k}, v_{i,k}, 1]^\top}{\| R_k^\top K^{-1} [u_{i,k}, v_{i,k}, 1]^\top \|}$

For each LED $i$ with $\ge 2$ observations:
1. **Parallax Filter**: Require maximum angular separation between viewing rays $\theta_{\max} \ge 5^\circ$ (observations from nearly the same spot have huge depth uncertainty).
2. **RANSAC Pairwise Initialization**:
   - Sample pairs of rays with baseline angle $\ge 5^\circ$, compute closed-form closest-point midpoint $\mathbf{X}$.
   - Count inliers whose 2D reprojection error into their respective camera frames is $< \tau_{\text{px}}$ (e.g., 6–10 px).
   - Rejects ornament reflections, stray mis-IDs, and partial-occlusion centroid shifts!
3. **Nonlinear Huber-Loss IRLS Refinement**:
   - Refine $\mathbf{X}_i$ over all inlier observations minimizing Huber-weighted squared 2D reprojection error:
     $$\min_{\mathbf{X}_i} \sum_{k \in \mathcal{I}_i} \rho_{\text{Huber}}\!\left(\left\| \pi(K, R_k, \mathbf{t}_k, \mathbf{X}_i) - \mathbf{u}_{i,k} \right\|_2\right)$$
4. Compute per-LED diagnostic metrics: `observationCount`, `maxParallaxDeg`, `reprojectionErrorPx`, and `confidence` $\in [0, 1]$.

---

## Stage 7: Global Bundle Adjustment (Loop-Closure Drift Refinement)

During a 360° walk in a dimly lit room, ARCore's visual-inertial odometry can accumulate 2–8 cm of translational drift and 1–3° of rotational drift by the time the user returns to the starting side.
- Using high-confidence triangulated LEDs as 3D landmarks, run lightweight **Levenberg-Marquardt / alternating pose-and-point Bundle Adjustment** with a weak prior anchoring poses toward the original ARCore trajectory (preventing gauge freedom / drift blow-up).
- Because there are only ~500 landmarks and ~50–150 keyframes (subsampled poses), a sparse/Schur-complement or alternating Gauss-Newton pass runs in **< 1 second** on-device in pure Kotlin!

---

## Stage 8: Physical Strand Continuity Prior & Occlusion Recovery

Unlike arbitrary 3D point clouds, Christmas tree LEDs sit along a **physical 1D wire** ordered by WLED index $0, 1, \dots, N-1$:
- Let $s_{\max}$ be the physical inter-LED wire spacing (typically 5–10 cm; can be estimated automatically from the 90th percentile of observed neighbor distances $\|\mathbf{X}_{i+1} - \mathbf{X}_i\|$, multiplied by a safety factor like $1.8\times$).

This gives two powerful post-processing steps:
1. **Strand-Consistency Outlier Rejection**:
   - If measured LED $i$ violates the distance bound to both reliable neighbors $i-1$ and $i+1$ (e.g., $\|\mathbf{X}_i - \mathbf{X}_{i-1}\| > 2.5 s_{\max}$ and $\|\mathbf{X}_i - \mathbf{X}_{i+1}\| > 2.5 s_{\max}$, while $\|\mathbf{X}_{i+1} - \mathbf{X}_{i-1}\| \le 2 s_{\max}$), mark LED $i$ as an outlier and discard its raw triangulation (likely an ornament reflection).
2. **Occluded LED Recovery**:
   - For any LED $i$ that was completely occluded (or rejected as an outlier) between measured neighbors $a < i < b$:
     - Interpolate $\mathbf{X}_i$ along the 3D chord / Catmull-Rom spline from $\mathbf{X}_a$ to $\mathbf{X}_b$ proportional to index fraction $\frac{i - a}{b - a}$.
     - Tag LED $i$ with `status = INTERPOLATED` and reduced `confidence` (decaying with gap length $b - a$), so animations run seamlessly across all 500 LEDs while the user can visually inspect interpolated LEDs in the 3D viewer!

---

## Stage 9: Tree Coordinate Frame Normalization

So every 3D animation looks balanced regardless of tree size or where the user started standing:
1. **Vertical Axis ($z$)**: Align with world UP (gravity vector from ARCore, refined by vertical extent). Shift $z_{\min} = 0$ at the lowest LED (or 2nd percentile to ignore floor stray LEDs).
2. **Trunk Axis Centering ($x, y$)**: Fit the horizontal center $(c_x, c_y)$ using the median/centroid of the upper 70% of LEDs (or conical axis fit), and shift $(x, y)$ so the tree trunk lies on $(0, 0)$.
3. **Precomputed Coordinates**: Store both metric coordinates `(x, y, z)` in meters and normalized cylindrical coordinates:
   - `zNorm` $\in [0, 1]$ (bottom to tip)
   - `r` $= \sqrt{x^2 + y^2}$ (and `rNorm` relative to tree max radius)
   - `theta` $= \text{atan2}(y, x) \in [-\pi, \pi]$
