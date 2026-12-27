#!/usr/bin/env python3
"""Manually relay one authorized scrcpy audio source to one direct-audio receiver."""
import argparse
import base64
import json
import threading
import contextlib
from concurrent.futures import ThreadPoolExecutor
import hmac
import ipaddress
import os
import re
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


RESTART = threading.Event()
STOP = threading.Event()
MEDIA_PROTOCOL = "cpyshare-media/1"
REMOTE_PROTOCOL = "cpyshare-media/2"
DETAIL_PROTOCOL = "cpyshare-media/3"
MEDIA_KEYS = {b"p": "126", b"s": "127", b"b": "88", b"n": "87", b"r": "89", b"f": "90"}


def media_key(serial, play=False):
    with contextlib.suppress(OSError, RuntimeError, subprocess.SubprocessError):
        connect.run("adb", "-s", serial, "shell", "input", "keyevent", "126" if play else "127", timeout=2)


def media_details(serial):
    """Send only the current player fields. The full report may include private history and extras."""
    try:
        report = connect.run("adb", "-s", serial, "shell",
                             "dumpsys -t 3 media_session; echo uptime=$(cut -d' ' -f1 /proc/uptime)", timeout=4)
    except (OSError, RuntimeError, subprocess.SubprocessError, UnicodeError):
        return b'{"error":"bridge"}'
    if "Permission Denial" in report or "Permission denied" in report:
        return b'{"dump":"Permission Denial"}'
    best, priority = [], -1
    for section in re.split(r"(?m)^[ \t]*package(?:Name)?=", report)[1:]:
        package = re.match(r"[\w.]+", section)
        if not package or package[0] == "local.tablet.companion" or "active=false" in section:
            continue
        fields = ["package=" + package[0][:256]]
        rank = -1
        for line in section.splitlines():
            line = line.strip()
            if line.startswith("state=PlaybackState"):
                values = {}
                for key, value in re.findall(r"\b(state|position|updated|speed)=(?:[A-Z_]+\()?(-?[0-9.]+)", line):
                    values.setdefault(key, value[:24])
                fields.append("state=PlaybackState " + ", ".join(k + "=" + v for k, v in values.items()))
                rank = {"3": 4, "6": 3, "2": 2}.get(values.get("state"), 1)
            elif line.startswith("metadata:") and "description=" in line:
                details = line.split("description=", 1)[1].split(", ", 2)
                fields.append("metadata: description=" + ", ".join(details[:2])[:512])
                rank = max(0, rank)
            elif re.fullmatch(r"duration=-?[0-9]+", line):
                fields.append(line[:32])
        if rank > priority:
            priority, best = rank, fields
    clock = re.search(r"(?m)^uptime=([0-9.]+)$", report)
    if clock:
        best.append(clock[0])
    data = json.dumps({"dump": "\n".join(best)}).encode()
    return data if len(data) <= 49152 else b'{"error":"bridge"}'


