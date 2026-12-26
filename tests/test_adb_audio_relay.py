import os
import struct
import unittest
from unittest.mock import Mock, patch
from tools import adb_audio_relay as relay


class TestRelay(unittest.TestCase):
    def chunks(self, source):
        data = iter(source)
        with patch.object(relay.select, "select", return_value=([10], [], [])), \
                patch.object(os, "read", side_effect=lambda *args: next(data)):
            return list(relay.frames(10, Mock()))

    def header(self, rate=48000):
        return (b"RIFF" + b"\xff"*4 + b"WAVEfmt " + struct.pack("<IHHIIHH", 16, 1, 2, rate, 192000, 4, 16)
                + b"LIST\x03\0\0\0abc\0data" + b"\xff"*4)

    def test_fragmented_wav_and_partial_stereo_frames(self):
        blob = self.header() + bytes(range(128))
        result = self.chunks([blob[i:i+3] for i in range(0, len(blob), 3)] + [b""])
        self.assertTrue(all(len(v) % 4 == 0 for v in result))
        self.assertEqual(bytes(range(128)), b"".join(result))

    def test_rejects_mismatched_format(self):
        for bad in (self.header(44100), b"X"*256, b"RIFFxxxxWAVEdataxxxx"):
            with self.assertRaises(ValueError):
                self.chunks([bad, b""])

    def test_only_delegated_route_reads_speaker_choice(self):
        peer = Mock()
        self.assertFalse(relay.speakers(peer, "phone"))
        self.assertTrue(relay.speakers(peer, "both"))
        peer.recv.assert_not_called()
        peer.recv.side_effect = [b"\x00", b"\x01", b"\x02", b""]
        self.assertFalse(relay.speakers(peer, "ask"))
        self.assertTrue(relay.speakers(peer, "ask"))
        with self.assertRaises(ValueError):
            relay.speakers(peer, "ask")
        with self.assertRaises(ConnectionError):
            relay.speakers(peer, "ask")

    def test_audio_only_routes(self):
        for local in (True, False):
            args = relay.command("scrcpy", "fixture", local)
            for flag in ("--no-control", "--no-video", "--audio-source=output",
                         "--audio-codec=raw", "--require-audio"):
                self.assertIn(flag, args)
            self.assertEqual(local, "--audio-buffer=150" in args)
            self.assertNotEqual(local, "--no-playback" in args)

    def test_lan_only(self):
        self.assertTrue(relay.private("172.16.0.1"))
        for addr in ("127.0.0.1", "0.0.0.0", "172.32.0.1", "8.8.8.8"):
            self.assertFalse(relay.private(addr))
