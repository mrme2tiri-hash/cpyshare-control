use crate::sessions::report;
use std::collections::HashMap;
use std::process::{Child, Command};
use std::thread::sleep;
use std::time::{Duration, Instant};

fn secs(s: u64) {
    sleep(Duration::from_secs(s));
}

pub(crate) fn load_env() -> HashMap<String, String> {
    std::fs::read_to_string(crate::env_path())
        .unwrap_or_default()
        .lines()
        .filter_map(|l| l.split_once('='))
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect()
}

// Existing installations keep their shared defaults until a device overrides them.
pub(crate) fn session_env(device: &crate::profiles::DeviceProfile) -> HashMap<String, String> {
    let mut env = load_env();
    if !env.is_empty() {
        for &key in crate::profiles::AUDIO_KEYS
            .iter()
            .chain(crate::profiles::VIDEO_KEYS)
        {
            if let Some(value) = device.settings.get(key) {
                env.insert(key.to_owned(), value.clone());
            }
        }
    }
    env
}

fn adb(args: &[&str]) -> String {
    Command::new(crate::adb_path())
        .args(args)
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
        .unwrap_or_default()
}

fn up(serial: &str) -> bool {
    adb(&["devices"]).lines().skip(1).any(|l| {
        let mut it = l.split_whitespace();
        it.next() == Some(serial) && it.next() == Some("device")
    })
}

fn parse_volume_index(output: &str) -> Option<u32> {
    // Fail closed on diagnostics, a truncated range or conflicting readings.
    let mut readings = output.lines().filter_map(|line| {
        let line = line.trim();
        line.strip_prefix("[V] ")
            .or_else(|| line.strip_prefix("[v] "))
            .unwrap_or(line)
            .strip_prefix("volume is ")
    });
    let (index, range) = readings.next()?.split_once(" in range [")?;
    let (min, max) = range.strip_suffix(']')?.split_once("..")?;
    let (min, max) = (min.parse::<u32>().ok()?, max.parse::<u32>().ok()?);
    let index = index.parse().ok()?;
    (readings.next().is_none() && min < max && (min..=max).contains(&index)).then_some(index)
}

fn volume_command(serial: &str) -> Command {
    let mut cmd = Command::new("timeout");
    cmd.args(["--kill-after=1s", "2s"])
        .arg(crate::adb_path())
        .args(["-s", serial, "shell"]);
    cmd
}

pub(crate) fn volume_index(serial: &str) -> Option<u32> {
    let out = volume_command(serial)
        .args(["cmd", "media_session", "volume", "--stream", "3", "--get"])
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    parse_volume_index(&String::from_utf8_lossy(&out.stdout))
}

fn floor_enabled(
    env: &HashMap<String, String>,
    settings: &HashMap<String, String>,
    audio_args: &[String],
) -> bool {
    crate::volume_floor::enabled(env, settings) && audio_args.iter().any(|a| a == "--audio-dup")
}

// Only this supervisor owns the audio child. A worker can read an index,
// but only a still-live, opted-in session can act on its result.
#[derive(Default)]
struct FloorPoll {
    pending: Option<std::thread::JoinHandle<Option<u32>>>,
    pressed: bool,
}

impl FloorPoll {
    fn observe(&mut self, index: Option<u32>) -> bool {
        // A volume key can target another stream. Never keep sending keys
        // if Android ignores it or continues to report zero.
        match index {
            Some(0) => !std::mem::replace(&mut self.pressed, true),
            Some(_) => {
                self.pressed = false;
                false
            }
            None => false,
        }
    }

    fn poll(&mut self, serial: &str, tick: u32) {
        if self.pending.as_ref().is_some_and(|task| task.is_finished()) {
            let index = self.pending.take().unwrap().join().ok().flatten();
            if self.observe(index) {
                let mut cmd = volume_command(serial);
                std::thread::spawn(move || {
                    let _ = cmd
                        .args(["input", "keyevent", "KEYCODE_VOLUME_UP"])
                        .output();
                });
            }
        }
        if tick.is_multiple_of(4) && self.pending.is_none() {
            let serial = serial.to_owned();
            self.pending = Some(std::thread::spawn(move || volume_index(&serial)));
        }
    }
}

const UNLOCK_RATIO: &str = "--no-window-aspect-ratio-lock";

