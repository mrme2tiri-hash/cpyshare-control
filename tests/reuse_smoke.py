"""Simulate an external mirror, normal playback and an explicit video replacement."""
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time


def wait_for(predicate):
    for _ in range(100):
        if predicate():
            return
        time.sleep(0.1)
    raise AssertionError("Timed out waiting for the expected stream state")


binary = str(Path(sys.argv[1]).resolve())
with tempfile.TemporaryDirectory() as root:
    home = Path(root)
    config = home / ".config/cpyshare-control"
    config.mkdir(parents=True)
    (config / "devices.json").write_text(json.dumps({
        "version": 1, "active_device": "demo",
        "devices": [{"id": "demo", "name": "Demo", "settings": {"USB": "reuse-fixture"}}]}))
    (config / "env").write_text("ENABLE_AUDIO=0\nENABLE_VIDEO=0\n")
    (home / "systemctl").write_text("""#!/bin/sh
echo "$*" >> "$HOME/services"
case "$*" in
    *ActiveState,StatusText*) test -e "$HOME/running" && echo ActiveState=active || echo ActiveState=inactive;;
    *ActiveState*) test -e "$HOME/running" && echo active || echo inactive;;
    *" start "*) touch "$HOME/running";;
esac
""")
    (home / "adb").write_text("""#!/bin/sh
echo "$*" >> "$HOME/adb-log"
case "$*" in
    devices) printf 'List of devices attached\\nreuse-fixture device\\n';;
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
    (home / "dummy.c").write_text('#include <unistd.h>\nint main(){sleep(90);}')
    subprocess.run(["cc", home / "dummy.c", "-o", fixture], check=True)
    env = dict(os.environ, HOME=root, PATH=root + ":/bin", XDG_RUNTIME_DIR=root, NOTIFY_SOCKET="")

    def command(name):
        result = json.loads(subprocess.check_output(
            [binary, "--companion", "demo", "reuse-fixture", name], env=env, timeout=8))
        assert "error" not in result, result
        return result

    def launches():
        path = home / "launches"
        return path.read_text().splitlines() if path.exists() else []

    children = []

    def external(*args):
        process = subprocess.Popen([fixture, "-s", "reuse-fixture", *args], env=env)
        children.append(process)
        return process

    supervisor = None
    try:
        mirror = external("--no-audio", "--fullscreen")
        other = external("--video-source=camera")
        assert command("status")["fullscreen"]
        assert not command("fullscreen.off")["fullscreen"]
        assert not command("status")["fullscreen"]
        assert command("cursor.on")["cursor"]
        assert command("picture.1024,48,6M")["video"]
        assert mirror.poll() is None and not launches()
        assert command("playback.on")["playback"]
        assert (home / "running").exists()
        supervisor = subprocess.Popen([binary, "--supervise", "--device", "demo"],
                                      env=env, start_new_session=True)
        wait_for(lambda: len(launches()) == 1)
        audio, = launches()
        assert "--no-video" in audio and "--no-window" in audio
        assert command("picture.1280,60,8M")["video"]
        assert command("screen.on")["screen"]
        assert "confirm" in command("recover")
        time.sleep(1.3)
        assert mirror.poll() is None and launches() == [audio]
        assert "tcpip" not in (home / "adb-log").read_text()
        command("confirm.recover")
        mirror.wait(timeout=4)
        wait_for(lambda: len(launches()) == 2)
        time.sleep(1.3)
        first, video = launches()
        assert first == audio
        os.kill(int(first.split()[0]), 0)
        assert all(arg in video for arg in ("--no-audio", "--max-size=1280", "--max-fps=60",
                                             "--video-bit-rate=8M", "-M")), video
        assert "--fullscreen" not in video and "--turn-screen-off" not in video
        assert other.poll() is None
        services = (home / "services").read_text()
        assert " restart " not in services and " stop " not in services
        assert not (home / "cpyshare-control/video-demo.handoff").exists()
        print("PASS: live external video, independent playback, editable preferences, video-only restart")

        # A manual close must not be interpreted as another restart request,
        # even though ENABLE_VIDEO is now 1.
        os.killpg(supervisor.pid, signal.SIGTERM)
        supervisor.wait(timeout=4)
        second = external("--no-audio")
        supervisor = subprocess.Popen([binary, "--supervise", "--device", "demo"],
                                      env=env, start_new_session=True)
        wait_for(lambda: len(launches()) == 3)
        assert "--no-video" in launches()[-1]
        second.terminate()
        second.wait(timeout=4)
        assert supervisor.wait(timeout=5) == 0
        assert len(launches()) == 3 and other.poll() is None
        print("PASS: closing an external window manually does not launch a replacement")
    finally:
        if supervisor and supervisor.poll() is None:
            os.killpg(supervisor.pid, signal.SIGTERM)
            supervisor.wait()
        for child in children:
            child.terminate()
            child.wait()
