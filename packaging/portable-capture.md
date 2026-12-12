# Capture on Linux

Run `./install.sh` from the checkout as your desktop user. The installer deploys the microphone and webcam helpers and user services, runs the Python and Rust tests and builds the application. It preserves settings and backs up changed installed files under `~/.local/state/cpyshare-control/install-backups/`.

## Existing installation

Run `~/.local/bin/cpyshare-control-doctor` to inspect prerequisites. A working older privileged allocator can still be used with its protected registry. Keep it in place. The normal installer does not start capture or load kernel modules.

## New webcam installation

The normal installer leaves the webcam driver and system helper optional. The **Install Webcam** button appears below the disabled Linux Webcam controls if prerequisites are missing.

1. Click **Install Webcam** on Linux or **Capture on PC → Install Webcam on PC** in the paired companion. The companion requests the same Linux review dialog over the desktop session bus. If desktop activation is unavailable, open cpyshare control on the PC and retry. Only the local dialog can proceed to authentication. Cancel to leave the system unchanged.
2. **Root access is required. Use at your own risk.** The listed packages and their dependencies affect the whole PC. Confirm on the PC and authenticate through the desktop Polkit prompt. The application never asks for your password directly. Only use USB or Android Wireless debugging on a trusted private network.
3. Setup uses your configured package sources and the bundled helper. It checks the running kernel, requests missing tools and driver packages, and loads v4l2loopback when needed. It leaves boot settings and Secure Boot unchanged. It does not enable another repository. Fedora may need a configured source for akmod-v4l2loopback. Some distributions require manual module signing or a reboot.
4. Turn **Webcam ON** on the PC when ready. Approve creation of the selected device’s virtual output. The companion can use that output once authorized. After reboot, use the button again if the driver needs loading and authorize the first output locally.

### Older drivers on Zorin and Ubuntu

Some v4l2loopback releases, including 0.12.x, only create cameras when the driver loads. If setup previously reported a missing control device, reboot once. Select the device and click **Install Webcam** before opening other virtual camera apps. Then turn **Webcam ON** and choose the camera starting with `cpyshare-` in the receiving app.

This mode reserves one camera for the selected profile until reboot. Setup leaves other cameras alone and never unloads the driver. To switch profiles, reboot and repeat setup. If another program automatically loads the driver first, check your startup configuration. A missing `/dev/v4l2loopback` is normal for these older drivers.

The system helper can be removed with the [webcam uninstaller](../docs/uninstall.md#system-wide-webcam-support). Review packages added by the graphical setup separately with your distribution’s package manager. Shared drivers and headers are left installed.

### Command-line alternative

Run `./install.sh --with-webcam` for the distribution's loopback utility and first-time privileged allocator setup. Review [allocator authorization](allocator-authorization.md) before approving. The kernel module must be compatible with your running kernel. Your distribution may require a separate package source, kernel headers or Secure Boot signing. The installer leaves kernel and boot security settings to the administrator.

### Zorin OS and Ubuntu

If an older build of **Webcam ON** reports that `/usr/local/libexec/cpyshare-control-v4l2` is missing (exit 127), close the app and run the optional setup as your desktop user. The normal install skips this privileged helper.

```bash
curl -qfsSL https://raw.githubusercontent.com/mrme2tiri-hash/cpyshare-control/master/install-online.sh -o install-online.sh &&
bash install-online.sh mrme2tiri-hash/cpyshare-control --curl --with-webcam
```

For drivers with dynamic camera support, if `/dev/v4l2loopback` is absent, try `sudo modprobe v4l2loopback`. If it reports **Module not found**, run the following and retry Webcam ON.

```bash
sudo apt update
sudo apt install "linux-headers-$(uname -r)" v4l2loopback-dkms
sudo modprobe v4l2loopback
```

If Secure Boot rejects the module, follow your distribution’s module signing and key enrollment instructions. A reboot may be needed. Keep Secure Boot enabled. A loaded module without the control device may require a newer matching driver and utility with dynamic device creation support.

Check the new authorization action and user installation with the following commands.

    pkaction --action-id org.cpyshare.control.v4l2.ensure --verbose

The root installer refuses to overwrite an existing helper. To remove the system-wide helper and policy, see [webcam removal](../docs/uninstall.md#system-wide-webcam-support). Loading the kernel module remains an administrator task.

Open **cpyshare control** and authorize the device you want to use. Enable microphone and webcam capture explicitly. Fresh profiles receive neutral settings without a hardcoded video node.

## Runtime webcam ownership

The GUI provisions an output through the privileged allocator when no verified runtime output exists. Runtime state is root-owned under `/run/cpyshare-control-v4l2`. Leave this data on its original machine. A different free video node may be chosen after reboot. The allocator keeps existing third-party outputs intact.

The wrapper supplies a verified `CPYSHARE_WEBCAM_SINK` for the selected profile. Dynamic outputs use the profile name. Single-camera mode uses a random label and a root-owned record in `/run/cpyshare-static-webcam.json`.

## Preview

The preview opens a scrcpy camera window for twenty seconds. A per-device token prevents an old timer from closing a renewed preview. Expiry uses a systemd user timer and continues after the GUI closes.

## Limits

Loading the kernel module, updating an existing privileged helper and resolving stale registration records may require an administrator. See the [allocator notes](allocator-prototype.md).
