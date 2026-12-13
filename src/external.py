"""Inspect only local, same-user mirroring clients. Embedded by external.rs."""
import json
import os
from pathlib import Path
import signal
import sys


def processes():
    rows = {}
    for path in Path('/proc').iterdir():
        if not path.name.isdigit():
            continue
        try:
            if path.stat().st_uid != os.getuid():
                continue
            name = (path / 'comm').read_text().strip()
            if name not in ('scrcpy', 'adb', 'cpyshare-contro'):
                continue
            args = (path / 'cmdline').read_bytes().rstrip(b'\0').decode().split('\0')
            exe = os.path.basename(os.readlink(path / 'exe')).removesuffix(' (deleted)')
            if exe not in ('adb', 'scrcpy', 'cpyshare-control'):
                continue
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


def streams(rows, targets, stopping=False):
    for pid, (exe, args, parent, start) in rows.items():
        owner = rows.get(parent, ('', []))
        if owner[0] == 'cpyshare-control' and '--supervise' in owner[1]:
            continue
        if exe == 'scrcpy':
            # Even an unqualified scrcpy normally has a serial-qualified adb shell child.
            endpoints = {serial(a) for e,a,p,_ in rows.values()
                         if p == pid and e == 'adb' and serial(a)}
            if not endpoints and serial(args):
                endpoints.add(serial(args))
            if len(endpoints) != 1 or not endpoints <= targets:
                continue
            if any(a.startswith('--list-') for a in args):
                continue
            if any(a.startswith(('--video-source=camera', '--audio-source=mic', '--v4l2-sink')) for a in args):
                if stopping:
                    yield pid, start, {}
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


def main():
    targets = set(sys.argv[2:])
    combined = {}
    for pid, start, state in streams(processes(), targets, stopping=sys.argv[1] == 'stop'):
        for key, value in state.items():
            combined[key] = combined.get(key, False) or value
        if sys.argv[1] == 'stop':
            try:
                fd = os.pidfd_open(pid)
                try:
                    if any(p == pid and stamp == start for p, stamp, _ in streams(processes(), targets, stopping=sys.argv[1] == 'stop')):
                        signal.pidfd_send_signal(fd, signal.SIGTERM)
                finally:
                    os.close(fd)
            except ProcessLookupError:
                pass
    print(json.dumps(combined))


if __name__ == '__main__':
    main()
