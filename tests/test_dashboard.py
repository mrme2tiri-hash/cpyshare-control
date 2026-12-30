"""Simulate the paired control and live display boundaries without real credentials."""
import contextlib
import io
import json
import unittest
from unittest.mock import MagicMock, Mock, patch, call

from companion import connect as bridge
from tools import adb_audio_relay as relay


class Dashboard(unittest.TestCase):
    def setUp(self):
        srv = self.server = MagicMock(device="phone", usb="chosen", route="chosen")
        srv.target.device_id = "a" * 64
        srv.auth = bridge.Pairing()
        self.token = srv.auth.pair(srv.auth.code)
        srv.closed.is_set.return_value = False

    def request(self, verb):
        handler = bridge.Handler.__new__(bridge.Handler)
        handler.server = self.server
        handler.request = MagicMock()
        handler.rfile = io.BytesIO((self.token + " " + verb + "\n").encode())
        handler.handle()
        return json.loads(handler.request.sendall.call_args.args[0])

    def test_routing_keeps_controller_binding_and_limits_actions(self):
        with patch.object(bridge, "run", return_value='{"other":true}') as run:
            for verb in ["target.pad.share.on", "target.pad.webcam.install", "target.pad.shell",
                         "target...power", "target.pad.target.pc.power"]:
                self.assertIn("error", self.request(verb))
            run.assert_not_called()
            self.assertTrue(self.request("target.pad.confirm.mirror.on")["other"])
            run.assert_called_once_with(bridge.CPYSHARE_CONTROL, "--companion", "phone",
                                        "chosen", "target.pad.confirm.mirror.on", timeout=45)

    def test_keypad_permissions_bound_to_current_controller(self):
        settings = {k: "a"*64 for k in ("COMPANION_ID", "DASHBOARD_ID", "KEYPAD_ID")}
        def allowed():
            return bridge.keypad_access(self.server, self.token, "pad", "chosen")
        with patch.object(bridge, "profile", return_value=("phone", "chosen", settings)):
            self.assertTrue(allowed())
            self.assertFalse(bridge.keypad_access(self.server, self.token, "phone", "chosen"))
            for k in settings:
                settings[k] = "b"*64
                self.assertFalse(allowed())
                settings[k] = "a"*64
            self.server.route = "other"
            self.assertFalse(allowed())

    def test_preview_uses_dashboard_grant_without_keypad(self):
        settings = {"COMPANION_ID":"a"*64, "DASHBOARD_ID":"a"*64}
        def allowed(device):
            return bridge.dashboard_access(self.server, self.token, device, "chosen")
        with patch.object(bridge, "profile", return_value=("phone", "chosen", settings)):
            self.assertTrue(allowed("tablet"))
            self.assertFalse(allowed("phone"))
            self.assertFalse(bridge.keypad_access(self.server, self.token, "tablet", "chosen"))
            settings.pop("DASHBOARD_ID")
            self.assertFalse(allowed("tablet"))

    def test_preview_checks_physical_identity_across_transports(self):
        controller = ("settings", "a"*16)
        self.server.target.device_id = bridge.digest("phone", controller)
        adb = ("adb", "-t", "5")
        with patch.object(bridge, "live_route", return_value=("path",adb,False)), \
             patch.object(bridge, "identity",return_value=controller), \
             patch.object(bridge, "adb_identity") as target, \
             patch.object(bridge, "run",return_value="192.168.8.2:45678"):
            for target.return_value in (controller, None, ("getprop","another")):
                with self.assertRaises(RuntimeError):
                    bridge.preview_route(self.server,"tablet","chosen")
            target.return_value = ("settings", "b"*16)
            with self.assertRaises(RuntimeError):
                bridge.preview_route(self.server,"tablet","192.168.8.2:43210")
            self.assertEqual(bridge.preview_route(self.server,"tablet","chosen"),("path",adb,"192.168.8.2"))
            target.assert_called_with(adb)

    def test_preview_stops_if_grant_revoked_while_idle(self):
        path = Mock()
        source = MagicMock()
        client = Mock()
        with patch.object(bridge, "dashboard_access", side_effect=[True, True, False]), \
             patch.object(bridge, "preview_route", return_value=(path, (), "")), \
             patch.object(bridge, "preview_stream", return_value=contextlib.nullcontext(source)), \
             patch.object(bridge.time, "monotonic", side_effect=[0, 0, 125]), \
             patch.object(bridge.select, "select", return_value=([], [], [])):
            bridge.mirror_preview(self.server, client, io.BytesIO(b"\1"), self.token, "tablet")
        source.recv.assert_not_called()
        self.assertEqual(json.loads(client.sendall.call_args.args[0])["codec"], "avc")

    def test_preview_preserves_all_avc_units(self):
        def element(tag, data):
            return bytes.fromhex(tag) + bytes([128 + len(data)]) + data

        config = bytes.fromhex("0164001fffe1000267010100026802")
        track = element("b0", b"\x50") + element("ba", b"\x40") + element("63a2", config)
        def block(nal):
            return element("a3", b"\x81\x00\x00\x00" + bridge.packet(nal))

        frames = [b"\x65a"] + [b"\x41b"] * 3600
        stream = io.BytesIO(track + b"".join(map(block, frames)))
        packets = bridge.mirror_packets(stream)
        for index, frame in enumerate(frames):
            header, data = next(packets)
            self.assertEqual(bool(header), index == 0)
            self.assertEqual(data, bridge.packet(b"\0\0\0\1" + frame))

    def test_preview_cancel_before_capture(self):
        with patch.object(bridge, "dashboard_access", return_value=True), \
             patch.object(bridge, "preview_route", return_value=(Mock(),("adb",),"")), \
             patch.object(bridge, "preview_stream") as capture:
            bridge.mirror_preview(self.server, Mock(), io.BytesIO(), self.token, "tablet")
            capture.assert_not_called()

    def test_removed_profile_ends_manual_input(self):
        controller = {"id": "phone", "settings": {"USB": "chosen", **{
            k: "a"*64 for k in ("COMPANION_ID", "DASHBOARD_ID", "KEYPAD_ID")}}}
        data = {"active_device": "phone", "devices": [controller, {"id": "pad"}]}
        with patch.object(bridge.Path, "read_text", side_effect=lambda: json.dumps(data)):
            self.assertTrue(bridge.keypad_access(self.server, self.token, "pad", "chosen"))
            data["active_device"] = "pad"
            self.assertTrue(bridge.keypad_access(self.server, self.token, "pad", "chosen"))
            with self.assertRaises(RuntimeError):
                bridge.profile("phone")
            data["devices"].pop()
            with self.assertRaisesRegex(RuntimeError, "removed"):
                bridge.keypad_access(self.server, self.token, "pad", "chosen")

    def send(self, data, permitted, replies=None):
        path = Mock()
        path.exists.return_value = True
        child = self.child = MagicMock()
        child.stdout.readline.side_effect = [b"ready\n"] + (replies or [b"ok\n"]*len(data))
        with patch.object(bridge, "live_route", return_value=(path, ("adb", "-t", "6"), True)), \
             patch.object(bridge, "live_helper", return_value=contextlib.nullcontext(["adb"])), \
             patch.object(bridge.subprocess, "Popen") as process, \
             patch.object(bridge.select, "select", return_value=([child.stdout], [], [])):
            process.return_value.__enter__.return_value = child
            self.replies = []
            bridge.keypad_session("pad", io.BytesIO(data), self.replies.append, permitted)
            self.assertEqual(process.call_args.args, (["adb"],))

    def test_manual_keys_sent_separately_and_enter_waits_for_unlock(self):
        self.send(b"A7\x08!\r", lambda: True)
        self.assertEqual(self.child.stdin.write.call_args_list,
                         [call(b"A"), call(b"7"), call(b"\x08"), call(b"!"), call(b"\r")])
        self.assertEqual(self.replies, [{"ready": True, "monitor": True}] + [{"sent": True}]*5)

    def test_unlock_stops_input_before_queued_keys(self):
        self.send(b"\x7f1\x7f2", lambda: True, [b"locked\n", b"ok\n", b"unlocked\n"])
        self.assertEqual(self.replies[-1], {"unlocked": True})
        self.assertEqual(self.child.stdin.write.call_count, 3)

    def test_revocation_and_invalid_keys_stop_before_writing(self):
        with self.assertRaises(RuntimeError):
            self.send(b"ab", Mock(side_effect=[True, True, False]))
        self.child.stdin.write.assert_called_once_with(b"a")
        with self.assertRaises(ValueError):
            self.send(b"\x00", lambda: True)
        self.child.stdin.write.assert_not_called()

    def test_physical_screen_power(self):
        dump = "Display 982 (HWC display 0):\n powerMode=OFF\nDisplay 45 (HWC display 1):\n powerMode=ON"
        self.assertIs(bridge.panel_power(dump), False)
        self.assertIs(bridge.panel_power("Display 35\n powerMode=OFF\nVirtual Display 98\n powerMode=ON"), False)
        self.assertIs(bridge.panel_power("mPowerMode=2"), True)
        self.assertIs(bridge.panel_power("Power mode: DOZE"), True)
        self.assertIsNone(bridge.panel_power("mScreenState=ON"))
        self.assertIsNone(bridge.panel_power("powerMode=OFF powerMode=ON"))

    def test_live_display_and_power_do_not_restart_the_mirror(self):
        path = Mock()
        adb = ("adb", "-t", "6")
        with patch.object(bridge, "live_route", return_value=(path, adb, True)), \
             patch.object(bridge, "live_helper", side_effect=lambda *a, **k: contextlib.nullcontext(["panel"])), \
             patch.object(bridge, "run", return_value="display-ok") as run:
            for action in ("screen.off", "screen.on", "power", "stay.on", "stay.off"):
                self.assertTrue(bridge.live("pad", action)["ok"])
            self.assertEqual(run.call_args_list, [
                call("panel", "screen.off"), call("panel", "screen.on"),
                call(*adb, "shell", "input", "keyevent", "KEYCODE_POWER"),
                call(*adb, "shell", "svc", "power", "stayon", "true"),
                call(*adb, "shell", "svc", "power", "stayon", "false")])

    def test_touch_requires_live_preview_of_same_profile(self):
        self.server.preview_binding = ("other", Mock(), (), "chosen")
        with self.assertRaises(RuntimeError):
            bridge.touch_session(self.server, Mock(), self.token, "tablet")
        self.server.preview_binding = ("tablet", Mock(), (), "chosen")
        with patch.object(bridge, "dashboard_access", return_value=False), patch.object(bridge, "live_helper") as helper:
            bridge.touch_session(self.server, Mock(), self.token, "tablet")
            helper.assert_not_called()

    def test_touch_packets(self):
        for line in (b"0 800 600 0 0 10000", b"261 800 600 0 1 2 1 3 4", b"Home", b"cancel"):
            self.assertTrue(bridge.valid_pointer(line))
        for line in (b"0 800 600 0 0 10001", b"261 800 600 1 1 2 1 3 4", b"shell", b"5 800 600 0 1 2"):
            self.assertFalse(bridge.valid_pointer(line))

    def test_desktop_unverified_requires_explicit_approval(self):
        replies = []
        with patch.object(bridge, "live_route", return_value=(Mock(), (), False)), \
             patch.object(bridge, "live_helper") as helper:
            bridge.keypad_session("pad", io.BytesIO(b"1"), replies.append, lambda: True, desktop=True)
            helper.assert_not_called()
            self.assertEqual(replies, [{"warning": True}])

    def test_legacy_is_not_a_keypad_transport(self):
        with patch.object(bridge, "live_route", return_value=(None, (), False)), \
             patch.object(bridge, "live_helper") as helper:
            with self.assertRaises(RuntimeError):
                bridge.keypad_session("pad", io.BytesIO(), Mock(), lambda: True)
            helper.assert_not_called()


