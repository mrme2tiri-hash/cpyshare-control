# Testing the experimental TCP media server

Install the signed 0.12.0 APK on the **listener**. It uses the same package and
certificate as 0.11.5. Android normally prevents installing a lower version
over a newer one. Turn off the experiment and reconnect to go back to
the previous media transport without uninstalling the app.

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

## Scope and permissions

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

No notification listener, external artwork search, permanent server or new
audio transport is involved. The helper closes on disconnect or idle timeout.
