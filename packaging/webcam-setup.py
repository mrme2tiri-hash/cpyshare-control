"""Embedded in the desktop binary. Only local GTK setup can request installation."""
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import stat
import tempfile
import subprocess
import sys
import time

SYSTEM_PATH = "/usr/sbin:/usr/bin:/sbin:/bin"
CONTROL = Path("/dev/v4l2loopback")
DRIVER = "v4l2loopback"
MODULE = Path("/sys/module/v4l2loopback")
MISC = Path("/sys/class/misc/v4l2loopback")
STATIC = Path("/run/cpyshare-static-webcam.json")
VIRTUAL = Path("/sys/devices/virtual/video4linux")
MANAGERS = {
    "apt-get": ("v4l2loopback-utils", "v4l2loopback-dkms"),
    "dnf": ("v4l2loopback", "akmod-v4l2loopback"),
    "pacman": ("v4l2loopback-utils", "v4l2loopback-dkms"),
    "zypper": ("v4l2loopback-utils", "v4l2loopback-kmp-default"),
}


def system(command):
    return shutil.which(command, path=SYSTEM_PATH)


def helper_missing():
    for name in ("cpyshare-control", "tablet-gui"):
        launcher = Path("/usr/local/libexec") / (name + "-v4l2")
        core = Path(str(launcher) + "-core.py")
        action = "org.cpyshare.control" if name == "cpyshare-control" else "org.tabletgui"
        policy = Path("/usr/share/polkit-1/actions") / (action + ".v4l2.ensure.policy")
        files = (launcher, core, policy)
        if any(os.path.lexists(p) for p in files):
            if all(p.is_file() and not p.is_symlink() and p.stat().st_uid == 0
                   and not p.stat().st_mode & 0o022 for p in files) and os.access(launcher, os.X_OK):
                return False
            raise SystemExit("Incomplete or unsafe webcam helper. Run cpyshare-control-doctor on the PC. Existing files were left untouched.")
    return True


def packages(manager, kernel, tool, driver, headers):
    if not tool and not driver:
        return []
    if manager not in MANAGERS:
        raise SystemExit("Install v4l2loopback and v4l2loopback-ctl using your distribution, then retry.")
    utility, module = MANAGERS[manager]
    result = [utility] if tool else []
    if driver:
        if not re.fullmatch(r"[a-zA-Z0-9._+~-]+", kernel):
            raise SystemExit("Unknown kernel release. Install matching headers manually.")
        if not headers:
            if manager == "apt-get":
                result.append("linux-headers-" + kernel)
            elif manager == "dnf":
                result.append("kernel-devel-" + kernel)
            elif manager == "pacman":
                base = next((name for name in ("linux-lts", "linux-zen", "linux-hardened", "linux")
                             if kernel.endswith("-" + name.removeprefix("linux-"))
                             or (name == "linux" and "-arch" in kernel)), None)
                if not base:
                    raise SystemExit("Install matching Arch kernel headers first.")
                result.append(base + "-headers")
        if manager == "zypper" and not kernel.endswith("-default"):
            raise SystemExit("Install v4l2loopback for this openSUSE kernel first.")
        result.append(module)
    return result


def driver_mode():
    if CONTROL.exists():
        return "dynamic"
    if STATIC.exists() and MODULE.exists():
        return "reserved"
    if MISC.exists():
        raise SystemExit("Webcam control node missing. Check udev and reboot the PC.")
    if MODULE.exists() or STATIC.exists():
        raise SystemExit("Webcam driver already loaded without a usable output. Reboot and click Install Webcam before opening other camera apps. Check for automatic driver loading if this repeats.")
    modinfo = system("modinfo")
    if not modinfo:
        raise SystemExit("Install kmod to check the webcam driver.")
    result = subprocess.run([modinfo, "-F", "version", DRIVER], capture_output=True, text=True)
    if result.returncode:
        return "missing"
    # 0.12.x can omit MODULE_VERSION entirely. It only creates outputs at load time.
    version = result.stdout.strip()
    match = re.match(r"^(\d+)\.(\d+)", version)
    if not version or (match and tuple(map(int, match.groups())) < (0, 13)):
        return "static"
    return "dynamic"


def probe():
    mode = driver_mode()
    helper = mode not in ("static", "reserved") and helper_missing()
    tool = mode not in ("static", "reserved") and not os.access("/usr/bin/v4l2loopback-ctl", os.X_OK)
    load = mode != "reserved" and not CONTROL.exists()
    driver = mode == "missing"
    kernel = os.uname().release
    manager = next((m for m in MANAGERS if system(m)), None)
    wanted = packages(manager, kernel, tool, driver, Path("/lib/modules", kernel, "build").is_dir())
    if not os.access("/usr/bin/v4l2-ctl", os.X_OK):
        if not manager:
            raise SystemExit("Install v4l-utils with your distribution first.")
        wanted.append("v4l-utils")
    return dict(mode=mode, helper=helper, load=load, manager=manager, packages=wanted)


