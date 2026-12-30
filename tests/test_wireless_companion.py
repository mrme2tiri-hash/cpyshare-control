"""Companion setup against a simulated, explicitly authorized ADB device."""
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import MagicMock, patch

from companion import connect as bridge


class WirelessSetupTests(unittest.TestCase):
    wifi = "192.0.2.4:37113"
    legacy = "192.0.2.4:5555"
    usb = "demo-one"
    ident = ("settings", "abcdefabcd012345")

    def mock(self, name, **kwargs):
        item = patch.object(bridge, name, **kwargs)
        self.addCleanup(item.stop)
        return item.start()

    def setUp(self):
        self.settings = {"WIRELESS_ADDR": self.wifi, "LAST_WIFI": self.legacy}
        self.devices = {self.wifi, self.legacy}
        self.adb = self.mock("online", return_value=self.devices)
        self.mock("profile", side_effect=lambda expected=None, *, bound=False: ("demo", self.usb, self.settings))
        self.mock("physical_usb", side_effect=lambda serial: serial == "demo-one")
        self.identity = self.mock("identity", return_value=self.ident)
        self.prop = self.mock("property_value", side_effect=lambda _, key:
                              "37113" if key == "service.adb.tls.port" else "demo-one")
        self.mock("properties", return_value={"ActiveState": "inactive"})
        self.mock("link_info", return_value={})
        self.status = self.mock("package_status", return_value="verified")
        self.install = self.mock("install")
        self.link = self.mock("start_link")
        self.run = self.mock("run")

    def test_prefers_cable_then_wireless_debugging_then_legacy(self):
        self.devices.add(self.usb)
        self.assertEqual(bridge.select_target().endpoint, self.usb)
        self.devices.remove(self.usb)
        self.assertEqual(bridge.select_target().endpoint, self.wifi)
        self.devices.remove(self.wifi)
        self.assertEqual(bridge.select_target().transport, "Legacy 5555")
        self.devices.clear()
        state = bridge.inspect("demo")
        self.assertFalse(state["attached"])
        self.assertIn("Preferences", state["detail"])
        self.run.assert_not_called()

    def test_wrong_device_unknown_id_and_unsaved_address_are_rejected(self):
        self.prop.side_effect = lambda *_: "wrong-device"
        with self.assertRaises(RuntimeError):
            bridge.select_target()
        self.identity.return_value = None
        with self.assertRaises(RuntimeError):
            bridge.select_target()
        self.devices.clear()
        self.devices.add("192.0.2.99:37113")
        with self.assertRaises(RuntimeError):
            bridge.select_target()
        self.install.assert_not_called()
        self.link.assert_not_called()

    def test_install_update_and_pair_existing_usb_profile_over_wifi(self):
        for status in ("missing", "update"):
            self.status.return_value = status
            state = bridge.inspect("demo")
            self.assertTrue(state["attached"])
            self.assertFalse(state["verified"])
            self.assertEqual(state["update"], status == "update")
            with self.assertRaises(RuntimeError):
                bridge.control("connect", "demo", state["target"])
            self.link.assert_not_called()
            bridge.control("install", "demo", state["target"])
            self.install.assert_called_with(self.wifi)
        self.status.return_value = "verified"
        bridge.control("connect", "demo", state["target"])
        self.assertEqual(self.link.call_args.args[0].endpoint, self.wifi)

    def test_wireless_only_first_use_and_verified_usb_return(self):
        self.usb = ""
        state = bridge.inspect("demo")
        self.assertTrue(state["first"])
        with self.assertRaisesRegex(RuntimeError, "Confirm"):
            bridge.control("install", "demo", state["target"])
        self.install.assert_not_called()
        bridge.control("confirm.install", "demo", state["target"])
        self.install.assert_called_once_with(self.wifi)
        saved = bridge.digest("demo", self.ident)
        self.run.assert_called_once_with(bridge.CPYSHARE_CONTROL, "--remember-companion", "demo", "", saved)
        self.settings["COMPANION_ID"] = saved
        self.assertFalse(bridge.inspect("demo")["first"])
        bridge.control("connect", "demo", state["target"])
        self.link.assert_called_once()
        self.devices.add("demo-one")
        self.assertEqual(bridge.select_target().endpoint, "demo-one")
        self.identity.return_value = ("settings", "ffff0000ffff0000")
        with self.assertRaises(RuntimeError):
            bridge.select_target()

    def test_legacy_and_unverified_ports_require_approval_for_each_action(self):
        self.devices.remove(self.wifi)
        self.prop.side_effect = lambda _, key: "" if key == "service.adb.tls.port" else "demo-one"
        for mode in ("Legacy 5555", "Unverified Wi-Fi"):
            state = bridge.inspect("demo")
            self.assertEqual(state["transport"], mode)
            for action in ("install", "connect"):
                with self.assertRaisesRegex(RuntimeError, "Confirm"):
                    bridge.control(action, "demo", state["target"])
                self.assertTrue(state["eligible"])
                bridge.control("confirm." + action, "demo", state["target"], bridge.FOREVER)
            self.assertEqual(self.link.call_args.args[1], bridge.FOREVER)
            self.devices.clear()
            self.devices.add(self.wifi)
        self.assertEqual(self.install.call_count, 2)
        self.assertEqual(self.link.call_count, 2)

    def test_confirmation_is_bound_to_profile_endpoint_identity_and_transport(self):
        original = bridge.select_target()
        self.devices.remove(self.wifi)
        with self.assertRaisesRegex(RuntimeError, "changed"):
            bridge.control("confirm.install", "demo", original.key)
        legacy = bridge.select_target()
        self.identity.return_value = ("settings", "different")
        with self.assertRaisesRegex(RuntimeError, "changed"):
            bridge.control("confirm.connect", "demo", legacy.key)
        self.devices.add(self.usb)
        with self.assertRaisesRegex(RuntimeError, "changed"):
            bridge.control("confirm.install", "demo", legacy.key)
        self.link.assert_not_called()
        self.install.assert_not_called()

    def test_pair_code_is_bound_to_launch_until_accepted(self):
        self.settings["COMPANION_ID"] = bridge.digest("demo", self.ident)
        target = bridge.select_target()
        server = bridge.Bridge.__new__(bridge.Bridge)
        server.device, server.usb, server.target = "demo", self.usb, target
        server.auth = bridge.Pairing()
        server.closed = threading.Event()
        server.route = self.wifi
        self.assertTrue(server.pair_allowed())
        self.devices.add(self.usb)
        self.assertTrue(server.pair_allowed())
        server.route = self.usb
        self.assertFalse(server.pair_allowed())
        server.route = self.wifi
        self.status.return_value = "update"
        self.assertFalse(server.pair_allowed())
        self.status.return_value = "verified"
        self.identity.return_value = ("settings", "another-device")
        self.assertFalse(server.pair_allowed())

    def test_unpaired_wireless_route_cannot_switch_and_paired_route_prefers_usb(self):
        self.usb = ""
        self.settings["COMPANION_ID"] = bridge.digest("demo", self.ident)
        srv = MagicMock(device="demo", usb="", route=self.wifi, listener=None)
        srv.auth = bridge.Pairing()
        srv.server_address = ("127.0.0.1", 34210)
        transport = bridge.Transport(srv)
        transport.bind(self.wifi)
        self.devices.add("demo-one")
        transport.refresh()
        self.assertEqual(srv.route, self.wifi)
        token = srv.auth.pair(srv.auth.code)
        transport.refresh()
        self.assertEqual(srv.route, "demo-one")
        self.devices.remove("demo-one")
        transport.refresh()
        self.assertEqual(srv.route, self.wifi)
        self.devices.remove(self.wifi)
        transport.refresh()
        self.assertEqual(srv.route, self.legacy)
        self.assertTrue(srv.auth.accepts(token))
        del self.settings["COMPANION_ID"]
        with self.assertRaisesRegex(RuntimeError, "identity changed"):
            transport.refresh()

    def test_boot_serial_can_identify_a_device_only_if_primary_serial_is_unavailable(self):
        props = {"ro.serialno": "unknown", "ro.boot.serialno": self.usb, "service.adb.tls.port": "37113"}
        self.prop.side_effect = lambda _, key: props[key]
        self.assertEqual(bridge.select_target().endpoint, self.wifi)
        props["ro.serialno"] = "different-device"
        with self.assertRaisesRegex(RuntimeError, "Cannot verify"):
            bridge.select_target()

    def test_launch_approval_cannot_move_to_another_route(self):
        target = bridge.select_target()
        self.devices.remove(self.wifi)
        with patch.dict(os.environ, CPYSHARE_PAIR_TARGET=target.key), patch.object(bridge, "Bridge") as server:
            with self.assertRaisesRegex(RuntimeError, "approved connection"):
                bridge.serve()
            server.assert_not_called()


class PairingStartTests(unittest.TestCase):
    def test_scoped_start_environment_is_private_and_removed_on_failure(self):
        with tempfile.TemporaryDirectory() as folder:
            env = Path(folder) / "pair.env"
            target = bridge.Target("demo", "", "192.0.2.1:5555", "fake", "Legacy 5555")
            def check(action, unit):
                self.assertEqual((action, unit), ("start", bridge.LINK_UNIT))
                self.assertEqual(env.read_text(), "CPYSHARE_PAIR_TARGET=" + target.key + "\n")
                self.assertEqual(env.stat().st_mode & 0o077, 0)
                raise RuntimeError("Unavailable")
            with patch.object(bridge, "START_ENV", env), patch.object(bridge, "service", side_effect=check):
                with self.assertRaises(RuntimeError):
                    bridge.start_link(target)
            self.assertFalse(env.exists())
