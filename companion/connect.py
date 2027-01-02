#!/usr/bin/env python3
"""Prefer USB and follow one verified device over authorized ADB transports."""
import contextlib
from dataclasses import dataclass
import fcntl
import hashlib
import hmac
import io
import ipaddress
import errno
import json
import math
import os
from pathlib import Path
import re
import secrets
import select
import shutil
import signal
import socket
import socketserver
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zipfile

CONTROLS = frozenset(
    {"status", "recover", "power", "stay.on", "stay.off", "share.override", "share.install", "webcam.install", "preset.latency", "preset.quality",
     "camera.front", "camera.back", "rotate.0", "rotate.90", "rotate.180", "rotate.270"}
    | {f"{control}.{value}" for control in
       ("mirror", "screen", "cursor", "fullscreen", "borderless", "video", "playback", "duplicate",
        "floor", "mic", "webcam", "flip", "reflect", "preview", "share") for value in ("on", "off")}
)
VIDEO_FIELDS = r"[0-9]{1,5},[0-9]{1,3},[0-9]{1,8}[KkMm]?"
AUDIO_FIELDS = r"[0-9]{1,8}[KkMm]?,[0-9]{1,4}"
# The combined command remains available to earlier companions.
CUSTOM = re.compile(rf"sound[.]{AUDIO_FIELDS}|picture[.]{VIDEO_FIELDS}|stream[.]{VIDEO_FIELDS},{AUDIO_FIELDS}")
RECONNECT_LIMIT = 120
CPYSHARE_CONTROL = Path.home() / ".local/bin/cpyshare-control"
PACKAGE = "local.tablet.companion"
COMPONENT = PACKAGE + "/.MainActivity"
APK = Path.home() / ".local/share/cpyshare-control/cpyshare-companion.apk"
SERVER = Path.home() / ".local/lib/cpyshare-control/audio-share/as-cmd"
LINK_UNIT = "cpyshare-companion.service"
AUDIO_UNIT = "cpyshare-audio-share.service"
LINK_STATE = Path(os.environ.get("XDG_RUNTIME_DIR", "/run/user/" + str(os.getuid()))) / "cpyshare-control-companion/link.json"
START_ENV = LINK_STATE.parent.parent / "cpyshare-control-pair.env"
TRANSIENT = (OSError, RuntimeError, subprocess.SubprocessError)
AUDIO = ("127.0.0.1", 65530)
# mkckr0/audio-share v0.3.4 protocol. Commands are little-endian uint32.
GET, PLAY, HEARTBEAT = (struct.pack("<I", i) for i in (1, 2, 3))
PCM = bytes.fromhex("080310021880f702")  # S16LE, stereo, 48000 Hz


def run(*args, timeout=6):
    result = subprocess.run(args, timeout=timeout, capture_output=True, text=True)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or "Command failed on PC")
    return result.stdout.strip()


def profile(expected=None, *, target=None, bound=False):
    data = json.loads((Path.home() / ".config/cpyshare-control/devices.json").read_text())
    selected = expected if bound else data["active_device"]
    if expected is not None and selected != expected:
        raise RuntimeError("The selected profile changed. Reopen Pairing.")
    if target is not None and not any(p["id"] == target for p in data["devices"]):
        raise RuntimeError("The target profile was removed.")
    device = next((p for p in data["devices"] if p["id"] == selected), None)
    if not device or not re.fullmatch(r"[a-zA-Z0-9_-]+", selected):
        raise RuntimeError("Select the device in cpyshare control first.")
    usb = device["settings"].get("USB", "")
    if usb and (not re.fullmatch(r"[a-zA-Z0-9_.-]+", usb) or usb == "unknown"):
        raise RuntimeError("Check the USB serial in the selected profile.")
    return selected, usb, device["settings"]


def online():
    return {parts[0] for line in run("adb", "devices").splitlines()
            if len(parts := line.split()) >= 2 and parts[1] == "device"}


def physical_usb(serial):
    if not serial or ":" in serial or "_adb-tls-" in serial:
        return False
    with contextlib.suppress(*TRANSIENT):
        if run("adb", "-s", serial, "get-devpath").startswith("usb:"):
            return True
    with contextlib.suppress(*TRANSIENT):
        return run("adb", "-d", "get-serialno") == serial
    return False


SHARED = ipaddress.ip_network("100.64.0.0/10")
LAN = tuple(map(ipaddress.ip_network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))


def private_address(address, *, local=False):
    if any(address in net for net in LAN):
        return True
    if address not in SHARED:
        return False
    # Tailscale shares an address range with mobile carriers. Require a tunnel.
    try:
        if local:
            links = json.loads(run("ip", "-j", "-4", "addr", "show", "up", timeout=2))
            devices = {link["ifname"] for link in links for ip in link["addr_info"]
                       if ip["local"] == str(address)}
        else:
            route = json.loads(run("ip", "-j", "-4", "route", "get", str(address), timeout=2))
            devices = {route[0]["dev"]}
        for device in devices:
            link = json.loads(run("ip", "-j", "-d", "link", "show", "dev", device, timeout=2))[0]
            if link.get("linkinfo", {}).get("info_kind") in ("tun", "wireguard"):
                return True
    except (ValueError, KeyError, TypeError, IndexError, *TRANSIENT):
        pass
    return False


def wireless(settings, *, derive=True):
    # Same preference order as the mirror. Only explicit IPv4 endpoints and
    # their derived legacy ports can be tried. Never discover other devices.
    saved, legacy = [], []
    for key in ("LAST_WIFI", "WIFI", "WIRELESS_ADDR", "LAST_CONNECT", "LEGACY_ADDR"):
        host, _, port = settings.get(key, "").partition(":")
        try:
            ip = ipaddress.IPv4Address(host)
        except ValueError:
            continue
        if ip in SHARED:
            if not private_address(ip):
                continue
        elif not ip.is_private or ip.is_loopback or ip.is_unspecified or ip.is_reserved or ip.is_link_local:
            continue
        if port.isascii() and port.isdecimal() and len(port) <= 5 and 0 < int(port) < 65536:
            saved.append(f"{ip}:{int(port)}")
            if derive and ip not in SHARED:
                legacy.append(f"{ip}:5555")
    return list(dict.fromkeys(saved + legacy))


def preferred_wireless(settings, *, derive=True):
    # Keep the saved order within each group. A recent legacy connection
    # should not displace Wireless debugging when the cable is unplugged.
    return sorted(wireless(settings, derive=derive), key=lambda addr: addr.endswith(":5555"))


def identity(serial):
    return adb_identity(("adb", "-s", serial))


def adb_identity(adb):
    # Only compare in memory. An address or APK alone is not device identity.
    for command, pattern in [(("settings", "get", "secure", "android_id"), r"[0-9a-fA-F]{16}"),
                             (("getprop", "ro.serialno"), r"[a-zA-Z0-9_.-]{5,}")]:
        with contextlib.suppress(RuntimeError, subprocess.SubprocessError):
            value = run(*adb, "shell", *command, timeout=3)
            if re.fullmatch(pattern, value) and value.lower() not in ("unknown", "null", "0123456789abcdef") and value.strip("0"):
                return command[0], value
    return None


def digest(device, value):
    if not value:
        return ""
    return hashlib.sha256(json.dumps([device, value]).encode()).hexdigest()


def cable(device, usb, saved_id, available):
    if usb:
        return usb if usb in available and physical_usb(usb) else ""
    # A wireless-only profile can pick up a cable later. Only follow the
    # identity previously approved for that profile, never just the first USB.
    if saved_id:
        for serial in available:
            if physical_usb(serial) and digest(device, identity(serial)) == saved_id:
                return serial
    return ""


def property_value(endpoint, key):
    with contextlib.suppress(*TRANSIENT):
        return run("adb", "-s", endpoint, "shell", "getprop", key, timeout=3)
    return ""


def route_name(endpoint):
    if ":" not in endpoint:
        return "USB"
    if endpoint.endswith(":5555"):
        return "Legacy 5555"
    # A high port alone does not establish that ADB uses TLS.
    if property_value(endpoint, "service.adb.tls.port") != endpoint.rsplit(":", 1)[1]:
        return "Unverified Wi-Fi"
    return "Wi-Fi"


@dataclass(frozen=True)
class Target:
    device: str
    usb: str
    endpoint: str
    device_id: str
    transport: str
    first: bool = False

    @property
    def key(self):
        # A click approves this exact profile, Android identity and transport.
        return digest(self.device, [self.usb, self.endpoint, self.device_id, self.transport])

    @property
    def needs_confirmation(self):
        return self.first or self.transport in ("Legacy 5555", "Unverified Wi-Fi")


def select_target(expected=None):
    device, usb, settings = profile(expected)
    known = settings.get("COMPANION_ID", "")
    available = online()
    wired = cable(device, usb, known, available)
    if wired:
        match = digest(device, identity(wired))
        if known and known != match:
            raise RuntimeError("USB identity changed. Check the selected device.")
        return Target(device, usb, wired, match, "USB")

    # Setup never probes the LAN or authorizes ADB. Only consider connected
    # endpoints for this profile, with modern wireless debugging before 5555.
    addresses = preferred_wireless(settings, derive=bool(known or usb))
    mismatch = False
    fallback = None
    for endpoint in addresses:
        if endpoint not in available:
            continue
        match = digest(device, identity(endpoint))
        if not match or (known and known != match):
            mismatch = True
            continue
        if usb and not known:
            reported = property_value(endpoint, "ro.serialno")
            if reported.lower() in ("", "unknown", "null"):
                reported = property_value(endpoint, "ro.boot.serialno")
            if reported != usb:
                mismatch = True
                continue
        mode = route_name(endpoint)
        target = Target(device, usb, endpoint, match, mode, first=not (usb or known))
        if mode == "Wi-Fi":
            return target
        fallback = fallback or target
    if fallback:
        return fallback
    if mismatch:
        raise RuntimeError("Cannot verify the selected device. Check its address or reconnect it by USB.")
    raise RuntimeError("Authorize USB or connect a saved wireless address in Preferences → Device settings → Profile.")


LEASE_DIR = Path.home() / ".config/cpyshare-control/leases"
MAX_MINUTES = 7 * 24 * 60
FOREVER = 2147483647  # i32::MAX on the desktop
UNTIL_REVOKED = 253402300799


def lease_file(device):
    if not re.fullmatch(r"[a-zA-Z0-9_-]+", device):
        raise ValueError("Invalid device profile.")
    return LEASE_DIR / (device + ".json")


