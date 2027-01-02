"""Inspect only local, same-user mirroring clients. Embedded by external.rs."""
import hashlib
import json
import os
from pathlib import Path
import re
import select
import signal
import subprocess
import sys


def processes():
    rows = {}
    for path in Path('/proc').iterdir():
        if not path.name.isdigit():
            continue
        try:
            if path.stat().st_uid != os.getuid():
                continue
            # SDL or a launcher may rename the main thread. Check the real
            # executable first and read arguments only for recognized clients.
            exe = os.path.basename(os.readlink(path / 'exe')).removesuffix(' (deleted)')
            if exe not in ('adb', 'scrcpy', 'cpyshare-control'):
                continue
            args = (path / 'cmdline').read_bytes().rstrip(b'\0').decode(errors='replace').split('\0')
            # A pre-instance login supervisor is a separate launcher. The
            # active per-device service must see it, but it must ignore itself.
            if (exe == "cpyshare-control" and int(path.name) != os.getppid()
                    and "--supervise" in args and "--device" not in args
                    and user_unit(int(path.name)).endswith("/cpyshare-scrcpy.service")):
                exe = "legacy-supervisor"
            fields = (path / 'stat').read_text().rsplit(')', 1)[1].split()
            rows[int(path.name)] = (exe, args[1:], int(fields[1]), fields[19])
        except (OSError, UnicodeError, IndexError):
            continue
    return rows


def serial(args):
    for i, arg in enumerate(args):
        if arg in ('-s', '--serial') and i+1 < len(args):
            return args[i+1]
        if arg.startswith(('--serial=', '--tcpip=')):
            return arg.split('=', 1)[1]
    return None


def endpoint(rows, pid, args):
    endpoints = {serial(a) for e, a, p, _ in rows.values()
                 if p == pid and e == 'adb' and serial(a)}
    if not endpoints:
        return serial(args)
    return next(iter(endpoints)) if len(endpoints) == 1 else None


def adb_reader(program):
    cache = {}

    def read(*args):
        if args not in cache:
            try:
                result = subprocess.run([program, *args], timeout=1.5, capture_output=True,
                                        text=True, check=True, stdin=subprocess.DEVNULL)
                cache[args] = result.stdout.strip()
            except (OSError, UnicodeError, subprocess.SubprocessError):
                cache[args] = ""
        return cache[args]
    return read


def identity(read, device, endpoint):
    # Same profile-bound digest as companion/connect.py. Never change the
    # stored USB field: doing that would invalidate wireless pairing.
    for command, pattern in [(("settings", "get", "secure", "android_id"), r"[0-9a-fA-F]{16}"),
                             (("getprop", "ro.serialno"), r"[a-zA-Z0-9_.-]{5,}")]:
        value = read("-s", endpoint, "shell", *command)
        if (re.fullmatch(pattern, value) and value.lower() not in ("unknown", "null", "0123456789abcdef")
                and value.strip("0")):
            return hashlib.sha256(json.dumps([device, [command[0], value]]).encode()).hexdigest()
    return ""


def hardware(read, endpoint):
    for prop in ("ro.serialno", "ro.boot.serialno"):
        value = read("-s", endpoint, "shell", "getprop", prop)
        if (re.fullmatch(r"[a-zA-Z0-9_.-]+", value) and value.strip("0")
                and value.lower() not in ("unknown", "null", "0123456789abcdef")):
            return value
    return ""


