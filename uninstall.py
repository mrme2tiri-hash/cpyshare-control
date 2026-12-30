#!/usr/bin/python3 -I
"""Remove cpyshare control from the current Linux desktop account."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys

GNOME_UUID = "panel@cpyshare-control.local"
BINARIES = (
    "cpyshare-control", "cpyshare-bridge", "cpyshare-companion", "cpyshare-control-doctor",
    "cpyshare-mic-instance", "cpyshare-mic-sidecar", "cpyshare-webcam-instance",
    "cpyshare-webcam-sidecar", "cpyshare-webcam-settings", "cpyshare-webcam-output",
    "cpyshare-audio-share", "cpyshare-uninstall",
)
UNITS = (
    "cpyshare-bridge.service", "cpyshare-companion.service", "cpyshare-audio-share.service",
    "cpyshare-scrcpy.service", "cpyshare-scrcpy@.service", "cpyshare-usb@.service",
    "cpyshare-mic@.service", "cpyshare-webcam@.service",
)
INSTANCE = re.compile(r"cpyshare-(?:scrcpy|usb|mic|webcam)@[A-Za-z0-9_-]+\.service")
PREVIEW = re.compile(r"cpyshare-webcam-preview-[A-Za-z0-9_-]+-[0-9a-f]+\.(?:timer|service)")
# Remove only the exact root-owned components shipped by this release.
WEBCAM = {
    "/usr/share/polkit-1/actions/org.cpyshare.control.v4l2.ensure.policy":
        "b7f90b1555a44c8449c7b0dc64a31aa47990b8ec5c1be8bf9273bcd560039bb7",
    "/usr/local/libexec/cpyshare-control-v4l2":
        "03750dcbab3d14d485bf83e5cabd01855aaa812a8b1f191c1cce1ef1a9bb5a91",
    "/usr/local/libexec/cpyshare-control-v4l2-core.py":
        "f2f065b3355726aaf0ac3c70681f0dcde01100ac606b6152082797ae37645818",
}
MANAGERS = {
    "dnf": ["dnf", "--setopt=clean_requirements_on_remove=False", "remove"],
    "apt-get": ["apt-get", "--no-auto-remove", "remove"],
    "pacman": ["pacman", "-R"],
    "zypper": ["zypper", "remove", "--no-clean-deps"],
}
# A receipt is user data, never a command. Exclude core OS components even
# when the installer had to request one of them.
OPTIONAL_PACKAGES = set("""
    gcc pkg-config pkgconf-pkg-config pkgconf libgtk-4-dev gtk4-devel gtk4
    libadwaita-1-dev libadwaita-devel libadwaita adb android-tools android-sdk-platform-tools-common jq gawk
    pulseaudio-utils libpulse v4l-utils v4l2loopback-utils v4l2loopback
    desktop-file-utils wmctrl pavucontrol scrcpy
