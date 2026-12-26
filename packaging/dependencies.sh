# Sourced by bootstrap.sh. Probe capabilities before asking a package manager
# to install anything. This also handles distribution package name differences.
has_command() { command -v "$1" >/dev/null 2>&1; }

detect_manager() {
    local family
    family=$( . /etc/os-release 2>/dev/null; echo "${ID:-} ${ID_LIKE:-}" ) || family=""
    case " $family " in
        *" debian "*|*" ubuntu "*) echo apt-get ;;
        *" fedora "*|*" rhel "*|*" centos "*) echo dnf ;;
        *" arch "*|*" manjaro "*) echo pacman ;;
        *" opensuse"*|*" suse "*) echo zypper ;;
        *)
            local manager_name
            for manager_name in apt-get dnf pacman zypper; do
                if has_command "$manager_name"; then echo "$manager_name"; return; fi
            done
            echo unknown ;;
    esac
}

package_name() {
    # Columns are apt, dnf, pacman, zypper.
    local key=$1
    case "$key" in
        cc)             set -- gcc gcc gcc gcc ;;
        pkg-config)     set -- pkg-config pkgconf-pkg-config pkgconf pkg-config ;;
        gtk4)           set -- libgtk-4-dev gtk4-devel gtk4 gtk4-devel ;;
        libadwaita-1)   set -- libadwaita-1-dev libadwaita-devel libadwaita libadwaita-devel ;;
        adb)            set -- adb android-tools android-tools android-tools ;;
        python3)        set -- python3 python3 python python3 ;;
        systemctl|systemd-run) set -- systemd systemd systemd systemd ;;
        sha256sum|timeout|install) set -- coreutils coreutils coreutils coreutils ;;
        pkexec)         set -- pkexec polkit polkit polkit ;;
        pactl|parec|pacat)    set -- pulseaudio-utils pulseaudio-utils libpulse pulseaudio-utils ;;
        v4l2-ctl)       set -- v4l-utils v4l-utils v4l-utils v4l-utils ;;
        v4l2loopback-ctl) set -- v4l2loopback-utils v4l2loopback v4l2loopback-utils v4l2loopback-utils ;;
        update-desktop-database) set -- desktop-file-utils desktop-file-utils desktop-file-utils desktop-file-utils ;;
        awk)            set -- gawk gawk gawk gawk ;;
        *) echo "$key"; return ;;
    esac
    case "$manager" in
        apt-get) echo "$1" ;; dnf) echo "$2" ;; pacman) echo "$3" ;; zypper) echo "$4" ;;
        *) echo "$key" ;;
    esac
}

need_package() {
    local pkg
    pkg=$(package_name "$1")
    if [[ " ${packages[*]} " != *" $pkg "* ]]; then packages+=("$pkg"); fi
}

adb_pair_ready() {
    local help
    help=$("${1:-adb}" help 2>&1) || return 1
    grep -Eq '^[[:space:]]*pair[[:space:]]+HOST' <<<"$help"
}

scrcpy_ready() {
    local help option
    help=$(scrcpy --help 2>&1) || return 1
    for option in --no-mouse-hover --audio-dup --no-window --keyboard= --mouse= --camera-facing --v4l2-sink --capture-orientation --no-playback --audio-source= --audio-buffer=; do
        [[ "$help" == *"$option"* ]] || return 1
    done
}

rust_ready() {
    local tool version major minor
    for tool in rustc cargo; do
        version=$("$tool" --version 2>/dev/null) || return 1
        [[ "$version" =~ ^[a-z]+[[:space:]]+([0-9]+)\.([0-9]+)\. ]] || return 1
        major=${BASH_REMATCH[1]}
        minor=${BASH_REMATCH[2]}
        (( major > 1 || (major == 1 && minor >= 92) )) || return 1
    done
}

python_ready() {
    python3 -c 'import ssl,sys; sys.exit(sys.version_info < (3, 10))' 2>/dev/null
}

static_webcam_ready() { [[ -f /run/cpyshare-static-webcam.json && -d /sys/module/v4l2loopback ]]; }

probe_dependencies() {
    packages=()
    need_rust=0
    need_scrcpy=0
    need_adb=0
    adb_pair_ready || need_adb=1
    need_python=0
    local tool
    for tool in cc pkg-config adb python3 systemctl systemd-run awk timeout openssl \
            curl tar gzip sha256sum install update-desktop-database pactl parec pacat pkexec wmctrl; do
        has_command "$tool" || need_package "$tool"
    done
    # APT does not install recommended packages here. Include the Android
    # USB rules when adb itself is being installed on an Ubuntu-based host.
    if [[ $manager == apt-get && " ${packages[*]} " == *" adb "* ]] &&
       [[ ! -e /lib/udev/rules.d/51-android.rules && ! -e /etc/udev/rules.d/51-android.rules ]]; then
        need_package android-sdk-platform-tools-common
    fi
    for tool in gtk4 libadwaita-1; do
        pkg-config --exists "$tool" 2>/dev/null || need_package "$tool"
    done
    if ((audio)) && ! has_command pavucontrol; then need_package pavucontrol; fi
    if ((webcam)) && ! has_command v4l2-ctl; then need_package v4l2-ctl; fi
    if ((webcam)) && ! static_webcam_ready && ! has_command v4l2loopback-ctl; then need_package v4l2loopback-ctl; fi
    python_ready || need_python=1
    rust_ready || need_rust=1
    if ! scrcpy_ready; then
        if [[ $(uname -m) == x86_64 ]]; then need_scrcpy=1; else need_package scrcpy; fi
    fi
}