class MediaControl:
    """Only negotiated, authenticated clients can control this source."""

    def __init__(self, client, serial):
        self.client = client
        self.serial = serial
        protocol = client.selected_alpn_protocol()
        self.details = protocol == DETAIL_PROTOCOL
        self.remote = self.details or protocol == REMOTE_PROTOCOL
        self.reader = ThreadPoolExecutor(max_workers=1, thread_name_prefix="media-info") if self.details else None
        self.pending = None
        self.next_read = 0
        self.refresh = False
        self.enabled = self.remote or protocol == MEDIA_PROTOCOL
        self.paused = False
        self.next_key = 0
        self.worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix="source-media") if self.remote else None
        self.capacity = threading.BoundedSemaphore(2)

    def close(self):
        if self.reader:
            self.reader.shutdown(wait=False, cancel_futures=True)
        if self.worker:
            self.worker.shutdown(cancel_futures=True)

    def dispatch(self, code):
        try:
            with contextlib.suppress(OSError, RuntimeError, subprocess.SubprocessError):
                connect.run("adb", "-s", self.serial, "shell", "input", "keyevent", code, timeout=2)
        finally:
            self.capacity.release()

    def send_audio(self, chunk):
        if not self.details:
            self.client.sendall(chunk)
            return
        now = time.monotonic()
        if self.pending is not None and self.pending.done():
            data = self.pending.result()
            self.client.sendall(struct.pack("!i", -len(data)) + data)
            self.pending = None
        if self.pending is None and (now >= self.next_read or self.refresh and now >= self.next_read - 2.5):
            self.pending = self.reader.submit(media_details, self.serial)
            self.next_read = now + 3
            self.refresh = False
        self.client.sendall(struct.pack("!i", len(chunk)) + chunk)

    def poll(self):
        if not self.enabled or not (self.client.pending() or select.select([self.client], [], [], 0)[0]):
            return
        command = self.client.recv(1)
        if self.details and command == b"?":
            self.refresh = True
            return
        if self.remote and command in MEDIA_KEYS:
            now = time.monotonic()
            # Keep slow ADB commands off the PCM forwarding loop.
            if now >= self.next_key and self.capacity.acquire(blocking=False):
                self.next_key = now + 0.1
                if command in (b"p", b"s"):
                    self.paused = False
                self.worker.submit(self.dispatch, MEDIA_KEYS[command])
            return
        if command not in (b"P", b"S", b"G"):
            raise ConnectionError("Listener disconnected.")
        now = time.monotonic()
        if now < self.next_key:
            return
        if command == b"G" and not self.paused:
            return
        self.next_key = now + 0.1
        self.paused = command == b"P"
        media_key(self.serial, command == b"G")


def frames(fd, process, idle=None):
    """Streaming WAV. Verify the negotiated format before forwarding anything."""
    header = bytearray()
    fmt = False
    ready = False
    tail = b""
    last = time.monotonic()
    while not RESTART.is_set():
        if not select.select([fd], [], [], 0.25)[0]:
            # Stop listening for TV audio immediately on a closed phone connection,
            # even if a paused video has stopped producing PCM.
            if idle is not None:
                idle()
            if process.poll() is not None:
                raise RuntimeError(f"scrcpy exited ({process.returncode}). Check the sharing device connection and Android version.")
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


def command(executable, serial, speakers, duplicate=False):
    return [executable, "-s", serial, "--no-video", "--no-control",
            *(["--audio-source=playback", "--audio-dup"] if duplicate else ["--audio-source=output"]),
            "--audio-codec=raw", "--require-audio",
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


def relay(client, serial, executable, also_pc=False, duplicate=False):
    with contextlib.closing(MediaControl(client, serial)) as controls:
        forward(client, serial, executable, also_pc, duplicate, controls)


def forward(client, serial, executable, also_pc, duplicate, controls):
    first = True
    while True:
        RESTART.clear()
        for chunk in capture(executable, serial, also_pc, duplicate, controls.poll):
            if first:
                client.settimeout(4)
                client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                client.sendall(b"PCM1")
                first = False
                print("Sending stereo audio.", flush=True)
            controls.poll()
            controls.send_audio(chunk)
        if not RESTART.is_set():
            return
        print("Playing after bridge restart.", flush=True)


def capture(executable, serial, also_pc, duplicate, idle):
    # A FIFO carries only live samples. Keep one writer open during startup
    # so the first read cannot return EOF before scrcpy opens the pipe.
    with tempfile.TemporaryDirectory(prefix="cpyshare-live-") as directory:
        fifo = Path(directory) / "audio.wav"
        os.mkfifo(fifo, 0o600)
        with contextlib.ExitStack() as stack:
            fd = os.open(fifo, os.O_RDONLY | os.O_NONBLOCK)
            stack.callback(os.close, fd)
            stack.callback(os.close, os.open(fifo, os.O_WRONLY))
            proc = subprocess.Popen(command(executable, serial, also_pc, duplicate) +
                ["--record-format=wav", "--record=" + str(fifo)], stdin=subprocess.DEVNULL,
                stdout=sys.stderr, start_new_session=True,
                env=os.environ if also_pc else {**os.environ, "SDL_VIDEODRIVER": "dummy"})
            try:
                yield from frames(fd, proc, idle)
            finally:
                stop(proc)


def accept(listener, tls, secret):
    tls.set_alpn_protocols([DETAIL_PROTOCOL, REMOTE_PROTOCOL, MEDIA_PROTOCOL])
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
    if choice[0] not in (0, 1, 4, 5):
        raise ValueError("Invalid speaker selection.")
    return choice[0]


def check_speakers(peer, serial):
    sdk = connect.run("adb", "-s", serial, "shell", "getprop", "ro.build.version.sdk")
    if not sdk.isdecimal() or int(sdk) < 33:
        peer.sendall(b"TV13")
        raise ValueError("Keeping speakers on requires Android 13+ on the sharing device. Try Android capture.")


STATE = Path.home() / ".config/cpyshare-control/bridge.json"
UNIT = "cpyshare-bridge.service"


def device_id(serial):
    identity = connect.digest("bridge", connect.identity(serial))
    if not identity:
        raise ValueError("This device has no stable identity. Use a one-time bridge.")
    return identity


def verify_source(config):
    serial = config["serial"]
    if serial not in connect.online() and serial.endswith(":5555") and private(serial[:-5]):
        connect.run("adb", "connect", serial, timeout=4)
    if serial not in connect.online() or device_id(serial) != config["identity"]:
        raise ValueError("Wake and authorize the saved sharing device. Check its address.")


def remember(peer, config):
    # A QR is only an enrollment ticket. The durable secret travels inside TLS.
    token = secrets.token_bytes(16)
    peer.sendall(b"PAIR" + token)
    peer.settimeout(8)
    if connect.receive(peer, 1) != b"\x01":
        raise ValueError("The listener did not save the bridge.")
    STATE.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=STATE.parent, mode="w") as out:
        json.dump(dict(config, secret=token.hex()), out)
        out.flush()
        try:
            os.link(out.name, STATE)
        except FileExistsError:
            raise ValueError("Forget the existing bridge before pairing another listening device.")
    try:
        connect.run("systemctl", "--user", "enable", "--now", UNIT)
    except Exception:
        STATE.unlink(missing_ok=True)
        raise