""".split())


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def exists(path):
    return path.is_symlink() or path.exists()


def desktop_paths(home):
    def xdg(key, fallback):
        value = Path(os.environ.get(key, ""))
        return value if value.is_absolute() else home / fallback
    login = xdg("XDG_CONFIG_HOME", ".config") / "autostart/local.cpyshare.control.desktop"
    extension = xdg("XDG_DATA_HOME", ".local/share") / "gnome-shell/extensions" / GNOME_UUID
    return login, extension


def user_files(home, runtime, purge):
    """Plan exact paths and empty parent directories. Never glob ~/.local/bin."""
    config = home / ".config/cpyshare-control"
    units = home / ".config/systemd/user"
    share = home / ".local/share/cpyshare-control"
    state = home / ".local/state/cpyshare-control"
    lib = home / ".local/lib/cpyshare-control"
    paths = [home / ".local/bin" / name for name in BINARIES]
    paths.extend(units / name for name in UNITS)
    paths.append(config / "bridge.json")
    paths.extend([share / "live.jar", share / "cpyshare-companion.apk",
                  home / ".local/share/icons/hicolor/scalable/apps/local.cpyshare.control.svg",
                  home / ".local/share/applications/local.cpyshare.control.desktop",
                  home / ".local/share/dbus-1/services/local.cpyshare.control.service",
                  lib / "audio-share/as-cmd", lib / "audio-share/LICENSE"])
    dirs = [share, lib / "audio-share", lib / "bin", lib, state]
    leases = config / "leases"
    if not leases.is_symlink():
        paths.extend(p for p in leases.glob("*.json") if re.fullmatch(r"[a-zA-Z0-9_-]+[.]json", p.name))
        dirs.append(leases)
    login, extension = desktop_paths(home)
    if (login.is_file() and not login.is_symlink()
            and b"X-Cpyshare-Control-Managed=true" in login.read_bytes().splitlines()):
        paths.append(login)
    script = extension / "extension.js"
    if (not extension.is_symlink() and script.is_file() and not script.is_symlink()
            and script.read_bytes().startswith(b"// Installed by cpyshare control\n")):
        paths.extend([script, extension / "metadata.json"])
        dirs.append(extension)
    for folder in lib.glob("scrcpy-linux-x86_64-v*"):
        if re.fullmatch(r"scrcpy-linux-x86_64-v\d+\.\d+(?:\.\d+)?", folder.name):
            paths.extend(folder / name for name in
                         ("adb", "scrcpy", "scrcpy-server", "scrcpy.png", "disconnected.png", "LICENSE"))
            dirs.append(folder)
    for tool in ("adb", "scrcpy"):
        link = lib / "bin" / tool
        if link.is_symlink() and re.fullmatch(r"\.\./scrcpy-linux-x86_64-v[\d.]+/" + tool, os.readlink(link)):
            paths.append(link)
    # Also handle stale login links when the service manager is unavailable.
    wants = units / "graphical-session.target.wants"
    for path in wants.glob("cpyshare-*.service"):
        if path.is_symlink() and (path.name == "cpyshare-scrcpy.service" or INSTANCE.fullmatch(path.name)):
            paths.append(path)
    if runtime.is_dir() and runtime.stat().st_uid == os.getuid():
        paths.extend([runtime / "cpyshare-control-pair.env",
                      runtime / "cpyshare-control-companion/link.json",
                      runtime / "cpyshare-control-companion/link.tmp"])
        for path in (runtime / "cpyshare-control").glob("*.lock"):
            if re.fullmatch(r"(?:mic|webcam)-[A-Za-z0-9_-]+\.lock", path.name):
                paths.append(path)
        for path in (runtime / "cpyshare-control").glob("video-*.handoff"):
            if re.fullmatch(r"video-[A-Za-z0-9_-]+\.handoff", path.name):
                paths.append(path)
        dirs.extend([runtime / "cpyshare-control", runtime / "cpyshare-control-companion"])
    if purge:
        paths.extend(config / name for name in
                     ("env", "devices.json", "devices.before-remove.json", "devices.lock", "webcams.json", "webcams.lock"))
        paths.extend(state / f"packages.{name}" for name in MANAGERS)
        paths.append(state / "install-backups")
        dirs.append(config)
    paths = [p for p in paths if exists(p)]
    for path in paths:
        if path.parent.resolve() != path.parent:
            raise RuntimeError(f"Refusing to remove files through a linked directory: {path.parent}")
        if not path.is_symlink() and path.is_dir() and path != state / "install-backups":
            raise RuntimeError(f"Unexpected directory at {path}")
    return paths, sorted(dirs, key=lambda p: len(p.parts), reverse=True)


def service_plan():
    cmd = ["systemctl", "--user", "--no-pager", "--no-legend", "--plain"]
    stop, disable = [], []
    for query in ("list-units", "list-unit-files"):
        result = subprocess.run([*cmd, query, "cpyshare-*"], capture_output=True, text=True, timeout=15)
        if result.returncode:
            raise RuntimeError(result.stderr.strip() or "Cannot list user services.")
        for line in result.stdout.splitlines():
            fields = line.split()
            if len(fields) < 2:
                continue
            name = fields[0]
            if not (name in UNITS or INSTANCE.fullmatch(name) or PREVIEW.fullmatch(name)):
                continue
            if "@." in name:
                continue
            if query == "list-units" and len(fields) >= 3 and fields[2] not in ("inactive", "failed"):
                stop.append(name)
            if query == "list-unit-files" and fields[1] in ("enabled", "enabled-runtime"):
                disable.append(name)
    return stop, disable


def webcam_files():
    files = []
    for name, checksum in WEBCAM.items():
        path = Path(name)
        if not exists(path):
            continue
        for item in [*path.parents, path]:
            info = item.lstat()
            expected = stat.S_ISREG if item == path else stat.S_ISDIR
            if not expected(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o022:
                raise RuntimeError(f"Unsafe webcam component or directory: {item}")
        if digest(path) != checksum:
            raise RuntimeError(f"Webcam component differs from the packaged version: {path}")
        files.append(name)
    return files


def installed_packages(manager):
    query = {
        "apt-get": ["dpkg-query", "-W", "-f=${Package} ${db:Status-Status}\n"],
        "pacman": ["pacman", "-Qq"],
    }.get(manager, ["rpm", "-qa", "--qf", "%{NAME}\n"])
    result = subprocess.run(query, capture_output=True, text=True, timeout=60, check=True)
    if manager == "apt-get":
        return {line.split()[0] for line in result.stdout.splitlines() if line.endswith(" installed")}
    return set(result.stdout.splitlines())


def package_plan(state, tracked=True, include_pavucontrol=False):
    # A missing receipt is never evidence that this app installed a system package.
    mixer = "pavucontrol"
    found = False
    for manager, command in MANAGERS.items():
        receipt = state / f"packages.{manager}"
        names = set()
        if tracked and exists(receipt):
            if receipt.resolve() != receipt or not receipt.is_file() or receipt.stat().st_uid != os.getuid():
                raise RuntimeError(f"Unsafe package record: {receipt}")
            names = set(receipt.read_text().splitlines())
            if names - OPTIONAL_PACKAGES:
                print("Keeping unrecognized or core packages from the installation record.")
        if not names and (not include_pavucontrol or found or not shutil.which(manager)):
            continue
        installed = installed_packages(manager)
        candidates = names & OPTIONAL_PACKAGES & installed
        if include_pavucontrol and not found and mixer in installed:
            if mixer not in names:
                print("Explicitly including pavucontrol. It may have been installed independently.")
            candidates.add(mixer)
        if mixer in candidates:
            found = True
        if candidates:
            yield receipt if names else None, [*command, *sorted(candidates)]
    if include_pavucontrol and not found:
        print("No installed pavucontrol package found through the supported package managers.")
    elif tracked and not found and shutil.which(mixer):
        print("Keeping untracked pavucontrol. Add --remove-pavucontrol only if you want to remove it.")


def remove_packages(admin, receipt, command):
    manager = command[0]
    requested = set(command[len(MANAGERS[manager]):])
    subprocess.run([admin, *command], check=True)
    # Some package managers return success even when the user declines.
    remaining = requested & installed_packages(manager)
    if remaining:
        raise RuntimeError("Still installed: " + ", ".join(sorted(remaining)) +
                           ". Keeping the uninstall script and package records for retry.")
    if receipt is not None:
        receipt.unlink(missing_ok=True)


def remove_companion(serial, apk):
    """Pin one authorized ADB transport and one Android user for the whole operation."""
    package = "local.tablet.companion"
    if not apk.is_file() or apk.is_symlink():
        raise RuntimeError("The PC APK is missing. Remove the companion in Android Settings.")
    private = Path.home() / ".local/lib/cpyshare-control/bin/adb"
    adb = str(private) if private.is_file() else "adb"
    devices = subprocess.check_output([adb, "devices", "-l"], text=True, timeout=15)
    transports = []
    for line in devices.splitlines():
        parts = line.split()
        if parts[:2] == [serial, "device"]:
            transports.extend(field.split(":")[1] for field in parts[2:]
                              if re.fullmatch(r"transport_id:[0-9]+", field))
    if len(transports) != 1:
        raise RuntimeError("Check the exact authorized device in adb devices -l.")

    def shell(*args):
        return subprocess.check_output([adb, "-t", transports[0], "shell", *args],
                                       text=True, timeout=30).strip()

    user = shell("am", "get-current-user")
    if not re.fullmatch("[0-9]+", user):
        raise RuntimeError("Cannot identify the current Android user.")
    paths = shell("pm", "path", "--user", user, package).splitlines()
    base = next((p[8:] for p in paths if p.startswith("package:") and p.endswith("/base.apk")), "")
    if (not re.fullmatch(r"/data/app/[a-zA-Z0-9_~./+=-]+/base[.]apk", base) or ".." in base
            or shell("sha256sum", base).partition(" ")[0] != digest(apk)):
        raise RuntimeError("Companion APK does not match this PC. Use Android Settings to remove it.")
    if "Success" not in shell("pm", "uninstall", "--user", user, package).splitlines():
        raise RuntimeError("Android did not confirm removal. Check the device.")
    print("Removed the companion for the selected Android user.")


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--dry-run", action="store_true", help="show the plan without changing anything")
    parser.add_argument("--purge", action="store_true", help="also erase profiles, settings, backups and package records")
    parser.add_argument("--with-webcam", action="store_true", help="remove the system-wide webcam helper and policy")
    parser.add_argument("--android", metavar="SERIAL", help="also uninstall the matching APK for the current user on this ADB device")
    parser.add_argument("--remove-packages", action="store_true", help="review removal of tracked optional Linux packages")
    parser.add_argument("--remove-pavucontrol", action="store_true", help="explicitly include pavucontrol even without an installation record")
    parser.add_argument("--yes", "-y", action="store_true", help="skip the app confirmation only")
    args = parser.parse_args()
    if os.geteuid() == 0 or Path("/.flatpak-info").exists():
        parser.error("Use a desktop terminal outside Flatpak as your regular user.")
    home = Path.home().resolve(strict=True)
    if home == Path("/") or home.stat().st_uid != os.getuid():
        parser.error("Cannot verify your home directory.")
    runtime = Path(os.environ.get("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}"))
    state = home / ".local/state/cpyshare-control"
    files, dirs = user_files(home, runtime, args.purge)
    system = webcam_files() if args.with_webcam else []
    packages = list(package_plan(state, args.remove_packages, args.remove_pavucontrol))
    if not args.remove_packages and any(exists(state / f"packages.{m}") for m in MANAGERS):
        print("Keeping other tracked packages. Add --remove-packages to review them before uninstalling.")
    if args.remove_packages and not packages:
        print("No recorded optional packages. Earlier versions did not track system installs.")
    if not args.with_webcam and any(exists(Path(p)) for p in WEBCAM):
        print("Keeping the shared webcam helper. Use --with-webcam to remove it.")
    online = True
    try:
        stop, disable = service_plan()
    except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
        if not args.dry_run and (runtime / "systemd/private").is_socket():
            raise RuntimeError(f"Cannot check running user services. {error}") from error
        print(f"User services unavailable. Close all sessions before removal. {error}", file=sys.stderr)
        stop, disable, online = [], [], False
    if stop:
        print("Stop", *stop)
    if disable:
        print("Disable", *disable)
    for path in files:
        print("Remove", path)
    if system:
        print("Remove system-wide webcam support for all users", *system, sep="\n  ")
    if args.android:
        print(f"Remove the companion and its data for the current Android user on {args.android!r}.")
        print("Use USB or Android Wireless debugging. Legacy ADB is unencrypted.")
    for _, command in packages:
        print("Review package transaction", *command)
    if args.purge:
        print("Permanently erase the listed profiles, settings, backups and package records.")
    else:
        print("Keeping your profiles, settings and installation backups.")
    if not (files or stop or disable or system or packages or args.android):
        print("Nothing to remove.")
        return
    if args.dry_run:
        print("Preview only. Nothing was changed.")
        return
    if not args.yes and input("Continue with removal? [y/N] ").strip().lower() not in ("y", "yes"):
        print("Cancelled.")
        return

    if stop:
        subprocess.run(["systemctl", "--user", "stop", *stop], check=True)
    if args.android:
        remove_companion(args.android, home / ".local/share/cpyshare-control/cpyshare-companion.apk")
    if disable:
        subprocess.run(["systemctl", "--user", "disable", *disable], check=True)
    if system or packages:
        admin = shutil.which("sudo") or shutil.which("doas")
        if not admin:
            raise RuntimeError("Administrator steps require sudo or doas.")
        if system:
            subprocess.run([admin, "/usr/bin/rm", "-f", "--", *system], check=True)
            print("Reboot to clear remaining temporary webcam outputs.")
        for receipt, command in packages:
            # Always allow the native transaction review, even with --yes.
            remove_packages(admin, receipt, command)
    if desktop_paths(home)[1] / "extension.js" in files and shutil.which("gnome-extensions"):
        try:
            subprocess.run(["gnome-extensions", "disable", GNOME_UUID], timeout=5,
                           capture_output=True, check=True)
        except (OSError, subprocess.SubprocessError):
            print("Log out and back in to unload the GNOME extension.")
    for path in files:
        if path.parent.resolve() != path.parent:
            raise RuntimeError(f"Directory changed during removal: {path.parent}")
        if path == state / "install-backups" and not path.is_symlink() and path.is_dir():
            shutil.rmtree(path)
        else:
            path.unlink(missing_ok=True)
    for folder in dirs:
        if folder.resolve() == folder and folder.is_dir() and not any(folder.iterdir()):
            folder.rmdir()
    if online:
        subprocess.run(["systemctl", "--user", "daemon-reload"], check=True)
    apps = home / ".local/share/applications"
    if apps / "local.cpyshare.control.desktop" in files and shutil.which("update-desktop-database"):
        subprocess.run(["update-desktop-database", apps], check=True)
    print("Linux removal finished.")
    if not args.android:
        print("To remove the Android companion, use Android Settings → Apps → cpyshare control.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.SubprocessError, EOFError, KeyboardInterrupt) as error:
        sys.exit(f"Removal stopped. {error}")
