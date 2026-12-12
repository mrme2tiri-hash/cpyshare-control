#!/usr/bin/python3
"""Install the allocator and its dedicated Polkit action; no runtime allocation."""
import ast
import os
from pathlib import Path
import stat
import subprocess
import tempfile
import xml.etree.ElementTree as ET


def secure_directory(path):
    if not path.exists() and not path.is_symlink():
        secure_directory(path.parent)
        path.mkdir(mode=0o755)
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o022:
        raise SystemExit(f'Unsafe installation directory: {path}')


def main():
    if os.geteuid() != 0:
        raise SystemExit('Run through sudo after the allocator tests pass.')
    packaging = Path(__file__).resolve().parent
    core = (packaging / 'helpers/cpyshare-control-v4l2').read_bytes()
    launcher = (packaging / 'helpers/cpyshare-control-v4l2-launcher').read_bytes()
    policy = (packaging / 'polkit/org.cpyshare.control.v4l2.ensure.policy').read_bytes()
    install_allocator(core, launcher, policy)


def install_allocator(core, launcher, policy):
    if os.geteuid() != 0:
        raise SystemExit("Installing the webcam helper requires root.")
    ast.parse(core)
    if b'check_pkexec_caller(args.uid, os.environ)' not in core:
        raise SystemExit('Allocator caller verification is missing')
    if launcher != b'#!/bin/sh\nexec /usr/bin/python3 -I /usr/local/libexec/cpyshare-control-v4l2-core.py "$@"\n':
        raise SystemExit('Unexpected privileged launcher content')
    action = ET.fromstring(policy).find('action')
    if action is None or action.get('id') != 'org.cpyshare.control.v4l2.ensure':
        raise SystemExit('Unexpected Polkit action')
    values = {item.get('key'): item.text for item in action.findall('annotate')}
    if values != {
        'org.freedesktop.policykit.exec.path': '/usr/local/libexec/cpyshare-control-v4l2',
        'org.freedesktop.policykit.exec.argv1': 'ensure',
    }:
        raise SystemExit('Unexpected Polkit executable binding')
    defaults = action.find('defaults')
    if defaults is None or {item.tag: item.text for item in defaults} != {
        'allow_any': 'no', 'allow_inactive': 'no', 'allow_active': 'auth_admin'
    }:
        raise SystemExit('Unexpected authorization defaults')

    destinations = [
        (Path('/usr/local/libexec/cpyshare-control-v4l2-core.py'), core, 0o644),
        (Path('/usr/local/libexec/cpyshare-control-v4l2'), launcher, 0o755),
        (Path('/usr/share/polkit-1/actions/org.cpyshare.control.v4l2.ensure.policy'), policy, 0o644),
    ]
    for path, _, _ in destinations:
        secure_directory(path.parent)
        if path.exists() or path.is_symlink():
            raise SystemExit(f'Refusing to overwrite existing installation: {path}')

    created = []
    try:
        # Publish the policy last, after both root-owned executable components.
        for path, content, mode in destinations:
            fd, temporary = tempfile.mkstemp(prefix='.cpyshare-control-install-', dir=path.parent)
            try:
                os.fchmod(fd, mode)
                with os.fdopen(fd, 'wb') as stream:
                    stream.write(content)
                    stream.flush()
                    os.fsync(stream.fileno())
                os.link(temporary, path)
                created.append(path)
            finally:
                os.unlink(temporary)
    except Exception:
        for path in reversed(created):
            path.unlink(missing_ok=True)
        raise
    print('Installed root-owned allocator core, isolated launcher and dedicated Polkit action.')
    print('No outputs created; no services, module options or device permissions changed.')
    for path, _, _ in destinations:
        print(path)


if __name__ == '__main__':
    main()
