# Fire TV audio on an Android phone with Termux

This experimental route runs scrcpy on the listening phone. It needs no PC, TV companion, QR invite, root access or Termux:X11 desktop. The TV must support scrcpy audio and run Android 11 (API 30) or newer. Some Fire OS 8 models only support API 29. The phone needs a current Termux installation.

Use this for permitted media. It can help when the Fire TV cannot keep a second app running. Protected playback or a device-specific output path can still cause silence or distortion. It is not a guaranteed Prime Video fix. For commercial streaming services, a headset paired directly to the TV is another option.

## Safety

Use **only your own secure, private network**. Legacy ADB on port 5555 is unencrypted, including the forwarded audio. Authorizing the phone gives its ADB client broader access to the TV than audio alone. Never forward port 5555 or use this on public, guest, shared or someone else's Wi-Fi. Approve only the connection you initiated. Avoid selecting always allow on the TV for a one-off test.

## Setup on the phone

1. Stop other captures, including **Direct audio**, before starting. Install [Termux from F-Droid](https://f-droid.org/packages/com.termux/) on the phone or tablet. Leave USB and wireless debugging off on the phone.
2. In cpyshare control 0.6.4 open **Direct audio → Receive from Android → Fire TV audio via Termux**. In Simple mode use **Receive from Android** directly. Tap **Copy setup command**, paste into Termux and press Enter. Alternatively, run the following in Termux without upgrading cpyshare.

```bash
pkg update && pkg upgrade && pkg install x11-repo && pkg update && pkg upgrade && pkg install android-tools pulseaudio scrcpy
```

The x11-repo package makes scrcpy available. No X server needs to run. Review the package upgrade prompts. The upgrade covers the whole Termux environment. You can skip Termux altogether for companion-to-companion audio.

### When FFmpeg fails to link

If FFmpeg reports a missing symbol in `libplacebo.so`, scrcpy cannot finish configuring. Updating the package index alone leaves older runtime libraries installed. In Termux run the following and review the proposed upgrades.

```bash
pkg update && pkg upgrade
dpkg --configure -a
ffmpeg -version && scrcpy --version
```

If either version check fails, stop before running the audio helper. Check `apt policy libc++ libplacebo ffmpeg scrcpy` for packages held back or an out-of-sync mirror. Avoid deleting app data or downloading replacement libraries manually.

## Listen

1. On the TV open **Settings → My Fire TV → About → Network** and note its private IPv4 address. Enable **ADB Debugging** in Developer Options. Keep the TV awake and unlocked.
2. In the phone guide, tap **Copy audio-only script**. Paste it into the default Termux Bash shell and press Enter. Type the TV address without a port. Approve the TV prompt. If you have the script file instead, run `bash termux-audio.sh` from its directory in Termux.
3. Start with low phone media volume. Test a known working video on the phone speaker before adding Bluetooth headphones or testing another app. The TV speakers normally mute. Playback comes from Termux. The cpyshare Listen button and Quality setting do not control this route.
4. To stop, use **Ctrl+C** or **Volume Down + C** in Termux. The helper disconnects the TV connection it opened and leaves existing connections alone. Turn off ADB Debugging on the TV. To remove an existing connection manually, use `adb disconnect TV_IP:5555` with the actual address. Avoid killing the whole ADB server.

## Manual test without the companion

After installing the packages, run these steps in Termux instead of the helper. Type the address at the prompt.

```bash
read -rp 'Fire TV private IPv4 address: ' ip
tv="$ip:5555"
adb connect "$tv"
adb devices
adb -s "$tv" shell getprop ro.build.version.sdk
```

Confirm that the TV says `device` and the API level is at least 30 before continuing. Approve any pending authorization prompt on the TV first.

```bash
pulseaudio --check || pulseaudio --start
SDL_VIDEO_DRIVER=dummy SDL_VIDEODRIVER=dummy \
SDL_AUDIO_DRIVER=pulseaudio SDL_AUDIODRIVER=pulseaudio \
scrcpy -s "$tv" --no-video --no-control --require-audio \
  --audio-source=output --audio-codec=raw --audio-buffer=80
```

Stop playback with Ctrl+C, then run `adb disconnect "$tv"` if you opened the connection for this test. Disable debugging on the TV.

## What to check

- **No video**. The command explicitly disables video and control. The dummy SDL video driver lets scrcpy initialize without a visible window. A dummy-driver window icon warning alone does not indicate a failed audio stream.
- **No sound on any video**. Check `adb devices`, the TV API level, `scrcpy --version` and `pactl list short sinks`. Termux needs a working local output sink. Closing Termux or Android background restrictions can end playback.
- **Audio breaks up on every app**. In the manual command try `--audio-buffer=120`. This trades additional delay for more buffering. For less delay on a stable network try 40 ms. The raw format does not apply lossy compression.
- **Only Prime Video sounds wrong**. Another higher bitrate will not fix an already distorted source. A difference restricted to one player can indicate protected media or an audio route particular to that app. Stop if the player prevents capture.
- **Privacy**. The guide copies commands only when asked. It does not execute Termux, request root, store the TV address in the app, scan the network or silently enable debugging.

The helper was checked with real scrcpy, synthetic audio, a mock authorized TV and a Linux PulseAudio-compatible monitor. Android Termux, Fire OS and individual streaming apps still require on-device testing.

Sources include the [Termux scrcpy package](https://github.com/termux/termux-packages/blob/master/x11-packages/scrcpy/build.sh), [Termux SDL3 package](https://github.com/termux/termux-packages/blob/master/x11-packages/sdl3/build.sh) and [scrcpy audio documentation](https://github.com/Genymobile/scrcpy/blob/master/doc/audio.md).
