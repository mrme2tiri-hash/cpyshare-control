"""Private invite validation and the pinned TLS boundary, without ADB or an audio device."""
import io
import os
import socket
import threading
import unittest
from unittest.mock import patch, MagicMock

from companion import connect as bridge


class InviteTests(unittest.TestCase):
    @patch.object(bridge, "run", side_effect=OSError)
    def test_explicit_private_ipv4_only(self, _no_route):
        for host in ("127.0.0.1", "localhost", "10.0.1", "010.0.0.1", "192.0.2.1",
                     "172.32.0.1", "169.254.0.1", "100.64.0.1", "10.0.0.256", "224.1.1.1"):
            with self.assertRaises(ValueError):
                bridge.parse_invite(f"cpy1/{host}/1234/" + "a"*64 + "/" + "b"*32)
        for port in ("65536", "80", "00001", "-1", "443"):
            with self.assertRaises(ValueError):
                bridge.parse_invite(f"cpy1/10.0.1.1/{port}/" + "a"*64 + "/" + "b"*32)

    def transfer(self, wrong_pin=False, remote=False):
        context, pin, _ = bridge.credentials()
        if remote:
            context.set_alpn_protocols(["cpyshare-media/2"])
        payload = bytes(range(256)) * 8
        secret = "5" * 32
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            listener.settimeout(4)
            received = []
            def sender():
                with listener.accept()[0] as raw, context.wrap_socket(raw, server_side=True) as peer:
                    peer.settimeout(4)
                    try:
                        received.append(peer.recv(512))
                    except (BrokenPipeError, ConnectionResetError):
                        received.append(b"")
                    if received[0]:
                        peer.sendall(b"PC")
                        peer.sendall(b"M1" + payload)
                        if remote:
                            received.append(peer.recv(1))
            worker = threading.Thread(target=sender, daemon=True)
            worker.start()
            player = MagicMock()
            player.__enter__.return_value = player
            player.stdin = io.BytesIO()
            endpoint = listener.getsockname()
            if wrong_pin:
                pin = "0" * 64
            value = f"cpy1/192.168.10.2/{endpoint[1]}/{pin}/{secret}"
            connect = socket.create_connection
            with patch.object(socket, "create_connection", side_effect=lambda *a, **k: connect(endpoint, timeout=4)), \
                    patch.object(bridge.subprocess, "Popen", return_value=player) as play:
                if wrong_pin:
                    with self.assertRaisesRegex(ValueError, "mismatch"):
                        bridge.direct_audio(value)
                    play.assert_not_called()
                else:
                    if remote:
                        read_fd, write_fd = os.pipe()
                        with os.fdopen(read_fd, "rb") as pipe, patch.object(bridge.sys, "stdin") as stdin:
                            stdin.buffer = pipe
                            os.write(write_fd, b"n")
                            os.close(write_fd)
                            bridge.direct_audio(value)
                    else:
                        bridge.direct_audio(value)
                    self.assertEqual(player.stdin.getvalue(), payload)
                    self.assertNotIn(secret, str(play.call_args))
            worker.join(timeout=5)
            if remote:
                self.assertEqual(received.pop(), b"n")
            self.assertEqual(received, [b"" if wrong_pin else f"cpy1 {secret}\n".encode()])

    def test_pin_checked_before_secret(self):
        self.transfer(True)

    def test_decrypts_pcm_only(self):
        self.transfer()


    def test_negotiated_media_command(self):
        self.transfer(remote=True)
