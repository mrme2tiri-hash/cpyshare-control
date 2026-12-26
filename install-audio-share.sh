#!/usr/bin/env bash
# Optional upstream Linux server. The normal installer never downloads it.
set -euo pipefail
if (( EUID == 0 )) || [[ $(uname -sm) != "Linux x86_64" ]]; then
    echo "Run as your desktop user on x86_64 Linux." >&2
    exit 1
fi
for tool in curl sha256sum tar pactl; do
    command -v "$tool" >/dev/null || { echo "Missing $tool. Install it on this PC and try again." >&2; exit 1; }
done
version=0.3.4
# SHA-256 from the upstream v0.3.4 .sha256 release asset.
digest=dcf25cba5c19f0bed8c12ec7c374521e5c7d98be50d0ce9886251610bb43524f
url="https://github.com/mkckr0/audio-share/releases/download/v$version/audio-share-server-cmd-linux.tar.gz"
dest="$HOME/.local/lib/cpyshare-control/audio-share"
mkdir -p "$dest"
work=$(mktemp -d "$dest/.install.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
cd "$work"
curl -q --silent --fail --location --show-error --proto '=https' --proto-redir '=https' --max-time 120 --output server.tar.gz "$url"
printf '%s  server.tar.gz\n' "$digest" | sha256sum --check
tar -xzf server.tar.gz --no-same-owner audio-share-server-cmd/bin/as-cmd audio-share-server-cmd/LICENSE
chmod 755 audio-share-server-cmd/bin/as-cmd
audio-share-server-cmd/bin/as-cmd --version
mv -f audio-share-server-cmd/LICENSE "$dest/LICENSE"
mv -f audio-share-server-cmd/bin/as-cmd "$dest/as-cmd"
echo "Installed Audio Share $version. Open cpyshare control → Preferences → Device settings → Audio to start it."
