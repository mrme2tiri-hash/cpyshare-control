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
