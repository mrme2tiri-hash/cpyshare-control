//! Auxiliary scrcpy clients are scoped to this GTK process, never systemd units.
use gtk::{gio, glib, prelude::*};
use std::{
    cell::{Cell, RefCell},
    path::PathBuf,
    process::{Child, Command, Stdio},
    rc::Rc,
    time::{Duration, Instant},
};

type Result<T> = std::result::Result<T, String>;
#[derive(Clone, PartialEq, Eq)]
pub enum Target {
    Profile(String),
    Serial(String),
}

fn output(cmd: Command, timeout: u32) -> Result<String> {
    let out = Command::new("/usr/bin/timeout")
        .args(["--kill-after=1s", &format!("{timeout}s")])
        .arg(cmd.get_program())
        .args(cmd.get_args())
        .env("ADB", crate::adb_path())
        .stdin(Stdio::null())
        .output()
        .map_err(|e| e.to_string())?;
    match out.status.code() {
        Some(0) => Ok(format!(
            "{}\n{}",
            String::from_utf8_lossy(&out.stdout),
            String::from_utf8_lossy(&out.stderr)
        )),
        Some(124) => Err("Device request timed out.".into()),
        Some(126 | 127) => Err(format!(
            "Check that {} is installed.",
            cmd.get_program().to_string_lossy()
        )),
        _ => Err("Device request failed. Check authorization and the connection.".into()),
    }
}
fn adb(args: &[&str]) -> Result<String> {
    let mut cmd = Command::new(crate::adb_path());
    cmd.args(args);
    output(cmd, 4)
}
fn serials(list: &str) -> Vec<String> {
    list.lines()
        .filter_map(|s| {
            let mut fields = s.split_whitespace();
            let serial = fields.next()?;
            (fields.next() == Some("device") && !serial.starts_with('-')).then(|| serial.to_owned())
        })
        .collect()
}
impl Target {
    fn resolve(&self) -> Result<String> {
        match self {
            Self::Profile(id) => {
                let profile = crate::profiles::profile_by_id(id).map_err(|e| e.to_string())?;
                crate::device_screen::connected_serial(&profile).map_err(|e| e.to_string())?
            }
            Self::Serial(s) => serials(&adb(&["devices"])?).into_iter().find(|v| v == s),
        }
        .ok_or_else(|| "Offline · Connect and authorize this device first.".into())
    }
}

fn scrcpy() -> PathBuf {
    if std::env::args().nth(1).as_deref() == Some("--windows-alpha") {
        // Portable Alpha ships a matching client/server pair next to its executable.
        if let Ok(exe) = std::env::current_exe()
            && let Some(dir) = exe.parent()
            && dir.join("scrcpy-linux-x86_64-v5.0.1/scrcpy").is_file()
        {
            return dir.join("scrcpy-linux-x86_64-v5.0.1/scrcpy");
        }
    }
    let bundled = glib::home_dir().join(".local/lib/cpyshare-control/bin/scrcpy");
    if bundled.is_file() {
        bundled
    } else {
        "scrcpy".into()
    }
}

fn valid_package(s: &str) -> bool {
    s.contains('.')
        && s.split('.').all(|part| {
            part.as_bytes().first().is_some_and(u8::is_ascii_alphabetic)
                && part.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_')
        })
}

#[derive(Clone, Debug, PartialEq)]
struct App {
    name: String,
    package: String,
}
fn apps(text: &str) -> Vec<App> {
    let mut result = Vec::new();
    let mut pending = None;
    for line in text.lines() {
        let trimmed = line.trim();
        let (name, package) = if let Some(row) = trimmed
            .strip_prefix("* ")
            .or_else(|| trimmed.strip_prefix("- "))
        {
            pending = None;
            if let Some((name, package)) = row
                .rsplit_once(' ')
                .filter(|(name, p)| name.ends_with(' ') && valid_package(p))
            {
                (name.trim(), package)
            } else {
                pending = Some(row);
                continue;
            }
        } else if let Some(name) = pending
            .take()
            .filter(|_| line.starts_with("   ") && valid_package(trimmed))
        {
            (name, trimmed)
        } else {
            continue;
        };
        result.push(App {
            name: name.chars().filter(|c| !c.is_control()).collect(),
            package: package.into(),
        });
    }
    result.sort_by_cached_key(|a| a.name.to_lowercase());
    result
}

fn list(target: Target) -> Result<(String, Vec<App>)> {
    let serial = target.resolve()?;
    let mut cmd = Command::new(scrcpy());
    cmd.args(["-s", &serial, "--list-apps"]);
    let entries = apps(&output(cmd, 30)?);
    if entries.is_empty() {
        return Err("No launchable apps found. Check scrcpy 3 or newer and device access.".into());
    }
    Ok((serial, entries))
}

