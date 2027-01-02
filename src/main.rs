mod backup;
mod appearance;
use adw::prelude::*;
use gtk::{gio, glib};
use std::path::PathBuf;
use std::process::Command;
mod adb_qr;
mod add_device_pairing;
mod audio_share;
mod companion;
mod dashboard;
mod desktop;
mod device_screen;
mod direct_audio;
mod screen_view;
mod discovery;
mod engine;
mod keypad;
mod external;
mod fullscreen;
mod mic_meter;
mod microphones;
mod mixer;
mod mpris;
mod on_off;
mod pairing_fields;
mod profiles;
mod sessions;
mod usb_start;
mod volume_floor;
mod volume_notice;
mod webcam_controls;
mod webcam_outputs;
mod webcam_setup;
mod webcams;
mod wireless_picker;
mod windows;
mod rustdesk;

const UNIT: &str = "cpyshare-scrcpy.service";

// A desktop launcher may not inherit the same PATH as the systemd units.
fn adb_path() -> PathBuf {
    std::env::var_os("HOME")
        .map(|home| PathBuf::from(home).join(".local/lib/cpyshare-control/bin/adb"))
        .filter(|path| path.is_file())
        .unwrap_or_else(|| PathBuf::from("adb"))
}

const OLD_ADB: &str = "This PC’s ADB lacks wireless pairing. Run the latest ./install.sh and reopen cpyshare control, or install current Android Platform Tools.";

fn run(cmd: impl AsRef<std::ffi::OsStr>, args: &[&str]) -> String {
    Command::new(cmd)
        .args(args)
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
        .unwrap_or_default()
}

fn env_path() -> PathBuf {
    PathBuf::from(std::env::var("HOME").unwrap_or_default()).join(".config/cpyshare-control/env")
}

fn env_get(key: &str) -> Option<String> {
    if profiles::device_key(key) {
        match profiles::active_profile() {
            Ok(device) => {
                let value = device.settings.get(key);
                if value.is_some() || profiles::DEVICE_KEYS.contains(&key) {
                    return value.cloned();
                }
            }
            Err(e) => {
                eprintln!("Cannot read device settings: {e}");
                return None;
            }
        };
    }
    let s = std::fs::read_to_string(env_path()).ok()?;
    s.lines()
        .filter_map(|l| l.split_once('='))
        .find(|(k, _)| *k == key)
        .map(|(_, v)| v.to_string())
}

fn env_set(key: &str, val: &str) {
    if profiles::device_key(key) {
        let result = profiles::with_store(|store| {
            let id = store.active_device.clone();
            let device = store
                .devices
                .iter_mut()
                .find(|device| device.id == id)
                .ok_or_else(|| {
                    std::io::Error::new(
                        std::io::ErrorKind::InvalidData,
                        "Selected device does not exist",
                    )
                })?;
            device.settings.insert(key.to_string(), val.to_string());
            Ok(())
        });
        if let Err(e) = result {
            eprintln!("Cannot save device settings: {e}");
        }
        return;
    }
    let path = env_path();
    let s = std::fs::read_to_string(&path).unwrap_or_default();
    let mut found = false;
    let mut lines: Vec<String> = s
        .lines()
        .map(|l| match l.split_once('=') {
            Some((k, _)) if k == key => {
                found = true;
                format!("{key}={val}")
            }
            _ => l.to_string(),
        })
        .collect();
    if !found {
        lines.push(format!("{key}={val}"));
    }
    let _ = std::fs::write(&path, lines.join("\n") + "\n");
}

fn status_text() -> String {
    let selected = match profiles::active_profile() {
        Ok(device) => device,
        Err(e) => return format!("Cannot load selected device: {e}"),
    };
    let state = match external::display(&selected.id).map(|(state, _)| state.running) {
        Ok(true) => "running".to_string(),
        Ok(false) => "stopped".to_string(),
        Err(e) => format!("status error: {e}"),
    };
    let others = match sessions::running() {
        Ok(ids) => ids
            .into_iter()
            .filter(|id| id != &selected.id)
            .collect::<Vec<_>>(),
        Err(e) => return format!("Cannot list sessions: {e}"),
    };
    let extra = if others.is_empty() {
        String::new()
    } else {
        format!("\nOther sessions: {}", others.join(", "))
    };
    format!(
        "Device: {}\nSession: {}{}\nADB:\n{}",
        selected.name,
        state,
        extra,
        run(adb_path(), &["devices", "-l"])
    )
}

fn clear_message(label: &gtk::Label) {
    // Successful actions clear transient messages. The session summary is
    // maintained separately so polling never erases an actionable error.
    label.set_text("");
}

fn apply_flags(label: &gtk::Label) {
    let device = match profiles::active_profile() {
        Ok(device) => device,
        Err(e) => {
            label.set_text(&format!("Cannot read device: {e}"));
            return;
        }
    };
    let audio = env_get("ENABLE_AUDIO").unwrap_or_else(|| "1".into());
    let video = env_get("ENABLE_VIDEO").unwrap_or_else(|| "1".into());
    let label = label.clone();
    glib::spawn_future_local(async move {
        let outcome = gio::spawn_blocking(move || {
            if external::scan(&device.id)?.video() {
                return Ok(());
            }
            if audio == "0" && video == "0" {
                sessions::stop(&device.id)
            } else {
                Ok(())
            }
        })
        .await;
        match outcome {
            Ok(Ok(())) => clear_message(&label),
            Ok(Err(e)) => label.set_text(&format!("Could not apply settings: {e}")),
            Err(_) => label.set_text("Settings task failed unexpectedly."),
        }
    });
}

fn control_row(title: &str, control: &impl IsA<gtk::Widget>) -> gtk::Box {
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let name = gtk::Label::new(Some(title));
    name.set_hexpand(true);
    name.set_xalign(0.0);
    row.append(&name);
    if title == "Keep volume above 0" {
        row.append(&dashboard::help("floor"));
    }
    row.append(control);
    row
}

// Companion writes arrive from another process. Refresh the actions without
// invoking their click handlers or restarting the session a second time.
fn watch_stream(widget: &gtk::Box, refresh: impl Fn() + 'static) {
    if let Ok(monitor) = gio::File::for_path(env_path().parent().unwrap())
        .monitor_directory(gio::FileMonitorFlags::NONE, gio::Cancellable::NONE)
    {
        monitor.connect_changed(move |_, file, _, event| {
            if matches!(
                event,
                gio::FileMonitorEvent::ChangesDoneHint | gio::FileMonitorEvent::Created
            ) && file
                .basename()
                .is_some_and(|name| matches!(name.to_str(), Some("env" | "devices.json")))
            {
                refresh();
            }
        });
        widget.connect_destroy(move |_| {
            monitor.cancel();
        });
    }
}

fn flag_row(title: &str, key: &'static str, status: &gtk::Label) -> gtk::Box {
    let enabled = move || env_get(key).is_none_or(|value| value == "1");
    let (buttons, action) = on_off::new(title, enabled());
    match key {
        "ENABLE_VIDEO" => external::bind(&action, "video", enabled),
        "ENABLE_AUDIO" => external::bind(&action, "playback", enabled),
        _ => {}
    }
    let st = status.clone();
    let weak = action.downgrade();
    watch_stream(&buttons, move || {
        if let Some(action) = weak.upgrade() {
            on_off::set(&action, enabled());
        }
    });
    let weak_buttons = buttons.downgrade();
    on_off::connect(&action, move |action, state| {
        if let Ok(device) = profiles::active_profile()
            && let Some(live) = external::current(&device.id)
            && let Some(buttons) = weak_buttons.upgrade()
        {
            let change = match key {
                "ENABLE_VIDEO" if live.video() && !state => Some(external::Change::VideoOff),
                "ENABLE_AUDIO" => Some(external::Change::Audio(state)),
                _ => None,
            };
            if let Some(change) = change {
                external::change(device.id, live, change, &st, buttons.upcast());
                return;
            }
        }
        let value = if state { "1" } else { "0" };
        env_set(key, value);
        if env_get(key).as_deref() != Some(value) {
            st.set_text("Could not save the streaming preference.");
            return;
        }
        on_off::set(action, state);
        apply_flags(&st);
    });
    control_row(title, &buttons)
}

