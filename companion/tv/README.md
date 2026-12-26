# cpyshare control 0.9.3 · Fire TV and Android

Use the **same APK on both devices**. TVs open **Audio streaming → Share** by default. Phones and tablets open **Mirroring**. Tap the other screen’s name to switch. In Audio streaming, expand **Extra · App preferences** and change **Open Audio streaming at launch** to remember your preferred start screen. PC pairing requests still open the pairing screen. The desktop and the companion need matching APKs for PC control.

## Upgrade

The APK requires Android 10 (API 29) or later. Check [Amazon’s device table](https://developer.amazon.com/docs/device-specs/identify-fire-tv-devices). Fire OS 7 and earlier lack Android 10 playback capture. Vega OS cannot use Android APKs. Capture permission and power management depend on the firmware.

1. Stop the previous stream. On Android, install the new APK over cpyshare control. Keep the existing app data.
2. On Fire TV install the same APK. The old **cpyshare TV** prototype has a different package ID. Once **cpyshare control** opens, uninstall only **cpyshare TV** under **Settings → Applications → Manage Installed Applications**. Its preferences do not migrate.
3. If using the Linux app for pairing, close it and run `./install.sh` from the extracted 0.9.3 source. Open **Device settings → Profile**, update the companion if needed and choose **Reconnect** for a valid same-signer lease. Use **Pause link** before upgrading to keep the lease. Direct streaming needs no Linux installation.

### Optional install from Fedora

If you use ADB, briefly enable ADB Debugging under Developer Options on your own secure network. Never forward port 5555. Approve only your PC. Do not use legacy ADB on public or shared Wi-Fi.

```bash
cd ~/Downloads
read -rp 'Fire TV private IPv4 address: ' tv
adb connect "$tv:5555"
adb -s "$tv:5555" shell getprop ro.build.version.sdk
```

For API 29 or above, run the following. The filename matches the downloaded APK. The copy in the source archive is `companion/cpyshare-companion.apk`.

```bash
adb -s "$tv:5555" install -r cpyshare-control-0.9.3.apk
adb -s "$tv:5555" shell am start -n local.tablet.companion/.MainActivity
adb disconnect "$tv:5555"
```

Turn ADB Debugging off again on the TV for direct streaming. If the launcher hides the icon, open **Settings → Applications → Manage Installed Applications → cpyshare control → Launch application**.

## Listen directly

1. On the TV press **Start sharing**. Approve recording and screen capture. Android requires both for playback capture. The app transmits eligible media audio only. It sends no video or microphone data.
2. On the phone tap **Audio streaming → Listen**. Tap the camera beside the invite, grant camera permission and point it at the TV. On cameras with zoom, pinch the preview or move the zoom slider until the entire code is visible. The scanner validates the code and fills in the field locally. Tap **Connect**. On devices without a camera, paste a private invite instead. Each invite works once and expires in two minutes if unused. Keep the QR and text private.
3. On the TV press Home to play a video. Reopen cpyshare control to see when it last detected audio. Use **Stop sharing** on the TV, **Stop** on the phone or the notification to end the connection. Leaving the app can keep audio running.
4. Tap **Low latency**, **Quality**, **Cinema** or **Stability** while listening. The phone switches without reconnecting. There can be a brief change in sound while the buffer fills or catches up.

## Android media controls

When listening, open the Android media panel or use the controls in **Audio streaming**. Play and Pause apply to all incoming audio on this device. While paused, the phone keeps both connections open and discards incoming samples. Play returns to the live sound. It does not pause the TV or the video app. Stop ends all incoming connections. Android controls which actions appear on the lock screen and on headsets.

## Use two devices

Use the same APK on each Android device. Start with one ordinary or remembered connection. The second connection uses a separate one-time invite and leaves the saved pairing intact. Choose one direction at a time.

- **One TV to two listeners.** Once the first phone is listening, reopen Audio streaming on the TV. Select **Add second listener**. On the other phone scan the new QR and tap **Connect** within two minutes. Keep both codes private. Each admits only one listener. **Cancel invite** keeps the first connection. The TV captures once and sends two encrypted streams. Each receiver controls its own playback and may have a different delay.
- **Two sources to one phone.** While listening to the first device, select **Start sharing** on the other sender. On the listening phone tap **Add second source**, scan or paste that sender’s one-time invite and choose **Listen to both**. The phone mixes both streams at half level each to reduce clipping. The channel, click filter and quality settings apply to both. The remaining stream returns to full level when the other disconnects.
- Use the numbered **Stop source** or **Stop listener** buttons to disconnect one device. The overall Stop control ends the session. A freed slot can be reused. An extra stream uses roughly 1.54 Mbit/s plus network overhead. Prefer a stable private network.

## Remember the phone for later

1. Install 0.9.3 on both devices. On the TV choose **Pair and remember receiver** and select **1 hour**, **24 hours** or **7 days**. Approve capture. Keep the code private. The first device with the code to connect can become the saved listener.
2. On the phone scan the new code, tap **Connect** and confirm **Save and listen**. This saves one sender on the phone and one receiver on the TV. A new pairing replaces the previous entry for that role.
3. Next time choose **Share with saved receiver** on the TV and approve Android’s capture request. On the phone tap **Listen to saved sender** within two minutes. No QR scan is needed. There is no background sharing.
4. The displayed deadline limits new connections. It does not end an active stream. Reconnecting never extends it. Stop first, then use **Manage saved receiver → Forget** on the TV to revoke access and **Forget sender** on the phone to clear its entry. If the TV changes IP address, the saved port is unavailable, or a key is lost, pair again.

**Start sharing** still creates an ordinary single-use invitation. Use this for Linux receivers, older companions and temporary guests. It keeps existing saved connections intact.

## Test capture on the TV

In **Android capture**, open **Capture · Standard** before starting. The TV remembers your selection. Stop and start sharing to change capture modes. Android still requires permission. You can reuse an unexpired saved connection.

| TV setting | Request to Android | What changes |
| --- | --- | --- |
| Standard (default) | 48 kHz stereo | Original capture format, unchanged samples |
| Native mono | 48 kHz, one channel | Android supplies mono. The app copies it to both ears. This can sound different from choosing Left only on the phone. |
| Compatibility | 44.1 kHz stereo | Converts to 48 kHz with linear interpolation before sending. Useful for comparing Android audio paths. |
| Cinema | 48 kHz stereo | Reserves at least 250 ms of capture space and about 256 ms of outgoing queue capacity per listener. Neither buffer waits to fill. |

All modes send uncompressed 16-bit stereo PCM at 48 kHz, about 1.54 Mbit/s per listener before overhead. The Linux receiver uses the existing format. Devices can reject a requested capture format. Return to Standard if the TV reports a failure. No setting overrides an app's capture restrictions.

## Playback on the phone

The phone remembers its own preset independently of the TV. Each connection has separate network and playback workers. The displayed output buffer is only part of the end-to-end delay.

| Playback preset | Adaptive target | Use |
| --- | --- | --- |
| Low latency | 20–80 ms | Stable connections where delay matters most |
| Quality | 60–250 ms | Start here for everyday listening |
| Cinema | 150–500 ms | Larger interruptions during video playback |
| Stability | 400–800 ms | Troubleshooting bursts, with noticeable delay |

These are refill targets. Hardware and transport delays vary. The receiver waits for Android to accept each block, including partial writes. It keeps silent audio in time and refills after underruns. The target steps down after stable playback. Persistent queue drift can adjust playback rate slightly. The one-second input queue drops the oldest audio only when full. Switching presets, pausing and tapping **Restart** release the old Android output and refill on a new one without pairing again.

Phone-only controls work during playback. These settings persist on this receiver and leave the transmitted audio intact.

- **Channels → Mono mix** averages the two channels and sends the result to both ears. It can reduce a noisy channel but can also cancel sounds that are out of phase. Use **Left only** and **Right only** to compare the channels and keep the clearer one in both ears.
- **Reduce crackling** looks for a large single-sample spike between quiet slopes and interpolates it. **Samples smoothed** counts edits across both channels. It can soften a genuine sharp transient. Disable it if it makes the sound worse. It cannot repair sustained distortion, dropouts, or restricted playback. Stereo and no filtering are the defaults.

## Diagnose crackling

1. Compare the same 30–60 seconds at low volume with one phone. Start with **Standard** on the TV, **Quality** on the phone, **Left only** if that was clearer, and click reduction off. Note the counters before and after the scene.
2. Keep the receiver settings fixed and try **Native mono** on the TV. Both channels are identical in this mode. Try **Compatibility** next if needed. If one format sounds clean, keep it.
3. For gaps or dropped frames, switch to **Cinema** on the phone during playback. Separately test **Cinema** on the TV if capture stalls or outgoing queues overflow. Compare the sound and delay.
4. Reopen Audio streaming on the TV before stopping to see its cumulative counters. Compare the changes during the noisy scene with a known clean clip. Share the counters only. Keep invitations private.

| Counter | Meaning |
| --- | --- |
| Capture gaps / max | Intervals over 25 ms between completed capture reads and the longest interval. Scheduling can also cause pauses. |
| Large jumps | Adjacent input samples differ by at least 32,768 counts in one channel before conversion or filtering. Loud transients also count. This is a clue, not a crackle detector. |
| Send, per listener | Writes taking over 25 ms and frames discarded when that listener’s outgoing queue filled. |
| Reads, per source | Intervals over 25 ms between received blocks, maximum gap, current queue depth and frames lost to local queue overflow. These numbers include sender stalls and scheduling delays. They do not measure Wi-Fi packet loss. |
| In / Played | Input and playback-head rates over about two seconds. Expect roughly 48,000 frames/s during steady playback. Waiting for data means no recent reads. Silent samples means very quiet audio is still arriving. |
| Queue / Target / Output | Current input reserve, adaptive refill target and configured Android output size. These do not measure total latency. |
| Underruns / Refills | Recent Android underruns and refills since opening this output. Rate adjustment shows the requested correction in Hz. |

During playback choose **Show diagnostics** to view the counters. The app keeps counters in memory. It does not record clips. Clean TV speakers can coexist with distorted playback capture. If only Prime Video crackles and timing counters stay steady, try an available stereo audio track. Neither a channel difference nor a high jump count proves the cause.

## If the TV closes the app

Open **Battery and app settings** and check whether Android or Fire OS offers unrestricted background use for cpyshare control. **Keep CPU awake during a stream** is optional and applies at the next start for up to four hours. It can reduce sleep interruptions at the cost of power. It cannot reserve RAM or prevent a system kill. Android 11+ may report the most recent low-memory exit, crash or unresponsive process on the audio screen. Restarting projection requires your permission again.

## Restart and interruptions

Tap **Restart** to refresh audio. With two incoming sources, pick the affected source. Hold **Restart** for a full reconnection on direct ADB or a saved bridge. Compare **Show diagnostics → Underruns** before and after a stall. If rebuffering continues, compare the network gaps and underruns over the next minute. On a sender, Restart resets capture for all listeners. See [restart and interruptions](../../docs/direct-audio.md#restart-and-interruptions) for pause options and retry limits.

## ADB setup on the TV

In **Audio streaming → Share**, choose **Android capture** for the usual permission-based sharing. Choose **ADB audio** for setup. Open About and select the device name or Build seven times. In Developer options enable ADB debugging on Fire TV or USB debugging on Android TV. Approve only your own devices. Port 5555 is unencrypted.

**Check port 5555** tests loopback reachability only. Some TVs allow a phone or PC but block local apps. **Manage legacy ADB** needs an existing authorized classic ADB port on this TV. It cannot grant itself access or turn on debugging from scratch. Use the system settings or an authorized USB PC if needed. **Show address QR** lets a phone scan the address without typing it. Confirm on the phone before connecting.

Leave **Extra · App preferences → Enable ADB capture on this device** off on limited TVs. Direct phone listening runs the ADB client on the phone. For experimental capture and relay on the TV itself, enable the option on the TV, then choose **Share → ADB audio → Start local ADB capture**. This mode requires Android 11+, a reachable local port 5555 and TV authorization. It can mute the TV and increase CPU and memory use. Prefer a PC bridge when resources are limited.

## TV speakers

Use **Share → Android capture** on the TV to keep playing locally when the media app allows capture. This is the simultaneous playback option for Android 11 and 12. Standard scrcpy output capture redirects audio away from the TV.

For Android 13+ sources and supported apps, choose **Keep TV speakers on** when connecting directly from a phone. For a saved bridge or **Let Android choose speakers**, select **This device + TV** on the phone, optionally with PC playback. For fixed Linux routes, select **Keep source speakers on** before starting. Update the PC helper and restart the saved bridge service first. Unsupported requests fail without falling back to muted capture.

Use the TV remote for speaker volume and phone media buttons for listening volume. Some TVs also scale captured samples with system volume. Simultaneous playback can produce echo. If the TV stays silent, stop all captures, check the TV output and ARC settings, then restart the TV if necessary. After updating Linux with no active stream, run `systemctl --user try-restart cpyshare-bridge.service` to reload a running saved bridge without revoking its pairing.

## ADB audio on the phone

Wake an Android 11+ TV, enable ADB debugging and connect both devices to your own trusted network. On your phone choose **Audio streaming → Listen → ADB audio → On this device**. Enter the TV’s private IPv4 address, tap **Listen** and approve the phone on the TV. The phone remembers the last address and stores its ADB identity in its private app directory. Revoke debugging authorizations on the TV to remove that trust. ADB grants broad device access and port 5555 is unencrypted.

The phone uploads the bundled scrcpy 5.0.1 server and requests raw audio only. It needs no PC or TV APK. The TV can mute its speakers. App or platform restrictions can prevent capture. Stop playback before switching methods. If this fails, try the PC route below.

## PC audio bridge

This route uses scrcpy on Linux to capture one authorized Android 11+ source. The TV needs no companion APK. Its speakers may mute. The bridge sends only this source, leaving the PC desktop mix and Audio Share settings alone.

1. Wake and unlock the TV. Stop any previous scrcpy capture of that source. On trusted private Wi-Fi, connect with `adb connect TV_IP:5555`, approve on the TV and verify `adb devices` shows **device**. Legacy ADB traffic is unencrypted.
2. Install `qrencode` for QR display (`sudo dnf install qrencode` on Fedora), or copy the private invite. In Linux open **General → Audio → PC audio bridge**. Select the authorized source. Verify the PC address is on the phone’s LAN. Allow the phone to reach the invite’s TCP port through the PC firewall.
3. Choose **PC speakers only** for local playback without a listener. **Android only** and **Android + PC speakers** fix the destination on Linux. **Let Android choose speakers** lets the listener decide at connection time. Select **Start bridge** and leave this window open.
4. For Android playback open **Audio streaming → Listen** on the phone. Scan or paste the invitation and tap **Connect** within two minutes. A single listener gets a pinned TLS stream. Anyone with the invitation and network access can claim it first, so keep it private.
5. To restart capture while connected, choose **Restart bridge audio**. Use **Stop bridge** when finished. Disconnect ADB and disable TV debugging when no longer needed.

### Show the QR on the TV and remember a phone

Update the TV and phone with the same APK. Before starting on Linux choose **Let Android choose speakers**. Turn on **Show private QR on TV companion** to display the one-time invite on the TV. Turn on **Remember one phone until revoked** for repeat use. Anyone who obtains the enrollment invite first can claim access. The TV handoff uses the selected ADB transport, which can expose the invite on legacy Wi-Fi. Only use a trusted network. Leave TV display off for a PC-only QR.

Scan once, tap **Connect**, approve saving and choose speakers. Close the TV code with Back. Keep the PC window open for the initial stream. Stop playback on the phone, then use **Audio streaming → Listen → Listen via saved PC bridge** for later sessions, even with the PC app closed. The PC must be awake with the user service running. The TV must be awake and authorized. Use stable LAN addresses. If an address changes, revoke and pair again.

Linux enables the user service `cpyshare-bridge.service`. It waits for the saved phone’s TLS connection before starting capture, checks the TV identity and can reconnect to the saved private ADB address on port 5555. The phone stores a separate credential protected by Android Keystore. Neither the normal PC control lease nor a timed Android pairing grants this access.

Use **Revoke bridge** on Linux or **Forget bridge** on the phone after stopping playback. If the PC was unreachable, revoke on Linux too. Revocation does not remove ADB authorizations on the TV.

### Terminal alternative

Use this only with an already authorized TV running Android 11 or later that supports scrcpy audio. This manual path does not run the TV companion. Linux runs scrcpy and forwards audio to your phone. The TV can mute its local output. Stop previous capture and mirrors first. Do not use this for protected content that prevents capture.

1. On the Linux PC install cpyshare control or have Python 3.10+, OpenSSL, ADB and scrcpy with raw WAV support available. The tested version is 5.0.1. Install `qrencode` for the terminal QR code, for example `sudo dnf install qrencode` on Fedora. Otherwise the helper prints a private invite to paste.
2. Authorize the TV in ADB on your secure private network. Keep the PC connected. Prefer USB or verified Wireless debugging. Legacy port 5555 exposes unencrypted ADB traffic.
3. From the extracted source directory, run the following. Select only your TV from the list. The bind address is the Linux PC's private Wi-Fi or Ethernet IPv4 address.

```bash
export PATH="$HOME/.local/lib/cpyshare-control/bin:$PATH"
adb devices
ip -br -4 addr
read -rp 'Exact TV entry from adb devices: ' serial
read -rp 'Linux PC private IPv4 address: ' pc
python3 tools/adb_audio_relay.py --serial "$serial" --bind "$pc"
```

4. Scan the terminal QR code with the same camera button or transfer the invite privately. Tap **Connect**. The helper accepts one authenticated receiver on a temporary private TCP port and starts scrcpy only after verifying the invite. A firewall or guest isolation can block it. Never forward the port to the internet. Audio passes through a private named pipe and is not saved.
5. Press Ctrl+C to stop the relay. Disconnect ADB and disable debugging when finished. No automatic fallback or background ADB grant occurs.

## Build and references

Run `bash companion/build.sh` with SDK 35. Output is `companion/build/cpyshare-companion.apk`. The app uses ZXing Core 3.5.3 (Apache 2.0) offline for both QR rendering and scanning. The build verifies the bundled JAR against its pinned SHA-256. A locally generated key cannot update an APK signed by another key. See the [companion setup guide](../../docs/audio-share.md).

See [Android capture policy](https://developer.android.com/media/platform/av-capture), [Amazon audio guidance](https://developer.amazon.com/docs/fire-tv/dolby-integration-guidelines) and [scrcpy audio support](https://github.com/Genymobile/scrcpy/blob/master/doc/audio.md).
