#!/bin/bash
# Build and install Hodegos as an in-place update (keeps the home-screen icon and your settings).
# Set ANDROID_SERIAL to choose the phone.
set -euo pipefail
cd "$(dirname "$0")/.."
# HODEGOS_BUILD names another build command, such as a wrapper of your own that supplies a permanent signing key
BUILD=${HODEGOS_BUILD:-app/build.sh}
"$BUILD" >/dev/null 2>&1 || "$BUILD"
adb install -r app/build/hodegos.apk | tail -1
adb shell pm grant dev.hodegos android.permission.BLUETOOTH_CONNECT 2>/dev/null || true
