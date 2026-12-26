#!/usr/bin/env python3
"""Manually relay one authorized scrcpy audio source to one direct-audio receiver."""
import argparse
import contextlib
import hmac
import ipaddress
import os
from pathlib import Path
import secrets
import select
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from companion import connect


def frames(fd, process):
    """Streaming WAV. Verify the negotiated format before forwarding anything."""
    header = bytearray()
    fmt = False
    ready = False
    tail = b""
    last = time.monotonic()
    while True:
        if not select.select([fd], [], [], 0.5)[0]:
            if process.poll() is not None:
                raise RuntimeError(f"scrcpy exited ({process.returncode}). Check the TV connection and Android version.")
            if time.monotonic() - last > 12:
                raise RuntimeError("No audio from scrcpy for 12 seconds.")
            continue
        chunk = os.read(fd, 8192)
        if not chunk:
            return
        last = time.monotonic()
        if not ready:
            header.extend(chunk)
            if len(header) > 65536:
                raise ValueError("Invalid WAV header.")
            if len(header) < 12:
                continue
            if header[:4] != b"RIFF" or header[8:12] != b"WAVE":
                raise ValueError("Expected uncompressed WAV from scrcpy.")
            offset = 12
            while offset + 8 <= len(header):
                tag, size = struct.unpack_from("<4sI", header, offset)
                offset += 8
                if tag == b"data":
                    if not fmt:
                        raise ValueError("Expected 48 kHz stereo 16-bit PCM.")
                    ready = True
                    chunk = bytes(header[offset:])
                    break
                if offset + size > len(header):
                    break
                if tag == b"fmt ":
                    fmt = size >= 16 and struct.unpack_from("<HHIIHH", header, offset) == (
                        1, 2, 48000, 192000, 4, 16)
                offset += size + (size & 1)
            if not ready:
                continue
        pcm = tail + chunk
        whole = len(pcm) & ~3
        tail = pcm[whole:]
        if whole:
            yield pcm[:whole]


def relay(client, serial, executable):
    # A FIFO carries only live samples. Keep one writer open during startup
    # so the first read cannot return EOF before scrcpy opens the pipe.
    with tempfile.TemporaryDirectory(prefix="cpyshare-live-") as directory:
        fifo = Path(directory) / "audio.wav"
        os.mkfifo(fifo, 0o600)
        with contextlib.ExitStack() as stack:
            fd = os.open(fifo, os.O_RDONLY | os.O_NONBLOCK)
            stack.callback(os.close, fd)
            stack.callback(os.close, os.open(fifo, os.O_WRONLY))
            proc = subprocess.Popen([executable, "-s", serial, "--no-video", "--no-control",
                "--no-playback", "--audio-source=output", "--audio-codec=raw",
                "--record-format=wav", "--record=" + str(fifo)], stdin=subprocess.DEVNULL,
                start_new_session=True, env={**os.environ, "SDL_VIDEODRIVER": "dummy"})
            try:
                first = True
                client.settimeout(4)
                client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                for chunk in frames(fd, proc):
                    if first:
                        client.sendall(b"PCM1")
                        first = False
                        print("Sending stereo audio. Press Ctrl+C to stop.", flush=True)
                    client.sendall(chunk)
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    try:
                        proc.wait(timeout=3)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.wait()


def accept(listener, tls, secret):
    proof = ("cpy1 " + secret + "\n").encode("ascii")
    deadline = time.monotonic() + 120
    for _ in range(5):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        listener.settimeout(remaining)
        raw, _ = listener.accept()
        try:
            raw.settimeout(3)
            peer = tls.wrap_socket(raw, server_side=True)
        except OSError:
            raw.close()
            continue
        try:
            if hmac.compare_digest(connect.receive(peer, len(proof)), proof) and time.monotonic() < deadline:
                return peer
        except OSError:
            pass
        peer.close()
    raise RuntimeError("The invitation expired or too many clients failed authentication.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="exact already-authorized TV from adb devices")
    parser.add_argument("--bind", required=True, help="Linux PC's private LAN IPv4 address")
    args = parser.parse_args()
    addr = ipaddress.IPv4Address(args.bind)
    if not any(addr in ipaddress.ip_network(network) for network in
               ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")):
        parser.error("Choose the PC's private IPv4 address.")
    os.environ["PATH"] = str(Path.home() / ".local/lib/cpyshare-control/bin") + os.pathsep + os.environ["PATH"]
    executable = shutil.which("scrcpy")
    adb = shutil.which("adb")
    if not executable or not adb:
        parser.error("Install scrcpy and ADB first.")
    os.environ["ADB"] = adb
    if args.serial not in connect.online():
        parser.error("Authorize this TV in ADB first. Check adb devices.")
    sdk = connect.run(adb, "-s", args.serial, "shell", "getprop", "ro.build.version.sdk")
    if not sdk.isdecimal() or int(sdk) < 30:
        parser.error("scrcpy audio requires Android 11 (API 30) or newer.")
    if args.serial.endswith(":5555"):
        print("Warning: legacy ADB is unencrypted. Only use a private network you control.")
    tls, pin, _ = connect.credentials()
    secret = secrets.token_hex(16)
    with socket.socket() as listener:
        listener.bind((str(addr), 0))
        listener.listen(1)
        invite = f"cpy1/{addr}/{listener.getsockname()[1]}/{pin}/{secret}"
        print("Private invite for one receiver, valid for two minutes. Keep it secret.")
        print("The TV output may mute while streaming. Stop any previous capture first.")
        print(invite, flush=True)
        if shutil.which("qrencode") and sys.stdout.isatty():
            subprocess.run(["qrencode", "-t", "UTF8"], input=invite.encode("ascii"), check=False)
        peer = accept(listener, tls, secret)
    with peer:
        relay(peer, args.serial, executable)


if __name__ == "__main__":
    def end(*_):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, end)
    try:
        main()
    except KeyboardInterrupt:
        print("Stopped.")
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        sys.exit(f"Relay ended: {error}")
