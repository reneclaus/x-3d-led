# Animations and the Play Page — `x-3d-led`

What the built-in animations do, how they are rendered and sent to the tree, and how to add one.
Why things are this way: [DECISIONS.md](DECISIONS.md) A1–A5, W4, W5, P9. The phone pose that the
interactive animations use comes from [ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md)
(or, for the original Flashlight, [ALGORITHM_FLASHLIGHT.md](ALGORITHM_FLASHLIGHT.md)).

Code: `android/core/.../anim` (the animations, `AnimationParams`, `ParamSpec`, `ColorPalette`,
`PreviewBoost`), `android/core/.../gif`, and in the app `playback/PlaybackController.kt`,
`ui/play/` and `ui/components/` (`TreeDiorama`, `Tree3DPreviewCanvas`).

## The animations

All are in `AnimationRegistry`, in the order the Play page shows them. Every animation has
Brightness; the other parameters are listed.

| Animation | What it does | Parameters |
|---|---|---|
| 3D Rainbow Plane | A tilted spectrum sweeping through the tree | speed, spatial scale, palette |
| Helix Spiral | Corkscrew ribbons climbing the cone | speed, scale, density, palette |
| Expanding Spheres | Concentric shells pulsing from the core | speed, scale, palette |
| Volumetric Plasma | 3D simplex noise flowing through the tree | speed, scale, palette |
| Volumetric Fire | Turbulent flames, hottest near the base and trunk (always fire colors) | speed, scale, flame height |
| Snowdrift | Snow piles up at the base until a gust blows it away | speed, snowfall, gust interval, gust strength |
| 3D Radar Sweep | A rotating beam with a decaying trail | speed, scale, palette |
| 3D Fireworks | Spherical bursts blooming through the volume, up to 12 at once | speed, scale, density, max size, frequency, fade with size, palette |
| Snake | Glowing snakes winding round the tree's surface | speed, snakes, length, thickness, palette |
| Flashlight | A flashlight beam from wherever the phone points, over a dim glow | cone width, background glow, warmth |
| Flashlight 2 | The same beam, from the shared phone tracker | as Flashlight |
| Projected GIF | A picture projected through the tree for the viewer's eye | picture, speed, scale |
| Depth Slice | A slice of light square to the phone's view, pushed through by holding | thickness, slide speed, palette, background glow |
| Target Practice | Hold the beam on a glowing ball until it bursts | beam width, target size, aim time, palette |
| Hide and Seek | Find a hidden ball: the beam warms as it points closer; tap to reveal | beam width, target size, hint range |

Palettes (`ColorPalette`): Classic Holiday, Rainbow, Aurora, Fire, Ice, Candy Cane, Neon Cyber.

### Animations that follow the phone

These have `usesPhonePose = true` (the original Flashlight uses its own tracker instead). While
one plays on the tree, `PlaybackController` runs the phone tracker, and the animation reads
`PhoneTracking.pose` (eye, view/up/right directions, velocity) as it renders. With no tracker
running (the 3D view, stills, unit tests) each one previews by itself: a wandering beam, a slice
that sweeps, the GIF seen from in front.

- **Flashlight / Flashlight 2**: a cone (half-angle = Cone Width, soft edge over 35% of it) of
  warm-to-cool white added to a cool blue glow. No beam until the phone is found; the glow rises
  while it is being looked for (DECISIONS.md P9).
- **Projected GIF**: every LED shows the pixel on the line from the eye through it. The picture
  plane is vertical, facing the trunk; its height spans the tree's projected height times Scale,
  and it is shrunk to at most 96 px a side. Speed sets the GIF's playback rate. The eye follows
  the phone and stays where it was last seen when the phone is put down. **Lock view** runs the
  sweep ([ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md) 10) to pin the eye. The picture
  is the built-in dancing Santa or a picked GIF (`GifLibrary`: up to 8 recent ones in
  `files/gifs`).
- **Depth Slice**: a vertical slice square to where the phone points (its view flattened, turning
  towards the trunk as the phone tips). Touch and hold the tree view to push it away from you at
  the slide speed, starting in front of the tree; let go to leave it. It keeps its depth from the
  trunk as you walk round. Color by height and depth from the palette.
- **Target Practice**: a glowing ball in a dimmed warm-white beam. With the ball within the inner
  half of the beam it charges over the aim time (pulsing faster, brighter, whiter), and drains at
  half that rate off the beam. At full charge it bursts into a white flash and 44 sparks; a new
  ball appears 0.7 s later.
- **Hide and Seek**: the hidden ball looks like the rest of the tree. The beam's color runs
  blue → red as the ball gets closer to its axis (by `exp(-d / hint range)`). A tap sends a
  whitish shell out from where the beam meets the tree; if the ball was in the beam it flickers
  into view (white-violet) when the shell reaches it. Tap again to hide it somewhere new.
