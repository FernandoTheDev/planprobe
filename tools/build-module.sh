#!/usr/bin/env bash
# Build only the Billing module APK used by the Frida bridge.
set -euo pipefail
cd "$(dirname "$0")/.."

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
BT_VERSION="${BT_VERSION:-$(ls -1 "$SDK/build-tools" 2>/dev/null | sort -V | tail -1)}"
PLATFORM="${PLATFORM:-}"
if [[ -z "$PLATFORM" ]]; then
    for candidate in android-36 android-35 android-34; do
        if [[ -d "$SDK/platforms/$candidate" ]]; then PLATFORM="$candidate"; break; fi
    done
fi
BT="$SDK/build-tools/$BT_VERSION"
AJ="$SDK/platforms/$PLATFORM/android.jar"

if [[ ! -f libs/classes.jar ]]; then
    echo "libs/classes.jar não encontrado" >&2
    exit 1
fi
if [[ ! -x "$BT/d8" || ! -f "$AJ" ]]; then
    echo "d8/android.jar não encontrados (Android SDK)" >&2
    exit 1
fi

rm -rf build/module-dex
mkdir -p build/module-dex
"$BT/d8" --release --min-api 26 --lib "$AJ" --output build/module-dex libs/classes.jar
rm -f build/module.apk
if command -v zip >/dev/null 2>&1; then
    (cd build/module-dex && zip -q -j ../module.apk classes.dex)
else
    (cd build/module-dex && jar cfM ../module.apk classes.dex)
fi
ls -lh build/module.apk
