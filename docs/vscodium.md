# Build or update cpyshare control with VSCodium

Use your Linux desktop terminal if VSCodium runs inside Flatpak. A Flatpak shell may have a different package manager, toolchain and systemd session. Run the installer as your normal desktop user.

## Install without keeping a checkout

Close running sessions and the old app before an update. Follow the [curl installation instructions](../README.md#with-curl) to download and review the installer. To update later, run the same command from the folder containing the script.

```bash
bash install-online.sh mrme2tiri-hash/cpyshare-control --curl --with-audio-share
```

Use `--git` for Git over HTTPS, `--ssh` for Git over SSH or `--gh` for the authenticated GitHub CLI. The script downloads `master` into a temporary directory. To edit the source or keep Cargo build artifacts between runs, use a checkout.

## Fresh checkout

Choose a new folder for the source. If you have an older checkout with unrelated history, keep it separate.

```bash
mkdir -p "$HOME/Projects"
git clone --branch master --single-branch https://github.com/mrme2tiri-hash/cpyshare-control.git "$HOME/Projects/cpyshare-control"
```

After the clone succeeds, build the app.

```bash
cd "$HOME/Projects/cpyshare-control" && ./install.sh
```

For a source archive, extract it, open the directory that contains Cargo.toml, then run `bash install.sh`. Archives omit Git history, so a Git pull requires a checkout.

## Existing checkout

Close the old application and stop mirroring, sharing and capture first. Save local edits and run these commands from a checkout of this repository.

```bash
git status --short --branch
git fetch --prune origin
git switch master
git pull --ff-only origin master
./install.sh
"$HOME/.local/bin/cpyshare-control"
```

## VSCodium

1. Select **File → Open Folder** and choose the directory containing Cargo.toml.
2. On native builds, use **Terminal → New Terminal**. For the Flatpak build use a separate host terminal in the same project folder.
3. Run `./install.sh --check` to see missing prerequisites or `./install.sh` to install and build.
4. Start **cpyshare control** from the app menu or run `~/.local/bin/cpyshare-control`.
5. If you use the companion, connect over USB or authorized Wi-Fi and select **Device settings → Companion → Update companion**. For a new installation, select **Install companion**. Use **Reconnect** for a valid same-signer lease or **Pair device** for a new session.

## Uninstall

Close the app and use a host terminal. From this checkout run `./uninstall.py --dry-run` to preview changes, then `./uninstall.py` to uninstall. If the checkout is gone, use `~/.local/bin/cpyshare-uninstall` or follow the [standalone removal instructions](../README.md#uninstall). See [full cleanup options](uninstall.md) before deleting profiles or shared dependencies.

## Development

For a toolchain installed by the bootstrap script, add the Rust tools to the current terminal with `export PATH="$HOME/.cargo/bin:$PATH"`. Use `cargo test --locked` and `python3 -B -m unittest discover -s tests` for the unit tests. Run `cargo build --release --locked` for a desktop binary. The installer deploys its associated helpers, APK and user units.

To back up settings, copy `~/.config/cpyshare-control/` to a private location outside the project. This directory contains device information and may include local network addresses.
