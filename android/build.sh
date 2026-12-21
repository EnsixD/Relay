#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK path}"
tools="$sdk/build-tools/34.0.0"
platform="$sdk/platforms/android-34/android.jar"
mkdir -p libs build
if ! test -e libs/webkit.aar; then
 curl -fL --retry 3 'https://dl.google.com/dl/android/maven2/androidx/webkit/webkit/1.12.1/webkit-1.12.1.aar' -o libs/webkit.aar
fi
echo '18a0a51ad129e0c8563f031d46c8a7e61169f56ae84e562a0d75686941262111  libs/webkit.aar' | sha256sum --check
unzip -p libs/webkit.aar classes.jar > libs/webkit.jar
rm -rf build/classes build/assets build/dex
mkdir -p build/{classes,assets,dex}
cp -R ui/. build/assets/
cp ../docs/Apache-2.0.txt ../NOTICE.md ../LICENSE build/assets/
cp -R ../icons ../relay.svg ../style.css ../RoscomVPN.json build/assets/
for file in ../appearance.css ../locale.js; do if test -f "$file"; then cp "$file" build/assets/; fi; done
"$tools/aapt2" compile --dir res -o build/res.zip
"$tools/aapt2" link -I "$platform" --manifest AndroidManifest.xml --java build/gen -A build/assets -o build/base.apk build/res.zip
javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -bootclasspath "$platform:$tools/core-lambda-stubs.jar" -cp libs/webkit.jar -d build/classes $(find src build/gen -name '*.java')
jar cf build/program.jar -C build/classes .
"$tools/d8" --release --min-api 28 --lib "$platform" --output build/dex build/program.jar libs/webkit.jar
cp build/base.apk build/unsigned.apk
(cd build/dex && jar uf0 ../unsigned.apk classes*.dex)
"$tools/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk
"$tools/apksigner" sign --ks "${RELAY_KEYSTORE:?Provide an absolute keystore path}" --ks-key-alias relay --ks-pass env:RELAY_STORE_PASSWORD --out build/Relay-Android.apk build/aligned.apk
"$tools/apksigner" verify --verbose build/Relay-Android.apk