// MOUSE_FREE describes the desktop pointer. The Cursor button describes
// the Android pointer, so invert this one flag on both load and save.
fn window_preference_flag(key: &str, value: bool) -> bool {
    if key == "MOUSE_FREE" { !value } else { value }
}

fn window_preference_row(
    title: &str,
    key: &'static str,
    status: &gtk::Label,
) -> (gtk::Box, gio::SimpleAction) {
    let (buttons, action) = on_off::new(title, false);
    if key == "MOUSE_FREE" {
        buttons.set_tooltip_text(Some(
            "ON shows the Android cursor and captures the mouse. OFF keeps the pointer on Linux. Click and drag to control Android.",
        ));
    }
    match profiles::active_profile() {
        Ok(device) => {
            let saved = device.settings.get(key).is_some_and(|v| v == "1");
            external::bind(
                &action,
                match key {
                    "MOUSE_FREE" => "cursor",
                    "WINDOW_FULLSCREEN" => "fullscreen",
                    _ => "borderless",
                },
                move || window_preference_flag(key, env_get(key).as_deref() == Some("1")),
            );
            on_off::set(&action, window_preference_flag(key, saved));
            let id = device.id;
            // The paired companion can also update these preferences. Profile
            // writes are atomic renames, so watch the containing directory.
            if let Ok(dir) = profiles::directory()
                && let Ok(monitor) = gio::File::for_path(&dir)
                    .monitor_directory(gio::FileMonitorFlags::NONE, gio::Cancellable::NONE)
            {
                let weak = action.downgrade();
                let selected = id.clone();
                monitor.connect_changed(move |_, file, _, _| {
                    if file.basename().as_deref() == Some(std::path::Path::new("devices.json"))
                        && let Some(action) = weak.upgrade()
                        && let Ok(store) = profiles::DeviceStore::load()
                        && let Some(profile) = store.devices.iter().find(|p| p.id == selected)
                    {
                        let saved = profile.settings.get(key).is_some_and(|v| v == "1");
                        on_off::set(&action, window_preference_flag(key, saved));
                    }
                });
                buttons.connect_destroy(move |_| {
                    monitor.cancel();
                });
            }
            let label = status.clone();
            on_off::connect(&action, move |action, state| {
                let value = if window_preference_flag(key, state) {
                    "1"
                } else {
                    "0"
                };
                // The supervisor applies window changes to video only, just
                // like the screen preference. Leave audio and ADB alone.
                match profiles::update_device_settings(&id, &[(key, value)]) {
                    Ok(()) => {
                        on_off::set(action, state);
                        clear_message(&label);
                    }
                    Err(e) => label.set_text(&format!("Cannot save window preference: {e}")),
                }
            });
        }
        Err(e) => {
            action.set_enabled(false);
            status.set_text(&format!("Cannot read window preferences: {e}"));
        }
    }
    (control_row(title, &buttons), action)
}

