# When duplicated audio goes silent at zero

Some Android devices send silence to the PC when media volume reaches zero.
On others, the device speaker can be silent while the PC keeps playing.
The cause of the difference is unknown.

## Choose a setting for each device

1. Connect the device and select it in cpyshare control. Start playback with
   **Play audio** and **Device settings → Audio → Duplicate audio** on.
2. Play a local song continuously. Lower Android media volume to zero.
   If the PC keeps playing, leave **Keep volume above 0** off. This is the default.
3. If both go silent, check that **Device → PC** is active and its Linux
   playback volume is above zero. Enable **Keep volume above 0** in
   **Device settings → Audio** on Linux or **Audio → Device → PC** in the
   paired companion only if some sound from the device is acceptable.
   Both switches control the same saved preference for this device.
4. To stop the workaround, turn it off while the device is connected.
   Lower the Android volume yourself if you want to mute the speaker again.

With the workaround on, the supervisor checks Android media volume about
every two seconds while that device has a live `--audio-dup` stream. At zero
it sends one `KEYCODE_VOLUME_UP`. It waits for a positive reading before
sending another press in the same stream. A volume key can control a different
stream, for example during a call. The speaker may be audible and Android
can retain the new volume when mirroring stops.

The setting also works with video off. Changing it leaves scrcpy running.
It has no effect on PC-only output, the PC volume slider or PC → device
Audio Share. It cannot make an app that excludes playback capture audible.

## Volume reminders on Linux

The desktop can show one notification per device session, even with Preferences
closed. Two consecutive checks must find the same problem. Audio restarts,
switching between USB and Wi-Fi, or another drop to zero do not reset this
limit. Stopping the session and starting it again resets the limit.

- If the device playback stream or the Linux output is muted or at zero,
  raise the indicated PC volume control.
- During duplication with the workaround off, Linux also checks Android media
  volume. At zero, it briefly samples only that device’s scrcpy stream in
  memory. If the samples are silent, the notification suggests raising Android
  volume one step or enabling **Keep volume above 0**. No recording is saved.
  An audible signal at zero needs no workaround.

The notification never changes a setting. Paused media can also be silent.
When **Audio** is open, an inline hint may appear after three checks at zero if the
selected device has a silent playback meter and a positive PC playback volume.
The hint waits for you to choose **Enable**.
A missing meter, a muted PC stream or an unreadable volume cannot trigger it.

### If you tested the earlier branch

An explicit line in `~/.config/cpyshare-control/env` overrides all device choices
and locks the switch on both Linux and Android.
`AUDIO_FLOOR=1` forces the workaround on and `AUDIO_FLOOR=0` forces it off.
Remove the line to use the per-device switches. Stop mirroring before changing
the shared setting. Existing profile choices are preserved.

Before reinstalling an older build that predates this setting, turn the switch
off for each device where you enabled it. Older builds reject unknown device
settings.

## Measurements

The test used Fedora 44, GNOME on Wayland, the distribution build of
scrcpy 5.0.1 and wireless ADB. A short in-memory recording measured the
incoming stream before Linux playback. The Linux playback stream was
unmuted at 100%.

| Android media index on a stock OnePlus Pad 2 running Android 16 | Duplicated audio received on the PC |
| --- | --- |
| 0 | Digital silence |
| 10 of 160, the lowest step reached with a volume key | −4.6 dBFS peak |
| 24 of 160 | −4.5 dBFS peak |
| Back to 0 | Digital silence |

The two positive measurements differ by 0.1 dB. The on-screen slider also
reached index 3, which sounded comparable by ear. Indexes 1 and 2 have
not been measured. A OnePlus 5 running a custom Android 16 ROM reportedly
kept playing on the PC at zero. These observations do not establish which
firmware or audio component causes the difference.

The media volume read command worked on the affected device. Setting an
absolute volume through the media session did not. The volume keys worked.
Switching from output capture to duplication briefly preserved audio at
zero, then the stream went silent without a process restart. The workaround
does not switch capture modes.

## Checking your device

- On the affected device, confirm the default behavior first. Enable the
  workaround during playback. Verify that one volume step restores sound
  and that neither scrcpy window restarts. Wait for a positive reading,
  then lower the slider again.
- On a second device that supports capture at zero, leave the switch off.
  Confirm the speaker stays at zero while the PC plays. Switch profiles
  and relaunch the desktop app to check that each choice survives.
- With duplication or playback off, confirm that no volume key is sent.
  Pause media to test the optional hint. It must never enable itself.