def load_lease(device):
    path = lease_file(device)
    try:
        if path.is_symlink() or path.stat().st_mode & 0o077:
            return None
        data = json.loads(path.read_text())
        if (data["device"] == device and data["issued"] <= time.time() < data["expires"]
                and (data["expires"] == UNTIL_REVOKED or 0 < data["expires"] - data["issued"] <= MAX_MINUTES * 60)
                and 35000 <= data["port"] < 55000 and data["identity"]
                and re.fullmatch("[0-9a-f]{64}", data["proof"])
                and data["cert"] and data["key"]):
            return data
    except (OSError, ValueError, KeyError, TypeError):
        pass
    return None


def eligible(target):
    return bool(target.device_id and target.transport in ("USB", "Wi-Fi", "Legacy 5555", "Unverified Wi-Fi"))


# Release digests verified with apksigner. Installed devices must still match
# the desktop bundle byte for byte. Only lease continuity uses signer identity.
RELEASE_KEY = "422c3fd1a7bdac9240e03f8f65a475c7b14cf8d9b1f23b741056f7ab7c8fbab7"
RELEASE_APKS = {
    "1ef63adbe1767019d822d7f6b713642b4fac3b1a88dc15ef58edad263855de1c",
    "b37bf63a89a48128d02c8da9fee269d8c65a25c5aa0e27b4a3586e4c3a78e119",
    "88024c1a27492f352ad866a072ce11fb38a0325ada7fb00a4bd3aaf183b7f40c",
    "d44ff3a61c54cf3b31d91a9ad9481ab84d14527994317a0e6b71aa73a1ab7119",
    "0ca66d652a87f0ac792a52fe52201308101d43deded54aaff0dc267d37e3c5a2",
    "e8231d167c73762e247dbabba177193630597b752952b89b1d729011061714cb",
    "1c08d668729634d35434b154ae32535e24bc5e0ab022faaad913cd233614efeb",
    "17ff35af0860ddcc27dafbdcc2dd678867e95e8e4180df812675aef4dc4f4589",
    "ab132377870732882c4957665bf62e10357178351839fddd67df7e91158bbc04",
    "06c210ab5ec69a25cbb505c2b9a479c889c7e78e93465e22046b8a26cf71b43c",
    "74265f447cb0243692cfd369a829232321d5f0e0d99075f6c7d73aed52687662",
    "b801f8349827e041f603fc3d4964fc069474b0fcb5ef6ceb645bb0d6a9cc0644",
    "3c314eb451104eb0a98a930c717fcae3d8e3700c4bc068ab607ad157b6abaea6",
    "d320d1752c566bdf429fbabb86cf4cd795070fafc7717812e26a43e4d16a6454",
    "bfb2ab3118d0298704ef1fafe877c42b7c9ed0b8e1097ddf0a23dc218fa1c20f",
    "d1d225594e22a74ed639b8e0efb50a2d57c865f3865b83983186ef1b130a4647",
    "61df089fbc00ced796b02e4b4916ceb84bc87f0819e626a70ff3ee30200ac4e1",
    "d9201ca7e90c94adbf61fbf90225b1746b2ed37fa808a29ba207cda91bb32815",
    "18bb77cdd93d3a90e446e8f9d45ab7a1fce8e03faf2e2786e3213184a04d8637",
    "52373777f49801a8e9abfb63f446696bd3f47f4faa53106019abf90c9c317c93",
    "1e8f50d60e8b49d6ba128517d81eeda3454d216f9e8b6413a7b8226e4dcc9423",
    "d346141d9f8713d953e7d7d44bd7f8017181e45bebbc4ce46e9da65a31ed0c3c",
    "5b8c0617f602231671bc7f84d71559bcb75e2c8d68163ced9cffb2f6e45aea96",
    "66759df74f11870deb198be9dd57fd6182d557aaf79b7488d304730a5ecbc9e7",
    "ba677211e73170b6ed4a3bbb136cdcd9ccfad67f16ef4591ca2f93dd7e3ddbe2",
    "6ce3e50197cbe69f633cd93e6b1758eade051691c092fd014471d9e166474908",
    "0108275918268b3c86b0ebe3ce3906cfa970ea1ed7e8515ad135722c92d2e259",
    "bf5502801385f8e43dfdb8147ba21e7edffff8ceefc41fa754cdc046af375e2b",
    "5d3ffa4344dd2e407964bc69d41b78da3dd9da4288e9b990c12204c56717be99",
    "aa419f267a12470a7bdc1150768833d134727c6a0bc613434d516ab58b0e0981",
    "a97c8b082f9ff8c55c6f9a3e1bd9d150ef13b4511e02726eb557b4a4e5503401",
    "a8256d00b5efeb9144db7a25683a702660129071ea243545b118770d79cc3bfe",
    "60cf914565266622a5edd9624236e7c4d055f3285cbeb0d01c2399b5cfe23cfd",
    "5381f8de2e4033d14ee2a2e44a6d7410f34822d243a614d307598c6a2c6490db",
    "b8129fbe68e9d592f248122903b77336cf583096c156dfca9480996b6fdddc69",
    "f14bc63bcbe062d8e7aa838204a15ed489f820e8a1aa407bee2dd016bbb94965",
    "6a5f64f3eaf44eae01b65be739fc4ee504f50312f9cd21358d202ac48e3473ef",
    "d3fb930cd93d5a737d89dd6d2551395d3a8f71dcca1517f00d81f1e951d6e5fd",
    "ad1d01d48e4983491d8d638f1ca24f7ff3264978a1d2ee6fb5395d9d4e11013d",
    "c3f2263a443b89d41a4cfc5be2f678aa2446d47ca1e33f653b87babe5067dd9f",
    "becd6e56d71f5ed36921567d8cd3c7b51934c7e805b0fd490ffa0e08ba29b813",
    "678603cc170b9a17f1efe386d4532a699cd4d222875d0de346ce6ad235ba1b52",
    "b3ee89cf5981cc0ee19af9e38e6ffc35711d562a2755d5a3d1a747fe3beeb82d",
    "1d0140c63b34dcb3fe3c61ac96c52ecd79f42167975b38add1019084c18c3a6f",
    "70e63a5314d6f1509d1bcc388525c59fcc21654104dfabdb836b4a705e4824b7",
    "01fbffc91180212acffd9ca148938e945003fc24338c5087aefb935cc34edafe",
    "3b8fe4f27324ec6b8189b50e0057aefe038802641d9e2901f18dd09cdc5670e2",
    "ebfeaf73215f7169ea667d45a0609e02faca31573a7512932c62864bcde76351",
    "dd47a26ae34ad65709d0dc938cdbaead573d1a32a0499cbbd74ed474ced753c9",
    "8c154365135d65ba077d019270206590940cb2d71b5e97af58d3ad20f179dddc",
    "ea7ed9e370e49fd703b26ac2ad90848989f32877ca2256d26208cf1a47182a00",
    "dfe54cbda347721488eff607ce4552a0268491108377dad47caa7283d63fe5b5",
    "6905da6d0a75b169eac88a8dd598ea37ba2129ad468edd77db1663817296fc53",
    "226cfa375b4257ec82441c2bbe5490fc71c61fe6eb7c856af553d9b48094c19e",
    "5a4f7d283916274ec4f4c8bc66efdaf63bc65e22f76b3ce920d0d94d57fc4334",
    "1fa7881270af845a44e36ed06b4a1d7e1009f7e38af24d21780ce91c13974780",
    "2222684ae5667ad52acd5487df12af638a6ba55dc0de953543d1b0a980b40339",
    "0104e3acb2e4e742badd5231c6505d63ee75e76da23a6a86c693da9445e0d71a",
    "89696f086fcea66905a809053cc11906fbdfa2f86370a6662398b524137a7236",
    "5cbbc014c18b8d2e113b161b71c6018f28ca0c0eabdf236968e74668433ff8a5",
    "96484fd374a25617527c52f97c6d5b3a66e0d9a764d6639d1a9dd950233a96f7",
    "ecc4fcfb4642de6e60d586a010cc9654108c75da1acfcd34ac44a5b80f2dfac3",
    "da68b97877b8a87ce4d312efbc006cd471b66721f1cb934c06f6128597174075",
    "1a3942e75460f5b067eb2f512ba73d7ff7924be131615da339da671f27884d89",
    "377c8dcc932ff2c7a89142ab0e56d3bb0be943f4fe79fd7c08887f4fdf658da6",
    "937d59038b8174ce75c4376f4597fe69dd4d6dbb6c5c9b6acdec6d371f1a4313",
    "cc47f732c6d099254cd4e6fa0a9c1a52535ffba151cb05fddbb9535c5411510b",
    "bfb01a6905507f58fad9d309e3f114c09214c6df78f056ba71864202ebc4bf76",
    "ad937780823aaba6923d03805587712f37819f9a9ef061619538ba92aaf302c2",
    "c6c4ac6b17c4e419a086045dd7960ab21d5ece6de48eff5839413f4ce7332afd",
    "0a54c5b517b0ff35669a4397512dde69586e5c66f3cff77238111c680c5f66ef",
    "15b96d71d00867ef0d9e5935ade0895d7866f4afcac3c523f8ce2ba97f98429f",
}


def apk_signer(digest):
    if digest in RELEASE_APKS:
        return RELEASE_KEY
    # Custom builds can opt into cross-version leases with Android build tools.
    if shutil.which("apksigner"):
        with contextlib.suppress(*TRANSIENT):
            result = run("apksigner", "verify", "--print-certs", str(APK), timeout=12)
            keys = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", result, re.M)
            if len(keys) == 1 and hashlib.sha256(APK.read_bytes()).hexdigest() == digest:
                return keys[0]
    return None


def compatible_apk(data):
    digest = hashlib.sha256(APK.read_bytes()).hexdigest()
    old = data.get("apk")
    if not isinstance(old, str):
        return False
    if old == digest:
        return True
    trusted = data.get("signer") or (RELEASE_KEY if old in RELEASE_APKS else None)
    return bool(trusted and trusted == apk_signer(digest))


def check_resume(target):
    data = load_lease(target.device)
    if (not data or not eligible(target) or data["identity"] != target.device_id
            or data.get("usb") != target.usb or not compatible_apk(data)):
        raise RuntimeError("Pair this device again.")
    return data


def save_lease(target, auth, port, material):
    # The Android Keystore holds the bearer token. Only a verifier and
    # the pinned server credentials survive a restart on the PC.
    data = dict(device=target.device, usb=target.usb, identity=target.device_id,
                issued=auth.issued, expires=auth.expires, proof=auth.token,
                port=port, apk=hashlib.sha256(APK.read_bytes()).hexdigest(), **material)
    data["signer"] = apk_signer(data["apk"])
    LEASE_DIR.mkdir(mode=0o700, parents=True, exist_ok=True)
    if LEASE_DIR.is_symlink():
        raise RuntimeError("Invalid pairing directory.")
    with tempfile.NamedTemporaryFile(mode="w", dir=LEASE_DIR, delete=False) as out:
        temp = Path(out.name)
        try:
            json.dump(data, out)
            out.flush()
            temp.replace(lease_file(target.device))
        finally:
            temp.unlink(missing_ok=True)


