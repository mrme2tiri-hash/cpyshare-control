"""Plan and simulate desktop webcam setup. No root calls or package transactions."""
import importlib.util
from pathlib import Path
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
        self.plan = dict(manager="apt-get", packages=[], helper=False, load=False)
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
