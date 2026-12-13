import unittest
from src.external import desired, streams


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