def credentials(resume=None):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    with tempfile.TemporaryDirectory() as directory:
        cert, key = Path(directory) / "cert.pem", Path(directory) / "key.pem"
        if resume:
            cert.write_text(resume["cert"])
            key.write_text(resume["key"])
        else:
            run("openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt",
                "ec_paramgen_curve:prime256v1", "-nodes", "-days", "8", "-subj",
                "/CN=cpyshare control", "-keyout", str(key), "-out", str(cert))
        context.load_cert_chain(cert, key)
        digest = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
        material = dict(cert=cert.read_text(), key=key.read_text())
    return context, digest, material


class Pairing:
    def __init__(self, minutes=0, resume=None):
        if (minutes != FOREVER and not 0 <= minutes <= MAX_MINUTES):
            raise ValueError("Choose 0 to 10080 minutes.")
        self.code = f"{secrets.randbelow(100_000_000):08d}"
        self.deadline = time.monotonic() + 90
        self.attempts = 5
        self.minutes = minutes
        self.token = resume["proof"] if resume else None
        self.confirmed = False
        self.issued = resume["issued"] if resume else 0
        self.expires = resume["expires"] if resume else 0
        self.limit = time.monotonic() + self.expires - time.time() if resume else 0
        self.lock = threading.Lock()

    def expired(self):
        return bool(self.expires and (not self.issued <= time.time() < self.expires
                                     or time.monotonic() >= self.limit))

    def pair(self, code):
        with self.lock:
            if self.token or not self.attempts or time.monotonic() >= self.deadline:
                return None
            self.attempts -= 1
            if not hmac.compare_digest(self.code, code):
                return None
            token = secrets.token_hex(24)
            if self.minutes:
                self.issued = int(time.time())
                self.expires = UNTIL_REVOKED if self.minutes == FOREVER else self.issued + self.minutes * 60
                self.limit = time.monotonic() + self.expires - self.issued
            self.token = hashlib.sha256(token.encode()).hexdigest()
            self.confirmed = True
            return token

    def accepts(self, token):
        return bool(self.token and not self.expired() and hmac.compare_digest(
            self.token, hashlib.sha256(token.encode()).hexdigest()))


def reply(client, payload):
    client.sendall(json.dumps(payload).encode() + b"\n")


def receive(sock, size):
    data = bytearray()
    while len(data) < size:
        chunk = sock.recv(size - len(data))
        if not chunk:
            raise ConnectionError("Audio Share disconnected.")
        data.extend(chunk)
    return bytes(data)


def stream_audio(client, closed, expired=lambda: False):
    # ADB reverse transports TCP. Terminate Audio Share's UDP leg on the PC
    # and send the negotiated PCM samples over the authenticated companion stream.
    with socket.create_connection(AUDIO, timeout=2) as control, \
            socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as audio:
        control.sendall(GET)
        if receive(control, 8) != GET + struct.pack("<I", len(PCM)) or receive(control, len(PCM)) != PCM:
            raise ValueError("Unexpected audio format. Restart Audio Share from cpyshare control.")
        control.sendall(PLAY)
        if receive(control, 4) != PLAY:
            raise ValueError("Audio Share refused playback.")
        audio.connect(AUDIO)
        audio.send(receive(control, 4))
        client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        client.settimeout(2)
        reply(client, {"audio": "s16le/48000/2"})
        last_beat = last_pcm = time.monotonic()
        while not closed.is_set() and not expired() and time.monotonic() - last_beat < 8:
            readable, _, _ = select.select([client, control, audio], [], [], 0.6)
            if client in readable:
                return
            if control in readable:
                if receive(control, 4) != HEARTBEAT:
                    return
                control.sendall(HEARTBEAT)
                last_beat = time.monotonic()
            if audio in readable:
                data = audio.recv(65535)
                if data and len(data) % 4 == 0:
                    client.sendall(data)
                    last_pcm = time.monotonic()
            elif time.monotonic() - last_pcm > 5:
                # A suspended PipeWire sink can be silent for minutes. Keep
                # the receiver's timeout useful for a genuinely dead tunnel.
                client.sendall(bytes(128 * 4))  # One complete 128-frame stereo read.
                last_pcm = time.monotonic()


# Monitor only a tagged scrcpy sink input or the dedicated Audio Share sink.
# Neither PCM nor arbitrary pactl arguments cross the companion link.
SHARE_SINK = "cpyshare_control_share"
MIX_WRITE = re.compile(r"(device|share)\.(100|[1-9]?[0-9])")


class Meter:
    def __init__(self):
        self.target = self.reader = None

    def close(self):
        if self.reader:
            self.reader.kill()
            self.reader.wait()
            self.reader.stdout.close()
            self.reader = None
        self.target = None

    def peak(self, monitor, index):
        if not monitor or not monitor.endswith(".monitor"):
            self.close()
            return None
        target = (monitor, index)
        if target != self.target:
            self.close()
            args = ["parec", "-d", monitor, "--raw", "--format=s16le", "--rate=16000",
                    "--channels=2", "--latency-msec=50"]
            if index is not None:
                args.append(f"--monitor-stream={index}")
            self.reader = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            os.set_blocking(self.reader.stdout.fileno(), False)
            self.target = target
        if self.reader.poll() is not None:
            self.close()
            return None
        pcm = self.reader.stdout.read()
        if not pcm or len(pcm) < 2:
            return None
        return max(abs(v[0]) for v in struct.iter_unpack("<h", pcm[:len(pcm) & ~1]))

    def level(self, monitor, index):
        peak = self.peak(monitor, index)
        if peak is None:
            return None
        return max(0, min(100, round(100 + 100 / 60 * 20 * math.log10(max(1, peak) / 32768))))


def profile_audio_process(pid, device, proc=Path("/proc")):
    """Only accept the audio child of the selected profile's supervisor."""
    if not re.fullmatch(r"[1-9][0-9]*", str(pid)):
        return False
    try:
        process = proc / str(pid)
        args = (process / "cmdline").read_bytes().split(b"\0")
        if (os.path.basename(args[0]) != b"scrcpy"
                or b"--no-video" not in args or b"--no-audio" in args
                or not (b"--audio-dup" in args or b"--audio-source=output" in args
                        or {b"--no-window", b"--no-control"}.issubset(args))):
            return False
        parent = re.search(r"^PPid:\s*([0-9]+)$", (process / "status").read_text(), re.M)
        if not parent:
            return False
        supervisor = (proc / parent[1] / "cmdline").read_bytes().rstrip(b"\0").split(b"\0")
        return (os.path.basename(supervisor[0]) == b"cpyshare-control"
                and supervisor[1:] == [b"--supervise", b"--device", device.encode()])
    except OSError:
        return False


def playback_inputs(streams, device, objects):
    tagged = [i for i in streams if i.get("properties", {}).get("cpyshare.device") == device]
    if tagged or not streams:
        return tagged
    # Native PipeWire often publishes the PID on the client, not the stream.
    clients = {str(c["index"]): c.get("properties", {}) for c in objects("clients")}
    matches = []
    for item in streams:
        props = item.get("properties", {})
        client = clients.get(str(item.get("client")), {})
        if props.get("cpyshare.device") or client.get("cpyshare.device", device) != device:
            continue
        pid = props.get("application.process.id") or client.get("application.process.id") or client.get("pipewire.sec.pid")
        if client.get("cpyshare.device") == device or profile_audio_process(pid, device):
            matches.append(item)
    return matches


def mixer_item(kind, item):
    if (not isinstance(item, dict) or type(item.get("index")) is not int
            or not isinstance(item.get("properties", {}), dict)):
        return False
    if kind == "clients":
        return True
    if kind == "sinks" and not isinstance(item.get("name"), str):
        return False
    if kind == "sink-inputs" and type(item.get("sink")) is not int:
        return False
    volume = item.get("volume")
    return (isinstance(volume, dict) and isinstance(item.get("mute"), bool)
            and all(isinstance(v, dict) and type(v.get("value")) is int for v in volume.values()))


class Mixer:
    def __init__(self, device):
        self.device = device
        self.meters = {key: Meter() for key in ("device", "share")}
        self.refresh = 0
        self.targets = {}

    def close(self):
        for meter in self.meters.values():
            meter.close()

    def discover(self):
        def objects(kind):
            try:
                items = json.loads(run("pactl", "-f", "json", "list", kind, timeout=2))
                if isinstance(items, list) and all(mixer_item(kind, i) for i in items):
                    return items
            except (ValueError, RuntimeError):
                pass
            helper = CPYSHARE_CONTROL.with_name("cpyshare-audio-share")
            return json.loads(run(helper, "list", kind, timeout=4))
        sinks = {str(s["index"]): s for s in objects("sinks")}
        inputs = playback_inputs(objects("sink-inputs"), self.device, objects)
        targets = {}
        if len(inputs) == 1 and str(inputs[0]["sink"]) in sinks:
            stream = inputs[0]
            targets["device"] = (stream, sinks[str(stream["sink"])])
        link = {}
        with contextlib.suppress(OSError, ValueError):
            link = link_info()
        if link.get("device") == self.device and link.get("pin") == "":
            for sink in sinks.values():
                if sink["name"] == SHARE_SINK:
                    targets["share"] = (sink, sink)
        self.targets = targets
        self.refresh = time.monotonic() + 0.9

    def sample(self, command):
        change = MIX_WRITE.fullmatch(command)
        if not change and command != "mix":
            raise ValueError("Invalid mixer command")
        if change or time.monotonic() >= self.refresh:
            self.discover()
        if change:
            key, value = change.groups()
            if key not in self.targets:
                raise RuntimeError("Audio stream unavailable.")
            obj = self.targets[key][0]
            kind = "sink-input" if key == "device" else "sink"
            index = str(int(obj["index"]))
            run("pactl", f"set-{kind}-volume", index, value + "%", timeout=2)
            if obj.get("mute") and int(value):
                run("pactl", f"set-{kind}-mute", index, "0", timeout=2)
            self.discover()
        result = {}
        for key, meter in self.meters.items():
            if key not in self.targets:
                meter.close()
                continue
            obj, sink = self.targets[key]
            volume = max((v["value"] for v in obj["volume"].values()), default=0)
            # A missing meter tool should never disable the volume control.
            level = None
            with contextlib.suppress(OSError):
                level = meter.level(sink.get("monitor_source"), obj["index"] if key == "device" else None)
            result[key] = {"volume": 0 if obj["mute"] else round(volume * 100 / 65536),
                           "level": level}
        return result


