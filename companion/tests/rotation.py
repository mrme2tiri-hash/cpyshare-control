"""Run the actual rotation shell against simulated Android commands on a host."""
import os
import signal
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = (Path(__file__).resolve().parents[1] / 'android/assets/rotation.sh').read_text()
COMMANDS = """
settings() {
    case "$5" in
      user_rotation) cut -d: -f2 "$device" ;;
      accelerometer_rotation) cut -d: -f1 "$device" ;;
      *) exit 1 ;;
    esac
}
wm() {
    [ "$1" = user-rotation ] && [ -z "$unsupported" ] || return 1
    case "$2" in
      lock) echo "0:$3" >"$device" ;;
      free) echo "1:$(cut -d: -f2 "$device")" >"$device" ;;
      *) return 1 ;;
    esac
}
dumpsys() {
    case "$1" in
      input) echo "    SurfaceOrientation: $active" ;;
      window) echo "   mRotation=ROTATION_$degrees" ;;
    esac
}
"""


class Rotation(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.device = Path(temporary.name) / "screen"

    def start(self, saved, **values):
        self.device.write_text(saved)
        self.shell = subprocess.Popen(
            ["sh", "-c", COMMANDS + SCRIPT], env=dict(os.environ, device=str(self.device), **values),
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        self.addCleanup(self.close)

    def state(self):
        return self.device.read_text().strip()

    def send(self, command, expected="turned"):
        self.shell.stdin.write(command + "\n")
        self.shell.stdin.flush()
        self.assertEqual(self.shell.stdout.readline().strip(), expected)

    def close(self):
        self.shell.stdin.close()
        self.shell.wait(timeout=5)
        self.shell.stdout.close()

    def test_locked_tablet(self):
        self.start("0:3")
        for angle in [0, 1, 2, 3, 0]:
            self.send("turn")
            self.assertEqual(self.state(), f"0:{angle}")
        self.close()
        self.assertEqual(self.state(), "0:3")

    def test_auto_and_explicit_restore(self):
        self.start("1:2", active="0")
        self.send("turn")
        self.assertEqual(self.state(), "0:1")
        self.send("restore", "restored")
        self.assertEqual(self.state(), "1:2")
        self.send("turn")
        self.close()
        self.assertEqual(self.state(), "1:2")

    def test_landscape_fallback_and_reconnect(self):
        self.start("1:0", degrees="90")
        self.send("turn")
        self.assertEqual(self.state(), "0:2")
        self.close()
        self.assertEqual(self.state(), "1:0")
        self.start(self.state(), active="3")
        self.send("turn")
        self.assertEqual(self.state(), "0:0")
        self.close()
        self.assertEqual(self.state(), "1:0")

    def test_hangup_restores_lock(self):
        self.start("0:1")
        self.send("turn")
        self.assertEqual(self.state(), "0:2")
        self.shell.send_signal(signal.SIGHUP)
        self.shell.wait(timeout=5)
        self.assertEqual(self.state(), "0:1")

    def test_user_changed_lock(self):
        self.start("0:0")
        self.send("turn")
        self.device.write_text("0:2")
        self.close()
        self.assertEqual(self.state(), "0:2")

    def test_unknown_orientation(self):
        self.start("1:1")
        self.send("turn", "failed")
        self.close()
        self.assertEqual(self.state(), "1:1")

    def test_unsupported(self):
        self.start("0:2", unsupported="1")
        self.send("turn", "failed")
        self.close()
        self.assertEqual(self.state(), "0:2")


if __name__ == "__main__":
    unittest.main()
