# Remove cpyshare control

Close the control panel and move any apps playing through **cpyshare Speakers** back to your normal audio output. Run the commands as your desktop user, outside a Flatpak terminal. Only the optional system-wide steps request administrator access.

## Copy the command from Linux

In **Preferences → Tools**, use **Copy uninstall command**. The app copies plain text and runs nothing. Paste it into a terminal and close the app before pressing Enter. **Preview only** adds `--dry-run`. The package review checkbox starts enabled. Turn it off to keep system packages.

The app-only command keeps pavucontrol. The package review includes it when the installer recorded it as newly installed. For an older install without a record, select **Include pavucontrol even without a record** or use `--remove-pavucontrol`. That option explicitly requests removal even if another app installed it. To request only this optional package alongside cpyshare, clear the general package review checkbox and leave the pavucontrol option checked.

```bash
~/.local/bin/cpyshare-uninstall --dry-run --remove-pavucontrol
```

Check the proposed transaction before confirming. The script rechecks the package inventory after removal. If a package is still present, it keeps the uninstaller and the corresponding receipt for retry.

## Choose what to remove

For current installations, the command is `~/.local/bin/cpyshare-uninstall`. For an older installation, use `./uninstall.py` from the latest checkout or [download the standalone script](../README.md#uninstall). All three accept the same options.

```bash
~/.local/bin/cpyshare-uninstall --dry-run
~/.local/bin/cpyshare-uninstall
```

The preview makes no changes. The second command lists what will be removed and asks for confirmation. Press **Enter** to cancel. The uninstaller removes itself, so include all the options you want in the same invocation. You can also run the standalone script again.

| Option | Effect |
| --- | --- |
| `--dry-run` | Preview the selected cleanup. No ADB connection, administrator action or deletion. |
| `--purge` | Permanently erase saved profiles, webcam settings, preferences, installation backups and package records. |
| `--android SERIAL` | Remove the matching Android companion and its data for the current Android user on one authorized device. |
| `--with-webcam` | Remove the system-wide cpyshare webcam allocator and its Polkit action for all users. |
| `--remove-packages` | Ask the Linux package manager to review removal of optional packages recorded as new during installation. |
| `--remove-pavucontrol` | Include the system pavucontrol package even without a receipt. |
| `--yes` | Skip the app confirmation. Package manager review and administrator authentication still apply. |

For example, to remove the desktop app and its saved data, preview the purge, check the paths, then run it without `--dry-run`.

```bash
~/.local/bin/cpyshare-uninstall --dry-run --purge
~/.local/bin/cpyshare-uninstall --purge
```

## Android companion

On each Android device, use **Settings → Apps → cpyshare control → Uninstall**. This works even after the Linux app is gone.

To include one device in the Linux uninstall, connect it before removing the desktop app. Prefer USB or Android Wireless debugging. Legacy ADB on port 5555 is unencrypted. Run `adb devices -l`, check the device, then replace `SERIAL` below with its exact first-column value.

```bash
~/.local/bin/cpyshare-uninstall --android SERIAL --purge
```

The script checks the ADB connection and compares the installed APK with the PC copy before removal. If the version differs or the PC copy is gone, use Android Settings. The script leaves ADB authorizations and Android debugging settings alone. Turn off debugging and forget the PC on Android if you no longer need them.

## System-wide webcam support

Only add `--with-webcam` if no other user needs the allocator. The uninstaller checks ownership, permissions and checksums before removing the two cpyshare allocator files and the Polkit policy. It leaves earlier Tablet GUI helpers and other virtual cameras alone. A reboot clears temporary loopback outputs and the runtime registry. The uninstaller leaves kernel modules and boot settings unchanged.

## Linux packages and files that remain

The standard uninstall stops the mirror, per-device capture services, preview timers, companion and Audio Share. It disables login startup and removes the user units, launcher, helpers, local APK and private ADB, scrcpy and Audio Share downloads. Run it in the logged-in desktop session so the services can release audio and camera resources.

New installations record directly requested Linux packages that were absent before installation. Use `--dry-run --remove-packages` to view candidates. If you also want a purge, include both flags in the final command so the package manager can read the records before they are erased.

**Review the complete transaction.** Other applications may now depend on those packages. Cancel if the package manager proposes removing anything you still use. The script never runs a blanket autoremove. Earlier installers did not keep package records, so the script cannot identify which shared packages they added.

To preview the most complete Linux cleanup, including system-wide webcam support and package review, run the following. Omit options you do not need, then repeat without `--dry-run` to proceed.

```bash
~/.local/bin/cpyshare-uninstall --dry-run --purge --with-webcam --remove-packages
```

Shared Rust and Cargo installations and caches, core system tools, ADB keys, Android signing keys, earlier Tablet GUI files, custom systemd overrides and source checkouts are preserved. A source build can leave a `target/` directory in the checkout. Use `cargo clean` there if you want to discard its build outputs.
