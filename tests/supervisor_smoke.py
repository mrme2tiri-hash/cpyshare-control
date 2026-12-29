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

    def profile(active="other", **options):
        temp = config / "new.json"
        temp.write_text(json.dumps({
            "version": 1, "active_device": active,
            "devices": [
                {"id": "demo", "name": "Demo", "settings": {"USB": "fixture", **options}},
                {"id": "other", "name": "Other", "settings": {"USB": "second", "AUDIO_FLOOR": "1"}},
            ]}))
        temp.replace(config / "devices.json")

    profile()
    (home / "adb").write_text("""#!/bin/sh
case "$*" in
    devices) printf 'List of devices attached\\nfixture device\\n';;
    *tcp.port) echo 5555;;
    *version.sdk) echo 34;;
    *get-state) echo device;;
    *dumpsys*media_session*) echo 'package=music
active=true
state=PlaybackState {state=PLAYING(3)}
metadata: description=Test song, Test artist, Test album';;
    *'input keyevent 87') echo "$*" >> "$HOME/media-keys";;
    '-s fixture shell cmd media_session volume --stream 3 --get')
        v=$(cat "$HOME/volume")
        echo "$v" >> "$HOME/queries"
        if test -f "$HOME/slow"; then sleep 1.6; fi
        echo "[V] volume is $v in range [0..160]";;
    '-s fixture shell input keyevent KEYCODE_VOLUME_UP') echo up >> "$HOME/keys";;
    *volume*|*KEYCODE_VOLUME*) touch "$HOME/unexpected-volume-write";;
esac
""")
    (home / "scrcpy").write_text("""#!/bin/sh
echo "$$ $*" >> "$HOME/launches"
exec sleep 180
""")
    (home / "systemctl").write_text("""#!/bin/sh
case "$*" in
    *ActiveState,StatusText*) echo 'ActiveState=active';;
    *ActiveState*) echo active;;
    *restart*|*stop*|*start*) touch "$HOME/unexpected-service-action";;
esac
""")
    for tool in ("adb", "scrcpy", "systemctl"):
        (home / tool).chmod(0o700)
    volume = home / "volume"
    volume.write_text("6")
    settings = config / "env"
    settings.write_text("ENABLE_AUDIO=1\nAUDIO_DUP=0\nENABLE_VIDEO=1\n")

    def streams(flag):
        path = home / "launches"
        return [s for s in path.read_text().splitlines() if flag in s] if path.exists() else []

    def log(name):
        path = home / name
        return path.read_text().splitlines() if path.exists() else []

    binary = str(Path(sys.argv[1]).resolve())
    env = dict(os.environ, HOME=root, PATH=root + ":/bin", NOTIFY_SOCKET="")

    def companion(command, binding="fixture"):
        return json.loads(subprocess.check_output(
            [binary, "--companion", "demo", binding, command], env=env, timeout=5))

    process = subprocess.Popen([binary, "--supervise", "--device", "demo"],
                               env=env, start_new_session=True)
    try:
        wait_for(lambda: streams("--no-audio") and streams("--audio-source=output"))
        video = streams("--no-audio")
        if os.environ.get("CPYSHARE_TEST_MPRIS"):
            # Run inside an isolated dbus-run-session.
            import re
            def dbus(dest, path, method, *args):
                return subprocess.check_output(["gdbus", "call", "--session", "--dest", dest,
                    "--object-path", path, "--method", method, *args], text=True)
            def players():
                names = dbus("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus.ListNames")
                return re.findall(r"org.mpris.MediaPlayer2.cpyshare.instance[0-9_]+", names)
            wait_for(players)
            dest = players()[0]
            player = "org.mpris.MediaPlayer2.Player"
            path = "/org/mpris/MediaPlayer2"
            wait_for(lambda: "Test song" in dbus(dest, path, "org.freedesktop.DBus.Properties.Get", player, "Metadata"))
            dbus(dest, path, player + ".Next")
            assert log("media-keys") == ["-s fixture shell input keyevent 87"]
        for duplicate in (0, 1):
            settings.write_text(f"ENABLE_AUDIO=1\nAUDIO_DUP={duplicate}\nAUDIO_MUTE_FALLBACK=1\n")
            normal = "--audio-dup" if duplicate else "--audio-source=output"
            wait_for(lambda: normal in streams("--no-video")[-1])
            original = streams("--no-video")
            assert "--no-window" in original[-1] and "--no-control" in original[-1]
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
        assert not log("queries") and not log("keys")
        audio = streams("--no-video")
        # A profile change applies live, even when another device is selected.
        volume.write_text("0")
        profile(AUDIO_FLOOR="1")
        wait_for(lambda: log("keys") == ["up"])
        wait_for(lambda: len(log("queries")) >= 2)
        volume.write_text("10")
        wait_for(lambda: "10" in log("queries"))
        assert log("keys") == ["up"]
        volume.write_text("0")
        wait_for(lambda: log("keys") == ["up", "up"])
        assert streams("--no-video") == audio
        os.kill(int(audio[-1].split()[0]), 0)
        # An outstanding ADB query must not block an audio change or send a
        # stale key after leaving duplication, even if the global override is on.
        (home / "slow").touch()
        volume.write_text("12")
        wait_for(lambda: "12" in log("queries"))
        count = len(log("queries"))
        volume.write_text("0")
        wait_for(lambda: len(log("queries")) > count)
        settings.write_text("ENABLE_AUDIO=1\nAUDIO_DUP=0\nAUDIO_FLOOR=1\n")
        start = time.monotonic()
        wait_for(lambda: "--audio-source=output" in streams("--no-video")[-1])
        assert time.monotonic() - start < 1.4
        time.sleep(2)
        assert log("keys") == ["up", "up"] and len(log("queries")) == count + 1
        (home / "slow").unlink()
        profile(AUDIO_FLOOR="0")
        settings.write_text("ENABLE_AUDIO=1\nAUDIO_DUP=1\nAUDIO_FLOOR=1\n")
        wait_for(lambda: len(log("keys")) == 3)
        audio = streams("--no-video")
        assert "error" in companion("floor.on")  # Different selected profile
        profile(active="demo")
        assert "error" in companion("floor.on", "wrong")
        override = companion("status")
        assert override["floor"] and override["floorOverride"]
        assert "error" in companion("floor.off")
        settings.write_text("ENABLE_AUDIO=1\nAUDIO_DUP=1\n")
        status = companion("status")
        assert not status["floor"] and not status["floorOverride"]
        volume.write_text("10")
        assert companion("floor.on")["floor"]
        assert companion("status")["floor"]
        wait_for(lambda: log("queries")[-1] == "10")
        volume.write_text("0")
        wait_for(lambda: len(log("keys")) == 4)
        assert not companion("floor.off")["floor"]
        saved = json.loads((config / "devices.json").read_text())["devices"]
        assert "AUDIO_FLOOR" not in saved[0]["settings"]
        assert saved[1]["settings"]["AUDIO_FLOOR"] == "1"
        assert streams("--no-video") == audio
        assert not (home / "unexpected-service-action").exists()
        assert streams("--no-audio") == video and len(video) == 1
        os.kill(int(video[0].split()[0]), 0)
        assert not (home / "unexpected-volume-write").exists()
        print("PASS: live video, independent playback, companion floor controls and stale ADB reads")
    finally:
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGTERM)
        process.wait()
