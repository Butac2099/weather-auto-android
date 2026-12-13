#!/usr/bin/env bash
set -euo pipefail

old=$1
new=$2
tools="${ANDROID_HOME:?}/build-tools/36.0.0"

read_apk() {
    local apk=$1 badging report
    badging=$("$tools/aapt" dump badging "$apk")
    report=$("$tools/apksigner" verify --print-certs "$apk")
    package=$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$badging")
    version=$(sed -n "s/^package:.* versionCode='\([^']*\)'.*/\1/p" <<<"$badging")
    cert=$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' <<<"$report")
    [[ -n "$package" && "$version" =~ ^[1-9][0-9]{0,9}$ && "$cert" =~ ^[a-f0-9]{64}$ ]]
    [[ $(grep -c '^Signer #[0-9]\+ certificate SHA-256 digest:' <<<"$report") == 1 ]]
    printf '%s: applicationId=%s versionCode=%s certificate SHA-256=%s\n' "$(basename "$apk")" "$package" "$version" "$cert"
    sha256sum -- "$apk"
}

read_apk "$old"
old_package=$package old_version=$version old_cert=$cert
read_apk "$new"
if [[ "$old_package" != "$package" || "$old_cert" != "$cert" ]]; then
    printf '%s\n' 'In-place update is incompatible: application ID or signing certificate differs.' >&2
    exit 1
fi
if (( version <= old_version )); then
    printf '%s\n' 'The new APK must have a higher versionCode.' >&2
    exit 1
fi
printf '%s\n' 'APK identity, certificate and version permit an in-place update. Verify data retention on device.'