as_admin() {
    if has_command sudo; then sudo "$@"
    elif has_command doas; then doas "$@"
    else echo "Install the listed packages as an administrator, then run ./install.sh again." >&2; return 1
    fi
}

install_packages() {
    local -a yes=()
    if ((assume_yes)); then yes=(-y); fi
    case "$manager" in
        apt-get)
            as_admin apt-get update
            as_admin apt-get install "${yes[@]}" --no-remove --no-install-recommends "${packages[@]}" ;;
        dnf) as_admin dnf install "${yes[@]}" "${packages[@]}" ;;
        pacman)
            if ((assume_yes)); then yes=(--noconfirm); fi
            as_admin pacman -S --needed "${yes[@]}" "${packages[@]}" ;;
        zypper)
            if ((assume_yes)); then yes=(--non-interactive); fi
            as_admin zypper "${yes[@]}" install "${packages[@]}" ;;
        *) echo "No supported package manager. Install the listed tools manually and rerun." >&2; return 1 ;;
    esac
}

# A missing command does not prove that the package is missing. Compare the
# installed package names on both sides of the transaction. Only record direct
# requests, never pre-existing packages or the package manager's dependencies.
installed_package_names() {
    case "$manager" in
        apt-get) dpkg-query -W -f='${Package} ${db:Status-Status}\n' | awk '$2 == "installed" {print $1}' ;;
        dnf|zypper) rpm -qa --qf '%{NAME}\n' ;;
        pacman) pacman -Qq ;;
        *) return 1 ;;
    esac
}

install_and_record_packages() {
    local before after pkg state="$HOME/.local/state/cpyshare-control"
    local -a added=()
    before=$(installed_package_names) || before=
    install_packages
    after=$(installed_package_names) || after=
    if [[ -z $before || -z $after ]]; then
        echo "Package inventory unavailable. Skipping package removal records." >&2
        return 0
    fi
    for pkg in "${packages[@]}"; do
        if ! grep -Fxq -- "$pkg" <<<"$before" && grep -Fxq -- "$pkg" <<<"$after"; then
            added+=("$pkg")
        fi
    done
    if ((${#added[@]})); then
        ( umask 077
          mkdir -p "$state"
          [[ ! -L "$state/packages.$manager" ]] || exit 1
          printf '%s\n' "${added[@]}" >> "$state/packages.$manager"
        ) || echo "Could not save package removal records." >&2
    fi
}

download_file() {
    curl --fail --location --show-error --proto '=https' --proto-redir '=https' \
        --retry 2 --connect-timeout 15 --max-time 240 --output "$2" "$1"
}

install_rust() {
    if ! has_command rustup; then
        local arch url checksum
        case $(uname -m) in
            x86_64|aarch64) arch=$(uname -m) ;;
            *) echo "Install Rust and Cargo 1.92+ for this CPU and rerun." >&2; return 1 ;;
        esac
        url="https://static.rust-lang.org/rustup/dist/$arch-unknown-linux-gnu/rustup-init"
        download_file "$url" "$work/rustup-init"
        download_file "$url.sha256" "$work/rustup-init.sha256"
        checksum=$(awk 'NR == 1 {print $1}' "$work/rustup-init.sha256")
        [[ "$checksum" =~ ^[[:xdigit:]]{64}$ ]] || return 1
        printf '%s  %s\n' "$checksum" "$work/rustup-init" | sha256sum --check
        chmod 700 "$work/rustup-init"
        "$work/rustup-init" -y --no-modify-path --default-toolchain none
    fi
    rustup toolchain install stable --profile minimal
    export RUSTUP_TOOLCHAIN=stable
}

install_android_tools() {
    # Official static Linux release and checksum from Genymobile/scrcpy v5.0.1.
    local name=scrcpy-linux-x86_64-v5.0.1
    local digest=9f969d30cc574816077edecda65719c1c70b0aee1df1ba5fa00779ac07b8fd6e
    download_file "https://github.com/Genymobile/scrcpy/releases/download/v5.0.1/$name.tar.gz" "$work/scrcpy.tar.gz"
    printf '%s  %s\n' "$digest" "$work/scrcpy.tar.gz" | sha256sum --check
    mkdir -p "$lib/bin" "$lib/$name"
    tar -xzf "$work/scrcpy.tar.gz" --no-same-owner -C "$work" "$name"
    local item
    local -a items=(LICENSE)
    if ((need_scrcpy)); then items+=(scrcpy scrcpy-server scrcpy.png disconnected.png); fi
    if ((need_adb)); then
        adb_pair_ready "$work/$name/adb" || { echo "Bundled ADB cannot pair on this system." >&2; return 1; }
        items+=(adb)
    fi
    for item in "${items[@]}"; do
        install -m 644 "$work/$name/$item" "$lib/$name/$item.new"
        if [[ $item == scrcpy || $item == adb ]]; then chmod 755 "$lib/$name/$item.new"; fi
        mv -f "$lib/$name/$item.new" "$lib/$name/$item"
    done
    if ((need_scrcpy)); then ln -sfn "../$name/scrcpy" "$lib/bin/scrcpy"; fi
    if ((need_adb)); then ln -sfn "../$name/adb" "$lib/bin/adb"; fi
    hash -r
}
