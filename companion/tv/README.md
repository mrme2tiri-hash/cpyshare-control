# cpyshare TV · experimental sender

This standalone APK sends permitted Fire TV media audio to one Android phone, Android tablet or Linux receiver on your private network. The receiver uses the direct audio protocol in the 0.5.0 test build. AudioRelay is not required or protocol-compatible.

## Check your TV first

Look under **Settings → My Fire TV → About**. Check [Amazon’s device table](https://developer.amazon.com/docs/device-specs/identify-fire-tv-devices) for Android API 29 or later. Fire OS 8 is a candidate. Fire OS 7 and earlier lack Android 10 playback capture. Vega OS cannot use this APK. Even a compatible Android version may have vendor restrictions. This is a hardware test build.

## Install from Fedora

Download the TV APK and the 0.5.0 Android companion APK. Install the companion on the phone. For an existing PC control pairing, the APK on the phone must also match the one bundled with your Linux app.

1. On the TV enable **ADB Debugging** in Developer Options temporarily. Find the TV's private IP address in **About → Network**. Use only a trusted home network. Never forward port 5555.
2. Run the following in a terminal. Enter the TV address when prompted and approve the connection on the TV. The two getprop commands show the model and Android API level. If the level is below 29, skip installation.

```bash
cd ~/Downloads
read -rp 'Fire TV private IPv4 address: ' tv
adb connect "$tv:5555"
adb -s "$tv:5555" shell getprop ro.product.model
adb -s "$tv:5555" shell getprop ro.build.version.sdk
```

3. For API 29 and above, run these commands.

```bash
adb -s "$tv:5555" install -r cpyshare-tv-0.5.0-tv1.apk
adb -s "$tv:5555" shell am start -n local.cpyshare.tv/local.tablet.companion.TvActivity
adb disconnect "$tv:5555"
```

4. Turn ADB Debugging off again on Fire TV. For future launches use the app library or **Settings → Applications → Manage Installed Applications → cpyshare TV → Launch application**. No ADB connection or PC is needed while listening.

## Listen

1. Open cpyshare TV and select **Start sharing audio**. Approve audio recording and screen capture. Android needs both permissions for media playback capture. No video or microphone is transmitted.
2. Use a phone QR reader that can copy plain text locally. Copy the complete text beginning with `cpy1/`. The invitation contains a secret, so do not search for it online, post a screenshot or share it. The invite works once and expires in two minutes if unused.
3. On the phone tap **cpyshare control → Direct audio · Send or receive**, paste the text into **Receive from Android**, and tap **Listen**. Start at low volume.
4. After the TV says **Receiver connected**, press Home and play a video that permits capture. Test with the phone speaker first. Bluetooth headphones add another possible source of delay. The TV can keep playing locally. Use the TV speaker controls if you need private listening.
5. Return to cpyshare TV to see the last detected audio or press **Stop sharing**. Stop on the phone with **Stop direct audio**. A new connection requires fresh consent and a new QR code.

## Diagnose the result

- **No permission prompt or no QR** — verify the Android version, permissions and private IPv4 connection. Device firmware may lack a working MediaProjection consent screen.
- **QR appears but connection fails** — check guest Wi-Fi isolation and retry with a new invite. Use a QR scanner that copies text exactly.
- **Connected, no audio detected** — try an allowed local video or YouTube and compare it with the target app. If available, try temporary PCM stereo output in Fire TV audio settings, then revert if it makes no difference. Android applications and device firmware can exclude audio from capture. The indicator detects samples above roughly −60 dBFS. Very quiet material can register as silence.
- **Audio detected, phone silent** — check phone media volume and output routing.
- **Sound lags** — compare phone speaker, wired and Bluetooth outputs. Note whether delay is constant or grows. There is no guarantee of exact lip sync.

## Build from source

Use the same SDK 35 and Java setup as the companion. From the repository root run `bash companion/build.sh --tv`. The output is `companion/build/cpyshare-tv.apk`. This package has its own app ID, `local.cpyshare.tv`. The ordinary companion build uses `bash companion/build.sh`.

QR encoding uses [Project Nayuki QR Code generator v1.8.0](https://github.com/nayuki/QR-Code-generator/tree/v1.8.0/java/src/main/java/io/nayuki/qrcodegen), MIT license, in `qr/`. License notices are retained in the four Java source files. Android capture is subject to [Android playback capture policy](https://developer.android.com/media/platform/av-capture).
