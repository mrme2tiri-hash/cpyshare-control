# Direct video server

Only Android Direct video uses direct-server.jar. The PC and audio paths retain stock scrcpy. The patch extends the scrcpy 5.0.1 control stream with single-byte requests 101–124 for 1–24 Mbps. Only the encoder thread calls MediaCodec.setParameters. Unsupported rate changes leave the stream running. No encoder reset or extra connection is needed.

Rebuild from the repository root with ANDROID_HOME set and Android SDK 35 installed. Upstream scrcpy is Apache 2.0 licensed (see third_party/scrcpy-LICENSE).

```sh
set -eu
work=$(mktemp -d)
curl -fLsS https://codeload.github.com/Genymobile/scrcpy/tar.gz/refs/tags/v5.0.1 -o "$work/src.tar.gz"
echo "a24b996ac23d0f674d3237c00b39a97829d8acbe9e1657a6c216fd51ea488ee5  $work/src.tar.gz" | sha256sum -c -
tar -xzf "$work/src.tar.gz" -C "$work"
server="$work/scrcpy-5.0.1/server"
patch -d "$server" -p1 < companion/direct-server/bitrate.patch
(cd "$server" && ANDROID_PLATFORM=35 ANDROID_BUILD_TOOLS=35.0.0 bash build_without_gradle.sh)
cmp "$server/build_manual/scrcpy-server" companion/android/assets/direct-server.jar
```

If updating the server, review changes and update the pinned digest in companion/build.sh.