def saved_server(executable):
    config = json.loads(STATE.read_text())
    tls, _, _ = connect.credentials(config)
    if not private(config["address"]):
        raise ValueError("Invalid saved LAN address.")
    with socket.socket() as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind((config["address"], config["port"]))
        listener.listen(2)
        while STATE.exists():
            try:
                with accept(listener, tls, config["secret"]) as peer:
                    action = connect.receive(peer, 1)
                    if action == b"\x02":
                        STATE.unlink(missing_ok=True)
                        peer.sendall(b"OK")
                        return
                    if action[0] not in (0, 1, 4, 5):
                        continue
                    verify_source(config)
                    duplicate = bool(action[0] & 4)
                    if duplicate:
                        check_speakers(peer, config["serial"])
                    relay(peer, config["serial"], executable, bool(action[0] & 1), duplicate)
            except (OSError, ValueError, RuntimeError, subprocess.SubprocessError):
                continue


def show_tv(serial, invite):
    # Keep one-time invites out of host process arguments and journals.
    command = "am start -n local.tablet.companion/.BridgeQrActivity --es invite " + invite
    try:
        result = subprocess.run(["adb", "-s", serial, "shell", "-T"], input=command+"\n",
                                timeout=6, capture_output=True, text=True)
        if result.returncode or "Error" in result.stdout + result.stderr:
            raise RuntimeError()
    except (OSError, RuntimeError, subprocess.SubprocessError):
        print("Sharing device unavailable. Update the companion or use the PC invite.", flush=True)


