# Contributors

The project maintainer designed cpyshare control, built the original Linux application, set the connection and latency priorities, and tested the software on physical Android devices.

[OpenAI Codex](https://openai.com/codex/) contributed as an AI coding assistant. Its work included the GTK interface, Android companion, USB and Wi-Fi handoff, Audio Share integration, installer, automated tests and documentation.

## Upstream projects

### [Android Debug Bridge (ADB)](https://developer.android.com/tools/adb)

Thank you to the Android Open Source Project and the ADB contributors. cpyshare control uses ADB to discover and authorize devices, connect over USB or Wi-Fi, install the Android companion and forward connections. The installer checks the local ADB client for wireless pairing support. The [ADB source tree](https://android.googlesource.com/platform/packages/modules/adb/) contains the upstream code and licensing information.

### [scrcpy](https://github.com/Genymobile/scrcpy)

Thank you to Genymobile, Romain Vimont and the scrcpy contributors. The Linux app launches scrcpy for mirroring, input, audio capture and camera streaming. The installer uses a compatible local version when available. On x86_64 it can install scrcpy or the bundled Android Debug Bridge (ADB) from the official [scrcpy 5.0.1 release](https://github.com/Genymobile/scrcpy/releases/tag/v5.0.1).

- Copyright (C) 2018 Genymobile
- Copyright (C) 2018–2026 Romain Vimont

[Apache License 2.0 and upstream copyright notices](third_party/scrcpy-LICENSE)

### [Audio Share](https://github.com/mkckr0/audio-share)

Thank you to mkckr0 and the Audio Share contributors. The optional [Audio Share 0.3.4 Linux server](https://github.com/mkckr0/audio-share/releases/tag/v0.3.4) captures sound from the selected PC output. The cpyshare control bridge reads its audio stream and sends it to the paired Android companion.

[Apache License 2.0 supplied with Audio Share](third_party/audio-share-LICENSE)

The installer checks the SHA-256 digest of each downloaded upstream release and keeps its license beside the executable. These licenses cover the respective upstream projects. cpyshare control is an independent project.
