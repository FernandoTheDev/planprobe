#!/usr/bin/env bash
# Build do Plan Probe sem Gradle: javac -> d8 -> aapt2 -> zipalign -> apksigner.
set -euo pipefail

cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
BT_VERSION="${BT_VERSION:-36.0.0}"
BT="$SDK/build-tools/$BT_VERSION"
PLATFORM="${PLATFORM:-android-36}"
AJ="$SDK/platforms/$PLATFORM/android.jar"

if [[ ! -x "$BT/d8" ]]; then
    echo "build-tools não encontrado em $BT" >&2
    exit 1
fi
if [[ ! -f "$AJ" ]]; then
    echo "android.jar não encontrado em $AJ" >&2
    exit 1
fi

rm -rf build/classes build/dex build/base.apk build/aligned.apk build/plan-probe.apk build/plan-probe.apk.idsig
mkdir -p build/classes build/dex

echo "[1/5] javac"
javac -source 8 -target 8 -Xlint:-options \
    -bootclasspath "$AJ:$BT/core-lambda-stubs.jar" \
    -d build/classes \
    src/com/kilocode/planprobe/ScannerActivity.java \
    src/com/kilocode/planprobe/LiveResultReceiver.java

echo "[2/5] d8"
"$BT/d8" --release --min-api 26 --lib "$AJ" --output build/dex \
    $(find build/classes -name '*.class')

echo "[3/5] aapt2 link"
"$BT/aapt2" link -o build/base.apk -I "$AJ" \
    --manifest AndroidManifest.xml \
    --min-sdk-version 26 --target-sdk-version 36

echo "[4/5] empacotando classes.dex"
(cd build/dex && zip -q -u ../base.apk classes.dex)

echo "[5/5] alinhando e assinando"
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
echo
ls -lh build/plan-probe.apk
echo "SHA-256: $(sha256sum build/plan-probe.apk | cut -d' ' -f1)"

if [[ "${1:-}" == "install" ]]; then
    adb install -r build/plan-probe.apk
    adb shell am start -n com.kilocode.planprobe/.ScannerActivity
fi
