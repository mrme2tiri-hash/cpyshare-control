#!/usr/bin/env bash
# Build test packages from an already tested release binary.
set -euo pipefail
cd "$(dirname "$0")/.."
version=$(awk -F '"' '/^version = /{print $2;exit}' Cargo.toml)
[[ $(uname -m) == x86_64 && $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
out="$PWD/artifacts"
mkdir -p "$out"
HOME="$work/home" bash install-audio-share.sh
audio="$work/home/.local/lib/cpyshare-control/audio-share"
for variant in standard full; do
    name=cpyshare-control
    other=cpyshare-control-full
    audio_deps=''
    if [[ $variant == full ]]; then
        name=cpyshare-control-full
        other=cpyshare-control
        audio_deps=', libpipewire-0.3-0t64, libpulse0'
    fi
    root="$work/$variant"
    app="$root/usr/lib/cpyshare-control"
    doc="$root/usr/share/doc/$name"
    mkdir -p "$app"/{companion,tools,packaging} "$doc"
    install -Dm755 packaging/package-launch.sh "$root/usr/bin/cpyshare-control"
    install -Dm644 packaging/local.cpyshare.control.desktop "$root/usr/share/applications/local.cpyshare.control.desktop"
    install -Dm644 packaging/local.cpyshare.control.svg "$root/usr/share/icons/hicolor/scalable/apps/local.cpyshare.control.svg"
    install -m755 target/release/cpyshare-control "$app/"
    install -m644 companion/{connect.py,cpyshare-companion.apk,live.jar} "$app/companion/"
    install -m644 tools/adb_audio_relay.py "$app/tools/"
    install -m644 uninstall.py "$app/"
    install -m644 packaging/{*.service,env.example,dependencies.sh,local.cpyshare.control.*} "$app/packaging/"
    cp -R packaging/helpers "$app/packaging/"
    install -m644 LICENSE NOTICE CONTRIBUTORS.md "$doc/"
    find third_party -type f \( -iname '*license*' -o -iname '*notice*' -o -iname '*gpl*' \) -exec cp --parents '{}' "$doc/" \;
    printf '%s-%s-%s\n' "$version" "$variant" "$(git rev-parse HEAD)" > "$app/build-id"
    # Reuse the normal per-user migration, helper installation and backup
    # logic. No toolchain or source tests are required on the user's PC.
    sed -e '/^python3 -B -m unittest /d' -e '/^cargo /d' \
        -e 's|"${CARGO_TARGET_DIR:-target}/release/cpyshare-control"|/usr/bin/cpyshare-control|' \
        -e '/^# A previous optional Audio Share download/,/^fi$/d' \
        packaging/install-user.sh > "$app/packaging/install-user.sh"
    if [[ $variant == full ]]; then
        install -m755 "$audio/as-cmd" "$app/"
        install -m644 "$audio/LICENSE" "$app/audio-share-LICENSE"
        cat >> "$app/packaging/install-user.sh" <<'INSTALL'
dest="$HOME/.local/lib/cpyshare-control/audio-share"
mkdir -p "$dest"
install_atomic 755 as-cmd "$dest/as-cmd" audio-share
install_atomic 644 audio-share-LICENSE "$dest/LICENSE" audio-share
INSTALL
    fi
    bash -n "$app/packaging/install-user.sh"
    grep -q '^install_atomic 755 /usr/bin/cpyshare-control ' "$app/packaging/install-user.sh"
    top="$work/rpm-$variant"
    mkdir -p "$top"/{BUILD,BUILDROOT,RPMS,SOURCES,SPECS,SRPMS}
    cat > "$top/SPECS/package.spec" <<SPEC
Name: $name
Version: $version
Release: 1
Summary: Android mirroring and audio routing ($variant)
License: Apache-2.0 AND BSD-3-Clause AND LGPL-3.0-only
Requires: bash, python3 >= 3.10, systemd, util-linux, desktop-file-utils, android-tools, pulseaudio-utils, openssl, curl, tar, gzip, polkit
Conflicts: $other
%description
cpyshare control Linux desktop and companion tools ($variant).
%install
mkdir -p %{buildroot}
cp -a "$root/usr" %{buildroot}/
%files
/usr/bin/cpyshare-control
/usr/lib/cpyshare-control
/usr/share/applications/local.cpyshare.control.desktop
/usr/share/icons/hicolor/scalable/apps/local.cpyshare.control.svg
/usr/share/doc/$name
SPEC
    rpmbuild --define "_topdir $top" --define "debug_package %{nil}" --define "__os_install_post %{nil}" -bb "$top/SPECS/package.spec"
    cp "$top"/RPMS/x86_64/*.rpm "$out/"
    mkdir "$root/DEBIAN"
    cat > "$root/DEBIAN/control" <<DEB
Package: $name
Version: $version-1
Architecture: amd64
Maintainer: cpyshare control contributors <mrme2tiri-hash@users.noreply.github.com>
Depends: bash, python3 (>= 3.10), systemd, util-linux, desktop-file-utils, adb, libgtk-4-1, libadwaita-1-0, libglib2.0-0t64, libc6 (>= 2.39), pulseaudio-utils, openssl, curl, tar, gzip, pkexec$audio_deps
Conflicts: $other
Description: Android mirroring and audio routing ($variant)
DEB
    dpkg-deb --root-owner-group --build "$root" "$out/"
done
cd "$out"
for file in *.deb; do dpkg-deb --contents "$file"; done
for file in *.rpm; do rpm -qpl "$file"; done
sha256sum *.deb *.rpm > SHA256SUMS
sha256sum --check SHA256SUMS