- The beam games share `BeamGame`: the cone, where its axis meets the tree, target placement (an
  LED with neighbors, away from the bottom and top, at least 45 cm from the last), a
  fixed-step 1/30 s clock, and the preview's own beam (with no tracker), whose point follows its
  goal (wandering, a target) on a critically damped spring (5 rad/s), so it sweeps smoothly to
  each new target instead of jumping.

Each of these keeps the tree visible enough to track with its own `TrackingVisibility` policy
(table in [ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md) 9).

## Rendering

- `LedAnimation.render(cloud, timeSec, params, out)` fills an `RgbBuffer` from each LED's position
  in the tree frame (x, y, z and cylindrical r, theta, zNorm). Most animations are pure functions
  of time. Stateful ones (Snowdrift, the beam games, those holding a tracking glow) are cleared by
  `reset()` when started; Snowdrift advances by the difference between successive times and
  restarts when time goes backwards.
- Colors are linear light: WLED applies no gamma to streamed frames (DECISIONS.md W4).
- `renderPreview(..., viewer)` renders for the phone's 3D view. By default it is `render`; the
  projected GIF draws for the view's camera (`TreeDiorama.cameraEye`), so the screen shows the
  picture the right way round while the tree shows it for the real viewer.

## The Play page and playback

- **Top bar**: Play is the app's home page. At the top left, the selected animation's name; tapping
  it opens a dropdown of every animation by name, and picking one jumps to it as a dot does. At the
  top right, the Trees button and then the connection button (green when connected, gray when not;
  opens the Connect panel), rightmost as on the Trees page.
- **Strip**: a horizontal pager of panels, one per animation, that wraps around (2,000 copies,
  starting in the middle). Dots under it jump straight to an animation without passing through the
  ones between. Swipe up for the selected animation's parameters.
- **View**: the diorama (`TreeDiorama`: a small room, the tree's translucent cone, its LEDs)
  drawn in a Compose `Canvas`. The live panel shows the running frames; the neighbors show
  stills (`PlaybackController.previewStill`). The view renders at full brightness and applies
  `PreviewBoost` (each LED's brightest channel `m` lifted to `255 · (m/255)^0.45`, hue kept); lit
  LEDs get a glow and bright core drawn over the cone.
- **Settings**: `PlaybackState.paramsById` holds each animation's own `AnimationParams`, starting
  from its `defaults`, saved to `files/animation_settings.json` 0.4 s after the last change
  (`AnimationSettingsStore`).
- **Loop** (`PlaybackController`): renders at 60 fps while the Play page is on screen or while
  playing. Only while playing are frames sent to WLED (rate-limited to 30/s, DECISIONS.md W3) and
  recorded in `SentFrames` for the trackers. Play needs a connected controller; Stop keeps the
  animation clock. While streaming, `AnimationPlaybackService` keeps the process alive with a
  notification (DECISIONS.md W5).
- **Touch** (`TouchAnimation`): the tree view reports press and release (a swipe counts as
  release) and taps (a touch that lifts within the long-press time without moving).
- **Tracker controls**: for the Flashlight and the animations that follow the phone, a status
  line under the description shows what the tracker is doing while it plays; debug builds add its
  time per frame. Recording (debug builds) is a long press on the tree locator light.
- **Demo tree**: until a tree is scanned, Play uses a built-in 600-LED demo tree (a trunk and 9 tiers of branches, `assets/demo_tree.csv`); the Trees icon in the top right glows red and pulses to say so.

## Adding an animation

1. Implement `LedAnimation` in `core/anim` (an `object`), with an `id`, name, description and the
   `parameters` it reads. The description starts with a sentence on the idea, then, only if
   needed, how to play (it is the only instruction the Play page shows). Leave out what is
   obvious: pressing Play, pointing the phone at the tree. Say "flashlight", not "torch". Add new settings to `AnimationParams` (and a `ParamSpec` with range and
   display), and override `defaults` if it should start differently.
2. Add it to `AnimationRegistry.all`.
3. `AnimationParametersTest` checks automatically that every listed parameter changes the picture
   and no unlisted one does; `AnimationEngineTest` checks determinism, bounds and degenerate
   trees. Add tests for anything stateful or interactive.
4. If it follows the phone: set `usesPhonePose`, read `PhoneTracking.pose`, give it a
   `TrackingVisibility` policy (and call its `reset()` from `reset()`), make it preview without
   a tracker, and consider adding it as `--content` to the tracking simulator (`FlashSim`,
   `runTrackSim`) to check it leaves the tracker enough to see.
5. If it reacts to touch, implement `TouchAnimation` and say how to touch in the description.
6. Check it on the Play page: `PlayScreenshotTest` writes each page to `app/build/screenshots/`.
