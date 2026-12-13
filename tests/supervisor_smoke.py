"""Run with the release binary as argument. No device or real ADB calls."""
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


with tempfile.TemporaryDirectory() as root:
    home = Path(root)
    config = home / ".config/cpyshare-control"
    config.mkdir(parents=True)
    (config / "devices.json").write_text(json.dumps({
        "version": 1, "active_device": "demo",
        "devices": [{"id": "demo", "name": "Demo", "settings": {"USB": "fixture"}}]}))
    (home / "adb").write_text("""#!/bin/sh
case "$*" in
    devices) printf 'List of devices attached\\nfixture device\\n';;
    *tcp.port) echo 5555;;
    *version.sdk) echo 34;;
    *get-state) echo device;;
    *'volume --stream 3 --get') echo "[v] volume is $(cat "$HOME/volume") in range [0..15]";;
    *volume*) touch "$HOME/unexpected-volume-write";;
esac
""")
    (home / "scrcpy").write_text("""#!/bin/sh
echo "$$ $*" >> "$HOME/launches"
exec sleep 180
""")
    for tool in ("adb", "scrcpy"):
        (home / tool).chmod(0o700)
    volume = home / "volume"
    volume.write_text("6")
    settings = config / "env"
    settings.write_text("ENABLE_AUDIO=1\nAUDIO_DUP=0\nENABLE_VIDEO=1\n")

    def streams(flag):
        path = home / "launches"
        return [s for s in path.read_text().splitlines() if flag in s] if path.exists() else []

    process = subprocess.Popen([str(Path(sys.argv[1]).resolve()), "--supervise", "--device", "demo"],
                               env=dict(os.environ, HOME=root, PATH=root + ":/bin", NOTIFY_SOCKET=""),
                               start_new_session=True)
    try:
        wait_for(lambda: streams("--no-audio") and streams("--audio-source=output"))
        video = streams("--no-audio")
        for duplicate in (0, 1):
            settings.write_text(f"ENABLE_AUDIO=1\nAUDIO_DUP={duplicate}\nAUDIO_MUTE_FALLBACK=1\n")
            normal = "--audio-dup" if duplicate else "--audio-source=output"
            wait_for(lambda: normal in streams("--no-video")[-1])
            original = streams("--no-video")
            assert "--no-window" not in original[-1] and "--no-control" not in original[-1]
            assert "--window-title=Demo Audio" in original[-1]
            assert ("--audio-dup" in original[-1]) == bool(duplicate)
            volume.write_text("0")
            time.sleep(3)
            assert streams("--no-video") == original
            os.kill(int(original[-1].split()[0]), 0)
            volume.write_text("5")
            wait_for(lambda: normal in streams("--no-video")[-1])
        audio = streams("--no-video")
        os.kill(int(audio[-1].split()[0]), signal.SIGKILL)
        wait_for(lambda: len(streams("--no-video")) > len(audio))
        audio = streams("--no-video")
        settings.write_text("ENABLE_AUDIO=0\n")
        wait_for(lambda: not Path("/proc", audio[-1].split()[0]).exists())
        settings.write_text("ENABLE_AUDIO=1\nAUDIO_BUF=72\n")
        wait_for(lambda: "--audio-buffer=72" in streams("--no-video")[-1])
        assert streams("--no-audio") == video and len(video) == 1
        os.kill(int(video[0].split()[0]), 0)
        assert not (home / "unexpected-volume-write").exists()
        print("PASS: same live video PID across mute, duplicate, retry and playback changes")
    finally:
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGTERM)
        process.wait()
