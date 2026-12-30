#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$(readlink -f -- "$0")")/.."

if [[ ${EUID:-$(id -u)} -eq 0 ]]; then
    echo "Run install.sh as your normal user. Privileged webcam setup is separate." >&2
    exit 1
fi

# User settings and any backups should be private.
umask 077

helpers=(cpyshare-mic-sidecar cpyshare-mic-instance cpyshare-webcam-sidecar
         cpyshare-webcam-instance cpyshare-webcam-settings cpyshare-webcam-output
         cpyshare-control-doctor cpyshare-audio-share)
units=(cpyshare-bridge.service cpyshare-companion.service cpyshare-audio-share.service cpyshare-scrcpy.service cpyshare-scrcpy@.service cpyshare-usb@.service cpyshare-mic@.service cpyshare-webcam@.service)
for helper in "${helpers[@]}"; do
    [[ -f "packaging/helpers/$helper" ]] || { echo "Missing packaged helper: $helper" >&2; exit 1; }
    if head -n 1 "packaging/helpers/$helper" | grep -q python; then
        python3 -c 'import ast,sys; ast.parse(open(sys.argv[1]).read())' "packaging/helpers/$helper"
    else
        bash -n "packaging/helpers/$helper"
    fi
done
for unit in "${units[@]}"; do
    [[ -f "packaging/$unit" ]] || { echo "Missing packaged unit: $unit" >&2; exit 1; }
done

python3 -c 'import ast,sys; [ast.parse(open(p).read()) for p in sys.argv[1:]]' companion/connect.py uninstall.py
[[ -s companion/cpyshare-companion.apk ]] || { echo "Missing companion APK" >&2; exit 1; }
python3 -B -m unittest discover -s tests -p 'test_*.py' -v
cargo test --locked
cargo build --release --locked

mkdir -p "$HOME/.local/bin" "$HOME/.local/share/applications"
mkdir -p "$HOME/.config/cpyshare-control" "$HOME/.config/systemd/user"
backup="$HOME/.local/state/cpyshare-control/install-backups/$(date +%Y%m%d-%H%M%S)-$$"

install_atomic() {
    local mode="$1" source="$2" target="$3" category="$4"
    if [[ -f "$target" ]] && cmp -s "$source" "$target"; then
        return
    fi
    if [[ -e "$target" || -L "$target" ]]; then
        mkdir -p "$backup/$category"
        cp -a -- "$target" "$backup/$category/$(basename -- "$target")"
    fi
    install -m "$mode" "$source" "$target.new-$$"
    mv -f -- "$target.new-$$" "$target"
}

mkdir -p "$HOME/.local/share/cpyshare-control"
install_atomic 644 companion/live.jar "$HOME/.local/share/cpyshare-control/live.jar" companion
install_atomic 644 companion/cpyshare-companion.apk "$HOME/.local/share/cpyshare-control/cpyshare-companion.apk" companion
install_atomic 755 companion/connect.py "$HOME/.local/bin/cpyshare-companion" bin
install_atomic 755 tools/adb_audio_relay.py "$HOME/.local/bin/cpyshare-bridge" bin
install_atomic 755 uninstall.py "$HOME/.local/bin/cpyshare-uninstall" bin
install_atomic 755 "${CARGO_TARGET_DIR:-target}/release/cpyshare-control" "$HOME/.local/bin/cpyshare-control" bin
for helper in "${helpers[@]}"; do
    install_atomic 755 "packaging/helpers/$helper" "$HOME/.local/bin/$helper" bin
done
for unit in "${units[@]}"; do
    install_atomic 644 "packaging/$unit" "$HOME/.config/systemd/user/$unit" units
done

config="$HOME/.config/cpyshare-control"
legacy="$HOME/.config/tablet-gui"
for item in env devices.json webcams.json; do
    if [[ -f "$legacy/$item" && ! -e "$config/$item" && ! -L "$config/$item" ]]; then
        install -m 600 "$legacy/$item" "$config/$item"
    fi
done
if [[ ! -e "$config/env" ]]; then install -m 600 packaging/env.example "$config/env"; fi
# A previous optional Audio Share download can be reused without network access.
old_audio="$HOME/.local/lib/tablet-gui/audio-share"
audio_dir="$HOME/.local/lib/cpyshare-control/audio-share"
if [[ -x "$old_audio/as-cmd" && ! -e "$audio_dir/as-cmd" ]]; then
    mkdir -p "$audio_dir"
    install -m 755 "$old_audio/as-cmd" "$audio_dir/as-cmd"
    if [[ -f "$old_audio/LICENSE" ]]; then install -m 644 "$old_audio/LICENSE" "$audio_dir/LICENSE"; fi
fi
icons="$HOME/.local/share/icons/hicolor/scalable/apps"
mkdir -p "$icons"
install_atomic 644 packaging/local.cpyshare.control.svg "$icons/local.cpyshare.control.svg" icons
touch "$HOME/.local/share/icons/hicolor"
apps="$HOME/.local/share/applications"
python3 - "$apps" <<'PY'
from pathlib import Path
import sys
exe = str(Path.home() / ".local/bin/cpyshare-control")
# Let the session bus open the local review dialog if the desktop window is closed.
import shlex
services = Path.home() / ".local/share/dbus-1/services"
services.mkdir(parents=True, exist_ok=True)
if any(c in exe for c in ("\n", "\r")):
    raise SystemExit("Unsupported launcher path")
service = "[D-BUS Service]\nName=local.cpyshare.control\nExec=" + shlex.quote(exe) + " --gapplication-service\n"
(services / "local.cpyshare.control.service").write_text(service)
# Escape the Desktop Entry Exec field, including field codes.
exe = exe.replace('%', '%%')
for char in ('\\', '"', '$', chr(96)):
    exe = exe.replace(char, '\\' + char)
exe = exe.replace('\\', '\\\\')
desktop = Path('packaging/local.cpyshare.control.desktop')
data = desktop.read_text().replace('Exec=cpyshare-control', f'Exec="{exe}"')
(Path(sys.argv[1]) / desktop.name).write_text(data)
PY
if [[ -f "$apps/local.tablet.gui.desktop" ]] && grep -Fq '/.local/bin/tablet-gui' "$apps/local.tablet.gui.desktop"; then
    mkdir -p "$backup/launcher"
    mv "$apps/local.tablet.gui.desktop" "$backup/launcher/"
fi
update-desktop-database "$apps"
systemctl --user daemon-reload

# Preserve only previously enabled per-user login choices. No start, stop,
# restart or new capture authorizations. Leave the old files for rollback.
if [[ -d "$legacy" ]]; then
    while read -r old state _; do
        [[ "$state" == enabled && "$old" =~ ^tablet-scrcpy(@[A-Za-z0-9_-]+)?\.service$ ]] || continue
        # A custom scrcpy launcher may use the same name as a legacy unit.
        # Only migrate services installed by the old GUI.
        systemctl --user show -p ExecStart --value "$old" | grep -Eq '/[.]local/bin/tablet-gui --supervise([ ;]|$)' || continue
        new="cpyshare-${old#tablet-}"
        systemctl --user enable "$new"
        systemctl --user disable "$old"
    done < <(systemctl --user list-unit-files --no-legend --no-pager 'tablet-scrcpy*.service')
fi
echo "Installed cpyshare control, the companion APK and per-user services."
[[ ! -d "$backup" ]] || echo "Previous files backed up in $backup"
echo "Use ~/.local/bin/cpyshare-control-doctor to check capture support."
echo "Preview removal with ~/.local/bin/cpyshare-uninstall --dry-run"