// Prefer the distribution client and its matching server for both children.
// Keep the private toolchain on PATH for older distro packages and ADB.
fn scrcpy_program() -> &'static std::path::Path {
    static PROGRAM: std::sync::OnceLock<std::path::PathBuf> = std::sync::OnceLock::new();
    PROGRAM.get_or_init(|| {
        let path = std::env::var_os("PATH").unwrap_or_default();
        let system = std::path::Path::new("/usr/bin/scrcpy");
        if std::env::split_paths(&path).any(|dir| dir == std::path::Path::new("/usr/bin"))
            && system.is_file()
            && Command::new(system)
                .arg("--help")
                .output()
                .is_ok_and(|out| {
                    let help = format!(
                        "{}{}",
                        String::from_utf8_lossy(&out.stdout),
                        String::from_utf8_lossy(&out.stderr)
                    );
                    out.status.success() && compatible_client(&help)
                })
        {
            return system.to_owned();
        }
        use std::os::unix::fs::PermissionsExt;
        std::env::split_paths(&path)
            .map(|dir| dir.join("scrcpy"))
            .find(|file| {
                file.metadata()
                    .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
            })
            .unwrap_or_else(|| "scrcpy".into())
    })
}

fn compatible_client(help: &str) -> bool {
    [
        "--audio-dup",
        "--audio-source=",
        "--audio-buffer=",
        "--no-video",
        "--no-audio",
        "--no-mouse-hover",
        "--keyboard=",
        "--mouse=",
    ]
    .iter()
    .all(|flag| help.contains(flag))
}

fn scrcpy(args: Vec<String>) -> Option<Child> {
    launch(args, None)
}

fn launch(mut args: Vec<String>, audio_profile: Option<(&str, &str)>) -> Option<Child> {
    // Older scrcpy releases have no aspect-ratio lock option. Probe once,
    // only when fullscreen is actually requested.
    static SUPPORTS_UNLOCK: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    if args.iter().any(|arg| arg == UNLOCK_RATIO)
        && !SUPPORTS_UNLOCK.get_or_init(|| {
            Command::new(scrcpy_program())
                .arg("--help")
                .output()
                .is_ok_and(|out| {
                    String::from_utf8_lossy(&out.stdout).contains(UNLOCK_RATIO)
                        || String::from_utf8_lossy(&out.stderr).contains(UNLOCK_RATIO)
                })
        })
    {
        args.retain(|arg| arg != UNLOCK_RATIO);
    }
    let mut command = Command::new(scrcpy_program());
    if let Some((id, name)) = audio_profile.filter(|(id, _)| crate::sessions::unit(id).is_ok()) {
        let mode = if args.iter().any(|a| a == "--audio-dup") {
            "--audio-dup"
        } else {
            "--audio-source=output"
        };
        let client = scrcpy_program();
        let source = if client.starts_with("/usr/bin") {
            "/usr/bin/scrcpy"
        } else if client.ends_with(".local/lib/cpyshare-control/bin/scrcpy") {
            "bundled scrcpy"
        } else {
            "scrcpy from PATH"
        };
        eprintln!("Device audio: {source} {mode}");
        // SDL supplies both names to the desktop mixer. Keep the stable
        // profile tag separate so duplicate display names cannot cross-route.
        command.env("SDL_APP_NAME", format!("scrcpy · {name}"));
        command.env("SDL_AUDIO_DEVICE_STREAM_NAME", "Playback");
        // Both SDL audio backends expose this per-profile marker through pactl.
        command.env("PULSE_PROP", format!("cpyshare.device={id}"));
        command.env(
            "PIPEWIRE_PROPS",
            format!("{{ cpyshare.device = \"{id}\" }}"),
        );
    }
    // scrcpy writes a second copy of its encoded packets into an anonymous
    // pipe. The relay drains it even when there is no phone watching.
    if audio_profile.is_none()
        && args.iter().any(|a| a == "--keyboard=uhid")
        && let Ok((reader, writer)) = std::io::pipe()
        && let Ok(mut relay) =
            Command::new(gtk::glib::home_dir().join(".local/bin/cpyshare-companion"))
                .arg("mirror-relay")
                .stdin(reader)
                .spawn()
    {
        std::thread::spawn(move || {
            let _ = relay.wait();
        });
        command.stdin(std::process::Stdio::from(std::fs::File::from(
            std::os::fd::OwnedFd::from(writer),
        )));
        args.extend([
            "--record=/proc/self/fd/0".into(),
            "--record-format=mkv".into(),
        ]);
    }
    crate::fullscreen::configure(&mut command, args.iter().any(|arg| arg == "--fullscreen"));
    command
        .args(args)
        .spawn()
        .map_err(|error| {
            eprintln!("Could not launch scrcpy: {error}");
        })
        .ok()
}

fn device_screen_on(settings: &HashMap<String, String>) -> bool {
    settings
        .get("DEVICE_SCREEN_ON")
        .map(|value| value == "1")
        .unwrap_or(false)
}

