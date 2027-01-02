#!/usr/bin/env bash
# Standalone Android build, no Gradle repository or Android Studio project required.
set -euo pipefail
umask 077
cd -- "$(dirname -- "$(readlink -f -- "$0")")"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}
platform="$sdk/platforms/android-35/android.jar"
tools="$sdk/build-tools/35.0.0"
if [[ ! -f $platform || ! -x $tools/d8 ]]; then
    echo 'Install Android SDK platform 35 and build-tools 35.0.0. See docs/audio-share.md.' >&2
    exit 1
fi
for tool in java javac keytool zip unzip; do
    command -v "$tool" >/dev/null || { echo "Missing $tool" >&2; exit 1; }
done
manifest=android/AndroidManifest.xml
output=build/cpyshare-companion.apk
sources=(android/src/local/tablet/companion/*.java android/src/io/github/muntashirakon/adb/*.java)
if (( $# > 1 )) || [[ $# == 1 && $1 != --unsigned && $1 != --alpha ]]; then echo "Usage: ./build.sh [--unsigned|--alpha]" >&2; exit 1; fi
# https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar
zxing=../third_party/zxing-core-3.5.3.jar
echo "8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82  $zxing" | sha256sum -c -
adb=../third_party/adblib-1.3.jar
echo "09cc65b6c457e54f796ebd262aa663a94d84ec13b983cf6f8dd84b29a2416c2e  $adb" | sha256sum -c -
echo "764eb6f79811d5211fe9df341120882ba9994c7a61b897d7bf3fb662e53bc536  android/assets/scrcpy-server.jar" | sha256sum -c -
echo "2739c7259de9f5e448eddbd39fd4b41c24afb0156fdbfc6d90981e8dc774ff30  android/assets/direct-server.jar" | sha256sum -c -
mkdir -p build
work=$(mktemp -d "$PWD/build/tmp.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
assets=android/assets
res=android/res
if [[ ${1:-} == --alpha ]]; then
    # Keep Java component names intact while isolating the app UID and video task.
    sed -e 's/package="local.tablet.companion"/package="local.tablet.companion.alpha"/' \
        -e 's/android:name="\./android:name="local.tablet.companion./g' \
        -e 's/local.tablet.companion.preview/local.tablet.companion.alpha.preview/' \
        -e 's/android:label="cpyshare control"/android:label="cpyshare Alpha"/' \
        -e 's/android:versionCode="[^"]*" android:versionName="[^"]*"/android:versionCode="116" android:versionName="0.15.0-alpha.7"/' \
        -e '/<uses-sdk/a\    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW"/>' \
        -e '/<uses-sdk/a\    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE"/>' \
        "$manifest" > "$work/AndroidManifest.xml"
    manifest="$work/AndroidManifest.xml"
    assets="$work/alpha-assets"
    cp -R android/assets "$assets"
    printf 'floating\tHow do I use the floating window?\tHold PiP or open the video mode menu and choose Floating window. If the shortcut fails, open Settings → Apps → Special app access → Display over other apps → cpyshare Alpha and turn it on. You can also search Settings for “draw over other apps” or “appear on top”. If blocked and you trust this build, hold the app icon and tap App info → ⋮ → Allow restricted settings if available. Retry the switch, return to cpyshare and tap Check permission or hold PiP again. Hold Rotate to restore the original rotation. Drag the dots to move and the lower bar to resize. Tap the touch icon to enable remote taps and swipes. Touch turns off when minimized or reconnecting. View-only shares stay view-only. Tap minus to minimize, the bubble to reopen, the corners to return to fullscreen or × to stop. Android may hide overlays on sensitive screens. Native PiP remains available without this permission.\n' >> "$assets/help.tsv"
    printf 'floating\tMove with the dots and resize with the bottom bar. The touch icon enables remote taps and swipes on supported streams.\n' >> "$assets/brief.tsv"
    res="$work/res"
    cp -R android/res "$res"
    sed -i 's/#1266C5/#7041BA/' "$res/values/colors.xml"
    output=build/cpyshare-alpha.apk
fi
mkdir "$work/classes" "$work/dex" "$work/media" "$work/assets"
mkdir "$work/keypad"
javac -source 8 -target 8 -Xlint:-options -bootclasspath "$tools/core-lambda-stubs.jar:$platform" -d "$work/keypad" ../keypad/src/local/tablet/keypad/KeySink.java
"$tools/d8" --min-api 26 --lib "$platform" --output "$work/assets/keys.jar" "$work/keypad/local/tablet/keypad/KeySink.class"
javac -source 8 -target 8 -Xlint:-options -bootclasspath "$tools/core-lambda-stubs.jar:$platform" -d "$work/media" android/media/MediaSnapshot.java android/src/local/tablet/companion/MediaReader.java android/src/local/tablet/companion/{MediaLink,TcpAudioRelay,TcpVideoRelay,AudioInvite,Link}.java
"$tools/d8" --min-api 29 --lib "$platform" --output "$work/media" "$work/media"/*.class "$work/media/local/tablet/companion"/*.class
(cd "$work/media" && zip -q ../assets/media.jar classes.dex)
wireless=../third_party/wireless
(cd "$wireless" && sha256sum -c SHA256SUMS)
deps=("$zxing" "$adb" "$wireless"/bcprov-jdk15to18-1.83.jar)
for name in conscrypt-android-2.5.3 libadb-android-3.1.1 spake2-android-2.2.1; do
    unzip -p "$wireless/$name.aar" classes.jar > "$work/$name.jar"
    deps+=("$work/$name.jar")
    if [[ $name != libadb-* ]]; then
        unzip -q "$wireless/$name.aar" 'jni/*/*.so' -d "$work"
    fi
done
mv "$work/jni" "$work/lib"
(cd rtc && CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags="-s -w -checklinkname=0" -o "$work/lib/arm64-v8a/libvideo.so" .)
classpath=$(IFS=:; echo "${deps[*]}")
javac -classpath "$classpath" -encoding UTF-8 -source 8 -target 8 -Xlint:-options -bootclasspath "$tools/core-lambda-stubs.jar:$platform" -d "$work/classes" "${sources[@]}"
classes=("$work"/classes/local/tablet/companion/*.class "$work"/classes/io/github/muntashirakon/adb/*.class)
"$tools/d8" --min-api 29 --lib "$platform" --output "$work/dex" "${classes[@]}" "${deps[@]}"
"$tools/aapt2" compile --dir "$res" -o "$work/res.zip"
"$tools/aapt2" link "$work/res.zip" -A "$assets" -A "$work/assets" -I "$platform" --manifest "$manifest" -o "$work/base.apk"
zip -qj "$work/base.apk" "$work"/dex/classes*.dex ../LICENSE ../NOTICE ../third_party/adblib-LICENSE ../third_party/scrcpy-LICENSE \
    "$wireless"/{GPL-3,LGPL-3,bcprov-LICENSE,boringssl-LICENSE,conscrypt-NOTICE}
(cd "$work" && zip -q base.apk lib/*/*.so)
"$tools/zipalign" -f -p 4 "$work/base.apk" "$work/aligned.apk"
if [[ ${1:-} == --unsigned ]]; then
    mv "$work/aligned.apk" build/cpyshare-unsigned.apk
    sha256sum build/cpyshare-unsigned.apk
    exit 0
fi
if [[ ${1:-} == --alpha ]]; then
    keys="${XDG_DATA_HOME:-$HOME/.local/share}/cpyshare-alpha"
    mkdir -p "$keys"
    if [[ ! -e "$keys/alpha.p12" && ! -e "$keys/password" ]]; then
        openssl rand -hex 32 > "$keys/password"
        keytool -genkeypair -storetype PKCS12 -keystore "$keys/alpha.p12" -storepass:file "$keys/password" \
            -alias alpha -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=cpyshare Alpha"
    fi
    "$tools/apksigner" sign --ks "$keys/alpha.p12" --ks-pass "file:$keys/password" --ks-key-alias alpha \
        --out "$work/signed.apk" "$work/aligned.apk"
    "$tools/apksigner" verify --print-certs "$work/signed.apk"
    mv "$work/signed.apk" "$output"
    sha256sum "$output"
    exit 0
fi
# Keep the development signing key off Git and reuse it for local updates.
keys="${XDG_DATA_HOME:-$HOME/.local/share}/cpyshare-control"
# Existing developers can sign an in-place update with the original key.
legacy="${XDG_DATA_HOME:-$HOME/.local/share}/tablet-gui"
if [[ ! -f "$keys/companion-debug.p12" && -f "$legacy/companion-debug.p12" ]]; then
    keys=$legacy
fi
mkdir -p "$keys"
if [[ ! -f "$keys/companion-debug.p12" ]]; then
    keytool -genkeypair -storetype PKCS12 -keystore "$keys/companion-debug.p12" -storepass android \
        -alias companion -keyalg RSA -keysize 3072 -validity 3650 -dname "CN=Local cpyshare control"
fi
"$tools/apksigner" sign --ks "$keys/companion-debug.p12" --ks-pass pass:android --ks-key-alias companion \
    --out "$work/signed.apk" "$work/aligned.apk"
"$tools/apksigner" verify --verbose "$work/signed.apk"
mv -f "$work/signed.apk" "$output"
sha256sum "$output"
