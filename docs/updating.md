# Update cpyshare control

Stop streaming and mirroring. Choose **Pause link** to keep a remembered pairing. Update in place without uninstalling.

## Linux

- **RPM or DEB** — Download the [latest release](https://github.com/mrme2tiri-hash/cpyshare-control/releases/latest) in your current edition. Repeat the [command for your distro](../README.md#install-or-update-on-linux).
- **Other installs** — [Repeat the installation steps](../README.md#install-from-github).

### Git installs

```bash
cd ~/cpyshare-control &&
git pull --ff-only origin master &&
./install.sh --with-audio-share
```

Use your checkout path if different. Omit `--with-audio-share` for the standard edition.

## Android

- **From Linux** — Open **Preferences → Device settings → Companion → Update companion**.
- **On Android** — Open the [matching APK](https://github.com/mrme2tiri-hash/cpyshare-control/releases) on each device and tap **Update**.

Choose **Reconnect** or **Pair device** if prompted. For troubleshooting, open **FAQ & Help**.

<details>
<summary>Show the Companion tab</summary>

<img src="share.png" width="390" alt="Update companion on Linux">

</details>
