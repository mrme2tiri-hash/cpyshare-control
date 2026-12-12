#!/usr/bin/env bash
# Run as the desktop user. Only system package transactions and the optional
# first-time webcam allocator installation request administrator privileges.
set -euo pipefail
cd -- "$(dirname -- "$(readlink -f -- "$0")")"
source packaging/dependencies.sh
check=0
assume_yes=0
audio=0
webcam=0
for arg in "$@"; do
    case "$arg" in
        --check) check=1 ;;
        --yes|-y) assume_yes=1 ;;
        --with-audio-share) audio=1 ;;
        --with-webcam) webcam=1 ;;
        --help|-h)
            echo "Usage: ./install.sh [--check] [--yes] [--with-audio-share] [--with-webcam]"
            echo "Check only reports missing dependencies. The optional webcam helper requires administrator authorization."
            exit 0 ;;
        *) echo "Unknown option $arg. Use --help." >&2; exit 2 ;;
    esac
done
if [[ -f /.flatpak-info ]]; then
    echo "Use a Linux host terminal in this project folder. This terminal is inside Flatpak." >&2
    exit 1
fi
if ((EUID == 0 && !check)); then echo "Run ./install.sh as your normal desktop user." >&2; exit 1; fi
if [[ $(uname -s) != Linux ]]; then echo "This installer requires Linux." >&2; exit 1; fi
if ((audio)) && [[ $(uname -m) != x86_64 ]]; then
    echo "The optional Audio Share server currently requires x86_64." >&2; exit 1
fi
lib="$HOME/.local/lib/cpyshare-control"
export PATH="$lib/bin:${CARGO_HOME:-$HOME/.cargo}/bin:$HOME/.local/bin:$PATH"
manager=$(detect_manager)
echo "cpyshare control · $(uname -m) · $manager"
probe_dependencies
if ((${#packages[@]})); then echo "Missing system packages: ${packages[*]}"; fi
if ((need_python)); then echo "Python 3.10+ and SSL support are required."; fi
if ((need_rust)); then echo "Missing Rust or Cargo 1.92+. Will install stable Rust locally."; fi
if ((need_scrcpy)); then echo "Missing compatible scrcpy. Will install verified scrcpy 5.0.1 privately for this app."; fi
if ((need_adb)); then
    echo "ADB is missing or lacks the pair command for Wireless debugging."
    if [[ $(uname -m) == x86_64 ]]; then
        echo "Will use a verified app-local ADB if needed."
    else
        echo "Install Android Platform Tools with adb pair support for wireless setup."
    fi
fi
session=0
if systemctl --user show-environment >/dev/null 2>&1; then session=1; fi
if ((!session)); then echo "A systemd user session is required. Run from a logged-in Linux desktop."; fi
extras=0
if ((audio)) && [[ ! -x "$lib/audio-share/as-cmd" && ! -x "$HOME/.local/lib/tablet-gui/audio-share/as-cmd" ]]; then
    echo "The optional Audio Share server needs installation."
    extras=1
fi
if ((webcam)) && [[ ! -x /usr/local/libexec/cpyshare-control-v4l2 && ! -x /usr/local/libexec/tablet-gui-v4l2 ]]; then
    echo "The optional webcam allocator needs first-time authorization."
    extras=1
fi
if ((webcam)) && [[ ! -e /dev/v4l2loopback ]]; then
    extras=1
    echo "Webcam capture also needs the distribution's v4l2loopback kernel module loaded."
fi
if ((check)); then
    if ((${#packages[@]} + need_rust + need_scrcpy + need_python + need_adb + extras || !session)); then exit 1; fi
    echo "Build and desktop prerequisites are available."
    exit 0
fi
if ((!session)) && has_command systemctl; then exit 1; fi
if ((${#packages[@]})); then
    if ! has_command "$manager"; then
        echo "Package manager unavailable. Install the packages on the host and retry." >&2; exit 1
    fi
    install_and_record_packages
    hash -r
fi
if ! systemctl --user show-environment >/dev/null 2>&1; then
    echo "Cannot access systemd user services in this session." >&2; exit 1
fi
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
if ((need_rust)); then install_rust; fi
# The distro transaction may already have supplied a capable ADB.
if [[ $(uname -m) == x86_64 ]]; then
    need_adb=0
    adb_pair_ready || need_adb=1
    if ((need_scrcpy || need_adb)); then install_android_tools; fi
fi
probe_dependencies
if ((need_adb)) && [[ $(uname -m) == x86_64 ]]; then
    echo "ADB still lacks wireless pairing support. Check adb help." >&2
    exit 1
fi
if ((${#packages[@]} || need_rust || need_scrcpy)); then
    echo "Dependency verification failed. Still missing: ${packages[*]}" >&2
    if ((need_python)); then echo "Python 3.10+ and SSL support are required."; fi
if ((need_rust)); then echo "Rust and Cargo must both support 1.92 or newer." >&2; fi
    if ! scrcpy_ready; then echo "Install a current scrcpy with UHID, audio duplication and camera support." >&2; fi
    exit 1
fi
if ((need_python)); then
    echo "Use Python 3.10 or newer with SSL support." >&2; exit 1
fi
bash packaging/install-user.sh
if ((audio)) && [[ ! -x "$lib/audio-share/as-cmd" ]]; then ./install-audio-share.sh; fi
if ((webcam)) && [[ ! -x /usr/local/libexec/cpyshare-control-v4l2 && ! -x /usr/local/libexec/tablet-gui-v4l2 ]]; then
    as_admin /usr/bin/python3 -I packaging/install-v4l2-helper.py
fi
if ((webcam)) && [[ ! -e /dev/v4l2loopback ]]; then
    echo "Webcam driver unavailable. Run sudo modprobe v4l2loopback before turning Webcam on."
    if [[ $manager == apt-get ]]; then
        echo 'If the module is missing, install matching headers and the driver with sudo apt install "linux-headers-$(uname -r)" v4l2loopback-dkms and retry modprobe.'
    fi
fi
echo "Launch cpyshare control from the app menu or run $HOME/.local/bin/cpyshare-control"