def watch_window():
    while True:
        action = os.read(0, 1)
        if action != b"R":
            if action == b"S":
                STOP.set()
            break
        RESTART.set()
    os.kill(os.getpid(), signal.SIGTERM)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="exact already-authorized sharing device from adb devices")
    parser.add_argument("--bind", help="Linux PC's private LAN IPv4 address")
    parser.add_argument("--route", choices=["ask", "phone", "both", "pc"], default="phone")
    parser.add_argument("--duplicate", action="store_true", help="Keep source speakers on (Android 13+, fixed routes)")
    parser.add_argument("--gui", action="store_true")
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--remember", action="store_true")
    parser.add_argument("--show-tv", action="store_true")
    parser.add_argument("--serve", action="store_true")
    parser.add_argument("--forget", action="store_true")
    args = parser.parse_args()
    os.environ["PATH"] = str(Path.home() / ".local/lib/cpyshare-control/bin") + os.pathsep + os.environ["PATH"]
    if args.forget:
        connect.run("systemctl", "--user", "disable", "--now", UNIT, timeout=12)
        STATE.unlink(missing_ok=True)
        return
    if args.serve:
        os.environ["ADB"] = shutil.which("adb") or "adb"
        saved_server(shutil.which("scrcpy") or "scrcpy")
        return
    if args.list:
        addresses = []
        with contextlib.suppress(OSError, RuntimeError, subprocess.SubprocessError, ValueError):
            interfaces = json.loads(connect.run("ip", "-j", "-4", "addr", "show", "up"))
            addresses = [a["local"] for i in interfaces for a in i["addr_info"] if private(a["local"])]
        devices = []
        with contextlib.suppress(OSError, RuntimeError, subprocess.SubprocessError):
            devices = sorted(connect.online())
        print(json.dumps({"devices": devices, "addresses": addresses,
                          "saved": json.loads(STATE.read_text())["serial"] if STATE.exists() else None}))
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
        raise ValueError("Authorize this sharing device in ADB first. Check adb devices.")
    sdk = connect.run(adb, "-s", args.serial, "shell", "getprop", "ro.build.version.sdk")
    if not sdk.isdecimal() or int(sdk) < 30:
        raise ValueError("scrcpy audio requires Android 11 (API 30) or newer.")
    if args.duplicate and (args.route == "ask" or int(sdk) < 33):
        raise ValueError("Sharing device speakers require a fixed route and Android 13+ on the source.")
    if args.serial.endswith(":5555"):
        print("Warning: legacy ADB is unencrypted. Only use a private network you control.")
    if args.route == "pc":
        while True:
            RESTART.clear()
            proc = subprocess.Popen(command(executable, args.serial, True, args.duplicate),
                                    stdin=subprocess.DEVNULL, stdout=sys.stderr)
            try:
                print("Playing on PC speakers.", flush=True)
                while proc.poll() is None and not RESTART.wait(0.25):
                    pass
                if not RESTART.is_set():
                    if proc.returncode:
                        raise RuntimeError("scrcpy exited. Check the source and PC audio.")
                    return
            finally:
                stop(proc)
                if STOP.is_set():
                    media_key(args.serial)
    if args.remember and (args.route != "ask" or STATE.exists()):
        raise ValueError("Choose Let Android choose speakers and forget any previous bridge.")
    identity = device_id(args.serial) if args.remember else None
    tls, pin, material = connect.credentials()
    secret = secrets.token_hex(16)
    with socket.socket() as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind((str(addr), 0))
        listener.listen(1)
        port = listener.getsockname()[1]
        prefix = "cpyr" if args.remember else "cpyb" if args.route == "ask" else "cpy1"
        invite = f"{prefix}/{addr}/{listener.getsockname()[1]}/{pin}/{secret}"
        print("Private invite for one receiver, valid for two minutes. Keep it secret.")
        print("The sharing device output may mute while streaming. Stop any previous capture first.")
        print(invite, flush=True)
        if args.gui and shutil.which("qrencode"):
            with contextlib.suppress(OSError, subprocess.SubprocessError):
                png = subprocess.check_output(["qrencode", "-t", "PNG", "-s", "4", "-o", "-"],
                                              input=invite.encode(), timeout=3)
                print("QR " + base64.b64encode(png).decode(), flush=True)
        if shutil.which("qrencode") and sys.stdout.isatty():
            subprocess.run(["qrencode", "-t", "UTF8"], input=invite.encode("ascii"), check=False)
        if args.show_tv:
            show_tv(args.serial, invite)
        peer = accept(listener, tls, secret)
    with peer:
        choice = speakers(peer, args.route)
        local = bool(choice & 1)
        duplicate = args.duplicate or bool(choice & 4)
        if duplicate:
            check_speakers(peer, args.serial)
        if args.remember:
            remember(peer, dict(material, address=addr, port=port, serial=args.serial, identity=identity))
        print("Playing on Android + PC." if local else "Playing on Android.", flush=True)
        try:
            relay(peer, args.serial, executable, local, duplicate)
        finally:
            if STOP.is_set():
                media_key(args.serial)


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
