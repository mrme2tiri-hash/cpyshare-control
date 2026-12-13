"""Mixer scope and protocol tests, independent of the desktop sound server."""
import io
import json
import unittest
import tempfile
from pathlib import Path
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

    def check_playback(self, peaks=(), signal=True):
        self.sinks[0]["monitor_source"] = "output.monitor"
        with patch.object(bridge, "run", self.pactl), patch.object(bridge, "link_info", return_value=self.link), \
                patch.object(bridge.time, "sleep"), patch.object(bridge.Meter, "peak", side_effect=peaks) as peak:
            result = bridge.playback_check("demo", signal)
            for call in peak.call_args_list:
                self.assertEqual(call.args, ("output.monitor", 8))
            self.assertEqual(self.writes, [])
            return result

    def test_notice_distinguishes_stream_and_linux_output(self):
        self.streams[0]["mute"] = True  # A different profile
        self.sinks[1]["mute"] = True  # PC → device
        self.assertEqual(self.check_playback(signal=False), "")
        self.streams[1]["mute"] = True
        self.assertEqual(self.check_playback(), "stream")
        self.streams[1]["mute"] = False
        self.streams[1]["volume"]["left"]["value"] = 0
        self.assertEqual(self.check_playback(signal=False), "stream")
        self.streams[1]["volume"]["right"] = {"value": 1}
        self.assertEqual(self.check_playback(signal=False), "")
        self.sinks[0]["mute"] = True
        self.assertEqual(self.check_playback(), "output")
        self.sinks[0]["mute"] = False
        self.sinks[0]["volume"]["left"]["value"] = 0
        self.assertEqual(self.check_playback(), "output")

    def test_notice_requires_real_silent_samples_on_one_unambiguous_stream(self):
        self.assertEqual(self.check_playback([None] + [0] * 10), "silent")
        self.assertEqual(self.check_playback([None] * 11), "")
        self.assertEqual(self.check_playback([0] * 10 + [1]), "")
        self.streams[1]["corked"] = True
        self.assertEqual(self.check_playback(), "")
        self.streams[1]["corked"] = False
        self.streams.append(self.audio(9, sink=1, properties={"cpyshare.device": "demo"}))
        self.assertEqual(self.check_playback(), "")
        self.streams = []
        self.assertEqual(self.check_playback(), "")

    def test_pipewire_client_pid_must_belong_to_selected_audio_child(self):
        streams = [{"index": 10, "client": "51", "properties": {}}]
        clients = [{"index": 51, "properties": {"application.process.id": "99"}}]
        with tempfile.TemporaryDirectory() as folder:
            proc = Path(folder)
            (proc / "99").mkdir()
            (proc / "77").mkdir()
            (proc / "99/status").write_text("PPid:\t77\n")
            (proc / "99/cmdline").write_bytes(b"scrcpy\0--no-video\0--no-control\0--no-window\0")
            (proc / "77/cmdline").write_bytes(b"/bin/cpyshare-control\0--supervise\0--device\0demo\0")
            check = bridge.profile_audio_process
            with patch.object(bridge, "profile_audio_process", lambda pid, device: check(pid, device, proc)):
                self.assertEqual(bridge.playback_inputs(streams, "demo", lambda _: clients), streams)
                self.assertEqual(bridge.playback_inputs(streams, "other", lambda _: clients), [])
                (proc / "99/cmdline").write_bytes(b"/usr/bin/scrcpy\0--no-video\0--audio-dup\0")
                self.assertEqual(bridge.playback_inputs(streams, "demo", lambda _: clients), streams)
                self.assertEqual(bridge.playback_inputs(streams, "other", lambda _: clients), [])
                (proc / "99/cmdline").write_bytes(b"scrcpy\0--no-video\0--audio-source=output\0")
                self.assertEqual(bridge.playback_inputs(streams, "demo", lambda _: clients), streams)
                (proc / "99/cmdline").write_bytes(b"scrcpy\0--no-audio\0")
                self.assertEqual(bridge.playback_inputs(streams, "demo", lambda _: clients), [])

    def test_missing_meter_does_not_disable_playback_volume(self):
        with patch.object(bridge.Meter, "level", side_effect=FileNotFoundError):
            data = self.sample("device.30")
        self.assertIsNone(data["device"]["level"])
        self.assertEqual(self.writes, [("set-sink-input-volume", "8", "30%")])

    def test_partial_json_uses_text_for_mixer(self):
        def partial(command, *args, **kwargs):
            if command == "pactl":
                return '[{"index":1,"volume":null}]'
            self.assertEqual(command.name, "cpyshare-audio-share")
            return json.dumps(self.sinks if args[-1] == "sinks" else self.streams)
        with patch.object(bridge, "run", partial), patch.object(bridge, "link_info", return_value=self.link):
            self.mixer.discover()
            self.assertEqual(self.mixer.targets["device"][0]["index"], 8)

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
            child.stdout.read.side_effect = [None, b"", bytes(32), b"\x00\x80"]
            meter = self.mixer.meters["device"]
            self.assertIsNone(meter.peak("normal.monitor", 8))
            self.assertIsNone(meter.peak("normal.monitor", 8))
            self.assertEqual(meter.level("normal.monitor", 8), 0)
            self.assertIn("--monitor-stream=8", process.call_args.args[0])
            self.assertEqual(meter.level("normal.monitor", 8), 100)
            meter.close()
            child.kill.assert_called_once()