fn wifi_info(text: &str) -> String {
    // Never display or export SSID, BSSID, MAC, IP or raw dumps.
    let mut fields = vec![];
    for (key, unit, min, max) in [
        ("RSSI: ", " dBm", -120, -1),
        ("Link speed: ", " Mbps", 1, 100000),
        ("Frequency: ", " MHz", 2000, 72000),
    ] {
        if let Some(value) = text
            .split(", ")
            .find_map(|v| v.strip_prefix(key))
            .and_then(|s| {
                s.trim_end_matches(['M', 'b', 'p', 's', 'H', 'z'])
                    .parse::<i32>()
                    .ok()
            })
            .filter(|n| (*n >= min) && (*n <= max))
        {
            fields.push(format!("{value}{unit}"));
            if key == "RSSI: " && value <= -75 {
                fields.push("weak signal".into());
            }
        }
    }
    if fields.is_empty() {
        "Wi-Fi details unavailable".into()
    } else {
        format!("Device Wi-Fi · {}", fields.join(" · "))
    }
}
fn health(target: Target, displays: Vec<(String, u32)>) -> Result<String> {
    let serial = target.resolve()?;
    let start = Instant::now();
    if !adb(&["-s", &serial, "shell", "echo", "cpyshare"])?
        .lines()
        .any(|l| l.trim() == "cpyshare")
    {
        return Err("No ADB response".into());
    }
    let elapsed = start.elapsed().as_millis();
    let wifi = adb(&["-s", &serial, "shell", "cmd", "wifi", "status"]).unwrap_or_default();
    let state = if elapsed > 500 {
        "Slow response"
    } else {
        "Connected"
    };
    let ids: Vec<_> = displays
        .into_iter()
        .filter(|(s, id)| s == &serial && *id != u32::MAX)
        .collect();
    let mut warning = String::new();
    if !ids.is_empty()
        && let Ok(dump) = adb(&["-s", &serial, "shell", "dumpsys", "window", "windows"])
        && let Some((_, id)) = ids.iter().find(|(_, id)| protected(&dump, *id))
    {
        warning = format!(
            "\nDisplay {id} · Android protects this window. It may appear black for security reasons."
        );
    }
    Ok(format!(
        "{state} · ADB response {elapsed} ms\n{}{warning}",
        wifi_info(&wifi)
    ))
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum Layout {
    Portrait,
    Landscape,
    Adaptive,
    Main,
}

#[derive(Clone)]
enum Mode {
    App(String, App, Layout),
    Desktop,
    IDroid {
        display: String,
        adaptive: bool,
        hevc: bool,
        audio: bool,
        fullscreen: bool,
    },
    Mirror,
}
fn args(serial: &str, mode: &Mode, help: &str) -> Result<Vec<String>> {
    let mut args = vec!["-s".into(), serial.into(), "--no-clipboard-autosync".into()];
    if !matches!(mode, Mode::IDroid { audio: true, .. }) {
        args.push("--no-audio".into());
    }
    let title = match mode {
        Mode::IDroid {
            display,
            adaptive,
            hevc,
            fullscreen,
            ..
        } => {
            if ![
                "--new-display",
                "--start-app",
                "--no-vd-system-decorations",
                "--shortcut-mod",
            ]
            .iter()
            .all(|flag| help.contains(flag))
            {
                return Err("Update scrcpy to use iDroid desktop mode.".into());
            }
            args.push(format!("--new-display={display}"));
            if *adaptive && help.contains("--flex-display") {
                args.push("--flex-display".into());
            }
            args.extend(
                [
                    "--start-app=dev.idroid.panel",
                    "--no-vd-system-decorations",
                    "--keyboard=uhid",
                    "--mouse=uhid",
                    "--shortcut-mod=ralt",
                    "--stay-awake",
                ]
                .map(String::from),
            );
            if *fullscreen {
                args.push("--fullscreen".into());
            }
            if *hevc {
                args.extend(
                    [
                        "--video-codec=h265",
                        "--video-bit-rate=40M",
                        "--video-codec-options=color-range=1,color-standard=1,color-transfer=3",
                    ]
                    .map(String::from),
                );
            } else {
                args.extend(["--video-codec=h264".into(), "--video-bit-rate=8M".into()]);
            }
            "iDroid"
        }
        Mode::Mirror => {
            args.extend(["--always-on-top".into(), "--window-width=360".into()]);
            "Floating mirror"
        }
        Mode::App(..) | Mode::Desktop => {
            if !help.contains("--new-display") || !help.contains("--start-app") {
                return Err("App windows and virtual displays require scrcpy 3 or newer.".into());
            }
            args.push("--mouse=sdk".into());
            if matches!(mode, Mode::Desktop | Mode::App(_, _, Layout::Adaptive))
                && help.contains("--flex-display")
            {
                args.push("--flex-display".into());
            }
            match mode {
                Mode::App(source, app, layout) => {
                    let pkg = &app.package;
                    if source != serial || !valid_package(pkg) {
                        return Err("Device changed. Reload apps before opening.".into());
                    }
                    match layout {
                        Layout::Portrait | Layout::Adaptive => {
                            args.push("--new-display=600x900/240".into())
                        }
                        Layout::Landscape => args.push("--new-display=1280x800/200".into()),
                        Layout::Main => args.push("--window-height=640".into()),
                    }
                    args.push(format!("--start-app={pkg}"));
                    if app.name.is_empty() {
                        pkg.as_str()
                    } else {
                        app.name.as_str()
                    }
                }
                _ => {
                    args.push("--new-display=1280x800/160".into());
                    args.push("--start-app=local.cpyshare.desktop".into());
                    "Android desktop"
                }
            }
        }
    };
    args.push(format!("--window-title=cpyshare · {title}"));
    Ok(args)
}

fn protected(dump: &str, id: u32) -> bool {
    dump.split("Window #").skip(1).any(|block| {
        let id = format!("mDisplayId={id}");
        block.split_whitespace().any(|v| v == id)
            && block.lines().any(|l| {
                l.split_whitespace()
                    .any(|v| matches!(v, "isOnScreen=true" | "isVisible=true" | "mShown=true"))
            })
            && block
                .lines()
                .filter_map(|l| l.trim().strip_prefix("fl="))
                .any(|flags| flags.split_whitespace().any(|v| v == "SECURE"))
    })
}

struct Window {
    serial: String,
    display: std::sync::Arc<std::sync::atomic::AtomicU32>,
    target: Target,
    child: Child,
    status: glib::WeakRef<gtk::Label>,
}
thread_local! {
    static OPEN:RefCell<Vec<Window>>=const {RefCell::new(Vec::new())};
    static EPOCH:Cell<u64>=const {Cell::new(0)};
}
pub fn stop(target: Option<&Target>) {
    EPOCH.with(|e| e.set(e.get().wrapping_add(1)));
    OPEN.with_borrow_mut(|open| {
        open.retain_mut(|w| {
            if target.is_some_and(|t| t != &w.target) {
                return true;
            }
            let _ = w.child.kill();
            let _ = w.child.wait();
            false
        })
    });
}
fn track(window: Window) {
    OPEN.with_borrow_mut(|open| {
        open.push(window);
        if open.len() != 1 {
            return;
        }
        glib::timeout_add_local(Duration::from_millis(500), || {
            OPEN.with_borrow_mut(|open| {
                open.retain_mut(|w| {
                    let exit = match w.child.try_wait() {
                        Ok(Some(s)) => s,
                        _ => return true,
                    };
                    if let Some(status) = w.status.upgrade() {
                        status.set_text(if exit.success() {
                            "Window closed."
                        } else {
                            "Window ended. Check device access and secondary display support."
                        });
                    }
                    false
                });
                if open.is_empty() {
                    glib::ControlFlow::Break
                } else {
                    glib::ControlFlow::Continue
                }
            })
        });
    })
}
fn start(target: Target, mode: Mode, status: &gtk::Label, button: &gtk::Button) {
    let identity = if let Mode::App(_, app, layout) = &mode {
        Some((
            format!("local.cpyshare.{}", app.package),
            format!("{} · {layout:?}", app.name),
        ))
    } else {
        None
    };
    let epoch = EPOCH.with(Cell::get);
    let other = target.clone();
    status.set_text("Checking the connection…");
    button.set_sensitive(false);
    let (status, button) = (status.downgrade(), button.downgrade());
    glib::spawn_future_local(async move {
        let job = gio::spawn_blocking(move || {
            let serial = other.resolve()?;
            if matches!(mode, Mode::Desktop)
                && !adb(&[
                    "-s",
                    &serial,
                    "shell",
                    "pm",
                    "path",
                    "local.cpyshare.desktop",
                ])?
                .lines()
                .any(|l| l.starts_with("package:"))
            {
                return Err(
                    "Install cpyshare-desktop-alpha.apk on the selected device first.".into(),
                );
            }
            if matches!(mode, Mode::IDroid { .. })
                && !adb(&["-s", &serial, "shell", "pm", "path", "dev.idroid.panel"])?
                    .lines()
                    .any(|line| line.starts_with("package:"))
            {
                return Err("Install iDroid and enable Desktop on a computer.".into());
            }
            let mut cmd = Command::new(scrcpy());
            cmd.arg("--help");
            let help = output(cmd, 4)?;
            let fallback = matches!(
                mode,
                Mode::App(_, _, Layout::Adaptive)
                    | Mode::Desktop
                    | Mode::IDroid { adaptive: true, .. }
            ) && !help.contains("--flex-display");
            Ok((args(&serial, &mode, &help)?, fallback))
        })
        .await;
        let (Some(label), Some(b)) = (status.upgrade(), button.upgrade()) else {
            return;
        };
        b.set_sensitive(true);
        if EPOCH.with(Cell::get) != epoch || !label.is_mapped() {
            return;
        }
        match job
            .unwrap_or_else(|_| Err("Could not check scrcpy.".into()))
            .and_then(|(args, fallback)| {
                let mut command = Command::new(scrcpy());
                if let Some((id, _)) = &identity {
                    command.env("SDL_APP_ID", id).env("SDL_APP_NAME", id);
                }
                crate::fullscreen::prefer_decorated_backend(&mut command);
                let serial = args[1].clone();
                let virtual_screen = args.iter().any(|a| a.starts_with("--new-display="));
                let display =
                    std::sync::Arc::new(std::sync::atomic::AtomicU32::new(if virtual_screen {
                        u32::MAX
                    } else {
                        0
                    }));
                if virtual_screen {
                    command.stdout(Stdio::piped());
                }
                command
                    .args(args)
                    .env("ADB", crate::adb_path())
                    .stdin(Stdio::null())
                    .spawn()
                    .map(|child| (child, fallback, serial, display))
                    .map_err(|e| e.to_string())
            }) {
            Ok((mut child, fallback, serial, display)) => {
                if let Some(out) = child.stdout.take() {
                    let slot = display.clone();
                    std::thread::spawn(move || {
                        use std::io::BufRead;
                        for line in std::io::BufReader::new(out)
                            .split(b'\n')
                            .map_while(std::result::Result::ok)
                        {
                            let text = String::from_utf8_lossy(&line);
                            if text.contains("New display:")
                                && let Some((_, tail)) = text.split_once("(id=")
                                && let Some((n, _)) = tail.split_once(')')
                                && let Ok(id) = n.parse::<u32>()
                            {
                                slot.store(id, std::sync::atomic::Ordering::Relaxed);
                            }
                        }
                    });
                }
                track(Window {
                    serial,
                    display,
                    target,
                    child,
                    status,
                });
                if !fallback && let Some((_, summary)) = identity {
                    label.set_text(&format!("Launched {summary}"));
                    return;
                }
                label.set_text(if fallback {
                    "Starting at a fixed resolution. Live resizing requires scrcpy 5."
                } else {
                    "Starting window… Close it from its title bar."
                });
            }
            Err(e) => label.set_text(&e),
        }
    });
}

fn label(text: &str) -> gtk::Label {
    gtk::Label::builder()
        .label(text)
        .xalign(0.)
        .wrap(true)
        .wrap_mode(gtk::pango::WrapMode::WordChar)
        .build()
}
fn column() -> gtk::Box {
    gtk::Box::new(gtk::Orientation::Vertical, 10)
}
fn action(name: &str) -> gtk::Button {
    let button = gtk::Button::with_label(name);
    crate::appearance::session_action(&button, false);
    button
}
fn monitor(target: Target, status: &gtk::Label) -> gtk::Box {
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    let history = Rc::new(RefCell::new(std::collections::VecDeque::<String>::new()));
    let events = history.clone();
    status.connect_label_notify(move |msg| {
        if let Ok(now) = glib::DateTime::now_local().and_then(|d| d.format("%F %T %z")) {
            let mut log = events.borrow_mut();
            if log.len() >= 120 {
                log.pop_front();
            }
            log.push_back(format!("{now}  {}", msg.text()));
        }
    });
    let save = gtk::Button::from_icon_name("document-save-symbolic");
    save.set_tooltip_text(Some("Save recent connection checks as text"));
    let data = history.clone();
    save.connect_clicked(move |b| {
        if let Some(win) = b.root().and_then(|r| r.downcast::<gtk::Window>().ok()) {
            crate::save_diagnostics(
                win,
                data.borrow().iter().cloned().collect::<Vec<_>>().join("\n"),
            );
        }
    });
    let text = label("Checking device…");
    text.add_css_class("caption");
    text.set_hexpand(true);
    row.append(&text);
    row.append(&save);
    let weak = text.downgrade();
    glib::spawn_future_local(async move {
        while let Some(text) = weak.upgrade() {
            let mapped = text.is_mapped();
            drop(text);
            if mapped {
                let other = target.clone();
                let displays = OPEN.with_borrow(|windows| {
                    windows
                        .iter()
                        .filter(|w| w.target == target)
                        .map(|w| {
                            (
                                w.serial.clone(),
                                w.display.load(std::sync::atomic::Ordering::Relaxed),
                            )
                        })
                        .collect()
                });
                let data = gio::spawn_blocking(move || health(other, displays)).await;
                if let Some(text) = weak.upgrade() {
                    let summary = data
                        .unwrap_or_else(|_| Err("Check failed".into()))
                        .unwrap_or_else(|e| e);
                    text.set_text(&summary);
                    if let Ok(now) = glib::DateTime::now_local().and_then(|d| d.format("%F %T %z"))
                    {
                        let mut log = history.borrow_mut();
                        if log.len() >= 120 {
                            log.pop_front();
                        }
                        log.push_back(format!("{now}  {}", summary.replace('\n', " · ")));
                    }
                }
            }
            glib::timeout_future(Duration::from_secs(if mapped { 5 } else { 1 })).await;
        }
    });
    row
}

const LAYOUT_NAMES: [&str; 4] = ["portrait", "landscape", "adaptive", "main"];

fn layout_file(package: &str) -> PathBuf {
    glib::user_config_dir()
        .join("cpyshare-alpha")
        .join("layouts")
        .join(package)
}
fn read_layout(path: &std::path::Path) -> u32 {
    std::fs::read_to_string(path)
        .ok()
        .and_then(|v| LAYOUT_NAMES.iter().position(|name| *name == v))
        .unwrap_or(0) as u32
}
fn write_layout(path: &std::path::Path, index: u32) -> std::io::Result<()> {
    let Some(value) = LAYOUT_NAMES.get(index as usize) else {
        return Ok(());
    };
    std::fs::create_dir_all(path.parent().unwrap())?;
    gio::File::for_path(path)
        .replace_contents(
            value.as_bytes(),
            None,
            false,
            gio::FileCreateFlags::PRIVATE | gio::FileCreateFlags::REPLACE_DESTINATION,
            gio::Cancellable::NONE,
        )
        .map(|_| ())
        .map_err(std::io::Error::other)
}

fn launcher(target: Target, status: &gtk::Label) -> gtk::Box {
    let page = column();
    let load = gtk::Button::with_label("Load apps");
    let open = action("Open in a new window");
    let picker = gtk::DropDown::from_strings(&[]);
    picker.set_tooltip_text(Some("Search by app name or Android package"));
    picker.set_enable_search(true);
    picker.set_sensitive(false);
    open.set_sensitive(false);
    page.append(&load);
    page.append(&picker);
    let layout = gtk::DropDown::from_strings(&[
        "Portrait · Fixed display",
        "Landscape · Fixed display",
        "Adaptive · Follow window",
        "Compatibility · Use device screen",
    ]);
    page.append(&layout);
    let hint =
        label("Drag the window edges to scale the app. Try Compatibility if it opens blank.");
    hint.add_css_class("caption");
    page.append(&hint);
    let launch_button = open.downgrade();
    layout.connect_selected_notify(move |choice| {
        let main = choice.selected() == 3;
        hint.set_text(match choice.selected() {
            3 => "Opens the app on the physical device and mirrors its entire screen.",
            2 => "Android resizes with the window. Choose a fixed display if rotation repeats.",
            _ => "Drag the window edges to scale the app. Try Compatibility if it opens blank.",
        });
        let Some(launch_button) = launch_button.upgrade() else {
            return;
        };
        launch_button.set_label(if main {
            "Open and mirror device screen"
        } else {
            "Open in a new window"
        });
    });
    page.append(&open);
    let catalog = Rc::new(RefCell::new(None::<(String, Vec<App>)>));
    layout.set_sensitive(false);
    let active = Rc::new(RefCell::new(None::<PathBuf>));
    let current = active.clone();
    let modes = layout.clone();
    let entries = catalog.clone();
    picker.connect_selected_notify(move |p| {
        let path = entries
            .borrow()
            .as_ref()
            .and_then(|(_, apps)| apps.get(p.selected() as usize))
            .map(|app| layout_file(&app.package));
        current.take();
        modes.set_sensitive(path.is_some());
        if let Some(file) = &path {
            modes.set_selected(read_layout(file));
        }
        current.replace(path);
    });
    let feedback = status.clone();
    layout.connect_selected_notify(move |choice| {
        if let Some(path) = active.borrow().as_ref()
            && let Err(e) = write_layout(path, choice.selected())
        {
            feedback.set_text(&format!("Could not remember display mode: {e}"));
        }
    });
    let data = catalog.clone();
    let other = target.clone();
    let msg = status.clone();
    let dropdown = picker.clone();
    let launch = open.clone();
    load.connect_clicked(move |button| {
        let (button, launch, dropdown, other, data, msg) = (
            button.clone(),
            launch.clone(),
            dropdown.clone(),
            other.clone(),
            data.clone(),
            msg.clone(),
        );
        button.set_sensitive(false);
        launch.set_sensitive(false);
        dropdown.set_sensitive(false);
        msg.set_text("Loading launchable apps…");
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || list(other)).await;
            button.set_sensitive(true);
            match result {
                Ok(Ok((serial, entries))) => {
                    let names: Vec<_> = entries
                        .iter()
                        .map(|a| format!("{} · {}", a.name, a.package))
                        .collect();
                    let names: Vec<_> = names.iter().map(String::as_str).collect();
                    let model = gtk::StringList::new(&names);
                    let count = entries.len();
                    dropdown.set_selected(gtk::INVALID_LIST_POSITION);
                    *data.borrow_mut() = Some((serial, entries));
                    dropdown.set_model(Some(&model));
                    dropdown.set_selected(0);
                    dropdown.set_sensitive(true);
                    launch.set_sensitive(true);
                    button.set_label("Refresh apps");
                    msg.set_text(&format!("{} apps · Type in the list to search.", count));
                }
                Ok(Err(e)) => msg.set_text(&e),
                _ => msg.set_text("Could not load apps."),
            }
        });
    });
    let status = status.clone();
    open.connect_clicked(move |b| {
        if let Some((s, entries)) = &*catalog.borrow()
            && let Some(app) = entries.get(picker.selected() as usize)
        {
            start(
                target.clone(),
                Mode::App(
                    s.clone(),
                    app.clone(),
                    match layout.selected() {
                        1 => Layout::Landscape,
                        2 => Layout::Adaptive,
                        3 => Layout::Main,
                        _ => Layout::Portrait,
                    },
                ),
                &status,
                b,
            )
        }
    });
    page
}

