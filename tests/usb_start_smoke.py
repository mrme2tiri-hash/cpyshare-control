"""Run the actual watcher and supervisor with a temporary home and simulated hardware."""
import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time


def wait_for(predicate):
    for _ in range(120):
        if predicate():
            return
        time.sleep(0.1)
    raise AssertionError("USB startup timed out")


binary = str(Path(sys.argv[1]).resolve())
pin = hashlib.sha256(json.dumps(["demo", ["settings", "1234567890abcdef"]]).encode()).hexdigest()
with tempfile.TemporaryDirectory() as root:
    home = Path(root)
    config = home / ".config/cpyshare-control"
    config.mkdir(parents=True)
    (config / "devices.json").write_text(json.dumps({
        "version": 1, "active_device": "demo",
        "devices": [{"id": "demo", "name": "Demo", "settings": {
            "COMPANION_ID": pin, "WINDOW_FULLSCREEN": "1", "WINDOW_BORDERLESS": "1"}}]}))
    (config / "env").write_text("ENABLE_AUDIO=1\nENABLE_VIDEO=1\n")
    (home / "systemctl").write_text("""#!/bin/sh
case "$*" in
    *ActiveState*) test -e "$HOME/active" && echo active || echo inactive;;
    "--user start cpyshare-scrcpy@demo.service")
        touch "$HOME/active"
        echo start >> "$HOME/starts"
        "$BINARY" --supervise --device demo </dev/null >>"$HOME/supervisor" 2>&1 &
        echo "$!" > "$HOME/pid";;
    *) exit 1;;
esac
""")
    (home / "adb").write_text("""#!/bin/sh
echo "$*" >> "$HOME/adb-log"
case "$*" in
    devices*)
        echo 'List of devices attached'
        echo '192.0.2.3:5555 device transport_id:10'
        echo 'other-fixture device usb:1-2 transport_id:9'
        if test -f "$HOME/cable"; then
            echo "usb-fixture $(cat "$HOME/cable") usb:1-1 transport_id:5"
        fi;;
    *other-fixture*) echo 1111111111111111;;
    *android_id) echo 1234567890abcdef;;
    *tcp.port) echo 5555;;
    *get-state) echo device;;
esac
""")
    (home / "scrcpy").write_text("""#!/bin/sh
if test "$1" = --help; then echo '--no-window-aspect-ratio-lock'; exit 0; fi
echo "$SDL_APP_NAME|$SDL_AUDIO_DEVICE_STREAM_NAME" >> "$HOME/labels"
echo "$$ $*" >> "$HOME/launches"
exec sleep 180
""")
    for tool in ("systemctl", "adb", "scrcpy"):
        (home / tool).chmod(0o700)
    env = dict(os.environ, HOME=root, BINARY=binary, PATH=root + ":/bin",
               XDG_RUNTIME_DIR=root, NOTIFY_SOCKET="")
    cable = home / "cable"

    def log(filename):
        path = home / filename
        return path.read_text().splitlines() if path.exists() else []

    def start():
        return subprocess.Popen([binary, "--watch-usb", "demo"], env=env, start_new_session=True)

    def end():
        os.killpg(watcher.pid, signal.SIGTERM)
        watcher.wait(timeout=5)

    def stop():
        # Simulate systemctl stopping the mirror group, leaving the watcher up.
        os.kill(int((home / "pid").read_text()), signal.SIGTERM)
        for line in log("launches")[-2:]:
            os.kill(int(line.split()[0]), signal.SIGTERM)
        (home / "active").unlink()

    watcher = start()
    try:
        cable.write_text("unauthorized")
        time.sleep(2.4)
        assert not log("starts")
        cable.write_text("device")
        wait_for(lambda: len(log("launches")) == 2)
        video, = [line for line in log("launches") if "--no-audio" in line]
        assert "scrcpy · Demo|Playback" in log("labels")
        assert "--fullscreen" in video and "--window-borderless" not in video
        assert all("-s usb-fixture " in line for line in log("launches"))
        assert "kill-server" not in (home / "adb-log").read_text()
        print("PASS: verified USB starts one managed session with fullscreen taking priority")
        stop()
        time.sleep(2.5)
        assert len(log("starts")) == 1
        cable.unlink()
        time.sleep(3)
        cable.write_text("device")
        wait_for(lambda: len(log("launches")) == 4)
        assert len(log("starts")) == 2
        print("PASS: manual Stop stays stopped until a fresh plug-in")
        end()
        (home / "active").unlink()
        watcher = start()
        wait_for(lambda: len(log("launches")) == 6)
        assert len(log("starts")) == 3
        print("PASS: cable already attached at login")
    finally:
        if watcher.poll() is None:
            end()
