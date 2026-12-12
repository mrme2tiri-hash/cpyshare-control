# Privacy and local data

## Settings and pairing

The Linux application stores profiles and settings in `~/.config/cpyshare-control/`. Profiles can include device names, USB serials, saved wireless addresses and a hash of the Android identifier. The hash helps the app check that a saved address still belongs to the same device.

The PC keeps its pairing secret in memory. The Android companion uses Android Keystore when available and otherwise keeps session credentials in memory. Select **Disconnect** on the PC to end the link or **Forget this session** in the companion to discard the saved session on Android.

## Network safety

Prefer USB or Android Wireless debugging. Starting a mirror over USB can enable legacy ADB on port 5555 for automatic fallback. Legacy ADB traffic is unencrypted. Use it only on a secure private network you control. Avoid it on someone else’s Wi-Fi and on public, guest or shared networks.

Disconnecting the companion leaves Android debugging settings in place. Before joining an untrusted network, stop the mirror, disconnect the companion and turn off debugging on Android. See [connection and pairing security](audio-share.md#reconnecting-over-usb-and-wi-fi).

## Sharing diagnostics

Review logs and screenshots before opening a public issue. Remove personal identifiers, device addresses and pairing codes. Keep the following files private.

- Local device profiles, webcam settings, ADB keys and pairing data.
- The development keystore and any production signing keys. APK certificates are public and can link builds signed with the same key. Consider a separate release identity before distributing a production APK.
- Local logs, shell output, build directories, core dumps, USB serials, Wi-Fi addresses and screenshots showing real devices. Review screenshots and embedded metadata even when using a demo profile.
- The contents of the application data and configuration directories under your home folder.

Tests use synthetic names and documentation network ranges. Loopback addresses and protocol ports are part of the application. Device identifiers, addresses and profiles are read locally at runtime. Third-party tools including scrcpy and ADB can include real identifiers in their logs.
