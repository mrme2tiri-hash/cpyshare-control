# Audio streaming and remembered pairing · Companion 0.13.3

See the [Android audio guide](../companion/tv/README.md) for Audio streaming and Mirroring controls, listening presets, crackling checks and an optional Linux-assisted ADB relay.

## Choose the connection

| Goal | Where to start | What you need |
| --- | --- | --- |
| Android → Linux, including an audio-only mirror | On Linux turn **Video and input** off, **Play audio** on, then **Start** | Existing scrcpy and authorized ADB |
| Android → Linux on the local network | **Audio streaming** on Android, **Receive Android audio over Wi-Fi** on Linux | Companion on the source, Linux app with pacat |
| Android → Android directly | **Audio streaming** on both | Companion on both devices, no PC required |
| Android → Android via ADB | **Audio streaming → Listen → ADB mode → On this device** | Android 11+ sharing device with [Wireless debugging or legacy ADB](../companion/tv/README.md#set-up-adb-on-the-sharing-device) |
| Android → Linux → Android | [PC audio bridge](../companion/tv/README.md#pc-audio-bridge) | Authorized sharing device and Linux PC. Optionally remember one listening device until revoked. |
| Linux → Android | **Device settings → Audio → Audio Share** | Paired companion and optional Audio Share server |

For direct ADB connections the listener tries **Direct TCP** by default. It keeps ADB connected for setup and controls. To allow a failed TCP connection to switch to ADB audio with the same codec, enable **Extra → Audio transport → Fall back to ADB transport**. This option is off by default. To use ADB for audio immediately, choose **Extra → Audio transport → Via ADB** and reconnect. See [testing and diagnostics](testing-0.12.0.md).

Android capture runs independently of scrcpy. Leave existing playback preferences alone. To avoid hearing a second copy, stop any other audio route carrying the same source to the same speakers.

## Test direct audio

1. Install the matching companion APK on each Android device (Android 10 or later). Use **Device settings → Companion → Update companion** or open the bundled APK on Android. For direct audio alone you can skip PC pairing and Android debugging.
2. Connect both devices to a trusted private network with IPv4. Guest networks with client isolation can block the connection. **Automatic** prefers Wi-Fi or Ethernet. For Tailscale over 5G, choose **Network → VPN only** on the sender. Both devices need a private route to each other.
3. On the source, select **Audio streaming → Share → Start sharing**. Android asks for audio recording and screen capture permission. This mode uses Android playback capture for eligible games and media. It opens no microphone or video stream. No samples are saved. Start with low receiver volume.
4. Tap the QR to enlarge and brighten it. Scan it using the camera beside the receiver’s invite field, or choose **Copy one-time invite**. Transfer it privately to the receiver. Treat it as a password. It contains the private address, port, TLS certificate fingerprint and a random access secret. Anyone with the invite and network access could be the first to listen. Never post it in issues or screenshots.
5. On another Android device open **Audio streaming → Listen**, scan or paste the invite and tap **Connect**. Select **Quality**, **Low latency**, **Cinema** or **Stability**. On Linux expand **General → Audio → Receive Android audio over Wi-Fi**, or use the same section on the first-run screen. Choose **Listen**.
6. Start a local media track that permits playback capture. Use the Android **Stop sharing** button or notification, or **Stop listening** on Linux. Keep the Linux window open during playback. Stop before changing networks.

Each invite admits one receiver, expires after two minutes waiting, and closes after five failed connections. The waiting period ends once a receiver joins. Stop to end the stream. Each new stream requires fresh Android consent. One-time invites remain the default. No automatic forwarding, background discovery or PC control is enabled.

### Two devices and media controls

The [Android guide](../companion/tv/README.md#use-two-devices) covers adding a second listener or mixing two senders. Use one fresh invite for each additional device. Only the initial connection can use a saved pairing. The sender shares one capture across independent, bounded queues. If a listener falls behind, its queue discards the oldest samples. On Android each incoming source has a separate track. The top row controls both local streams. Pause discards incoming sound until Play resumes live listening. Tap the opposing arrows on Android’s media card to switch control between two sources. Expand the other source’s notification for playback controls or tap its title to swap the two sources. Its separate server actions control local listening. Stop follows **Pause source on Stop**. For separate source Play and Pause commands, see [Source media controls](../companion/tv/README.md#android-media-controls). A new Android capture connection needs the sender’s permission. Updated PC bridges negotiate support automatically. Whoever holds a bridge invitation may be able to control playback on the source, so keep it private.

Use **Synchronization → Sync now** if audio responds late to Play or Pause. **Sync once after connecting** defaults to on and can trim excess delay after a codec or speaker change. See [Reducing listening delay](../companion/tv/README.md#reducing-listening-delay).

### Restart and interruptions

Direct ADB audio can [recover from stalled input](../companion/tv/README.md#restart-and-interruptions) after eight seconds. Enable [one-time startup sync](../companion/tv/README.md#reducing-listening-delay) separately if you want to skip excess buffered audio after the connection stabilizes.

- Tap **Restart** on the listener to release and reopen the selected Android audio output while retaining queued audio. Hold it to clear the queue or reconnect a direct ADB source or saved PC bridge. One-time invites stay on the existing connection. They cannot be replayed. Optional retry in **Extra** allows two attempts for a lost direct ADB or saved bridge stream.
- On the sender, **Restart** rebuilds capture for both listeners within the existing session. Linux **Restart bridge audio** restarts only that bridge’s scrcpy process. Neither action resets the system ADB server or revokes pairing.
- All four listening modes use separate per-source queues and paced output. Silent samples keep the stream clock running. Read gaps alone no longer force a flush. If the device runs dry, the receiver refills from incoming audio. A one-second input limit bounds memory. Dropped frames count queue overflow. Quiet drops are included in that total. The playback rate can adjust by up to 0.3% on supported devices to correct sustained drift, with a possible small pitch change.
- See [playback settings](../companion/tv/README.md#playback-on-the-listening-device) for buffer targets and [sharing device speakers](../companion/tv/README.md#sharing-device-speakers) for simultaneous listening.
- **Extra · App preferences** controls source pause on Stop and audio interruptions. Explicit Pause still silences the listener locally. On a focus interruption or headset removal the app can also ask the active media app to pause. Android senders suppress this request while another listener is active. Play can resume interrupted media. Automatic resume after temporary focus loss is off by default. Support depends on Android and the player. Older endpoints continue to stream without remote media keys.

### Optional saved Android connection

For repeat Android-to-Android sessions follow [Remember the listening device for later](../companion/tv/README.md#remember-the-listening-device-for-later). Pairing uses a separate, single-use QR format with the duration. Both sides opt in. A new random reconnect credential travels inside the pinned TLS connection and is kept encrypted with Android Keystore on each device. The QR secret is never the saved credential. The sender checks expiry again after authentication. The fixed lease controls admission and does not stop ongoing playback. Android Keystore must be available. The sharing device needs its previous private IP and port for reconnect. Choose a new pairing if either changes.

### Capture modes and diagnostics

Open **Capture · Standard** on the sender before starting a stream. Standard and Cinema request 48 kHz stereo, Compatibility requests 44.1 kHz stereo and Native mono requests one channel at 48 kHz. All use the same PCM1 header. When both endpoints negotiate `cpyshare-media/3` over TLS, a signed 32-bit big-endian byte count precedes each frame. Positive counts carry stereo PCM. Negative counts carry a UTF-8 media update of up to 49,152 bytes. Older connections keep unframed PCM. The receiver’s Cinema preset can be switched independently while connected. See [Capture and diagnostic counters](../companion/tv/README.md#test-capture-on-the-sharing-device).

### Network and playback

The sender temporarily listens on one private IPv4 address and a random TCP port, reusing the saved port for reconnections. Both receivers check the pinned certificate before sending the secret. The receivers play uncompressed stereo PCM at 48 kHz, about 1.54 Mbit/s before overhead.

Android and individual apps decide what can be captured. Some apps send silence. Device mute, screen lock, another capture session and device-specific power management can also affect capture. This feature cannot force independent volume on every Android build. Normal playback on the sender may continue. If an invite expires, stop and start sharing again. Do not open router ports.

## Rename a device

Click the pencil beside the selected device on Linux. Enter a unique display name in **Profile** and click **Save name**. The companion displays the name at the next status refresh. IDs, ADB addresses, pairing and per-device settings stay in place. Already running scrcpy processes keep their old labels until restarted. Existing virtual camera labels can stay until reboot.

## Remember a PC control pairing

1. On Linux open **Device settings → Companion**. Use USB or verified Android Wireless debugging. Install the matching companion first. If you have an existing session, disconnect it.
2. Set **Remember pairing (minutes)** before selecting **Pair device**. Zero keeps session-only behavior. Select 1–10,080 minutes for a fixed lease of up to seven days. Complete the normal eight-digit PIN exchange. Check the expiry displayed on both devices.
3. Choose **Pause link** to close the connection and retain the lease. Reopen Linux, select the same device, unlock Android and click **Reconnect**. Reconnecting never extends the original expiry. A PC restart also permits this manual reconnect. There is no automatic audio capture or automatic grant of ADB access.
4. Choose **Forget pairing** on Linux to revoke early, even while offline. After expiry, device removal, a change of signing key, loss of Android app data or a missing Android Keystore credential, pair again. Use **Forget pairing** first if a previous lease is still listed. A given Android installation remembers one PC session at a time.

When upgrading from the public 0.9.1 or 0.9.2 build, use **Pause link** before updating the Linux app and installing the matching companion over the old one. Keep app data, then select **Reconnect**. Only unexpired leases on the same device with the same verified APK signer are reusable. Custom builds need a signer recorded at pairing and `apksigner` available for verification. The original expiry still applies. Session-only pairings have no lease.

The PC verifies the profile, Android identity, saved USB binding, actual APK and client token. Legacy port 5555 and unverified Wi-Fi are excluded from remembered links. Existing session-only links keep their usual fallback. A lease bounds companion access. Separate scrcpy sessions and Android's own debugging authorization have independent lifetimes. To revoke ADB, use Developer options on Android.

## Hardware checks before release

- Test an allowed local file with Android → Android and Android → Linux. Stop at each end, try a used invite, deny capture permission and retry. Check capture ends when Android revokes projection.
- Pair over USB with a three-minute lease. Pause, reconnect, then check expiry and refusal after the original deadline. Separately test early revocation and an unverified wireless endpoint.
- Rename one of two active profiles. Verify names, distinct presets, playback, USB priority and webcam reuse. Existing sessions should keep playing.
