# Privacy and local data

## Settings and pairing

The Linux application stores profiles and settings in `~/.config/cpyshare-control/`. Profiles can include device names, USB serials, saved wireless addresses and a hash of the Android identifier. The hash helps the app check that a saved address still belongs to the same device.

The default companion pairing lasts for one PC session. For a pairing remembered for a fixed time or until revoked, Linux saves a token verifier, the pinned TLS certificate and private key, the device binding, APK digest, signing certificate fingerprint when verified, port and expiry under `~/.config/cpyshare-control/leases/` in private files. Keep this directory out of shared backups. The PC stores no reusable PIN or plaintext bearer token there. **Forget pairing**, device removal and uninstall remove the saved lease. Expired offline records may remain on disk until replaced or removed, and cannot reconnect. The Android companion uses Android Keystore when available and otherwise keeps session credentials in memory. Select **Disconnect** on the PC to end the link or **Forget this session** in the companion to discard the saved session on Android.

The optional PC dashboard grants a paired companion control of all saved profiles, including on-demand previews of other active mirrors and fullscreen touch control. Preview frames travel through the paired connection without being saved. Manual lock-screen input needs separate permission for other profiles. Each key passes through the PC to the selected mirror, so use only a trusted PC. The keypad does not save the PIN or password. On Linux, unverified ADB connections require confirmation because network observers may see each key. Prefer USB or verified Wireless debugging. Disable either permission in **Device settings → Companion**.

## Network safety

Prefer USB or Android Wireless debugging. Starting a mirror over USB can enable legacy ADB on port 5555 for automatic fallback. Legacy ADB traffic is unencrypted. Use it only on a secure private network you control. Avoid it on someone else’s Wi-Fi and on public, guest or shared networks.

Disconnecting the companion leaves Android debugging settings in place. Before joining an untrusted network, stop the mirror, disconnect the companion and turn off debugging on Android. See [connection and pairing security](audio-share.md#reconnecting-over-usb-and-wi-fi).

## Audio streaming

[Audio streaming](direct-audio.md) opens a temporary TLS listener on the Android sender’s private network address. Protect the invite and clear it from clipboard history after use. This mode does not save PCM or scan the network. Remote media controls are optional. Each direct capture needs fresh Android permission. The optional camera scanner processes QR frames on the receiving device and fills in the invite without using the clipboard. Tap **Connect** to start listening. CPU wake protection is opt-in. The app can show a recent process exit reason when Android exposes one.

The optional [Linux relay](../companion/tv/README.md) requires separately authorized ADB and prints a private single-use invite in the terminal. It opens a temporary TLS listener on the selected Linux address. Keep terminal scrollback and QR codes private. The TLS connection protects the receiver leg. It cannot encrypt legacy ADB traffic.

When listening recovery is enabled, the app keeps reusable source addresses, ports, playback options and mixer levels in private app storage. Stop clears the recovery record. It is excluded from settings backups and diagnostic exports.

## Sharing diagnostics

On Android, use **FAQ & Help → Save log** or **About → Save log**. Recent app events, network types, crash locations and audio statistics stay in two rotating private files (about 2 MiB total). The app only exports them when you choose a destination. The log excludes credentials, addresses, media titles and audio content.

Review logs and screenshots before opening a public issue. Remove personal identifiers, device addresses and pairing codes. Keep the following files private.

- Local device profiles, webcam settings, ADB keys and pairing data.
- The development keystore and any production signing keys. APK certificates are public and can link builds signed with the same key. Consider a separate release identity before distributing a production APK.
- Local logs, shell output, build directories, core dumps, USB serials, Wi-Fi addresses and screenshots showing real devices. Review screenshots and embedded metadata even when using a demo profile.
- The contents of the application data and configuration directories under your home folder.

Tests use synthetic names and documentation network ranges. Loopback addresses and protocol ports are part of the application. Device identifiers, addresses and profiles are read locally at runtime. Third-party tools including scrcpy and ADB can include real identifiers in their logs.


### Audio controls and TV setup

An authenticated listener on a supporting endpoint can request a media pause on interruption or Stop, and play after an interruption. This channel accepts fixed media controls only. Disable source requests in **Extra** as needed. Media controls can affect the active player on the source.

The mixer and Android media player can display the source’s current title, artist, embedded thumbnail, playback state and timing. These may appear on the lock screen. Direct ADB reads them on the authorized source. The helper accepts embedded images or local thumbnails from the player’s own exported provider without read permissions. It skips file and network URLs. It requests the label and launcher icon only for the package identified by the current media session. The listener caches these in memory for the connection. Fallback badges are drawn offline. Updated PC bridges forward selected media fields without artwork. Protect bridge invitations as anyone connected can see these fields and send playback commands.

**Android capture** works without ADB. When the sender enables remote media controls, the listener can use a saved Wireless debugging pairing for the same address to read current media details. This is on by default under **Extra → Use paired Wireless debugging for Android capture media info** and takes effect on connection. No notification access is needed. If the saved port changes, update the Wireless debugging connection and reconnect. Legacy addresses are never tried automatically. The media session report is text only. Embedded artwork is available through the media helper when the player supplies it.

The TV address QR contains only a private IPv4 address. ADB requires separate system approval and grants broad debugging access. Local ADB audio is an opt-in experiment. Android's connected-device foreground service uses the network-state permission for this mode. The app does not open a debugging port automatically. Changing legacy mode requires explicit confirmation and an already reachable local ADB daemon. Disable debugging on untrusted networks.
