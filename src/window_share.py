"""One user-selected Linux window -> cpyshare's existing Android View protocol."""
import contextlib
import datetime
import hmac
import ipaddress
import os
import re
import secrets
import select
import socket
import ssl
import struct
import subprocess
import sys
import time
import threading

PORTAL = "org.freedesktop.portal.Desktop"
PATH = "/org/freedesktop/portal/desktop"
CAST = "org.freedesktop.portal.ScreenCast"
LAN = tuple(map(ipaddress.ip_network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10")))


class Unavailable(Exception):
    pass


def private(host):
    return any(ipaddress.IPv4Address(host) in net for net in LAN)


def addresses():
    import json
    links = subprocess.check_output(["ip", "-j", "-4", "addr", "show", "up"], timeout=4)
    return sorted({a["local"] for link in json.loads(links) for a in link["addr_info"]
                   if a.get("family") == "inet" and private(a["local"])})


def tls():
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    key = ec.generate_private_key(ec.SECP256R1())
    owner = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "cpyshare")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(owner).issuer_name(owner)
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now - datetime.timedelta(minutes=5))
            .not_valid_after(now + datetime.timedelta(days=1)).sign(key, hashes.SHA256()))
    pem = serialization.Encoding.PEM
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    with os.fdopen(os.memfd_create("cpyshare"), "wb") as f:
        f.write(cert.public_bytes(pem))
        f.write(key.private_bytes(pem, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
        f.flush()
        context.load_cert_chain(f"/proc/self/fd/{f.fileno()}")
    return context, cert.fingerprint(hashes.SHA256()).hex()


@contextlib.contextmanager
def viewer(host, announce, lifetime=120):
    context, pin = tls()
    secret = secrets.token_hex(16)
    expected = f"cpy1 {secret}\n".encode("ascii")
    with socket.socket() as server:
        server.bind((host, 0))
        server.listen(2)
        deadline = time.monotonic() + lifetime
        announce(f"cpyv/{host}/{server.getsockname()[1]}/{pin}/{secret}")
        while time.monotonic() < deadline:
            server.settimeout(max(.001, deadline - time.monotonic()))
            try:
                raw, _ = server.accept()
            except TimeoutError:
                break
            with raw, contextlib.ExitStack() as stack:
                try:
                    raw.settimeout(4)
                    stream = stack.enter_context(context.wrap_socket(raw, server_side=True))
                    ticket = bytearray()
                    while len(ticket) < len(expected):
                        data = stream.recv(len(expected) - len(ticket))
                        if not data:
                            break
                        ticket.extend(data)
                except OSError:
                    continue
                if time.monotonic() >= deadline or not hmac.compare_digest(ticket, expected):
                    continue
                server.close()
                stream.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                yield stream
                return
    raise Unavailable("Invite expired. Select the window again.")


def window_stream(streams):
    if len(streams) != 1 or streams[0][1].get("source_type") != 2:
        raise Unavailable("The desktop portal did not confirm a single window. Sharing cancelled.")
    node, details = streams[0]
    w, h = details.get("size", (1280, 720))
    if min(w, h) <= 0:
        raise Unavailable("The selected window has no visible area.")
    scale = min(1280 / max(w, h), 1)
    return node, max(16, int(w * scale) & ~1), max(16, int(h * scale) & ~1)


def select_window():
    from gi.repository import Gio, GLib
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    variant = GLib.Variant
    sender = bus.get_unique_name()[1:].replace(".", "_")

    def request(method, signature, *args, **options):
        token = "cpy" + secrets.token_hex(12)
        options["handle_token"] = variant("s", token)
        path = f"{PATH}/request/{sender}/{token}"
        loop = GLib.MainLoop()
        reply = []

        def response(conn, name, obj, interface, signal, value):
            reply.append(value.unpack())
            loop.quit()

        sub = bus.signal_subscribe(PORTAL, "org.freedesktop.portal.Request", "Response",
                                   path, None, Gio.DBusSignalFlags.NONE, response)
        try:
            result = bus.call_sync(PORTAL, PATH, CAST, method, variant(signature, (*args, options)),
                                   None, Gio.DBusCallFlags.NONE, 10000, None)
            if result.unpack()[0] != path:
                raise Unavailable("This desktop portal does not support window selection.")
            timeout = GLib.timeout_add_seconds(120, loop.quit)
            loop.run()
            if reply:
                GLib.source_remove(timeout)
            if not reply or reply[0][0]:
                raise Unavailable("Window selection cancelled or unavailable.")
            return reply[0][1]
        finally:
            bus.signal_unsubscribe(sub)

    session = request("CreateSession", "(a{sv})", session_handle_token=variant("s", "cpy" + secrets.token_hex(12)))["session_handle"]
    request("SelectSources", "(oa{sv})", session, types=variant("u", 2), multiple=variant("b", False))
    node, width, height = window_stream(request("Start", "(osa{sv})", session, "")["streams"])
    value, fds = bus.call_with_unix_fd_list_sync(
        PORTAL, PATH, CAST, "OpenPipeWireRemote", variant("(oa{sv})", (session, {})),
        None, Gio.DBusCallFlags.NONE, 10000, None, None)
    # Keep the bus connection alive for the session. Exiting the worker revokes it.
    return bus, fds.get(value.unpack()[0]), node, width, height


def packets(data, pts):
    config, frame = bytearray(), bytearray()
    key = False
    for nal in re.split(b"\x00\x00\x00?\x01", data):
        if not nal:
            continue
        kind = nal[0] & 31
        key |= kind == 5
        (config if kind in (7, 8) else frame).extend(b"\x00\x00\x00\x01" + nal)
    if config:
        yield struct.pack(">QI", 1 << 62, len(config)) + config
    if frame:
        yield struct.pack(">QI", (int(key) << 61) | pts, len(frame)) + frame


def gstreamer():
    import gi
    gi.require_version("Gst", "1.0")
    from gi.repository import Gst
    Gst.init(None)
    return Gst


def transmit(gst, stream, source, width, height):
    pipeline = gst.parse_launch(
        f"{source} ! queue max-size-buffers=2 leaky=downstream ! videoconvert ! videoscale ! "
        f"videorate ! video/x-raw,format=I420,width={width},height={height},pixel-aspect-ratio=1/1,framerate=30/1 ! "
        "x264enc name=enc tune=zerolatency speed-preset=veryfast key-int-max=30 bitrate=3000 byte-stream=true ! "
        "h264parse config-interval=-1 ! video/x-h264,stream-format=byte-stream,alignment=au ! "
        "appsink name=out sync=false max-buffers=2")
    sink = pipeline.get_by_name("out")
    encoder = pipeline.get_by_name("enc")
    try:
        stream.sendall(b"cpv1" + struct.pack(">QI", (1 << 63) | width, height))
        pipeline.set_state(gst.State.PLAYING)
        started = time.monotonic()
        first = None
        while True:
            if stream.pending() or select.select([stream], [], [], 0)[0]:
                rates = stream.recv(256)
                if not rates:
                    return
                if 1 <= rates[-1] <= 8:
                    encoder.set_property("bitrate", rates[-1] * 1000)
            sample = sink.emit("try-pull-sample", gst.SECOND // 4)
            if not sample:
                if pipeline.get_bus().pop_filtered(gst.MessageType.ERROR):
                    raise Unavailable("Video capture failed. Check PipeWire and H.264 support.")
                if sink.get_property("eos"):
                    return
                if first is None and time.monotonic() - started > 10:
                    raise Unavailable("No frames received. Keep the selected window visible.")
                continue
            buf = sample.get_buffer()
            if first is None:
                first = buf.pts
            for packet in packets(buf.extract_dup(0, buf.get_size()), max(0, buf.pts - first) // 1000):
                stream.sendall(packet)
    finally:
        pipeline.set_state(gst.State.NULL)


def run(host):
    if not private(host):
        raise Unavailable("Choose a private IPv4 address.")
    gst = gstreamer()
    missing = [key for key in ("pipewiresrc", "videoconvert", "videoscale", "videorate", "x264enc",
                               "h264parse", "appsink") if not gst.ElementFactory.find(key)]
    if missing:
        raise Unavailable("Missing GStreamer plugins · " + ", ".join(missing))
    bus, fd, node, w, h = select_window()
    with viewer(host, lambda code: print(code, flush=True)) as stream:
        print("Sharing the selected window · View only", flush=True)
        transmit(gst, stream, f"pipewiresrc fd={fd} path={node} do-timestamp=true", w, h)


if __name__ == "__main__":
    try:
        if sys.argv[1] == "addresses":
            print("\n".join(addresses()))
        else:
            # A crash or forced close of the GTK parent must end capture too.
            def watch_parent():
                sys.stdin.buffer.read(1)
                os._exit(0)
            threading.Thread(target=watch_parent, daemon=True).start()
            run(sys.argv[1])
    except Unavailable as error:
        print(error)
    except (ImportError, ValueError):
        print("Install Python GI, GStreamer introspection and python3-cryptography.")
    except (ConnectionError, TimeoutError, ssl.SSLError):
        print("Viewer disconnected.")
    except Exception:
        print("Could not share. Check the local address, desktop portal and PipeWire.")
