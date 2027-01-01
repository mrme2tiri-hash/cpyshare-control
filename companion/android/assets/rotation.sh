# Run inside the existing authorized direct video ADB session. The shell
# owns restoration, so losing the viewer does not require another connection.
exec 2>/dev/null
saved=
owned=
state() {
    auto=$(settings --user current get system accelerometer_rotation </dev/null)
    angle=$(settings --user current get system user_rotation </dev/null)
    case "$auto:$angle" in
        [01]:[0123]) echo "$auto:$angle" ;;
        [01]:null) echo "$auto:0" ;;
        *) return 1 ;;
    esac
}
current_angle() {
    # Query the active display, not the last manual lock. Rotation indices
    # are relative to the device's natural orientation, including tablets.
    value=$(dumpsys input </dev/null | sed -n 's/^ *SurfaceOrientation: *\([0-3]\) *$/\1/p' | head -n 1)
    case "$value" in [0123]) echo "$value"; return ;; esac
    value=$(dumpsys window displays </dev/null | sed -n 's/.*mRotation=ROTATION_\([0-9]*\).*/\1/p' | head -n 1)
    case "$value" in
        0) echo 0 ;; 90) echo 1 ;; 180) echo 2 ;; 270) echo 3 ;; *) return 1 ;;
    esac
}
lock() { wm user-rotation lock "$1" </dev/null >/dev/null; }
restore() {
    [ -n "$owned" ] || return 0
    now=$(state) || return 1
    # Respect a later manual change on the device.
    if [ "$now" = "$owned" ]; then
        lock "${saved#*:}" || return 1
        if [ "${saved%:*}" = 1 ]; then
            wm user-rotation free </dev/null >/dev/null
        fi
        sleep 0.15
        actual=$(state) || return 1
        if [ "$actual" != "$saved" ]; then
            if [ "$actual" = "0:${saved#*:}" ]; then owned=$actual; fi
            return 1
        fi
    fi
    owned=
    saved=
}
trap 'trap "" HUP TERM INT PIPE; restore' EXIT
trap 'exit 0' HUP TERM INT PIPE
while IFS= read -r action; do
    case "$action" in
        restore)
            if restore; then echo restored; else echo failed; fi
            ;;
        turn)
            now=$(state) || { echo failed; continue; }
            if [ "$now" != "$owned" ]; then
                saved=$now
                owned=
                if [ "${now%:*}" = 1 ]; then
                    from=$(current_angle) || { echo failed; continue; }
                else
                    from=${now#*:}
                fi
            else
                from=${owned#*:}
            fi
            next=$(((from + 1) % 4))
            previous=$owned
            owned=0:$next
            lock "$next"
            sleep 0.15
            actual=$(state)
            if [ "$actual" = "$owned" ]; then
                echo turned
            else
                if [ "$actual" = "$previous" ]; then owned=$previous; fi
                if [ -z "$actual" ]; then restore; fi
                echo failed
            fi
            ;;
        *) exit 1 ;;
    esac
done
