#!/usr/bin/env bash
set -euo pipefail

fail() {
    printf '::error title=Release signing::%s\n' "$1" >&2
    exit 1
}

unsigned=$1
output=$2
tools="${ANDROID_HOME:?}/build-tools/36.0.0"
for secret in WEATHER_AUTO_KEYSTORE_BASE64 WEATHER_AUTO_STORE_PASSWORD WEATHER_AUTO_KEY_ALIAS WEATHER_AUTO_KEY_PASSWORD; do
    [[ -n "${!secret:-}" ]] || fail "Set the $secret secret in the release environment."
done
[[ -n "${EXPECTED_CERT:-}" ]] || fail 'Set WEATHER_AUTO_CERT_SHA256 in the release environment.'
expected=$(printf '%s' "$EXPECTED_CERT" | tr -d '[:space:]' | tr '[:upper:]' '[:lower:]')
expected=${expected#sha256:}
expected=${expected//:/}
[[ "$expected" =~ ^[0-9a-f]{64}$ ]] ||
    fail 'WEATHER_AUTO_CERT_SHA256 must contain the certificate fingerprint (64 hexadecimal digits).'
[[ -s "$unsigned" ]] || fail 'The unsigned APK was not found or is empty.'

umask 077
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
if ! printf '%s' "$WEATHER_AUTO_KEYSTORE_BASE64" | tr -d '[:space:]' | base64 --decode > "$scratch/keystore"; then
    fail 'WEATHER_AUTO_KEYSTORE_BASE64 could not be decoded. Encode the existing keystore file as Base64.'
fi
[[ -s "$scratch/keystore" ]] || fail 'The decoded keystore is empty.'
unset WEATHER_AUTO_KEYSTORE_BASE64

"$tools/zipalign" -f -P 16 4 "$unsigned" "$scratch/aligned.apk" ||
    fail 'zipalign could not align the unsigned APK.'
if ! "$tools/apksigner" sign \
    --ks "$scratch/keystore" \
    --ks-key-alias "$WEATHER_AUTO_KEY_ALIAS" \
    --ks-pass env:WEATHER_AUTO_STORE_PASSWORD \
    --key-pass env:WEATHER_AUTO_KEY_PASSWORD \
    --out "$scratch/signed.apk" "$scratch/aligned.apk" > "$scratch/signing.log" 2>&1; then
    if grep -Eqi 'keystore password was incorrect|Keystore was tampered with, or password was incorrect' "$scratch/signing.log"; then
        fail 'The keystore rejected WEATHER_AUTO_STORE_PASSWORD.'
    fi
    if grep -Eqi 'does not contain key|no key found|entry .* does not contain a key' "$scratch/signing.log"; then
        fail 'The keystore has no private key for WEATHER_AUTO_KEY_ALIAS.'
    fi
    if grep -Eqi 'Cannot recover key|Failed to obtain key|Get Key failed' "$scratch/signing.log"; then
        fail 'The private key could not be opened with WEATHER_AUTO_KEY_PASSWORD.'
    fi
    fail 'apksigner could not use the release keystore. Check the keystore file, alias, and both passwords.'
fi
unset WEATHER_AUTO_STORE_PASSWORD WEATHER_AUTO_KEY_PASSWORD

report=$("$tools/apksigner" verify --print-certs "$scratch/signed.apk") ||
    fail 'apksigner could not verify the signed APK.'
actual=$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' <<<"$report")
signers=$(awk '/^Signer #[0-9]+ certificate SHA-256 digest:/ { count++ } END { print count+0 }' <<<"$report")
[[ "$signers" == 1 && "$actual" == "$expected" ]] ||
    fail 'The APK signing certificate does not match WEATHER_AUTO_CERT_SHA256.'
.github/automation/verify-apk.sh "$scratch/signed.apk" dev.weatherauto.app ||
    fail 'The signed APK failed package or 16 KiB compatibility verification.'

mkdir -p "$(dirname "$output")"
mv "$scratch/signed.apk" "$output"
(
    cd "$(dirname "$output")"
    asset=$(basename "$output")
    sha256sum -- "$asset" > "$asset.sha256"
    sha256sum -c -- "$asset.sha256"
)
printf 'Verified release certificate SHA-256: %s\n' "$actual"
