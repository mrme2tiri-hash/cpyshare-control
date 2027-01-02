import unittest
from unittest.mock import patch
from src.external import desired, resolve, stop_units, streams, user_unit


class ExternalTests(unittest.TestCase):
    def inspect(self, args, extra=None):
        rows = {10: ("scrcpy", args.split(), 1, "123"), **(extra or {})}
        return [s for _, _, s in streams(rows, {"chosen"})]

    def test_explicit_target_and_options(self):
        state, = self.inspect("--serial=chosen -M -f -S --no-audio")
        self.assertTrue(state["video"] and state["fullscreen"] and state["cursor"])
        self.assertFalse(state["screen"] or state["playback"])
        self.assertFalse(self.inspect("-s different"))
        self.assertFalse(self.inspect("-s chosen --audio-source=mic --no-video"))
        self.assertFalse(self.inspect("-s chosen --video-source=camera"))
        self.assertFalse(self.inspect("-s chosen --no-video --no-window")[0]["video"])

    def test_no_guessing_or_rediscovering_our_children(self):
        self.assertFalse(self.inspect(""))
        child = ("adb", ["-s", "chosen", "shell"], 10, "234")
        self.assertTrue(self.inspect("", {11: child})[0]["video"])
        self.assertFalse(self.inspect("", {11: child, 12: ("adb", ["-s","other"],10,"9")}))
        self.assertFalse(self.inspect("-s chosen", {1: ("cpyshare-control", ["--supervise"], 0, "0")}))

    def test_extra_windows_do_not_replace_the_main_session(self):
        args = ["-s", "chosen", "--window-title=cpyshare · Floating mirror", "--no-audio"]
        rows = {10: ("scrcpy", args, 1, "123")}
        for stopping in (True, False):
            self.assertFalse(list(streams(rows, {"chosen"}, stopping)))

    def test_direct_adb_capture(self):
        for command, expected in (("exec-out screenrecord --output-format=h264 -", True),
                                  ("shell screenrecord /sdcard/video.mp4", False),
                                  ("shell echo screenrecord -", False)):
            client = ("adb", ["-s", "chosen", *command.split()], 2, "234")
            self.assertEqual(bool(self.inspect("", {11: client})), expected)

    def test_scoped_replacement(self):
        for args, video, audio in [
            ("-s chosen", True, False),
            ("-s chosen --no-audio", True, False),
            ("-s chosen --no-video --no-window", False, True),
        ]:
            state, = self.inspect(args)
            self.assertEqual(bool(desired("video", state)), video)
            self.assertEqual(bool(desired("audio", state)), audio)
            self.assertFalse(desired("status", state))
        # Capture clients only participate in a full Stop.
        self.assertFalse(desired("video", {}))
        self.assertFalse(desired("audio", {}))
        self.assertTrue(desired("stop", {}))


class TransportTests(unittest.TestCase):
    def setUp(self):
        self.mdns = "adb-demo123-xyz._adb-tls-connect._tcp"
        self.wifi = "192.0.2.3:5555"
        self.profile = {"id": "demo", "WIFI": self.wifi}
        self.devices = (f"demo123 device usb:1-1 transport_id:5\n{self.wifi} device transport_id:6\n"
                        f"{self.mdns} device transport_id:7\nother123 device usb:1-2 transport_id:8\n"
                        "192.0.2.3:34567 offline transport_id:9")
        self.rows = {11: ("scrcpy", ["--no-audio"], 1, "123"),
                     12: ("adb", ["-t", "7", "shell"], 11, "234"),
                     13: ("scrcpy", ["-s", "other123"], 1, "345")}

    def read(self, *args):
        if args == ("devices", "-l"):
            return self.devices
        if args[-1] == "ro.serialno":
            return "other123" if args[1] == "other123" else "demo123"
        return ""

    def test_plain_adb_listing_and_usb_selector_fallback(self):
        def basic(*args):
            return {("devices",): "demo123 device\n",
                    ("-d", "get-serialno"): "demo123"}.get(args, "")
        profile = {"id": "demo", "USB": "demo123"}
        self.assertEqual(resolve({}, profile, basic)[2], "demo123")

    def test_address_anchor_and_adb_child(self):
        bound, targets, cable = resolve(self.rows, self.profile, self.read)
        self.assertEqual(cable, "demo123")
        self.assertEqual(targets, {self.wifi, "demo123", self.mdns})
        self.assertEqual([p for p, *_ in streams(bound, targets)], [11])

    def test_missing_anchor_does_not_guess_even_with_one_cable(self):
        self.devices = "demo123 device usb:1-1 transport_id:5"
        self.assertEqual(resolve(self.rows, self.profile, self.read)[2], "")
        self.profile["USB"] = "demo123"
        bound, targets, cable = resolve({21: ("scrcpy", ["-d"], 1, "1")}, self.profile, self.read)
        self.assertEqual(cable, "demo123")
        self.assertEqual([p for p, *_ in streams(bound, targets)], [21])

    def test_wrong_companion_pin_blocks_aliases_and_reused_address(self):
        self.profile["COMPANION_ID"] = "a" * 64
        self.rows[14] = ("scrcpy", ["-s", self.wifi], 1, "1")
        bound, targets, cable = resolve(self.rows, self.profile, self.read)
        self.assertFalse(cable)
        self.assertFalse(list(streams(bound, targets, stopping=True)))

    def test_dedicated_unit_only(self):
        group = "/user.slice/user-123.slice/user@123.service/app.slice/demo-scrcpy.service"
        rows = {10: ("scrcpy", ["-s", "demo"], 1, "123"),
                11: ("scrcpy", ["-s", "demo", "--no-video"], 1, "234"),
                12: ("adb", ["-s", "demo", "shell"], 10, "345"),
                13: ("adb", ["-s", "demo", "push"], 1, "456"),
                14: ("scrcpy", ["-s", "other"], 1, "567")}
        matches = list(streams(rows, {"demo"}))
        groups = {10: group, 11: group}
        with patch("src.external.service_members") as members, \
                patch("src.external.processes", return_value=rows), \
                patch("src.external.user_unit", return_value=group), \
                patch("src.external.subprocess.run") as run:
            for extra in (13, 14, 99):
                members.return_value = ({1, 10, 11, 12, extra}, 1)
                stop_units(rows, matches, groups, "stop")
                run.assert_not_called()
            members.return_value = ({1, 10, 11, 12}, 1)
            stop_units(rows, matches, groups, "audio")
            run.assert_not_called()
            stop_units(rows, matches, groups, "stop")
            run.assert_called_once()
            self.assertEqual(run.call_args.args[0], ["systemctl", "--user", "stop", "demo-scrcpy.service"])

    def test_only_scrcpy_user_services_are_eligible(self):
        with patch("src.external.os.getuid", return_value=123), patch("src.external.Path.read_text") as read:
            for path in ("/system.slice/demo-scrcpy.service", "/user@345.service/demo-scrcpy.service",
                         "/user@123.service/terminal.service", "/user@123.service/scrcpy.scope"):
                read.return_value = "0::" + path
                self.assertFalse(user_unit(10))
            path = "/user.slice/user-123.slice/user@123.service/app.slice/demo-scrcpy.service"
            read.return_value = "0::" + path
            self.assertEqual(user_unit(10), path)
