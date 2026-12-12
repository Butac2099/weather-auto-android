#!/usr/bin/env bash
set -euo pipefail

apk=$1
package=$2
tools="${ANDROID_HOME:?}/build-tools/36.0.0"
"$tools/apksigner" verify "$apk"
"$tools/zipalign" -c -P 16 4 "$apk"
badging=$("$tools/aapt" dump badging "$apk")
grep -qF "package: name='$package'" <<<"$badging"
grep -qF "sdkVersion:'29'" <<<"$badging"
grep -qF "targetSdkVersion:'36'" <<<"$badging"
grep -qF "launchable-activity: name='dev.weatherauto.app.MainActivity'" <<<"$badging"

# Compose and DataStore ship transitive native libraries.
entries=$(unzip -Z -1 "$apk")
for abi in arm64-v8a x86_64; do
    grep -Eq "^lib/$abi/[^/]+\.so$" <<<"$entries"
done
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
while IFS= read -r library; do
    unzip -p "$apk" "$library" > "$scratch/current.so"
    loads=$(readelf -lW "$scratch/current.so" | awk '$1 == "LOAD" { print $NF }')
    test -n "$loads"
    while IFS= read -r align; do
        [[ "$align" =~ ^0x[0-9a-fA-F]+$ ]] && (( align >= 16384 ))
    done <<< "$loads"
    printf '16 KiB aligned: %s\n' "$library"
done < <(grep -E '^lib/[^/]+/[^/]+\.so$' <<<"$entries")
