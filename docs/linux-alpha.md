# cpyshare Linux Alpha

Extract the Linux x86-64 archive and run `./start-alpha` inside it. The portable launcher uses a separate GTK application ID. You can keep stable installed. This build uses your existing GTK 4 and libadwaita libraries. Debian 13 or a comparable recent distribution is recommended.

The archive includes upstream scrcpy 5.0.1 and its matching server. You can also build from source with `cargo build --locked` and run `target/debug/cpyshare-control --windows-alpha` with scrcpy 5 and ADB installed.

## Separate Android desktop

Install the included cpyshare-desktop-alpha.apk on the Android device (Android 10 or later). Open cpyshare Desktop on the tablet to optionally grant Display over other apps before connecting. On Linux choose Desktop → Android desktop. The helper supplies a searchable app grid and recent app shortcuts. Without overlay permission the taskbar stays inside the launcher. Use Back to return from an app. Android may restrict overlays, move an existing task or prevent launching on a secondary display. This does not change your default Home app or enable freeform windowing.

While connection health is visible, Linux checks the window flags on active displays. A warning indicates a visible window marked secure. Some Android versions omit these flags and protected media can be black without a warning. Only the warning is retained.

## Try iDroid

1. On Android, install iDroid and enable **Settings → Desktop on a computer**. Leave iDroid installed and enabled.
2. Connect the device with USB debugging and accept the authorization prompt. For Wi-Fi, open Wireless debugging. Enter the IP and pair with the six-digit code and temporary pairing port, or scan the pairing QR. Then enter the regular connection port from the Wireless debugging main screen and choose **Connect**.
3. Select the device, open **Desktop**, choose **iDroid · Desktop on a computer**, and leave **Adaptive** selected. Open the desktop. Right Alt releases the mouse. Right Alt + F toggles fullscreen. Resize the window to check that Android reflows.
4. Try H.264 at 8 Mbps if HEVC at 40 Mbps produces a blank window or lags. The 2560 × 1808 preset matches the example iDroid command. Fixed presets disable live resizing. Forward audio only if you want Android playback redirected to this computer. It can interrupt another capture.

Adaptive opens in a regular window at 75% of the monitor dimensions by default. It uses the full monitor dimensions when you select **Start in fullscreen**. The initial size calculation caps the longest edge at 3840 pixels. The display follows the scrcpy window using flex display. Android may limit the available sizes. Older scrcpy builds can only apply the initial resolution. iDroid requires UHID support for physical keyboard and mouse input.

## Other Android windows

- **Apps** loads launchable apps on demand. Search by name or package. Alpha remembers the display mode locally by Android package across devices and restarts. Portrait and Landscape scale a fixed display to avoid repeated app layout changes. Adaptive resizes the Android display. Compatibility opens the app on the device and mirrors the entire physical screen. An app can reuse its existing task or disallow secondary displays. Save work before closing virtual windows, since Android can destroy their contents.
- **Floating** requests a small always-on-top mirror. Some Wayland compositors require you to pin it from the window menu. Drag the separate navigation strip by its handle. It controls the device’s main screen.
- The save icon exports the last 120 connection checks and window events for the current panel. ADB response time includes shell startup. Device Wi-Fi strength and link speed describe the Android radio even when the mirror uses USB. Some devices withhold those metrics.
- Closing the Alpha launcher closes its extra windows and relay. The launcher shares the local ADB server and authorizations with other ADB clients. It does not install a service or change stable profiles.

## Share a RustDesk session to Android

Install RustDesk separately. The optional relay needs a graphical Linux session, a desktop portal supporting individual windows, PipeWire, Python GI, Python cryptography, iproute2 and GStreamer. Typical Debian packages include `xdg-desktop-portal`, your desktop's portal backend, `python3-gi`, `gir1.2-gstreamer-1.0`, `python3-cryptography`, `iproute2`, `gstreamer1.0-pipewire`, and the GStreamer base, good, bad and ugly plugin sets.

1. Open **Share a RustDesk window**. Start RustDesk and connect to the remote computer. Complete login before sharing.
2. Choose the PC address reachable by your Android viewer. Choose the connected session window in the system picker. Check the selected window carefully. The portal permits any single window and cpyshare cannot verify its application identity.
3. On Android open **Mirroring controls → View → Scan screen QR**. Treat the QR like a password. One viewer can join within two minutes. Allow the private connection through your firewall if prompted.
4. Keep the session visible. Click **Stop sharing** before entering sensitive information, switching RustDesk sessions or disconnecting. All content drawn inside the chosen window can be visible.

This experimental relay captures and re-encodes the selected Linux window with H.264 over TLS. RustDesk manages its own connection and credentials. The relay sends video only, with no remote input, audio or unattended access. A desktop portal that cannot confirm a single window is rejected. A headless server needs a different capture path.
