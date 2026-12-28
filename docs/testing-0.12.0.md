# Testing cpyshare 0.12.0 · build 46

Install the signed 0.12.0 APK on the **listener**. It uses the same package and
certificate as 0.11.5. Android normally prevents installing a lower version
over a newer one. Direct TCP audio defaults to on. The experimental TCP media server
defaults to off. Saved choices take precedence. Change either setting on
the listener and reconnect to apply it.

## Background controls for two sources

1. Allow notifications on the listener. Connect one controllable source and
   choose **Add second source**. Play different tracks and compare the mixer
   with the system player and the separate notification in the shade.
2. Expand the other source’s notification. Pause it and skip a track on the
   full player. Verify that only the intended device responds each time.
3. Tap the opposing arrows in the full media card. Verify that the source
   number, title, artwork, elapsed time and controls switch together. Both
   streams should keep their original playback state. Switch back, then
   repeat by tapping the other notification’s title.
4. **Pause server** in the full player should silence both streams on the
   listener while the source apps keep playing. If Android hides Stop to
   make room for the switch, use **Stop both** in the app. It respects
   **Pause source on Stop**.
5. Disconnect the full player’s source. The remaining source should take
   over that player, and the extra notification should disappear.

## Direct TCP audio

1. For a baseline, connect over Wireless debugging with **Direct TCP audio**
   off. Note the queue, gaps and underruns under **Show diagnostics**.
2. Re-enable **Audio streaming → Extra · App preferences → Direct TCP audio**.
   Stop and reconnect to a direct ADB source. Prefer encrypted Wireless
   debugging. The temporary source helper receives the connection details
   over ADB. Legacy ADB leaves that setup unencrypted.
3. Check for **TCP audio · TLS** on the audio line. A separate **Media** line
   describes the independent metadata connection. Try Opus, then manually
   select PCM. Compare with the baseline using the same mode, source and Wi-Fi.
   Check for delay after ten minutes, stuttering and what happens after a pause.
4. With **Switch to ADB if TCP audio fails** off (the default), a failed
   TCP connection should retry TCP if recovery is enabled or report a
   connection error. It should never silently start ADB audio. Enable the
   switch and repeat. Check for **ADB · TCP fallback** on the affected
   source and the same codec. Hold **Restart** and choose **Reconnect to
   source** to retry TCP.
5. Watch **Est. local delay**, **Last 2 s** and **Session**. Pause and resume
   on the source, then repeat using **Pause server**. Check whether dropped
   frames increase and how many were quiet. Compare session totals before
   and after **Sync now**. They should persist until the source reconnects.
6. In Quality mode, after a refill, check that the target steps down by
   8 ms after every ten seconds of stable input until it reaches 60 ms.
   A long read gap or an empty queue restarts the stability timer.

The listener opens a temporary TLS endpoint on its private IPv4 interface.
It accepts one connection from the sharing device’s address with a one-use
ticket. The source checks the certificate fingerprint. ADB stays connected
for setup, controls and cleanup. The relay copies the existing scrcpy audio
stream unchanged. Decoding, mixing, synchronization and playback use the
same engine. Android capture and PC bridge audio are unchanged.

## TCP media server

1. In Audio streaming → Extra · App preferences, enable **TCP media server · Experimental**.
   It is off by default. Stop the existing connection and start a new one.
2. Connect directly to the sharing device through ADB. Prefer encrypted Wireless
   debugging. The sharing device does not need cpyshare installed for this test.
3. Start a track on the source. Compare the mixer, Android media player and
   the source app. Check the title, artist, artwork, duration and elapsed time.
   Pause for ten seconds, resume, seek on the source and change tracks and apps.
   Progress should stop when paused and jump after a seek. Live streams can omit
   duration, and some players hide the title or cover.
4. Test Previous, Rewind, Play, Pause, Fast-forward, Next and Refresh. Check the
   lock screen too. Server pause and stop continue to use existing settings.
   Test two sources separately if available.
5. Check **Show diagnostics**. A working connection starts with **TCP**.
   **Artwork received** means a real image arrived. **App icon** or **badge**
   identifies the fallback. **TCP fallback** includes the failure stage and
   switches this connection back to the existing media helper.
6. Disable the option and reconnect to compare both paths. If details differ,
   record the Android version, player, connection type and the Media line in
   diagnostics. Avoid sharing IP addresses, pairing codes or private track names.

### Media server scope and permissions

The listener starts a temporary helper via authorized ADB. The helper binds
only to 127.0.0.1 on the source and accepts one connection with a random ticket
delivered through ADB. This does not encrypt legacy ADB. The helper accepts
snapshot, current app icon and six source control requests only. It samples
Android's active media session about once per second and reuses unchanged art.
The receiver advances the position using the published playback speed.

For Android capture, the sender must allow remote media controls. The listener
needs an existing saved Wireless debugging pairing and the corresponding
media-info preference enabled. That connection reads details only. Controls
continue over the sender-approved channel. PC bridge sessions are unchanged.

The media helper closes on disconnect or idle timeout. It needs no notification
listener or external artwork lookup. The media switch alone leaves audio
transport unchanged.