def playback_check(device, check_signal):
    """Local, read-only check for the supervisor. Never monitor the whole output."""
    mixer = Mixer(device)
    try:
        mixer.discover()
        if "device" not in mixer.targets:
            return ""
        stream, sink = mixer.targets["device"]
        if stream.get("corked"):
            return ""
        for reason, obj in (("stream", stream), ("output", sink)):
            channels = obj["volume"].values()
            if obj["mute"] or (channels and all(v["value"] == 0 for v in channels)):
                return reason
        if not check_signal or not stream["volume"] or not sink["volume"]:
            return ""
        # A missing read or a quiet but nonzero signal is not digital silence.
        samples = 0
        for _ in range(11):
            peak = mixer.meters["device"].peak(sink.get("monitor_source"), stream["index"])
            if peak:
                return ""
            if peak == 0:
                samples += 1
            time.sleep(0.1)
        return "silent" if samples >= 6 else ""
    finally:
        mixer.close()


def mix_session(device, reader, send, permitted):
    mixer = Mixer(device)
    try:
        while permitted():
            line = reader.readline(32)
            if not line.endswith(b"\n") or not permitted():
                return
            try:
                result = mixer.sample(line.decode("ascii").strip())
            except (ValueError, KeyError, *TRANSIENT):
                mixer.close()
                mixer.refresh = 0
                result = {"unavailable": True}
            send(result)
    finally:
        mixer.close()


class AudioInstall:
    """Keep downloads off the control socket and out of the status polling lock."""
    def __init__(self):
        self.worker = None
        self.error = ""

    def active(self):
        return self.worker is not None and self.worker.is_alive()

    def start(self, device, binding):
        # Caller holds the bridge action lock. Rust rechecks the profile binding.
        if self.active() or os.access(SERVER, os.X_OK):
            return
        self.error = ""
        def install():
            try:
                result = json.loads(run(CPYSHARE_CONTROL, "--companion", device, binding,
                                        "confirm.share.install", timeout=150))
                if not result.get("installed"):
                    self.error = result.get("error") or "Installation failed. Try again."
            except (ValueError, *TRANSIENT):
                self.error = "Installation failed. Check the PC connection and try again."
        self.worker = threading.Thread(target=install, daemon=True)
        self.worker.start()


def mirror_process(device):
    """Only address the video child of this profile's systemd supervisor."""
    if not re.fullmatch(r"[a-zA-Z0-9_-]+", device):
        raise ValueError("Invalid profile.")
    pid = run("systemctl", "--user", "show", f"cpyshare-scrcpy@{device}.service",
              "-p", "MainPID", "--value", timeout=2)
    if not pid.isdecimal() or int(pid) <= 1:
        raise RuntimeError("Start managed video mirroring first.")
    matches = []
    for child in Path(f"/proc/{pid}/task/{pid}/children").read_text().split():
        path = Path("/proc") / child / "cmdline"
        with contextlib.suppress(OSError):
            args = path.read_bytes().split(b"\0")
            if (len(args) > 4 and args[0].split(b"/")[-1] == b"scrcpy"
                    and args[1] == b"-s" and args[3].startswith(b"--window-title=")
                    and args[3].endswith(b" Video") and b"--keyboard=uhid" in args
                    and b"--no-control" not in args):
                matches.append((path, args[2].decode()))
    if len(matches) != 1:
        raise RuntimeError("Start one managed video mirror for this profile.")
    return matches[0]


def live_route(device):
    path, serial = mirror_process(device)
    for line in run("adb", "devices", "-l", timeout=3).splitlines():
        fields = line.split()
        if fields[:2] != [serial, "device"]:
            continue
        for field in fields[2:]:
            if re.fullmatch("transport_id:[0-9]+", field):
                adb = ("adb", "-t", field.split(":")[1])
                secure = physical_usb(serial) if ":" not in serial else route_name(serial) == "Wi-Fi"
                return path, adb, secure
    raise RuntimeError("Video transport disconnected.")


@contextlib.contextmanager
def live_helper(adb, display=False):
    """Push read-only code for this session. No user input is part of the command."""
    remote = "/data/local/tmp/cpyshare-" + secrets.token_hex(12)
    files = [APK.with_name("live.jar")]
    with tempfile.TemporaryDirectory() as directory:
        if display:
            jar = Path(directory) / "scrcpy.jar"
            with zipfile.ZipFile(APK) as archive:
                jar.write_bytes(archive.read("assets/scrcpy-server.jar"))
            files.append(jar)
        paths = [remote + str(i) + ".jar" for i in range(len(files))]
        try:
            for src, dst in zip(files, paths):
                run(*adb, "push", str(src), dst)
            run(*adb, "shell", "chmod", "444", *paths)
            yield [*adb, "shell", "-T", "CLASSPATH=" + ":".join(paths),
                   "app_process", "/", "local.tablet.keypad.KeySink"]
        finally:
            with contextlib.suppress(*TRANSIENT):
                run(*adb, "shell", "rm", "-f", *paths)


def panel_power(dump):
    # DisplayManager's logical ON may remain true after scrcpy powers off
    # the physical panel. Only trust SurfaceFlinger's hardware power mode.
    # Android 15 lists virtual mirrors after the physical display sections.
    dump = re.split(r"(?im)^\s*Virtual Display \d+", dump, maxsplit=1)[0]
    sections = re.split(r"(?im)(?=^\s*Display \d+ \(HWC display )", dump)
    primary = [s for s in sections if re.match(r"\s*Display \d+ \(HWC display 0\)", s, re.I)]
    if primary:
        dump = primary[0]
    elif len(sections) > 1:
        return None
    modes = re.findall(r"(?i)\b(?:m?power[ _]?mode)\s*[:=]\s*(\w+)", dump)
    if len(modes) != 1:
        return None
    return {"OFF": False, "0": False, "ON": True, "2": True, "DOZE": True,
            "DOZE_SUSPEND": True, "1": True, "3": True}.get(modes[0].upper())


def live(device, action):
    path, adb, secure = live_route(device)
    if action in ("status", "panel"):
        result = {"liveVideo": True, "secure": secure}
        with contextlib.suppress(*TRANSIENT):
            result["screen"] = panel_power(run(*adb, "shell", "dumpsys", "SurfaceFlinger",
                                               "--displays", timeout=2))
        if action == "panel":
            return result
        with contextlib.suppress(*TRANSIENT):
            value = run(*adb, "shell", "settings", "get", "global", "stay_on_while_plugged_in", timeout=2)
            if value.isdecimal() or value == "null":
                result["stay"] = value not in ("0", "null")
        return result
    if action in ("screen.on", "screen.off"):
        with live_helper(adb, display=True) as command:
            if not path.exists() or "display-ok" not in run(*command, action).splitlines():
                raise RuntimeError("Panel power unavailable.")
    elif action == "power":
        run(*adb, "shell", "input", "keyevent", "KEYCODE_POWER")
    elif action in ("stay.on", "stay.off"):
        run(*adb, "shell", "svc", "power", "stayon", "true" if action == "stay.on" else "false")
    else:
        raise ValueError("Unsupported live control.")
    return {"ok": True}


def keypad_access(server, key, device, route):
    return dashboard_access(server, key, device, route, keypad=True)


def dashboard_access(server, key, device, route, *, keypad=False):
    if (server.closed.is_set() or not route or server.route != route
            or not server.auth.accepts(key) or server.device == device):
        return False
    _, usb, settings = profile(server.device, target=device, bound=True)
    identity = server.target.device_id
    return (usb == server.usb and bool(identity)
            and settings.get("COMPANION_ID") == settings.get("DASHBOARD_ID") == identity
            and (not keypad or settings.get("KEYPAD_ID") == identity))


def preview_route(server, device, route):
    path, adb, _ = live_route(device)
    # Compare like-for-like on live transports, never compare profile-salted digests.
    controller = identity(route)
    target = adb_identity(adb)
    if (not controller or not target or controller[0] != target[0]
            or controller[1].lower() == target[1].lower()
            or digest(server.device, controller) != server.target.device_id):
        raise RuntimeError("Cannot verify a distinct target.")
    serial = run(*adb, "get-serialno")
    host = str(ipaddress.IPv4Address(serial.rsplit(":", 1)[0])) if ":" in serial else ""
    if serial == route or (host and host == route.rsplit(":", 1)[0]):
        raise RuntimeError("Self preview disabled.")
    return path, adb, host


def exact(stream, size):
    data = stream.read(size)
    if len(data) != size:
        raise EOFError
    return data


def vint(stream, identifier=False):
    first = exact(stream, 1)[0]
    if not first:
        raise ValueError("Invalid EBML field")
    count = 8 - first.bit_length()
    if not identifier:
        first ^= 128 >> count
    return int.from_bytes(bytes([first]) + exact(stream, count), "big")


def packet(data):
    return struct.pack(">I", len(data)) + data


def mirror_packets(stream):
    """Read scrcpy's single video track. Preserve access units, convert AVCC to Annex B."""
    width = height = 0
    config = None
    start = b"\0\0\0\1"
    while True:
        tag, size = vint(stream, True), vint(stream)
        # Descend into Segment, Tracks, TrackEntry, Video, Cluster and BlockGroup.
        if tag in (0x18538067, 0x1654AE6B, 0xAE, 0xE0, 0x1F43B675, 0xA0):
            continue
        if size > 8388608:
            raise ValueError("Oversized Matroska element")
        data = exact(stream, size)
        if tag == 0xB0:
            width = int.from_bytes(data, "big")
        elif tag == 0xBA:
            height = int.from_bytes(data, "big")
        elif tag == 0x63A2:
            avc = io.BytesIO(data)
            header = exact(avc, 6)
            if header[0] != 1 or header[4] & 3 != 3 or header[5] & 31 != 1:
                raise ValueError("Expected AVC decoder configuration")
            sps = exact(avc, int.from_bytes(exact(avc, 2), "big"))
            if exact(avc, 1) != b"\1":
                raise ValueError("Missing picture parameters")
            pps = exact(avc, int.from_bytes(exact(avc, 2), "big"))
            config = packet(start + sps) + packet(start + pps)
        elif tag in (0xA3, 0xA1) and config and width and height:
            block = io.BytesIO(data)
            if vint(block) != 1 or exact(block, 3)[2] & 6:
                continue
            frame = bytearray()
            key = False
            while block.tell() < size:
                nal = exact(block, int.from_bytes(exact(block, 4), "big"))
                if not nal:
                    raise ValueError("Empty NAL unit")
                key |= nal[0] & 31 == 5
                frame.extend(start)
                frame.extend(nal)
            yield (struct.pack(">II", width, height) + config if key else None), packet(frame)


def relay_address(inode):
    return f"\0cpyshare-mirror-{os.getuid()}-{inode}"


