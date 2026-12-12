# Capture on Linux

Run `./install.sh` from the checkout as your desktop user. The installer deploys the microphone and webcam helpers and user services, runs the Python and Rust tests and builds the application. It preserves settings and backs up changed installed files under `~/.local/state/cpyshare-control/install-backups/`.

## Existing installation

Run `~/.local/bin/cpyshare-control-doctor` to inspect prerequisites. A working older privileged allocator can still be used with its protected registry. Keep it in place. The normal installer does not start capture or load kernel modules.

## New webcam installation

Run `./install.sh --with-webcam` for the distribution's loopback utility and first-time privileged allocator setup. Review [allocator authorization](allocator-authorization.md) before approving. The kernel module must be compatible with your running kernel. Your distribution may require a separate package source, kernel headers or Secure Boot signing. The installer leaves kernel and boot security settings to the administrator.

Check the new authorization action and user installation with the following commands.

    pkaction --action-id org.cpyshare.control.v4l2.ensure --verbose

The root installer refuses to overwrite an existing helper. To remove the system-wide helper and policy, see [webcam removal](../docs/uninstall.md#system-wide-webcam-support). Loading the kernel module remains an administrator task.

Open **cpyshare control** and authorize the device you want to use. Enable microphone and webcam capture explicitly. Fresh profiles receive neutral settings without a hardcoded video node.

## Runtime webcam ownership

The GUI provisions an output through the privileged allocator when no verified runtime output exists. Runtime state is root-owned under `/run/cpyshare-control-v4l2`. Leave this data on its original machine. A different free video node may be chosen after reboot. The allocator keeps existing third-party outputs intact.

The wrapper supplies a verified `CPYSHARE_WEBCAM_SINK` for the selected profile. Visible labels use that profile's name.

## Preview

The preview opens a scrcpy camera window for twenty seconds. A per-device token prevents an old timer from closing a renewed preview. Expiry uses a systemd user timer and continues after the GUI closes.

## Limits

Loading the kernel module, updating an existing privileged helper and resolving stale registration records may require an administrator. See the [allocator notes](allocator-prototype.md).
