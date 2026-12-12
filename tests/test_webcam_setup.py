"""Plan and simulate desktop webcam setup. No root calls or package transactions."""
import importlib.util
from pathlib import Path
import json
import tempfile
import unittest
from unittest.mock import Mock, patch, call

spec = importlib.util.spec_from_file_location(
    "webcam_setup", Path(__file__).resolve().parents[1] / "packaging/webcam-setup.py")
setup = importlib.util.module_from_spec(spec)
spec.loader.exec_module(setup)


class WebcamSetupTests(unittest.TestCase):
    def test_apt_only_missing_components(self):
        for tool, driver, headers, expected in [
            (False, False, False, []),
            (True, False, False, ["v4l2loopback-utils"]),
            (False, True, True, ["v4l2loopback-dkms"]),
            (True, True, False, ["v4l2loopback-utils", "linux-headers-6.8-demo", "v4l2loopback-dkms"]),
        ]:
            self.assertEqual(setup.packages("apt-get", "6.8-demo", tool, driver, headers), expected)

    def test_fedora_arch_suse(self):
        for manager, kernel, expected in [
            ("dnf", "6.8-demo", ["v4l2loopback", "kernel-devel-6.8-demo", "akmod-v4l2loopback"]),
            ("pacman", "6.8-arch1", ["v4l2loopback-utils", "linux-headers", "v4l2loopback-dkms"]),
            ("zypper", "6.8-default", ["v4l2loopback-utils", "v4l2loopback-kmp-default"]),
        ]:
            self.assertEqual(setup.packages(manager, kernel, True, True, False), expected)

    def setUp(self):
        self.plan = dict(mode="dynamic", manager="apt-get", packages=[], helper=False, load=False)
        self.install = Mock()
        self.command = Mock()
        for ctx in (patch.object(setup, "probe", return_value=self.plan),
                    patch.object(setup.os, "geteuid", return_value=0),
                    patch.object(setup.os, "access", return_value=True),
                    patch.object(setup, "execute", self.command)):
            ctx.start()
            self.addCleanup(ctx.stop)

    def apply(self, **kw):
        setup.apply(dict(self.plan, **kw), ["core", "launcher", "policy"], self.install)

    def test_noop_and_changed_plan(self):
        self.apply()
        with self.assertRaises(SystemExit):
            self.apply(packages=["unexpected"])
        with patch.object(setup.os, "geteuid", return_value=1000), self.assertRaises(SystemExit):
            self.apply()
        self.command.assert_not_called()
        self.install.assert_not_called()

    def test_driver_load_only(self):
        self.plan["load"] = True
        with patch.object(setup, "CONTROL") as control:
            control.exists.side_effect = [False, True, True]
            self.apply()
        self.command.assert_called_once_with("modprobe", "v4l2loopback", "devices=0")
        self.install.assert_not_called()

    def test_install_missing_tool_and_helper(self):
        self.plan.update(helper=True, packages=["v4l2loopback-utils"])
        self.apply()
        self.assertEqual(self.command.call_args_list, [
            call("apt-get", "update"),
            call("apt-get", "-y", "--no-remove", "--no-install-recommends", "install", "v4l2loopback-utils"),
        ])
        self.install.assert_called_once_with(b"core", b"launcher", b"policy")

    def test_driver_failure_never_enables_capture(self):
        self.plan.update(helper=True, load=True)
        self.command.side_effect = SystemExit("Key rejected")
        with patch.object(setup, "CONTROL") as control, self.assertRaises(SystemExit):
            control.exists.return_value = False
            self.apply()
        self.install.assert_not_called()

    def test_driver_detection(self):
        with tempfile.TemporaryDirectory() as tmp, patch.multiple(
                setup, **{k: Path(tmp) / k for k in ("STATIC", "CONTROL", "MISC", "MODULE")}), \
                patch.object(setup, "system", return_value="/usr/sbin/modinfo"), \
                patch.object(setup.subprocess, "run") as query:
            for version, mode in [("", "static"), ("0.12.7", "static"), ("0.13.2", "dynamic"),
                                  ("0.15.0", "dynamic")]:
                query.return_value = Mock(returncode=0, stdout=version)
                self.assertEqual(setup.driver_mode(), mode)
            query.return_value.returncode = 1
            self.assertEqual(setup.driver_mode(), "missing")
            setup.MODULE.touch()
            with self.assertRaisesRegex(SystemExit, "Reboot"):
                setup.driver_mode()
            setup.MISC.touch()
            with self.assertRaisesRegex(SystemExit, "udev"):
                setup.driver_mode()
            setup.CONTROL.touch()
            self.assertEqual(setup.driver_mode(), "dynamic")
        self.command.assert_not_called()

    def test_legacy_output(self):
        self.plan.update(mode="static", load=True)
        with tempfile.TemporaryDirectory() as tmp, patch.object(setup, "STATIC", Path(tmp) / "record"), \
                patch.dict(setup.os.environ, PKEXEC_UID="1001"), \
                patch.object(setup, "new_camera", return_value={"node": "/dev/video7"}), \
                patch.object(setup.secrets, "token_hex", return_value="abc123"):
            with self.assertRaises(SystemExit):
                setup.apply(self.plan, [], self.install, "../invalid")
            self.command.assert_not_called()
            setup.apply(self.plan, [], self.install, "device-1")
            self.command.assert_called_once_with("modprobe", "--first-time", "v4l2loopback",
                "devices=1", "exclusive_caps=1", "max_buffers=2", "card_label=cpyshare-abc123")
            record = json.loads(setup.STATIC.read_text())
            self.assertEqual(record["uid"], 1001)
            self.assertEqual(record["profile"], "device-1")
            self.assertTrue(record["static"])
            self.install.assert_not_called()

    def test_only_new_matching_camera(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(setup, "VIRTUAL", Path(tmp)):
            camera = Path(tmp) / "video7"
            camera.mkdir()
            (camera / "name").write_text("cpyshare-test")
            (camera / "dev").write_text("81:7")
            device = Mock(st_mode=setup.stat.S_IFCHR, st_rdev=setup.os.makedev(81, 7))
            with patch.object(Path, "lstat", return_value=device):
                self.assertIsNone(setup.new_camera({camera}, "cpyshare-test"))
                self.assertIsNone(setup.new_camera(set(), "wrong"))
                self.assertEqual(setup.new_camera(set(), "cpyshare-test")["node"], "/dev/video7")
                device.st_rdev = setup.os.makedev(81, 8)
                self.assertIsNone(setup.new_camera(set(), "cpyshare-test"))
