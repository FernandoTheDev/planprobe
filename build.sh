#!/usr/bin/env bash
# Plan Probe build for Linux/macOS. No Gradle: javac -> d8 -> aapt2 -> zipalign -> apksigner.
# Usage: ./build.sh [install]
set -euo pipefail

cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
PLATFORM="${PLATFORM:-}"
BT_VERSION="${BT_VERSION:-}"

if [[ -z "$BT_VERSION" ]]; then
    BT_VERSION="$(ls -1 "$SDK/build-tools" 2>/dev/null | sort -V | tail -1 || true)"
fi
if [[ -z "$PLATFORM" ]]; then
    for candidate in android-36 android-35 android-34 android-33; do
        if [[ -d "$SDK/platforms/$candidate" ]]; then PLATFORM="$candidate"; break; fi
    done
    if [[ -z "$PLATFORM" ]]; then
        PLATFORM="$(ls -1 "$SDK/platforms" 2>/dev/null | sort -V | tail -1 || true)"
    fi
fi

BT="$SDK/build-tools/$BT_VERSION"
AJ="$SDK/platforms/$PLATFORM/android.jar"

if [[ -z "$BT_VERSION" || ! -x "$BT/d8" ]]; then
    echo "build-tools não encontrado em $SDK/build-tools" >&2
    exit 1
fi
if [[ ! -f "$AJ" ]]; then
    echo "android.jar não encontrado em $AJ" >&2
    exit 1
fi

if ! command -v javac >/dev/null 2>&1; then
    echo "javac não encontrado no PATH (instale um JDK 17+)" >&2
    exit 1
fi

echo "[0/6] limpando artefatos do app"
rm -rf build/classes build/dex build/module-dex build/res build/gen \
       build/base.apk build/aligned.apk build/plan-probe.apk build/plan-probe.apk.idsig \
       build/classes.jar build/res.zip
mkdir -p build/classes build/dex build/res

echo "[1/6] javac ($PLATFORM)"
javac -source 8 -target 8 -Xlint:-options \
    -bootclasspath "$AJ:$BT/core-lambda-stubs.jar" \
    -d build/classes \
    $(find src -name '*.java' | sort)

echo "[2/6] d8 (app)"
jar cf build/classes.jar -C build/classes .
"$BT/d8" --release --min-api 26 --lib "$AJ" --output build/dex build/classes.jar

echo "[3/6] aapt2 (recursos e manifesto)"
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$AJ" \
    --manifest AndroidManifest.xml \
    --min-sdk-version 26 --target-sdk-version 36 \
    --auto-add-overlay \
    -R build/res.zip

echo "[4/6] empacotando classes.dex"
if command -v zip >/dev/null 2>&1; then
    (cd build/dex && zip -q -u ../base.apk classes.dex)
else
    jar uf build/base.apk -C build/dex classes.dex
fi

echo "[5/6] alinhando e assinando"
"$BT/zipalign" -f 4 build/base.apk build/aligned.apk

KS="${DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}"
if [[ ! -f "$KS" ]]; then
    mkdir -p "$(dirname "$KS")"
    keytool -genkeypair -v -keystore "$KS" -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US" >/dev/null
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --out build/plan-probe.apk build/aligned.apk
"$BT/apksigner" verify build/plan-probe.apk

echo "[6/6] módulo Billing (para o bridge)"
if [[ -f libs/classes.jar ]]; then
    mkdir -p build/module-dex
    "$BT/d8" --release --min-api 26 --lib "$AJ" --output build/module-dex libs/classes.jar
    if command -v zip >/dev/null 2>&1; then
        (cd build/module-dex && rm -f ../module.apk && zip -q -j ../module.apk classes.dex)
    else
        (cd build/module-dex && rm -f ../module.apk && jar cfM ../module.apk classes.dex)
    fi
    echo "  build/module.apk"
else
    echo "  libs/classes.jar ausente; pulando módulo"
fi

echo
ls -lh build/plan-probe.apk
echo "SHA-256: $(sha256sum build/plan-probe.apk | cut -d' ' -f1)"

if [[ "${1:-}" == "install" ]]; then
    adb install -r build/plan-probe.apk
    adb shell am start -n com.kilocode.planprobe/.ScannerActivity
fi
