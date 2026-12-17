# Animations and the Play Page — `x-3d-led`

What the built-in animations do, how they are rendered and sent to the tree, and how to add one.
Why things are this way: [DECISIONS.md](DECISIONS.md) A1–A5, W4, W5, P9. The phone pose that the
interactive animations use comes from [ALGORITHM_PHONE_TRACKER.md](ALGORITHM_PHONE_TRACKER.md).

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
| Flashlight | A flashlight beam from wherever the phone points, over a dim glow | beam (shape, angle or diameter, brightness, color), glow |
| Depth Slice | A slice of light square to the phone's view, pushed through by holding | thickness, slide speed, palette, glow |
| Target Practice | Hold the beam on a glowing ball until it bursts | beam, target (size, aim time, brightness, palette), explosion (size, brightness, palette), glow |
| Hide and Seek | Find a hidden ball: the beam warms as it points closer; press the button to reveal | beam (shape, angle or diameter, brightness, hint range), revealed ball (size, brightness, color), search sphere (brightness, color, speed), glow |
| Projected GIF | A picture projected through the tree for the viewer's eye | picture, speed, size, glow |

Palettes (`ColorPalette`): Classic Holiday, Rainbow, Aurora, Fire, Ice, Candy Cane, Neon Cyber.

### Parameters of the animations that follow the phone