// Panel power is applied to the live display, independent of the window.
fn same_video_window(requested: &[String], applied: &[String]) -> bool {
    requested.iter().filter(|s| *s != "--turn-screen-off")
        .eq(applied.iter().filter(|s| *s != "--turn-screen-off"))
}

fn video_arguments(
    serial: &str,
    name: &str,
    settings: &HashMap<String, String>,
    env: &HashMap<String, String>,
) -> Vec<String> {
    let g = |key: &str, default: &str| env.get(key).cloned().unwrap_or_else(|| default.into());
    let mut args = vec![
        "-s".into(),
        serial.into(),
        format!("--window-title={name} Video"),
        format!("--max-size={}", g("MAX_SIZE", "800")),
        format!("--max-fps={}", g("MAX_FPS", "30")),
        format!("--video-bit-rate={}", g("VIDEO_BR", "4M")),
        "--keyboard=uhid".into(),
        "--no-audio".into(),
    ];
    if settings.get("MOUSE_FREE").is_some_and(|value| value == "1") {
        // SDK mode keeps clicks and drags. Suppress hover so pointer motion
        // alone cannot make Android show another cursor.
        args.extend(["--mouse=sdk".into(), "--no-mouse-hover".into()]);
    } else {
        args.push("-M".into());
    }
    if settings
        .get("WINDOW_FULLSCREEN")
        .is_some_and(|value| value == "1")
    {
        // Avoid applying the tablet's window geometry to a fullscreen output.
        // scrcpy still letterboxes the video to preserve its proportions.
        args.push("--fullscreen".into());
        args.push(UNLOCK_RATIO.into());
    } else if settings
        .get("WINDOW_BORDERLESS")
        .is_some_and(|value| value == "1")
    {
        args.push("--window-borderless".into());
    }
    if !device_screen_on(settings) {
        args.push("--turn-screen-off".into());
    }
    args
}

fn stop_child(video: &mut Option<Child>) {
    if let Some(mut child) = video.take() {
        let _ = child.kill();
        let _ = child.wait();
    }
}

pub fn wifi_candidates(settings: &HashMap<String, String>) -> Vec<String> {
    let mut wifi_candidates: Vec<String> = Vec::new();
    for key in [
        "LAST_WIFI",
        "WIFI",
        "WIRELESS_ADDR",
        "LAST_CONNECT",
        "LEGACY_ADDR",
    ] {
        if let Some(address) = settings.get(key)
            && !address.is_empty()
            && !wifi_candidates.contains(address)
        {
            wifi_candidates.push(address.clone());
        }
    }

    // Derive the stable legacy TCP endpoint from any known address:
    // the USB plug-in path switches ADB to TCP port 5555.
    for address in wifi_candidates.clone() {
        if let Some(host) = address.rsplit_once(':').map(|(host, _)| host) {
            let legacy = format!("{host}:5555");
            if !wifi_candidates.contains(&legacy) {
                wifi_candidates.push(legacy);
            }
        }
    }

    wifi_candidates
}

fn route(serial: &str, usb: &str) -> String {
    if serial == usb {
        return "USB".into();
    }
    match serial
        .rsplit_once(':')
        .and_then(|(_, port)| port.parse::<u16>().ok())
    {
        Some(5555) => "Wi-Fi · Legacy 5555".into(),
        Some(port) => format!("Wi-Fi · Port {port}"),
        None => "Wi-Fi".into(),
    }
}

fn audio_arguments(serial: &str, _name: &str, env: &HashMap<String, String>) -> Vec<String> {
    let bitrate = env.get("AUDIO_BR").map(String::as_str).unwrap_or("256K");
    let buffer = env.get("AUDIO_BUF").map(String::as_str).unwrap_or("100");
    let duplicate = env.get("AUDIO_DUP").is_none_or(|v| v == "1");
    // Audio has no input window. The separate video client owns control.
    vec![
        "-s".into(),
        serial.into(),
        "--no-video".into(),
        "--no-window".into(),
        "--no-control".into(),
        format!("--audio-bit-rate={bitrate}"),
        format!("--audio-buffer={buffer}"),
        if duplicate {
            "--audio-dup".into()
        } else {
            "--audio-source=output".into()
        },
    ]
}

fn requested_audio(serial: &str, name: &str, env: &HashMap<String, String>) -> Option<Vec<String>> {
    if env.get("ENABLE_AUDIO").is_some_and(|v| v != "1") {
        return None;
    }
    Some(audio_arguments(serial, name, env))
}

// Repeated audio failures must not tear down the mirror or cause a restart loop.
#[derive(Default)]
struct AudioRetry {
    due: Option<Instant>,
    failures: u32,
}

