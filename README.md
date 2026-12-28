# cpyshare control

I used AudioShare and Scrcpy for so long in order to use my tablet and Laptop together in the most efficient way (to me). This project came from that specific use. It might be useful to someone else: A native GTK 4 control panel for Android mirroring on Linux. It uses [scrcpy](https://github.com/Genymobile/scrcpy) for mirroring and [Android Debug Bridge (ADB)](https://developer.android.com/tools/adb) from the Android Open Source Project for USB and Wi-Fi connections. The optional Android companion controls the session and receives audio from selected PC apps through [Audio Share](https://github.com/mkckr0/audio-share).

![cpyshare control with a demo device](docs/cpyshare-control.png)

## Finding controls

On Linux, select **Theme** between **Preferences** and **FAQ & Help**, or open **Preferences → General → App → Theme** to choose Blue (default), AMOLED Dark or Light. The choice applies to all devices on this desktop. The dashboard also opens **Audio streaming** and **FAQ & Help** directly. The back arrow returns to the session.

- **Device settings** shows the selected device above **Profile**, **Companion**, **Audio**, **Video** and **Mic & camera**. The pencil next to the picker goes straight to **Profile**.
- **General** holds app startup options, shared audio routes and extra tools. **Help** is a separate searchable tab. Both audio tabs lead to the same PC bridge.
- On Android, **Mirroring** controls your PC session. In **Audio streaming**, choose **Listen** to receive sound or **Share** to send it. TVs open on Share and phones on Listen when entering this screen.
- Automatic synchronization defaults to on. Find it and Reduce crackling under **Extra → Audio processing**. Use **Sync now** on the listener to clear delayed audio. **Sync once after connecting** defaults to on and also checks for excess delay after codec and speaker changes. See [Source media controls](companion/tv/README.md#android-media-controls) for the compact mixer controls, live media details and separate server actions in Android’s player. On the sharing device, open **Share → ADB capture** for setup and an address QR. [Direct listening](companion/tv/README.md#adb-capture-on-the-listening-device) connects to the sharing device without a PC.
- Try **Quality** for normal playback or **Stability** to test a bursty connection. [Keep both devices playing](companion/tv/README.md#sharing-device-speakers) using Android capture or, on compatible Android 13+ sources, ADB duplication.
- To keep a valid [PC pairing lease](docs/direct-audio.md#remember-a-pc-control-pairing), choose **Pause link**, update both sides in place and use **Reconnect**.

If Android shows **Pairing required**, unlock Android, click **Device settings → Companion → Pair device** on Linux, and enter the eight-digit code in **Mirroring**. Screen mirroring alone does not grant companion controls. [Check the pairing status](docs/audio-share.md#4-install-and-pair-from-the-pc).

Select **?** beside a setting for an explanation. The FAQ works offline on both platforms.

## Install from GitHub

Use a Linux desktop terminal as your regular user. If you use VSCodium through Flatpak, open a terminal on the host.

### With Git

```bash
git clone --branch master --single-branch https://github.com/mrme2tiri-hash/cpyshare-control.git &&
  cd cpyshare-control &&
  ./install.sh --with-audio-share
```

### With curl

Download [the installer](install-online.sh) into an empty working directory and review it before running it.

```bash
curl -qfsSL --proto '=https' --proto-redir '=https' \
  https://raw.githubusercontent.com/mrme2tiri-hash/cpyshare-control/master/install-online.sh \
  -o install-online.sh
```

```bash
bash install-online.sh mrme2tiri-hash/cpyshare-control --curl --with-audio-share
```

The curl option downloads a temporary source archive from `master`, runs the standard installer and cleans up the download. Both methods build the same application. Omit `--with-audio-share` for the base install. Add `--check` to check prerequisites without installing.

## Install from a checkout or extracted source archive

Run these commands from the project folder in a Linux desktop terminal as your normal user.

```bash
./install.sh
"$HOME/.local/bin/cpyshare-control"
```

The installer checks commands, GTK development files, Rust, scrcpy and support for `adb pair`. On x86_64, if the system ADB cannot pair, the installer takes a private ADB copy from the verified scrcpy release. [Fix wireless pairing on older Linux distributions](docs/audio-share.md#older-adb-on-linux). It requests missing system packages, runs the test suites, builds a release and installs the launcher and systemd user services. Existing installations can use the same command to update. [Using VSCodium or restoring a checkout](docs/vscodium.md)

| Option | Behavior |
| --- | --- |
| `./install.sh --check` | Read-only dependency check. Returns a nonzero status if setup is incomplete. |
| `./install.sh --yes` | Accept the package manager's transaction prompt. Administrator authentication may still be required. |
| `./install.sh --with-audio-share` | Also install the optional x86_64 Audio Share server and the per-app output mixer. |
| `./install.sh --with-webcam` | Also request the loopback utility and install the privileged webcam allocator if missing. Review [capture setup](packaging/portable-capture.md) first. |

The installer supports recent **systemd desktops** using APT (Debian, Ubuntu, Zorin OS and Mint), DNF (Fedora family), pacman (Arch family) and Zypper (openSUSE). Package availability varies by distribution. It needs Bash, Python 3.10+, a working systemd user session, GTK 4 and libadwaita. It uses Rust 1.92+ and can install a stable toolchain through rustup. If a current scrcpy is missing on x86_64, it installs a verified upstream build in the application directory. Other architectures use distribution scrcpy packages. Immutable systems, containers and desktops without systemd may need manual setup.

### Ubuntu, Zorin OS and Linux Mint

Use a regular desktop terminal. Run `~/.local/bin/cpyshare-control-doctor` to check the installed helpers, desktop audio server and optional webcam support. PC → device Audio Share requires PipeWire with pipewire-pulse. The installer leaves your desktop audio server in place. Device → PC playback uses scrcpy and can work on PulseAudio. See [muted device playback and its limits](docs/audio-share.md#hear-android-audio-on-the-pc).

For maintainers, `bash tests/ubuntu-compat.sh` uses disposable Ubuntu 22.04 and 24.04 Docker containers to check APT package resolution and run the Python suite as a desktop user. After a release build, run `python3 tests/supervisor_smoke.py target/release/cpyshare-control` to check audio recovery with simulated ADB and scrcpy processes. Run `python3 tests/reuse_smoke.py target/release/cpyshare-control` to check external video reuse and replacement while audio plays. Run `python3 tests/transport_smoke.py target/release/cpyshare-control` to simulate USB plug-in, an external launcher and simultaneous ADB connections. Run `python3 tests/usb_start_smoke.py target/release/cpyshare-control` to test automatic USB startup and fullscreen selection. Run `python3 tests/multi_audio_smoke.py target/release/cpyshare-control` to check independent playback and recovery across two devices.

## Optional webcam setup

The standard install leaves Webcam greyed out on an unconfigured PC. To use it, click **Install Webcam** on Linux or **Video → Install Webcam on PC** in the paired companion. Android can request the review dialog. Approval and administrator authentication happen only on Linux. Review the missing packages, driver and helper. **Root access is required. Use at your own risk.** Only approve the system prompt on your own PC. Use USB or Android Wireless debugging on a trusted private network.

Installation leaves capture off. Turn **Webcam ON** on the PC once for the selected device to authorize its virtual camera. The paired Android companion can then control it. If the driver needs signing, a reboot or an additional repository, see [webcam setup](packaging/portable-capture.md).

## Retire the earlier tablet-gui installation

After updating and checking your cpyshare profiles, run `python3 tools/retire-tablet-gui.py` as your desktop user. Review the preview before running `python3 tools/retire-tablet-gui.py --apply`. The script archives known legacy files, stops and disables old user services, and requests sudo only for recognized USB plug-in rules. It keeps shared webcam support, signing keys and ADB. Review any reported shell aliases or mixed udev rules separately.

## Uninstall

Open **General → Extra → Copy uninstall command** on Linux. Paste into a terminal and close the app before pressing Enter. The copied command includes review of recorded packages by default. To remove an older unrecorded pavucontrol install, explicitly select **Include pavucontrol even without a record**. This option can remove a pre-existing copy.

For a manual app-only uninstall, close the control panel. In a desktop terminal, preview removal and then run the uninstaller as your regular user.

```bash
~/.local/bin/cpyshare-uninstall --dry-run
~/.local/bin/cpyshare-uninstall
```

The uninstaller stops the app’s user services, disables automatic startup and removes the launcher, app, helpers, bundled APK, and app-local copies of ADB, scrcpy and Audio Share. It asks for confirmation and keeps your profiles by default.

**Installed an earlier version?** Run `./uninstall.py` from the current source checkout, or download [the standalone script](uninstall.py) into an empty folder and review it first.

```bash
curl -qfsSL --proto '=https' --proto-redir '=https' \
  https://raw.githubusercontent.com/mrme2tiri-hash/cpyshare-control/master/uninstall.py \
  -o uninstall.py
python3 -I uninstall.py --dry-run
```

Run `python3 -I uninstall.py` to remove the app. Add `--purge` to **permanently erase profiles, settings and installation backups**. The [complete removal guide](docs/uninstall.md) covers the Android companion, system-wide webcam support, and optional Linux package removal.

## First connection

1. Authorize USB debugging with a data cable or enable **Wireless debugging** on Android 11 or later.
2. Launch **cpyshare control**, select **Add device** and save the USB serial or the device’s wireless connection address.
3. For wireless setup, use **Device settings → Profile** to pair Android debugging and connect its current IP and port. See the [wireless setup guide](docs/audio-share.md#3-connect-the-device).
4. Choose **Device screen ON** to keep using the physical display. Select **Start** to mirror.

**Network safety.** USB has priority. Starting a mirror over USB also prepares legacy ADB port 5555 for automatic fallback. Legacy ADB is unencrypted. Only use it on a secure network you control. We strongly advise against using it on someone else’s Wi-Fi or on public or shared networks. Prefer Android Wireless debugging or USB.

To forget a device, click the trash icon beside the device picker or choose **Device settings → Profile → Remove selected device** and confirm. Removing the last profile returns you to the first-device screen. This stops its mirror and leaves Android’s ADB authorization intact. The app keeps a local recovery copy in `~/.config/cpyshare-control/devices.before-remove.json` until the next removal.

## Desktop startup and GNOME

Under **General → App**, choose either option independently. Both are off by default. If you have no saved devices, expand **Extra** below the welcome screen.

- **Open app at login** opens the control panel when you sign in on an XDG autostart desktop. It leaves the separate **General → App → Device to start at login** choice unchanged. Turn it off to remove the app’s login entry.
- **Install GNOME extension** adds a top-bar menu for your account. Choose **Open cpyshare control** to launch the app or focus its window. The installer uses the [bundled extension](packaging/gnome) and needs no root access. It selects the legacy loader for GNOME Shell 42–44 or the JavaScript module for 45–51.
- If the menu does not appear, log out and back in. Choose **Enable GNOME extension** in Tools or turn on **cpyshare control** in the GNOME Extensions app. Make sure user extensions are enabled. Choose **Remove** in Tools to uninstall the shortcut. When upgrading from GNOME 44 to 45 or newer, remove and reinstall the extension to switch loaders.

The Linux uninstaller removes both managed desktop options. Other startup entries and extensions are preserved.

## Start mirroring when USB connects

1. Select the device and open **Device settings → Profile → Start on USB**. Turn it **ON** for that device. A saved USB serial or a paired companion identifies the device even without Wi-Fi. Unlock Android and authorize USB debugging first.
2. To start only on a cable connection, set **Device to start at login** to **None** and save. **Open app at login** only opens the panel and can stay off.
3. In **Device settings → Video**, choose **Fullscreen** if desired. It takes priority over Borderless. Keep **Video and input** on to see a window.

The per-device systemd user service checks for authorized USB connections during your graphical session, even with the panel closed. It also checks for an attached cable at sign-in and when you turn the option on. Startup uses the usual video and audio settings, including the saved Wi-Fi fallback. **Stop** keeps the session stopped until you reconnect the cable. Allow about two seconds between unplugging and reconnecting. Turning USB startup off leaves the current session alone. Removing the device or uninstalling the app removes its USB startup entry.

If you already use a login script or a USB rule to launch scrcpy, disable both old triggers before switching. Keep a backup for rollback. cpyshare needs no custom udev trigger or ADB server reset. If an external window is still running, choose **Restart video** to replace it with a cpyshare window using your saved settings.

For diagnostics, run `systemctl --user list-units 'cpyshare-usb@*'` and `journalctl --user -b -u 'cpyshare-usb@*'`.

## External mirrors

Linux and the companion recognize local scrcpy playback started outside the app. Use `scrcpy -s SERIAL` for reliable matching. A running scrcpy process can also be identified by its ADB child. Direct `adb -s SERIAL exec-out screenrecord --output-format=h264 -` streams are supported. A profile saved over Wi-Fi can recognize a USB cable and other authorized ADB connections using its paired companion identity. Without pairing, keep a saved wireless address connected during discovery so cpyshare can compare hardware serials, or save the USB serial when adding the device. Offline entries, device names and matching IP prefixes cannot establish a new connection’s identity. Unidentified clients and clients on other PCs are outside this check.

New managed streams prefer USB. If a separate launcher starts a matching mirror at login or after USB plug-in, cpyshare yields to it. An existing external Wi-Fi window stays on Wi-Fi until you choose **Restart video** to move it to USB.

When the panel shows **External video**, keep using the existing window. You can start audio, microphone or webcam capture and edit the next video's settings without opening another mirror. The status shows recognized startup flags, which can differ from changes made inside the external window.

To apply your video settings, choose **Restart video** on Linux or **Restart scrcpy for this device** in the companion and confirm. This closes matching external video streams for the selected device and opens one cpyshare mirror. Cancel keeps the current video. Separate playback, microphone and webcam streams stay open. If video and audio share a scrcpy process or a dedicated scrcpy user service, playback may briefly pause and resume in a separate windowless process.

**Stop** ends the selected device’s mirror, microphone, webcam and associated Audio Share service, plus matching external scrcpy and ADB screen streams under your Linux account. On systems with cgroup v2, cpyshare checks whether a dedicated scrcpy user service owns those streams. When the service contains only the launcher and the selected streams and their ADB children, cpyshare stops the service to prevent automatic restarts. Login and device plug-in triggers remain enabled, so a later login or reconnect can start it again. For a shared service, cpyshare targets only matching clients and the launcher may reopen them. File transfers, installs, unrelated shells, pairing and the ADB server stay running. Use the individual audio and capture controls to stop just one feature.

## Session controls

New cpyshare-managed scrcpy streams use the saved device name and a Playback or Microphone label in compatible desktop mixers. Restart existing streams to refresh their names.

Linux **Device settings → Audio** and the paired Android **Audio** card show two live sliders and signal meters. **Device → PC** controls the selected scrcpy stream. **PC → device** controls the dedicated Audio Share output. Start the corresponding stream to activate its slider. Adjustments take effect without restarting the mirror or changing the PC master volume.

If Spotify is silent on the PC with duplication enabled, try **Duplicate audio OFF**. Android apps can exclude playback capture. [Audio setup and troubleshooting](docs/audio-share.md#hear-android-audio-on-the-pc)

- **Cursor ON** captures the mouse and shows the Android pointer. Tap **Alt** or **Super** to release it. **OFF** keeps the pointer on Linux and allows clicks and drags in the mirror.
- **Fullscreen** takes precedence over Borderless. On mixed desktops the video window prefers XWayland for fullscreen unless an SDL driver is explicitly selected. A single startup correction targets only that video's process. Native Wayland uses SDL fullscreen. Later manual fullscreen changes are left alone.
- Video enablement, resolution, FPS and video bitrate are saved per device. Choose **Quality** on one device and **Latency** on another. Changing a video preset reopens only the selected managed video window. **Play audio**, **Duplicate audio**, audio bitrate and audio buffer are saved per device, as are window, cursor and screen preferences. Video presets leave playback settings alone. Existing shared values remain defaults until you change them for a device.
- **Play audio** sends Android audio to the PC. **Device settings → Audio → Duplicate audio** defaults to ON for the original simultaneous playback mode on Android 13+. Saved choices are preserved. Choose OFF for PC-only output or Android 11–12. Microphone and webcam use separate services. Playback recovery keeps the video window open.
- **Keep volume above 0** is an optional [workaround for devices that send silence at zero](docs/audio-dup-volume-zero.md). Set it per device in **Device settings → Audio** on Linux or **Audio** in the companion. It defaults to OFF. During duplication it sends one Volume Up press at zero, which can make the device audible. Leave it OFF if capture works at zero.
- Linux can show **one volume reminder per device session**. It directs you to the muted PC control or suggests raising Android media volume if duplicated audio goes silent at zero. The reminder never changes your volume.

## Audio streaming, device names and pairing duration

Install [the same APK on compatible Android devices](companion/tv/README.md). A TV opens **Audio streaming**, and phones and tablets open **Mirroring**. Change the launch screen from Audio streaming. Scan a one-use QR code with camera zoom, or [remember one Android receiver](companion/tv/README.md#remember-the-listening-device-for-later) for up to seven days. Android can [mix two sources or share with two listeners](companion/tv/README.md#use-two-devices). Play and pause in the Android media panel. Choose [Standard, Native mono, Compatibility or Cinema capture](companion/tv/README.md#test-capture-on-the-sharing-device) before sharing. Switch playback presets, mix to mono or reduce isolated clicks while listening. [PC audio bridge](companion/tv/README.md#pc-audio-bridge) routes authorized Android audio to Android, PC speakers or both. Choose **Remember one listening device until revoked** for repeat listening. For a compatible Android 11+ sharing device, connect directly via [Wireless debugging or legacy ADB](companion/tv/README.md#set-up-adb-on-the-sharing-device).

Use **Audio streaming** on Android to send permitted media to another Android device or to Linux over a trusted private network. On Linux, open **General → Audio → Receive Android audio over Wi-Fi**. The first-run screen also has a receiver. The sender grants capture access and creates a single-use invitation. No PC is needed between Android devices.

Click **+** beside the device picker to add a device or the pencil to edit its name and connection in **Profile**. To reconnect the PC companion across sessions, set **Remember pairing (minutes)** before pairing. The default is session only. [Setup, security and test checklist](docs/direct-audio.md).

## Android companion

**Mirroring controls** starts and stops the session. **Video** groups presets, window, input and video quality. **Audio** groups playback, duplication, Audio Share, live levels and both volume sliders. **Mic & camera** groups microphone and webcam controls. The separate audio and video editors save only the fields they display.

In **Device settings → Profile**, check the USB or Wi-Fi connection. Open **Companion** and select **Install companion** or **Update companion**. Select **Pair device** and **Copy code**, then paste the eight digits into the Android app. Choose **Theme → System**, **Light** or **Dark** in the companion. A paired session can reconnect over authorized saved Wi-Fi addresses.

For PC audio, choose **Device settings → Audio → Install Audio Share** on x86-64 Linux or **Install Audio Share on PC** in the paired Android companion. Once paired, start **Audio Share integration** on the PC to open the listener. Route individual apps to **cpyshare Speakers** and leave your physical output as the default. Turning off **PC → Device** on Android leaves the Linux service running. **Audio Share** appears in Android’s media controls. **Pause** keeps the link open, **Play** resumes live audio, and **Stop audio** closes the receiver.

[Companion, Audio Share and troubleshooting guide](docs/audio-share.md)

## Local data

Settings stay in `~/.config/cpyshare-control/`. Updating from the earlier app copies missing profiles, settings and optional audio files locally. The installer preserves existing choices and leaves the original settings in place. Close the old UI and stop its active sessions before upgrading.

[Local data, network security and sharing diagnostics](docs/privacy.md)

## Credits

- **[Android Debug Bridge (ADB)](https://developer.android.com/tools/adb)** by the Android Open Source Project and its contributors provides device discovery, USB and wireless debugging, companion installation and port forwarding.
- **[scrcpy](https://github.com/Genymobile/scrcpy)** by Genymobile, Romain Vimont and contributors provides Android mirroring, input, audio capture and camera support.
- **[Audio Share](https://github.com/mkckr0/audio-share)** by mkckr0 and contributors provides the optional Linux audio server and streaming protocol.
- **[OpenAI Codex](https://openai.com/codex/)** contributed code, tests and documentation as an AI coding assistant.

[Contributors and third-party licenses](CONTRIBUTORS.md)

## License

cpyshare control is licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for attribution. Third-party components retain their own licenses.