Their panels group the parameters in sections (Overall, then the animation's own, then Glow),
each with a description written for that animation. The shared ones (`TrackingParams`):

- **Beam** (Flashlight, Target Practice, Hide and Seek): **Cylindrical Beam** switches between a
  cone and a straight beam (the Flashlight starts with a cone, the games with a straight beam);
  the panel shows only the one width that applies. The cone's **Beam Angle** is the full angle,
  edge to edge: 1–40° in 0.5° steps, 10° by default. The cylinder's **Beam Diameter** is a share
  of the tree's height (shown in cm for the tree in use): 2–50%, 12.5% by default. Both are measured at the middle of the soft edge (35% of the half-width each side).
  **Beam Brightness** and **Beam Color** (hue and saturation, each on its own slider) set the light;
  Hide and Seek has no beam color, since its color is the hint.
- **Glow** (all five): **Glow Brightness** (the brightest channel's level, 0–30%) and **Glow Color**:
  a dim light on the whole tree behind the animation, always on, also in the 3D view. It is what
  the tracker sees when the animation lights little, and it rises towards a neutral find level
  while the tracker looks for the tree. The GIF shows it where the picture is darker than it.
- Settings saved before a setting existed take the animation's own default for it
  (`AnimationSettingsStore` overlays the saved values on `defaults`).

### Animations that follow the phone

These have `usesPhonePose = true`. While one plays on the tree, `PlaybackController` runs the phone tracker, and the animation reads
`PhoneTracking.pose` (eye, view/up/right directions, velocity) as it renders. With no tracker
running (the 3D view, stills, unit tests) each one previews by itself: a wandering beam, a slice
that sweeps, the GIF seen from in front.

- **Flashlight**: the beam (by default a warm white 10° cone) added to the glow (by default a dim
  cool blue). No beam until the phone is found; the glow rises while it is being looked for
  (DECISIONS.md P9).
- **Projected GIF**: every LED shows the pixel on the line from the eye through it. The picture
  plane is vertical, facing the trunk; its height spans the tree's projected height times Size,
  and it is shrunk to at most 96 px a side. Speed sets the GIF's playback rate. The glow shows
  where the picture is darker than it. The eye follows
  the phone and stays where it was last seen when the phone is put down. **Lock view** fixes the
  eye where the phone tracker has the phone at that moment (it needs a position: play, and point
  the camera at the tree first); the tracker then stops, so the picture stays set up for that spot
  whatever the phone does. **Unlock view** makes it follow the phone again. The picture
  is the built-in dancing Santa or a picked GIF (`GifLibrary`: up to 8 recent ones in
  `files/gifs`).
- **Depth Slice**: a vertical slice square to where the phone points (its view flattened, turning
  towards the trunk as the phone tips). Until the first press of its button the tree shows only
  the glow. A press sends it: square to the phone's view at that moment, it starts
  centered on the tree's nearest LEDs (so they light at once) and moves away at the slide speed
  while held; let go to leave it. Once sent it is fixed in the tree, whatever the phone does,
  until the next press. Color by height and depth from the
  palette; the rest of the tree shows the glow.
- **Target Practice**: a glowing ball (Target Brightness; each new ball the next color from the
  Target Palette) in a dimmed warm-white beam. With the ball within the inner half of the beam it
  charges over the aim time (pulsing faster, brighter, whiter), and drains at half that rate off
  the beam. At full charge it bursts into a white flash and 44 sparks in the Explosion Palette's
  colors, flying on average Explosion Size from the ball, at Explosion Brightness; a new ball
  appears 0.7 s later.
- **Hide and Seek**: the hidden ball looks like the rest of the tree. The beam's color runs
  blue → red as the ball gets closer to its axis (by `exp(-d / hint range)`). A press of its
  button sends a search sphere: a thin shell of light (Sphere Color and Brightness, whitish by
  default) centered on the phone, starting just short of the tree's nearest LEDs (it skips the
  air between phone and tree) and growing at Sphere Speed (1.5 m/s), fading to 30% as it crosses
  the tree. If the ball was in the beam at the press, it flickers into view (Ball Color; Ball
  Brightness) when the shell reaches it. The button then reads **Hide** (instead of **Search**):
  a press fades the ball out and hides it somewhere new.
- The beam games share `BeamGame`: the beam (cone or cylinder), where its axis meets the tree, target placement (an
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
  (`AnimationSettingsStore`; on loading, a setting missing from the file takes the animation's
  default).
- **Parameters panel**: each `ParamSpec` in order, under a heading when its `section` changes;
  one whose `showIf` does not hold is left out. Sliders snap to the spec's `step`; a color
  (`ParamKind.COLOR`) is a hue slider and a saturation slider over gradients of their colors,
  with a swatch; a palette is a row of chips.
- **Loop** (`PlaybackController`): renders at 60 fps while the Play page is on screen or while
  playing. Only while playing are frames sent to WLED (rate-limited to 30/s, DECISIONS.md W3) and
  recorded in `SentFrames` for the trackers. Play needs a connected controller; Stop keeps the
  animation clock. While streaming, `AnimationPlaybackService` keeps the process alive with a
  notification (DECISIONS.md W5).
- **Button** (`TouchAnimation`, DECISIONS.md A4): while the tree plays, the page shows a big
  round button with the animation's `buttonLabel` instead of the 3D view (stopped, the preview
  as usual). It reports press (the moment the finger goes down, with a vibration tick) and
  release, and keeps the whole touch (no page swipe while held).
- **Tracker controls**: for the animations that follow the phone, a status
  line under the description shows what the tracker is doing while it plays; debug builds add its
  time per frame. Recording (debug builds) is a long press on the tree locator light.
- **Tree locator** (`TreeLocatorBadge`, above the page dots on those animations): gray "Waiting to
  connect..." with no controller; gray "Tracking starts on Play" while connected but not playing
  (the tracker only runs while playing); amber "Searching... Point phone at tree" with a pulsing
  light while playing without a fix; green "Tree Located" with one.
- **Demo tree**: until a tree is scanned, Play uses a built-in 600-LED demo tree (a trunk and 9 tiers of branches, `assets/demo_tree.csv`); the Trees icon in the top right glows red and pulses to say so.

## Adding an animation

1. Implement `LedAnimation` in `core/anim` (an `object`), with an `id`, name, description and the
   `parameters` it reads. The description starts with a sentence on the idea, then, only if
   needed, how to play (it is the only instruction the Play page shows). Leave out what is
   obvious: pressing Play, pointing the phone at the tree. Say "flashlight", not "torch". Add new
   settings to `AnimationParams` (and a `ParamSpec` with range, step, display and section, its
   description saying what it does in this animation), and override `defaults` if it should start
   differently. A color is two settings, `<key>Hue` and `<key>Saturation`; a second palette needs
   a case in `AnimationParams.palette`/`withPalette`.
2. Add it to `AnimationRegistry.all`.
3. `AnimationParametersTest` checks automatically that every listed parameter changes the picture
   and no unlisted one does; `AnimationEngineTest` checks determinism, bounds and degenerate
   trees. Add tests for anything stateful or interactive.
4. If it follows the phone: set `usesPhonePose`, read `PhoneTracking.pose`, give it a
   `TrackingVisibility` policy (and call its `reset()` from `reset()`), the Glow parameters
   (`TrackingParams`) and sections for all its parameters, make it preview without
   a tracker, and consider adding it as `--content` to the tracking simulator (`FlashSim`,
   `runTrackSim`) to check it leaves the tracker enough to see.
5. If it is played with a button, implement `TouchAnimation` (its `buttonLabel` and `onPress`) and say how to use the button in the description.
6. Check it on the Play page: `PlayScreenshotTest` writes each page to `app/build/screenshots/`,
   and the parameters panel of each animation that follows the phone (`params_<id>.png`).
