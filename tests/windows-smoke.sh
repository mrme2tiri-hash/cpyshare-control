#!/bin/sh
# Run from the repo root, with cargo, Xvfb and GTK4 available.
set -eu
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cat > "$work/adb" <<'ADB'
#!/bin/sh
case "$*" in
  devices) printf 'List of devices attached\nmock device\n' ;;
  '-s mock shell pm path dev.idroid.panel') echo package:/mock/base.apk ;;
  '-s mock shell echo cpyshare') echo cpyshare ;;
  '-s mock shell cmd wifi status') echo 'WifiInfo: SSID: private, RSSI: -50, Frequency: 5300MHz, Link speed: 432Mbps, MAC: hidden' ;;
  *) exit 1 ;;
esac
ADB
cat > "$work/scrcpy" <<'CLIENT'
#!/bin/sh
case "$*" in
  --help) echo '--new-display --start-app --flex-display --no-vd-system-decorations --shortcut-mod' ;;
  '-s mock --list-apps') echo ' * Settings                       com.android.settings' ;;
  '-s mock '*) echo "$*" >> "$HOME/launches"; exec sleep 10 ;;
  *) exit 1 ;;
esac
CLIENT
chmod +x "$work/adb" "$work/scrcpy"
test_bin=$(cargo test --offline --no-run --message-format=json | python3 -c '
import json,sys
print(next(obj["executable"] for obj in map(json.loads, sys.stdin)
           if obj.get("executable") and obj.get("profile",{}).get("test")))')
HOME="$work" PATH="$work:$PATH" CPY_TEST_WINDOWS=mock GTK_A11Y=none GSK_RENDERER=cairo \
    xvfb-run -a "$test_bin" --exact windows::tests::gtk_windows --ignored
grep -q -- '--start-app=dev.idroid.panel' "$work/launches"
grep -q -- '--start-app=com.android.settings' "$work/launches"
