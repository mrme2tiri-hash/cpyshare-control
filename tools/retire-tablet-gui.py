#!/usr/bin/env python3
"""Fedora: preview by default. --apply retires the standalone tablet-gui install."""
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

os.umask(0o077)
if os.geteuid() == 0 or sys.argv[1:] not in ([], ["--apply"]):
    sys.exit("Run as your normal desktop user: python3 retire-tablet-gui.py [--apply]")
home = Path.home().resolve()
units = home / ".config/systemd/user"
if not (home / ".local/bin/cpyshare-control").is_file() or not (home / ".config/cpyshare-control/devices.json").is_file():
    sys.exit("Install and configure cpyshare control first.")
def ctl(*args):
    return subprocess.check_output(["systemctl", "--user", "--no-pager", "--no-legend", *args], text=True)
pattern = re.compile(r"tablet-(?:(?:mic|webcam|scrcpy|audio)(?:@[A-Za-z0-9_-]*)?|companion|audio-share|usb-plug)\.service")
stop, disable = set(), set()
for query in ["list-units", "list-unit-files"]:
    for line in ctl(query, "--all", "tablet-*").splitlines():
        parts = line.split()
        if len(parts)<2 or not pattern.fullmatch(parts[0]) or "@." in parts[0]:
            continue
        name = parts[0]
        if query == "list-units" and len(parts)>2 and parts[2] not in ("inactive","failed"):
            stop.add(name)
        if query == "list-unit-files" and parts[1] in ("enabled","enabled-runtime"):
            disable.add(name)
paths = set()
def add(p):
    if not os.path.lexists(p):
        return
    if p.parent.resolve() != p.parent:
        sys.exit(f"Review redirected parent before proceeding: {p}")
    paths.add(p)
for p in units.glob("tablet-*.service"):
    if pattern.fullmatch(p.name):
        add(p)
for p in units.glob("*.wants/tablet-*.service"):
    if p.is_symlink() and pattern.fullmatch(p.name):
        add(p)
for name in """tablet-gui tablet-gui-doctor tablet-companion tablet-audio-share
tablet-mic-sidecar tablet-mic-instance tablet-webcam-sidecar tablet-webcam-instance
tablet-webcam-settings tablet-webcam-output start-tablet-scrcpy reset-tablet-usb
start-tablet-audio start-tablet-mic start-tablet-webcam""".split():
    add(home / ".local/bin" / name)
for path in [".config/tablet-gui", ".local/state/tablet-gui", ".local/lib/tablet-gui",
             ".local/share/tablet-gui/tablet-companion.apk",
             ".local/share/applications/local.tablet.gui.desktop",
             ".config/autostart/local.tablet.gui.desktop"]:
    add(home / path)
for path in (home / ".config/autostart").glob("*.desktop"):
    if not path.name.startswith("local.cpyshare.") and path.is_file() and re.search(
            r'^Exec=.*?/\.local/bin/(?:tablet-gui|start-tablet-scrcpy|reset-tablet-usb)(?:["\s]|$)',
            path.read_text(errors="ignore"), re.M):
        add(path)
# Refuse to move files used through a symlink by the new installation.
for folder in [home/".local/bin", units, home/".config", home/".local/lib", home/".local/share"]:
    for root in folder.glob("*cpyshare*"):
        for p in [root, *root.rglob("*")]:
            if p.is_symlink() and any(p.resolve().is_relative_to(old) for old in paths):
                sys.exit(f"Shared link detected. Preserving installation: {p}")
old_audio = home / ".local/lib/tablet-gui/audio-share/as-cmd"
if old_audio.exists() and not (home / ".local/lib/cpyshare-control/audio-share/as-cmd").exists():
    sys.exit("Run ./install.sh first so cpyshare can copy the existing Audio Share server.")
rules = []
for rule in Path("/etc/udev/rules.d").glob("*.rules*"):
    if not rule.is_file() or rule.is_symlink():
        continue
    try:
        lines = [s for s in rule.read_text(errors="replace").splitlines() if s.strip() and not s.lstrip().startswith("#")]
    except PermissionError:
        print("Review unreadable rule:", rule)
        continue
    if any("tablet-usb-plug.service" in s for s in lines):
        if len(lines)==1 and re.fullmatch(r'\s*ACTION=="add",\s*SUBSYSTEM=="usb",\s*ATTR\{idVendor\}=="[0-9a-fA-F]{4}",\s*ATTR\{idProduct\}=="[0-9a-fA-F]{4}",\s*TAG\+="systemd",\s*ENV\{SYSTEMD_USER_WANTS\}\+="tablet-usb-plug.service"\s*',lines[0]):
            rules.append(rule)
        else:
            print("Mixed or unrecognized rule, review manually:", rule)
print("Stop:", *sorted(stop))
print("Disable:", *sorted(disable))
for path in sorted(paths): print("Archive:", path)
for rule in rules: print("Archive system rule:", rule)
for rc in (".bashrc", ".bash_aliases", ".zshrc", ".profile"):
    file = home / rc
    if file.is_file() and re.search(r"tablet-start|tablet-usb-reset|start-tablet-scrcpy|reset-tablet-usb", file.read_text(errors="ignore")):
        print("Review legacy aliases in", file, "(shell files left intact)")
print("Keeping signing keys, shared webcam support, ADB, packages and cpyshare files.")
if not sys.argv[1:]:
    print("Preview only. Use --apply after reviewing.")
    sys.exit(0)
if not (paths or rules or stop or disable):
    sys.exit(0)
if input("Type RETIRE to continue: ") != "RETIRE":
    sys.exit("Cancelled")
if rules:
    root = subprocess.check_output(["sudo","mktemp","-d","/etc/udev/retired-tablet.XXXXXXXX"],text=True).strip()
    print("System backup:",root)
    for rule in rules:
        subprocess.run(["sudo","mv","--",str(rule),root+"/"],check=True)
    subprocess.run(["sudo","udevadm","control","--reload-rules"],check=True)
if stop: ctl("stop", *sorted(stop))
if disable: ctl("disable", *sorted(disable))
backup = Path(tempfile.mkdtemp(prefix="retired-tablet-", dir=home))
print("Personal backup:", backup)
for p in sorted(paths):
    if not os.path.lexists(p): continue
    target = backup / p.relative_to(home)
    target.parent.mkdir(parents=True,exist_ok=True)
    shutil.move(str(p),str(target))
ctl("daemon-reload")
if (home / ".local/share/applications").is_dir() and shutil.which("update-desktop-database"):
    subprocess.run(["update-desktop-database",str(home/".local/share/applications")],check=False)
print("Legacy installation retired. Keep the backup until USB mirroring has been tested.")
