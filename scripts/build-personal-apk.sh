#!/usr/bin/env bash
# Builds the personal sideload APK: F-Droid flavor (no Google Play services), minified release,
# 64-bit ARM only, signed with a key kept outside the repository so every build can update the
# last one in place.
#
#   scripts/build-personal-apk.sh <signing.properties> <output.apk>
#
# signing.properties holds STORE_FILE, KEY_ALIAS and STORE_PASSWORD. Never commit it or the key.
set -euo pipefail

props="$1"
out="$2"
: "${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}"
bt="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"

store_file="$(grep '^STORE_FILE=' "$props" | cut -d= -f2-)"
key_alias="$(grep '^KEY_ALIAS=' "$props" | cut -d= -f2-)"
store_pass="$(grep '^STORE_PASSWORD=' "$props" | cut -d= -f2-)"

cd "$(dirname "$0")/.."
# Extra Gradle flags, e.g. GRADLE_ARGS="-PformatMavenCentralMirror=true" when Maven Central rate-limits.
./gradlew :app:assembleFdroidRelease -q ${GRADLE_ARGS:-}

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cp app/build/outputs/apk/fdroid/release/app-fdroid-release-unsigned.apk "$work/in.apk"
# 32-bit ARM libraries: not needed on a 64-bit phone.
zip -q -d "$work/in.apk" 'lib/armeabi-v7a/*' || true
"$bt/zipalign" -p -f 4 "$work/in.apk" "$work/aligned.apk"
STORE_PASS="$store_pass" "$bt/apksigner" sign \
  --ks "$store_file" --ks-key-alias "$key_alias" \
  --ks-pass env:STORE_PASS --key-pass env:STORE_PASS \
  --out "$out" "$work/aligned.apk"
"$bt/apksigner" verify "$out"
ls -la "$out"
