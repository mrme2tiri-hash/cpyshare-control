"""Run with the release binary. All clients and systemd services are fixtures."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time


binary = str(Path(sys.argv[1]).resolve())
with tempfile.TemporaryDirectory() as root:
    home = Path(root)
    config = home / ".config/cpyshare-control"
    config.mkdir(parents=True)
    (config / "devices.json").write_text(json.dumps({
        "version": 1, "active_device": "demo",
        "devices": [{"id": "demo", "name": "Demo", "settings": {"USB": "demo-fixture"}}]}))
    (config / "env").write_text("ENABLE_VIDEO=0\nENABLE_AUDIO=1\n")
    link = home / "cpyshare-control-companion/link.json"
    link.parent.mkdir()
    (home / "systemctl").write_text("""#!/bin/sh
echo "$*" >> "$HOME/services"
echo ActiveState=inactive
""")
    (home / "systemctl").chmod(0o700)
    # The ADB listing must return promptly. Simulated streaming clients live
    # until the app requests Stop.
    (home / "dummy.c").write_text("""
#include <unistd.h>
#include <string.h>
int main(int argc, char **argv) {
    if (argc > 1 && strcmp(argv[1], "devices") == 0) return 0;
    sleep(30);
}
""")
    subprocess.run(["cc", home / "dummy.c", "-o", home / "scrcpy"], check=True)
    os.link(home / "scrcpy", home / "adb")
    env = dict(os.environ, HOME=root, XDG_RUNTIME_DIR=root, PATH=root + ":/bin")

    def command(name):
        return json.loads(subprocess.check_output(
            [binary, "--companion", "demo", "demo-fixture", name], env=env, timeout=5))

    children = []
    try:
        for args in ["scrcpy -s demo-fixture --fullscreen --no-audio -M", "scrcpy -s other",
                     "adb -s demo-fixture exec-out screenrecord -", "adb -s demo-fixture shell",
                     "scrcpy -s demo-fixture --video-source=camera --no-audio"]:
            children.append(subprocess.Popen(args.split(), env=env))
        time.sleep(.15)
        result = command("status")
        assert result["mirror"] and result["video"] and result["fullscreen"] and result["cursor"]
        assert not result["playback"]
        assert command("mirror.on")["mirror"]
        assert " start " not in (home / "services").read_text()
        link.write_text(json.dumps({"device": "other", "pin": ""}))
        command("mirror.off")
        for i in [0, 2, 4]:
            assert children[i].wait(timeout=2) == -15
        assert children[1].poll() is None and children[3].poll() is None
        services = (home / "services").read_text()
        assert "cpyshare-audio-share.service" not in services
        assert "cpyshare-mic@demo.service" in services and "cpyshare-webcam@demo.service" in services
        result = command("status")
        assert not result["mirror"] and not result["video"] and result["playback"]
        link.write_text(json.dumps({"device": "demo", "pin": ""}))
        command("mirror.off")
        assert "cpyshare-audio-share.service" in (home / "services").read_text()
        print("PASS: external options, duplicate prevention, targeted Stop and restored defaults")
    finally:
        for child in children:
            child.terminate()
            child.wait()
