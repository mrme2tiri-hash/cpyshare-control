"""Exercise uninstallation with a temporary home and no real services or devices."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import uninstall

ROOT = Path(__file__).resolve().parents[1]


class CleanupTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="cpyshare uninstall ")
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.log = self.home / "events"
        self.runtime = self.home / "runtime"
        self.stub("systemctl", """
case "$*" in
  *list-units*) printf '%s\\n' \\
     'cpyshare-usb@demo-1.service loaded active running' \\
     'cpyshare-scrcpy@demo-1.service loaded active running' \\
     'cpyshare-webcam@demo-1.service loaded active running' \\
     'cpyshare-mic@demo-1.service loaded activating start' \\
     'cpyshare-webcam-preview-demo-1-123abc.timer loaded active waiting' \\
     'cpyshare-companion.service loaded active running' \\
     'cpyshare-audio-share.service loaded active running' \\
     'cpyshare-else.service loaded active running' ;;
  *list-unit-files*) printf '%s\\n' 'cpyshare-scrcpy@old.service enabled enabled' \\
     'cpyshare-usb@demo-1.service enabled enabled' 'cpyshare-scrcpy.service enabled enabled' 'other.service enabled enabled' ;;
  *' stop '*) exit "${STOP_RESULT:-0}" ;;
esac
""")
        self.stub("sudo", 'touch "$HOME/transaction"')
        self.stub("rpm", 'if [[ ! -f "$HOME/transaction" ]]; then echo wmctrl; fi')
        self.stub("update-desktop-database", "exit 0")
        self.stub("adb", """
case "$*" in
  "devices -l") printf 'demo1 device transport_id:5\\ndemo2 unauthorized transport_id:6\\n' ;;
  "-t 5 shell am get-current-user") echo 10 ;;
  "-t 5 shell pm path --user 10 local.tablet.companion") echo package:/data/app/demo/base.apk ;;
  "-t 5 shell sha256sum /data/app/demo/base.apk") echo "$APK_HASH  /data/app/demo/base.apk" ;;
  "-t 5 shell pm uninstall --user 10 local.tablet.companion") echo Success ;;
  *) exit 5 ;;