impl AudioRetry {
    fn schedule(&mut self, now: Instant) {
        self.due = Some(now + Duration::from_secs(1 << self.failures.min(5)));
        self.failures = self.failures.saturating_add(1);
    }
}

fn exited(child: &mut Option<Child>) -> bool {
    child
        .as_mut()
        .is_some_and(|c| matches!(c.try_wait(), Ok(Some(_))))
}

pub fn run(device_id: Option<String>) -> ! {
    adb(&["start-server"]);
    let mut reminder = crate::volume_notice::Session::default();
    loop {
        report("Checking connections…");
        let device = match device_id.as_deref() {
            Some(id) => crate::profiles::profile_by_id(id),
            None => crate::profiles::active_profile(),
        };
        let device = match device {
            Ok(device) => device,
            Err(e) => {
                eprintln!("Cannot load supervised device profile: {e}");
                secs(5);
                continue;
            }
        };

        let mut env = session_env(&device);
        let g = |k: &str, d: &str| env.get(k).cloned().unwrap_or_else(|| d.to_string());

        let Ok(existing) = crate::external::scan(&device.id) else {
            report("Checking for existing video…");
            secs(2);
            continue;
        };
        let device_name = device.name.clone();
        let usb = existing.usb.clone();
        let wifi_candidates = wifi_candidates(&device.settings);

        // Prefer a verified cable for our own streams. Leave external clients on
        // their original transport and avoid restarting adbd underneath them.
        let mut serial = existing.serial.clone();
        let wired = !usb.is_empty();
        if wired && !serial.is_empty() {
            serial = usb.clone();
        } else if wired {
            report("Preparing USB…");
            let port = adb(&["-s", &usb, "shell", "getprop", "service.adb.tcp.port"]);
            if port != "5555" {
                adb(&["-s", &usb, "tcpip", "5555"]);
                for _ in 0..10 {
                    secs(1);
                    if up(&usb) {
                        break;
                    }
                }
            }
            if up(&usb) {
                serial = usb.clone();
            }
        }

        if serial.is_empty() {
            if !wifi_candidates.is_empty() {
                report("Trying saved Wi-Fi connections…");
            }
            'outer: for wifi in &wifi_candidates {
                for _ in 0..2 {
                    adb(&["connect", wifi]);
                    if up(wifi) {
                        serial = wifi.clone();
                        break 'outer;
                    }
                    secs(2);
                }
            }
        }

        if serial.is_empty() {
            report("Waiting for device…");
            secs(5);
            continue;
        }

        if serial != usb {
            let _ = crate::profiles::update_device_settings(
                &device.id,
                &[("LAST_WIFI", serial.as_str())],
            );
        }

        let transport = route(&serial, &usb);
        report(&format!("Connecting via {transport}…"));
        println!("Using {transport}");
        // After adbd restarts it may be listed before accepting commands.
        // Proceed as soon as the selected endpoint responds.
        let mut ready = false;
        for _ in 0..12 {
            if adb(&["-s", &serial, "get-state"]) == "device" {
                ready = true;
                break;
            }
            sleep(Duration::from_millis(250));
        }
        if !ready {
            continue;
        }

        let Ok(live) = crate::external::scan(&device.id) else {
            secs(2);
            continue;
        };
        // Connecting a saved Wi-Fi endpoint can supply the missing identity
        // for an already plugged-in cable. Re-select before opening a window.
        if !live.usb.is_empty() && live.usb != serial && serial != usb {
            continue;
        }
        if live.video() && live.serial != serial && serial != usb {
            secs(1);
            continue;
        }
        let mut borrowed = live.video();
        let mut external_audio = live.audio();
        let mut borrowed_ids = live.videos;
        if !borrowed {
            // A newly started service may have missed the external window's exit.
            crate::external::take_handoff(&device.id, "");
        }
        let mut applied_audio = if external_audio {
            None
        } else {
            requested_audio(&serial, &device_name, &env)
        };
        let mut audio = applied_audio
            .clone()
            .and_then(|args| launch(args, Some((&device.id, &device_name))));
        let mut retry = AudioRetry::default();
        let mut floor = FloorPoll::default();
        let mut audio_started = Instant::now();
        let mut video_enabled = !borrowed && g("ENABLE_VIDEO", "1") == "1";
        let mut applied_video = video_arguments(&serial, &device_name, &device.settings, &env);
        let mut video = video_enabled
            .then(|| scrcpy(applied_video.clone()))
            .flatten();

        let mut fullscreen = crate::fullscreen::Startup::for_args(&applied_video);
        if !borrowed && video.is_none() && audio.is_none() {
            report("No stream started");
            secs(5);
            continue;
        }
        let started = Instant::now();
        let mut tick = 0u32;
        let mut last_status = String::new();
        let mut desktop_player = None;
        let mut returning_to_usb = false;
        loop {
            if exited(&mut video) {
                break;
            }
            if let (Some(check), Some(child)) = (&mut fullscreen, &video)
                && !check.pending(child.id())
            {
                fullscreen = None;
            }
            // Reload audio independently of video. An empty file can occur
            // during a settings write and must not reset a live stream.
            let profile = crate::profiles::profile_by_id(&device.id).ok();
            let current = profile.as_ref().map(session_env).unwrap_or_default();
            // The same service can run audio alongside an existing mirror.
            // When the user replaces that mirror, start only the video child.
            // USB plug-in and login launchers may start after this service.
            // Yield our stream to the matching client instead of keeping two.
            if tick.is_multiple_of(if borrowed || external_audio { 2 } else { 4 })
                && !current.is_empty()
                && let Ok(live) = crate::external::scan(&device.id)
            {
                if serial != usb && !live.usb.is_empty() {
                    returning_to_usb = true;
                    break;
                }
                external_audio = live.audio();
                if live.video() {
                    if !borrowed {
                        stop_child(&mut video);
                        video_enabled = false;
                        fullscreen = None;
                        borrowed = true;
                    }
                    borrowed_ids = live.videos;
                } else if borrowed {
                    let replacing = crate::external::take_handoff(&device.id, &borrowed_ids);
                    if !replacing
                        && (current.get("ENABLE_VIDEO").is_none_or(|v| v == "1")
                            || current.get("ENABLE_AUDIO").is_some_and(|v| v == "0"))
                    {
                        // Closing the borrowed window ends this session. Do not
                        // let the normal reconnect loop reopen it behind the user.
                        stop_child(&mut audio);
                        std::process::exit(0);
                    }
                    let Ok(selected) = crate::profiles::profile_by_id(&device.id) else {
                        break;
                    };
                    borrowed = false;
                    video_enabled = current.get("ENABLE_VIDEO").is_none_or(|v| v == "1");
                    if video_enabled {
                        env = current.clone();
                        applied_video =
                            video_arguments(&serial, &device_name, &selected.settings, &env);
                        video = scrcpy(applied_video.clone());
                        fullscreen = crate::fullscreen::Startup::for_args(&applied_video);
                        if video.is_none() {
                            break;
                        }
                    }
                }
            }
            if !current.is_empty() {
                let requested = if external_audio {
                    None
                } else {
                    requested_audio(&serial, &device_name, &current)
                };
                if requested != applied_audio {
                    floor = FloorPoll::default();
                    stop_child(&mut audio);
                    applied_audio = requested;
                    retry = AudioRetry::default();
                    audio = applied_audio
                        .clone()
                        .and_then(|args| launch(args, Some((&device.id, &device_name))));
                    audio_started = Instant::now();
                }
            }
            if exited(&mut audio) {
                if audio_started.elapsed() >= Duration::from_secs(30) {
                    retry = AudioRetry::default();
                }
                audio = None;
            }
            if !borrowed && video.is_none() && audio.is_none() && applied_audio.is_none() {
                break;
            }
            if let Some(args) = &applied_audio
                && audio.is_none()
            {
                let now = Instant::now();
                match retry.due {
                    None => retry.schedule(now),
                    Some(due) if now >= due => {
                        if video.is_none() && !up(&serial) {
                            break;
                        }
                        audio = launch(args.clone(), Some((&device.id, &device_name)));
                        if audio.is_some() {
                            audio_started = Instant::now();
                            retry.due = None;
                        } else {
                            retry.schedule(now);
                        }
                    }
                    _ => {}
                }
            }
            if audio.is_some() {
                desktop_player.get_or_insert_with(|| crate::mpris::Player::start(
                    &device_name, crate::mpris::Target::Adb(serial.clone()),
                ));
            } else {
                desktop_player = None;
            }
            let playback = if let Some(child) = &audio
                && !current.is_empty()
                && let (Some(device), Some(args)) = (&profile, &applied_audio)
            {
                Some((
                    child.id(),
                    floor_enabled(&current, &device.settings, args),
                    args.iter().any(|a| a == "--audio-dup"),
                ))
            } else {
                None
            };
            if playback.is_some_and(|(_, floor_on, _)| floor_on) {
                floor.poll(&serial, tick);
            } else {
                // Discard any outstanding read when disabled or disconnected.
                floor = FloorPoll::default();
            }
            reminder.poll(
                &device.id,
                &serial,
                playback.map(|(pid, floor_on, duplicate)| (pid, duplicate && !floor_on)),
                current.contains_key(crate::volume_floor::KEY),
            );
            let stream = if borrowed {
                "External video"
            } else if video.is_some() {
                "Mirroring"
            } else {
                "Audio"
            };
            let detail = if retry.due.is_some() {
                " · Retrying audio"
            } else {
                ""
            };
            let status = format!("{stream} via {transport}{detail}");
            if status != last_status {
                report(&status);
                last_status = status;
            }

            // Keep the delayed input setup, but monitor both children during the delay.
            if tick == 6 && !borrowed {
                adb(&["-s", &serial, "shell", "input", "keyevent", "0"]);
                adb(&[
                    "-s",
                    &serial,
                    "shell",
                    "settings",
                    "put",
                    "system",
                    "pointer_speed",
                    "0",
                ]);
            }
            // Compare effective arguments so changing an inactive preference
            // (e.g. borderless under fullscreen) never restarts the mirror.
            if !borrowed
                && !current.is_empty()
                && let Some(selected) = profile
            {
                let enabled = current.get("ENABLE_VIDEO").is_none_or(|v| v == "1");
                let requested =
                    video_arguments(&serial, &device_name, &selected.settings, &current);
                let same_window = same_video_window(&requested, &applied_video);
                if video_enabled && !enabled {
                    stop_child(&mut video);
                    fullscreen = None;
                    video_enabled = false;
                } else if enabled
                    && (!video_enabled || !same_window)
                    && crate::external::scan(&device.id).is_ok_and(|s| !s.video())
                {
                    video_enabled = true;
                    println!("Applying video preferences");
                    stop_child(&mut video);
                    video = scrcpy(requested.clone());
                    fullscreen = crate::fullscreen::Startup::for_args(&requested);
                    applied_video = requested;
                    if video.is_none() {
                        eprintln!("Could not relaunch video");
                    }
                }
            }
            tick += 1;
            sleep(Duration::from_millis(500));
        }
        report(if returning_to_usb {
            "Switching to USB…"
        } else {
            "Reconnecting…"
        });
        stop_child(&mut video);
        stop_child(&mut audio);
        println!("Rechecking the connection after scrcpy exited");
        // Keep backoff for launch failures or a closed window on a working endpoint.
        if !returning_to_usb && (started.elapsed() < Duration::from_secs(2) || up(&serial)) {
            secs(2);
        }
    }
}