def resolve(rows, profile, read):
    """Match only authorized, live aliases. Never match by model, IP prefix or device count."""
    saved = profile.get("USB", "")
    pin = profile.get("COMPANION_ID", "")
    targets = {profile.get(k) for k in ("USB", "LAST_WIFI", "WIFI", "LEGACY_ADDR",
                                        "WIRELESS_ADDR", "LAST_CONNECT")} - {"", None}
    online = {}
    tids = {}
    listing = read("devices", "-l") or read("devices")
    for line in listing.splitlines():
        fields = line.split()
        if len(fields) >= 2 and fields[1] == "device":
            online[fields[0]] = fields[2:]
            for item in fields[2:]:
                if item.startswith("transport_id:"):
                    tids[item.split(":", 1)[1]] = fields[0]

    wired = set()
    for name, fields in online.items():
        if ":" in name or "_adb-tls-" in name or name.startswith("emulator-"):
            continue
        if (name == saved or any(f.startswith("usb:") for f in fields)
                or read("-s", name, "get-devpath").startswith("usb:")
                or read("-d", "get-serialno") == name):
            wired.add(name)

    # Convert transport selectors into concrete serials before inspecting
    # parent/child pairs. An explicit adb shell child takes precedence.
    wireless = {name for name in online if ":" in name or "_adb-tls-" in name}
    bound = {}
    for pid, (exe, args, parent, start) in rows.items():
        if exe == "adb" and args[:1] == ["-t"] and len(args) > 1 and args[1] in tids:
            args = ["-s", tids[args[1]], *args[2:]]
        elif exe == "scrcpy" and not serial(args):
            if ("-d" in args or "--select-usb" in args) and len(wired) == 1:
                args = ["-s", next(iter(wired)), *args]
            elif ("-e" in args or "--select-tcpip" in args) and len(wireless) == 1:
                args = ["-s", next(iter(wireless)), *args]
        bound[pid] = exe, args, parent, start

    # Limit device queries to possible cables and actual external stream clients.
    candidates = set() if saved else set(wired)
    for pid, (exe, args, parent, _) in bound.items():
        owner = bound.get(parent, ("", []))
        if exe == "scrcpy" and owner[0] != "cpyshare-control":
            candidates.add(endpoint(bound, pid, args))
        elif exe == "adb" and args[2:4] in (["exec-out", "screenrecord"], ["shell", "screenrecord"]):
            candidates.add(serial(args))
    candidates.intersection_update(online)
    if pin:
        if saved in wired:
            candidates.add(saved)
        for name in candidates:
            if identity(read, profile["id"], name) == pin:
                targets.add(name)
            else:
                targets.discard(name)
    elif saved:
        # Reject a stale saved IP if it now belongs to a different device.
        for name in candidates - {saved}:
            reported = hardware(read, name)
            if reported == saved:
                targets.add(name)
            elif reported:
                targets.discard(name)
    elif candidates - targets:
        # A Wi-Fi-only profile without a companion needs a live saved endpoint
        # as an anchor. Conflicting saved endpoints cannot identify a cable.
        anchors = {hardware(read, n) for n in targets & online.keys()} - {""}
        if len(anchors) == 1:
            anchor = next(iter(anchors))
            for name in candidates - targets:
                if (name == anchor and name in wired) or hardware(read, name) == anchor:
                    targets.add(name)
    cables = targets & wired
    usb = saved if saved in cables else ""
    if not saved and len(cables) == 1:
        usb = next(iter(cables))
    return bound, targets, usb


def streams(rows, targets, stopping=False):
    for pid, (exe, args, parent, start) in rows.items():
        owner = rows.get(parent, ('', []))
        if owner[0] == 'cpyshare-control' and '--supervise' in owner[1]:
            continue
        if exe == 'scrcpy':
            # Even an unqualified scrcpy normally has a serial-qualified adb shell child.
            if endpoint(rows, pid, args) not in targets:
                continue
            if any(a.startswith(('--list-', '--window-title=cpyshare · ')) for a in args):
                continue
            if any(a.startswith(('--video-source=camera', '--audio-source=mic', '--v4l2-sink')) for a in args):
                if stopping:
                    yield pid, start, {}
                continue
            if "--window-title=cpyshare PC audio bridge" in args:
                continue
            flags = set(args)
            video = not flags.intersection(('--no-video','--no-video-playback','--no-playback','--no-window','-N'))
            audio = not flags.intersection(('--no-audio','--no-audio-playback','--no-playback','-N'))
            if not (video or audio):
                continue
            state = dict(video=video, playback=audio, duplicate='--audio-dup' in flags)
            if video:
                state.update(fullscreen=bool(flags & {'-f','--fullscreen'}),
                             borderless='--window-borderless' in flags,
                             cursor=bool(flags & {'-M','--mouse=uhid','--mouse=aoa'}),
                             screen=not flags.intersection(('-S','--turn-screen-off')))
            yield pid, start, state
        elif exe == 'adb' and owner[0] != 'scrcpy' and serial(args) in targets:
            if args[:1] == ['-s'] and args[2:4] in (['exec-out','screenrecord'], ['shell','screenrecord']) and args[-1:] == ['-']:
                yield pid, start, dict(video=True, playback=False)


def desired(mode, state):
    if mode == 'video':
        return state.get('video')
    if mode == 'audio':
        return state.get('playback') and not state.get('video')
    return mode == 'stop'


def user_unit(pid):
    # Only dedicated scrcpy user services. Never stop a login session, a
    # terminal scope, a system service or a general-purpose application.
    try:
        for line in Path(f"/proc/{pid}/cgroup").read_text().splitlines():
            if line.startswith("0::"):
                group = line[3:]
                name = group.rsplit("/", 1)[-1]
                if (f"/user@{os.getuid()}.service/" in group
                        and re.fullmatch(r"(?:[a-zA-Z0-9_][a-zA-Z0-9_.-]*-)?scrcpy(?:@[a-zA-Z0-9_.-]+)?[.]service", name)):
                    return group
    except OSError:
        pass
    return ""


