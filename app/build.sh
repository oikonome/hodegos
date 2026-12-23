#!/bin/bash
# Build Hodegos without Gradle: aapt2 + javac + d8 + apksigner. No dependencies beyond android.jar.
# Needs the Android SDK (build-tools and a platform) and a JDK 17 or newer.
set -euo pipefail
# the signing files may be named from the folder this is started in
for v in HODEGOS_KEYSTORE HODEGOS_KEYSTORE_PASS_FILE; do
  case "${!v:-}" in ""|/*) ;; *) printf -v "$v" '%s' "$PWD/${!v}" ;; esac
done
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}
BT=$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)
AJ=$SDK/platforms/$(ls "$SDK/platforms" | sort -V | tail -1)/android.jar
rm -rf build && mkdir -p build/classes build/dex
"$BT/aapt2" compile --dir res -o build/res.zip
# The license text shown under Settings > About > License: the repository's LICENSE, copied in at build time.
mkdir -p build/assets && cp ../LICENSE build/assets/LICENSE.txt
cp third_party/brouter/LICENSE build/assets/LICENSE-brouter.txt
cp third_party/brouter/NOTICE build/assets/NOTICE-brouter.txt
"$BT/aapt2" link -o build/unsigned.apk -I "$AJ" --manifest AndroidManifest.xml -A assets -A build/assets --java build/gen build/res.zip
javac --release 17 -nowarn -cp "$AJ" -d build/classes $(find src build/gen third_party -name '*.java')
"$BT/d8" --min-api 26 --lib "$AJ" --output build/dex $(find build/classes -name '*.class')
(cd build/dex && zip -q ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk
# Signing. With HODEGOS_KEYSTORE (a PKCS12 file), HODEGOS_KEYSTORE_PASS_FILE and HODEGOS_KEY_ALIAS set, that key
# signs: use your own permanent key so that updates install in place. Without them a debug key is made once in
# build-key/ and reused; it is for trying the app on your own phone, not for giving the APK to others.
if [ -n "${HODEGOS_KEYSTORE:-}" ]; then
  KS=$HODEGOS_KEYSTORE; PW=${HODEGOS_KEYSTORE_PASS_FILE:?set HODEGOS_KEYSTORE_PASS_FILE}; ALIAS=${HODEGOS_KEY_ALIAS:-hodegos}
else
  KS=build-key/debug.p12; PW=build-key/debug.pass; ALIAS=hodegos
  if [ ! -s "$KS" ]; then
    mkdir -p build-key && chmod 700 build-key && echo "hodegos-debug" > "$PW"
    keytool -genkeypair -keystore "$KS" -storetype PKCS12 -storepass:file "$PW" -alias "$ALIAS" -keyalg RSA -keysize 2048 \
      -validity 10000 -dname "CN=Hodegos debug build" >build/sign.log 2>&1 || { cat build/sign.log >&2; echo "no debug key made" >&2; exit 1; }
  fi
  echo "signed with the debug key in app/build-key/" >&2
fi
# the messages are shown only when it fails: newer JDKs print harmless warnings here
"$BT/apksigner" sign --ks "$KS" --ks-type PKCS12 --ks-pass "file:$PW" --ks-key-alias "$ALIAS" --out build/hodegos.apk build/aligned.apk 2>build/sign.log \
  || { cat build/sign.log >&2; echo "signing failed" >&2; exit 1; }
echo build/hodegos.apk
