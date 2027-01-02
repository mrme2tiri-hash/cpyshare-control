# cpyshare control 0.14.4 · Android audio streaming

[Update the Android APK](../../docs/updating.md#android)

<p>
  <img src="../../docs/android-listen.png" width="280" alt="Listen on Android with Quality selected">
  <img src="../../docs/android-share.png" width="280" alt="Share on Android using Android capture">
</p>

Use the **same APK on both devices**. TVs open **Audio streaming → Share** by default. Phones and tablets open **Mirroring controls**. Tap the other screen’s name to switch. In Audio streaming, expand **Extra · App preferences** and change **Open Audio streaming at launch** to remember your preferred start screen. PC pairing requests still open the pairing screen. The desktop and the companion need matching APKs for PC control.

Tap a QR code to enlarge it and temporarily raise brightness.

For **Advanced direct video** and **Listen → ADB capture** enter the device’s private IP address and current ADB connection port. Android handles routing. If Wireless debugging refuses a connection, check **IP address & port** on the target device. The connection port can change. Advanced direct video retries up to three times after a network change interrupts the stream. For audio, enable **Restore interrupted playback** to reconnect.

Direct TCP audio needs a return connection from the source to the listener. If the tablet cannot route back, the log can show ADB authorization followed by a callback timeout. Test the saved device with **Test connection**, then start audio and export **FAQ & Help → Save log** to distinguish those stages.

If playback stops unexpectedly, choose **FAQ & Help → Save log** soon afterward. The text file includes recent events from both sources, even after reopening the app.

## Screen sharing without ADB

Install the companion on both Android devices. Connect to the same trusted private network and open **Mirroring controls** on each.

1. On the sender, choose **Share → Start sharing** and approve Android’s capture prompt. Choose the app or screen you want to share if Android offers that choice.
2. On the viewer, choose **View → Scan screen QR** or paste the sender’s invite and tap **View screen**. The private invite is for one viewer and expires after two minutes.
3. On the sender, open the content you want to show. Stop from the sharing screen, the notification or Android’s capture indicator. Exiting the viewer ends the session too.

This mode sends video only over encrypted TCP. It does not grant remote control or require pairing. Protected content can appear black. Android may end an existing MediaProjection capture when a new one starts. Use Advanced direct video for remote control.

## Advanced direct video

On the viewing device, open **Mirroring controls → View → Advanced direct video**. Choose a saved device or enter its address, authorize ADB, then tap **Show preview**. Use Wireless debugging when available. Legacy ADB is unencrypted.

Choose **Adaptive** (default for new devices), **Latency** or **Quality** before connecting or tap the mode above the fullscreen controls to change it during playback. The app remembers your choice per device. On TV, hold OK to reveal controls. The panel shows actual video dimensions, displayed FPS and incoming H.264 bitrate. A still screen can produce very few frames.

All modes cap the longer edge at 1280 px and video at 30 FPS to avoid restarting the encoder. Latency targets 4 Mbps and skips stale decoded frames. Quality targets 8 Mbps and renders all decoded frames. Adaptive starts at 4 Mbps, lowers the target when frames fall behind, and raises it gradually during recovery (1–8 Mbps). Some encoders may ignore bitrate changes. Audio is independent.

For Wireless debugging, enter the device IP and use **Pair with code** as usual. Alternatively, choose **Pair with QR code** here or in Linux device settings. On the target, open **Wireless debugging → Pair device with QR code** and scan within two minutes. Use the six-digit method on networks that block local discovery, including most routed VPNs. The regular connection port is separate from the pairing port.

Touch fullscreen video to control the device. **Unlock** appears when Android reports a locked screen. Unlock checks the lock and screen state, wakes a sleeping device and swipes up if still locked. Each key is sent immediately. Prefer encrypted Wireless debugging.

On supported devices, tap the picture-in-picture icon or hold the top edge of the video for 1.5 seconds, then swipe down at least 80 dp. Release without swiping to cancel. Pressing Home still enters picture-in-picture. Return through the Advanced direct video notification. **Exit** or **Stop video** closes only video. Android may restrict background activity or hide protected content.

### Android TV and Fire TV remotes

In Advanced direct video, use the arrows to move and OK to select on the mirrored device. Press Back to go back there. Play and Pause work when the TV passes those keys to cpyshare.

Hold OK and release to open the control bar. Use left and right to focus a button and OK to activate it. Choose **Unlock** when available and use the arrows and OK on the keypad. Press Back to close the keypad or bar. Hold Back and release to exit Advanced direct video.

## PC dashboard

1. Pair the phone in **Preferences → Device settings → Companion** on Linux. Enable **Allow control and preview of all PC profiles**.
2. Open **Mirroring controls** on the phone and pick a device. Controls stay visible and dimmed while offline. Start video mirroring to use live display controls.
3. To see the other device, tap **Show preview** on Android. Use legacy or unverified Wi-Fi only on a trusted network. Restart the mirror once after updating Linux. Double-tap the preview for fullscreen touch control. Tap the video to show Back, Home, Recents and Exit. Press the phone’s Back button to return to the view-only preview. **Hide preview** leaves the PC mirror running.
4. For manual entry, enable **Allow manual lock-screen keys on other profiles** on the PC. Select another mirrored device connected by USB or verified Wireless debugging, then tap **PIN or password**. The keypad wakes the device and swipes up once. Enter your credentials manually. Android may restrict input.

## Upgrade

The APK requires Android 10 (API 29) or later. Check [Amazon’s device table](https://developer.amazon.com/docs/device-specs/identify-fire-tv-devices). Fire OS 7 and earlier lack Android 10 playback capture. Vega OS cannot use Android APKs. Capture permission and power management depend on the firmware.

1. Stop the previous stream. On Android, install the new APK over cpyshare control. Keep the existing app data.
2. Install the same APK on the other device. The old **cpyshare TV** prototype has a different package ID. Once **cpyshare control** opens, uninstall only **cpyshare TV** under **Settings → Applications → Manage Installed Applications**. Its preferences do not migrate.
3. If using the Linux app for pairing, close it and run `./install.sh` from the extracted 0.14.4 source. Open **Device settings → Companion**, update the companion if needed and choose **Reconnect** for a valid same-signer lease. Use **Pause link** before upgrading to keep the lease. Direct streaming needs no Linux installation.

### Optional install from Fedora

If you use ADB, briefly enable ADB Debugging under Developer Options on your own secure network. Never forward port 5555. Approve only your PC. Do not use legacy ADB on public or shared Wi-Fi.

```bash
cd ~/Downloads
read -rp 'Sharing device private IPv4 address: ' sharing
adb connect "$sharing:5555"
adb -s "$sharing:5555" shell getprop ro.build.version.sdk
```

For API 29 or above, run the following. The filename matches the downloaded APK. The copy in the source archive is `companion/cpyshare-companion.apk`.

```bash
adb -s "$sharing:5555" install -r cpyshare-control-0.14.4.apk
adb -s "$sharing:5555" shell am start -n local.tablet.companion/.MainActivity
adb disconnect "$sharing:5555"
```

Turn ADB Debugging off again on the sharing device for direct streaming. If the launcher hides the icon, open **Settings → Applications → Manage Installed Applications → cpyshare control → Launch application**.

## Listen directly

1. On the sharing device press **Start sharing**. Approve recording and screen capture. Android requires both for playback capture. The app transmits eligible media audio only. It sends no video or microphone data.
2. On the listening device tap **Audio streaming → Listen**. Tap the camera beside the invite, grant camera permission and point it at the sharing device. On cameras with zoom, pinch the preview or move the zoom slider until the entire code is visible. The scanner validates the code and fills in the field locally. Tap **Connect**. On devices without a camera, paste a private invite instead. Each invite works once and expires in two minutes if unused. Keep the QR and text private.
3. On the sharing device press Home to play a video. Reopen cpyshare control to see when it last detected audio. Use **Stop sharing** on the sharing device, **Stop** on the listening device or the notification to end the connection. Leaving the app can keep audio running.
4. Tap **Low latency**, **Quality**, **Cinema** or **Stability** while listening. The listening device switches without reconnecting. There can be a brief change in sound while the buffer fills or catches up.

## Android media controls

Under each controllable source in **Audio mixer**, the icons are **Previous**, **Rewind**, **Play**, **Pause**, **Fast-forward**, **Next** and **Refresh media info**. Play and Pause send separate commands. The sharing app decides which commands it accepts. Changes affect everyone listening to that source. Refresh is available on connections that support media details.

With two controllable sources, tap the opposing arrows in Android’s media player to switch the artwork, progress and controls between sources. Both streams keep playing. The other appears in a separate notification with its own artwork and controls. Allow notifications, pull down the notification shade and expand the other source to use Previous, Play or Pause, and Next. Tap its title to swap which source uses the full player without interrupting playback. Expand the media player for the screen-shaped server buttons. On devices with five slots, the switch may take the place of Stop. Use **Stop both** in the app if needed. Android and the device manufacturer decide which actions appear. When no source supports remote controls, Android controls local listening.

**Pause server** silences all incoming audio here and keeps the connections open. **Resume server** returns to live sound. The top row in Audio streaming does the same. **Stop server** ends listening and requests a pause on connected sources if **Extra → Pause source on Stop** is enabled. Turn that setting off to leave playback running.

### Where media details come from

- **Direct ADB** reads the sharing device’s active media session automatically via a temporary helper. This works independently of Opus or PCM and needs no notification access. If that fails, cpyshare tries the device’s media session report.
- **PC bridge** sends available title, artist, state and timing from the sharing device’s media session report. This report does not include artwork. Update the bridge and listener for this feature.
- **Android capture** works without ADB. When the sender enables remote media controls, the listener can use a saved Wireless debugging pairing for the same address to read current media details. This is on by default under **Extra → Use paired Wireless debugging for Android capture media info** and takes effect on connection. No notification access is needed. If the saved port changes, update the Wireless debugging connection and reconnect. Legacy addresses are never tried automatically. The media session report is text only. The helper reads embedded artwork or a local thumbnail from the player’s own accessible content provider. It caches the thumbnail for the current track. It never downloads artwork from the web. Under **Show diagnostics**, the **Media** line reports whether the helper received artwork or had to use a text-only report.

The mixer and Android player show track artwork first. If it is missing, the ADB helper asks the sharing device for the current player’s name and launcher icon, even when the session report contains only text. The listener caches icons for the connection. When the icon is unavailable, including over a PC bridge, an offline badge represents a recognized app or category. Browsers share a globe badge. A waveform stands for unidentified audio. Some system players choose their own layout.

Check **Show diagnostics → Media** for **Artwork received**, **App icon** or a badge name. A text-only report can identify an app even when the sharing device cannot supply album art.

Players can omit fields or restrict access. Embedded artwork is shown when available. Tap **Refresh media info** or open **Show diagnostics** and look for the **Media** line for that source. Missing details do not prevent source commands.

## Audio mixer

On the listening device, the mixer shows each active source by its address and saved name when available. Move a slider or choose **Mute** to change local playback. **Unmute** restores the slider level. To leave headroom, each source plays at up to half gain when two are connected. If one disconnects the remaining source can get louder.

The button next to Mute shows the current speaker route for direct ADB and saved PC bridges. Selecting another route briefly reconnects only that source. Sharing device speakers require Android 13+ and a compatible app. A route that cannot start may disconnect the source. One-time invites do not support rerouting. Levels and mute survive codec and route changes within a session and reset for new sources.

## Use two devices

Use the same APK on each Android device. Start with one ordinary or remembered connection. The second connection uses a separate one-time invite and leaves the saved pairing intact. Choose one direction at a time.

- **One sharing device to two listeners.** Once the first listener connects, reopen Audio streaming on the sharing device. Select **Add second listener**. On the other listening device scan the new QR and tap **Connect** within two minutes. Keep both codes private. Each admits only one listener. **Cancel invite** keeps the first connection. The sharing device captures once and sends two encrypted streams. Each receiver controls its own playback and may have a different delay.
- **Two sources to one listening device.** Tap **Add second source** on the listening device. For Android capture, scan or paste the second sender’s one-time invite and choose **Listen to both**. For a second ADB connection, choose **ADB capture → On this device** and enter a different sharing device’s address, or scan its address QR. You can also add a saved PC bridge. The listening device mixes both streams at half level each to reduce clipping. The channel, click filter and quality settings apply to both. The remaining stream returns to full level when the other disconnects.
- Use the numbered **Stop source** or **Stop listener** buttons to disconnect one device. The overall Stop control ends the session. A freed slot can be reused. An extra stream uses roughly 1.54 Mbit/s plus network overhead. Prefer a stable private network.

## Remember the listening device for later

1. Use the updated app on both devices. On the sharing device choose **Pair and remember receiver** and select **1 hour**, **24 hours**, **7 days** or **Until removed**. Approve capture. Keep the code private. The first device with the code to connect can become the saved listener.
2. On the listening device scan the new code, tap **Connect** and confirm **Save and listen**. This saves one sender on the listening device and one receiver on the sharing device. A new pairing replaces the previous entry for that role.
3. Next time choose **Share with paired device** on the sharing device and approve Android’s capture request. On the listening device tap **Listen to saved sender** within two minutes. No QR scan is needed. There is no background sharing.
4. The displayed deadline limits new connections. It does not end an active stream. Reconnecting never extends it. Stop first, then use **Forget receiver → Forget** on the sharing device to revoke access and **Forget sender** on the listening device to clear its entry. If the sharing device changes IP address, the saved port is unavailable, or a key is lost, pair again.

**Start sharing** (or **Share with a new device** when paired) creates an ordinary single-use invitation. Use this for Linux receivers, older companions and temporary guests. It keeps existing saved connections intact.

## Test capture on the sharing device

In **Android capture**, open **Capture · Standard** before starting. The sharing device remembers your selection. Stop and start sharing to change capture modes. Android still requires permission. You can reuse an unexpired saved connection.

| Sharing device setting | Request to Android | What changes |
| --- | --- | --- |
| Standard (default) | 48 kHz stereo | Original capture format, unchanged samples |
| Native mono | 48 kHz, one channel | Android supplies mono. The app copies it to both ears. This can sound different from choosing Left only on the listening device. |
| Compatibility | 44.1 kHz stereo | Converts to 48 kHz with linear interpolation before sending. Useful for comparing Android audio paths. |
| Cinema | 48 kHz stereo | Reserves at least 250 ms of capture space and about 256 ms of outgoing queue capacity per listener. Neither buffer waits to fill. |

All modes send uncompressed 16-bit stereo PCM at 48 kHz, about 1.54 Mbit/s per listener before overhead. The Linux receiver uses the existing format. Devices can reject a requested capture format. Return to Standard if the sharing device reports a failure. No setting overrides an app's capture restrictions.

## Playback on the listening device

The listening device remembers its own preset independently of the sharing device. Each connection has separate network and playback workers. The displayed output buffer is only part of the end-to-end delay.

| Playback preset | Adaptive target | Use |
| --- | --- | --- |
| Low latency | 20–80 ms | Stable connections where delay matters most |
| Quality | 60–250 ms | Start here for everyday listening |
| Cinema | 150 ms | Larger interruptions during video playback |
| Stability | 400–800 ms | Troubleshooting bursts, with noticeable delay |

These are refill targets. Hardware and transport delays vary. The receiver waits for Android to accept each block, including partial writes. It keeps silent audio in time and refills after underruns. The target steps down after stable playback. Persistent queue drift can adjust playback rate slightly. Only a full one-second queue drops the oldest blocks automatically. Hold **Restart → Clear buffer and resume live** to discard queued audio manually. Switching presets and pausing release the old Android output and refill on a new one without pairing again.

Playback controls work during playback. These settings persist on this receiver and leave the transmitted audio intact.

- **Channels → Mono mix** averages the two channels and sends the result to both ears. It can reduce a noisy channel but can also cancel sounds that are out of phase. Use **Left only** and **Right only** to compare the channels and keep the clearer one in both ears.
- **Extra → Audio processing → Reduce crackling** looks for a large single-sample spike between quiet slopes and interpolates it. **Samples smoothed** counts edits across both channels. It can soften a genuine sharp transient. Disable it if it makes the sound worse. It cannot repair sustained distortion, dropouts, or restricted playback. Stereo and no filtering are the defaults.

## Diagnose crackling

1. Compare the same 30–60 seconds at low volume with one listening device. Start with **Standard** on the sharing device, **Quality** on the listening device, **Left only** if that was clearer, and click reduction off. Note the counters before and after the scene.
2. Keep the receiver settings fixed and try **Native mono** on the sharing device. Both channels are identical in this mode. Try **Compatibility** next if needed. If one format sounds clean, keep it.
3. For gaps or dropped frames, switch to **Cinema** on the listening device during playback. Separately test **Cinema** on the sharing device if capture stalls or outgoing queues overflow. Compare the sound and delay.
4. Reopen Audio streaming on the sharing device before stopping to see its cumulative counters. Compare the changes during the noisy scene with a known clean clip. Share the counters only. Keep invitations private.

| Counter | Meaning |
| --- | --- |
| Capture gaps / max | Intervals over 25 ms between completed capture reads and the longest interval. Scheduling can also cause pauses. |
| Large jumps | Adjacent input samples differ by at least 32,768 counts in one channel before conversion or filtering. Loud transients also count. This is a clue, not a crackle detector. |
| Send, per listener | Writes taking over 25 ms and frames discarded when that listener’s outgoing queue filled. |
| Reads, per source | Intervals over 25 ms between received blocks, maximum gap, current queue depth and frames lost to local queue overflow. These numbers include sender stalls and scheduling delays. They do not measure Wi-Fi packet loss. |
| In / Played | Input and playback-head rates over about two seconds. Expect roughly 48,000 frames/s during steady playback. Waiting for data means no recent reads. Silent samples means very quiet audio is still arriving. |
| Queue / Target / Output | Current input reserve, adaptive refill target and estimated audio waiting in Android’s output. **Est. local delay** adds the input reserve and pending output. Capture, network and speaker delays are additional. |
| Underruns / Refills | How often Android ran out of audio and how often the listener rebuilt its reserve. Compare the recent sample with the session totals for this source. |

**Last 2 s** covers the most recent sample. **Session** shows elapsed time and totals since the source connected. Pause, Restart and Sync now preserve these totals. Reconnecting starts a new session. **Dropped frames** counts the oldest frames discarded when the one-second queue overflowed. The quiet count includes blocks with no sample above about −60 dBFS. Intentional clears during a pause or sync do not count as overflow.

During playback choose **Show diagnostics** to view the counters. The app keeps counters in memory. It does not record clips. Clean sharing device speakers can coexist with distorted playback capture. If only Prime Video crackles and timing counters stay steady, try an available stereo audio track. Neither a channel difference nor a high jump count proves the cause.

## If the sharing device closes the app

Enable **Extra · App preferences → Connection recovery → Restore interrupted playback** to reconnect both ADB sources or a saved bridge after an unexpected service stop. If Android blocks the restart, reopen **Audio streaming**. Paused sessions and one-time invites are excluded.

Open **Battery and app settings** and check whether Android or Fire OS offers unrestricted background use for cpyshare control. **Keep CPU awake during a stream** is on by default and applies at the next start for up to four hours. It can reduce sleep interruptions at the cost of power. It cannot reserve RAM or prevent a system kill. Android 11+ may report the most recent low-memory exit, crash or unresponsive process on the audio screen. Restarting projection requires your permission again.

## Reducing listening delay

**Automatic synchronization** defaults to on. A previously saved choice is preserved. If playback wavers or starts stuttering, try turning it off in **Extra · App preferences → Audio processing**. You can still use **Sync now**. Each source monitors its own queue. After at least two seconds of sustained excess, Android can play that source 0.5–2% faster while preserving pitch. Large read gaps, underruns or low reserves suspend correction. Recent gaps raise the reserve temporarily. Gradual correction keeps the queue intact. The one-second overflow limit still applies.

**Show diagnostics** reports the excess over the playback target and the requested speed. A speed of 1.020× recovers about 20 ms per second under steady input. If Android rejects speed control, **Software sync** blends short, matching sections of stereo audio to gradually shorten playback. The app tries Android speed control again when a new output opens. The queue measures waiting audio on the listener. It cannot measure lip sync with the sharing device’s screen.

If audio lags behind the picture or responds late to Play or Pause on the sharing device, tap **Synchronization → Sync now** to skip queued audio immediately and refill from the live stream. With two sources, select one. Holding **Restart** still offers the same option.

**Extra → Audio processing → Sync once after connecting** defaults to on and respects an earlier opt-out. Disable it if you want to avoid skipping part of a word or song. The listener checks the first 30 seconds after each connection, including codec changes and speaker changes on direct ADB or a saved PC bridge. It makes one decision after four seconds of steady input and playback. It clears the queue only if both samples show at least 120 ms above target and the excess remains at the time of the reset. A pause or manual sync cancels the startup check. Changing playback presets does not rearm it.

## Restart and interruptions

**Reconnect stalled ADB capture** is on by default in **Extra · App preferences**. After eight seconds without new decoded frames, the listener reconnects just the affected direct ADB source, keeping its codec and speaker settings. This can briefly interrupt capture. Silent audio frames count as data. Pausing the listener suspends the check. A sharing app that stops sending frames entirely during a pause can also trigger it.

Automatic recovery allows up to two reconnects. Thirty seconds of steady input restores the retry budget. For failures that close the connection, use the separate **Restore interrupted playback · ADB and saved bridges** option. If playback stays stuck, hold **Restart → Reconnect to source**. Diagnostics distinguish missing ADB capture packets, a wait for decoded audio, and stalled playback. Missing packets alone cannot establish whether the sharing device or network caused a stall.

Tap **Restart** to refresh audio. With two incoming sources, pick the affected source. Hold **Restart** to clear the queue or reconnect on direct ADB or a saved bridge. Compare **Show diagnostics → Underruns** before and after a stall. If rebuffering continues, compare the network gaps and underruns over the next minute. On a sender, Restart resets capture for all listeners. See [restart and interruptions](../../docs/direct-audio.md#restart-and-interruptions) for pause options and retry limits.

## Set up ADB on the sharing device

For normal sharing, use **Share → Android capture**. For ADB capture the sharing device needs Android 11 or later, a compatible audio implementation and explicit debugging authorization.

1. Open **Audio streaming → Share → ADB capture**. If Developer options are hidden, open **Settings → About** and select Build number or the device name seven times. Menu names vary by manufacturer.
2. In Developer options enable **Wireless debugging** if available. Use a private network you trust. Debugging gives the paired client broad access. Only pair your own devices.
3. Choose where to run the client. On a separate listening device open **Listen → ADB capture → On this device** and enter the sharing device’s private IPv4 address. You can also scan **Show address QR**, which supplies only the address. To manage the sharing device locally, choose **Share → ADB capture → Manage ADB ports** on it.
4. Choose **Wireless debugging · encrypted → Pair with code**. On the sharing device, select **Pair device with pairing code** in system settings. Leave this screen open. Enter the temporary pairing port and all six digits, including any leading zero. For setup on one screen use split screen or **Use notification**, expand **Pair this device** in the notification shade and reply with the port, a space and the code within two minutes. If local access is blocked, pair from the listening device.
5. After pairing, enter the **connection port** beside **IP address & port** on the main Wireless debugging screen. Choose **Test connection** to check ADB authorization without starting audio. If it succeeds, choose **Listen** on the listening device or **Save port** for local port management. Check this port again if the network or device restarts.

Each installation has its own ADB identity. Pairing one client does not grant another installation access. The companion retains its key through in-place updates. The pairing code is never saved by the app. Android uses separate self-signed certificates for pairing and connections. The first encrypted connection trusts the address you entered and saves the daemon’s public key. If that key changes, pair again. Use Developer options to revoke authorization. Forgetting an address removes the shortcut and its name and ports. Pairing is separate.

### Find and save sharing devices

Use **Find nearby** to find devices advertising Wireless debugging, temporary pairing or legacy ADB on the local network. Select your device and choose **Wireless debugging**. Open **Pair with code** and keep the sharing device’s pairing-code screen open. For up to a minute cpyshare looks for the temporary pairing port on the selected IP. Confirm the port and enter the six-digit code. The regular connection port is discovered separately after pairing.

When reconnecting, cpyshare looks for a new connection port at the saved IP and checks the previously verified device certificate. If discovery times out, it tries the saved port. If the device IP changes, check its new address before reconnecting.

The scan skips addresses identified as belonging to this device. Manual entry and saved addresses are unaffected. Confirm the address and port against the sharing device before continuing. Discovery does not grant authorization. If your router blocks discovery, enter the address manually.

Give the device an optional name. **Listen** saves the address, name and selected port. Open **On this device** again to choose a saved device, edit its name or port, add a device or choose **Forget**. Saved pairing status is local. Use **Test connection** to check current availability.

### Enable or disable legacy port 5555

If ADB debugging already opens port 5555, choose **Legacy ADB · unencrypted**, enter 5555 and approve the system prompt. **Check port 5555** only checks local reachability. A blocked loopback connection does not tell you whether another device can connect.

If the sharing device already has legacy ADB enabled, choose its address in **Find nearby** and select **Try legacy ADB**. An advertised legacy port is offered explicitly. Otherwise this checks whether port 5555 is reachable. Use **Test connection** to verify authorization. Legacy traffic is unencrypted. Prefer Wireless debugging and use legacy only on a trusted private network.

On a listening device, expand **Manage legacy ADB** to see the port controls. To switch modes, enter the **current** connection port in the paired Wireless debugging form or enter an existing, authorized classic ADB port under Legacy ADB. Choose **Enable legacy port 5555** and confirm. Android may disconnect existing sessions. Check the result, select **Legacy ADB** explicitly and enter 5555. The app never falls back to plaintext on its own.

Legacy ADB traffic is unencrypted. Never forward port 5555 or use it on a shared network. Stopping audio leaves the debugging setting unchanged. When finished, choose **Disable legacy ADB** and confirm, then verify the setting on the sharing device. Wireless debugging has a separate switch. A device restart may change these settings.

If Wireless debugging is unavailable and there is no reachable authorized port, an ordinary app cannot enable debugging by itself. Use the manufacturer’s ADB debugging switch or enable USB debugging, approve your PC and use `adb -s SERIAL tcpip 5555` over USB. Some devices restrict these changes.

## Sharing device speakers

Use **Share → Android capture** on the sharing device to keep playing locally when the media app allows capture. This is the simultaneous playback option for Android 11 and 12. Standard scrcpy output capture redirects audio away from the sharing device.

For Android 13+ sources and supported apps, choose **Keep sharing device speakers on** when connecting directly from a listening device. For a saved bridge or **Let Android choose speakers**, select **This device + sharing device** on the listening device, optionally with PC playback. For fixed Linux routes, select **Keep source speakers on** before starting. Update the PC helper and restart the saved bridge service first. Unsupported requests fail without falling back to muted capture.

Adjust media volume on each device separately. Some devices also scale captured samples with system volume. Simultaneous playback can produce echo. If the sharing device stays silent, stop all captures, check the sharing device output and ARC settings, then restart the sharing device if necessary. After updating Linux with no active stream, run `systemctl --user try-restart cpyshare-bridge.service` to reload a running saved bridge without revoking its pairing.

## ADB capture on the listening device

Choose **Extra → Audio transport** or long-press **On this device** under **Listen → ADB capture** on the listener. Both open the same local preference.

**Direct TCP** is on by default for new direct ADB sessions. The sharing device sends audio over a separate encrypted connection to the listener. Prefer Wireless debugging to protect setup as well. The separate **Fall back to ADB transport** option is off by default. Enable it to allow a fallback during setup or after an interruption. Only the affected source changes transport and its codec stays the same. With fallback disabled, automatic retries use TCP. To opt out, choose **Extra → Audio transport → Via ADB** and reconnect. Existing choices are preserved. **Direct media controls** is on by default for artwork, progress and playback commands. Turn it off and reconnect to use the previous ADB helper.

On direct ADB sources, including those using TCP audio, the adaptive buffer target decreases by 8 ms after each ten seconds of stable playback. Long gaps, starvation and refilling postpone the next decrease. Cinema keeps its fixed target.

Direct ADB capture defaults to **Opus** at 192 kbps for one source. With two sources, each direct Opus stream uses 128 kbps. Expect a brief reconnection when the rate changes. Select **PCM** manually for lossless audio. Reconnecting an existing stream keeps its current codec. Opus needs a compatible encoder on the sharing device and a decoder on the listener. For Wi-Fi, try Opus first. To switch during playback, tap **Audio codec** or the numbered source’s codec and confirm **Switch**. Only that source reconnects. Expect a short gap while capture starts again. The PC bridge and Android capture keep their existing formats.

In **Extra · App preferences**, enable **Switch to PCM if Opus fails** to reconnect that source using PCM after a codec or format failure. This is off by default. PCM uses around eight times as much data. A lost connection alone does not trigger a codec switch. The separate retry option controls reconnecting after a network interruption.

[Pair or authorize the sharing device](#set-up-adb-on-the-sharing-device) and choose **Listen**. The listening device uploads the bundled scrcpy 5.0.1 server and requests audio only in the selected format. It needs no PC or companion on the sharing device. The sharing device can mute its speakers. App or platform restrictions can prevent capture. Stop playback before switching methods.

**Show diagnostics** identifies each source’s active transport. **Direct TCP · TLS** shows payload bytes per second, read count and largest read. **Via ADB** shows payload bytes per second, packet count and largest packet. **Fallback** explains when audio reverted to ADB. The 1 MiB limit applies to a single incoming ADB message on each connection. Smaller packets are normal. A stereo PCM source needs about 192,000 bytes/s on average. Two need 384,000 bytes/s before network overhead. Opus uses roughly 24,000 bytes/s solo or 16,000 bytes/s per source in a mix, plus framing. The playback queue and frame rate are measured after decoding.

Changing playback presets keeps the direct ADB queue. If sound falls behind the picture, hold **Restart**, select the affected source if prompted and choose **Clear buffer and resume live**. This skips queued audio.

## PC audio bridge

This route uses scrcpy on Linux to capture one authorized Android 11+ source. The sharing device needs no companion APK. Its speakers may mute. The bridge sends only this source, leaving the PC desktop mix and Audio Share settings alone.

1. Wake and unlock the sharing device. Stop any previous scrcpy capture of that source. On trusted private Wi-Fi, connect with `adb connect SHARING_IP:5555`, approve on the sharing device and verify `adb devices` shows **device**. Legacy ADB traffic is unencrypted.
2. Install `qrencode` for QR display (`sudo dnf install qrencode` on Fedora), or copy the private invite. In Linux open **General → Audio → PC audio bridge**. Select the authorized source. Verify the PC address is on the listening device’s LAN. Allow the listening device to reach the invite’s TCP port through the PC firewall.
3. Choose **PC speakers only** for local playback without a listener. **Android only** and **Android + PC speakers** fix the destination on Linux. **Let Android choose speakers** lets the listener decide at connection time. Select **Start bridge** and leave this window open.
4. For Android playback open **Audio streaming → Listen** on the listening device. Scan or paste the invitation and tap **Connect** within two minutes. A single listener gets a pinned TLS stream. Anyone with the invitation and network access can claim it first, so keep it private.
5. To restart capture while connected, choose **Restart bridge audio**. Use **Stop bridge** when finished. Disconnect ADB and disable sharing device debugging when no longer needed.

### Show the QR on the sharing device and remember a listening device

Update the sharing and listening devices with the same APK. Before starting on Linux choose **Let Android choose speakers**. Turn on **Show private QR on sharing device** to display the one-time invite on the sharing device. Turn on **Remember one listening device until revoked** for repeat use. Anyone who obtains the enrollment invite first can claim access. The sharing device handoff uses the selected ADB transport, which can expose the invite on legacy Wi-Fi. Only use a trusted network. Leave sharing device display off for a PC-only QR.

Scan once, tap **Connect**, approve saving and choose speakers. Press Back to close the QR code on the sharing device. Keep the PC window open for the initial stream. Stop playback on the listening device, then use **Audio streaming → Listen → ADB capture → Via PC bridge** for later sessions, even with the PC app closed. The PC must be awake with the user service running. The sharing device must be awake and authorized. Use stable LAN addresses. If an address changes, revoke and pair again.

Linux enables the user service `cpyshare-bridge.service`. It waits for the saved listening device’s TLS connection before starting capture, checks the sharing device identity and can reconnect to the saved private ADB address on port 5555. The listening device stores a separate credential protected by Android Keystore. Neither the normal PC control lease nor a timed Android pairing grants this access.

Use **Revoke bridge** on Linux or **Forget bridge** on the listening device after stopping playback. If the PC was unreachable, revoke on Linux too. Revocation does not remove ADB authorizations on the sharing device.

### Terminal alternative

Use this only with an already authorized sharing device running Android 11 or later that supports scrcpy audio. This manual path does not run the companion on the sharing device. Linux runs scrcpy and forwards audio to your listening device. The sharing device can mute its local output. Stop previous capture and mirrors first. Do not use this for protected content that prevents capture.

1. On the Linux PC install cpyshare control or have Python 3.10+, OpenSSL, ADB and scrcpy with raw WAV support available. The tested version is 5.0.1. Install `qrencode` for the terminal QR code, for example `sudo dnf install qrencode` on Fedora. Otherwise the helper prints a private invite to paste.
2. Authorize the sharing device in ADB on your secure private network. Keep the PC connected. Prefer USB or verified Wireless debugging. Legacy port 5555 exposes unencrypted ADB traffic.
3. From the extracted source directory, run the following. Select only your sharing device from the list. The bind address is the Linux PC's private Wi-Fi or Ethernet IPv4 address.

```bash
export PATH="$HOME/.local/lib/cpyshare-control/bin:$PATH"
adb devices
ip -br -4 addr
read -rp 'Exact sharing device entry from adb devices: ' serial
read -rp 'Linux PC private IPv4 address: ' pc
python3 tools/adb_audio_relay.py --serial "$serial" --bind "$pc"
```

4. Scan the terminal QR code with the same camera button or transfer the invite privately. Tap **Connect**. The helper accepts one authenticated receiver on a temporary private TCP port and starts scrcpy only after verifying the invite. A firewall or guest isolation can block it. Never forward the port to the internet. Audio passes through a private named pipe and is not saved.
5. Press Ctrl+C to stop the relay. Disconnect ADB and disable debugging when finished. No automatic fallback or background ADB grant occurs.

## Build and references

Run `bash companion/build.sh` with SDK 35. Output is `companion/build/cpyshare-companion.apk`. The app uses ZXing Core 3.5.3 (Apache 2.0) offline for both QR rendering and scanning. The build verifies the bundled JAR against its pinned SHA-256. A locally generated key cannot update an APK signed by another key. See the [companion setup guide](../../docs/audio-share.md).

See [Android capture policy](https://developer.android.com/media/platform/av-capture), [Amazon audio guidance](https://developer.amazon.com/docs/fire-tv/dolby-integration-guidelines) and [scrcpy audio support](https://github.com/Genymobile/scrcpy/blob/master/doc/audio.md).