fn geometry(w: i32, h: i32, fullscreen: bool) -> String {
    // Keep the aspect ratio on high-DPI monitors within typical encoder limits.
    let ratio = (3840.0 / w.max(h).max(1) as f64).min(1.0);
    let even = |v: i32| ((v as f64 * ratio) as i32).max(16) & !1;
    let (w, h) = (even(w), even(h));
    let dpi = (w.min(h) * 420 / 1808).clamp(120, 480);
    // Leave room for title bar, panels and resize handles without changing density.
    let initial = |n: i32| {
        if fullscreen {
            n
        } else {
            (n * 3 / 4).max(16) & !1
        }
    };
    format!("{}x{}/{dpi}", initial(w), initial(h))
}

fn desktop(target: Target, status: &gtk::Label) -> gtk::Box {
    let page = column();
    let kind = gtk::DropDown::from_strings(&["Android desktop", "iDroid · Desktop on a computer"]);
    page.append(&kind);
    let android = label(
        "Install cpyshare Desktop on Android first. Open it on the tablet to enable the taskbar over apps. Apps launch on a separate display.",
    );
    page.append(&android);
    let options = column();
    options.append(&label(
        "In iDroid Settings, enable Desktop on a computer. Right Alt releases the mouse. Right Alt + F toggles fullscreen.",
    ));
    let resolution = gtk::DropDown::from_strings(&[
        "Adaptive · Follow window size",
        "2560 × 1808 · 420 dpi",
        "1920 × 1080 · 240 dpi",
        "1280 × 720 · 160 dpi",
    ]);
    options.append(&resolution);
    let codec = gtk::DropDown::from_strings(&[
        "HEVC · 40 Mbps · Full-range BT.709",
        "H.264 · 8 Mbps · Compatibility",
    ]);
    options.append(&codec);
    let fullscreen = gtk::CheckButton::with_label("Start in fullscreen");
    options.append(&fullscreen);
    let audio = gtk::CheckButton::with_label("Forward device audio to this PC");
    options.append(&audio);
    let warning = label("Audio forwarding may interrupt other capture sessions.");
    warning.add_css_class("caption");
    audio
        .bind_property("active", &warning, "visible")
        .sync_create()
        .build();
    options.append(&warning);
    options.set_visible(false);
    page.append(&options);
    let launch = action("Open Android desktop");
    let button = launch.clone();
    kind.connect_selected_notify(move |choice| {
        let idroid = choice.selected() == 1;
        android.set_visible(!idroid);
        options.set_visible(idroid);
        button.set_label(if idroid {
            "Open iDroid desktop"
        } else {
            "Open Android desktop"
        });
    });
    page.append(&launch);
    let msg = status.clone();
    launch.connect_clicked(move |b| {
        let mode = if kind.selected() == 1 {
            let display = match resolution.selected() {
                1 => "2560x1808/420".into(),
                2 => "1920x1080/240".into(),
                3 => "1280x720/160".into(),
                _ => b
                    .native()
                    .and_then(|n| n.surface())
                    .and_then(|s| b.display().monitor_at_surface(&s))
                    .map(|m| {
                        geometry(
                            m.geometry().width() * m.scale_factor(),
                            m.geometry().height() * m.scale_factor(),
                            fullscreen.is_active(),
                        )
                    })
                    .unwrap_or_else(|| "1920x1080/240".into()),
            };
            Mode::IDroid {
                display,
                adaptive: resolution.selected() == 0,
                hevc: codec.selected() == 0,
                audio: audio.is_active(),
                fullscreen: fullscreen.is_active(),
            }
        } else {
            Mode::Desktop
        };
        start(target.clone(), mode, &msg, b)
    });
    page
}

