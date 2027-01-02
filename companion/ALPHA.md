# cpyshare Alpha for Android

From the repository root, use the normal Android build prerequisites in
[Audio Share](../docs/audio-share.md), plus OpenSSL, and run

```sh
bash companion/build.sh --alpha
```

The output is `companion/build/cpyshare-alpha.apk`. Alpha has its own app ID
(`local.tablet.companion.alpha`), purple launcher icon, task and private data.
The first build creates a signing key and password under
`${XDG_DATA_HOME:-$HOME/.local/share}/cpyshare-alpha`. Back up both files
privately. Reuse that directory for future Alpha updates. Never commit it.
The regular build, desktop installer and PC-initiated pairing still target
`local.tablet.companion`. Existing Alpha test APKs through version code 108
used that original ID. Install this Alpha separately and pair direct devices
again. No uninstall is required.

## Try the floating window

1. On Android, open a direct video session and wait for the first frame.
2. Hold **PiP** or select **Floating window** in the video mode menu.
   If Android blocks the permission, open App info → ⋮ → Allow restricted
   settings, return and enable Display over other apps for cpyshare Alpha.
   Skip the first step if no restriction applies. A short tap still opens native PiP.
   Tap Rotate to turn the device 90° or hold it to restore the original rotation.
3. Drag the dots to reposition and the lower bar to resize. Enable the
   touch icon for remote taps and swipes. View-only sessions have no touch
   toggle. Ordinary Android picture-in-picture remains available.
4. Tap minus to minimize, then drag or tap the bubble. Remote control should
   be off after reopening. Tap the corners for fullscreen and × to stop.
5. Check rotation, notification return, session disconnect and permission
   denial. Confirm the overlay disappears on stop. Some Android screens
   suppress overlays. No accessibility service is required.
