# cpyshare control for Android

The companion controls the active Linux profile and plays audio from selected PC apps. The optional [Audio Share 0.3.4 server](https://github.com/mkckr0/audio-share/releases/tag/v0.3.4) runs on the PC. The companion includes the receiver.

| Control | Direction | Purpose |
| --- | --- | --- |
| Play audio | Android → PC | Hear Android apps on Linux |
| Share PC audio in Device settings → Audio | PC → Android | Use the device’s speakers for a PC app |
| Microphone | Android → PC | Use the device’s microphone on Linux |

## Hear Android audio on the PC

This direction uses scrcpy on Android 11 or later. Audio Share is only needed for the opposite direction. Unlock Android 11 before starting.

1. Enable **Play audio** on Linux or **Play device audio on PC** in the companion. Choose **Device settings → Audio → Duplicate audio** on Linux or **Audio → Duplicate audio** on Android. Changing playback, duplication, audio bitrate or buffering restarts only audio. Video stays open.
2. Choose duplication **OFF** for Android 11–12 or for PC-only output. scrcpy uses Android output capture and silences the device speakers while forwarding. On Android 13 or later, **ON** uses `--no-video --no-window --no-control --audio-dup`. New installs default to ON. Updates preserve saved choices. The separate audio process runs without a window. Some apps block this capture mode.
3. Start with low PC volume. Play a local music file. In **pavucontrol → Playback**, check the scrcpy volume, mute button, signal meter and output. Select your normal speakers or headphones. Routing scrcpy to cpyshare Speakers can send audio back to Android.
4. With **Duplicate audio ON**, try lowering Android media volume to zero. If the PC keeps playing, leave **Keep volume above 0** off. If the PC also goes silent, try the [per-device volume workaround](audio-dup-volume-zero.md) in **Device settings → Audio** or the companion’s **Audio** card. It sends a Volume Up key at zero, so the device may be audible. The **Device → PC** slider still controls Linux playback independently.

The mirror supervisor prefers a compatible `/usr/bin/scrcpy` for both audio and video. Older installations can still use the app-local client. Both modes select the profile’s device explicitly and retain its window title and shared bitrate and buffer settings. For a comparison with the original duplication command, use 256K and 100 ms. In PC-only mode Android media volume can affect PC playback.

After stopping and starting the mirror, check the most recent audio launches with this command. It filters out device addresses.

```bash
journalctl --user -b -o cat --no-pager | grep '^Device audio:' | tail -5
```

### Live volume and signal levels

Use **Device settings → Audio** on Linux or **Audio** in the paired companion. Both adjust the same live Linux streams from 0 to 100%. A nonzero adjustment also unmutes that stream. These controls leave Android media volume and the PC’s master volume alone. The meter shows recent peak signal on a −60 to 0 dBFS scale. Zero volume or a silent source produces an empty meter.

- **Device → PC** becomes active when scrcpy opens the selected device’s playback stream. Start or restart the mirror after updating. If YouTube works but Spotify is silent with **Duplicate audio ON**, the app may exclude Android playback capture. Turn duplication OFF or select the PC in Spotify Connect. A slider cannot restore missing samples.
- **PC → device** becomes active when Audio Share creates cpyshare Speakers for the paired profile. The slider scales all apps routed to that output. Route the desired apps using the Linux sound settings or pavucontrol. The updated Android companion starts listening once per PC sharing session.

## 1. Install or update

For a remembered companion choose **Pause link** before updating. For a session-only connection choose **Disconnect**. Then stop the mirror and close the old control panel. From the project folder, run `./install.sh` for the remote or `./install.sh --with-audio-share` to include PC playback. An existing optional server is reused. The bundled Android package can update the earlier app in place if its signing certificate matches.

For low-latency playback, update both the Linux helpers and the Android app. Click **Disconnect** if shown, close the panel and run these commands from the updated project folder.

```bash
./install.sh --with-audio-share
"$HOME/.local/bin/cpyshare-control"
```

Update the Android app in place over USB or Wi-Fi using **Update companion** in step 4. The desktop and device must have the same APK for pairing.

## 2. Check the optional audio server

On Linux, open **Device settings → Audio → Install Audio Share**. Alternatively, in the paired Android companion select **Audio Share → Install Audio Share on PC** and confirm. The PC downloads and verifies the same pinned release. Keep the companion connected until the download finishes. The button disappears after installation. Playback stays off until you enable it. If you need a per-app mixer, install `pavucontrol` from your distribution.

Audio Share currently uses the upstream x86_64 Linux build. Use a working PipeWire desktop with PulseAudio compatibility. The installer verifies the release checksum and installs the server in `~/.local/lib/cpyshare-control/audio-share/`. If `pactl info` fails, check `systemctl --user status pipewire pipewire-pulse wireplumber`.

## 3. Connect the device

**USB.** Enable USB debugging, unlock the device, attach a data cable and authorize your own PC. Select the matching device profile. The companion prefers an authorized cable for that device.

**Wireless debugging (Android 11 and later).** You can complete setup without a cable.

1. Connect the PC and device to your private network. On Android open **Developer options → Wireless debugging** and turn it on. Note the private IPv4 address and connection port on the main screen. They can change when Wi-Fi reconnects.
2. Select your profile on Linux. For a new profile, use **Add device** and enter the connection address in the wireless field. You can leave the USB serial empty.
3. If this PC has not been authorized, tap **Pair device with pairing code** on Android. In **Device settings → Profile** on Linux, use the IP address, temporary pairing port and six-digit code from the Android dialog. Select **Pair**.
4. Use **Connect & save** with the address and **connection port** from the main Wireless debugging screen. The temporary pairing port is only for step 3. An existing authorized ADB connection to a saved address is enough. Check with `adb devices -l` if needed.
5. On first use of a wireless-only profile, compare the address in the confirmation dialog with your device before continuing. The PC stores a per-profile hash of the Android identifier locally. For a profile that already has a USB serial, the first wireless connection must match that serial or an identity previously saved over USB.

**Legacy ADB on port 5555 is unencrypted.** Only use it on a secure private network you control. We strongly advise against it on someone else’s Wi-Fi, including public, guest, hotel, school, or workplace networks. Other clients or a network operator may be able to observe or alter traffic. A home network reduces exposure but cannot encrypt legacy ADB. Prefer USB or Android Wireless debugging.

If legacy ADB is already enabled, use **Device settings → Profile → Connect & save** with the device's private IPv4 address and port 5555. The app asks for separate approval before installing, updating or starting pairing over that connection. A port whose encryption cannot be verified also triggers a warning. Cancel is the default. Changing the device or connection invalidates the approval.

![Confirmation before installing over unencrypted legacy ADB](legacy-confirmation.png)

Disconnecting the companion leaves Android’s debugging settings in place. Before joining an untrusted network, stop the mirror, disconnect the companion and turn off USB debugging and Wireless debugging on Android. Starting a mirror over USB can enable port 5555 again.

### Older ADB on Linux

If **Add device** or **Device settings → Profile** reports `adb: unknown command pair`, the ADB client lacks the wireless pairing command. Some Linux packages report version 1.0.41 even when this command is missing.

Close cpyshare control, update your public checkout and rerun `./install.sh`. On an x86_64 PC the installer can use the ADB binary from the same checksum-verified scrcpy archive even if scrcpy was already installed. System ADB stays in place. On other architectures, install a recent distribution build that lists `pair HOST` in `adb help`.

If a private copy was installed, verify it in the desktop terminal.

```bash
"$HOME/.local/lib/cpyshare-control/bin/adb" help | grep 'pair HOST'
```

If pairing reports `unknown host service`, an older server may still be running even after updating the client. USB and legacy connections can still work. Stop mirrors and close other Android tools. Choose **Restart ADB** when prompted in either pairing screen. This disconnects **all ADB sessions on this PC**. Choose **Cancel** to keep them running. If you configured a custom ADB server, update it manually.

To restart the private copy from a terminal instead, close cpyshare control and other Android tools first. The following commands interrupt **all ADB connections on this PC**.

```bash
"$HOME/.local/lib/cpyshare-control/bin/adb" kill-server
"$HOME/.local/lib/cpyshare-control/bin/adb" start-server
```

Reopen the app and request a fresh Android pairing code. Use the temporary pairing port for **Pair**, then use the connection port on the main Wireless debugging screen for **Connect**.

## 4. Install and pair from the PC

Find installation and pairing in **Device settings → Companion**. PC playback controls are under **Audio**.

A working scrcpy mirror only confirms the display connection. Check **Companion pairing** to see whether the phone can control the PC.

| What you see | What to do |
| --- | --- |
| **Pairing required** | Unlock the phone and click **Pair device** on Linux. The code field appears in **Mirroring** on the phone. If an unexpired lease survived the update, choose Reconnect instead. |
| **Reconnect** | Click it to resume a valid remembered pairing without a new code. |
| **Controls offline** | Check USB or Wi-Fi. Tap **Retry controls** on Android. If Linux shows **Pair device**, start a fresh pairing. |
| **Paired over USB** or **Paired over Wi-Fi** | Open **Mirroring** on the phone to use the controls. |

1. Open **Device settings → Profile**. Check the device name and connection. Open **Companion** and click **Install companion** or **Update companion** and approve any installation prompt on the unlocked device. This installs the signed APK from this repository. Companion 0.14.4 uses the same development signing certificate as the earlier bundled builds, so the button can update that installation in place. Leave Android security checks enabled.
2. Wait for **Installed**. The PC checks the installed package on the selected device and compares the SHA-256 of its base APK with the bundled file. A missing, different or unreadable APK keeps audio locked.
3. Click **Pair device**. cpyshare control opens on the device. This step uses its own eight-digit code, separate from Android’s six-digit ADB code. Click **Copy code** on Linux. Focus the pairing field inside the scrcpy window and press **Ctrl+V**. If the keyboard is in UHID mode, try **Alt+V** or **Super+V** (scrcpy’s paste shortcut). On the device, **Paste code** uses the Android clipboard when it already contains the digits. You can also type the eight digits. Press **Enter**, **Done** or **Pair** within 90 seconds. The keyboard should close. After five incorrect attempts, disconnect and pair again.
4. Wait for the paired status to show the active connection. The desktop control unlocks when verification, pairing and the optional server are all ready. Pairing alone never starts audio.

Choose **Theme** in the upper corner of the Android app. **System** follows Android, while **Light** and **Dark** keep your chosen appearance. This setting stays on the device and is separate from the encrypted pairing session.

## 5. Play the first sound

1. Enable **Share PC audio** on Linux or **Share on PC** in cpyshare control. These operate the same PC service. Start with the device volume low. Linux opens the paired companion, which starts listening once for this sharing session. Allow notifications. If Android blocks the launch, open the companion and turn **PC → Device** on.
2. Play music in a Linux app. Open a second terminal and run `pavucontrol`.
3. Under **Playback**, change that app’s output to **cpyshare Speakers**. A silent or paused app may only appear once it starts playing. Keep your regular speakers or headphones as default and leave scrcpy on them. By default the service stops if cpyshare Speakers becomes the default output or receives scrcpy playback.
4. To finish, move the app back to its original output and switch **Share PC audio** off on Linux. **Disconnect** also ends the companion session and stops its audio service. Stopping the mirror alone leaves the companion available.

Turning **PC → Device** off on Android leaves sharing active on Linux. It stays off until you turn it back on or start a new sharing session on the PC.

**Echo protection** prevents mirrored sound from being sent back to its source. For custom routing only, **Audio Share integration** offers a one-session override. Select **I know what I’m doing** before starting. Check the routing and lower your volume first. Feedback can be loud. The next normal start restores protection.

### Android media controls

Look for **Audio Share** in Android’s media player or notification shade. Android can also show the player on the lock screen and route headset controls to the active media session. The exact layout depends on your device and system settings.

- **Pause** silences the receiver and keeps the connection open.
- **Play** resumes the live stream. There is no seek bar or stored audio.
- **Stop audio** closes the receiver and ends the media session. To listen again, turn **PC → device** back on in the companion.

These controls leave the Linux app playing and the mirror running.

## Keeping sound in sync with PC video

For the shortest delay, use USB and the device's built-in speakers or wired headphones. Bluetooth can add a separate delay. The **Latency** preset and scrcpy audio buffer apply to the opposite direction, from Android to Linux.

Audio Share requests 128 frames per capture cycle (2.67 ms at 48 kHz). This setting applies to the server process and leaves the system PipeWire configuration unchanged. The companion requests low-latency playback and starts with a 5–10 ms buffer request. Its **Listening** line shows the buffer Android actually grants. Total delay also includes the player, PipeWire, ADB, and the audio hardware.

If playback repeatedly runs out of samples, the companion asks for more buffering, up to 48 ms. After 20 seconds of steady playback it starts reducing the request. If the device stops accepting audio, the companion keeps at most 5.33 ms of unwritten samples between reads. Skipping older samples can cause a brief click during a connection stall and helps playback catch up to the video.

If the Linux stream crackles even on USB, try a 256-frame capture cycle. Run `systemctl --user edit cpyshare-audio-share.service` and add the following to the override.

```ini
[Service]
Environment=PIPEWIRE_LATENCY=256/48000
```

Turn PC audio sharing off and on to apply the change. Remove that line with the same editor to restore the default.

## What changes while the mirror is running

cpyshare control requests confirmation before a change that reopens scrcpy. Choose **Cancel** to keep the current settings. If the screen is off, use the PC mirror to reach the controls.

| Companion control | Effect |
| --- | --- |
| Share on PC, PC → device, Microphone, Webcam | Independent services. The mirror stays open. Starting capture or sharing prompts for confirmation. Set up the webcam output on the PC once before using it remotely. |
| Cursor, Device screen, Fullscreen, Borderless | Reopens running video only. Audio from the device continues separately. Cursor ON shows the Android pointer. Fullscreen takes priority over Borderless. Device screen OFF darkens the physical display on video start. |
| Playback, duplication, audio-only edits | Only the audio process changes. The running mirror stays open. |
| Video and input, Latency, Quality, Edit video settings | Saves shared settings and restarts the running session if video settings change. Disabling both streams stops it. While stopped, the settings apply on the next start. Use the PC if another mirror is active. |
| Front or back camera, rotation, mirror, flip, PC preview | Restarts an active webcam independently of the mirror. Preview starts on the PC and expires after 20 seconds, which restarts that webcam again. |
| Session, Restart scrcpy for this device | Starts, stops or restarts just the selected session. The companion remains paired. |

The custom editor accepts max size (0–16384 px), FPS (0–240), video and audio bitrates such as `4M` and `128K`, and an audio buffer (0–5000 ms). Keep device selection, ADB setup, login settings, system administration and actions affecting other devices on the PC. The companion cannot run arbitrary shell commands.

## Reconnecting over USB and Wi-Fi

These steps cover default session-only pairing. For timed access or pairing until revoked, see [remember a PC control pairing](direct-audio.md#remember-a-pc-control-pairing).

1. Save a working ADB address for this profile on Linux. **Device settings → Profile** can pair or connect Android wireless debugging. A mirror session on USB also prepares legacy TCP port 5555. The profile needs a saved IP address to try that port. Use a trusted private network.
2. Pair the companion over USB or Wi-Fi. Toggle **Cursor** and approve the video restart. The companion should reload the current state without asking for another code. A temporarily lost reply triggers a status check. Check the resulting value before repeating a change.
3. Unplug the cable. The companion tries saved private IPv4 endpoints, preferring Wireless debugging over legacy port 5555 when both are available. Wi-Fi requires an authorized ADB connection, the matching Android identity and the verified APK. A session that is already paired can switch to legacy 5555 automatically. Disconnect before moving to an untrusted network. Watch for **Wi-Fi** in the companion or **Paired over Wi-Fi** in Device settings → Profile. Reconnecting USB restores cable priority. Audio may pause during a switch.
4. Reopen cpyshare control from Android if the app closed. It restores the current session when available. The PC waits up to two minutes for a verified route. After timeout, PC service restart, **Disconnect**, removal of the paired profile or APK replacement, start a new pairing from the PC. If needed, use **Forget this session** during reconnection and **Disconnect** on Linux before pairing again.

The default session keeps its verifier and TLS key in memory. Android encrypts the session with Android Keystore when available and otherwise keeps it in memory. The initial ADB launch supplies a per-session certificate fingerprint. The companion checks it before sending the code, controls or playback request over TLS through ADB reverse. The connection uses loopback sockets. No new LAN listener or firewall rule is needed. An attacker who can modify legacy ADB traffic could interfere with that initial fingerprint exchange. The companion’s TLS does not protect the wider ADB connection.

Audio Share uses a dedicated PipeWire sink, 48 kHz stereo 16-bit PCM, and TCP and UDP on `127.0.0.1:65530`. A local bridge receives the PCM and forwards it over the pinned connection. Other local processes can potentially connect to the upstream localhost audio server. Use a trusted desktop and turn sharing off when finished.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| The icon flashes and the app closes | Companion 0.3 could crash on Android 11 and later while setting the system bar colors. Install the current bundled app as described above. Open the icon before pairing to confirm the screen stays open. |
| Install button stays disabled | Disconnect the old companion session. Authorize the selected USB device or connect its saved private IPv4 address in **Device settings → Profile**. Check the current connection port. |
| Identity check fails | Verify the profile, USB serial and address. A reassigned IP is insufficient. If the device has been factory-reset or replaced, create a new profile for it. |
| APK installation fails | Read the Android prompt and the error on Linux. The app ID is `local.tablet.companion`. A build signed with a different key cannot update it. The installer never uninstalls an app or clears app data. |
| Verification fails | Check `adb -s YOUR_ADB_SERIAL shell pm path --user current local.tablet.companion`. Use the serial or address shown by `adb devices`. Android must allow the ADB shell to read the installed base APK for checksum verification. |
| Pairing expires or the screen turns off | Turn **Device screen** on and unlock the device. For an expired code, choose **Disconnect** if shown, then **Pair device** to get a new code. A brief ADB restart should recover automatically. |
| Audio is locked | Confirm **Installed**, a verified USB or Wi-Fi pairing and a successful **Install Audio Share** on the PC. |
| No sound | Check both ON controls, Android media volume and the specific app’s output in pavucontrol. Check that the selected app is playing and port 65530 is free. |

For local diagnostics, run the following.

```bash
journalctl --user -u cpyshare-companion.service -u cpyshare-audio-share.service -n 60 --no-pager
```

To stop only the optional services from a terminal, run `systemctl --user stop cpyshare-audio-share.service cpyshare-companion.service`. To remove the Android app, uninstall **cpyshare control** in Android Settings. The [removal guide](uninstall.md) covers uninstalling the Linux app and removing a verified Android companion over ADB.

## Android build and verification

The bundled [APK](../companion/cpyshare-companion.apk) targets Android 15 and requires Android 10 or later. It is a development build. Its signing key is private and is excluded from Git. The app uses the Internet permission for its loopback socket and media playback and notification permissions for background listening. The separate Audio streaming screen requests camera access for QR scanning and audio recording permission for Android playback capture. PC listening needs neither permission.

The source is in [companion/android](../companion/android). The included APK has SHA-256 `15b96d71d00867ef0d9e5935ade0895d7866f4afcac3c523f8ce2ba97f98429f`. You can verify it from the project root using `sha256sum companion/cpyshare-companion.apk`.

In Direct video, open **Mixer** to adjust the remote device’s media, ring and alarm volumes over the authorized ADB connection. Unsupported controls show as unavailable. Active incoming audio streams have separate playback sliders. On devices with picture-in-picture support, **Audio streaming** puts the preview in PiP and opens the audio screen.

For your own builds install Go 1.24.6 or newer for the experimental arm64 WebRTC helper, a JDK, zip, unzip, Android SDK Platform 35 and Build Tools 35.0.0. With Google’s SDK command-line tools installed and licenses accepted, run the following.

```bash
export ANDROID_HOME="$HOME/Android/Sdk"
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platforms;android-35" "build-tools;35.0.0"
./companion/build.sh
```

The output is `companion/build/cpyshare-companion.apk`. The build script reuses a local development signing key in `~/.local/share/cpyshare-control/` by default. Keep the key private. To switch the button to a local build, copy that APK to `~/.local/share/cpyshare-control/cpyshare-companion.apk` after running `./install.sh`. Reinstallation of cpyshare control restores the bundled copy. Switching signing keys requires manually uninstalling the previous app and loses its app data.

## Optional Android tests

[LaunchTest](../companion/tests/LaunchTest.java) runs launcher, USB, wireless and legacy pairing paths with saved System, Light and Dark settings on simulated Android 10, 11, 14 and 15. It also sends the pairing intent to an already open activity. These tests run separately from the Linux installer and APK build.

[SpeakerServiceTest](../companion/tests/SpeakerServiceTest.java) checks the media session callbacks, notification actions and teardown with a simulated system media service. It also opens a simulated stereo track on the same Android versions. [LivePcmTest](../companion/tests/LivePcmTest.java) covers partial writes, stalls, pauses and adaptive buffering.

Use JDK 21 and Android SDK Platform 35. Set `ROBOLECTRIC_CP` to a Java classpath containing JUnit 4.13.2, Robolectric 4.14.1 and their dependencies, including the `classes.jar` files from the AndroidX Test Monitor and Espresso Idling Resource AARs. Robolectric downloads its Android framework jars on first use. Run from the project root.

```bash
work="$PWD/companion/build/launch-tests"
mkdir -p "$work"
(cd third_party/wireless && sha256sum -c SHA256SUMS)
for lib in third_party/wireless/{spake2-android-2.2.1,libadb-android-3.1.1}.aar; do
    unzip -p "$lib" classes.jar > "$work/$(basename "$lib" .aar).jar"
done
cp="third_party/*:third_party/wireless/*:$work/*:$ROBOLECTRIC_CP"
javac -proc:none -cp "$cp:$ANDROID_HOME/platforms/android-35/android.jar" -d "$work" \
    companion/android/src/local/tablet/companion/*.java \
    companion/android/src/io/github/muntashirakon/adb/*.java companion/tests/*.java
java -Xmx2g -cp "$work:$cp" org.junit.runner.JUnitCore \
    local.tablet.companion.LivePcmTest local.tablet.companion.LaunchTest \
    local.tablet.companion.SpeakerServiceTest local.tablet.companion.UnifiedTest \
    local.tablet.companion.QualityPcmTest
```

Use the **OpenJDK** Conscrypt provider from Robolectric for these host tests. The APK uses the Android variant. The optional [Wireless debugging loopback test](../companion/tests/wireless/WirelessTest.java) uses the upstream server role to exercise pairing and both mode requests over TLS. On Linux, set JAVA_HOME to your JDK and continue with the same classpath.

```bash
(
  cd "$work"
  tar xf ../../../third_party/wireless/spake2-java-2.2.1.tar.gz
  tar xf ../../../third_party/wireless/spake2-c-0d15933.tar.gz
  lib=spake2-c-0d15933e5ba3e662cb01245a7ac0dc9fca3eac31
  gcc -O2 -fPIC -I"$lib/include" -c "$lib/sha512.c" "$lib/spake2.c"
  g++ -include cstdint -shared -fPIC -O2 -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
      -I"$lib/include" spake2-java-2.2.1/android/src/main/cpp/spake2_jni.cpp \
      sha512.o spake2.o -o libspake2.so
)
javac -proc:none -cp "$work:$cp:$ANDROID_HOME/platforms/android-35/android.jar" \
    -d "$work" companion/tests/wireless/*.java
java -Djava.library.path="$work" -cp "$work:$cp" org.junit.runner.JUnitCore \
    local.tablet.companion.WirelessTest
```

## Validation scope

The APK was compiled, aligned and signature-checked. GTK confirmations, wireless installation and updates, pairing, reverse mapping repair and USB → Wi-Fi → USB handoffs were exercised with simulated ADB devices and system services. The Java TLS client accepted the expected test certificate and rejected a different fingerprint. An isolated PipeWire session streamed synthetic stereo audio through the upstream Linux server and bridge. On-device verification is still needed for the updated keypad, installation prompts, physical USB and wireless transitions, and Android background playback.