pub fn panel(target: Target) -> gtk::Box {
    let card = column();
    card.add_css_class("cp-panel");
    let status = label("Audio stays separate unless you enable iDroid audio forwarding.");
    card.append(&monitor(target.clone(), &status));
    status.add_css_class("caption");
    let stack = gtk::Stack::new();
    stack.set_vhomogeneous(false);
    stack.add_titled(&launcher(target.clone(), &status), Some("apps"), "Apps");
    stack.add_titled(
        &desktop(target.clone(), &status),
        Some("desktop"),
        "Desktop",
    );
    let mirror = column();
    mirror.append(&label(
        "Drag the title bar to move the mirror. Some Wayland desktops require you to choose Always on Top in the window menu.",
    ));
    let launch = action("Open floating mirror");
    let (other, msg) = (target.clone(), status.clone());
    launch.connect_clicked(move |b| start(other.clone(), Mode::Mirror, &msg, b));
    mirror.append(&launch);
    let controls = gtk::Button::with_label("Show movable navigation controls");
    let other = target.clone();
    let msg = status.clone();
    controls.connect_clicked(move |b| {
        if let Some(owner) = b.root().and_then(|w| w.downcast::<gtk::Window>().ok()) {
            navigation(other.clone(), &owner, &msg);
        }
    });
    mirror.append(&controls);
    stack.add_titled(&mirror, Some("mirror"), "Floating");
    let tabs = gtk::StackSwitcher::builder()
        .stack(&stack)
        .halign(gtk::Align::Center)
        .build();
    card.append(&tabs);
    card.append(&stack);
    card.append(&status);
    let close = gtk::Button::with_label("Close this device’s extra windows");
    crate::appearance::session_action(&close, true);
    close.connect_clicked(move |_| {
        stop(Some(&target));
        status.set_text("Extra windows closed.")
    });
    card.append(&close);
    card
}

