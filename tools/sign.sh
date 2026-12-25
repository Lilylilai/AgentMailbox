#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out=app/build/release
sdk=$out/sdk/android-37.0
apk=$out/Agent-Mailbox-1.0.0-rc.1.apk
"$sdk/apksigner" sign --ks "${KEYSTORE:?path to PKCS12}" --ks-key-alias agent-mailbox --ks-pass "file:${PASSWORD_FILE:?path to password}" --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true --v4-signing-enabled false --out "$apk" "$out/unsigned.apk"
"$sdk/apksigner" verify -v --print-certs "$apk"
"$sdk/zipalign" -c -p 4 "$apk"
cd "$out"
sha256sum "$(basename "$apk")" | tee "$(basename "$apk").sha256"
