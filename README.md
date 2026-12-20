# x-3d-led

An Android app that turns a Christmas tree strung with WLED lights into a 3D display. Walk once
around the tree filming it, and the app works out where every LED is in 3D space. Then it plays
animations that move through the tree as a volume (a rainbow plane sweeping through, rising
flames, fireworks bursting inside the tree) instead of just running along the string.

> [!CAUTION]
> **Flashing lights warning.** This app makes your lights flash rapidly.
>
> - **Scanning** flashes every LED in red, green and blue, changing 30 times a second, for the
>   minute or two the scan takes.
> - Several **animations** flash or strobe (fireworks, bursts in the games, fast speed settings).
>
> Flashing lights can trigger seizures in people with photosensitive epilepsy, and can cause
> headaches, dizziness or nausea in others. If you or anyone who may see the tree is
> sensitive to flashing light, do not use the scan, and keep animations slow. Warn people in the
> room before you start a scan. Stop right away if anyone feels unwell.

## What it does

- **Maps your tree in 3D.** Each LED blinks its own color code while you walk around the tree
  with the phone. The phone recognizes every LED from its code and works out its position. On a
  600-LED tree, a 1.5-minute walk places about 595 LEDs to within 3 cm. LEDs the camera
  never saw are filled in along the string. If some are missing, rescan to add to the map.
- **Plays 3D animations.** Rainbow plane, helix spiral, expanding spheres, plasma, fire,
  snowdrift, radar sweep, fireworks and snakes, each with its own settings and color palettes,
  and a live 3D preview of your tree in the app.
- **Follows the phone.** Five more animations use the camera to work out where you are standing
  and where the phone points, with no markers or AR needed:
  - **Flashlight** shines a beam from the phone into the tree.
  - **Projected GIF** shows a picture in the tree that lines up when seen from where you stand.
  - **Depth Slice** pushes a slice of light through the tree.
  - **Target Practice** and **Hide and Seek** are games you play with the beam.

## What you need

- **Addressable LEDs on a tree, run by [WLED](https://kno.wled.ge/).** Any controller running
  WLED will do (ESP32 or ESP8266) with any number of LEDs. They work best as one string wound
  around the tree, since LEDs the camera can't see are filled in from their neighbors on the
  string.
- **An Android phone** with Android 8.0 or newer and a camera. A phone whose camera can film
  1080p at 60 frames per second with manual exposure gives the best scans; on other phones the
  app picks the closest settings and shows a warning when they may cost LEDs. It was developed
  on a Pixel 8a.
- **Wi-Fi**: the phone and the WLED controller on the same network.

## Install

1. On your phone, open the [latest release](../../releases/latest) and download
   `x3dled-<version>.apk`.
2. Open the downloaded file. Android asks you to allow installing apps from your browser or file
   manager the first time; allow it.

To update, install the newer APK the same way. Your scanned trees are kept.

The release page also lists the APK's SHA-256 checksum and the signing certificate's
fingerprint, if you want to check the download. You can also build the app yourself: see the
[developer guide](docs/README.md).

## Set up WLED

1. Set up WLED on your controller and join it to your Wi-Fi ([WLED's guide](https://kno.wled.ge/basics/getting-started/)).
2. In WLED's **LED Preferences**, set the LED count to the number of LEDs on your tree.
3. In WLED's **Sync Interfaces**, keep **Receive UDP realtime** on (the default). The app sends
   its frames over WLED's realtime protocol (DDP, port 4048).

## Using the app

1. **Connect.** Tap the Wi-Fi button at the top of the Play page. Controllers on your network
   show up by themselves. If yours doesn't, add it by its IP address. **Flash** blinks the tree
   so you can check you picked the right one.
2. **Scan your tree.** Open **Trees** and start a scan.
   - Stand a few steps back so the whole tree fits in the picture, tap **Start**, and walk slowly
     once all the way around the tree, keeping it in view.
   - The app maps LEDs as you go. LEDs it has placed go dark (every 4th stays lit to help it keep
     track), so the lit LEDs are the ones still to find. The views below the camera show where
     LEDs are still missing.
   - **Pause** stops the flashing, and **Inspect** then shows on the tree which LEDs are done.
   - Tap **Finish**, let it work out the final map, then type the height of the lights (bottom LED
     to top LED) so the map has the right size, and **Save tree**.
   - Scans work best indoors or in shade. Bright sun on the tree makes LEDs harder to see.
   - If LEDs are missing, **Rescan** on the Trees page adds a new walk to the same tree.
3. **Play.** Swipe sideways between animations on the Play page and tap **Play**. Swipe up for
   the animation's settings, which you can change while it runs. Until you scan your tree, the
   preview shows a demo tree.
4. **Animations that follow the phone** need the camera: point the phone at the tree, and a
   badge shows "Tree Located" once the app knows where the phone is. On the Projected GIF,
   **Lock view** fixes the picture to where you are standing so you can put the phone down.

## Privacy

Everything happens on your phone and your own network. The camera picture is processed on the
phone and is never uploaded anywhere. The app only talks to the WLED controller on your network.
It has no accounts, ads or analytics.

## Status

This is a hobby project, tested on one 600-LED tree and one phone. Expect rough edges, and
please report problems in [Issues](../../issues).

## For developers

How it works, how to build it, and how to work on it: [docs/README.md](docs/README.md).

## License

[MIT](LICENSE)
