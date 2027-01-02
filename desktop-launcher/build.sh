#!/bin/bash
set -eu
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:?}/platforms/android-35/android.jar"
export PATH="$ANDROID_HOME/build-tools/35.0.0:$PATH"
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
javac -source 11 -target 11 -cp "$sdk" -d "$dir" Desktop.java
d8 --lib "$sdk" --min-api 29 --output "$dir" "$dir"/local/cpyshare/desktop/*.class
aapt2 link -I "$sdk" --manifest AndroidManifest.xml -o "$dir/raw.apk"
zip -jq "$dir/raw.apk" "$dir/classes.dex"
zipalign -f 4 "$dir/raw.apk" "$dir/aligned.apk"
apksigner sign --ks "${DESKTOP_KEY:?}" --ks-pass env:DESKTOP_PASS --out "$dir/desktop.apk" "$dir/aligned.apk"
apksigner verify "$dir/desktop.apk"
cp "$dir/desktop.apk" "$1"