// Controls target the physical display only. No input is sent to a virtual app window.
fn navigation(target: Target, owner: &gtk::Window, status: &gtk::Label) {
    let bar = gtk::Window::builder()
        .transient_for(owner)
        .destroy_with_parent(true)
        .title("Mirror controls")
        .decorated(false)
        .resizable(false)
        .build();
    bar.add_css_class("cpyshare");
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 5);
    row.add_css_class("cp-panel");
    let handle = gtk::WindowHandle::new();
    handle.set_child(Some(&gtk::Image::from_icon_name(
        "list-drag-handle-symbolic",
    )));
    handle.set_size_request(36, 36);
    handle.set_tooltip_text(Some("Drag to move"));
    row.append(&handle);
    for (title, key) in [("Back", "4"), ("Home", "3"), ("Recents", "187")] {
        let b = gtk::Button::with_label(title);
        let (target, msg) = (target.clone(), status.clone());
        b.connect_clicked(move |button| {
            let (target, msg, button) = (target.clone(), msg.clone(), button.clone());
            button.set_sensitive(false);
            glib::spawn_future_local(async move {
                let result = gio::spawn_blocking(move || {
                    let serial = target.resolve()?;
                    adb(&["-s", &serial, "shell", "input", "keyevent", key])
                })
                .await;
                if !matches!(result, Ok(Ok(_))) {
                    msg.set_text("Navigation failed. Check device access.")
                }
                button.set_sensitive(true);
            });
        });
        row.append(&b);
    }
    let close = gtk::Button::from_icon_name("window-close-symbolic");
    close.set_tooltip_text(Some("Hide controls"));
    let weak = bar.downgrade();
    close.connect_clicked(move |_| {
        if let Some(bar) = weak.upgrade() {
            bar.close()
        }
    });
    row.append(&close);
    bar.set_child(Some(&row));
    bar.present();
}

