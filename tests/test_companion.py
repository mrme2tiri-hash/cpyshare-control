"""No device, audio server, network listener or desktop session is needed."""
import io
import json
import os
import runpy
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

from companion import connect as bridge

ROOT = Path(__file__).resolve().parents[1]
AUDIO = runpy.run_path(str(ROOT / "packaging/helpers/cpyshare-audio-share"))


class CompanionTests(unittest.TestCase):
    def test_contextual_help_matches_faq(self):
        assets = ROOT / "companion/android/assets"
        def topics(name, columns):
            keys = set()
            for line in (assets / name).read_text(encoding="utf-8").splitlines():
                fields = line.split("\t")
                self.assertEqual(len(fields), columns)
                self.assertTrue(all(field.strip() for field in fields))
                self.assertNotIn(fields[0], keys)
                keys.add(fields[0])
            return keys

        self.assertEqual(topics("brief.tsv", 2), topics("help.tsv", 3))

    def test_echo_override_is_one_use_and_bound_to_the_invocation(self):
        with tempfile.TemporaryDirectory() as root, patch.dict(os.environ, {"XDG_RUNTIME_DIR": root, "INVOCATION_ID": "abc"}):
            folder = Path(root) / "cpyshare-control-companion"
            folder.mkdir()
            with patch.object(bridge, "LINK_STATE", folder / "link.json"), patch.object(bridge, "service") as service:
                service.side_effect = lambda *args: self.assertTrue(AUDIO["echo_override"]())
                bridge.start_audio(True)
                self.assertTrue(bridge.echo_disabled({"InvocationID": "abc"}))
                self.assertFalse(bridge.echo_disabled({"InvocationID": "def"}))
                self.assertFalse(AUDIO["echo_override"]())
                (folder / "echo-request").write_text("0")
                self.assertFalse(AUDIO["echo_override"]())
                service.side_effect = lambda *args: self.assertFalse(AUDIO["echo_override"]())
                bridge.start_audio(False)
                self.assertFalse((folder / "echo-request").exists())

    def test_pc_launch_only_targets_the_verified_device(self):
        with patch.object(bridge, "verified_link", return_value="verified") as verified, \
                patch.object(os, "access", return_value=True), patch.object(bridge, "start_audio") as start, \
                patch.object(bridge, "run") as run, patch.object(bridge, "inspect"):
            bridge.control("start", "tablet")
            verified.assert_called_once_with("tablet")
            start.assert_called_once_with(False)
            run.assert_called_once_with("adb", "-s", "verified", "shell", "am", "start", "-n",
                                        bridge.COMPONENT, "--ez", "pcControls", "true", timeout=5)
            run.reset_mock()
            bridge.control("start-override", "tablet", from_android=True)
            start.assert_called_with(True)
            run.assert_not_called()

    def test_one_time_expiring_code(self):
        pair = bridge.Pairing()
        self.assertFalse(pair.accepts("invalid"))
        key = pair.pair(pair.code)
        self.assertTrue(pair.accepts(key))
        self.assertIsNone(pair.pair(pair.code))
        expired = bridge.Pairing()
        expired.deadline = 0
        self.assertIsNone(expired.pair(expired.code))

    def test_five_wrong_codes_lock_session(self):
        pair = bridge.Pairing()
        for _ in range(5):
            self.assertIsNone(pair.pair("incorrect"))
        self.assertIsNone(pair.pair(pair.code))

    def test_paired_commands_are_limited(self):
        for name in ("cursor", "screen", "mirror", "borderless", "video", "playback", "duplicate",
                     "floor", "fullscreen", "mic", "webcam", "preview", "flip", "reflect", "share"):
            for action in (".on", ".off"):
                self.assertIn(name + action, bridge.CONTROLS)
        for invalid in ("shell", "USB", "install", "mirror.on;stop", "rotate.45", "share.start",
                        "floor.1", "floor.raise", "floor.on;stop", "playback-check",
                        "stream.800,30,4M,128K,40;adb", "stream.800,30,4M,128K,-1"):
            self.assertNotIn(invalid, bridge.CONTROLS)
            self.assertIsNone(bridge.CUSTOM.fullmatch(invalid))
        for command in ("stream.800,30,4M,128K,40", "sound.128K,40", "picture.800,30,4M"):
            self.assertTrue(bridge.CUSTOM.fullmatch(command))
            self.assertIsNone(bridge.CUSTOM.fullmatch(command + ";adb"))
        self.assertIsNone(bridge.CUSTOM.fullmatch("sound.800,30,4M,128K,40"))

    @patch.object(bridge, "run", side_effect=OSError)
    def test_wifi_only_uses_saved_private_addresses_in_priority_order(self, _no_route):
        self.assertEqual(bridge.wireless({"LAST_WIFI": "192.0.2.4:40001", "WIFI": "192.0.2.4:5555",
                                          "WIRELESS_ADDR": "198.51.100.2:40005", "LAST_CONNECT": "198.51.100.2:40005"}),
                         ["192.0.2.4:40001", "192.0.2.4:5555", "198.51.100.2:40005", "198.51.100.2:5555"])
        for bad in ["127.0.0.1:5555", "0.0.0.0:123", "192.0.2.1:0", "192.0.2.1:65536",
                    "example.org:5555", "100.64.0.1:5555", "203.0.113.1:5555;reboot"]:
            self.assertEqual(bridge.wireless({"LAST_WIFI": bad}), [])

    def transport(self):
        srv = MagicMock(device="pad", usb="chosen", route="chosen", listener=None)
        srv.auth = bridge.Pairing()
        srv.server_address = ("127.0.0.1", 34210)
        with patch.object(bridge, "identity", return_value="identity"):
            mapping = bridge.Transport(srv)
        mapping.mapped.add(srv.usb)
        self.wifi = "192.0.2.4:5555"
        def mock(name, **kwargs):
            item = patch.object(bridge, name, **kwargs)
            self.addCleanup(item.stop)
            return item.start()
        self.devices = mock("online", return_value={self.wifi})
        mock("physical_usb", side_effect=lambda serial: serial == "chosen")
        self.identity = mock("identity", return_value="identity")
        settings = {"WIFI": self.wifi, "COMPANION_ID": bridge.digest("pad", "identity")}
        self.profile = mock("profile", return_value=("pad", "chosen", settings))
        self.installed = mock("installed", return_value=True)
        self.run = mock("run", return_value="")
        return mapping

    def test_unpaired_or_unverified_tablet_cannot_follow_wifi(self):
        mapping = self.transport()
        srv = mapping.server
        mapping.refresh()
        self.assertEqual(srv.route, "")
        self.run.assert_not_called()
        key = srv.auth.pair(srv.auth.code)
        self.identity.return_value = "wrong"
        mapping.refresh()
        self.assertEqual(srv.route, "")
        self.installed.assert_not_called()
        self.identity.return_value = "identity"
        self.installed.return_value = False
        mapping.refresh()
        self.assertEqual(srv.route, "")
        self.assertTrue(srv.auth.accepts(key))
        self.run.assert_not_called()

    def test_wifi_fallback_and_usb_return_reuse_session_and_port(self):
        mapping = self.transport()
        srv = mapping.server
        key = srv.auth.pair(srv.auth.code)
        mapping.refresh()
        self.assertEqual(srv.route, self.wifi)
        self.run.assert_any_call("adb", "-s", self.wifi, "reverse", "--no-rebind",
                                 mapping.remote, mapping.local, timeout=3)
        self.devices.return_value.add("chosen")
        mapping.refresh()
        self.assertEqual(srv.route, "chosen")
        self.run.assert_any_call("adb", "-s", "chosen", "reverse", "--no-rebind",
                                 mapping.remote, mapping.local, timeout=3)
        self.assertTrue(srv.auth.accepts(key))
        self.assertIsNone(srv.auth.pair(srv.auth.code))

    def test_transient_failure_pauses_and_restores_without_repair(self):
        mapping = self.transport()
        srv = mapping.server
        key = srv.auth.pair(srv.auth.code)
        self.devices.side_effect = RuntimeError("ADB restarting")
        mapping.refresh()
        self.assertEqual(srv.route, "")
        self.devices.side_effect = None
        self.devices.return_value = {"chosen"}
        mapping.refresh()
        self.assertEqual(srv.route, "chosen")
        self.assertTrue(srv.auth.accepts(key))
        self.profile.return_value = ("pad", "unrelated", {})
        with self.assertRaises(RuntimeError):
            mapping.refresh()

    def test_never_remove_foreign_reverse(self):
        mapping = self.transport()
        self.run.return_value = "UsbFfs " + mapping.remote + " tcp:32123"
        mapping.remove("chosen")
        self.run.assert_called_once_with("adb", "-s", "chosen", "reverse", "--list", timeout=3)

    def test_reconnecting_and_expired_have_distinct_responses(self):
        srv = MagicMock(device="pad", usb="chosen", route="chosen")
        srv.auth = bridge.Pairing()
        srv.closed.is_set.return_value = False

        def request(text):
            handler = bridge.Handler.__new__(bridge.Handler)
            handler.server = srv
            handler.request = MagicMock()
            handler.rfile = io.BytesIO((text + "\n").encode())
            handler.handle()
            return json.loads(handler.request.sendall.call_args.args[0])

        with patch.object(bridge, "run") as run:
            token = request("pair " + srv.auth.code)["token"]
            srv.update_link.assert_called_once()
            self.assertTrue(request("wrong status")["expired"])
            srv.route = ""
            self.assertTrue(request(token + " status")["retry"])
            srv.route = "192.0.2.4:5555"
            self.assertIn("error", request("pair " + srv.auth.code))
            self.assertIn("error", request(token + " confirm.shell"))
            self.assertIn("confirm", request(token + " share.on"))
            self.assertIn("confirm", request(token + " share.override"))
            self.assertTrue(request("wrong confirm.share.override")["expired"])
            run.assert_not_called()
            run.return_value = '{"confirm": "Reopen video?"}'
            self.assertIn("confirm", request(token + " cursor.off"))
            run.assert_called_once_with(bridge.CPYSHARE_CONTROL, "--companion", "pad", "chosen",
                                        "cursor.off", timeout=45)

    def test_webcam_request_is_local_review_only(self):
        srv = MagicMock(device="demo", usb="chosen", route="chosen", next_webcam_request=0)
        srv.auth = bridge.Pairing()
        token = srv.auth.pair(srv.auth.code)
        srv.closed.is_set.return_value = False
        def ask(key, verb):
            handler = bridge.Handler.__new__(bridge.Handler)
            handler.server = srv
            handler.request = MagicMock()
            handler.rfile = io.BytesIO(f"{key} {verb}\n".encode())
            handler.handle()
            return json.loads(handler.request.sendall.call_args.args[0])
        with patch.object(bridge, "run", return_value='{"webcamRequested":true}') as run:
            self.assertTrue(ask("bad", "webcam.install")["expired"])
            for verb in ("confirm.webcam.install", "webcam.install.shell", "uninstall"):
                self.assertIn("error", ask(token, verb))
            run.assert_not_called()
            self.assertTrue(ask(token, "webcam.install")["webcamRequested"])
            self.assertIn("error", ask(token, "webcam.install"))
            run.assert_called_once_with(bridge.CPYSHARE_CONTROL, "--companion", "demo", "chosen",
                                        "webcam.install", timeout=45)

    def test_install_is_authenticated_and_uses_fixed_pc_command(self):
        srv = MagicMock(device="demo", usb="chosen", route="chosen")
        srv.auth = bridge.Pairing()
        token = srv.auth.pair(srv.auth.code)
        srv.closed.is_set.return_value = False
        def ask(key, verb):
            handler = bridge.Handler.__new__(bridge.Handler)
            handler.server = srv
            handler.request = MagicMock()
            handler.rfile = io.BytesIO(f"{key} {verb}\n".encode())
            handler.handle()
            return json.loads(handler.request.sendall.call_args.args[0])
        with patch.object(bridge, "run", return_value='{"confirm":"Install?"}'):
            self.assertTrue(ask("bad", "confirm.share.install")["expired"])
            self.assertIn("error", ask(token, "confirm.share.install.other"))
            self.assertIn("confirm", ask(token, "share.install"))
            srv.audio_install.start.assert_not_called()
            ask(token, "confirm.share.install")
            srv.audio_install.start.assert_called_once_with("demo", "chosen")

    def test_install_retry_and_existing_server(self):
        job = bridge.AudioInstall()
        with patch.object(bridge.os, "access", return_value=False) as access, patch.object(
            bridge, "run", side_effect=['{"error":"Download failed"}', '{"installed":true}']
        ) as run:
            job.start("demo", "chosen")
            job.worker.join()
            self.assertEqual(job.error, "Download failed")
            run.assert_called_once_with(bridge.CPYSHARE_CONTROL, "--companion", "demo", "chosen",
                                        "confirm.share.install", timeout=150)
            job.start("demo", "chosen")
            job.worker.join()
            self.assertEqual(job.error, "")
            access.return_value = True
            job.start("demo", "chosen")
            self.assertEqual(run.call_count, 2)

    def test_audio_gate_checks_current_wifi_route_and_apk(self):
        wifi = "192.0.2.4:5555"
        state = {"device": "pad", "usb": "chosen", "pin": "", "endpoint": wifi}
        settings = {"WIFI": wifi, "COMPANION_ID": bridge.digest("pad", "one")}
        with patch.object(bridge, "profile", return_value=("pad", "chosen", settings)), \
                patch.object(bridge, "identity", return_value="one") as identity, \
                patch.object(bridge, "online", return_value={wifi, "192.0.2.7:5555"}), \
                patch.object(bridge, "link_info", return_value=state), \
                patch.object(bridge, "installed", return_value=True) as installed:
            bridge.verified_link("pad")
            installed.assert_called_once_with(wifi)
            identity.return_value = "different"
            with self.assertRaises(RuntimeError):
                bridge.verified_link("pad")
            identity.return_value = "one"
            for endpoint in ("", "192.0.2.7:5555", "chosen"):
                state["endpoint"] = endpoint
                with self.assertRaises(RuntimeError):
                    bridge.verified_link("pad")
            installed.assert_called_once()

    def test_never_select_a_different_attached_device(self):
        data = {"active_device": "pad", "devices": [
            {"id": "pad", "settings": {"USB": "tablet123"}}]}
        with patch.object(Path, "read_text", return_value=json.dumps(data)), \
                patch.object(bridge, "run", return_value="other\tdevice") as call:
            with self.assertRaises(RuntimeError):
                bridge.select_target("other")
            call.assert_not_called()
            with self.assertRaises(RuntimeError):
                bridge.select_target("pad")
            call.assert_called_once_with("adb", "devices")

    def test_verified_package_needs_the_installed_apk_digest(self):
        path = "package:/data/app/~~test/local.tablet.companion-A==/base.apk"
        apk = ROOT / "companion/cpyshare-companion.apk"
        self.assertTrue(apk.read_bytes().startswith(b"PK"))
        digest = bridge.hashlib.sha256(apk.read_bytes()).hexdigest()
        with patch.object(bridge, "APK", apk):
            with patch.object(bridge, "run", side_effect=[path, digest + "  base.apk"]) as adb:
                self.assertTrue(bridge.installed("usb1"))
                for call in adb.call_args_list:
                    self.assertEqual(call.args[:3], ("adb", "-s", "usb1"))
            with patch.object(bridge, "run", side_effect=[path, "incorrect"]):
                self.assertFalse(bridge.installed("usb1"))
            with patch.object(bridge, "run", side_effect=[path, "0"*64]):
                with self.assertRaises(bridge.PackageChanged):
                    bridge.installed("usb1", revoke=True)
            with patch.object(bridge, "run", return_value=""):
                self.assertFalse(bridge.installed("usb1"))

    def test_install_requires_post_install_check(self):
        with patch.object(bridge, "APK", ROOT / "companion/cpyshare-companion.apk"), \
                patch.object(bridge, "run", return_value="Success") as adb, \
                patch.object(bridge, "installed", return_value=False) as check:
            with self.assertRaises(RuntimeError):
                bridge.install("chosen")
            self.assertEqual(adb.call_args.args[:4], ("adb", "-s", "chosen", "install"))
            check.assert_called_once_with("chosen")

    def test_audio_start_requires_matching_paired_device_and_fresh_install_check(self):
        valid = {"device": "pad", "usb": "chosen", "pin": "", "endpoint": "chosen"}
        for changes, installed in [({"device": "other"}, True), ({"usb": "other"}, True),
                                    ({"pin": "12345678"}, True), ({}, False)]:
            with patch.object(bridge, "profile", return_value=("pad", "chosen", {})), \
                    patch.object(bridge, "physical_usb", return_value=True), \
                    patch.object(bridge, "online", return_value={"chosen"}), \
                    patch.object(bridge, "link_info", return_value={**valid, **changes}), \
                    patch.object(bridge, "installed", return_value=installed), \
                    patch.object(bridge, "service") as service:
                with self.assertRaises(RuntimeError):
                    bridge.control("start", "pad")
                service.assert_not_called()

    def test_stop_does_not_depend_on_verification(self):
        with patch.object(bridge, "service") as service, patch.object(bridge, "inspect"):
            bridge.control("stop", "pad")
            service.assert_called_once_with("stop", bridge.AUDIO_UNIT)

    def test_private_status_file_never_stores_session_token(self):
        pair = bridge.Pairing()
        with tempfile.TemporaryDirectory() as folder, \
                patch.object(bridge, "LINK_STATE", Path(folder) / "link.json"):
            bridge.publish("pad", "usb", pair, fingerprint="a"*64)
            self.assertEqual(bridge.link_info()["fingerprint"], "a"*64)
            self.assertEqual(bridge.link_info()["pin"], pair.code)
            key = pair.pair(pair.code)
            bridge.publish("pad", "usb", pair, fingerprint="a"*64)
            self.assertNotIn("fingerprint", bridge.link_info())
            self.assertEqual(bridge.link_info()["pin"], "")
            self.assertNotIn(key, bridge.LINK_STATE.read_text())

    def test_wire_format_and_bind_are_local(self):
        self.assertEqual(bridge.AUDIO, ("127.0.0.1", AUDIO["PORT"]))
        self.assertEqual(AUDIO["HOST"], "127.0.0.1")
        self.assertEqual(AUDIO["FORMAT"], bridge.GET + len(bridge.PCM).to_bytes(4, "little") + bridge.PCM)
        sock = MagicMock()
        sock.recv.side_effect = [b"a", b"bcd"]
        self.assertEqual(bridge.receive(sock, 4), b"abcd")
        sock.recv.side_effect = [b""]
        with self.assertRaises(ConnectionError):
            bridge.receive(sock, 1)

    def test_capture_period_is_scoped_to_the_server_and_can_be_overridden(self):
        with patch.dict(os.environ, {"NOTIFY_SOCKET": "private"}, clear=True):
            env = AUDIO["capture_environment"]()
            self.assertEqual(env["PIPEWIRE_LATENCY"], "128/48000")
            self.assertIn("node.dont-fallback = true", env["PIPEWIRE_PROPS"])
            self.assertNotIn("NOTIFY_SOCKET", env)
            self.assertNotIn("PIPEWIRE_LATENCY", os.environ)
            os.environ["PIPEWIRE_LATENCY"] = "256/48000"
            self.assertEqual(AUDIO["capture_environment"]()["PIPEWIRE_LATENCY"], "256/48000")

    def test_feedback_guard_rejects_default_sink_and_scrcpy(self):
        check = AUDIO["check_route"]
        with patch.dict(check.__globals__, pactl=lambda *_: AUDIO["SINK"]):
            with self.assertRaises(RuntimeError):
                check({"index": 5})
        stream = {"sink": 5, "properties": {"application.process.binary": "scrcpy"}}
        with patch.dict(check.__globals__, pactl=lambda *_: "normal", objects=lambda _: [stream]):
            with self.assertRaises(RuntimeError):
                check({"index": 5})
            check({"index": 6})
