"""Test package selection without accessing a live package manager."""
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def script(code):
    result = subprocess.run(
        ["bash", "-euc", "source packaging/dependencies.sh\n" + code],
        cwd=ROOT, capture_output=True, text=True, check=True,
    )
    return result.stdout.strip()


class InstallerTests(unittest.TestCase):
    def test_dependency_maps(self):
        for manager, expected in {
            "apt-get": "adb libgtk-4-dev libadwaita-1-dev pulseaudio-utils",
            "dnf": "android-tools gtk4-devel libadwaita-devel pulseaudio-utils",
            "pacman": "android-tools gtk4 libadwaita libpulse",
            "zypper": "android-tools gtk4-devel libadwaita-devel pulseaudio-utils",
        }.items():
            with self.subTest(manager=manager):
                result = script(f"manager={manager}\n" + """
                    packages=()
                    for key in adb gtk4 libadwaita-1 pactl parec; do need_package "$key"; done
                    echo "${packages[*]}"
                """)
                self.assertEqual(expected, result)

    def test_webcam_tools_are_opt_in(self):
        self.assertEqual(script("""
            manager=apt-get
            audio=0
            has_command() { [[ $1 != v4l2-ctl && $1 != v4l2loopback-ctl ]]; }
            pkg-config() { return 0; }
            rust_ready() { return 0; }
            python_ready() { return 0; }
            scrcpy_ready() { return 0; }
            webcam=0
            probe_dependencies
            echo "${#packages[@]}"
            webcam=1
            static_webcam_ready() { return 1; }
            probe_dependencies
            echo "${packages[*]}"
            static_webcam_ready() { return 0; }
            probe_dependencies
            echo "${packages[*]}"
        """), "0\nv4l-utils v4l2loopback-utils\nv4l-utils")

    def test_only_missing_tools_trigger_packages(self):
        result = script("""
            manager=dnf
            audio=0
            webcam=0
            has_command() { [[ $1 != adb && $1 != wmctrl ]]; }
            pkg-config() { return 0; }
            rust_ready() { return 0; }
            python_ready() { return 0; }
            scrcpy_ready() { return 0; }
            probe_dependencies
            echo "${packages[*]}"
            has_command() { return 0; }
            probe_dependencies
            echo "${#packages[@]} $need_rust $need_scrcpy"
        """)
        self.assertEqual(result, "android-tools wmctrl\n0 0 0")

    def test_no_package_manager_commands_execute_during_tests(self):
        for manager, expected in {
            "apt-get": "apt-get update\napt-get install -y --no-remove --no-install-recommends jq",
            "dnf": "dnf install -y jq",
            "pacman": "pacman -S --needed --noconfirm jq",
            "zypper": "zypper --non-interactive install jq",
        }.items():
            with self.subTest(manager=manager):
                result = script(f"manager={manager}\n" + """
                    as_admin() { echo "$*"; }
                    assume_yes=1
                    packages=(jq)
                    install_packages
                """)
                self.assertEqual(result, expected)

    def test_adb_pair_support_uses_help_instead_of_protocol_version(self):
        script("""
            adb() { echo 'Android Debug Bridge version 1.0.41'; echo ' connect HOST[:PORT]'; }
            ! adb_pair_ready || exit 1
            adb() { echo ' pair HOST[:PORT] [PAIRING CODE]' >&2; }
            adb_pair_ready
            adb() { echo ' pair HOST[:PORT]'; return 1; }
            ! adb_pair_ready || exit 1
        """)

    def test_scrcpy_features_and_rust_minimum(self):
        script("""
            scrcpy() { echo '--no-mouse-hover --audio-dup --no-window --keyboard= --mouse= --camera-facing --v4l2-sink --capture-orientation --no-playback --audio-source= --audio-buffer='; }
            scrcpy_ready
            scrcpy() { echo '--no-mouse-hover --audio-dup --no-window --keyboard= --mouse= --camera-facing --v4l2-sink'; }
            ! scrcpy_ready || exit 1
            scrcpy() { echo '--no-window'; }
            ! scrcpy_ready || exit 1
            rustc() { echo 'rustc 1.92.0'; }
            cargo() { echo 'cargo 1.92.0'; }
            rust_ready
            rustc() { echo 'rustc 1.91.0'; }
            ! rust_ready || exit 1
        """)


class LegacyLauncherTests(unittest.TestCase):
    def test_only_the_gui_supervisor_is_migrated(self):
        actual = (ROOT / "packaging/install-user.sh").read_text()
        block = actual[actual.index("# Preserve only previously enabled"):].split("echo \"Installed")[0]
        output = script("""
            legacy=.
            systemctl() {
                case "$2" in
                    list-unit-files) echo 'tablet-scrcpy.service enabled'; echo 'tablet-scrcpy@demo.service enabled';;
                    show)
                        case "$*" in
                            *@demo.service) echo 'argv[]=/home/example/.local/bin/tablet-gui --supervise --device demo ;';;
                            *) echo 'argv[]=/home/example/.local/bin/start-custom-scrcpy ;';;
                        esac;;
                    *) echo "$*";;
                esac
            }
        """ + block)
        self.assertEqual(output.splitlines(), [
            "--user enable cpyshare-scrcpy@demo.service",
            "--user disable tablet-scrcpy@demo.service",
        ])
