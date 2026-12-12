"""Mixer scope and protocol tests, independent of the desktop sound server."""
import io
import json
import unittest
from unittest.mock import MagicMock, patch

from companion import connect as bridge


class MixerTests(unittest.TestCase):
    def setUp(self):
        self.mixer = bridge.Mixer("demo")
        self.addCleanup(self.mixer.close)
        self.sinks = [self.audio(1, name="speakers"), self.audio(2, name=bridge.SHARE_SINK)]
        self.streams = [self.audio(7, sink=1, properties={"cpyshare.device": "other"}),
                        self.audio(8, sink=1, properties={"cpyshare.device": "demo"})]
        self.link = {"device":"demo", "pin":""}
        self.writes = []

    @staticmethod
    def audio(index, **properties):
        return dict(index=index, mute=False, volume={"left":{"value":32768}}, **properties)

    def pactl(self, *args, **kwargs):
        self.assertEqual(args[0], "pactl")
        if args[1] == "-f":
            return json.dumps(self.sinks if args[-1] == "sinks" else self.streams)
        self.writes.append(args[1:])

    def sample(self, command):
        with patch.object(bridge, "run", self.pactl), patch.object(bridge, "link_info", return_value=self.link):
            return self.mixer.sample(command)

    def test_scoped_volume(self):
        self.streams[1]["mute"] = True
        self.assertEqual(self.sample("mix")["device"]["volume"], 0)
        self.sample("device.35")
        self.sample("share.0")
        self.assertEqual(self.writes, [("set-sink-input-volume","8","35%"),
                                       ("set-sink-input-mute","8","0"),
                                       ("set-sink-volume","2","0%")])

    def test_unrelated_or_ambiguous_audio_is_never_changed(self):
        self.link["device"] = "other"
        self.streams.append(self.audio(9, sink=1, properties={"cpyshare.device":"demo"}))
        for command in ("device.50", "share.100"):
            with self.assertRaises(RuntimeError):
                self.sample(command)
        self.assertEqual(self.writes, [])

    def test_only_bounded_numeric_requests(self):
        for command in ("device.-1","share.101","device.50;mix","device.1.1","sink.1","share."):
            with self.assertRaises(ValueError):
                self.sample(command)
        self.assertEqual(self.writes, [])

    def test_session_stops_when_profile_changes(self):
        sent = []
        with patch.object(bridge.Mixer, "sample", return_value={}) as sample:
            bridge.mix_session("demo", io.BytesIO(b"mix\ndevice.70\n"), sent.append,
                               MagicMock(side_effect=[True,True,False]))
            sample.assert_called_once_with("mix")

    def test_meter_is_stream_specific_and_reports_peaks(self):
        with patch.object(bridge.subprocess, "Popen") as process, patch.object(bridge.os, "set_blocking"):
            child = process.return_value
            child.poll.return_value = None
            child.stdout.read.side_effect = [bytes(32), b"\x00\x80"]
            meter = self.mixer.meters["device"]
            self.assertEqual(meter.level("normal.monitor", 8), 0)
            self.assertIn("--monitor-stream=8", process.call_args.args[0])
            self.assertEqual(meter.level("normal.monitor", 8), 100)
            meter.close()
            child.kill.assert_called_once()
