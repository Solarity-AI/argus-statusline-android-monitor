#!/usr/bin/env bash
# Run on the trusted signing machine from the repository root.
set -euo pipefail
umask 077
: "${SIGNING_DIR:?Set SIGNING_DIR to the private key directory outside the checkout}"
: "${ANDROID_HOME:?Set ANDROID_HOME}"
dir="$(cd "$SIGNING_DIR" && pwd -P)"
case "$dir/" in "$(pwd -P)/"*) echo 'Keep the signing key outside this checkout' >&2; exit 1;; esac
tools="$ANDROID_HOME/build-tools/36.0.0"
out=app/build/outputs/apk/release
./gradlew :app:assembleRelease
"$tools/zipalign" -f -P 16 4 "$out/app-release-unsigned.apk" "$out/aligned.apk"
"$tools/apksigner" sign --ks "$dir/statusline.p12" --ks-key-alias statusline \
    --ks-pass "file:$dir/store.pass" --out "$out/StatusLine.apk" "$out/aligned.apk"
"$tools/apksigner" verify --verbose "$out/StatusLine.apk"
"$tools/zipalign" -c -P 16 4 "$out/StatusLine.apk"
(cd "$out" && shasum -a 256 StatusLine.apk > StatusLine.apk.sha256 && cat StatusLine.apk.sha256)