class Vpn(unittest.TestCase):
    def test_shared_space_needs_a_tunnel(self):
        host = "100.72.1.9"
        invite = f"cpy1/{host}/1234/" + "a"*64 + "/" + "b"*32
        settings = {"WIRELESS_ADDR": host + ":34211"}
        with patch.object(bridge, "run") as run:
            route = '[{"dev":"tailscale0"}]'
            tunnel = '[{"linkinfo":{"info_kind":"tun"}}]'
            run.side_effect = [route, tunnel, route, tunnel]
            self.assertEqual(bridge.parse_invite(invite)[0], (host, 1234))
            self.assertEqual(bridge.wireless(settings), [host + ":34211"])
            run.side_effect = [route, '[{}]', OSError()]
            for _ in range(2):
                with self.assertRaises(ValueError):
                    bridge.parse_invite(invite)

    def test_shared_bind_address_must_belong_to_local_vpn(self):
        addr = "100.72.1.2"
        addresses = '[{"ifname":"wg0","addr_info":[{"local":"100.72.1.2"}]}]'
        with patch.object(relay.connect, "run", side_effect=[
            addresses, '[{"linkinfo":{"info_kind":"wireguard"}}]', addresses, '[{}]', addresses
        ]):
            self.assertTrue(relay.private(addr, local=True))
            self.assertFalse(relay.private(addr, local=True))
            self.assertFalse(relay.private("100.72.1.3", local=True))