def execute(*args):
    binary = system(args[0])
    if not binary:
        raise SystemExit("Missing system tool: " + args[0])
    result = subprocess.run([binary, *args[1:]], stdin=subprocess.DEVNULL,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, errors="replace", env={"PATH": SYSTEM_PATH, "LANG": "C",
                            "HOME": "/root", "DEBIAN_FRONTEND": "noninteractive"})
    if result.returncode:
        hint = (" Check module signing and Secure Boot enrollment. A reboot may be required."
                if args[0] == "modprobe" else " Check your distribution repositories and kernel headers.")
        raise SystemExit(args[0] + " failed." + hint + "\n" + result.stdout.strip()[-360:])


def new_camera(previous, label):
    for entry in VIRTUAL.glob("video*"):
        if entry in previous or not re.fullmatch(r"video[0-9]+", entry.name):
            continue
        try:
            if (entry / "name").read_text().strip() != label:
                continue
            node = Path("/dev") / entry.name
            device = node.lstat()
            info = entry.stat()
            if stat.S_ISCHR(device.st_mode) and (entry / "dev").read_text().strip() == (
                    f"{os.major(device.st_rdev)}:{os.minor(device.st_rdev)}"):
                return dict(node=str(node), label=label, rdev=device.st_rdev,
                            sysfs_dev=info.st_dev, sysfs_ino=info.st_ino)
        except FileNotFoundError:
            continue


def reserve_camera(profile):
    uid = os.environ.get("PKEXEC_UID", "")
    if not re.fullmatch(r"[1-9][0-9]*", uid) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,127}", profile):
        raise SystemExit("Select a device and authorize webcam setup on the PC.")
    label = "cpyshare-" + secrets.token_hex(6)
    previous = set(VIRTUAL.glob("video*"))
    execute("modprobe", "--first-time", DRIVER, "devices=1", "exclusive_caps=1",
            "max_buffers=2", "card_label=" + label)
    for _ in range(30):
        identity = new_camera(previous, label)
        if identity:
            break
        time.sleep(0.1)
    else:
        raise SystemExit("No new cpyshare camera appeared. Check driver options and reboot before retrying.")
    record = dict(version=1, static=True, uid=int(uid), profile=profile, label=label,
                  boot_id=Path("/proc/sys/kernel/random/boot_id").read_text().strip(), identity=identity)
    with tempfile.NamedTemporaryFile(mode="w", dir=STATIC.parent) as stream:
        json.dump(record, stream)
        stream.flush()
        os.fchmod(stream.fileno(), 0o644)
        os.link(stream.name, STATIC)


def apply(plan, bundle, install, profile=""):
    if os.geteuid() != 0:
        raise SystemExit("Local administrator authentication required.")
    # Recompute after authorization. Never execute package names from the caller.
    current = probe()
    if plan != current:
        raise SystemExit("Webcam prerequisites changed. Check again before installing.")
    wanted = current["packages"]
    manager = current["manager"]
    if wanted:
        if manager == "apt-get":
            execute(manager, "update")
            execute(manager, "-y", "--no-remove", "--no-install-recommends", "install", *wanted)
        elif manager == "dnf":
            execute(manager, "-y", "install", *wanted)
            if "akmod-v4l2loopback" in wanted and system("akmods"):
                execute("akmods", "--kernels", os.uname().release, "--akmod", DRIVER)
        elif manager == "pacman":
            execute(manager, "-S", "--needed", "--noconfirm", *wanted)
        elif manager == "zypper":
            execute(manager, "--non-interactive", "install", *wanted)
    if not os.access("/usr/bin/v4l2-ctl", os.X_OK):
        raise SystemExit("The distribution did not provide /usr/bin/v4l2-ctl.")
    mode = current["mode"]
    if mode == "missing":
        mode = driver_mode()
        if mode == "missing":
            raise SystemExit("No driver built for the running kernel. Check DKMS and matching headers.")
    if mode == "static":
        reserve_camera(profile)
        return
    if mode == "reserved":
        return
    if not os.access("/usr/bin/v4l2loopback-ctl", os.X_OK):
        raise SystemExit("The distribution did not provide /usr/bin/v4l2loopback-ctl.")
    if current["load"] and not CONTROL.exists():
        execute("modprobe", DRIVER, "devices=0")
        for _ in range(30):
            if CONTROL.exists():
                break
            time.sleep(0.1)
        if not CONTROL.exists():
            raise SystemExit("Driver loaded without a control device. Check the installed driver version.")
    if current["helper"]:
        install(*(part.encode() for part in bundle))
