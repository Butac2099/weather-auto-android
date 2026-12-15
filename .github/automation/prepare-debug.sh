#!/usr/bin/env bash
set -euo pipefail

apk=$1
target=$2
.github/automation/verify-apk.sh "$apk" dev.weatherauto.app.debug
unzip -tq "$apk"
badging=$("$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging "$apk")
code=$(sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p' app/build.gradle.kts)
version=$(sed -n 's/^ *versionName = "\([^"]*\)"$/\1/p' app/build.gradle.kts)
test "$(basename "$target")" = "WeatherAuto-v$version.apk"
grep -Fq "versionCode='$code' versionName='$version'" <<<"$badging"
grep -q '^application-debuggable' <<<"$badging"
mkdir -p "$(dirname "$target")"
cp -- "$apk" "$target"
cd "$(dirname "$target")"
name=$(basename "$target")
sha256sum "$name" > "$name.sha256"
sha256sum -c "$name.sha256"
