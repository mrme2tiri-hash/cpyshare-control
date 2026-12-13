"""Simulate login/plug-in mirrors with USB, legacy, offline and mDNS ADB rows."""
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
    raise AssertionError("Timed out waiting for the expected stream state")


binary = str(Path(sys.argv[1]).resolve())
pin = hashlib.sha256(json.dumps(["demo", ["settings", "1234567890abcdef"]]).encode()).hexdigest()
with tempfile.TemporaryDirectory() as root:
    home = Path(root)
    config = home / ".config/cpyshare-control"
    config.mkdir(parents=True)
    (config / "devices.json").write_text(json.dumps({
        "version": 1, "active_device": "demo",
        "devices": [{"id": "demo", "name": "Demo", "settings": {
            "WIFI": "192.0.2.3:5555", "COMPANION_ID": pin}}]}))
    (config / "env").write_text("ENABLE_AUDIO=1\nENABLE_VIDEO=1\n")
    (home / "systemctl").write_text("""#!/bin/sh
echo "$*" >> "$HOME/services"
echo ActiveState=inactive
""")
    (home / "adb").write_text("""#!/bin/sh
echo "$*" >> "$HOME/adb-log"
case "$*" in
    devices*)
        echo 'List of devices attached'
        if test -f "$HOME/cable"; then echo 'usb-fixture device usb:1-1 transport_id:5'; fi
        echo '192.0.2.3:5555 device transport_id:6'
        echo '192.0.2.3:37999 offline transport_id:7'
        echo 'adb-usb-fixture-X._adb-tls-connect._tcp device transport_id:8'
        echo 'other-fixture device usb:1-2 transport_id:9';;
    *other-fixture*) echo 1111111111111111;;
    *android_id) echo 1234567890abcdef;;
    *tcp.port) echo 5555;;
    *get-state) echo device;;
esac
""")
    (home / "scrcpy").write_text("""#!/bin/sh
echo "$$ $*" >> "$HOME/launches"
exec sleep 180
""")
    for tool in ("systemctl", "adb", "scrcpy"):
        (home / tool).chmod(0o700)
    (home / "outside").mkdir()
    fixture = home / "outside/scrcpy"
    (home / "dummy.c").write_text('#include <sys/prctl.h>\n#include <unistd.h>\n'
                                  'int main(){prctl(PR_SET_NAME, "SDL_main");sleep(90);}')
    subprocess.run(["cc", home / "dummy.c", "-o", fixture], check=True)
    env = dict(os.environ, HOME=root, PATH=root + ":/bin", XDG_RUNTIME_DIR=root, NOTIFY_SOCKET="")

    def command(name):
        result = json.loads(subprocess.check_output(
            [binary, "--companion", "demo", pin, name], env=env, timeout=10))
        assert "error" not in result, result
        return result

    def launches():
        path = home / "launches"
        return path.read_text().splitlines() if path.exists() else []

    children = []

    def external(serial, flag):
        process = subprocess.Popen([fixture, "-s", serial, flag], env=env)
        children.append(process)
        return process

    def start():
        return subprocess.Popen([binary, "--supervise", "--device", "demo"],
                                env=env, start_new_session=True)

    def end():
        if supervisor.poll() is None:
            os.killpg(supervisor.pid, signal.SIGTERM)
            supervisor.wait(timeout=4)

    supervisor = start()
    try:
        wait_for(lambda: len(launches()) == 2)
        assert all("-s 192.0.2.3:5555 " in line for line in launches())
        (home / "cable").touch()
        wait_for(lambda: len(launches()) >= 4)
        assert all("-s usb-fixture " in line for line in launches()[2:])
        print("PASS: verified USB preempts Wi-Fi on a paired wireless-only profile")

        video = external("usb-fixture", "--no-audio")
        audio = external("usb-fixture", "--no-video")
        other = external("other-fixture", "--no-audio")
        wait_for(lambda: all(not Path("/proc", line.split()[0]).exists() for line in launches()))
        state = command("status")
        assert "External video via USB" in state["status"] and state["playback"], state
        assert len(launches()) == 4
        end()
        supervisor = start()
        time.sleep(2)
        assert len(launches()) == 4 and video.poll() is None and audio.poll() is None
        print("PASS: a late launcher takes over and a pre-existing launcher prevents duplicates")
        end()
        mdns = external("adb-usb-fixture-X._adb-tls-connect._tcp", "--no-audio")
        time.sleep(.15)
        command("mirror.off")
        for proc in (video, audio, mdns):
            assert proc.wait(timeout=2) == -signal.SIGTERM
        assert other.poll() is None
        assert "kill-server" not in (home / "adb-log").read_text()
        assert "USB" not in json.loads((config / "devices.json").read_text())["devices"][0]["settings"]
        print("PASS: Stop closes same-device USB and mDNS clients only, preserving pairing")
    finally:
        end()
        for child in children:
            child.terminate()
            child.wait()
