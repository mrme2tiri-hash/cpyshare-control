#!/usr/bin/env bash
# Run locally with the original keystore. No passwords in arguments or logs.
set -euo pipefail
umask 077
here=$(cd -- "$(dirname -- "$0")" && pwd)
source_apk=${1:-"$here/cpyshare-unsigned.apk"}
key=${2:-"$HOME/cpyshare-signing.p12"}
out=${3:-"$here/cpyshare-dashboard.apk"}
expected=422c3fd1a7bdac9240e03f8f65a475c7b14cf8d9b1f23b741056f7ab7c8fbab7
if [[ ! -s "$source_apk" || ! -s "$key" ]]; then
    echo "Usage: bash sign-dashboard.sh unsigned.apk keystore.p12 [output.apk]" >&2
    exit 1
fi
if [[ -e "$out" ]]; then echo "Output already exists. Choose a new filename." >&2; exit 1; fi
if ! command -v apksigner >/dev/null; then
    echo "Install apksigner first. On Termux run pkg install apksigner." >&2
    exit 1
fi
dir=$(mktemp -d)
trap 'rm -rf -- "$dir"' EXIT
apksigner sign --ks "$key" --ks-key-alias companion --ks-type PKCS12 \
    --out "$dir/signed.apk" "$source_apk"
report=$(apksigner verify --print-certs "$dir/signed.apk")
digest=$(printf '%s\n' "$report" | sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p')
if [[ "$digest" != "$expected" ]]; then
    echo "Certificate does not match the existing companion. No output saved." >&2
    exit 1
fi
cp "$dir/signed.apk" "$out"
echo "Verified original cpyshare certificate."
sha256sum "$out"
