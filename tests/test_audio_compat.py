"""Audio Share compatibility with older pactl and malformed JSON."""
import json
from pathlib import Path
import runpy
import unittest
from unittest.mock import patch

from companion import connect

audio = runpy.run_path(str(Path(__file__).resolve().parents[1] / "packaging/helpers/cpyshare-audio-share"))
SINK = """Sink #34
    Name: cpyshare_control_share
    Owner Module: 700
    Mute: no
    Volume: front-left: 32768 /  50% / -18.06 dB, front-right: 65536 / 100% / 0.00 dB
    Monitor Source: cpyshare_control_share.monitor
    Properties:
        object.serial = "99"
"""
STREAM = """Sink Input #123
    Client: 13
    Sink: 34
    Properties:
        application.process.binary = "scrcpy"
"""


class AudioCompatibilityTests(unittest.TestCase):
    def pactl(self, *args):
        if args[0] == "--format=json":
            return '[{"name":"broken",}]'
        if args[0] == "get-default-sink":
            return "normal"
        return {"sinks": SINK, "sink-inputs": STREAM, "clients": "Client #13"}[args[-1]]

    def test_fallback_preserves_ownership_and_feedback_checks(self):
        with patch.dict(audio["objects"].__globals__, pactl=self.pactl):
            self.assertIsNone(audio["owned_sink"]("701"))
            sink = audio["owned_sink"]("700")
            self.assertEqual(sink["properties"]["object.serial"], "99")
            self.assertEqual(sink["volume"]["0"]["value"], 32768)
            self.assertEqual(sink["monitor_source"], "cpyshare_control_share.monitor")
            with self.assertRaisesRegex(RuntimeError, "feedback"):
                audio["check_route"](sink)

    def test_unrecognized_route_is_rejected(self):
        with patch.dict(audio["objects"].__globals__, pactl=lambda *_: "Sink Input #1"):
            with self.assertRaisesRegex(RuntimeError, "Incomplete"):
                audio["objects"]("sink-inputs")

    def test_mixer_uses_same_fallback(self):
        def run(command, *args, **kwargs):
            if command == "pactl":
                return "[{]"
            self.assertEqual(command.name, "cpyshare-audio-share")
            return json.dumps(audio["text_objects"](args[-1]))
        with patch.dict(audio["objects"].__globals__, pactl=self.pactl), \
                patch.object(connect, "run", run), \
                patch.object(connect, "link_info", return_value={"device": "demo", "pin": ""}):
            mixer = connect.Mixer("demo")
            mixer.discover()
            self.assertEqual(set(mixer.targets), {"share"})
            self.assertEqual(mixer.targets["share"][0]["index"], 34)
