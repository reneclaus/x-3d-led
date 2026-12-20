#!/usr/bin/env bash
# Installs what is needed to build the app, run its tests and use the Python tools:
#   - JDK 17
#   - Android SDK: command-line tools, platform-tools (adb), platforms;android-35, build-tools;35.0.0
#   - uv, and the Python environment in .venv (uv downloads Python 3.12 if needed)
#
# It checks what is already there and asks before installing anything.
#
# Usage: scripts/setup.sh [--check] [--yes]
#   --check  only report what is installed and what is missing; change nothing
#   --yes    install everything missing without asking (also accepts the Android SDK licenses)
#
# Supported: Linux (Debian/Ubuntu get packages through apt; other distributions get a JDK
# download) and macOS (Homebrew for the JDK). On Windows, run it inside WSL2.

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_PLATFORM="platforms;android-35"
ANDROID_BUILD_TOOLS="build-tools;35.0.0"
# Android command-line tools 19.0; sdkmanager updates itself afterwards if asked.
CMDLINE_TOOLS_BUILD="13114758"
LOCAL_JDK_DIR="$HOME/.local/share/x3dled/jdk-17"

CHECK_ONLY=0
ASSUME_YES=0
for arg in "$@"; do
    case "$arg" in
        --check) CHECK_ONLY=1 ;;
        --yes | -y) ASSUME_YES=1 ;;
        -h | --help)
            sed -n '2,14p' "$0" | sed 's/^# \{0,1\}//'
            exit 0
            ;;
        *)
            echo "Unknown option: $arg (try --help)" >&2
            exit 2
            ;;
    esac
done

OS="$(uname -s)"
ARCH="$(uname -m)"
case "$OS" in
    Linux | Darwin) ;;
    *)
        echo "Unsupported system: $OS. On Windows, run this script inside WSL2." >&2
        exit 1
        ;;
esac

# Things the user should add to their shell profile; printed at the end.
PROFILE_LINES=()
MISSING=0

ok() { printf "  [OK]      %-22s %s\n" "$1" "$2"; }
missing() {
    printf "  [MISSING] %-22s %s\n" "$1" "$2"
    MISSING=$((MISSING + 1))
}
skipped() { printf "  [SKIPPED] %-22s %s\n" "$1" "$2"; }
step() { printf "\n==> %s\n" "$1"; }

# ask "question": true when the user answers yes (or --yes was given).
ask() {
    if [ "$ASSUME_YES" -eq 1 ]; then
        return 0
    fi
    if ! (: </dev/tty) 2>/dev/null; then
        echo "  (no terminal to ask on; rerun with --yes to install without asking)"
        return 1
    fi
    local reply
    read -r -p "  $1 [y/N] " reply </dev/tty
    [[ "$reply" =~ ^[Yy]([Ee][Ss])?$ ]]
}

have() { command -v "$1" >/dev/null 2>&1; }

# Runs a command as root (through sudo when not already root).
as_root() {
    if [ "$(id -u)" -eq 0 ]; then
        "$@"
    else
        sudo "$@"
    fi
}

# Prints the major version of the java binary given, or nothing.
java_major() {
    local v
    v="$("$1" -version 2>&1 | head -n 1 | sed -E 's/.*version "([^"]+)".*/\1/')" || return 0
    case "$v" in
        1.*) echo "$v" | cut -d. -f2 ;;
        *) echo "$v" | cut -d. -f1 ;;
    esac
}

