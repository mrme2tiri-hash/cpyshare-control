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

    def test_legacy_client_never_reads_reverse_commands(self):
        client = Mock()
        client.selected_alpn_protocol.return_value = None
        relay.MediaControl(client, "tv").poll()
        client.recv.assert_not_called()

    def test_only_explicit_media_keys_and_play_requires_pause(self):
        client = Mock()
        client.selected_alpn_protocol.return_value = relay.MEDIA_PROTOCOL
        client.recv.side_effect = [b"G", b"P", b"G", b"S", b"G", b"X"]
        control = relay.MediaControl(client, "tv")
        with patch.object(relay.connect, "run") as run, patch.object(
                relay.time, "monotonic", side_effect=range(5)):
            for _ in range(5):
                control.poll()
            with self.assertRaises(ConnectionError):
                control.poll()
            self.assertEqual([call.args for call in run.call_args_list],
                             [("adb", "-s", "tv", "shell", "input", "keyevent", key)
                              for key in ("127", "126", "127")])

    def test_negotiates_controls_with_new_and_old_listeners(self):
        import socket
        import ssl
        from concurrent.futures import ThreadPoolExecutor

        tls, _, material = relay.connect.credentials()
        for protocols in ([relay.DETAIL_PROTOCOL, relay.REMOTE_PROTOCOL], [relay.REMOTE_PROTOCOL, relay.MEDIA_PROTOCOL], [relay.MEDIA_PROTOCOL], []):
            client = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            client.check_hostname = False
            client.load_verify_locations(cadata=material["cert"])
            client.set_alpn_protocols(protocols)
            with socket.socket() as listener, ThreadPoolExecutor(1) as pool:
                listener.bind(("127.0.0.1", 0))
                listener.listen()
                result = pool.submit(relay.accept, listener, tls, "test")
                with socket.create_connection(listener.getsockname(), timeout=4) as raw, client.wrap_socket(raw) as sock:
                    sock.sendall(b"cpy1 test\n")
                    with result.result(timeout=4) as peer:
                        self.assertEqual(protocols[0] if protocols else None, peer.selected_alpn_protocol())
                        peer.sendall(b"PCM1")
                        self.assertEqual(b"PCM1", relay.connect.receive(sock, 4))

    def test_details_only_send_current_source_fields_with_framed_pcm(self):
        client = Mock()
        client.selected_alpn_protocol.return_value = relay.DETAIL_PROTOCOL
        client.recv.return_value = b"?"
        report = ("package=other.app\n state=PlaybackState {state=2}\n metadata: description=Old, Person\n"
                  "package=video.app\n active=true\n state=PlaybackState {state=PLAYING(3), position=50, extras=secret}\n"
                  " metadata: size=3, description=Video, Artist, Private\n duration=12345\nuptime=7.8")
        with patch.object(relay.connect, "run", return_value=report) as query:
            controls = relay.MediaControl(client, "tv")
            try:
                controls.poll()
                controls.send_audio(b"1234")
                controls.pending.result(timeout=2)
                controls.send_audio(b"5678")
            finally:
                controls.close()
            self.assertEqual(query.call_args.args[2], "tv")
        start, frame, end = [call.args[0] for call in client.sendall.call_args_list]
        self.assertEqual(start, struct.pack("!i", 4) + b"1234")
        self.assertEqual(end, struct.pack("!i", 4) + b"5678")
        self.assertEqual(struct.unpack("!i", frame[:4])[0], 4 - len(frame))
        self.assertIn(b"Video, Artist", frame)
        self.assertIn(b"position=50", frame)
        self.assertNotIn(b"secret", frame)
        self.assertNotIn(b"Private", frame)
        self.assertNotIn(b"Old", frame)

    def test_source_controls_require_negotiation_and_preserve_order(self):
        client = Mock()
        client.selected_alpn_protocol.return_value = relay.MEDIA_PROTOCOL
        client.recv.return_value = b"p"
        with self.assertRaises(ConnectionError):
            relay.MediaControl(client, "tv").poll()
        client.selected_alpn_protocol.return_value = relay.REMOTE_PROTOCOL
        client.recv.side_effect = [b"p", b"s", b"x"]
        with patch.object(relay.connect, "run") as run, patch.object(relay.time, "monotonic", side_effect=[1, 2]):
            controls = relay.MediaControl(client, "tv")
            try:
                controls.poll()
                controls.poll()
                with self.assertRaises(ConnectionError):
                    controls.poll()
                controls.worker.shutdown()
            finally:
                controls.close()
            self.assertEqual([call.args[-1] for call in run.call_args_list], ["126", "127"])

    def test_restart_retains_one_pcm_header(self):
        client = Mock()
        client.selected_alpn_protocol.return_value = None
        def first():
            yield b"1234"
            relay.RESTART.set()
        with patch.object(relay, "capture", side_effect=[first(), [b"5678"]]):
            relay.relay(client, "tv", "scrcpy")
        self.assertEqual([c.args[0] for c in client.sendall.call_args_list],
                         [b"PCM1", b"1234", b"5678"])

    def test_disconnected_phone_releases_capture_even_during_silence(self):
        client = Mock()
        client.selected_alpn_protocol.return_value = relay.MEDIA_PROTOCOL
        client.recv.return_value = b""
        controls = relay.MediaControl(client, "tv")
        with patch.object(relay.select, "select", return_value=([], [], [])), self.assertRaises(ConnectionError):
            next(relay.frames(10, Mock(), controls.poll))

    def test_tv_duplication_is_explicit_and_version_checked(self):
        client = Mock()
        client.recv.side_effect = [bytes([4]), bytes([5]), bytes([3])]
        self.assertEqual(relay.speakers(client, "ask"), 4)
        self.assertEqual(relay.speakers(client, "ask"), 5)
        with self.assertRaises(ValueError):
            relay.speakers(client, "ask")
        with patch.object(relay.connect, "run", return_value="30"), self.assertRaises(ValueError):
            relay.check_speakers(client, "tv")
        client.sendall.assert_called_once_with(b"TV13")
        with patch.object(relay.connect, "run", return_value="33"):
            relay.check_speakers(client, "tv")
        args = relay.command("scrcpy", "tv", False, True)
        self.assertIn("--audio-dup", args)
        self.assertIn("--audio-source=playback", args)
        self.assertNotIn("--audio-source=output", args)
        self.assertIn("--no-video", args)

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

    def test_enrollment_uses_separate_secret_and_private_file(self):
        import json
        import tempfile
        from pathlib import Path
        peer = Mock()
        peer.recv.return_value = b"\x01"
        with tempfile.TemporaryDirectory() as directory, \
                patch.object(relay, "STATE", Path(directory) / "bridge.json") as state, \
                patch.object(relay.connect, "run") as run:
            relay.remember(peer, {"serial": "fixture"})
            data = json.loads(state.read_text())
            self.assertEqual(0o600, state.stat().st_mode & 0o777)
            self.assertEqual(32, len(data["secret"]))
            peer.sendall.assert_called_once_with(b"PAIR" + bytes.fromhex(data["secret"]))
            with self.assertRaises(ValueError):
                relay.remember(peer, {"serial": "other"})
            self.assertEqual(data, json.loads(state.read_text()))
            run.assert_called_once_with("systemctl", "--user", "enable", "--now", relay.UNIT)

    def test_no_saved_access_without_ack_or_service(self):
        import tempfile
        from pathlib import Path
        with tempfile.TemporaryDirectory() as directory, \
                patch.object(relay, "STATE", Path(directory) / "bridge.json") as state, \
                patch.object(relay.connect, "run", side_effect=RuntimeError("unavailable")) as run:
            peer = Mock()
            peer.recv.return_value = b"\x00"
            with self.assertRaises(ValueError):
                relay.remember(peer, {})
            run.assert_not_called()
            peer.recv.return_value = b"\x01"
            with self.assertRaises(RuntimeError):
                relay.remember(peer, {})
            self.assertFalse(state.exists())

    def test_rejects_different_tv_at_saved_address(self):
        with patch.object(relay.connect, "online", return_value={"192.168.10.2:5555"}), \
                patch.object(relay, "device_id", return_value="other"):
            with self.assertRaises(ValueError):
                relay.verify_source({"serial":"192.168.10.2:5555", "identity":"original"})

    def test_tv_handoff_uses_only_selected_device_and_no_invite_in_host_argv(self):
        with patch.object(relay.subprocess, "run", return_value=Mock(returncode=0, stdout="", stderr="")) as run:
            relay.show_tv("fixture", "cpyr/ticket")
            self.assertEqual(["adb", "-s", "fixture", "shell", "-T"], run.call_args.args[0])
            self.assertIn(".BridgeQrActivity --es invite cpyr/ticket", run.call_args.kwargs["input"])
