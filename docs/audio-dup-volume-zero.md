# Silent `--audio-dup` capture at Android media volume 0

Status: findings and a proposed fix. No code is changed in this commit.

## Problem

With duplicated audio on (`--audio-dup`, the default when `AUDIO_DUP` is unset),
the PC receives digital silence while the Android media volume is 0. The PC
stream is not muted and its volume is 100%, so cpyshare and PipeWire are not
the cause. The audio is already silent when it arrives from scrcpy.

Users who want the phone or tablet silent while the PC still plays the audio
cannot get that with duplication on the affected device.

## Environment

| Item | Value |
| --- | --- |
| PC | Fedora 44, GNOME on Wayland |
| scrcpy | 5.0.1 (Fedora package), client and server from the same package |
| Affected device | OnePlus Pad 2, Android 16, stock vendor firmware |
| Reference device | OnePlus 5 (A5000), Android 16 custom ROM, captures normally at volume 0 |
| Transport | Wireless ADB |

The audio child is launched by `engine.rs` as
`scrcpy --no-video --audio-bit-rate=... --audio-buffer=... --audio-dup`.

## What was tested

The incoming audio was measured before any Linux playback, using a short
script that runs scrcpy and compares the level at three media volumes. It reads
the volume with `adb shell cmd media_session volume --stream 3 --get` and never
changes it.

| Mode | Media volume (0-160 range) | Captured level |
| --- | --- | --- |
| `--audio-dup` | 0 | digital silence |
| `--audio-dup` | 10 (lowest nonzero step) | -4.6 dBFS peak |
| `--audio-dup` | 24 | -4.5 dBFS peak |
| `--audio-dup` | 0 again | digital silence |

Observations:

- The capture is gated at exactly 0. At any nonzero step the level is the same
  within 0.1 dB, so a very low volume costs nothing on the PC.
- `--audio-source=output` was also tried. The device volume jumped to the
  maximum while it ran, so that test could not be verified at volume 0.
- On the reference device (custom ROM, Android 16) capture works at volume 0
  with the same scrcpy and the same flags. The behavior therefore looks specific
  to the vendor firmware, not to scrcpy or to Android 16 in general.
- `adb shell cmd media_session volume --set` did not change the volume on the
  affected device, but `adb shell input keyevent KEYCODE_VOLUME_UP` and
  `KEYCODE_VOLUME_DOWN` did.
- Starting audio in output mode and then switching duplication on kept the
  capture alive at volume 0 for a while, then it went silent again without any
  change on the PC side (same scrcpy process). Priming the capture this way is
  not reliable.

## Proposed fix: optional media-volume floor

Add an opt-in setting `AUDIO_FLOOR=1` in the env file. While the audio child
runs with `--audio-dup`, the supervisor reads the media volume every few
seconds and, if it is 0, sends one `KEYCODE_VOLUME_UP`. On the affected device
this lands on the lowest nonzero step, which is nearly inaudible on the device
and captures at full level.

Sketch for `src/engine.rs`:

```rust
fn volume_index(serial: &str) -> Option<u32> {
    let out = adb(&[
        "-s", serial, "shell", "cmd", "media_session", "volume", "--stream", "3", "--get",
    ]);
    out.split("volume is ").nth(1)?.split_whitespace().next()?.parse().ok()
}

fn lift_media_floor(serial: &str) {
    if volume_index(serial) == Some(0) {
        adb(&["-s", serial, "shell", "input", "keyevent", "KEYCODE_VOLUME_UP"]);
    }
}
```

Call it from the supervisor loop, after the audio relaunch block:

```rust
if tick.is_multiple_of(4)
    && audio.is_some()
    && current.get("AUDIO_FLOOR").is_some_and(|v| v == "1")
    && applied_audio
        .as_ref()
        .is_some_and(|a| a.iter().any(|x| x == "--audio-dup"))
{
    lift_media_floor(&serial);
}
```

## Open points for the implementer

- Expose `AUDIO_FLOOR` in the UI next to the duplicate-audio toggle, and say
  that the device will not stay at volume 0 while it is on.
- Poll off the supervisor thread, or keep the interval long enough that the
  extra `adb` call does not delay video handling.
- Add a unit test for the parsing of the `volume is N in range [0..M]` line and
  for the condition that gates the key event.
- Keep the setting off by default. Devices that capture normally at volume 0
  do not need it.
- The vendor behavior is unconfirmed. If a firmware update changes it, the
  floor can simply stay off.