#[cfg(test)]
mod device_screen_tests {
    use super::*;

    #[test]
    fn live_panel_changes_keep_the_window_running() {
        let args = |value: &str| video_arguments("serial", "Test",
            &HashMap::from([("DEVICE_SCREEN_ON".into(), value.into())]), &HashMap::new());
        assert!(same_video_window(&args("0"), &args("1")));
        assert!(same_video_window(&args("1"), &args("0")));
        let mut changed = args("1");
        changed.push("--fullscreen".into());
        assert!(!same_video_window(&changed, &args("0")));
    }

    #[test]
    fn screen_defaults_to_off() {
        assert!(!device_screen_on(&HashMap::new()));
    }

    #[test]
    fn off_adds_scrcpy_screen_flag() {
        let settings = HashMap::from([("DEVICE_SCREEN_ON".into(), "0".into())]);
        let args = video_arguments("test-serial", "Test", &settings, &HashMap::new());
        assert!(args.contains(&"--turn-screen-off".into()));
        assert!(args.contains(&"--no-audio".into()));
    }

    #[test]
    fn on_does_not_suppress_default_power_on() {
        let settings = HashMap::from([("DEVICE_SCREEN_ON".into(), "1".into())]);
        let args = video_arguments("test-serial", "Test", &settings, &HashMap::new());
        assert!(
            !args
                .iter()
                .any(|value| value == "--turn-screen-off" || value == "--no-power-on")
        );
    }

