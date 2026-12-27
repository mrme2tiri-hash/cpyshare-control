#!/usr/bin/env bash
# Package-manager installation is system-wide. Provision only the launching
# user's helpers, private configuration, and systemd user services.
set -euo pipefail
umask 077
if (( EUID == 0 )); then echo 'Launch as your desktop user.' >&2; exit 1; fi
base=/usr/lib/cpyshare-control
lib="$HOME/.local/lib/cpyshare-control"
state="$HOME/.local/state/cpyshare-control"
mkdir -p "$state"
if [[ ${1:-} == --setup-android ]]; then
    source "$base/packaging/dependencies.sh"
    work=$(mktemp -d)
    trap 'rm -rf -- "$work"' EXIT
    need_scrcpy=1
    need_adb=1
    install_android_tools
    exit 0
fi
if ! cmp -s "$base/build-id" "$state/package-id" || [[ ! -x "$HOME/.local/bin/cpyshare-companion" ]]; then
    (
        flock 9
        bash "$base/packaging/install-user.sh"
        install -m 600 "$base/build-id" "$state/package-id"
    ) 9>"$state/provision.lock"
fi
exec "$base/cpyshare-control" "$@"
