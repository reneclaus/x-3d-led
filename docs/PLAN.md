# Implementation Plan — `x-3d-led`

The roadmap for the `x-3d-led` Android app: map the 3D positions of a WLED-controlled Christmas
tree's LEDs with a phone, then play 3D animations on it. Design decisions and measurements are
in [DECISIONS.md](DECISIONS.md).

## Design Principles

1. **Shared, JVM-testable core**: scanning, WLED and animation code lives in the pure
   Kotlin/JVM module `android/core`, so the phone and the desktop replay run the same code.
2. **Record and replay**: a scan can keep its raw streams (blobs, LED frames, capture results,
   IMU) so real takes can be replayed on the desktop and turned into tests.
3. **Measure on the real tree**: algorithm choices are made from real takes, checked against a
   reference reconstruction, with a Python reference pipeline for comparison.
4. **Headless app tests**: the UI and network stack are tested with Robolectric, Compose UI tests
   and a mock WLED server, without an emulator or hardware.

---

## Done

### Environment and Scaffold
- [x] Devcontainer toolchain (JDK 17, Android SDK 35, Gradle, ktlint, Python 3.12 with `uv`) and
  `scripts/verify-env.sh`.
- [x] Gradle multi-module project (`:core` pure Kotlin/JVM, `:app` Compose Material 3), version
  catalog, Robolectric API 35 and Compose UI tests.

### WLED Discovery and DDP Streaming
- [x] `WledClient` (HTTP JSON info/state/cfg, live mode and `lor` release) and `DdpPacketizer`
  (multi-packet frames for any LED count) in `:core`.
- [x] NSD discovery of `_wled._tcp` with manual host entry (Connect tab).
- [x] Mock WLED server with a live 3D viewer (`sim/wled_mock.py`).

### Colour Scan (replaces the ARCore scan, DECISIONS.md 6.21–6.26)
- [x] Capture lab experiments (Phase 0): camera mode, exposure, LED code, timing and colour
  measured on the real tree.
- [x] Python reference pipeline `sim/colorscan` (tracker, decoder, SfM, synthetic takes).
- [x] Kotlin port `core/colorscan` with desktop replay (`./gradlew :core:runColorScan`).
- [x] Scan tab: Camera2 1080p60 + GPU blob detection, always-on RGB code, live decoding with
  coverage rings, 3D solve on the phone, save as tree profile, optional raw recording.
- [x] Strand-assisted placement and IMU view-spread coverage.
- [x] Three real scans of the 600-LED tree: 594–597 LEDs placed, worst error under 3.5 cm
  against a two-take reference.
- [x] Rescan: trees keep their scans' keyframes; a rescan's guidance points at the LEDs that
  still need views and the new scan is solved together with the earlier ones (DECISIONS 6.27).
- [x] Live 3D map during the scan (incremental SfM on a background thread, a few percent of one
  core); the final solve starts from it (DECISIONS 6.28).
- [x] Localised LEDs go dark except every 4th, which stays lit as a tracking anchor
  (DECISIONS 6.29). Dimming the anchors did not help on the real tree and was removed (6.31).
- [x] Sunlight glints no longer cause false identifications; rescans seed the joint solve from
  the tree-started live map (DECISIONS 6.31).

### Trees and Animations
- [x] Multi-tree profiles (`TreeProfileStore`) with a built-in demo tree, rename, delete, JSON
  export, and LED status preview on the tree.
- [x] 3D animation engine (`:core` `anim`) and Play tab with live preview and a foreground
  playback service streaming DDP.

---

## Next

1. **Feedback on the tree itself**: during a scan, show coverage with the tree's LEDs rather than
   only on the phone screen (it is hard to watch the screen while walking around the tree).
   The code must stay decodable, for example by changing brightness or adding white steps for
   LEDs that still need views.
2. **Phone solve time**: measure the solve on the phone after the 6.25 speed-ups (about 70 s
   before) and move it off the critical path if needed.
3. **Geometry-guided second decode** for the last few missing LEDs: project each missing LED's
   interpolated position into the frames and score the blobs there against its code.
4. **Error-correcting LED codes** (DECISIONS 6.31): replace the random code with a cyclic
   ternary Golay code, and its 243-word dual subcode once few LEDs are lit (rescans, end of a
   scan), so that tracks seen for only 11–12 steps can be identified. Simulated on real colour
   evidence: a 12-step track is identified 78–90% of the time against 40–63% now. Needs a phone
   scan to confirm.
