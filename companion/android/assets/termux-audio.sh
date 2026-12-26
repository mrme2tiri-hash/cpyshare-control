#!/data/data/com.termux/files/usr/bin/bash
# cpyshare control - experimental audio-only client for your own Fire TV.
(
    set -eu
    for cmd in adb pulseaudio scrcpy; do
        command -v "$cmd" >/dev/null || {
            echo "Missing $cmd. Run the package setup step first." >&2
            exit 1
        }
    done
    echo "Legacy ADB on port 5555 is unencrypted. Use only a trusted network you control."
    echo "Stop other audio streams. Keep the TV awake and approve only your phone."
    read -r -p "Your Fire TV private IPv4 address (no port): " ip
    if ! [[ $ip =~ ^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$ ]]; then
        echo "Enter a private IPv4 address only." >&2
        exit 1
    fi
    for octet in "${BASH_REMATCH[@]:1}"; do
        if (( 10#$octet > 255 )) || [[ $octet == 0?* ]]; then
            echo "Invalid IPv4 address." >&2
            exit 1
        fi
    done
    case "$ip" in
        10.*|192.168.*|172.1[6-9].*|172.2[0-9].*|172.3[01].*) ;;
        *) echo "Use a private network you control." >&2; exit 1 ;;
    esac
    tv="$ip:5555"
    pulseaudio --check 2>/dev/null || pulseaudio --start
    devices=$(adb devices)
    opened=0
    cleanup() {
        if (( opened )); then
            adb disconnect "$tv" || echo "Disconnect the TV manually with adb disconnect $tv." >&2
        fi
        echo "When finished, turn off ADB Debugging on the TV."
    }
    trap cleanup EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    if ! awk -v tv="$tv" '$1 == tv {seen=1} END {exit !seen}' <<<"$devices"; then
        opened=1
        adb connect "$tv" || echo "Check the TV for an authorization request."
    fi
    echo "Waiting up to 30 seconds for TV authorization…"
    ready=0
    for ((i=0;i<30;i++)); do
        if [[ $(adb -s "$tv" get-state 2>/dev/null) == device ]]; then
            ready=1
            break
        fi
        sleep 1
    done
    if (( ready == 0 )); then
        echo "TV unavailable. Check its address, debugging and authorization prompt." >&2
        exit 1
    fi
    api=$(adb -s "$tv" shell getprop ro.build.version.sdk)
    api=${api//$'\r'/}
    if ! [[ $api =~ ^[0-9]{2,3}$ ]] || (( 10#$api < 30 )); then
        echo "scrcpy audio requires Android 11 (API 30) or newer on the TV." >&2
        exit 1
    fi
    echo "Starting audio only. TV speakers may mute. Ctrl+C stops playback."
    SDL_VIDEO_DRIVER=dummy SDL_VIDEODRIVER=dummy SDL_AUDIO_DRIVER=pulseaudio SDL_AUDIODRIVER=pulseaudio \
        scrcpy -s "$tv" --no-video --no-control --require-audio \
        --audio-source=output --audio-codec=raw --audio-buffer=80
)
