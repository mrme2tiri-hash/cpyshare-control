# Webcam allocator

The webcam allocator uses a protected runtime registry to keep each virtual camera associated with its device profile. The GTK panel requests provisioning through the [installed Polkit action](allocator-authorization.md).

Run the following command to test allocation with a simulated backend.

```bash
python3 -B -m unittest discover -s tests -p test_v4l2_allocator.py -v
```

- Runtime state is root-owned under `/run/cpyshare-control-v4l2` and is recreated after reboot.
- Each new output requests exclusive capabilities and two buffers. Labels are limited to 31 UTF-8 bytes.
- The allocator checks identity before reuse. It leaves unrelated cameras, kernel module settings and ADB connections alone.
- A failed registration can leave an idle output until reboot. The allocator has no automatic deletion or stale-record recovery command.
