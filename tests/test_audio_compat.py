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

    def test_microphone_routing_with_malformed_json(self):
        sink = "cpyshare_mic_sink_demo"
        stream = STREAM.replace("application.process.binary", "application.name").replace(
            "scrcpy", "cpyshareMic:" + sink)
        listings = {"sinks": SINK.replace("cpyshare_control_share", sink), "sink-inputs": stream}

        def pactl(*args):
            return "[{]" if args[0] == "--format=json" else listings[args[-1]]

        mic = audio["microphone"]
        with patch.dict(mic.__globals__, pactl=pactl):
            self.assertEqual(mic(sink, False), "123")
            self.assertEqual(mic(sink, True), "123")
            self.assertEqual(mic(sink + "_other", False), "")
            listings["sink-inputs"] = stream.replace("Sink: 34", "Sink: 35")
            self.assertEqual(mic(sink, True), "")
            listings["sink-inputs"] += stream
            with self.assertRaisesRegex(RuntimeError, "Multiple microphone"):
                mic(sink, False)

    def test_microphone_zero_index_is_valid(self):
        mic = audio["microphone"]
        items = {"sinks": [{"name": "demo", "index": 0}],
                 "sink-inputs": [{"index": 0, "sink": 0,
                                  "properties": {"application.name": "scrcpy · Demo", "cpyshare.mic": "demo"}}]}
        with patch.dict(mic.__globals__, pactl=lambda *args: json.dumps(items[args[-1]])):
            self.assertEqual(mic("demo", True), "0")

    def test_partial_json_and_older_default_sink_command(self):
        def pactl(*args):
            if args[0] == "get-default-sink":
                raise RuntimeError("Unknown command")
            if args[0] == "info":
                return "Default Sink: cpyshare_control_share"
            if args[0] == "--format=json":
                return '[{"properties":null}]'
            return SINK
        with patch.dict(audio["objects"].__globals__, pactl=pactl):
            sink = audio["owned_sink"]("700")
            with self.assertRaisesRegex(RuntimeError, "default"):
                audio["check_route"](sink)

    def test_native_pulseaudio_stops_before_loading_modules(self):
        calls = []
        def pactl(*args):
            calls.append(args)
            return "Server Name: pulseaudio"
        with patch.dict(audio["serve"].__globals__, pactl=pactl), \
                patch("os.access", return_value=True), patch("socket.socket"):
            with self.assertRaisesRegex(RuntimeError, "pipewire-pulse"):
                audio["serve"]()
        self.assertEqual(calls, [("info",)])