    #[test]
    fn cursor_selection_matches_android_mouse_mode_after_reload() {
        for (cursor_on, stored) in [(true, "0"), (false, "1")] {
            let free = crate::window_preference_flag("MOUSE_FREE", cursor_on);
            assert_eq!(free, stored == "1");
            let settings = HashMap::from([("MOUSE_FREE".into(), stored.to_owned())]);
            let reloaded =
                crate::window_preference_flag("MOUSE_FREE", settings["MOUSE_FREE"] == "1");
            assert_eq!(reloaded, cursor_on);

            let args = video_arguments("serial", "Pad", &settings, &HashMap::new());
            assert_eq!(args.contains(&"-M".into()), cursor_on);
            assert_eq!(args.contains(&"--mouse=sdk".into()), !cursor_on);
            assert_eq!(args.contains(&"--no-mouse-hover".into()), !cursor_on);
            assert!(!args.contains(&"--mouse=disabled".into()));
        }
    }

    #[test]
    fn cursor_defaults_to_android_and_other_window_flags_keep_their_meaning() {
        let empty = HashMap::new();
        assert!(crate::window_preference_flag("MOUSE_FREE", false));
        assert!(video_arguments("serial", "Pad", &empty, &empty).contains(&"-M".into()));
        for key in ["WINDOW_FULLSCREEN", "WINDOW_BORDERLESS"] {
            for value in [true, false] {
                assert_eq!(crate::window_preference_flag(key, value), value);
            }
        }
    }

