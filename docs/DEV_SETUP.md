# Developer Setup Guide (WSL2 + Devcontainer)

This project runs inside a Linux devcontainer hosted on WSL2. This guide documents the installed tools, how to verify the environment, and how to test locally or connect a physical Android device.

---

## Installed Toolchain

| Tool | Location / Version | Purpose |
|---|---|---|
| **OpenJDK 17** | `/usr/bin/java` (`17.0.x`) | Kotlin / Android Gradle builds & JVM tests |
| **Android SDK** | `/opt/android-sdk` (`ANDROID_HOME`) | `platforms;android-35`, `build-tools;35.0.0`, `platform-tools` (`adb`), `cmdline-tools` |
| **Gradle** | `~/.local/bin/gradle` (`8.11.1`) | Bootstrapping `./gradlew` wrapper & building Android modules |
| **Android CLI** | `~/.local/bin/android` | Project scaffolding, SDK/device/emulator workflows, Compose preview rendering & Android docs search |
| **ktlint** | `~/.local/bin/ktlint` | Kotlin formatter & style linter |
| **Python 3.12 + `uv`** | `/workspaces/x-3d-led/.venv` | Color-scan reference pipeline, take reader, mock WLED server |
| **Python Libraries** | Managed via `pyproject.toml` | `numpy`, `scipy`, `opencv-python-headless`, `matplotlib`, `aiohttp`, `pytest`, `ruff` |

### Storage for Large or Temporary Files

`/wsl_storage/one-wire-hub` is on a separate SSD attached exclusively to WSL2. Put large or temporary files there: scan takes pulled from the phone, solve outputs, profiler recordings. It is faster than the workspace disk, and it doesn't compete with the Windows host for SSD access.

Avoid `/tmp` for anything large. In this devcontainer it is a `tmpfs`, so files there use RAM and can push the machine into swapping.

### Verify Environment

Run the bundled verification script at any time:

```bash
./scripts/verify-env.sh
```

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

### Android Gradle Local Configuration

`ANDROID_HOME=/opt/android-sdk` is set in the environment (and `android/local.properties`, which is gitignored, can also declare `sdk.dir=/opt/android-sdk`).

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

## Running on a Physical Android Device from WSL2

All core unit tests and Compose UI tests run **headlessly in the devcontainer** without needing a phone or emulator. When you want to test the scan (camera, GPU pipeline) or real WLED hardware on your Android phone from WSL2:

### Option A: Android Wireless Debugging (Recommended on WSL2 — No USB Drivers Needed)
Requires Android 11+ and phone + Windows host on the same Wi-Fi network:

1. On your Android phone: **Settings -> Developer options -> Wireless debugging** -> Enable it.
2. Tap **Pair device with pairing code** to get `<phone-ip>:<pair-port>` and the 6-digit code.
3. In the devcontainer terminal:
   ```bash
   adb pair <phone-ip>:<pair-port>
   # Enter the 6-digit pairing code when prompted
   ```
4. Note the main IP & port shown on the Wireless debugging screen (`<phone-ip>:<connect-port>`):
   ```bash
   adb connect <phone-ip>:<connect-port>
   adb devices
   ```
5. Install & run tests:
   ```bash
   cd android
   ./gradlew :app:installDebug
   ./gradlew :app:connectedDebugAndroidTest
   ```

> **Tip (Testing against local `sim/wled_mock.py` on a real phone)**:
> Forward the mock WLED HTTP port over ADB if needed (`adb reverse tcp:8080 tcp:8080`), or bind `sim/wled_mock.py` to your LAN interface so both HTTP and UDP DDP port `4048` are reachable directly over Wi-Fi.

### Option B: USB Passthrough via `usbipd-win`
If you prefer a wired USB connection in WSL2:
1. On Windows (PowerShell as Admin): `winget install usbipd`
2. List USB devices: `usbipd list`
3. Bind and attach your Android phone to WSL2:
   ```powershell
   usbipd bind --busid <BUSID>
   usbipd attach --wsl --busid <BUSID>
   ```
4. Verify inside the devcontainer: `adb devices`

---

## Note on Android Emulator & KVM in This Devcontainer

`/dev/kvm` is present on the host (`crw-rw---- root:993`), but the `vscode` user is not currently in the `kvm` group, so hardware-accelerated x86_64 AVDs cannot launch inside the container without updating the devcontainer's group mapping (`--group-add 993` / `kvm`).

Because of this:
- **Primary CI & local app test runner**: **Robolectric + Jetpack Compose UI tests** (`:app:testDebugUnitTest`) — fast, deterministic, zero KVM/emulator dependency.
- **Hardware / scan testing**: Physical Android phone via **Wireless ADB** (the camera pipeline and real Wi-Fi WLED latency cannot be reproduced on an emulator).