def service_members(group):
    name = group.rsplit("/", 1)[-1]
    result = subprocess.run(["systemctl", "--user", "show", "--property=ControlGroup,MainPID", name],
                            capture_output=True, text=True, timeout=3, check=True)
    props = dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)
    if props.get("ControlGroup") != group:
        return set(), 0
    directory = Path("/sys/fs/cgroup") / group.lstrip("/")
    if any(p.is_dir() for p in directory.iterdir()):
        return set(), 0
    return set(map(int, (directory / "cgroup.procs").read_text().split())), int(props.get("MainPID", 0))


def dedicated(rows, members, main, allowed):
    # A wrapper script and the scrcpy clients' own ADB children can share the
    # unit. A different mirror, adb server, shell or transfer rules it out.
    if not main or not (members & allowed) or main not in members:
        return False
    for pid in members - allowed:
        exe, _, parent, _ = rows.get(pid, ("", [], 0, ""))
        if pid == main and exe not in ("adb", "scrcpy"):
            continue
        if exe == "adb" and parent in allowed and rows[parent][0] == "scrcpy":
            continue
        return False
    return True


def stop_units(rows, matches, groups, mode):
    wanted = {pid for pid, _, state in matches if desired(mode, state)}
    allowed = set(wanted)
    if mode == "video":
        # The confirmation covers playback tied to the same launcher.
        allowed.update(pid for pid, _, state in matches if state.get("playback"))
    for group in {groups[p] for p in wanted} - {""}:
        try:
            members, main = service_members(group)
            if not dedicated(rows, members, main, allowed):
                continue
            fresh = processes()
            if any(fresh.get(p) != rows[p] or user_unit(p) != group for p in members & allowed):
                continue
            subprocess.run(["systemctl", "--user", "stop", group.rsplit("/", 1)[-1]],
                           check=True, timeout=12, capture_output=True)
        except (OSError, ValueError, subprocess.SubprocessError):
            # A unit can vanish between inspection and Stop. Still try every
            # confirmed client below, with the original start time and pidfd.
            continue


def main():
    mode, expected, program = sys.argv[1:]
    profile = json.load(sys.stdin)
    read = adb_reader(program)
    rows, targets, usb = resolve(processes(), profile, read)
    matches = list(streams(rows, targets, stopping=mode == 'stop'))
    result = dict(usb=usb, options={}, videos="", serial="", bundled=False, separate=False)
    groups = {pid: user_unit(pid) for pid, _, _ in matches}
    video_groups = {groups[p] for p, _, state in matches if state.get("video")} - {""}
    videos = []
    for pid, start, state in matches:
        for key, value in state.items():
            result['options'][key] = result['options'].get(key, False) or value
        if state.get('video'):
            videos.append(f"{pid}-{start}")
            result['serial'] = endpoint(rows, pid, rows[pid][1])
            result['bundled'] |= state['playback']
        elif state.get('playback'):
            if groups[pid] in video_groups:
                result['bundled'] = True
            else:
                result['separate'] = True
            if not result['serial']:
                result['serial'] = endpoint(rows, pid, rows[pid][1])
    result['videos'] = ','.join(sorted(videos))
    if mode == 'video' and (not expected or expected != result['videos']):
        sys.exit("The external mirror changed. Check the current video and try again.")
    if mode in ("video", "audio", "stop"):
        stop_units(rows, matches, groups, mode)
    incomplete = False
    for pid, start, state in matches:
        if not desired(mode, state):
            continue
        try:
            fd = os.pidfd_open(pid)
            try:
                checked, verified, _ = resolve(processes(), profile, read)
                current = streams(checked, targets & verified, stopping=mode == 'stop')
                if any(p == pid and stamp == start and desired(mode, flags)
                       for p, stamp, flags in current):
                    signal.pidfd_send_signal(fd, signal.SIGTERM)
                    poll = select.poll()
                    poll.register(fd, select.POLLIN)
                    if not poll.poll(3000):
                        incomplete = True
            finally:
                os.close(fd)
        except ProcessLookupError:
            pass
        except PermissionError:
            incomplete = True
    if incomplete:
        sys.exit("The external stream did not exit. Check its launcher and try again.")
    print(json.dumps(result))


if __name__ == '__main__':
    main()
