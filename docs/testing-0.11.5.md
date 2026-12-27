# Testing cpyshare control 0.11.5

The test branch builds GitHub Actions artifacts only. Extract each archive and
run `sha256sum -c SHA256SUMS` inside it before installing.

## Linux

Choose one x86_64 package for Ubuntu 24.04 or recent Fedora. The full variant
bundles the Audio Share server and license. Standard omits the server and
preserves any existing optional installation. The two packages conflict.

```sh
sudo apt install ./cpyshare-control_0.11.5-1_amd64.deb
# or on Fedora
sudo dnf install ./cpyshare-control-0.11.5-1.x86_64.rpm
```

For the full variant use `cpyshare-control-full` in the filename. Close
the old app first. Launch `/usr/bin/cpyshare-control` once as the desktop
user. This provisions the normal per-user services, helpers and launcher.
Replaced files are backed up under `~/.local/state/cpyshare-control/install-backups`.
Removing the system package leaves user files in place. To review cleanup,
run `~/.local/bin/cpyshare-uninstall --dry-run` before removing the package.
Rerun the normal source installer to go back to a checkout installation.

Use a current scrcpy and ADB with mDNS and pairing support. To install the
project's verified, app-local copies if needed, run
`/usr/bin/cpyshare-control --setup-android` as your desktop user.

1. In Device settings → Profile, open the address menu and select your phone's
   IP on the same trusted Wi-Fi. Saved names are hints. Check the IP on Android.
2. Open Wireless debugging → Pair device with pairing code on Android.
   Verify both ports against Android. Close and reopen the code dialog to
   check that the pairing port refreshes.
3. Enter the six-digit code and choose Pair. With a unique matching wireless
   endpoint, the app connects and saves it to the selected profile. If discovery
   is inconclusive, verify the port and use Connect & save manually.
4. Try switching addresses with two devices visible. The old code and ports
   should clear. Check that manual edits survive refresh and legacy 5555 is
   selected only on request.

## Android

The CI APK installs separately as **cpyshare test** with a temporary signing
key. It has separate data and may require fresh pairing. Keep the existing app
installed. To try another CI run, remove only the old test copy first.
The desktop's Install companion action still uses the trusted APK from 0.11.4.
Use the separate APK for standalone audio testing. A normal in-place update
requires the original signing key and a new pinned APK before release.

Under Extra → Audio processing, periodic synchronization defaults to seven
minutes. Use three minutes for a shorter check. Watch the queue and target
in diagnostics during steady playback, then try a pause, a manual sync, a
reconnection and two sources. Each source should reset independently.
A check requires four seconds of stable samples at least 120 ms above target.
Healthy playback should continue without a skip. The option is independent
of gradual automatic synchronization and sync once after connecting.
