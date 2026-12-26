#!/usr/bin/env python3
"""Manually relay one authorized scrcpy audio source to one direct-audio receiver."""
import argparse
import base64
import json
import threading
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

if Path(__file__).name == "cpyshare-bridge":
    import runpy
    from types import SimpleNamespace
    connect = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("cpyshare-companion"))))
else:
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


def command(executable, serial, speakers):
    return [executable, "-s", serial, "--no-video", "--no-control",
            "--audio-source=output", "--audio-codec=raw", "--require-audio",
            "--window-title=cpyshare PC audio bridge",
            "--audio-buffer=150" if speakers else "--no-playback"]


def stop(proc):
    if proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def relay(client, serial, executable, also_pc=False):
    # A FIFO carries only live samples. Keep one writer open during startup
    # so the first read cannot return EOF before scrcpy opens the pipe.
    with tempfile.TemporaryDirectory(prefix="cpyshare-live-") as directory:
        fifo = Path(directory) / "audio.wav"
        os.mkfifo(fifo, 0o600)
        with contextlib.ExitStack() as stack:
            fd = os.open(fifo, os.O_RDONLY | os.O_NONBLOCK)
            stack.callback(os.close, fd)
            stack.callback(os.close, os.open(fifo, os.O_WRONLY))
            proc = subprocess.Popen(command(executable, serial, also_pc) +
                ["--record-format=wav", "--record=" + str(fifo)], stdin=subprocess.DEVNULL,
                stdout=sys.stderr, start_new_session=True,
                env=os.environ if also_pc else {**os.environ, "SDL_VIDEODRIVER": "dummy"})
            try:
                first = True
                client.settimeout(4)
                client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                for chunk in frames(fd, proc):
                    if first:
                        client.sendall(b"PCM1")
                        first = False
                        print("Sending stereo audio.", flush=True)
                    client.sendall(chunk)
            finally:
                stop(proc)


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


def private(value):
    addr = ipaddress.IPv4Address(value)
    return any(addr in ipaddress.ip_network(net) for net in
               ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"))


def speakers(peer, route):
    if route != "ask":
        return route == "both"
    choice = connect.receive(peer, 1)
    if choice not in (bytes([0]), bytes([1])):
        raise ValueError("Invalid speaker selection.")
    return bool(choice[0])


def watch_window():
    os.read(0, 1)
    os.kill(os.getpid(), signal.SIGTERM)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="exact already-authorized TV from adb devices")
    parser.add_argument("--bind", help="Linux PC's private LAN IPv4 address")
    parser.add_argument("--route", choices=["ask", "phone", "both", "pc"], default="phone")
    parser.add_argument("--gui", action="store_true")
    parser.add_argument("--list", action="store_true")
    args = parser.parse_args()
    os.environ["PATH"] = str(Path.home() / ".local/lib/cpyshare-control/bin") + os.pathsep + os.environ["PATH"]
    if args.list:
        addresses = []
        with contextlib.suppress(OSError, RuntimeError, subprocess.SubprocessError, ValueError):
            interfaces = json.loads(connect.run("ip", "-j", "-4", "addr", "show", "up"))
            addresses = [a["local"] for i in interfaces for a in i["addr_info"] if private(a["local"])]
        print(json.dumps({"devices": sorted(connect.online()), "addresses": addresses}))
        return
    if args.gui:
        threading.Thread(target=watch_window, daemon=True).start()
    addr = args.bind
    if args.route != "pc" and (not addr or not private(addr)):
        raise ValueError("Choose the PC's private IPv4 address.")
    executable = shutil.which("scrcpy")
    adb = shutil.which("adb")
    if not executable or not adb:
        raise ValueError("Install scrcpy and ADB first.")
    os.environ["ADB"] = adb
    if args.serial not in connect.online():
        raise ValueError("Authorize this TV in ADB first. Check adb devices.")
    sdk = connect.run(adb, "-s", args.serial, "shell", "getprop", "ro.build.version.sdk")
    if not sdk.isdecimal() or int(sdk) < 30:
        raise ValueError("scrcpy audio requires Android 11 (API 30) or newer.")
    if args.serial.endswith(":5555"):
        print("Warning: legacy ADB is unencrypted. Only use a private network you control.")
    if args.route == "pc":
        proc = subprocess.Popen(command(executable, args.serial, True),
                                stdin=subprocess.DEVNULL, stdout=sys.stderr)
        try:
            print("Playing on PC speakers.", flush=True)
            if proc.wait():
                raise RuntimeError("scrcpy exited. Check the source and PC audio.")
        finally:
            stop(proc)
        return
    tls, pin, _ = connect.credentials()
    secret = secrets.token_hex(16)
    with socket.socket() as listener:
        listener.bind((str(addr), 0))
        listener.listen(1)
        prefix = "cpyb" if args.route == "ask" else "cpy1"
        invite = f"{prefix}/{addr}/{listener.getsockname()[1]}/{pin}/{secret}"
        print("Private invite for one receiver, valid for two minutes. Keep it secret.")
        print("The TV output may mute while streaming. Stop any previous capture first.")
        print(invite, flush=True)
        if args.gui and shutil.which("qrencode"):
            with contextlib.suppress(OSError, subprocess.SubprocessError):
                png = subprocess.check_output(["qrencode", "-t", "PNG", "-s", "4", "-o", "-"],
                                              input=invite.encode(), timeout=3)
                print("QR " + base64.b64encode(png).decode(), flush=True)
        if shutil.which("qrencode") and sys.stdout.isatty():
            subprocess.run(["qrencode", "-t", "UTF8"], input=invite.encode("ascii"), check=False)
        peer = accept(listener, tls, secret)
    with peer:
        local = speakers(peer, args.route)
        print("Playing on Android + PC." if local else "Playing on Android.", flush=True)
        relay(peer, args.serial, executable, local)


if __name__ == "__main__":
    def end(*_):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, end)
    try:
        main()
    except KeyboardInterrupt:
        print("Stopped.")
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        print(f"Error {error}", flush=True)
        sys.exit(1)