fn code_pairing(ip: &gtk::Entry, msg: &gtk::Label) -> gtk::Expander {
    let exp = gtk::Expander::new(Some("Pair with a six-digit code"));
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let port = gtk::Entry::builder()
        .width_chars(9)
        .max_width_chars(10)
        .placeholder_text("Pair port")
        .build();
    let code = gtk::Entry::builder()
        .width_chars(8)
        .max_width_chars(10)
        .placeholder_text("Code")
        .visibility(false)
        .max_length(6)
        .build();
    let button = gtk::Button::with_label("Pair");
    row.append(&port);
    row.append(&code);
    row.append(&button);
    let (ip, msg) = (ip.clone(), msg.clone());
    button.connect_clicked(move |b| {
        let Ok(endpoint) = crate::pairing_fields::address(&ip.text(), &port.text()) else {
            msg.set_text("Check the device IP and the temporary pairing port.");
            return;
        };
        let secret = code.text().to_string();
        if secret.len() != 6 || !secret.bytes().all(|c| c.is_ascii_digit()) {
            msg.set_text("Use the six digits in the Android pairing dialog.");
            return;
        }
        code.set_text("");
        msg.set_text("Pairing…");
        b.set_sensitive(false);
        let (b, msg) = (b.clone(), msg.clone());
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || crate::adb_qr::pair(&endpoint, &secret)).await;
            msg.set_text(if matches!(result, Ok(Ok(true))) {
                "Paired. Enter the connection port and choose Connect."
            } else {
                "Pairing failed. Check the pairing port and code."
            });
            b.set_sensitive(true);
        });
    });
    exp.set_child(Some(&row));
    exp
}

