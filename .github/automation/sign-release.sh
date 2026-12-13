#!/usr/bin/env bash
set -euo pipefail

unsigned=$1
output=$2
tools="${ANDROID_HOME:?}/build-tools/36.0.0"
: "${WEATHER_AUTO_KEYSTORE_BASE64:?Configure the permanent Weather Auto keystore in the release environment}"
: "${WEATHER_AUTO_STORE_PASSWORD:?Configure the keystore password}"
: "${WEATHER_AUTO_KEY_ALIAS:?Configure the key alias}"
: "${WEATHER_AUTO_KEY_PASSWORD:?Configure the key password}"
expected=$(printf '%s' "${EXPECTED_CERT:?Pin the permanent certificate SHA-256}" | tr -d '[:space:]:' | tr 'A-F' 'a-f')
[[ "$expected" =~ ^[0-9a-f]{64}$ ]]

umask 077
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
printf '%s' "$WEATHER_AUTO_KEYSTORE_BASE64" | base64 --decode > "$scratch/keystore"
unset WEATHER_AUTO_KEYSTORE_BASE64

"$tools/zipalign" -f -P 16 4 "$unsigned" "$scratch/aligned.apk"
"$tools/apksigner" sign     --ks "$scratch/keystore"     --ks-key-alias "$WEATHER_AUTO_KEY_ALIAS"     --ks-pass env:WEATHER_AUTO_STORE_PASSWORD     --key-pass env:WEATHER_AUTO_KEY_PASSWORD     --out "$scratch/signed.apk" "$scratch/aligned.apk"
unset WEATHER_AUTO_STORE_PASSWORD WEATHER_AUTO_KEY_PASSWORD

report=$("$tools/apksigner" verify --print-certs "$scratch/signed.apk")
actual=$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' <<<"$report")
signers=$(grep -c '^Signer #[0-9]\+ certificate SHA-256 digest:' <<<"$report")
if [[ "$signers" != 1 || "$actual" != "$expected" ]]; then
    printf '%s\n' 'Unexpected release APK signing certificate.' >&2
    exit 1
fi
.github/automation/verify-apk.sh "$scratch/signed.apk" dev.weatherauto.app

mkdir -p "$(dirname "$output")"
mv "$scratch/signed.apk" "$output"
(
    cd "$(dirname "$output")"
    asset=$(basename "$output")
    sha256sum -- "$asset" > "$asset.sha256"
    sha256sum -c -- "$asset.sha256"
)
printf 'Verified release certificate SHA-256: %s\n' "$actual"
