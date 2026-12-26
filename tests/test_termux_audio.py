"""Exercise the exact Bash helper embedded in the companion, without real ADB."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "companion/android/assets/termux-audio.sh"
IP = "192.168.10.8"
TV = IP + ":5555"


class TermuxAudioTests(unittest.TestCase):
    def simulate(self, address=IP, **settings):
        with tempfile.TemporaryDirectory() as work:
            for tool in ("adb", "pulseaudio", "scrcpy", "sleep"):
                exe = Path(work) / tool
                exe.write_text('''#!/bin/bash
echo "${0##*/} $*" >>"$LOG"
case "${0##*/} $*" in
    "adb devices") printf 'List of devices attached\\nother-device\\tdevice\\n'
        if [[ -n $ACTIVE ]]; then printf '%s\\tdevice\\n' "$TV"; fi ;;
    "adb -s $TV get-state") echo "${STATUS:-device}" ;;
    "adb -s $TV shell getprop ro.build.version.sdk") echo "${SDK:-30}" ;;
    "scrcpy "*) echo "$SDL_VIDEO_DRIVER $SDL_AUDIO_DRIVER" >>"$LOG"
        exit "${PLAYER_RC:-0}" ;;
esac
''')
                exe.chmod(0o700)
            log = Path(work) / "calls"
            env = dict(PATH=work + os.pathsep + os.defpath, TV=TV, LOG=str(log), **settings)
            code = "\n".join(line for line in SCRIPT.read_text().splitlines() if not line.startswith("#"))
            if settings.get("INTERACTIVE"):
                args = ["bash", "--noprofile", "--norc", "-iH"]
                env["HISTFILE"] = "/dev/null"
                data = code + "\n" + address + "\nexit\n"
            else:
                args = ["bash", "-c", code]
                data = address + "\n"
            proc = subprocess.run(args, input=data, env=env,
                                  text=True, capture_output=True, timeout=5)
            return proc.returncode, log.read_text().splitlines() if log.exists() else []

    def test_audio_only_and_cleanup(self):
        code, calls = self.simulate()
        self.assertEqual(code, 0)
        self.assertIn(f"adb connect {TV}", calls)
        self.assertIn(f"scrcpy -s {TV} --no-video --no-control --require-audio "
                      "--audio-source=output --audio-codec=raw --audio-buffer=80", calls)
        self.assertIn("dummy pulseaudio", calls)
        self.assertEqual(calls[-1], f"adb disconnect {TV}")
        self.assertNotIn("adb kill-server", calls)

    def test_paste_in_interactive_bash(self):
        code, calls = self.simulate(INTERACTIVE="yes")
        self.assertEqual(code, 0)
        self.assertTrue(any(c.startswith("scrcpy ") for c in calls))
        self.assertEqual(calls[-1], f"adb disconnect {TV}")

    def test_preserves_existing_connection(self):
        code, calls = self.simulate(ACTIVE="yes")
        self.assertEqual(code, 0)
        self.assertFalse(any("adb connect" in c or "adb disconnect" in c for c in calls))

    def test_stops_on_unsupported_or_unauthorized_target(self):
        for config in (dict(SDK="29"), dict(STATUS="unauthorized"), dict(SDK="unknown")):
            code, calls = self.simulate(**config)
            self.assertNotEqual(code, 0)
            self.assertFalse(any(c.startswith("scrcpy ") for c in calls))
            self.assertEqual(calls[-1], f"adb disconnect {TV}")

    def test_player_failure_still_disconnects(self):
        code, calls = self.simulate(PLAYER_RC="4")
        self.assertEqual(code, 4)
        self.assertEqual(calls[-1], f"adb disconnect {TV}")

    def test_rejects_non_private_and_ambiguous_destinations(self):
        for bad in ["127.0.0.1", "172.32.0.1", "192.168.0.256", "192.168.00.1",
                    "example.com", TV, IP + "; echo hello", "192.0.2.1", ""]:
            code, calls = self.simulate(bad)
            self.assertNotEqual(code, 0)
            self.assertEqual(calls, [])
