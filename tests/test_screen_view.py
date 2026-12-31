"""Screen protocol tests without an Android device or desktop."""
import io
import socket
import struct
import threading
import unittest
from unittest.mock import patch

from companion import connect as c


def dimension(w, h):
    return struct.pack(">QI", (1 << 63) | w, h)


def packet(flags, data):
    return struct.pack(">QI", flags, len(data)) + data


CONFIG = packet(1 << 62, b"\0\0\0\1\x67")
FRAME = packet(1000, b"\0\0\1\x65")


class Reader(io.BytesIO):
    def recv(self, size):
        return self.read(min(3, size))

    def shutdown(self, how):
        pass

    def sendall(self, value):
        self.rate = value


class VideoTests(unittest.TestCase):
    def test_fragmentation_rotation_and_live_mode(self):
        stream = Reader(b"cpv1" + dimension(720, 1280) + CONFIG + FRAME
                        + dimension(1280, 720) + CONFIG + FRAME)
        choices = iter(["0", "2"])
        frames = c.screen_frames(stream, lambda: next(choices))
        self.assertIsNone(next(frames)[2])
        self.assertEqual(next(frames)[:3], (720, 1280, 1000))
        self.assertEqual(stream.rate, b"\x04")
        self.assertIsNone(next(frames)[2])
        self.assertEqual(next(frames)[:3], (1280, 720, 1000))
        self.assertEqual(stream.rate, b"\x08")
        self.assertEqual(list(frames), [])

    def test_invalid_framing(self):
        for bad in (b"PCM1", b"cpv1" + FRAME, b"cpv1" + dimension(0, 40),
                    b"cpv1" + dimension(1280, 720) + FRAME,
                    b"cpv1" + dimension(1280, 720) + struct.pack(">QI", 1, 8388609)):
            with self.assertRaises(ValueError):
                list(c.screen_frames(Reader(bad), lambda: "1"))

    def test_adaptive(self):
        rate = c.VideoRate()
        self.assertEqual(rate.sample("1", 10, 0), 4)
        for t in (1, 1.1, 1.2):
            rate.sample("1", 10 + t, t - .2)
        self.assertEqual(rate.rate, 2)
        for t in range(2, 9):
            rate.sample("1", 10 + t, t)
        self.assertEqual(rate.rate, 3)
        self.assertEqual(rate.sample("2", 19, 9), 8)
        self.assertEqual(rate.sample("0", 20, 10), 4)

    def test_pinned_invite(self):
        ctx, pin, _ = c.credentials()
        for valid in (False, True):
            received = []
            with socket.socket() as listener:
                listener.bind(("127.0.0.1", 0))
                listener.listen()
                listener.settimeout(4)
                def serve():
                    with listener.accept()[0] as raw, ctx.wrap_socket(raw, server_side=True) as peer:
                        peer.settimeout(4)
                        try:
                            received.append(peer.recv(100))
                        except (BrokenPipeError, ConnectionResetError):
                            received.append(b"")
                        if received[0]:
                            peer.sendall(b"cpv1" + dimension(720, 1280) + CONFIG + FRAME)
                            received.append(peer.recv(1))
                thread = threading.Thread(target=serve, daemon=True)
                thread.start()
                connect = socket.create_connection
                invite = "cpyv/192.168.1.1/5555/" + (pin if valid else "0"*64) + "/" + "a"*32
                with patch.object(socket, "create_connection", side_effect=lambda *a, **k: connect(listener.getsockname(), 4)):
                    if valid:
                        with c.screen_connection(invite) as stream:
                            self.assertEqual(len(list(c.screen_frames(stream, lambda: "2"))), 2)
                    else:
                        with self.assertRaises(OSError), c.screen_connection(invite):
                            self.fail()
                thread.join(5)
                self.assertEqual(received, [b"cpy1 " + b"a"*32 + b"\n", b"\x08"] if valid else [b""])

    def test_explicit_stop_is_not_a_player_failure(self):
        from unittest.mock import MagicMock
        stream = Reader(b"cpv1" + dimension(720, 1280) + CONFIG + FRAME)
        proc = MagicMock()
        proc.poll.return_value = None
        stream.settimeout = MagicMock()
        proc.returncode = 123  # ffplay handles SIGTERM with a nonzero exit.
        with patch.object(c.shutil, "which", return_value="ffplay"), \
                patch.object(c, "screen_connection", return_value=stream), \
                patch.object(c.subprocess, "Popen", return_value=proc):
            # Leave the control pipe open until the simulated sender closes.
            import os
            reader, writer = os.pipe()
            with os.fdopen(reader) as source, os.fdopen(writer, "w") as control:
                control.write("invite\n1\n")
                control.flush()
                self.assertEqual(c.view_screen(source), 0)
                proc.terminate.assert_called_once()

    def test_monitor_fit(self):
        for w, h in ((576, 1280), (1280, 576)):
            x, y = c.screen_size(w, h, "1366x768")
            self.assertLessEqual(x, 1162)
            self.assertLessEqual(y, 653)
            self.assertAlmostEqual(x / y, w / h, delta=.01)

    def test_screen_uses_system_routes(self):
        with patch.object(c, "run", side_effect=AssertionError("unexpected network probe")):
            for host in ("192.168.8.180", "100.113.185.123"):
                value = f"cpy1/{host}/12345/" + "a"*64 + "/" + "b"*32
                self.assertEqual(c.parse_invite(value, screen=True)[0], (host, 12345))
            with self.assertRaises(ValueError):
                c.parse_invite(value.replace(host, "127.0.0.1"), screen=True)