fn apply_profile(
    status: &gtk::Label,
    entries: &[(&'static str, gtk::Entry)],
    values: &[(&'static str, &'static str)],
) {
    if let Err(e) =
        profiles::active_profile().and_then(|d| profiles::update_device_settings(&d.id, values))
    {
        status.set_text(&format!("Cannot save video preset: {e}"));
        return;
    }
    for (key, value) in values {
        if let Some((_, entry)) = entries.iter().find(|(k, _)| k == key) {
            entry.set_text(value);
        }
    }
    clear_message(status);
}

const STREAM_FIELDS: [(&str, &str, &str); 5] = [
    ("Max size (px)", "MAX_SIZE", "800"),
    ("Max FPS", "MAX_FPS", "30"),
    ("Video bitrate", "VIDEO_BR", "4M"),
    ("Audio bitrate", "AUDIO_BR", "256K"),
    ("Audio buffer (ms)", "AUDIO_BUF", "100"),
];

fn stream_values() -> Vec<String> {
    STREAM_FIELDS
        .iter()
        .map(|(_, key, default)| env_get(key).unwrap_or_else(|| default.to_string()))
        .collect()
}

fn settings_box(
    status: &gtk::Label,
    presets: &dashboard::Presets,
) -> (gtk::Box, gtk::Box, Vec<(&'static str, gtk::Entry)>) {
    let video = gtk::Box::new(gtk::Orientation::Vertical, 6);
    let sound = gtk::Box::new(gtk::Orientation::Vertical, 6);
    let mut entries: Vec<(&'static str, gtk::Entry)> = Vec::new();

    for (title, key, def) in STREAM_FIELDS {
        let e = gtk::Entry::new();
        e.set_text(&env_get(key).unwrap_or_else(|| def.to_string()));
        e.set_width_chars(8);
        let name = gtk::Label::new(Some(title));
        name.set_hexpand(true);
        name.set_xalign(0.0);
        let row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
        row.append(&name);
        if key.starts_with("AUDIO_") {
            row.append(&dashboard::help(if key == "AUDIO_BR" {
                "bitrate"
            } else {
                "buffer"
            }));
        }
        row.append(&e);
        if key.starts_with("AUDIO_") {
            sound.append(&row);
        } else {
            video.append(&row);
        }
        entries.push((key, e));
    }

    let fields = entries.clone();
    let buttons = presets.clone();
    let values = std::cell::RefCell::new(stream_values());
    watch_stream(&video, move || {
        buttons.sync();
        let next = stream_values();
        let mut previous = values.borrow_mut();
        for (i, (_, entry)) in fields.iter().enumerate() {
            // Leave any edits the desktop user has not saved yet alone.
            if entry.text().as_str() == previous[i] && next[i] != previous[i] {
                entry.set_text(&next[i]);
            }
        }
        *previous = next;
    });
    for (audio, group) in [(true, &sound), (false, &video)] {
        let save = gtk::Button::with_label(if audio {
            "Apply audio settings"
        } else {
            "Apply video settings"
        });
        let st = status.clone();
        let saved_entries: Vec<_> = entries
            .iter()
            .filter(|(k, _)| k.starts_with("AUDIO_") == audio)
            .cloned()
            .collect();
        let presets = presets.clone();
        save.connect_clicked(move |_| {
            let edited: Vec<_> = saved_entries
                .iter()
                .map(|(key, entry)| (*key, entry.text().trim().to_owned()))
                .filter(|(key, v)| {
                    !v.is_empty()
                        && v.chars().all(|c| c.is_ascii_alphanumeric() || c == '.')
                        && env_get(key).as_ref() != Some(v)
                })
                .collect();
            let updates: Vec<_> = edited
                .iter()
                .map(|(key, value)| (*key, value.as_str()))
                .collect();
            if let Err(e) = profiles::active_profile()
                .and_then(|d| profiles::update_device_settings(&d.id, &updates))
            {
                st.set_text(&format!("Cannot save settings: {e}"));
                return;
            }
            presets.sync();
            apply_flags(&st);
        });
        group.append(&save);
    }
    (video, sound, entries)
}

fn adb_all(args: &[&str]) -> String {
    Command::new(adb_path())
        .args(args)
        .output()
        .map(|o| {
            format!(
                "{}{}",
                String::from_utf8_lossy(&o.stdout),
                String::from_utf8_lossy(&o.stderr)
            )
            .trim()
            .to_string()
        })
        .unwrap_or_default()
}

fn pairing_box(status: &gtk::Label) -> gtk::Box {
    let mk = |placeholder: &str| {
        let entry = gtk::Entry::new();
        entry.set_placeholder_text(Some(placeholder));
        entry
    };
    let ip = mk("Device IP address");
    let pair_port = mk("Pairing port");
    let code = mk("6-digit pairing code");
    let connect_port = mk("Connection port (wireless debugging or 5555)");
    if let Ok(device) = profiles::active_profile() {
        for key in [
            "WIRELESS_ADDR",
            "LAST_CONNECT",
            "WIFI",
            "LAST_WIFI",
            "LEGACY_ADDR",
        ] {
            if let Some((host, port)) = device
                .settings
                .get(key)
                .and_then(|v| pairing_fields::split(v))
            {
                ip.set_text(&host);
                if port != "5555" {
                    connect_port.set_text(&port);
                }
                break;
            }
        }
    }
    code.set_visibility(false);
    code.set_max_length(6);
    code.set_input_purpose(gtk::InputPurpose::Digits);
    let auto_pair = wireless_picker::Port::new(&pair_port);
    let auto_connect = wireless_picker::Port::new(&connect_port);
    let checked = std::rc::Rc::new(std::cell::RefCell::new(None::<(String, u16)>));
    let result = gtk::Label::new(None);
    result.set_xalign(0.0);
    result.set_wrap(true);
    result.set_selectable(true);
    let pair = gtk::Button::with_label("Pair");
    let discover = gtk::Button::with_label("Check ports");
    let connect = gtk::Button::with_label("Connect & save");
    {
        let (ip, port, code, result) = (
            ip.clone(),
            pair_port.clone(),
            code.clone(),
            result.clone(),
        );
        let connect = connect.clone();
        let connection = connect_port.clone();
        let automatic = auto_connect.clone();
        pair.connect_clicked(move |button| {
            let addr = match pairing_fields::address(&ip.text(), &port.text()) {
                Ok(value) => value,
                Err(error) => {
                    result.set_text(error);
                    return;
                }
            };
            let secret = code.text().trim().to_string();
            if secret.len() != 6 || !secret.bytes().all(|c| c.is_ascii_digit()) {
                result.set_text("Enter the six-digit pairing code shown on the device.");
                return;
            }
            button.set_sensitive(false);
            let expected = profiles::active_profile().ok().map(|device| device.id);
            let host = ip.text().trim().to_owned();
            let pairing = port.text().trim().parse::<u16>().ok();
            let (ip, connection, connect) = (ip.clone(), connection.clone(), connect.clone());
            let automatic = automatic.clone();
            result.set_text("Pairing...");
            let (button, result, code) = (button.clone(), result.clone(), code.clone());
            glib::spawn_future_local(async move {
                let outcome = add_device_pairing::pair_code(&result, addr, secret).await;
                button.set_sensitive(true);
                match outcome {
                    Ok(()) => {
                        if ip.text().trim() != host {
                            return;
                        }
                        code.set_text("");
                        result.set_text("Paired. Looking for the connection port…");
                        for attempt in 0..3 {
                            let query = host.clone();
                            let found = gio::spawn_blocking(move || {
                                add_device_pairing::connection_address(&query)
                            }).await;
                            if !button.is_mapped() || ip.text().trim() != host || expected.is_none()
                                || profiles::active_profile().ok().map(|d| d.id) != expected
                            {
                                return;
                            }
                            if let Ok(Ok(Some(address))) = found {
                                if let Some((_, value)) = pairing_fields::split(&address) {
                                    let port = value.parse::<u16>().ok();
                                    if port == pairing || port == Some(5555) {
                                        break;
                                    }
                                    automatic.fill(port);
                                    if connect.is_sensitive()
                                        && (connection.text().is_empty() || connection.text().as_str() == value)
                                    {
                                        connect.emit_clicked();
                                        return;
                                    }
                                }
                                break;
                            }
                            if attempt < 2 {
                                glib::timeout_future(std::time::Duration::from_secs(1)).await;
                            }
                        }
                        result.set_text("Paired. Verify the connection port, then choose Connect & save.");
                    }
                    Err(error) => result.set_text(&error.to_string()),
                }
            });
        });
    }
    let legacy = gtk::Button::with_label("Legacy Wi-Fi · 5555");
    let wireless = gtk::Button::with_label("Wireless debugging");
    wireless.set_sensitive(false);
    let modern_port = std::rc::Rc::new(std::cell::Cell::new(None::<u16>));
    {
        let port = connect_port.clone();
        legacy.connect_clicked(move |_| port.set_text("5555"));
        let (port, known) = (auto_connect.clone(), modern_port.clone());
        wireless.connect_clicked(move |_| {
            if let Some(value) = known.get() {
                port.reset();
                port.fill(Some(value));
            }
        });
    }
    {
        let (pair, connection, code, wireless, modern, result) = (
            auto_pair.clone(), auto_connect.clone(), code.clone(), wireless.clone(),
            modern_port.clone(), result.clone(),
        );
        let checked = checked.clone();
        ip.connect_changed(move |_| {
            checked.replace(None);
            pair.reset();
            connection.reset();
            code.set_text("");
            modern.set(None);
            wireless.set_sensitive(false);
            result.set_text("");
        });
    }
    let menu = {
        let fallback = checked.clone();
        let (pair, connection, known, wireless) = (
            auto_pair.clone(), auto_connect.clone(), modern_port.clone(), wireless.clone(),
        );
        wireless_picker::menu(&ip, move |services, host| {
            let pairing = pairing_fields::unique_port(services, host, "_adb-tls-pairing");
            let modern = pairing_fields::unique_port(services, host, "_adb-tls-connect");
            pair.fill(pairing);
            if modern.is_some() {
                fallback.replace(None);
            }
            let modern = modern.or_else(|| {
                if !pairing_fields::mdns_ports(services, host, "_adb-tls-connect").is_empty() {
                    return None;
                }
                fallback.borrow().as_ref().filter(|(ip, _)| ip == host).map(|(_, port)| *port)
            }).filter(|port| Some(*port) != pairing);
            connection.fill(modern);
            known.set(modern);
            wireless.set_sensitive(modern.is_some());
        })
    };
    {
        let (ip, pair_port, connect_port, result, wireless, modern_port) = (
            ip.clone(),
            auto_pair.clone(),
            auto_connect.clone(),
            result.clone(),
            wireless.clone(),
            modern_port.clone(),
        );
        discover.connect_clicked(move |button| {
            let host = ip.text().trim().to_string();
            if host.parse::<std::net::IpAddr>().is_err() {
                result.set_text("Enter a valid device IP address.");
                return;
            }
            let device = match profiles::active_profile() {
                Ok(value) => value,
                Err(error) => {
                    result.set_text(&format!("Cannot read selected device: {error}"));
                    return;
                }
            };
            button.set_sensitive(false);
            result.set_text(
                "Checking legacy :5555, mDNS and the selected device's wireless-port property...",
            );
            let checked = checked.clone();
            let (button, ip, pair_port, connect_port, result, wireless, modern_port) = (
                button.clone(),
                ip.clone(),
                pair_port.clone(),
                connect_port.clone(),
                result.clone(),
                wireless.clone(),
                modern_port.clone(),
            );
            glib::spawn_future_local(async move {
                let expected_id = device.id.clone();
                let query_host = host.clone();
                let outcome = gio::spawn_blocking(move || {
                    pairing_fields::discover(&query_host, &query_host, &device.id)
                })
                .await;
                button.set_sensitive(true);
                if ip.text().trim() != host
                    || profiles::active_profile()
                        .ok()
                        .map(|device| device.id)
                        .as_deref()
                        != Some(expected_id.as_str())
                {
                    result.set_text("Device or IP changed; check results were not applied.");
                    return;
                }
                match outcome {
                    Ok(Ok(report)) => {
                        if let [port] = report.pairing.as_slice() {
                            pair_port.fill(Some(*port));
                        }
                        checked.replace(report.modern.filter(|_| report.modern_available)
                            .map(|port| (host.clone(), port)));
                        modern_port.set(report.modern);
                        wireless.set_sensitive(report.modern_available && report.modern.is_some());
                        if report.modern_available {
                            if let Some(port) = report.modern {
                                connect_port.fill(Some(port));
                            }
                        }
                        result.set_text(&report.summary);
                    }
                    Ok(Err(error)) => result.set_text(&format!("Port check failed: {error}")),
                    Err(_) => result.set_text("Port-check task failed unexpectedly."),
                }
            });
        });
    }
    {
        let (ip, port, result, status) = (
            ip.clone(),
            connect_port.clone(),
            result.clone(),
            status.clone(),
        );
        connect.connect_clicked(move |button| {
            let device = match profiles::active_profile() {
                Ok(value) => value,
                Err(error) => {
                    result.set_text(&format!("Cannot read selected device: {error}"));
                    return;
                }
            };
            let addr = match pairing_fields::address(&ip.text(), &port.text()) {
                Ok(value) => value,
                Err(error) => {
                    result.set_text(error);
                    return;
                }
            };
            button.set_sensitive(false);
            result.set_text(&format!("Connecting {} to {addr}...", device.name));
            let (button, result, status) = (button.clone(), result.clone(), status.clone());
            glib::spawn_future_local(async move {
                let outcome = gio::spawn_blocking(move || -> std::io::Result<String> {
                    let out = adb_all(&["connect", &addr]);
                    let connected = run(adb_path(), &["devices"]).lines().skip(1).any(|line| {
                        let mut fields = line.split_whitespace();
                        fields.next() == Some(addr.as_str()) && fields.next() == Some("device")
                    });
                    if !connected {
                        return Ok(out);
                    }
                    if profiles::active_profile().ok().map(|p| p.id).as_ref() != Some(&device.id) {
                        return Ok("Selected device changed. Address not saved.".into());
                    }
                    if let Some(expected) = device.settings.get("USB").filter(|s| !s.is_empty()) {
                        let matches = ["ro.serialno", "ro.boot.serialno"].iter().any(|key| {
                            run(adb_path(), &["-s", &addr, "shell", "getprop", key]).trim() == expected
                        });
                        if !matches {
                            return Ok("Connected device does not match the saved USB identity. Address not saved.".into());
                        }
                    }
                    let legacy = addr
                        .parse::<std::net::SocketAddr>()
                        .is_ok_and(|value| value.port() == 5555);
                    profiles::update_device_settings(
                        &device.id,
                        &[
                            ("LAST_CONNECT", &addr),
                            ("WIFI", &addr),
                            (
                                if legacy {
                                    "LEGACY_ADDR"
                                } else {
                                    "WIRELESS_ADDR"
                                },
                                &addr,
                            ),
                        ],
                    )?;
                    sessions::restart_if_running(&device.id)?;
                    Ok(format!("{out}\nSaved for {}.", device.name))
                })
                .await;
                button.set_sensitive(true);
                match outcome {
                    Ok(Ok(text)) => result.set_text(&text),
                    Ok(Err(error)) => result.set_text(&format!("Connect or save failed: {error}")),
                    Err(_) => result.set_text("Connect task failed unexpectedly."),
                }
                clear_message(&status);
            });
        });
    }
    let buttons = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    buttons.set_homogeneous(true);
    appearance::session_action(&connect, false);
    for button in [&discover, &connect] {
        buttons.append(button);
    }
    let root = gtk::Box::new(gtk::Orientation::Vertical, 6);

    for port in [&pair_port, &connect_port] {
        port.set_width_chars(6);
        port.set_max_width_chars(6);
        port.set_hexpand(false);
    }
    let host_row = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    ip.set_hexpand(true);
    let address = gtk::Label::new(Some("Device IP"));
    address.add_css_class("heading");
    address.set_xalign(0.0);
    root.append(&address);
    host_row.append(&ip);
    host_row.append(&menu);
    root.append(&host_row);
    let ports = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    for (name, port) in [("Pair", &pair_port), ("Connect", &connect_port)] {
        port.set_placeholder_text(Some("Port"));
        port.set_input_purpose(gtk::InputPurpose::Digits);
        let label = gtk::Label::new(Some(name));
        label.set_hexpand(true);
        label.set_xalign(0.0);
        ports.append(&label);
        ports.append(port);
    }
    root.append(&ports);
    let pairing = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    code.set_hexpand(true);
    pairing.append(&code);
    pairing.append(&pair);
    root.append(&pairing);
    root.append(&adb_qr::button(&ip, &result));
    root.append(&buttons);
    let choices = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    choices.set_homogeneous(true);
    choices.append(&legacy);
    choices.append(&wireless);
    root.append(&choices);
    root.append(&result);
    root
}

fn login_row() -> (gtk::Box, gtk::ComboBoxText) {
    let b = gtk::Box::new(gtk::Orientation::Vertical, 6);
    let picker = gtk::ComboBoxText::new();
    picker.append(Some("none"), "None — do not start a device at login");
    let result = gtk::Label::new(None);
    result.set_wrap(true);
    result.set_xalign(0.0);

    match profiles::DeviceStore::load_or_migrate() {
        Ok(store) => {
            for device in &store.devices {
                picker.append(Some(&device.id), &device.name);
            }
        }
        Err(e) => result.set_text(&format!("Cannot list startup devices: {e}")),
    }

    let save = gtk::Button::with_label("Save startup choice");
    picker.set_sensitive(false);
    save.set_sensitive(false);
    {
        let (p, r, button) = (picker.clone(), result.clone(), save.clone());
        glib::spawn_future_local(async move {
            match gio::spawn_blocking(sessions::startup_device).await {
                Ok(Ok(id)) => {
                    p.set_active_id(Some(id.as_deref().unwrap_or("none")));
                }
                Ok(Err(e)) => r.set_text(&format!("Cannot read startup preference: {e}")),
                Err(_) => r.set_text("Startup preference check failed."),
            }
            p.set_sensitive(true);
            button.set_sensitive(true);
        });
    }
    {
        let (p, r) = (picker.clone(), result.clone());
        save.connect_clicked(move |button| {
            let Some(id) = p.active_id() else {
                return;
            };
            let id = id.to_string();
            button.set_sensitive(false);
            p.set_sensitive(false);
            r.set_text("Saving startup preference...");
            let (button, p, r) = (button.clone(), p.clone(), r.clone());
            glib::spawn_future_local(async move {
                let outcome = gio::spawn_blocking(move || {
                    sessions::set_startup_device(if id == "none" {
                        None
                    } else {
                        Some(id.as_str())
                    })
                })
                .await;
                button.set_sensitive(true);
                p.set_sensitive(true);
                match outcome {
                    Ok(Ok(())) => {
                        r.set_text("Startup choice saved. Current sessions are unchanged.")
                    }
                    Ok(Err(e)) => r.set_text(&format!("Cannot save startup choice: {e}")),
                    Err(_) => r.set_text("Startup preference task failed unexpectedly."),
                }
            });
        });
    }

    b.append(&gtk::Label::new(Some("Device to start at login")));
    b.append(&picker);
    b.append(&save);
    b.append(&result);
    (b, picker)
}

fn recover(label: &gtk::Label) {
    let device = match profiles::active_profile() {
        Ok(device) => device,
        Err(e) => {
            label.set_text(&format!("Cannot read selected device: {e}"));
            return;
        }
    };
    let label = label.clone();
    label.set_text(&format!("Recovering {}...", device.name));
    glib::spawn_future_local(async move {
        let outcome = gio::spawn_blocking(move || -> std::io::Result<()> {
            sessions::stop(&device.id)?;
            sessions::start(&device.id)
        })
        .await;
        match outcome {
            Ok(Ok(())) => clear_message(&label),
            Ok(Err(e)) => label.set_text(&format!("Recovery failed: {e}")),
            Err(_) => label.set_text("Recovery task failed unexpectedly."),
        }
    });
}

fn stop_all_sessions(label: &gtk::Label) {
    let label = label.clone();
    rustdesk::stop();
    windows::stop(None);
    label.set_text("Stopping all device sessions...");
    glib::spawn_future_local(async move {
        let outcome = gio::spawn_blocking(external::stop_all).await;
        match outcome {
            Ok(Ok(())) => clear_message(&label),
            Ok(Err(e)) => label.set_text(&format!("Could not stop all sessions: {e}")),
            Err(_) => label.set_text("Stop-all task failed unexpectedly."),
        }
    });
}

fn load_log(tv: &gtk::TextView) {
    let device = match profiles::active_profile() {
        Ok(device) => device,
        Err(e) => {
            tv.buffer()
                .set_text(&format!("Cannot read selected device: {e}"));
            return;
        }
    };
    let unit = match sessions::unit(&device.id) {
        Ok(unit) => unit,
        Err(e) => {
            tv.buffer().set_text(&e.to_string());
            return;
        }
    };
    let tv = tv.clone();
    glib::spawn_future_local(async move {
        let text = gio::spawn_blocking(move || {
            run(
                "journalctl",
                &[
                    "--user",
                    "-u",
                    &unit,
                    "-n",
                    "100",
                    "--no-pager",
                    "-o",
                    "cat",
                ],
            )
        })
        .await
        .unwrap_or_else(|_| "Log task failed unexpectedly.".into());
        tv.buffer().set_text(&text);
        let mut end = tv.buffer().end_iter();
        let _ = tv.scroll_to_iter(&mut end, 0.0, false, 0.0, 0.0);
    });
}

fn log_window() {
    let tv = gtk::TextView::new();
    tv.set_editable(false);
    tv.set_cursor_visible(false);
    tv.set_monospace(true);
    let sw = gtk::ScrolledWindow::new();
    sw.set_vexpand(true);
    sw.set_child(Some(&tv));
    let btn = gtk::Button::with_label("Refresh");
    {
        let t = tv.clone();
        btn.connect_clicked(move |_| load_log(&t));
    }
    let bx = gtk::Box::new(gtk::Orientation::Vertical, 6);
    bx.set_margin_top(6);
    bx.set_margin_bottom(6);
    bx.set_margin_start(6);
    bx.set_margin_end(6);
    bx.append(&btn);
    bx.append(&sw);
    let win = gtk::Window::builder()
        .title("Selected device log")
        .default_width(800)
        .default_height(500)
        .child(&bx)
        .build();
    win.add_css_class("cpyshare-dialog");
    load_log(&tv);
    win.present();
}

fn save_diagnostics(win: gtk::Window, text: String) {
    glib::spawn_future_local(async move {
        let chooser = gtk::FileChooserNative::new(Some("Save diagnostics"), Some(&win),
            gtk::FileChooserAction::Save, None, None);
        chooser.set_current_name("cpyshare-linux-log.txt");
        if chooser.run_future().await != gtk::ResponseType::Accept { return; }
        let Some(path) = chooser.file().and_then(|f| f.path()) else {return};
        if let Err(e) = gio::File::for_path(path).replace_contents_future(
            text.as_bytes().to_vec(), None, false,
            gio::FileCreateFlags::PRIVATE | gio::FileCreateFlags::REPLACE_DESTINATION,
        ).await {
            let error = gtk::MessageDialog::builder().transient_for(&win)
                .text("Could not save diagnostics").secondary_text(e.1.to_string())
                .buttons(gtk::ButtonsType::Close).build();
            error.connect_response(|d, _| d.close());
            error.present();
        }
    });
}

fn log_box() -> gtk::Expander {
    let tv = gtk::TextView::new();
    tv.set_editable(false);
    tv.set_cursor_visible(false);
    tv.set_monospace(true);
    let sw = gtk::ScrolledWindow::new();
    sw.set_min_content_height(150);
    sw.set_has_frame(true);
    sw.set_child(Some(&tv));
    let btn = gtk::Button::with_label("Refresh");
    let copy_btn = gtk::Button::with_label("Copy all");
    let pop_btn = gtk::Button::with_label("Pop out");
    {
        let t = tv.clone();
        btn.connect_clicked(move |_| load_log(&t));
        let t = tv.clone();
        copy_btn.connect_clicked(move |_| {
            let b = t.buffer();
            let text = b.text(&b.start_iter(), &b.end_iter(), false);
            t.clipboard().set_text(text.as_str());
        });
        pop_btn.connect_clicked(|_| log_window());
    }
    let btns = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    btns.set_homogeneous(true);
    btns.append(&btn);
    btns.append(&copy_btn);
    let save = gtk::Button::with_label("Save .txt");
    let view = tv.clone();
    save.connect_clicked(move |_| {
        let Some(win) = view.root().and_then(|r| r.downcast::<gtk::Window>().ok()) else {return};
        let buffer = view.buffer();
        let text = buffer.text(&buffer.start_iter(), &buffer.end_iter(), false);
        save_diagnostics(win, text.to_string());
    });
    btns.append(&save);
    btns.append(&pop_btn);
    let inner = gtk::Box::new(gtk::Orientation::Vertical, 8);
    inner.append(&btns);
    inner.append(&sw);
    let exp = gtk::Expander::new(Some("Diagnostics"));
    exp.set_child(Some(&inner));
    exp.connect_expanded_notify(move |e| {
        if e.is_expanded() {
            load_log(&tv);
        }
    });
    exp
}

fn finish_device_selection(
    picker: gtk::ComboBoxText,
    result: gtk::Label,
    status: gtk::Label,
    guard: std::rc::Rc<std::cell::Cell<bool>>,
    previous: String,
    target: String,
    legacy_running: bool,
    action: &'static str,
    tab: Option<glib::GString>,
) {
    if action == "cancel" {
        guard.set(true);
        picker.set_active_id(Some(&previous));
        guard.set(false);
        picker.set_sensitive(true);
        result.set_text("Selection unchanged.");
        return;
    }

    let window = picker
        .root()
        .and_then(|root| root.downcast::<gtk::Window>().ok());
    result.set_text("Applying session choice...");
    glib::spawn_future_local(async move {
        let old = previous.clone();
        let new = target.clone();
        let outcome = gio::spawn_blocking(move || -> std::io::Result<()> {
            match action {
                "switch" => sessions::switch_to(&new)?,
                "both" => {
                    if legacy_running {
                        let stopped = Command::new("systemctl")
                            .args(["--user", "stop", UNIT])
                            .status()?;
                        if !stopped.success() {
                            return Err(std::io::Error::other("Could not stop the legacy engine"));
                        }
                        sessions::start(&old)?;
                    }
                    sessions::start(&new)?;
                }
                _ => {}
            }

            profiles::with_store(|store| {
                if !store.devices.iter().any(|device| device.id == new) {
                    return Err(std::io::Error::other("Device profile disappeared"));
                }
                store.active_device = new;
                Ok(())
            })
        })
        .await;

        match outcome {
            Ok(Ok(())) => {
                if let Some(window) = window
                    && let Some(app) = window.application().and_downcast::<adw::Application>()
                {
                    dashboard::show_at(&app, tab.as_deref());
                    window.close();
                }
            }
            other => {
                let message = match other {
                    Ok(Err(e)) => format!("Could not apply session choice: {e}"),
                    _ => "Session task failed unexpectedly.".into(),
                };
                result.set_text(&message);
                guard.set(true);
                picker.set_active_id(Some(&previous));
                guard.set(false);
                picker.set_sensitive(true);
                clear_message(&status);
            }
        }
    });
}

fn request_device_selection(
    picker: gtk::ComboBoxText,
    result: gtk::Label,
    status: gtk::Label,
    guard: std::rc::Rc<std::cell::Cell<bool>>,
    target: String,
    tab: Option<glib::GString>,
) {
    let previous = match profiles::active_profile() {
        Ok(device) => device.id,
        Err(e) => {
            result.set_text(&format!("Cannot read selected device: {e}"));
            return;
        }
    };
    if previous == target {
        return;
    }

    picker.set_sensitive(false);
    if tab.is_some() {
        finish_device_selection(
            picker, result, status, guard, previous, target, false, "view", tab,
        );
        return;
    }
    result.set_text("Checking running sessions...");
    glib::spawn_future_local(async move {
        let outcome = gio::spawn_blocking(|| {
            sessions::running().map(|running| {
                let legacy = run("systemctl", &["--user", "is-active", UNIT]) == "active";
                (running, legacy)
            })
        })
        .await;

        let (running, legacy_running) = match outcome {
            Ok(Ok(state)) => state,
            other => {
                let message = match other {
                    Ok(Err(e)) => format!("Cannot check sessions: {e}"),
                    _ => "Session check failed unexpectedly.".into(),
                };
                result.set_text(&message);
                guard.set(true);
                picker.set_active_id(Some(&previous));
                guard.set(false);
                picker.set_sensitive(true);
                return;
            }
        };

        if running.contains(&target) || (running.is_empty() && !legacy_running) {
            finish_device_selection(
                picker,
                result,
                status,
                guard,
                previous,
                target,
                legacy_running,
                "view",
                None,
            );
            return;
        }

        let dialog = gtk::Dialog::builder()
            .title("Switch device or run together?")
            .modal(true)
            .default_width(420)
            .build();
        if let Some(parent) = picker
            .root()
            .and_then(|root| root.downcast::<gtk::Window>().ok())
        {
            dialog.set_transient_for(Some(&parent));
        }
        dialog.add_css_class("cpyshare-dialog");
        dialog.add_button("Cancel", gtk::ResponseType::Cancel);
        dialog
            .add_button("Switch", gtk::ResponseType::Other(1))
            .add_css_class("suggested-action");
        dialog.add_button("Run together", gtk::ResponseType::Other(2));

        let message = gtk::Label::new(Some(
            "Another device session is running.\n\n\
             Switch stops the other sessions and starts this device.\n\
             Run together keeps the other sessions and starts this device too.",
        ));
        message.set_wrap(true);
        message.set_xalign(0.0);
        message.set_margin_top(16);
        message.set_margin_bottom(16);
        message.set_margin_start(16);
        message.set_margin_end(16);
        dialog.content_area().append(&message);

        dialog.connect_response(move |dialog, response| {
            let action = match response {
                gtk::ResponseType::Other(1) => "switch",
                gtk::ResponseType::Other(2) => "both",
                _ => "cancel",
            };
            dialog.close();
            finish_device_selection(
                picker.clone(),
                result.clone(),
                status.clone(),
                guard.clone(),
                previous.clone(),
                target.clone(),
                legacy_running,
                action,
                None,
            );
        });
        dialog.present();
    });
}

fn confirm_device_removal(button: &gtk::Button, result: &gtk::Label) {
    let device = match profiles::active_profile() {
        Ok(device) => device,
        Err(e) => {
            result.set_text(&format!("Cannot read selected device: {e}"));
            return;
        }
    };

    let window = button
        .root()
        .and_then(|root| root.downcast::<gtk::Window>().ok());
    let dialog = gtk::Dialog::builder()
        .title("Remove device?")
        .modal(true)
        .default_width(420)
        .build();
    if let Some(window) = window.as_ref() {
        dialog.set_transient_for(Some(window));
    }
    dialog.add_css_class("cpyshare-dialog");
    dialog.add_button("Cancel", gtk::ResponseType::Cancel);
    let remove = dialog.add_button("Remove device", gtk::ResponseType::Accept);
    remove.add_css_class("destructive-action");

    let text = gtk::Label::new(Some(&format!(
        "Remove “{}”?\n\n\
         Its running session will be stopped and its saved profile removed.\n\
         If it is the startup favorite, automatic startup for it will be disabled.\n\n\
         The physical device and its ADB pairing will not be changed.",
        device.name
    )));
    text.set_wrap(true);
    text.set_xalign(0.0);
    text.set_margin_top(16);
    text.set_margin_bottom(16);
    text.set_margin_start(16);
    text.set_margin_end(16);
    dialog.content_area().append(&text);

    let (button, result) = (button.clone(), result.clone());
    dialog.connect_response(move |dialog, response| {
        dialog.close();
        if response != gtk::ResponseType::Accept {
            return;
        }

        button.set_sensitive(false);
        result.set_text("Removing selected device...");
        let (button, result, window, id) = (
            button.clone(),
            result.clone(),
            window.clone(),
            device.id.clone(),
        );
        glib::spawn_future_local(async move {
            let outcome = gio::spawn_blocking(move || sessions::remove_device(&id)).await;
            match outcome {
                Ok(Ok(())) => {
                    if let Some(window) = window
                        && let Some(app) = window.application().and_downcast::<adw::Application>()
                    {
                        dashboard::show(&app);
                        window.close();
                    }
                }
                Ok(Err(e)) => {
                    button.set_sensitive(true);
                    result.set_text(&format!("Cannot remove device: {e}"));
                }
                Err(_) => {
                    button.set_sensitive(true);
                    result.set_text("Device-removal task failed unexpectedly.");
                }
            }
        });
    });
    dialog.present();
}

struct DeviceControls {
    preferences: std::rc::Rc<glib::WeakRef<gtk::Stack>>,
    picker: gtk::ComboBoxText,
    add: gtk::Button,
    remove: gtk::Button,
    result: gtk::Label,
}

fn device_controls(status: &gtk::Label) -> DeviceControls {
    let picker = gtk::ComboBoxText::new();
    picker.set_hexpand(true);
    let result = gtk::Label::new(None);
    result.set_xalign(0.0);
    result.set_wrap(true);

    match profiles::DeviceStore::load_or_migrate() {
        Ok(store) => {
            for device in &store.devices {
                picker.append(Some(&device.id), &device.name);
            }
            picker.set_active_id(Some(&store.active_device));
        }
        Err(e) => {
            result.set_text(&format!("Cannot load devices: {e}"));
        }
    }

    let preferences = std::rc::Rc::new(glib::WeakRef::<gtk::Stack>::new());
    {
        let tabs = preferences.clone();
        let (r, st) = (result.clone(), status.clone());
        let guard = std::rc::Rc::new(std::cell::Cell::new(false));
        picker.connect_changed(move |picker| {
            if guard.get() {
                return;
            }
            let Some(id) = picker.active_id() else {
                return;
            };
            request_device_selection(
                picker.clone(),
                r.clone(),
                st.clone(),
                guard.clone(),
                id.to_string(),
                tabs.upgrade().and_then(|stack| stack.visible_child_name()),
            );
        });
    }

    let add = gtk::Button::with_label("Add device");
    {
        let picker = picker.clone();
        add.connect_clicked(move |button| {
            let parent = button.root()
                .and_then(|root| root.downcast::<gtk::Window>().ok());
            let dialog = gtk::Dialog::builder()
                .title("Add device")
                .modal(true)
                .default_width(400)
                .build();
            if let Some(parent) = parent.as_ref() {
                dialog.set_transient_for(Some(parent));
            }
            dialog.add_css_class("cpyshare-dialog");
            dialog.add_button("Cancel", gtk::ResponseType::Cancel);
            dialog.add_button("Add & select", gtk::ResponseType::Accept).add_css_class("suggested-action");

            let fields = gtk::Box::new(gtk::Orientation::Vertical, 8);
            fields.set_margin_top(12);
            fields.set_margin_bottom(12);
            fields.set_margin_start(12);
            fields.set_margin_end(12);

            let name = gtk::Entry::new();
            name.set_placeholder_text(Some("Device name"));
            let usb = gtk::Entry::new();
            usb.set_placeholder_text(Some("USB serial"));
            let wireless = gtk::Entry::new();
            wireless.set_placeholder_text(Some("Wireless debugging IP:port"));
            let legacy = gtk::Entry::new();
            legacy.set_placeholder_text(Some("Legacy IP:5555"));
            let error = gtk::Label::new(None);
            error.set_wrap(true);
            error.set_xalign(0.0);

            let instructions = gtk::Label::new(Some(
                "Enter at least one connection below. Once one is filled, \
                 the others are optional.\n\
                 For first-time setup, USB is recommended. Enable USB debugging \
                 and authorize this computer on the device."
            ));
            instructions.set_xalign(0.0);
            instructions.set_wrap(true);

            for entry in [&usb, &wireless, &legacy] {
                let (u, w, l) = (usb.clone(), wireless.clone(), legacy.clone());
                entry.connect_changed(move |_| {
                    let has_usb = !u.text().trim().is_empty();
                    let has_wireless = !w.text().trim().is_empty();
                    let has_legacy = !l.text().trim().is_empty();

                    u.set_placeholder_text(Some(
                        if has_wireless || has_legacy {
                            "USB serial (optional)"
                        } else {
                            "USB serial"
                        }
                    ));
                    w.set_placeholder_text(Some(
                        if has_usb || has_legacy {
                            "Wireless debugging IP:port (optional)"
                        } else {
                            "Wireless debugging IP:port"
                        }
                    ));
                    l.set_placeholder_text(Some(
                        if has_usb || has_wireless {
                            "Legacy IP:5555 (optional)"
                        } else {
                            "Legacy IP:5555"
                        }
                    ));
                });
            }

            fields.append(&instructions);

            let (pairing, pairing_ip) = add_device_pairing::row(&wireless);
            let discover = gtk::Button::with_label("Discover devices");
            let found = gtk::ComboBoxText::new();
            found.set_hexpand(true);
            found.set_visible(false);

            let discovered = std::rc::Rc::new(std::cell::RefCell::new(
                Vec::<discovery::DiscoveredDevice>::new()
            ));

            {
                let devices = discovered.clone();
                let (n, u, w, l, e) = (
                    name.clone(), usb.clone(), wireless.clone(),
                    legacy.clone(), error.clone()
                );
                let pairing = pairing.clone();
                found.connect_changed(move |combo| {
                    let Some(index) = combo.active() else { return; };
                    let Some(device) = devices.borrow().get(index as usize).cloned()
                        else { return; };

                    pairing_ip.set_text("");
                    pairing.set_expanded(false);
                    if let Some(saved) = device.saved_name.as_ref() {
                        e.set_text(&format!(
                            "Already saved as “{saved}”. Select it in the main Device list."
                        ));
                        n.set_text("");
                        u.set_text("");
                        w.set_text("");
                        l.set_text("");
                        return;
                    }

                    if let Some(host) = &device.nearby_ip {
                        u.set_text("");
                        l.set_text(&device.legacy);
                        w.set_text(&device.wireless);
                        if !device.legacy.is_empty() {
                            e.set_text("Legacy ADB is unencrypted. Use only on a trusted network.");
                            return;
                        }
                        if !device.model.is_empty() {
                            n.set_text(&device.model);
                        }
                        pairing_ip.set_text(host);
                        pairing.set_expanded(true);
                        e.set_text("Enter a device name. If needed, open Pair device with pairing code on Android.");
                        return;
                    }

                    if n.text().trim().is_empty() {
                        n.set_text(if device.model.is_empty() {
                            &device.identity
                        } else {
                            &device.model
                        });
                    }
                    u.set_text(&device.usb);
                    w.set_text(&device.wireless);
                    l.set_text(&device.legacy);

                    if device.usb.is_empty()
                        && device.wireless.is_empty()
                        && device.legacy.is_empty() {
                        e.set_text(
                            "Device detected, but its connection address could not \
                             be resolved. Enter an address manually or connect USB."
                        );
                    } else {
                        e.set_text("Connection fields filled. Review the name, then Add & select.");
                    }
                });
            }

            {
                let devices = discovered.clone();
                let (f, e) = (found.clone(), error.clone());
                discover.connect_clicked(move |button| {
                    button.set_sensitive(false);
                    e.set_text("Looking for connected and nearby devices…");
                    let (button, devices, f, e) = (
                        button.clone(), devices.clone(), f.clone(), e.clone()
                    );
                    glib::spawn_future_local(async move {
                        let outcome = gio::spawn_blocking(discovery::scan).await;
                        button.set_sensitive(true);
                        f.remove_all();
                        devices.borrow_mut().clear();

                        match outcome {
                            Ok(Ok(list)) => {
                                for device in &list {
                                    if let Some(host) = &device.nearby_ip {
                                        let label = match &device.saved_name {
                                            Some(saved) => format!("{host} · Nearby · Saved as {saved}"),
                                            None if !device.legacy.is_empty() => format!("{host} · Legacy ADB · Unencrypted"),
                                            None if !device.model.is_empty() => format!("{host} · Tailscale · {}", device.model),
                                            None => format!("{host} · Nearby"),
                                        };
                                        f.append_text(&label);
                                        continue;
                                    }
                                    let title = if device.model.is_empty() {
                                        device.identity.clone()
                                    } else {
                                        format!("{} — {}", device.model, device.identity)
                                    };
                                    let route = if !device.wireless.is_empty() {
                                        &device.wireless
                                    } else if !device.legacy.is_empty() {
                                        &device.legacy
                                    } else if !device.usb.is_empty() {
                                        "USB"
                                    } else {
                                        "Address unavailable"
                                    };
                                    let title = format!("{title} · {route} · Authorized");
                                    let description = match device.saved_name.as_ref() {
                                        Some(saved) => format!(
                                            "{title} — Already saved: {saved}"
                                        ),
                                        None => format!("{title} — New device"),
                                    };
                                    f.append_text(&description);
                                }
                                let empty = list.is_empty();
                                *devices.borrow_mut() = list;
                                f.set_visible(!empty);
                                e.set_text(if empty {
                                    "No devices found. Enable Wireless debugging or connect USB."
                                } else {
                                    "Choose a connected or nearby device."
                                });
                            }
                            Ok(Err(err)) => {
                                f.set_visible(false);
                                e.set_text(&format!("Discovery failed: {err}"));
                            }
                            Err(_) => {
                                f.set_visible(false);
                                e.set_text("Discovery task failed unexpectedly. Try Discover devices again.");
                            }
                        }
                    });
                });
            }

            fields.append(&discover);
            fields.append(&found);

            fields.append(&name);
            fields.append(&usb);
            fields.append(&wireless);
            fields.append(&legacy);
            fields.append(&pairing);
            fields.append(&error);
            dialog.content_area().append(&fields);

            let picker = picker.clone();
            dialog.connect_response(move |dialog, response| {
                if response != gtk::ResponseType::Accept {
                    dialog.close();
                    return;
                }

                let name = name.text().trim().to_string();
                let usb = usb.text().trim().to_string();
                let wireless = wireless.text().trim().to_string();
                let legacy = legacy.text().trim().to_string();

                if name.is_empty() {
                    error.set_text("Enter a device name.");
                    return;
                }
                if usb.is_empty() && wireless.is_empty() && legacy.is_empty() {
                    error.set_text("Enter a USB serial or a connection address.");
                    return;
                }
                if usb.chars().any(char::is_whitespace) {
                    error.set_text("USB serial must not contain whitespace.");
                    return;
                }
                for (address, is_legacy) in [(&wireless, false), (&legacy, true)] {
                    if address.is_empty() {
                        continue;
                    }
                    match address.parse::<std::net::SocketAddr>() {
                        Ok(addr) if addr.port() != 0
                            && (if is_legacy {
                                addr.port() == 5555
                            } else {
                                addr.port() != 5555
                            }) => {}
                        _ => {
                            error.set_text(
                                "Use an IP:port address. Legacy requires port 5555; \
                                 wireless debugging requires its current non-5555 port."
                            );
                            return;
                        }
                    }
                }

                let stamp = match std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH) {
                    Ok(value) => value.as_nanos(),
                    Err(e) => {
                        error.set_text(&e.to_string());
                        return;
                    }
                };
                let id = format!("device-{stamp}");
                let wifi = if wireless.is_empty() {
                    legacy.clone()
                } else {
                    wireless.clone()
                };

                let settings = std::collections::HashMap::from([
                    ("USB".into(), usb),
                    ("WIFI".into(), wifi),
                    ("WIRELESS_ADDR".into(), wireless.clone()),
                    ("LAST_CONNECT".into(), wireless),
                    ("LEGACY_ADDR".into(), legacy),
                    ("LAST_WIFI".into(), String::new()),
                    ("TRANSPORT_MODE".into(), "auto".into()),
                ]);
                let saved = profiles::with_store(|store| {
                    for existing in &store.devices {
                        let duplicate_usb = settings.get("USB")
                            .filter(|serial| !serial.is_empty())
                            .is_some_and(|serial| existing.settings.get("USB") == Some(serial));
                        let duplicate_address = ["WIFI", "WIRELESS_ADDR", "LEGACY_ADDR"]
                            .iter()
                            .filter_map(|key| settings.get(*key))
                            .filter(|address| !address.is_empty())
                            .any(|address| {
                                ["WIFI", "WIRELESS_ADDR", "LEGACY_ADDR", "LAST_CONNECT", "LAST_WIFI"]
                                    .iter()
                                    .filter_map(|key| existing.settings.get(*key))
                                    .any(|saved| saved == address)
                            });
                        if duplicate_usb || duplicate_address {
                            return Err(std::io::Error::new(
                                std::io::ErrorKind::AlreadyExists,
                                format!("Device or endpoint already saved as “{}”", existing.name),
                            ));
                        }
                    }
                    let first = store.devices.is_empty();
                    if first {
                        store.active_device = id.clone();
                    }
                    store.devices.push(profiles::DeviceProfile {
                        id: id.clone(),
                        name: name.clone(),
                        settings,
                    });
                    Ok(first)
                });

                match saved {
                    Ok(first) => {
                        let parent = dialog.transient_for();
                        dialog.close();
                        if first {
                            if let Some(window) = parent
                                && let Some(app) = window.application().and_downcast::<adw::Application>()
                            {
                                dashboard::show(&app);
                                window.close();
                            }
                        } else {
                            picker.append(Some(&id), &name);
                            picker.set_active_id(Some(&id));
                        }
                    }
                    Err(e) => error.set_text(&format!("Cannot save device: {e}")),
                }
            });
            dialog.present();
        });
    }

    let remove = gtk::Button::with_label("Remove selected device");
    remove.add_css_class("destructive-action");
    {
        let r = result.clone();
        remove.connect_clicked(move |button| confirm_device_removal(button, &r));
    }

    DeviceControls {
        preferences,
        picker,
        add,
        remove,
        result,
    }
}

fn main() -> glib::ExitCode {
    let args: Vec<String> = std::env::args().collect();
    if args.get(1).map(String::as_str) == Some("--remember-companion") {
        let [_, _, id, usb, digest] = args.as_slice() else {
            return glib::ExitCode::FAILURE;
        };
        if let Err(error) = companion::remember(id, usb, digest) {
            eprintln!("{error}");
            return glib::ExitCode::FAILURE;
        }
        return glib::ExitCode::SUCCESS;
    }
    if args.get(1).map(String::as_str) == Some("--companion") {
        let [_, _, id, binding, command] = args.as_slice() else {
            return glib::ExitCode::FAILURE;
        };
        let response = companion::request(id, binding, command)
            .unwrap_or_else(|e| serde_json::json!({"error":e.to_string()}));
        println!("{response}");
        return glib::ExitCode::SUCCESS;
    }
    if args.get(1).map(String::as_str) == Some("--watch-usb") {
        let [_, _, id] = args.as_slice() else {
            return glib::ExitCode::FAILURE;
        };
        if let Err(e) = usb_start::watch(id) {
            eprintln!("{e}");
            return glib::ExitCode::FAILURE;
        }
        return glib::ExitCode::SUCCESS;
    }
    if args.iter().any(|a| a == "--supervise") {
        let device_id = args
            .iter()
            .position(|a| a == "--device")
            .and_then(|i| args.get(i + 1))
            .cloned();
        engine::run(device_id);
    }
    let standalone = args.get(1).is_some_and(|a| a == "--windows-alpha");
    let app = adw::Application::builder()
        .application_id(if standalone { "local.cpyshare.control.alpha" } else { "local.cpyshare.control" })
        .build();
    app.connect_startup(|_| {
        gtk::Window::set_default_icon_name("local.cpyshare.control");
        dashboard::install_style();
    });
    app.connect_shutdown(|_| {
        rustdesk::stop();
        windows::stop(None);
    });
    if standalone {
        app.connect_activate(|app| {
            if let Some(win) = app.active_window() {
                win.present();
            } else {
                windows::standalone(app);
            }
        });
        return app.run_with_args(&args[..1]);
    }
    app.connect_startup(webcam_setup::register);
    // Launcher and login activations reuse the panel. Profile changes rebuild it explicitly.
    app.connect_activate(|app| {
        if let Some(window) = app.active_window() {
            window.present();
        } else {
            dashboard::show(app);
        }
    });
    app.run()
}
