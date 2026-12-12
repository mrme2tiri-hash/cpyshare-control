"""Embedded in the desktop binary. Only local GTK setup can request installation."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

SYSTEM_PATH = "/usr/sbin:/usr/bin:/sbin:/bin"
CONTROL = Path("/dev/v4l2loopback")
DRIVER = "v4l2loopback"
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


def probe():
    helper = helper_missing()
    tool = not os.access("/usr/bin/v4l2loopback-ctl", os.X_OK)
    load = not CONTROL.exists()
    if load and Path("/sys/module/v4l2loopback").exists():
        raise SystemExit("The loaded driver has no control device. Check the v4l2loopback version and reboot after updating it.")
    modinfo = system("modinfo")
    driver = load and not (modinfo and subprocess.run(
        [modinfo, DRIVER], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0)
    kernel = os.uname().release
    manager = next((m for m in MANAGERS if system(m)), None)
    wanted = packages(manager, kernel, tool, driver, Path("/lib/modules", kernel, "build").is_dir())
    if not os.access("/usr/bin/v4l2-ctl", os.X_OK):
        if not manager:
            raise SystemExit("Install v4l-utils with your distribution first.")
        wanted.append("v4l-utils")
    return dict(helper=helper, load=load, manager=manager, packages=wanted)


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


def apply(plan, bundle, install):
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
