#!/usr/bin/env python3
"""Read Android service diagnostics on the listening device without changing settings."""
import argparse
import re
import subprocess
import sys
import time
from datetime import datetime, timezone

PACKAGE = "local.tablet.companion"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("-s", "--serial", help="ADB serial of the listener if multiple devices are connected")
    parser.add_argument("--watch", action="store_true", help="sample foreground state for 80 seconds before reading recent logs")
    args = parser.parse_args()
    adb = ["adb"] + (["-s", args.serial] if args.serial else [])

    def shell(*command):
        result = subprocess.run(adb + ["shell", *command], capture_output=True, timeout=20,
                                encoding="utf-8", errors="replace")
        if result.returncode:
            print("Unavailable:", command[0])
            return ""
        return result.stdout.strip()

    if not shell("pm", "path", PACKAGE).startswith("package:"):
        sys.exit("Select the authorized listening device with -s SERIAL. Check adb devices.")
    print("Listener Android API", shell("getprop", "ro.build.version.sdk"))
    print("Standby bucket", shell("am", "get-standby-bucket", PACKAGE))
    for op in ("RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "START_FOREGROUND"):
        print(op, shell("cmd", "appops", "get", PACKAGE, op))
    print("Battery exemption", PACKAGE in shell("dumpsys", "deviceidle", "whitelist"))
    start = time.monotonic()
    for elapsed in (range(0, 81, 5) if args.watch else [0]):
        time.sleep(max(0, start + elapsed - time.monotonic()))
        info = shell("dumpsys", "activity", "services", PACKAGE + "/.DirectAudioService")
        flags = re.findall(r"(?:isForeground|foregroundId|foregroundServiceType|startRequested|stopIfKilled|restartCount)=[A-Za-z0-9]+", info)
        print(datetime.now(timezone.utc).isoformat(timespec="seconds"),
              " ".join(flags) or ("service present" if "ServiceRecord{" in info else "service not found"), flush=True)

    print("Recent Android events (device local time). Review before sharing.")
    lines = shell("logcat", "-d", "-b", "system", "-b", "events", "-v", "threadtime", "-t", "10000")
    found = False
    for line in lines.splitlines():
        if PACKAGE not in line or not re.search(r"service|kill|restrict|background|idle|freeze|stop|foreground|am_proc_died", line, re.I):
            continue
        if not re.search(r"ActivityManager|am_\w+|PowerKeeper|Oplus|Battery|DeviceIdle|AppStandby|ProcessManager", line, re.I):
            continue
        print(re.sub(r"(?:\d{1,3}\.){3}\d{1,3}", "[address]", line)[:450])
        found = True
    if not found:
        print("No matching events available. Android may restrict or rotate these logs.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, subprocess.TimeoutExpired):
        sys.exit("ADB unavailable or timed out. Check adb devices.")