def local_peer(sock):
    _, uid, _ = struct.unpack("3i", sock.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
    return uid == os.getuid()


def mirror_relay(stream):
    # A slow client must never stall scrcpy. Keep only a bounded, decodable GOP
    # in RAM so a viewer joining on a still screen can display the latest image.
    limit = 16 << 20
    changed = threading.Condition()
    cache = bytearray()
    pending = bytearray()
    watching = False

    def serve_viewers(listener):
        nonlocal watching
        while True:
            client, _ = listener.accept()
            with client:
                if not local_peer(client):
                    continue
                client.settimeout(3)
                with changed:
                    connected.set()
                    pending[:] = cache
                    watching = bool(cache)
                try:
                    while True:
                        with changed:
                            if not pending:
                                changed.wait(.25)
                            data = bytes(pending)
                            pending.clear()
                        if select.select([client], [], [], 0)[0]:
                            break
                        if data:
                            client.sendall(data)
                except OSError:
                    pass
                finally:
                    with changed:
                        connected.clear()
                        watching = False
                        pending.clear()

    with socket.socket(socket.AF_UNIX) as listener:
        listener.bind(relay_address(os.fstat(stream.fileno()).st_ino))
        listener.listen(1)
        # One client may be waiting for the first keyframe.
        connected = threading.Event()
        threading.Thread(target=serve_viewers, args=(listener,), daemon=True).start()
        for header, frame in mirror_packets(stream):
            with changed:
                if header:
                    cache[:] = header
                    if connected.is_set() and not watching:
                        pending.extend(header)
                        watching = True
                if cache:
                    cache.extend(frame)
                    if len(cache) > limit:
                        cache.clear()
                if watching:
                    pending.extend(frame)
                    if len(pending) > limit:
                        pending.clear()
                        watching = False
                    changed.notify()


def preview_stream(path):
    if b"--record=/proc/self/fd/0" not in path.read_bytes().split(b"\0"):
        raise RuntimeError("Restart mirroring on the updated PC.")
    inode = (path.parent / "fd/0").stat().st_ino
    sock = socket.socket(socket.AF_UNIX)
    try:
        sock.connect(relay_address(inode))
        if not local_peer(sock):
            raise RuntimeError("Wrong relay owner")
        return sock
    except Exception:
        sock.close()
        raise


def mirror_preview(server, client, reader, key, device):
    route = server.route
    if not dashboard_access(server, key, device, route):
        raise RuntimeError("Preview unavailable.")
    path, adb, host = preview_route(server, device, route)
    client.settimeout(4)
    reply(client, {"ready": True, "host": host, "codec": "avc"})
    if reader.read(1) != b"\x01":
        return
    with preview_stream(path) as source:
        server.preview_binding = (device, path, adb, route)
        check = 0
        while True:
            if time.monotonic() >= check:
                if not path.exists() or not dashboard_access(server, key, device, route):
                    return
                check = time.monotonic() + 0.25
            ready = select.select([client, source], [], [], .25)[0]
            if client in ready:
                return
            if source in ready:
                data = source.recv(65536)
                if not data:
                    return
                client.sendall(data)


def valid_pointer(line):
    if line in (b"cancel", b"Home", b"Back", b"Recents"):
        return True
    if not re.fullmatch(rb"[0-9]{1,5}(?: [0-9]{1,5}){5,17}", line):
        return False
    action, w, h, *points = map(int, line.split())
    ids = points[::3]
    kind = action & 255
    return (len(points) % 3 == 0 and 0 < w <= 8192 and 0 < h <= 8192
            and len(set(ids)) == len(ids) and max(ids) <= 31 and max(points) <= 10000
            and ((action in (0, 1) and len(ids) == 1) or action == 2
                 or (kind in (5, 6) and 1 < len(ids) and action >> 8 < len(ids))))


def touch_session(server, client, key, device):
    # Bind input to the exact preview, including its original ADB transport.
    binding = server.preview_binding
    if not binding or binding[0] != device:
        raise RuntimeError("Open the mirror first.")
    _, path, adb, route = binding

    def active():
        return (server.preview_binding is binding and path.exists()
                and dashboard_access(server, key, device, route))

    if not active():
        return
    with live_helper(adb) as command, subprocess.Popen(
            [*command, "touch"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, bufsize=0) as child:
        try:
            if not select.select([child.stdout], [], [], 5)[0] or child.stdout.readline(32).strip() != b"ready":
                raise RuntimeError("Touch unavailable.")
            reply(client, {"ready": True})
            pending = b""
            while active() and child.poll() is None:
                if not client.pending() and not select.select([client], [], [], .25)[0]:
                    continue
                chunk = client.recv(1024)
                if not chunk or not active():
                    return
                pending += chunk
                while b"\n" in pending:
                    line, pending = pending.split(b"\n", 1)
                    if not valid_pointer(line):
                        return
                    child.stdin.write(line + b"\n")
                if len(pending) > 128:
                    return
        finally:
            child.stdin.close()
            try:
                child.wait(timeout=1)
            except subprocess.TimeoutExpired:
                child.kill()


def keypad_session(device, reader, respond, permitted, *, desktop=False):
    if not permitted():
        raise RuntimeError("Keypad permission is off.")
    path, adb, secure = live_route(device)
    if not secure:
        if not desktop:
            raise RuntimeError("Use USB or verified Wireless debugging.")
        respond({"warning": True})
        if reader.read(1) != b"!" or not permitted() or not path.exists():
            return
    # Keep one transport open. Never replay a key or move to a new transport.
    with live_helper(adb) as command, subprocess.Popen(
            command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, bufsize=0) as child:
        try:
            def response(timeout):
                if select.select([child.stdout], [], [], timeout)[0]:
                    return child.stdout.readline(32).strip()
                raise RuntimeError("Lock screen did not respond.")
            if response(8) != b"ready":
                raise RuntimeError("Check the tablet lock screen and input permissions.")
            respond({"ready": True, "monitor": True})
            deadline = time.monotonic() + 45
            while True:
                data = reader.read(1)
                if not data or time.monotonic() >= deadline:
                    return
                probe = data == b"\x7f"
                if not probe and data not in (b"\x08", b"\r") and not 32 <= data[0] <= 126:
                    raise ValueError("Unsupported key.")
                if not permitted() or not path.exists():
                    raise RuntimeError("Keypad session ended.")
                child.stdin.write(data)
                result = response(4)
                if result == b"unlocked":
                    respond({"unlocked": True})
                    return
                if probe and result == b"locked":
                    respond({"locked": True})
                elif not probe and result == b"ok":
                    deadline = time.monotonic() + 45
                    respond({"sent": True})
                else:
                    raise RuntimeError("Lock screen input ended.")
        finally:
            child.stdin.close()
            try:
                child.wait(timeout=1)
            except subprocess.TimeoutExpired:
                child.kill()


class Handler(socketserver.StreamRequestHandler):
    def handle(self):
        srv = self.server
        client = self.request
        client.settimeout(3)
        try:
            line = self.rfile.readline(160)
            if not line.endswith(b"\n") or srv.closed.is_set():
                return
            key, _, verb = line.decode("ascii").strip().partition(" ")
            if not srv.route:
                reply(client, {"retry": True, "error": "Reconnecting to the paired device."})
                return
            verb = verb.strip()
            command = verb.removeprefix("confirm.")
            if key == "pair":
                token = srv.auth.pair(verb) if srv.pair_allowed() else None
                if token and srv.update_link:
                    srv.update_link()
                reply(client, {"token": token} if token else {"error": "Check the code or choose Pair device again on the PC."})
            elif not srv.auth.accepts(key):
                reply(client, {"error": "Session ended. Pair again on the PC.", "expired": True})
            else:
                if not srv.auth.confirmed:
                    # Only publish the restored session after token proof.
                    srv.auth.confirmed = True
                    srv.update_link()
                self.authenticated(srv, client, key, verb, command)
        except (OSError, ValueError, RuntimeError, subprocess.SubprocessError):
            with contextlib.suppress(OSError):
                reply(client, {"error": "Check the device connection and cpyshare control on the PC."})

    def authenticated(self, srv, client, key, verb, command):
        target = re.fullmatch(r"target[.]([a-zA-Z0-9_-]{1,64})[.](.+)", verb)
        if target:
            device, action = target.groups()
            command = action.removeprefix("confirm.")
            if action == "mirrorPreview":
                if not srv.preview_lock.acquire(blocking=False):
                    reply(client, {"error": "Preview already open."})
                    return
                try:
                    mirror_preview(srv, client, self.rfile, key, device)
                finally:
                    srv.preview_binding = None
                    srv.preview_lock.release()
                return
            if action == "touch":
                if not srv.touch_lock.acquire(blocking=False):
                    return
                try:
                    touch_session(srv, client, key, device)
                finally:
                    srv.touch_lock.release()
                return
            if action == "keypad":
                route = srv.route
                client.settimeout(45)
                try:
                    keypad_session(device, self.rfile, lambda data: reply(client, data),
                                   lambda: keypad_access(srv, key, device, route))
                except RuntimeError:
                    reply(client, {"error": "Check keypad permission, the lock screen and the connection."})
                return
            if command.startswith("share.") or "install" in command:
                reply(client, {"error": "Use the paired profile for this action."})
                return
        if verb == "mixer":
            def permitted():
                if srv.closed.is_set() or not srv.route or not srv.auth.accepts(key):
                    return False
                _, usb, settings = profile(srv.device, bound=True)
                return usb == srv.usb and settings.get("COMPANION_ID") == srv.target.device_id
            if permitted() and srv.mixing.acquire(blocking=False):
                try:
                    reply(client, {"mixer": True})
                    mix_session(srv.device, self.rfile, lambda data: reply(client, data), permitted)
                finally:
                    srv.mixing.release()
            else:
                reply(client, {"retry": True})
        elif command in CONTROLS or CUSTOM.fullmatch(command):
            with srv.action:
                if srv.closed.is_set() or not srv.route or not srv.auth.accepts(key):
                    return
                if command == "webcam.install":
                    if verb != command:
                        reply(client, {"error": "Only the PC can approve webcam setup."})
                        return
                    if time.monotonic() < srv.next_webcam_request:
                        reply(client, {"error": "Check the PC or retry in a few seconds."})
                        return
                    srv.next_webcam_request = time.monotonic() + 10
                if command in ("share.on", "share.override", "share.off"):
                    if command == "share.override" and verb != "confirm.share.override":
                        reply(client, {"confirm": "Disable echo protection for this run? Audio may feed back loudly. Check your routing and lower the volume first."})
                        return
                    if command == "share.on" and not verb.startswith("confirm."):
                        reply(client, {"confirm": "Start Audio Share on the PC? Only apps routed to cpyshare Speakers will be shared."})
                        return
                    action = {"share.on": "start", "share.override": "start-override", "share.off": "stop"}[command]
                    control(action, srv.device, from_android=True)
                    verb = "status"
                binding = srv.usb or srv.target.device_id
                if verb == "confirm.share.install":
                    srv.audio_install.start(srv.device, binding)
                    verb = "status"
                result = json.loads(run(CPYSHARE_CONTROL, "--companion", srv.device, binding, verb, timeout=45))
                if "mirror" in result:
                    result["transport"] = srv.transport
                    result["leaseExpires"] = srv.auth.expires
                    result["server"] = os.access(SERVER, os.X_OK)
                    result["installing"] = srv.audio_install.active()
                    result["installError"] = srv.audio_install.error
                    result["share"] = False
                    with contextlib.suppress(RuntimeError, subprocess.SubprocessError):
                        audio = properties(AUDIO_UNIT)
                        result["share"] = audio.get("ActiveState") == "active"
                        if result["share"]:
                            result["shareSession"] = audio.get("InvocationID", "")
                            result["echoOverride"] = echo_disabled(audio)
                reply(client, result)
        elif verb == "listen":
            state = run("systemctl", "--user", "show", "cpyshare-audio-share.service",
                        "--property=ActiveState,StatusText").splitlines()
            if "ActiveState=active" not in state or "StatusText=127.0.0.1:65530" not in state:
                reply(client, {"error": "Turn on Audio Share before listening."})
            elif not srv.listening.acquire(blocking=False):
                reply(client, {"retry": True, "error": "Previous stream closing. Trying again."})
            else:
                try:
                    srv.listener = client
                    with contextlib.suppress(OSError):
                        LINK_STATE.with_name("listening").touch()
                    stream_audio(client, srv.closed, srv.auth.expired)
                except (OSError, ValueError):
                    # Once raw PCM starts, never append an error message to it.
                    return
                finally:
                    with contextlib.suppress(OSError):
                        LINK_STATE.with_name("listening").unlink(missing_ok=True)
                    srv.listener = None
                    srv.listening.release()
        else:
            reply(client, {"error": "Unknown control."})


class Bridge(socketserver.ThreadingTCPServer):
    daemon_threads = True

    def __init__(self, target, minutes=0, resume=None):
        self.update_link = None
        self.device, self.usb = target.device, target.usb
        self.target = target
        self.route = target.endpoint
        self.transport = target.transport
        self.tls, self.fingerprint, self.material = credentials(resume)
        self.auth = Pairing(minutes, resume)
        self.closed = threading.Event()
        self.preview_binding = None
        self.touch_lock = threading.Lock()
        self.preview_lock = threading.Lock()
        self.mixing = threading.Lock()
        self.listening = threading.Lock()
        self.listener = None
        self.action = threading.Lock()
        self.next_webcam_request = 0
        self.audio_install = AudioInstall()
        super().__init__(("127.0.0.1", 0), Handler)

    def pair_allowed(self):
        if self.auth.token or self.route != self.target.endpoint or self.closed.is_set():
            return False
        # A PIN cannot be redeemed on a different route, even if a cable was
        # plugged in or another device acquired the same IP in the meantime.
        device, usb, settings = profile(self.device, bound=True)
        return (usb == self.usb and self.target.device_id == settings.get("COMPANION_ID", "")
                and matching_route(device, usb, settings, self.target.endpoint)
                and route_name(self.target.endpoint) == self.target.transport
                and installed(self.target.endpoint, revoke=True)
                and self.route == self.target.endpoint and not self.closed.is_set())

    def finish_request(self, request, client_address):
        request.settimeout(4)
        try:
            with self.tls.wrap_socket(request, server_side=True) as secure:
                super().finish_request(secure, client_address)
        except OSError:
            # Lost transports are normal during an ADB handoff.
            pass


class PackageChanged(ValueError):
    """A positive digest mismatch revokes the paired session immediately."""


def package_status(endpoint, *, revoke=False):
    # Check the package for the current Android user and its actual base APK.
    # A same-name sideload or stale build must not unlock desktop audio.
    adb = ("adb", "-s", endpoint, "shell")
    try:
        paths = run(*adb, "pm", "path", "--user", "current", PACKAGE).splitlines()
    except RuntimeError:
        return "missing"
    path = next((v[8:] for v in paths if v.startswith("package:") and v.endswith("/base.apk")), "")
    # adb shell joins arguments. Accept only the normal /data/app path alphabet.
    if not re.fullmatch(r"/data/app/[a-zA-Z0-9_~./+=-]+/base[.]apk", path) or ".." in path:
        return "missing"
    digest = run(*adb, "sha256sum", path).partition(" ")[0]
    match = digest == hashlib.sha256(APK.read_bytes()).hexdigest()
    if revoke and not match and re.fullmatch(r"[a-fA-F0-9]{64}", digest):
        raise PackageChanged("Companion changed. Verify the app and pair again.")
    return "verified" if match else "update"


def installed(endpoint, *, revoke=False):
    return package_status(endpoint, revoke=revoke) == "verified"


def install(endpoint):
    if not APK.is_file():
        raise RuntimeError("Companion APK missing. Run ./install.sh again.")
    result = run("adb", "-s", endpoint, "install", "-r", "--user", "current", str(APK), timeout=120)
    if "Success" not in result.splitlines() or not installed(endpoint):
        raise RuntimeError("Install not verified. Check the device for an installation prompt.")


def properties(unit):
    result = run("systemctl", "--user", "show", unit, "--property=ActiveState,StatusText,InvocationID")
    return dict(line.split("=", 1) for line in result.splitlines() if "=" in line)


def service(verb, unit):
    try:
        run("systemctl", "--user", verb, unit, timeout=20)
    except RuntimeError:
        reason = properties(unit).get("StatusText")
        raise RuntimeError(reason or f"Could not {verb} {unit}. Check the user journal.") from None


def link_info():
    try:
        return json.loads(LINK_STATE.read_text())
    except FileNotFoundError:
        return {}


def publish(device, usb, pairing, endpoint=None, fingerprint=""):
    data = {"device": device, "usb": usb, "expires": pairing.expires,
            "pin": ("" if pairing.confirmed else None) if pairing.token else pairing.code}
    if data["pin"] and fingerprint:
        data["fingerprint"] = fingerprint
    data["endpoint"] = usb if endpoint is None else endpoint
    temp = LINK_STATE.with_suffix(".tmp")
    temp.write_text(json.dumps(data))
    temp.replace(LINK_STATE)


def matching_route(device, usb, settings, endpoint):
    if not endpoint or endpoint not in online():
        return False
    known = settings.get("COMPANION_ID", "")
    if endpoint != usb and endpoint not in wireless(settings):
        if usb or not known or not physical_usb(endpoint):
            return False
    if known:
        return digest(device, identity(endpoint)) == known
    # A device with no readable identifier can only use its saved cable.
    return endpoint == usb and physical_usb(endpoint)


def verified_link(device=None):
    selected, usb, settings = profile(device, bound=device is not None)
    link = link_info()
    endpoint = link.get("endpoint")
    if (link.get("device"), link.get("usb"), link.get("pin")) != (selected, usb, ""):
        raise RuntimeError("Pair this device first.")
    if link.get("expires") and time.time() >= link["expires"]:
        raise RuntimeError("Pairing expired.")
    if not matching_route(selected, usb, settings, endpoint):
        raise RuntimeError("Waiting for the paired device.")
    if not installed(endpoint):
        raise RuntimeError("Install and verify cpyshare control first.")
    return endpoint


def echo_disabled(audio):
    try:
        return bool(audio.get("InvocationID")) and LINK_STATE.with_name("echo-off").read_text() == audio["InvocationID"]
    except OSError:
        return False


def inspect(device):
    audio = properties(AUDIO_UNIT)
    link = properties(LINK_UNIT)
    running = audio.get("ActiveState") in ("activating", "active")
    connected = link.get("ActiveState") in ("activating", "active")
    lease = load_lease(device)
    result = dict(expires=lease["expires"] if lease else 0, connected=connected, verified=False, paired=False, attached=False,
                  running=running, listening=running and LINK_STATE.with_name("listening").exists(),
                  override_echo=running and echo_disabled(audio), server=os.access(SERVER, os.X_OK), pin="", detail="")
    if audio.get("ActiveState") == "failed":
        result["detail"] = audio.get("StatusText") or "Audio Share failed. Check the user journal."
    elif link.get("ActiveState") == "failed":
        result["detail"] = link.get("StatusText") or "Pairing ended. Connect again."
    try:
        state = link_info()
        if connected:
            _, usb, settings = profile(device)
            endpoint = state.get("endpoint", usb)
            if state.get("device") != device or state.get("usb") != usb:
                result.update(connected=False, other_link=True)
                return result
            if not matching_route(device, usb, settings, endpoint):
                result["transport"] = "Reconnecting"
                return result
            result["attached"] = True
            result["verified"] = installed(endpoint)
            if result["verified"]:
                result["transport"] = route_name(endpoint)
                result["pin"] = state.get("pin") or ""
                result["fingerprint"] = state.get("fingerprint", "")
                result["paired"] = state.get("pin") == ""
        else:
            target = select_target(device)
            result["eligible"] = eligible(target)
            package = package_status(target.endpoint)
            if lease and package == "verified":
                if not compatible_apk(lease):
                    # The signer changed or could not be verified.
                    result["updated"] = True
                else:
                    with contextlib.suppress(RuntimeError):
                        check_resume(target)
                        result["resume"] = True
            result.update(attached=True, transport=target.transport, target=target.key,
                          endpoint=target.endpoint if target.transport != "USB" else "",
                          first=target.first, verified=package == "verified", update=package == "update")
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        result["detail"] = str(error)
    return result


class Transport:
    """Keep the original reverse port and PC session across ADB reconnects."""

    def __init__(self, server):
        self.server = server
        self.port = getattr(server, "saved_port", None) or 35000 + secrets.randbelow(20000)
        self.remote = f"tcp:{self.port}"
        self.local = f"tcp:{server.server_address[1]}"
        self.initial = server.route
        self.device_id = identity(self.initial)
        self.recheck = self.next_connect = 0
        self.attempt = 0
        self.mapped = set()

    def linked(self, serial):
        rows = run("adb", "-s", serial, "reverse", "--list", timeout=3).splitlines()
        return any(row.split()[-2:] == [self.remote, self.local] for row in rows)

    def remove(self, serial):
        if serial in self.mapped:
            with contextlib.suppress(*TRANSIENT):
                if self.linked(serial):
                    run("adb", "-s", serial, "reverse", "--remove", self.remote, timeout=3)
                self.mapped.discard(serial)

    def bind(self, serial):
        if not self.mapped or not self.linked(serial):
            run("adb", "-s", serial, "reverse", "--no-rebind", self.remote, self.local, timeout=3)
        self.mapped.add(serial)
        self.recheck = time.monotonic() + 5
        self.server.transport = route_name(serial)
        self.server.route = serial

    def pause(self):
        srv = self.server
        if srv.route:
            srv.route = ""
            if srv.update_link:
                srv.update_link()
            listener = srv.listener
            if listener:
                with contextlib.suppress(OSError):
                    listener.shutdown(socket.SHUT_RDWR)

    def refresh(self):
        srv = self.server
        _, usb, settings = profile(srv.device, bound=True)
        if usb != srv.usb:
            raise RuntimeError("The selected USB device changed. Pair again.")
        known = settings.get("COMPANION_ID", "")
        if known != digest(srv.device, self.device_id):
            raise RuntimeError("Device identity changed. Pair again.")
        try:
            available = online()
        except TRANSIENT:
            self.pause()
            return
        # Pin the initial route through the one-time pairing exchange. Once
        # paired, prefer USB and allow verified handoffs without a new code.
        if srv.auth.token:
            usb = cable(srv.device, usb, known, available)
            saved = preferred_wireless(settings) if self.device_id else []
        elif ":" in self.initial:
            usb = ""
            saved = [self.initial] if self.initial in wireless(settings) else []
        else:
            usb, saved = self.initial, []
        if srv.auth.expires:
            # Stay on the approved wireless endpoint or a verified handoff.
            saved = [s for s in saved if s == self.initial or
                     (s in available and route_name(s) == "Wi-Fi")]
        current = srv.route
        valid = False
        if current in [usb, *saved] and current in available:
            with contextlib.suppress(*TRANSIENT):
                if self.linked(current):
                    if time.monotonic() < self.recheck:
                        valid = True
                    elif (not self.device_id or identity(current) == self.device_id) and installed(current, revoke=True):
                        self.recheck = time.monotonic() + 5
                        valid = True
        if valid and (current == usb or usb not in available):
            return
        if not valid:
            self.pause()

        # Prefer the cable. Never trust a saved IP, USB serial or package name
        # alone for a handoff. Do not disturb another application's mapping.
        for candidate in [usb, *saved]:
            if candidate not in available:
                continue
            if valid and candidate == current:
                return
            with contextlib.suppress(*TRANSIENT):
                if self.device_id and identity(candidate) != self.device_id:
                    continue
                if not installed(candidate, revoke=True):
                    continue
                if current and current != candidate:
                    self.pause()
                    self.remove(current)
                    valid = False
                self.bind(candidate)
                return

        # The mirror normally connects ADB itself. Also support audio alone,
        # trying one saved endpoint per interval without probing the network.
        missing = [s for s in saved if s not in available]
        if srv.auth.token and not srv.route and usb not in available and missing and time.monotonic() >= self.next_connect:
            self.next_connect = time.monotonic() + 5
            target = missing[self.attempt % len(missing)]
            self.attempt += 1
            with contextlib.suppress(*TRANSIENT):
                run("adb", "connect", target, timeout=3)


def serve():
    target = select_target()
    if target.key != os.environ.get("CPYSHARE_PAIR_TARGET") or target.first:
        raise RuntimeError("The approved connection changed. Choose Pair device again.")
    device, usb, endpoint = target.device, target.usb, target.endpoint
    if not installed(endpoint):
        raise RuntimeError("Install and verify the companion before pairing.")
    minutes = int(os.environ.get("CPYSHARE_LEASE_MINUTES", "0"))
    resume = check_resume(target) if os.environ.get("CPYSHARE_RESUME") == "1" else None
    if minutes and not eligible(target):
        raise RuntimeError("Remember pairing requires a stable device identity.")
    if not resume:
        lease_file(device).unlink(missing_ok=True)
    with Bridge(target, minutes, resume) as server:
        server.saved_port = resume["port"] if resume else None
        transport = Transport(server)
        if digest(device, transport.device_id) != target.device_id:
            raise RuntimeError("The device changed before pairing.")
        status_lock = threading.Lock()
        published = None

        def update_link():
            nonlocal published
            with status_lock:
                state = (server.auth.confirmed, server.route)
                if server.auth.confirmed and server.auth.minutes and server.material:
                    save_lease(target, server.auth, transport.port, server.material)
                    server.material = None
                if state != published and not server.closed.is_set():
                    publish(device, usb, server.auth, server.route, server.fingerprint)
                    published = state

        server.update_link = update_link

        def stop(*_):
            server.closed.set()

        signal.signal(signal.SIGTERM, stop)
        signal.signal(signal.SIGINT, stop)
        transport.bind(endpoint)
        try:
            mode = {"USB": "usb", "Wi-Fi": "wifi", "Legacy 5555": "legacy", "Unverified Wi-Fi": "unverified"}
            result = run("adb", "-s", endpoint, "shell", "am", "start", "-n", COMPONENT,
                         "--ei", "port", str(transport.port), "--es", "transport", mode[target.transport],
                         "--es", "fingerprint", server.fingerprint)
            if "Error" in result or "Exception" in result:
                raise RuntimeError("Unlock the device and try connecting again.")
            update_link()
            threading.Thread(target=server.serve_forever, daemon=True).start()
            last_seen = time.monotonic()
            while not server.closed.wait(1):
                if server.auth.expired():
                    lease_file(device).unlink(missing_ok=True)
                    break
                if not server.auth.confirmed and (time.monotonic() >= server.auth.deadline or not server.auth.attempts):
                    raise RuntimeError("Pairing expired. Connect again.")
                transport.refresh()
                if server.route:
                    last_seen = time.monotonic()
                elif time.monotonic() - last_seen >= RECONNECT_LIMIT:
                    raise RuntimeError("Device offline for two minutes. Reconnect and pair again.")
                update_link()
        finally:
            server.closed.set()
            LINK_STATE.unlink(missing_ok=True)
            for serial in list(transport.mapped):
                transport.remove(serial)


def remember(target):
    if target.device_id:
        _, _, settings = profile(target.device)
        if settings.get("COMPANION_ID") != target.device_id:
            run(CPYSHARE_CONTROL, "--remember-companion", target.device, target.usb, target.device_id)


def start_link(target, minutes=0, resume=False):
    # Type=exec reads the per-start environment before systemctl returns.
    # Never export a global user-manager variable or write a PIN here.
    fd = os.open(START_ENV, os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "w") as stream:
        fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            stream.truncate(0)
            stream.write(f"CPYSHARE_PAIR_TARGET={target.key}\n")
            if minutes:
                stream.write(f"CPYSHARE_LEASE_MINUTES={minutes}\n")
            if resume:
                stream.write("CPYSHARE_RESUME=1\n")
            stream.flush()
            service("start", LINK_UNIT)
        finally:
            START_ENV.unlink(missing_ok=True)


def start_audio(override):
    # The helper reads this one-shot request only during startup. Serialize
    # simultaneous starts from the PC and the paired Android controller.
    with LINK_STATE.with_name("audio.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        request = LINK_STATE.with_name("echo-request")
        request.unlink(missing_ok=True)
        try:
            if override:
                request.write_text(str(time.monotonic() + 20))
            service("start", AUDIO_UNIT)
        finally:
            request.unlink(missing_ok=True)


def control(action, device, selected="", minutes=0, *, from_android=False):
    if action == "stop":
        service("stop", AUDIO_UNIT)
    elif action in ("disconnect", "pause", "forget"):
        link = link_info()
        if action != "forget" or link.get("device") == device:
            if link.get("device", device) != device:
                raise RuntimeError("The selected link changed. Reopen Pairing.")
            service("stop", LINK_UNIT)
        if action != "pause":
            lease_file(device).unlink(missing_ok=True)
    elif action in ("resume", "confirm.resume"):
        if properties(LINK_UNIT).get("ActiveState") in ("activating", "active", "deactivating"):
            raise RuntimeError("Disconnect the current link first.")
        target = select_target(device)
        if selected != target.key or target.first or not installed(target.endpoint):
            raise RuntimeError("The connection changed. Review pairing again.")
        if target.needs_confirmation and action != "confirm.resume":
            raise RuntimeError("Confirm the network before reconnecting.")
        check_resume(target)
        start_link(target, resume=True)
    elif action in ("install", "connect", "confirm.install", "confirm.connect"):
        if properties(LINK_UNIT).get("ActiveState") in ("activating", "active", "deactivating"):
            raise RuntimeError("Disconnect the current link first.")
        target = select_target(device)
        if selected != target.key:
            raise RuntimeError("The selected connection changed. Review the device and try again.")
        if target.needs_confirmation and not action.startswith("confirm."):
            raise RuntimeError("Confirm the wireless device and network in Preferences → Device settings → Profile.")
        if action.endswith("install"):
            install(target.endpoint)
            if select_target(device).key != target.key:
                raise RuntimeError("Connection changed during installation. Verify the device again.")
            remember(target)
        elif installed(target.endpoint):
            if not shutil.which("openssl"):
                raise RuntimeError("Install OpenSSL on the PC to pair with the companion.")
            minutes = int(minutes)
            if (minutes != FOREVER and not 0 <= minutes <= MAX_MINUTES) or (minutes and not eligible(target)):
                raise RuntimeError("Check the pairing duration and device identity.")
            remember(target)
            start_link(target, minutes)
        else:
            raise RuntimeError("Install the companion on this device first.")
    elif action in ("start", "start-override"):
        endpoint = verified_link(device)
        if not os.access(SERVER, os.X_OK):
            raise RuntimeError("Choose Preferences → Device settings → Audio → Install Audio Share on the PC first.")
        start_audio(action == "start-override")
        if not from_android:
            # Android checks the authenticated status and service invocation
            # before starting playback. Never place secrets in launch extras.
            with contextlib.suppress(OSError, RuntimeError, subprocess.SubprocessError):
                run("adb", "-s", endpoint, "shell", "am", "start", "-n", COMPONENT,
                    "--ez", "pcControls", "true", timeout=5)
    elif action != "inspect":
        raise RuntimeError("Unsupported action.")
    return inspect(device)


def parse_invite(value, *, screen=False):
    match = re.fullmatch(r"cpy1/([0-9.]{7,15})/([1-9][0-9]{3,4})/([a-f0-9]{64})/([a-f0-9]{32})", value.strip())
    if not match:
        raise ValueError("Paste a complete cpyshare audio invite.")
    host, port, pin, secret = match.groups()
    address = ipaddress.IPv4Address(host)
    # Screen sharing follows the same address rules as the Android viewer.
    allowed = any(address in net for net in (*LAN, SHARED)) if screen else private_address(address)
    if not allowed or not 1024 <= int(port) <= 65535:
        raise ValueError("Use a private network address.")
    return (host, int(port)), pin, secret


class VideoRate:
    """Compare arrival time with sender timestamps without synchronizing clocks."""
    def __init__(self):
        self.mode = None
        self.last = None
        self.rate = 4

    def sample(self, mode, now, pts):
        offset = now - pts
        if mode != self.mode or self.last is None or now - self.last > 2 or offset < self.base - 1:
            if mode != self.mode:
                self.rate = 8 if mode == "2" else 4
            self.mode, self.base, self.changed, self.slow = mode, offset, now, 0
        self.last = now
        if mode == "1":
            self.base = min(self.base, offset)
            delay = offset - self.base
            self.slow = self.slow + 1 if delay > .1 else 0
            if self.slow >= 3 and now - self.changed >= .75:
                self.rate = max(1, self.rate // 2)
                self.changed, self.slow, self.base = now, 0, offset
            elif delay < .04 and now - self.changed >= 6:
                self.rate = min(8, self.rate + 1)
                self.changed = now
        return self.rate


def screen_frames(stream, mode):
    """Yield (width, height, pts in microseconds or None for config, Annex B bytes)."""
    if receive(stream, 4) != b"cpv1":
        raise ValueError("Invalid screen protocol")
    width = height = sent = 0
    configured = False
    rate = VideoRate()
    while True:
        first = stream.recv(12)
        if not first:
            return
        flags, size = struct.unpack(">QI", first + receive(stream, 12 - len(first)))
        if flags >> 63:
            width, height = flags & ((1 << 63) - 1), size
            if not (1 <= width <= 8192 and 1 <= height <= 8192):
                raise ValueError("Invalid screen dimensions")
            configured = False
            rate = VideoRate()
            continue
        if not width or not 1 <= size <= 8388608:
            raise ValueError("Invalid video packet")
        packet = receive(stream, size)
        if not packet.startswith((b"\x00\x00\x01", b"\x00\x00\x00\x01")):
            raise ValueError("Expected H.264 Annex B")
        pts = None
        if flags & (1 << 62):
            configured = True
        else:
            if not configured:
                raise ValueError("Missing video configuration")
            pts = flags & ((1 << 61) - 1)
            target = rate.sample(mode(), time.monotonic(), pts / 1000000)
            if target != sent:
                stream.sendall(bytes([target]))
                sent = target
        yield width, height, pts, packet


@contextlib.contextmanager
def screen_connection(value):
    if not value.startswith("cpyv/"):
        raise ValueError("Expected a screen invite")
    endpoint, pin, secret = parse_invite("cpy1/" + value[5:], screen=True)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    # The invite pins the sender's one-time self-signed certificate.
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    with socket.create_connection(endpoint, timeout=5) as raw, context.wrap_socket(raw) as stream:
        actual = hashlib.sha256(stream.getpeercert(binary_form=True)).hexdigest()
        if not hmac.compare_digest(actual, pin):
            raise ssl.SSLError("Sender certificate mismatch")
        stream.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        stream.sendall(f"cpy1 {secret}\n".encode("ascii"))
        stream.settimeout(10)
        yield stream


def screen_size(width, height, bounds):
    match = re.fullmatch(r"([0-9]{2,5})x([0-9]{2,5})", bounds)
    if not match:
        return width, height
    w, h = map(int, match.groups())
    scale = min(w * .85 / width, h * .85 / height)
    return max(1, round(width * scale)), max(1, round(height * scale))


def view_screen(commands):
    invite = commands.readline(192).strip()
    mode = commands.readline(8).strip()
    if mode not in ("0", "1", "2"):
        raise ValueError("Unknown mode")
    player = shutil.which("ffplay")
    if not player:
        return 2
    done = threading.Event()

    def control():
        nonlocal mode
        for line in commands:
            if line.strip() in ("0", "1", "2"):
                mode = line.strip()
        done.set()

    threading.Thread(target=control, daemon=True).start()
    with screen_connection(invite) as stream:
        if done.is_set():
            return 0
        proc = None
        dimensions = None
        bounds = os.environ.get("CPYSHARE_VIEW_BOUNDS", "")

        def stop_player(child):
            if child.poll() is None:
                child.terminate()
            try:
                child.wait(timeout=2)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()
            with contextlib.suppress(OSError):
                child.stdin.close()

        def monitor():
            while not done.wait(.2):
                current = proc
                if current is not None and current.poll() is not None and current is proc:
                    break
            with contextlib.suppress(OSError):
                stream.shutdown(socket.SHUT_RDWR)

        watcher = threading.Thread(target=monitor, daemon=True)
        watcher.start()
        try:
            for w, h, pts, packet in screen_frames(stream, lambda: mode):
                if done.is_set() or (proc and proc.poll() is not None):
                    break
                if dimensions != (w, h):
                    # Only the local player changes on rotation. Keep the authenticated stream.
                    if proc is not None:
                        previous, proc = proc, None
                        stop_player(previous)
                    dimensions = w, h
                    width, height = screen_size(w, h, bounds)
                    proc = subprocess.Popen([player, "-hide_banner", "-loglevel", "error", "-autoexit",
                                             "-window_title", "cpyshare · View only", "-an", "-sn",
                                             "-x", str(width), "-y", str(height),
                                             "-f", "h264", "-probesize", "32", "-analyzeduration", "1",
                                             "-threads", "1", "-flags", "low_delay", "-framedrop",
                                             "-vf", "setpts=(RTCTIME-RTCSTART)/(TB*1000000)", "-i", "pipe:0"],
                                            stdin=subprocess.PIPE, stderr=subprocess.DEVNULL)
                    stream.settimeout(None)
                proc.stdin.write(packet)
                if pts is not None:
                    proc.stdin.write(b"\x00\x00\x00\x01\x09\xf0")
                proc.stdin.flush()
        except OSError:
            if not done.is_set() and (proc is None or proc.poll() is None):
                raise
        finally:
            done.set()
            watcher.join(1)
            if proc is not None:
                exit_code = proc.poll()
                stop_player(proc)
        return 3 if proc is not None and exit_code else 0


def direct_audio(value):
    endpoint, pin, secret = parse_invite(value)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    # The private invite pins the exact single-use self-signed certificate.
    context.set_alpn_protocols(["cpyshare-media/2", "cpyshare-media/1"])
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    with socket.create_connection(endpoint, timeout=5) as raw, context.wrap_socket(raw) as stream:
        actual = hashlib.sha256(stream.getpeercert(binary_form=True)).hexdigest()
        if not hmac.compare_digest(actual, pin):
            raise ValueError("Sender certificate mismatch. Ask for a new invite.")
        stream.sendall(f"cpy1 {secret}\n".encode("ascii"))
        if receive(stream, 4) != b"PCM1":
            raise ValueError("Invalid audio format.")
        with subprocess.Popen(["pacat", "--playback", "--raw", "--format=s16le", "--rate=48000",
                               "--channels=2", "--latency-msec=40", "--client-name=cpyshare control",
                               "--stream-name=Direct Android audio"], stdin=subprocess.PIPE,
                              stderr=subprocess.DEVNULL) as player:
            # Older senders and those with remote control disabled remain audio only.
            remote = stream.selected_alpn_protocol() == "cpyshare-media/2"
            print("Playing remote" if remote else "Playing", flush=True)
            keys = sys.stdin.buffer if remote else None
            while True:
                # Read and write TLS on one thread. Never mix key bytes into PCM.
                if keys is not None:
                    ready, _, _ = select.select([keys, stream], [], [], 0 if stream.pending() else 5)
                    if keys in ready:
                        key = os.read(keys.fileno(), 1)
                        if not key:
                            keys = None
                        elif key in (b"b", b"p", b"s", b"n"):
                            stream.sendall(key)
                    if stream not in ready and not stream.pending():
                        if not ready:
                            raise TimeoutError("Audio sender timed out")
                        continue
                block = stream.recv(4096)
                if not block:
                    return
                player.stdin.write(block)
                player.stdin.flush()


if __name__ == "__main__":
    # The Share panel also runs this helper directly from the desktop.
    tools = Path.home() / ".local/lib/cpyshare-control/bin"
    os.environ["PATH"] = str(tools) + os.pathsep + os.environ.get("PATH", os.defpath)
    try:
        if sys.argv[1:] == ["mirror-relay"]:
            try:
                mirror_relay(sys.stdin.buffer)
            except (EOFError, ValueError, OSError, struct.error):
                # Keep the PC mirror alive if the container is unsupported.
                while sys.stdin.buffer.read(65536):
                    pass
        elif len(sys.argv) == 4 and sys.argv[1] == "live":
            print(json.dumps(live(sys.argv[2], sys.argv[3])))
        elif len(sys.argv) == 3 and sys.argv[1] == "keypad":
            keypad_session(sys.argv[2], sys.stdin.buffer, lambda msg: print(json.dumps(msg), flush=True),
                           lambda: profile(sys.argv[2])[0] == sys.argv[2], desktop=True)
        elif sys.argv[1:] == ["view-screen"]:
            try:
                sys.exit(view_screen(io.TextIOWrapper(io.FileIO(0, "r", closefd=False), encoding="ascii")))
            except ConnectionRefusedError:
                sys.exit(5)
            except ssl.SSLError:
                sys.exit(6)
            except TimeoutError:
                sys.exit(7)
            except OSError as error:
                sys.exit(4 if error.errno in (errno.ENETUNREACH, errno.EHOSTUNREACH, errno.EACCES) else 1)
            except ValueError:
                sys.exit("Screen unavailable. Check your network and request a new invite.")
        elif sys.argv[1:] == ["direct-audio"]:
            try:
                direct_audio(sys.stdin.readline(192))
            except (OSError, ValueError):
                sys.exit("Audio ended. Check your private network and request a new invite.")
        elif sys.argv[1:] == ["serve"]:
            serve()
        elif sys.argv[1:] == ["require"]:
            verified_link()
        elif len(sys.argv) == 4 and sys.argv[1] == "playback-check" and sys.argv[3] in ("signal", "volume"):
            print(playback_check(sys.argv[2], sys.argv[3] == "signal"))
        elif len(sys.argv) == 3 and sys.argv[1] == "mixer":
            device = sys.argv[2]
            mix_session(device, sys.stdin.buffer, lambda data: print(json.dumps(data), flush=True),
                        lambda: profile(device)[0] == device)
        elif len(sys.argv) in (3, 4, 5):
            print(json.dumps(control(*sys.argv[1:])))
        else:
            sys.exit("Open cpyshare control → Preferences → Device settings → Profile.")
    except (OSError, ValueError, KeyError, RuntimeError, subprocess.SubprocessError) as error:
        sys.exit(str(error)[:350])
