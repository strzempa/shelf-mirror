#!/bin/bash
# Builds build/ShelfMirror.apk: native core (native/build-native.sh) + Java app, without Gradle.
#
# First time: scripts/fetch-deps.sh && scripts/build-openssl.sh. Needs the Android SDK
# (build-tools, a platform, the NDK) and a JDK 17+. Signing key, in order:
#   KEYSTORE / KEYSTORE_PASS / KEY_ALIAS from the environment or from ./local.env,
#   otherwise a throw-away key is generated in ./local.keystore on the first build.
# SKIP_NATIVE=1 rebuilds only the Java side.
set -euo pipefail
cd "$(dirname "$0")"
[ -f local.env ] && . ./local.env
. scripts/env.sh
BT=$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)
JAR=$(ls -d "$SDK"/platforms/android-*/android.jar | sort -V | tail -1)

KEYSTORE=${KEYSTORE:-local.keystore}
KEYSTORE_PASS=${KEYSTORE_PASS:-android}
KEY_ALIAS=${KEY_ALIAS:-mirror}
[ -f "$KEYSTORE" ] || keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KEYSTORE_PASS" -keypass "$KEYSTORE_PASS" \
  -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Shelf Mirror" >/dev/null

# Release builds set VERSION_NAME (from the git tag, e.g. 1.2.0); the code is derived from it.
VERSION_ARGS=()
if [ -n "${VERSION_NAME:-}" ]; then
  IFS=. read -r v1 v2 v3 <<< "$VERSION_NAME"
  VERSION_CODE=${VERSION_CODE:-$(( ${v1:-0} * 10000 + ${v2:-0} * 100 + ${v3:-0} ))}
  VERSION_ARGS=(--version-name "$VERSION_NAME" --version-code "$VERSION_CODE" --replace-version)
fi

[ "${SKIP_NATIVE:-0}" = 1 ] || ./native/build-native.sh
B=build/app
rm -rf $B && mkdir -p $B/gen $B/classes $B/dex
"$BT/aapt2" compile --dir app/res -o $B/res.zip
"$BT/aapt2" link -I "$JAR" ${VERSION_ARGS[@]+"${VERSION_ARGS[@]}"} --manifest app/AndroidManifest.xml --java $B/gen -o $B/unsigned.apk $B/res.zip
javac --release 8 -Xlint:-options -encoding UTF-8 -classpath "$JAR" -d $B/classes $(find app/src $B/gen -name '*.java')
"$BT/d8" --min-api 26 --lib "$JAR" --output $B/dex $(find $B/classes -name '*.class')
cp $B/unsigned.apk $B/with-code.apk
(cd $B/dex && zip -q ../with-code.apk classes.dex)
mkdir -p $B/lib/lib
for abi in $ABIS; do
  [ -f "app/libs/$abi/libairplay.so" ] && cp -r "app/libs/$abi" $B/lib/lib/
done
(cd $B/lib && zip -q -r ../with-code.apk lib)
"$BT/zipalign" -f -p 4 $B/with-code.apk $B/aligned.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KEYSTORE_PASS" --ks-key-alias "$KEY_ALIAS" \
  --out build/ShelfMirror.apk $B/aligned.apk
echo "OK: $(pwd)/build/ShelfMirror.apk"