# Finds a JDK 17 home and prints it, or prints nothing.
find_jdk17() {
    local candidates=()
    [ -n "${JAVA_HOME:-}" ] && candidates+=("$JAVA_HOME")
    if have java; then
        local java_bin
        java_bin="$(command -v java)"
        if have readlink && readlink -f / >/dev/null 2>&1; then
            java_bin="$(readlink -f "$java_bin")"
        fi
        candidates+=("$(dirname "$(dirname "$java_bin")")")
    fi
    if [ "$OS" = Darwin ] && [ -x /usr/libexec/java_home ]; then
        candidates+=("$(/usr/libexec/java_home -v 17 2>/dev/null || true)")
    fi
    local d
    for d in /usr/lib/jvm/*17* "$LOCAL_JDK_DIR"; do
        [ -d "$d" ] && candidates+=("$d")
    done
    for d in "${candidates[@]}"; do
        if [ -n "$d" ] && [ -x "$d/bin/java" ] && [ -x "$d/bin/javac" ] &&
            [ "$(java_major "$d/bin/java")" = "17" ]; then
            echo "$d"
            return 0
        fi
    done
}

download() {
    # download <url> <file>
    curl -fL --retry 3 --progress-bar -o "$2" "$1"
}

# ---------------------------------------------------------------------------------------------
step "Download tools (curl, unzip)"
for tool in curl unzip; do
    if have "$tool"; then
        ok "$tool" "$(command -v "$tool")"
    elif [ "$CHECK_ONLY" -eq 1 ]; then
        missing "$tool" "needed to download the Android SDK and uv"
    elif have apt-get && ask "Install $tool with apt (needs sudo)?"; then
        as_root apt-get update -qq
        as_root apt-get install -y "$tool"
        ok "$tool" "installed"
    else
        missing "$tool" "install it with your package manager and rerun"
    fi
done

# ---------------------------------------------------------------------------------------------
step "JDK 17 (Gradle and the Android build need exactly 17)"
JDK17="$(find_jdk17 || true)"
if [ -n "$JDK17" ]; then
    ok "JDK 17" "$JDK17"
elif [ "$CHECK_ONLY" -eq 1 ]; then
    missing "JDK 17" "not found"
else
    installed_jdk=0
    if [ "$OS" = Darwin ]; then
        if have brew; then
            if ask "Install JDK 17 (Eclipse Temurin) with Homebrew?"; then
                brew install --cask temurin@17
                installed_jdk=1
            fi
        else
            echo "  Homebrew is not installed. Install JDK 17 from https://adoptium.net and rerun."
        fi
    elif have apt-get && apt-cache policy openjdk-17-jdk 2>/dev/null | grep -q 'Candidate: [0-9]'; then
        if ask "Install openjdk-17-jdk with apt (needs sudo)?"; then
            as_root apt-get update -qq
            as_root apt-get install -y openjdk-17-jdk
            installed_jdk=1
        fi
    else
        case "$ARCH" in
            x86_64 | amd64) jdk_arch=x64 ;;
            aarch64 | arm64) jdk_arch=aarch64 ;;
            *) jdk_arch="" ;;
        esac
        if [ -z "$jdk_arch" ]; then
            echo "  No JDK download for $ARCH. Install JDK 17 yourself and rerun."
        elif ask "Download JDK 17 (Eclipse Temurin) to $LOCAL_JDK_DIR?"; then
            tmp="$(mktemp -d)"
            download "https://api.adoptium.net/v3/binary/latest/17/ga/linux/$jdk_arch/jdk/hotspot/normal/eclipse" \
                "$tmp/jdk.tar.gz"
            rm -rf "$LOCAL_JDK_DIR"
            mkdir -p "$LOCAL_JDK_DIR"
            tar -xzf "$tmp/jdk.tar.gz" -C "$LOCAL_JDK_DIR" --strip-components=1
            rm -rf "$tmp"
            installed_jdk=1
        fi
    fi
    JDK17="$(find_jdk17 || true)"
    if [ -n "$JDK17" ]; then
        ok "JDK 17" "$JDK17"
    elif [ "$installed_jdk" -eq 1 ]; then
        missing "JDK 17" "installed, but not found; set JAVA_HOME to it and rerun"
    else
        skipped "JDK 17" "not installed"
        MISSING=$((MISSING + 1))
    fi
fi
if [ -n "$JDK17" ]; then
    export JAVA_HOME="$JDK17"
    export PATH="$JAVA_HOME/bin:$PATH"
    # Gradle finds JDKs in the system locations by itself; a downloaded one needs JAVA_HOME.
    case "$JDK17" in
        "$LOCAL_JDK_DIR") PROFILE_LINES+=("export JAVA_HOME=\"$JDK17\"" "export PATH=\"\$JAVA_HOME/bin:\$PATH\"") ;;
    esac
fi

# ---------------------------------------------------------------------------------------------
step "Android SDK"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
SDK_FROM_ENV=1
if [ -z "$SDK" ] && [ -f "$REPO_ROOT/android/local.properties" ]; then
    SDK="$(sed -n 's/^sdk\.dir=//p' "$REPO_ROOT/android/local.properties" | head -n 1)"
fi
if [ -z "$SDK" ]; then
    SDK_FROM_ENV=0
    if [ "$OS" = Darwin ]; then
        SDK="$HOME/Library/Android/sdk"
    else
        SDK="$HOME/Android/Sdk"
    fi
fi
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
echo "  Location: $SDK"

if [ -x "$SDKMANAGER" ]; then
    ok "command-line tools" "$SDK/cmdline-tools/latest"
elif [ "$CHECK_ONLY" -eq 1 ]; then
    missing "command-line tools" "no sdkmanager in $SDK/cmdline-tools/latest"
elif [ -z "$JDK17" ] || ! have curl || ! have unzip; then
    skipped "command-line tools" "needs JDK 17, curl and unzip first"
    MISSING=$((MISSING + 1))
elif ask "Download the Android SDK command-line tools to $SDK?"; then
    case "$OS" in
        Darwin) zip_os=mac ;;
        *) zip_os=linux ;;
    esac
    tmp="$(mktemp -d)"
    download "https://dl.google.com/android/repository/commandlinetools-${zip_os}-${CMDLINE_TOOLS_BUILD}_latest.zip" \
        "$tmp/cmdline-tools.zip"
    unzip -q "$tmp/cmdline-tools.zip" -d "$tmp"
    mkdir -p "$SDK/cmdline-tools"
    rm -rf "$SDK/cmdline-tools/latest"
    mv "$tmp/cmdline-tools" "$SDK/cmdline-tools/latest"
    rm -rf "$tmp"
    ok "command-line tools" "$SDK/cmdline-tools/latest"
else
    skipped "command-line tools" "not installed"
    MISSING=$((MISSING + 1))
fi

# Packages: "<sdkmanager name>|<directory that shows it is installed>"
SDK_PACKAGES=(
    "platform-tools|$SDK/platform-tools/adb"
    "$ANDROID_PLATFORM|$SDK/platforms/android-35/android.jar"
    "$ANDROID_BUILD_TOOLS|$SDK/build-tools/35.0.0"
)
TO_INSTALL=()
for entry in "${SDK_PACKAGES[@]}"; do
    pkg="${entry%%|*}"
    path="${entry#*|}"
    if [ -e "$path" ]; then
        ok "$pkg" ""
    else
        TO_INSTALL+=("$pkg")
        [ "$CHECK_ONLY" -eq 1 ] && missing "$pkg" ""
    fi
done
if [ "$CHECK_ONLY" -eq 0 ] && [ "${#TO_INSTALL[@]}" -gt 0 ]; then
    if [ ! -x "$SDKMANAGER" ] || [ -z "$JDK17" ]; then
        for pkg in "${TO_INSTALL[@]}"; do skipped "$pkg" "needs the command-line tools and JDK 17"; done
        MISSING=$((MISSING + ${#TO_INSTALL[@]}))
    elif ask "Install ${TO_INSTALL[*]} with sdkmanager?"; then
        echo "  The Android SDK packages come under Google's license terms, which you need to accept."
        if [ "$ASSUME_YES" -eq 1 ]; then
            yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null || true
        else
            "$SDKMANAGER" --sdk_root="$SDK" --licenses </dev/tty || true
        fi
        "$SDKMANAGER" --sdk_root="$SDK" "${TO_INSTALL[@]}"
        for entry in "${SDK_PACKAGES[@]}"; do
            pkg="${entry%%|*}"
            path="${entry#*|}"
            if [[ " ${TO_INSTALL[*]} " == *" $pkg "* ]]; then
                if [ -e "$path" ]; then ok "$pkg" "installed"; else missing "$pkg" "install failed"; fi
            fi
        done
    else
        for pkg in "${TO_INSTALL[@]}"; do skipped "$pkg" "not installed"; done
        MISSING=$((MISSING + ${#TO_INSTALL[@]}))
    fi
fi

# Gradle reads the SDK location from ANDROID_HOME or android/local.properties (gitignored).
LOCAL_PROPS="$REPO_ROOT/android/local.properties"
if [ "$SDK_FROM_ENV" -eq 0 ] && [ -d "$SDK" ]; then
    if [ -f "$LOCAL_PROPS" ] && grep -q '^sdk\.dir=' "$LOCAL_PROPS"; then
        ok "local.properties" "$(grep '^sdk\.dir=' "$LOCAL_PROPS")"
    elif [ "$CHECK_ONLY" -eq 0 ]; then
        echo "sdk.dir=$SDK" >>"$LOCAL_PROPS"
        ok "local.properties" "wrote sdk.dir=$SDK"
    fi
    PROFILE_LINES+=("export ANDROID_HOME=\"$SDK\"" "export PATH=\"\$ANDROID_HOME/platform-tools:\$ANDROID_HOME/cmdline-tools/latest/bin:\$PATH\"")
fi

# ---------------------------------------------------------------------------------------------
step "Python tools (uv and .venv)"
UV="$(command -v uv || true)"
[ -z "$UV" ] && [ -x "$HOME/.local/bin/uv" ] && UV="$HOME/.local/bin/uv"
if [ -n "$UV" ]; then
    ok "uv" "$("$UV" --version)"
elif [ "$CHECK_ONLY" -eq 1 ]; then
    missing "uv" "not found"
elif ! have curl; then
    skipped "uv" "needs curl first"
    MISSING=$((MISSING + 1))
elif ask "Install uv (Astral's Python package manager) to ~/.local/bin with its official installer?"; then
    curl -LsSf https://astral.sh/uv/install.sh | env UV_NO_MODIFY_PATH=1 sh
    UV="$HOME/.local/bin/uv"
    ok "uv" "$("$UV" --version)"
    have uv || PROFILE_LINES+=("export PATH=\"\$HOME/.local/bin:\$PATH\"")
else
    skipped "uv" "not installed"
    MISSING=$((MISSING + 1))
fi

VENV_PY="$REPO_ROOT/.venv/bin/python"
venv_ok() {
    [ -x "$VENV_PY" ] && "$VENV_PY" -c "import numpy, scipy, cv2, matplotlib, aiohttp, pytest" >/dev/null 2>&1
}
if venv_ok; then
    ok ".venv" "$("$VENV_PY" --version)"
elif [ "$CHECK_ONLY" -eq 1 ]; then
    missing ".venv" "missing or incomplete (run: uv sync --no-install-project)"
elif [ -z "$UV" ]; then
    skipped ".venv" "needs uv first"
    MISSING=$((MISSING + 1))
elif ask "Create .venv with the Python dependencies (uv sync)?"; then
    (cd "$REPO_ROOT" && "$UV" sync --no-install-project)
    if venv_ok; then ok ".venv" "$("$VENV_PY" --version)"; else missing ".venv" "uv sync did not finish"; fi
else
    skipped ".venv" "not created"
    MISSING=$((MISSING + 1))
fi

# ---------------------------------------------------------------------------------------------
echo
if [ "${#PROFILE_LINES[@]}" -gt 0 ]; then
    echo "Add these lines to your shell profile (~/.bashrc, ~/.zshrc) so the tools are found later:"
    printf '    %s\n' "${PROFILE_LINES[@]}"
    echo
fi
if [ "$MISSING" -eq 0 ]; then
    echo "Everything is in place. Try:"
    echo "    cd android && ./gradlew :core:test :app:assembleDebug"
    echo "    .venv/bin/pytest"
else
    echo "$MISSING item(s) missing; see above."
fi
exit "$([ "$MISSING" -eq 0 ] && echo 0 || echo 1)"