    #[test]
    fn retains_video_quality_and_window_preferences() {
        let settings = HashMap::from([
            ("MOUSE_FREE".into(), "1".into()),
            ("WINDOW_FULLSCREEN".into(), "1".into()),
            ("WINDOW_BORDERLESS".into(), "1".into()),
        ]);
        let env = HashMap::from([("MAX_FPS".into(), "24".into())]);
        let args = video_arguments("chosen-serial", "Chosen Device", &settings, &env);
        for expected in [
            "chosen-serial",
            "--window-title=Chosen Device Video",
            "--max-size=800",
            "--max-fps=24",
            "--video-bit-rate=4M",
            "--keyboard=uhid",
            "--mouse=sdk",
            "--no-audio",
            "--fullscreen",
            "--no-window-aspect-ratio-lock",
        ] {
            assert!(args.iter().any(|arg| arg == expected), "missing {expected}");
        }
        assert!(!args.contains(&"--window-borderless".into()));
    }

    #[test]
    fn fullscreen_survives_cursor_and_screen_changes() {
        let mut settings = HashMap::from([
            ("WINDOW_FULLSCREEN".into(), "1".into()),
            ("WINDOW_BORDERLESS".into(), "1".into()),
        ]);
        let env = HashMap::new();
        let initial = video_arguments("serial", "Pad", &settings, &env);
        assert!(initial.contains(&"-M".into()));
        settings.insert("WINDOW_BORDERLESS".into(), "0".into());
        assert_eq!(initial, video_arguments("serial", "Pad", &settings, &env));
        settings.insert("MOUSE_FREE".into(), "1".into());
        settings.insert("DEVICE_SCREEN_ON".into(), "1".into());
        let next = video_arguments("serial", "Pad", &settings, &env);
        assert!(next.contains(&"--fullscreen".into()));
        assert!(next.contains(&UNLOCK_RATIO.into()));
        assert!(next.contains(&"--mouse=sdk".into()));
        assert!(!next.contains(&"-M".into()));
        assert!(!next.contains(&"--turn-screen-off".into()));
    }

    #[test]
    fn windowed_modes_keep_the_default_window_geometry() {
        for borderless in [true, false] {
            let settings = HashMap::from([(
                "WINDOW_BORDERLESS".into(),
                if borderless { "1".into() } else { "0".into() },
            )]);
            let args = video_arguments("serial", "Pad", &settings, &HashMap::new());
            assert_eq!(args.contains(&"--window-borderless".into()), borderless);
            assert!(!args.contains(&"--fullscreen".into()));
            assert!(!args.contains(&UNLOCK_RATIO.into()));
        }
    }

    #[test]
    fn preference_is_registered_per_device() {
        assert!(crate::profiles::DEVICE_KEYS.contains(&"DEVICE_SCREEN_ON"));
    }
}

#[cfg(test)]
mod transport_tests {
    use super::*;

    #[test]
    fn last_working_endpoint_precedes_alternatives_and_derived_legacy() {
        let settings = HashMap::from([
            ("LAST_WIFI".into(), "192.0.2.1:37373".into()),
            ("WIFI".into(), "192.0.2.2:5555".into()),
            ("WIRELESS_ADDR".into(), "192.0.2.1:37373".into()),
            ("LAST_CONNECT".into(), "192.0.2.3:34567".into()),
        ]);
        assert_eq!(
            wifi_candidates(&settings),
            [
                "192.0.2.1:37373",
                "192.0.2.2:5555",
                "192.0.2.3:34567",
                "192.0.2.1:5555",
                "192.0.2.3:5555"
            ]
        );
    }

    #[test]
    fn reports_transport_without_exposing_serial_or_address() {
        assert_eq!(route("tablet", "tablet"), "USB");
        assert_eq!(route("192.0.2.1:5555", "tablet"), "Wi-Fi · Legacy 5555");
        assert_eq!(route("[::1]:36555", "tablet"), "Wi-Fi · Port 36555");
    }