fn pairing(refresh: &gtk::Button) -> gtk::Expander {
    let exp = gtk::Expander::new(Some("Connect over Wi-Fi"));
    let content = column();
    content.append(&label(
        "Pair once using Wireless debugging, then enter the connection port shown next to the device IP.",
    ));
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let ip = gtk::Entry::builder()
        .placeholder_text("Device IP address")
        .hexpand(true)
        .build();
    let port = gtk::Entry::builder()
        .placeholder_text("Port")
        .width_chars(6)
        .max_width_chars(6)
        .build();
    row.append(&ip);
    row.append(&port);
    content.append(&row);
    let msg = label("");
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    row.set_homogeneous(true);
    content.append(&code_pairing(&ip, &msg));
    row.append(&crate::adb_qr::button(&ip, &msg));
    let connect = action("Connect");
    row.append(&connect);
    content.append(&row);
    content.append(&msg);
    let refresh = refresh.clone();
    connect.connect_clicked(move |b| {
        let endpoint = match crate::pairing_fields::address(&ip.text(), &port.text()) {
            Ok(addr) => addr,
            Err(e) => {
                msg.set_text(e);
                return;
            }
        };
        b.set_sensitive(false);
        let (b, msg, refresh) = (b.clone(), msg.clone(), refresh.clone());
        msg.set_text("Connecting…");
        glib::spawn_future_local(async move {
            match gio::spawn_blocking(move || adb(&["connect", &endpoint])).await {
                Ok(Ok(out))
                    if out.lines().any(|line| {
                        line.starts_with("connected to ")
                            || line.starts_with("already connected to ")
                    }) =>
                {
                    msg.set_text("Connected.");
                    refresh.emit_clicked();
                }
                _ => msg.set_text("Connection failed. Check the connection port and pairing."),
            }
            b.set_sensitive(true);
        });
    });
    exp.set_child(Some(&content));
    exp
}

// Side-by-side testing without registering any stable units or editing profiles.
pub fn standalone(app: &adw::Application) {
    let win = gtk::ApplicationWindow::builder()
        .application(app)
        .title("cpyshare · Linux Alpha")
        .default_width(500)
        .default_height(660)
        .build();
    win.add_css_class("cpyshare");
    let body = column();
    body.set_margin_start(18);
    body.set_margin_end(18);
    body.set_margin_top(16);
    body.set_margin_bottom(16);
    let title = label("Android windows");
    title.add_css_class("title-2");
    body.append(&title);
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let devices = gtk::ComboBoxText::new();
    devices.set_hexpand(true);
    let refresh = gtk::Button::from_icon_name("view-refresh-symbolic");
    refresh.set_tooltip_text(Some("Refresh authorized devices"));
    row.append(&devices);
    row.append(&refresh);
    body.append(&row);
    let info = label("Checking for authorized devices…");
    body.append(&info);
    body.append(&pairing(&refresh));
    let slot = column();
    body.append(&slot);
    devices.connect_changed(move |picker| {
        while let Some(existing) = slot.first_child() {
            slot.remove(&existing)
        }
        if let Some(serial) = picker.active_id() {
            slot.append(&panel(Target::Serial(serial.into())))
        }
    });
    refresh.connect_clicked(move |b| {
        b.set_sensitive(false);
        let (b, picker, msg) = (b.clone(), devices.clone(), info.clone());
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(|| adb(&["devices"])).await;
            let old = picker.active_id();
            picker.remove_all();
            match result {
                Ok(Ok(list)) => {
                    let authorized = serials(&list);
                    for s in &authorized {
                        picker.append(Some(s), s)
                    }
                    if authorized.is_empty() {
                        msg.set_text("Authorize USB or pair over Wi-Fi, then refresh.");
                    } else {
                        if !old.is_some_and(|s| picker.set_active_id(Some(&s))) {
                            picker.set_active(Some(0))
                        }
                        msg.set_text("Closing Alpha closes its extra windows.");
                    }
                }
                Ok(Err(e)) => msg.set_text(&e),
                _ => msg.set_text("Could not check devices."),
            }
            b.set_sensitive(true);
        });
    });
    body.append(&crate::rustdesk::panel());
    let scroll = gtk::ScrolledWindow::builder()
        .hscrollbar_policy(gtk::PolicyType::Never)
        .child(&body)
        .build();
    win.set_child(Some(&scroll));
    win.present();
    refresh.emit_clicked();
}

#[cfg(test)]
mod tests {
    use super::*;
    const HELP: &str =
        "--new-display --start-app --no-vd-system-decorations --shortcut-mod --flex-display";

    #[test]
    fn parse_scrcpy_launchable_list() {
        let catalog = apps(
            "[server] INFO: List of apps:\n * Settings                       com.android.settings\n - A very long application name here\n                                  com.example.long_app\n - Bogus   +com.example.app\n",
        );
        assert_eq!(catalog.len(), 2);
        assert_eq!(catalog[0].package, "com.example.long_app");
        assert_eq!(catalog[1].name, "Settings");
        assert!(!valid_package("?browser"));
    }

    #[test]
    fn scoped_and_silent() {
        assert_eq!(
            serials("List of devices attached\na device\nb unauthorized\nc offline\n"),
            ["a"]
        );
        let app = App {
            name: "Example".into(),
            package: "com.example.app".into(),
        };
        for layout in [
            Layout::Main,
            Layout::Portrait,
            Layout::Landscape,
            Layout::Adaptive,
        ] {
            let parts = args("a", &Mode::App("a".into(), app.clone(), layout), HELP).unwrap();
            assert!(parts.contains(&"--window-title=cpyshare · Example".into()));
            assert!(!parts.contains(&"--fullscreen".into()));
            assert_eq!(
                parts.contains(&"--flex-display".into()),
                layout == Layout::Adaptive
            );
            assert_eq!(
                parts.iter().any(|a| a.starts_with("--new-display")),
                layout != Layout::Main
            );
        }
        let mode = Mode::App("a".into(), app, Layout::Adaptive);
        assert!(args("b", &mode, HELP).is_err());
        assert!(args("a", &mode, "").is_err());
        for mode in [mode, Mode::Desktop, Mode::Mirror] {
            let parts = args("a", &mode, HELP).unwrap();
            assert_eq!(&parts[..2], ["-s", "a"]);
            assert!(parts.contains(&"--no-audio".into()));
            assert!(
                parts
                    .iter()
                    .any(|a| a.starts_with("--window-title=cpyshare · "))
            );
            assert!(!parts.iter().any(|a| a.starts_with("--start-app=+")));
            assert_eq!(
                parts.contains(&"--flex-display".into()),
                !matches!(mode, Mode::Mirror)
            );
        }
    }

