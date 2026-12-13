"""Run two real supervisors with stub transports and count their audio/video launches."""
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
        time.sleep(.1)
    raise AssertionError("Timed out waiting for independent playback")


binary = str(Path(sys.argv[1]).resolve())
with tempfile.TemporaryDirectory() as root:
    home = Path(root)
    config = home / ".config/cpyshare-control"
    config.mkdir(parents=True)
    profiles = config / "devices.json"
    profiles.write_text(json.dumps({
        "version": 1, "active_device": "a",
        "devices": [{"id": name, "name": name, "settings": {"USB": "fixture-" + name}}
                    for name in ("a", "b")]}))
    defaults = "ENABLE_AUDIO=1\nENABLE_VIDEO=1\nAUDIO_DUP=1\nAUDIO_BUF=100\n"
    (config / "env").write_text(defaults)
    (home / "adb").write_text("""#!/bin/sh
case "$*" in
    devices*) echo 'List of devices attached'; echo 'fixture-a device'; echo 'fixture-b device';;
    *tcp.port) echo 5555;;
    *get-state) echo device;;
esac
""")
    (home / "systemctl").write_text("""#!/bin/sh
case "$*" in
    *list-units*) echo cpyshare-scrcpy@a.service; echo cpyshare-scrcpy@b.service;;
    *ActiveState,StatusText*) echo ActiveState=active;;
    *ActiveState*) echo active;;
    *restart*|*stop*|*start*) touch "$HOME/unexpected"; exit 1;;
esac
""")
    (home / "scrcpy").write_text("""#!/bin/sh
echo "$$ $*" >> "$HOME/launches"
exec sleep 180
""")
    for tool in ("systemctl", "adb", "scrcpy"):
        (home / tool).chmod(0o700)
    env = dict(os.environ, HOME=root, PATH=root + ":/bin", XDG_RUNTIME_DIR=root, NOTIFY_SOCKET="")

    def streams(name, flag="--no-video"):
        log = home / "launches"
        return [s for s in log.read_text().splitlines()
                if "fixture-" + name + " " in s and flag in s] if log.exists() else []

    def pid(line):
        return int(line.split()[0])

    def command(action):
        result = json.loads(subprocess.check_output(
            [binary, "--companion", "a", "fixture-a", action], env=env, timeout=8))
        assert "error" not in result and "confirm" not in result, result
        return result

    workers = [subprocess.Popen([binary, "--supervise", "--device", name],
                               env=env, start_new_session=True) for name in ("a", "b")]
    try:
        wait_for(lambda: all(streams(n) and streams(n, "--no-audio") for n in "ab"))
        stable = [streams("b")[0]] + [streams(n, "--no-audio")[0] for n in "ab"]
        first = pid(streams("a")[0])
        assert not command("playback.off")["playback"]
        wait_for(lambda: not Path(f"/proc/{first}").exists())
        time.sleep(1)
        assert command("playback.on")["playback"]
        wait_for(lambda: len(streams("a")) == 2)
        assert not command("duplicate.off")["duplicate"]
        wait_for(lambda: "--audio-source=output" in streams("a")[-1])
        command("sound.128K,40")
        wait_for(lambda: "--audio-buffer=40" in streams("a")[-1])
        os.kill(pid(streams("a")[-1]), signal.SIGKILL)
        wait_for(lambda: len(streams("a")) >= 5)
        assert "--audio-bit-rate=128K" in streams("a")[-1]
        assert "--audio-source=output" in streams("a")[-1]
        assert streams("b") + streams("a", "--no-audio") + streams("b", "--no-audio") == stable
        for line in stable:
            os.kill(pid(line), 0)
        assert (config / "env").read_text() == defaults
        assert not (home / "unexpected").exists()
        print("PASS: A stops, starts, reconfigures and recovers while B audio and both videos keep their PIDs")
        playback = streams("a") + streams("b")
        other_video = streams("b", "--no-audio")
        for action, expected in [("preset.quality", "--max-size=1280"),
                                 ("picture.1024,48,6M", "--max-fps=48"),
                                 ("preset.latency", "--max-size=800"),
                                 ("preset.quality", "--video-bit-rate=8M")]:
            command("confirm." + action)
            wait_for(lambda: expected in streams("a", "--no-audio")[-1])
        old = pid(streams("a", "--no-audio")[-1])
        command("confirm.video.off")
        wait_for(lambda: not Path(f"/proc/{old}").exists())
        command("confirm.video.on")
        wait_for(lambda: pid(streams("a", "--no-audio")[-1]) != old)
        assert "--max-size=1280" in streams("a", "--no-audio")[-1]
        assert "--max-size=800" in other_video[0]
        assert streams("b", "--no-audio") == other_video
        assert streams("a") + streams("b") == playback
        for line in [streams("a")[-1], streams("b")[-1], *other_video]:
            os.kill(pid(line), 0)
        assert (config / "env").read_text() == defaults
        assert not (home / "unexpected").exists()
        assert command("status")["preset"] == "quality"
        print("PASS: A changes video presets, custom settings and video state while both audio PIDs and B video stay live")
    finally:
        for worker in workers:
            if worker.poll() is None:
                os.killpg(worker.pid, signal.SIGTERM)
            worker.wait()
