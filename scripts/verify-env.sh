#!/usr/bin/env bash
set -euo pipefail

PASS=0
FAIL=0

check() {
    local label="$1"
    shift
    if out=$("$@" 2>&1); then
        local first_line
        first_line=$(echo "$out" | grep -E '[^[:space:]-]' | head -n 1 || true)
        printf "[OK]   %-24s %s\n" "$label" "$first_line"
        PASS=$((PASS + 1))
    else
        printf "[FAIL] %-24s %s\n" "$label" "$(echo "$out" | head -n 1)"
        FAIL=$((FAIL + 1))
    fi
}

export MPLCONFIGDIR="${MPLCONFIGDIR:-/tmp/matplotlib}"

echo "=== x-3d-led Toolchain Verification ==="
check "Java (JDK 17+)" java -version
check "Gradle" gradle --version
check "ktlint" ktlint --version
check "adb (Android SDK)" adb --version
check "sdkmanager" sdkmanager --version
check "android CLI" android --version
check "Python (.venv)" /workspaces/x-3d-led/.venv/bin/python --version
check "pytest (.venv)" /workspaces/x-3d-led/.venv/bin/pytest --version
check "ruff (.venv)" /workspaces/x-3d-led/.venv/bin/ruff --version
check "Python sim libs" /workspaces/x-3d-led/.venv/bin/python -c "import numpy, scipy, cv2, matplotlib, aiohttp, PIL; print(f'numpy={numpy.__version__}, scipy={scipy.__version__}, cv2={cv2.__version__}, aiohttp={aiohttp.__version__}')"

echo ""
echo "=== Android SDK Packages ==="
if [ -d "${ANDROID_HOME:-/opt/android-sdk}" ]; then
    sdkmanager --list_installed | sed 's/^/  /'
else
    echo "  [FAIL] ANDROID_HOME (${ANDROID_HOME:-/opt/android-sdk}) not found"
    FAIL=$((FAIL + 1))
fi

echo ""
echo "=== Summary: $PASS passed, $FAIL failed ==="
exit "$FAIL"