    #[test]
    fn health_only_retains_metrics() {
        assert_eq!(
            wifi_info(
                "WifiInfo: SSID: private, RSSI: -81, Link speed: 144Mbps, Frequency: 5220MHz, MAC: 11"
            ),
            "Device Wi-Fi · -81 dBm · weak signal · 144 Mbps · 5220 MHz"
        );
        assert_eq!(wifi_info("Permission denied"), "Wi-Fi details unavailable");
    }

    #[test]
    fn layouts_persist_independently() {
        let dir = std::env::temp_dir().join(glib::uuid_string_random().as_str());
        let a = dir.join("app.a");
        let b = dir.join("app.b");
        write_layout(&a, 3).unwrap();
        assert_eq!(read_layout(&b), 0);
        write_layout(&b, 1).unwrap();
        assert_eq!(read_layout(&a), 3);
        assert_eq!(read_layout(&b), 1);
        std::fs::remove_dir_all(dir).unwrap();
        let flags = args("tablet", &Mode::Desktop, HELP).unwrap();
        assert!(flags.contains(&"--start-app=local.cpyshare.desktop".into()));
        assert!(flags.iter().any(|a| a.starts_with("--new-display=")));
    }
    #[test]
    fn protected_requires_visible_window_on_selected_display() {
        let dump = "Window #1 Window{abc}:\n mDisplayId=12 rootTaskId=2\n fl=SECURE HARDWARE_ACCELERATED\n isOnScreen=true";
        assert!(protected(dump, 12));
        assert!(!protected(dump, 1));
        assert!(!protected(&dump.replace("SECURE", "NOT_SECURE"), 12));
        assert!(!protected(&dump.replace("true", "false"), 12));
    }
    #[test]
    fn idroid_tracks_window_or_falls_back() {
        assert_eq!(geometry(2560, 1808, true), "2560x1808/420");
        assert_eq!(geometry(7680, 4320, true), "3840x2160/480");
        for (adaptive, hevc, audio) in [(true, true, false), (false, false, true)] {
            let mode = Mode::IDroid {
                display: geometry(1920, 1080, !adaptive),
                adaptive,
                hevc,
                audio,
                fullscreen: !adaptive,
            };
            let parts = args("tablet", &mode, HELP).unwrap();
            assert!(parts.contains(&"--start-app=dev.idroid.panel".into()));
            assert!(parts.contains(&"--keyboard=uhid".into()));
            assert!(parts.contains(&"--mouse=uhid".into()));
            assert_eq!(parts.contains(&"--flex-display".into()), adaptive);
            assert_eq!(parts.contains(&"--fullscreen".into()), !adaptive);
            if adaptive {
                assert!(parts.contains(&"--new-display=1440x810/250".into()));
                assert!(!parts.contains(&"--window-borderless".into()));
            }
            assert_eq!(parts.contains(&"--video-bit-rate=40M".into()), hevc);
            assert_eq!(parts.contains(&"--no-audio".into()), !audio);
            assert!(
                !args("tablet", &mode, &HELP.replace("--flex-display", ""))
                    .unwrap()
                    .contains(&"--flex-display".into())
            );
        }
    }

    #[test]
    #[ignore = "requires virtual display and the test ADB and scrcpy fixtures"]
    fn gtk_windows() {
        assert_eq!(std::env::var("CPY_TEST_WINDOWS").as_deref(), Ok("mock"));
        gtk::init().unwrap();
        crate::dashboard::install_style();
        let win = gtk::Window::builder().default_width(460).build();
        win.add_css_class("cpyshare");
        let panel = panel(Target::Serial("mock".into()));
        win.set_child(Some(&panel));
        win.present();
        let ctx = glib::MainContext::default();
        let wait = |f: &dyn Fn() -> bool| {
            let start = Instant::now();
            while !f() {
                ctx.iteration(false);
                std::thread::sleep(Duration::from_millis(5));
                assert!(
                    start.elapsed() < Duration::from_secs(5),
                    "GTK action timed out"
                );
            }
        };
        let stack = panel
            .first_child()
            .unwrap()
            .next_sibling()
            .unwrap()
            .next_sibling()
            .unwrap()
            .downcast::<gtk::Stack>()
            .unwrap();
        let apps = stack.child_by_name("apps").unwrap();
        let load = apps
            .first_child()
            .unwrap()
            .downcast::<gtk::Button>()
            .unwrap();
        let open = apps
            .last_child()
            .unwrap()
            .downcast::<gtk::Button>()
            .unwrap();
        load.emit_clicked();
        wait(&|| open.is_sensitive());
        open.emit_clicked();
        wait(&|| OPEN.with_borrow(Vec::len) == 1);
        stack.set_visible_child_name("desktop");
        let page = stack.child_by_name("desktop").unwrap();
        let kind = page
            .first_child()
            .unwrap()
            .downcast::<gtk::DropDown>()
            .unwrap();
        kind.set_selected(1);
        let launch = page
            .last_child()
            .unwrap()
            .downcast::<gtk::Button>()
            .unwrap();
        assert_eq!(launch.label().as_deref(), Some("Open iDroid desktop"));
        launch.emit_clicked();
        wait(&|| OPEN.with_borrow(Vec::len) == 2);
        stack.set_visible_child_name("mirror");
        stack
            .child_by_name("mirror")
            .unwrap()
            .first_child()
            .unwrap()
            .next_sibling()
            .unwrap()
            .downcast::<gtk::Button>()
            .unwrap()
            .emit_clicked();
        wait(&|| OPEN.with_borrow(Vec::len) == 3);
        stop(Some(&Target::Serial("other".into())));
        assert_eq!(OPEN.with_borrow(Vec::len), 3);
        panel
            .last_child()
            .unwrap()
            .downcast::<gtk::Button>()
            .unwrap()
            .emit_clicked();
        assert!(OPEN.with_borrow(Vec::is_empty));
        win.close();
    }
}
