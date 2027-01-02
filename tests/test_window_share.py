"""The optional integration test uses a synthetic source, never the user's desktop."""
import ipaddress
import os
import queue
import shutil
import ssl
import socket
import subprocess
import threading
import unittest
from unittest.mock import patch

from companion import connect
from src import window_share as share


class WindowShareTests(unittest.TestCase):
    def test_only_one_confirmed_window(self):
        for streams in ([], [(1, {})], [(2, {"source_type": 1})], [(1, {}), (2, {})]):
            with self.assertRaises(share.Unavailable):
                share.window_stream(streams)
        self.assertEqual(share.window_stream([(17, {"source_type": 2, "size": (1920, 1080)})]),
                         (17, 1280, 720))

    def test_invite_network_matches_android(self):
        for host in ("192.168.1.2", "172.31.1.2", "100.127.1.1", "10.2.1.1", "0.0.0.0",
                     "127.0.0.1", "172.32.0.1", "100.128.0.1", "169.254.3.1", "8.8.8.8"):
            try:
                connect.parse_invite(f"cpy1/{host}/1234/" + "a"*64 + "/" + "b"*32, screen=True)
                permitted = True
            except ValueError:
                permitted = False
            self.assertEqual(share.private(host), permitted)

    def test_annex_b(self):
        data = b"\0\0\1\x67a\0\0\0\1\x68b\0\0\1\x65c"
        config, frame = share.packets(data, 42)
        self.assertEqual(config[12:], b"\0\0\0\1\x67a\0\0\0\1\x68b")
        self.assertEqual(int.from_bytes(config[:8], "big"), 1 << 62)
        self.assertEqual(int.from_bytes(frame[:8], "big"), (1 << 61) | 42)

    @unittest.skipUnless(os.getenv("CPY_TEST_GST"), "requires GStreamer, ffmpeg and localhost")
    def test_real_codec_and_tls(self):
        gst = share.gstreamer()
        invites, failures = queue.Queue(), queue.Queue()

        def sender():
            try:
                with share.viewer("127.0.0.1", invites.put, lifetime=10) as viewer:
                    share.transmit(gst, viewer, "videotestsrc num-buffers=20", 320, 180)
            except Exception as error:
                failures.put(error)

        worker = threading.Thread(target=sender, daemon=True)
        worker.start()
        invite = invites.get(timeout=4)
        _, host, port, pin, secret = invite.split("/")
        with socket.create_connection((host, int(port)), timeout=3) as raw:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            context.check_hostname = False
            context.verify_mode = ssl.CERT_NONE
            with context.wrap_socket(raw) as bad:
                bad.sendall(b"cpy1 " + b"z"*32 + b"\n")
                self.assertFalse(bad.recv(1))
        with patch.object(connect, "LAN", (ipaddress.ip_network("127.0.0.0/8"),)):
            with connect.screen_connection(invite) as stream:
                frames = list(connect.screen_frames(stream, lambda: "1"))
        worker.join(4)
        if not failures.empty():
            raise failures.get()
        self.assertFalse(worker.is_alive())
        self.assertEqual(len([pts for _, _, pts, _ in frames if pts is not None]), 20)
        self.assertEqual(frames[0][:3], (320, 180, None))
        subprocess.run([shutil.which("ffmpeg"), "-v", "error", "-xerror", "-f", "h264",
                        "-i", "-", "-f", "null", "-"], timeout=8, check=True,
                       input=b"".join(frame[3] for frame in frames))
