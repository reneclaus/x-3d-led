# Developer Setup Guide

How to set up a machine to build the app, run its tests and use the desktop tools, and how to
run it on a phone. Linux and macOS are supported; on Windows, work inside WSL2.

---

## Toolchain

| Tool | Version | Purpose |
|---|---|---|
| **JDK** | 17 (exactly: the build uses a Java 17 toolchain) | Kotlin / Android Gradle builds & JVM tests |
| **Android SDK** | `platforms;android-35`, `build-tools;35.0.0`, `platform-tools` (`adb`), `cmdline-tools` | Building the app, installing it on a phone |
| **Gradle** | 8.11.1, through the wrapper (`android/gradlew`); nothing to install | Builds |
| **Python 3.12 + `uv`** | `.venv` in the repository root | Color-scan reference pipeline, take reader, mock WLED server |
| **Python libraries** | Managed via `pyproject.toml` | `numpy`, `scipy`, `opencv-python-headless`, `matplotlib`, `aiohttp`, `pytest`, `ruff` |

### Setup Script

`scripts/setup.sh` checks for all of the above and offers to install whatever is missing,
asking before each step:

```bash
./scripts/setup.sh           # check, then ask before installing each missing piece
./scripts/setup.sh --check   # only report; change nothing
./scripts/setup.sh --yes     # install everything missing without asking
```

- **JDK 17**: `apt` (`openjdk-17-jdk`, needs sudo) on Debian/Ubuntu, Homebrew (`temurin@17`) on
  macOS, otherwise a download of Eclipse Temurin 17 to `~/.local/share/x3dled/jdk-17`.
- **Android SDK**: uses `ANDROID_HOME` (or `ANDROID_SDK_ROOT`, or `sdk.dir` in
  `android/local.properties`) if set, else `~/Android/Sdk` (Linux) or `~/Library/Android/sdk`
  (macOS). It downloads the command-line tools there, shows Google's SDK licenses for you to
  accept, and installs the packages. If `ANDROID_HOME` is not set it writes `sdk.dir` to
  `android/local.properties` (gitignored).
- **uv**: Astral's official installer, to `~/.local/bin`; then `uv sync` creates `.venv`
  (downloading Python 3.12 if needed).

At the end it prints any lines to add to your shell profile (`JAVA_HOME`, `ANDROID_HOME`,
`PATH`).

If you already use Android Studio, its SDK works too: point `ANDROID_HOME` at it and let the
script add what is missing. The `android/` folder opens as a project in Android Studio.

### Storage for Large Files

Scan takes pulled from the phone, solve outputs and profiler recordings are large (a take is
200–600 MB). Keep them in a folder outside the repository.

### Python Virtual Environment

Dependencies are declared in [`pyproject.toml`](../pyproject.toml) and installed into `.venv`:

```bash
# Sync / update Python dependencies
uv sync --no-install-project

# Run Python tests
.venv/bin/pytest

# Lint / format Python code
.venv/bin/ruff check .
.venv/bin/ruff format --check .
```

### Android Builds

Standard commands:

```bash
cd android

# Fast pure-JVM core algorithm & protocol tests
./gradlew :core:test

# Headless Android unit, ViewModel & Compose UI tests (via Robolectric API 35)
./gradlew :app:testDebugUnitTest

# Build debug APK and run Android Lint
./gradlew :app:assembleDebug :app:lintDebug
```

### App Icon

The icon sources are the SVGs in `android/app/icon/`: `ic_launcher-adaptive.svg` (108 dp adaptive-icon canvas, badge scaled into the safe zone) and `ic_launcher-playstore.svg` (tighter crop for the 512 × 512 Play Store listing icon).
- The launcher icon (`res/mipmap-anydpi/ic_launcher.xml`) uses the VectorDrawables `res/drawable/ic_launcher_background.xml` and `ic_launcher_foreground.xml`: the designer's conversion of `ic_launcher-adaptive.svg`, split at its full-bleed `outerBg` rect. If the adaptive SVG changes, get a new VectorDrawable and split it the same way.
- After editing `ic_launcher-playstore.svg`, regenerate `android/app/icon/ic_launcher-playstore.png`:
```bash
uv run scripts/render_app_icon.py
```

---

## Running on a Physical Android Device

All core unit tests and Compose UI tests run **headlessly** without a phone or emulator. To test the scan (camera, GPU pipeline) or real WLED hardware, install the app on an Android phone.

### Option A: USB

1. On the phone: **Settings -> About phone**, tap **Build number** seven times to enable Developer options, then turn on **Developer options -> USB debugging**.
2. Plug the phone in, accept the debugging prompt on the phone, and check `adb devices`.
3. Install:
   ```bash
   cd android
   ./gradlew :app:installDebug
   ```
   The debug build is `com.reneclaus.x3dled.debug` ("x-3d-led debug" in the launcher), so it
   installs beside a release build ([RELEASING.md](RELEASING.md)).

**On WSL2**, USB devices have to be passed through from Windows with `usbipd-win`:
1. On Windows (PowerShell as Admin): `winget install usbipd`
2. List USB devices: `usbipd list`
3. Bind and attach the phone to WSL2:
   ```powershell
   usbipd bind --busid <BUSID>
   usbipd attach --wsl --busid <BUSID>
   ```
4. Verify inside WSL2: `adb devices`

### Option B: Wireless Debugging (no cable or USB drivers)

Requires Android 11+ and the phone and computer on the same Wi-Fi network:

1. On the phone: **Settings -> Developer options -> Wireless debugging** -> Enable it.
2. Tap **Pair device with pairing code** to get `<phone-ip>:<pair-port>` and the 6-digit code.
3. On the computer:
   ```bash
   adb pair <phone-ip>:<pair-port>
   # Enter the 6-digit pairing code when prompted
   ```
4. Note the main IP & port shown on the Wireless debugging screen (`<phone-ip>:<connect-port>`):
   ```bash
   adb connect <phone-ip>:<connect-port>
   adb devices
   ```
5. Install as above (`./gradlew :app:installDebug`).

> **Tip (Testing against local `sim/wled_mock.py` on a real phone)**:
> Forward the mock WLED HTTP port over ADB if needed (`adb reverse tcp:8080 tcp:8080`), or bind `sim/wled_mock.py` to your LAN interface so both HTTP and UDP DDP port `4048` are reachable directly over Wi-Fi.

`./gradlew :app:connectedDebugAndroidTest` runs the instrumented tests on the phone, but it uninstalls the app afterwards, which deletes its saved trees.

---

## Emulator

The emulator is not needed. App tests run on the JVM with **Robolectric + Jetpack Compose UI tests** (`:app:testDebugUnitTest`): fast, deterministic, no emulator. The camera pipeline and real Wi-Fi WLED latency cannot be reproduced on an emulator, so scan and tracking work needs a real phone and tree.
