#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:-$HOME/Android/Sdk}"
tools="$sdk/build-tools/35.0.0"
platform="$sdk/platforms/android-35/android.jar"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
java -m jdk.compiler/com.sun.tools.javac.Main -source 8 -target 8 -Xlint:-options \
    -bootclasspath "$platform:$tools/core-lambda-stubs.jar" -d "$work" src/local/tablet/keypad/*.java
"$tools/d8" --min-api 26 --lib "$platform" --output "$work/keys.jar" "$work/local/tablet/keypad/KeySink.class"
cp "$work/keys.jar" ../companion/live.jar