esac
""")
        self.app = self.file(".local/bin/cpyshare-control")
        self.apk = self.file(".local/share/cpyshare-control/cpyshare-companion.apk")
        self.config = self.file(".config/cpyshare-control/devices.json")
        self.backup = self.file(".local/state/cpyshare-control/install-backups/example/bin/cpyshare-control")

    def file(self, name, data="demo"):
        path = self.home / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(data)
        return path

    def stub(self, name, body):
        path = self.file(f"stubs/{name}", f'#!/bin/bash\necho "{name} $*" >>"$HOME/events"\n' + body)
        path.chmod(0o700)

    def invoke(self, *args, answer="", **options):
        env = dict(HOME=str(self.home), XDG_RUNTIME_DIR=str(self.runtime),
                   XDG_CONFIG_HOME="", XDG_DATA_HOME="",
                   PATH=f"{self.home}/stubs:/usr/bin:/bin", **options)
        # Keep the tests functional in root-run build containers without
        # granting the script access to a real system manager.
        with patch.dict(os.environ, env), patch("os.geteuid", return_value=1000), \
                patch("sys.argv", ["uninstall.py", *args]), patch("builtins.input", return_value=answer), \
                patch("builtins.print"):
            uninstall.main()

    def test_desktop_options_are_scoped_and_cleanup_respects_preview(self):
        self.stub("gnome-extensions", "exit 0")
        folder = ".local/share/gnome-shell/extensions/" + uninstall.GNOME_UUID
        login = self.file(".config/autostart/local.cpyshare.control.desktop", "X-Cpyshare-Control-Managed=true\n")
        script = self.file(folder + "/extension.js", "// Installed by cpyshare control\n")
        metadata = self.file(folder + "/metadata.json")
        extra = self.file(folder + "/unrelated")
        self.invoke("--dry-run")
        self.assertNotIn("gnome-extensions disable", self.log.read_text())
        self.assertTrue(script.exists() and login.exists())
        self.invoke("--yes")
        self.assertIn("gnome-extensions disable " + uninstall.GNOME_UUID, self.log.read_text())
        self.assertFalse(any(f.exists() for f in (script, metadata, login)))
        self.assertTrue(extra.exists())

    def test_unmanaged_desktop_files_remain(self):
        login = self.file(".config/autostart/local.cpyshare.control.desktop")
        script = self.file(".local/share/gnome-shell/extensions/" + uninstall.GNOME_UUID + "/extension.js")
        self.invoke("--yes")
        self.assertTrue(script.exists() and login.exists())

    def test_preview_cancel_and_failed_stop_preserve_install(self):
        self.invoke("--purge", "--dry-run", "--android", "demo1")
        self.invoke("--purge", answer="n")
        self.assertNotIn(" stop ", self.log.read_text())
        self.assertNotIn("adb ", self.log.read_text())
        with self.assertRaises(subprocess.CalledProcessError):
            self.invoke("--yes", STOP_RESULT="1")
        self.assertTrue(all(path.exists() for path in (self.app, self.config, self.backup, self.apk)))

    def test_removes_only_managed_files_and_stops_before_disabling(self):
        unit = self.file(".config/systemd/user/cpyshare-scrcpy@.service")
        watch = self.file(".config/systemd/user/cpyshare-usb@.service")
        wants = unit.parent / "graphical-session.target.wants"
        wants.mkdir()
        (wants / "cpyshare-usb@demo-1.service").symlink_to(watch)
        (wants / "cpyshare-scrcpy@demo.service").symlink_to(unit)
        launcher = self.file(".local/share/applications/local.cpyshare.control.desktop")
        audio = self.file(".local/lib/cpyshare-control/audio-share/as-cmd")
        private = self.file(".local/lib/cpyshare-control/scrcpy-linux-x86_64-v5.0.1/scrcpy")
        link = private.parent.parent / "bin/scrcpy"
        link.parent.mkdir()
        link.symlink_to("../scrcpy-linux-x86_64-v5.0.1/scrcpy")
        adb = private.with_name("adb")
        adb.write_text("bundled adb")
        adb_link = link.with_name("adb")
        adb_link.symlink_to("../scrcpy-linux-x86_64-v5.0.1/adb")
        lock = self.file("runtime/cpyshare-control/mic-demo-1.lock")
        keep = [self.file(".local/bin/cpyshare-other"), self.file(".config/tablet-gui/devices.json"),
                self.file(".local/share/cpyshare-control/companion-debug.p12"), self.file(".adb/adbkey"),
                self.file(".local/lib/cpyshare-control/audio-share/notes")]
        self.invoke("--yes")
        actions = self.log.read_text()
        self.assertLess(actions.index(" stop "), actions.index(" disable "))
        self.assertLess(actions.index(" disable "), actions.index(" daemon-reload"))
        for fragment in ("@old.service", "preview-demo-1-123abc.timer", "mic@demo-1.service",
                         "webcam@demo-1.service", "audio-share.service", "companion.service"):
            self.assertIn(fragment, actions)
        self.assertEqual(actions.count("cpyshare-usb@demo-1.service"), 2)
        self.assertFalse(watch.exists())
        self.assertNotIn("else.service", actions)
        self.assertNotIn("sudo ", actions)
        self.assertFalse(any(p.exists() for p in (launcher, unit, audio, private, self.app, self.apk, lock)))
        self.assertFalse(link.is_symlink() or adb_link.is_symlink() or adb.exists())
        self.assertFalse(list(wants.iterdir()))
        self.assertTrue(self.config.exists() and self.backup.exists())
        self.invoke("--yes", "--purge")
        self.invoke("--yes", "--purge")
        self.assertFalse(self.config.exists() or self.backup.exists())
        self.assertTrue(all(p.exists() for p in keep))

    def test_linked_directory_cannot_redirect_cleanup(self):
        destination = self.file("other/as-cmd")
        lib = self.home / ".local/lib/cpyshare-control"
        lib.mkdir(parents=True)
        (lib / "audio-share").symlink_to(destination.parent)
        with self.assertRaises(RuntimeError):
            self.invoke("--yes", "--purge")
        self.assertTrue(destination.exists() and self.app.exists())

    def test_explicit_android_transport_and_matching_apk_required(self):
        for serial in ("demo2", "demo1"):
            with self.assertRaises(RuntimeError):
                self.invoke("--yes", "--android", serial, APK_HASH="wrong")
        self.assertNotIn("pm uninstall", self.log.read_text())
        self.assertTrue(self.apk.exists())
        self.invoke("--yes", "--android", "demo1", APK_HASH=uninstall.digest(self.apk))
        self.assertIn("adb -t 5 shell pm uninstall --user 10 local.tablet.companion", self.log.read_text())

    def test_only_tracked_allowed_packages_are_offered(self):
        path = self.file(".local/state/cpyshare-control/packages.dnf",
                         "wmctrl\nwmctrl\n--allowerasing\nsystemd\n*\n")
        self.invoke("--dry-run", "--remove-packages")
        self.assertNotIn("sudo ", self.log.read_text())
        self.invoke("--yes", "--remove-packages")
        commands = [s for s in self.log.read_text().splitlines() if s.startswith("sudo ")]
        self.assertEqual(commands, ["sudo dnf --setopt=clean_requirements_on_remove=False remove wmctrl"])
        self.assertFalse(path.exists())

    def test_tracked_mixer_and_stale_entries(self):
        record = self.file(".local/state/cpyshare-control/packages.apt-get", "pavucontrol\nwmctrl\n")
        self.stub("dpkg-query", 'if [[ ! -f "$HOME/transaction" ]]; then echo "pavucontrol installed"; fi')
        self.invoke("--remove-packages", "--yes")
        self.assertIn("sudo apt-get --no-auto-remove remove pavucontrol", self.log.read_text())
        self.assertNotIn("wmctrl", self.log.read_text())
        self.assertFalse(record.exists())

    def test_untracked_mixer_needs_separate_opt_in(self):
        self.stub("apt-get", "exit 0")
        self.stub("dpkg-query", 'if [[ ! -f "$HOME/transaction" ]]; then echo "pavucontrol installed"; fi')
        self.invoke("--remove-packages", "--dry-run")
        self.assertNotIn("sudo ", self.log.read_text())
        self.invoke("--remove-pavucontrol", "--yes")
        self.assertIn("sudo apt-get --no-auto-remove remove pavucontrol", self.log.read_text())

    def test_declined_package_removal_keeps_records(self):
        record = self.file(".local/state/cpyshare-control/packages.apt-get", "pavucontrol\n")
        self.stub("dpkg-query", 'echo "pavucontrol installed"')
        with self.assertRaisesRegex(RuntimeError, "Still installed: pavucontrol"):
            self.invoke("--remove-packages", "--yes", "--purge")
        self.assertTrue(record.exists() and self.app.exists())

    def test_desktop_activation_and_profile_backup_cleanup(self):
        service = self.file(".local/share/dbus-1/services/local.cpyshare.control.service")
        backup = self.file(".config/cpyshare-control/devices.before-remove.json")
        self.invoke("--yes")
        self.assertFalse(service.exists())
        self.assertTrue(backup.exists())
        self.invoke("--yes", "--purge")
        self.assertFalse(backup.exists())

    def test_webcam_checksums_match_privileged_installer_files(self):
        for name, checksum in uninstall.WEBCAM.items():
            src = {"cpyshare-control-v4l2": "helpers/cpyshare-control-v4l2-launcher",
                   "cpyshare-control-v4l2-core.py": "helpers/cpyshare-control-v4l2",
                   "org.cpyshare.control.v4l2.ensure.policy": "polkit/org.cpyshare.control.v4l2.ensure.policy"}
            self.assertEqual(uninstall.digest(ROOT / "packaging" / src[Path(name).name]), checksum)

    def test_unsafe_webcam_files_never_trigger_admin_removal(self):
        with patch.dict(uninstall.WEBCAM, {str(self.app): "wrong"}, clear=True):
            with self.assertRaises(RuntimeError):
                self.invoke("--yes", "--with-webcam")
        self.assertTrue(self.app.exists())
        self.assertFalse(self.log.exists())

    def test_only_new_direct_package_requests_are_recorded(self):
        subprocess.run(["bash", "-euc", """
            source packaging/dependencies.sh
            manager=dnf
            packages=(wmctrl adb scrcpy)
            installed_package_names() { echo adb; if [[ -e "$HOME/done" ]]; then echo wmctrl; echo indirect; fi; }
            install_packages() { touch "$HOME/done"; }
            install_and_record_packages
            install_and_record_packages
        """], cwd=ROOT, env=dict(os.environ, HOME=str(self.home)), check=True)
        self.assertEqual((self.home / ".local/state/cpyshare-control/packages.dnf").read_text(), "wmctrl\n")