    #[test]
    fn audio_retries_back_off_and_remain_bounded() {
        let mut retry = AudioRetry::default();
        let now = Instant::now();
        for delay in [1, 2, 4, 8, 16, 32, 32, 32] {
            retry.schedule(now);
            assert_eq!(retry.due, Some(now + Duration::from_secs(delay)));
        }
    }

    #[test]
    fn duplication_is_explicit_and_never_combined_with_output_capture() {
        for value in ["0", "1"] {
            let args = audio_arguments(
                "test",
                "demo",
                &HashMap::from([("AUDIO_DUP".into(), value.into())]),
            );
            assert_eq!(args.iter().any(|a| a == "--audio-dup"), value == "1");
            assert_eq!(
                args.iter().any(|a| a == "--audio-source=output"),
                value == "0"
            );
        }
    }

    #[test]
    fn reject_legacy_system_scrcpy() {
        assert!(!compatible_client("--no-video --no-audio"));
        assert!(compatible_client(
            "--audio-dup --audio-source= --audio-buffer= --no-video --no-audio --no-mouse-hover --keyboard= --mouse="
        ));
    }

    #[test]
    fn original_duplication_arguments_are_preserved() {
        for env in [
            HashMap::new(),
            HashMap::from([("AUDIO_DUP".into(), "1".into())]),
        ] {
            assert_eq!(
                audio_arguments("chosen", "Test", &env),
                [
                    "-s",
                    "chosen",
                    "--no-video",
                    "--no-window",
                    "--no-control",
                    "--audio-bit-rate=256K",
                    "--audio-buffer=100",
                    "--audio-dup"
                ]
            );
        }
    }

    #[test]
    fn audio_process_uses_selected_transport_and_preset() {
        let env = HashMap::from([
            ("AUDIO_DUP".into(), "0".into()),
            ("AUDIO_BUF".into(), "40".into()),
            ("AUDIO_BR".into(), "128K".into()),
        ]);
        let args = audio_arguments("chosen", "Test", &env);
        assert!(
            args.iter().any(|a| a == "--no-window") && args.iter().any(|a| a == "--no-control")
        );
        for expected in [
            "chosen",
            "--no-video",
            "--audio-buffer=40",
            "--audio-bit-rate=128K",
            "--audio-source=output",
        ] {
            assert!(args.iter().any(|arg| arg == expected));
        }
    }
}

#[cfg(test)]
mod floor_tests {
    use super::*;

    #[test]
    fn parses_media_volume_index() {
        assert_eq!(
            parse_volume_index("[V] will get volume\n[V] volume is 10 in range [0..160]"),
            Some(10)
        );
        assert_eq!(
            parse_volume_index("[V] volume is 0 in range [0..160]"),
            Some(0)
        );
        assert_eq!(parse_volume_index("error"), None);
        for invalid in [
            "error: volume is 0 in range [0..160]",
            "[V] volume is 0",
            "volume is 0 in range [0..0]",
            "volume is 0 in range [1..160]",
            "volume is 9 in range [0..8]",
            "volume is 0 in range [0..160]\nvolume is 2 in range [0..160]",
        ] {
            assert_eq!(parse_volume_index(invalid), None);
        }
    }

    #[test]
    fn floor_needs_opt_in_and_duplication() {
        let dup = vec!["--audio-dup".to_string()];
        let output = vec!["--audio-source=output".to_string()];
        let on = HashMap::from([("AUDIO_FLOOR".to_string(), "1".to_string())]);
        let empty = HashMap::new();
        let off = HashMap::from([("AUDIO_FLOOR".to_string(), "0".to_string())]);
        assert!(floor_enabled(&on, &empty, &dup));
        assert!(floor_enabled(&empty, &on, &dup));
        assert!(floor_enabled(&on, &off, &dup));
        assert!(!floor_enabled(&off, &on, &dup));
        assert!(!floor_enabled(&on, &empty, &output));
        assert!(!floor_enabled(&empty, &on, &output));
        assert!(!floor_enabled(&empty, &empty, &dup));
    }

    #[test]
    fn one_press_per_zero_even_after_failed_reads() {
        let mut poll = FloorPoll::default();
        assert!(!poll.observe(None));
        assert!(poll.observe(Some(0)));
        assert!(!poll.observe(Some(0)));
        assert!(!poll.observe(None));
        assert!(!poll.observe(Some(0)));
        assert!(!poll.observe(Some(10)));
        assert!(poll.observe(Some(0)));
    }
}
