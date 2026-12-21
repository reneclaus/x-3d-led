# x-3d-led

An Android app that turns a Christmas tree strung with WLED lights into a 3D display. Walk once
around the tree while filming it, and the app maps every LED in 3D space. It can then play
volumetric animations across the tree—a sweeping rainbow plane, rising flames, or fireworks
bursting inside the branches—instead of effects that just run along the wire.

| | |
| :---: | :---: |
| https://github.com/user-attachments/assets/90a8c41c-d1ce-4b33-8cc0-6769eda6b062 | https://github.com/user-attachments/assets/2ddda5a6-566c-4d8e-8b67-a3213587fd1d |

> [!CAUTION]
> **Flashing lights warning.** This app causes your lights to flash rapidly.
>
> - **Scanning** flashes every LED in red, green, and blue at 30 changes per second for 1–2 minutes.
> - Several **animations** flash or strobe (fireworks, game bursts, and fast speed settings).
>
> Flashing lights can trigger seizures in people with photosensitive epilepsy and can cause
> headaches, dizziness, or nausea in others. If you or anyone who may see the tree is
> sensitive to flashing light, do not run a scan, and keep animations slow. Warn everyone in the
> room before starting a scan, and stop immediately if anyone feels unwell.

<p align="center">
  <img src="docs/screenshots/play.png" width="200" alt="Play page: the 3D Rainbow Plane animation previewed on the scanned tree">
  <img src="docs/screenshots/play-settings.png" width="200" alt="Animation settings panel for 3D Fireworks">
  <img src="docs/screenshots/flashlight.png" width="200" alt="Flashlight mode, which follows the phone's position">
  <img src="docs/screenshots/trees.png" width="200" alt="Saved scan: 595 of 600 LEDs found, shown in 3D">
</p>

## What it does

- **Maps your tree in 3D.** Each LED blinks a unique color code while you walk around the tree
  with your phone, letting the app identify every LED and calculate its 3D position. On a
  600-LED tree, a 90-second walk places about 595 LEDs within 3 cm. Any LEDs hidden from the
  camera are filled in along the string, and you can rescan later to fill gaps.
- **Plays 3D animations.** Includes rainbow plane, helix spiral, expanding spheres, plasma, fire,
  snowdrift, radar sweep, fireworks, and snakes—each with customizable settings, color palettes,
  and a live 3D preview in the app.
- **Tracks your phone's position.** Five interactive modes use the camera to track where you are
  standing and where the phone is pointing, with no markers or ARCore needed:
  - **Flashlight:** Shines a live beam of light from your phone into the tree.
  - **Depth Slice:** Pushes a flat plane of light through the tree as you move.
  - **Target Practice** and **Hide and Seek:** Beam-based games played on the tree.
  - **Projected GIF:** Displays an image inside the tree aligned to your point of view.

## What you need

- **Addressable LEDs on a tree, driven by [WLED](https://kno.wled.ge/).** Any ESP32 or ESP8266
  controller running WLED works, with any number of LEDs. A single continuous string wound around
  the tree works best, since hidden LEDs are interpolated from their neighbors on the string.
- **An Android phone** running Android 8.0 or newer with a camera. A camera that supports 1080p at
  60 fps with manual exposure produces the best scans; on other devices, the app picks the closest
  supported settings and warns you if they may miss some LEDs. (Developed and tested on a Pixel 8a.)
- **Shared Wi-Fi.** Your phone and WLED controller must be on the same local network.

## Install

Download the latest APK from the [Releases](../../releases) page, or build the app from source
using the [developer guide](docs/README.md).

## Set up WLED

1. Install WLED on your controller and connect it to your Wi-Fi ([WLED getting started guide](https://kno.wled.ge/basics/getting-started/)).
2. In WLED's **LED Preferences**, set the LED count to match your tree.
3. In WLED's **Sync Interfaces**, leave **Receive UDP realtime** enabled (on by default). The app
   streams frames over WLED's DDP realtime protocol (UDP port 4048).

## Using the app

1. **Connect.** Tap the Wi-Fi icon at the top of the **Play** page. WLED controllers on your
   network appear automatically, or you can add one by IP address. Tap **Flash** to blink the tree
   and confirm you picked the right controller.
2. **Scan your tree.** Open **Trees** and start a new scan.
   - Start a few steps back so the whole tree fits in frame, then move in closer from different
     heights and angles to catch LEDs hidden behind branches.
   - **Aim for 3 wide angles per LED.** Each LED only needs to stay in view for about 1 second per
     angle, spaced as far apart as possible.
   - **Sweep the phone instead of twisting it.** Move your whole arm and body in an arc rather than
     rotating the phone in place—pivoting makes the tree move across the camera too quickly to
     track.
   - **Stop around 90%.** Mapped LEDs turn off as you go (every 4th stays lit for tracking).
     Tapping **Finish** runs a more thorough pass that typically recovers additional LEDs beyond
     the live count.
   - *Tip:* Use **Rescan** to add another walk to the same tree to find LEDs that were missed.
3. **Play.** Swipe sideways on the **Play** page to browse animations and tap **Play**. Swipe up
   to adjust settings live while an animation runs.
4. **Use camera-tracked modes.** Point your phone at the tree until the **Tree Located** badge
   appears.

## Privacy

Everything runs locally on your phone and your own Wi-Fi network. The camera feed is processed
on-device and is never uploaded anywhere. The app communicates only with your WLED controller and
contains no accounts, ads, or analytics.

## Status

This is a hobby project, so far tested on one 600-LED tree and one phone. Expect rough edges—bug
reports and feedback are welcome in [Issues](../../issues).

## For developers

Architecture notes, build instructions, and contributing info are in [docs/README.md](docs/README.md).

## License

[MIT](LICENSE)
