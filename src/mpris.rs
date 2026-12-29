//! One desktop player per active stream. The session owns the lifetime and
//! the exact transport. Changing the selected profile never redirects keys.
use glib::variant::ToVariant;
use gtk::{gio, glib};
use std::{
    cell::RefCell,
    collections::HashMap,
    io::Write,
    process::ChildStdin,
    rc::Rc,
    sync::{Arc, Weak},
    time::{Duration, Instant},
};

const PATH: &str = "/org/mpris/MediaPlayer2";
const ROOT: &str = "org.mpris.MediaPlayer2";
const PLAYER: &str = "org.mpris.MediaPlayer2.Player";

pub enum Target {
    Adb(String),
    Invite(ChildStdin),
}

#[derive(Clone, Debug, Default, PartialEq)]
struct Track {
    title: String,
    artist: String,
    playing: bool,
}

impl Track {
    fn properties(&self, name: &str) -> HashMap<&'static str, glib::Variant> {
        let title = if self.title.is_empty() {
            name
        } else {
            &self.title
        };
        let mut metadata = HashMap::from([
            ("xesam:title", title.to_variant()),
            (
                "mpris:trackid",
                glib::variant::ObjectPath::try_from("/org/mpris/MediaPlayer2/Current")
                    .unwrap()
                    .to_variant(),
            ),
        ]);
        if !self.artist.is_empty() {
            metadata.insert("xesam:artist", vec![&self.artist].to_variant());
        }
        let status = if self.playing { "Playing" } else { "Paused" };
        HashMap::from([
            ("Metadata", metadata.to_variant()),
            ("PlaybackStatus", status.to_variant()),
        ])
    }
}

// Limit the snapshot to current media sessions. Never combine one app's
// description with another's playback state or publish historical logs.
fn snapshot(text: &str) -> Option<Track> {
    let mut best = None;
    let mut current: Option<Track> = None;
    let mut state = None;
    for line in text.lines().chain(["package="]).map(str::trim) {
        if let Some(pkg) = line
            .strip_prefix("package=")
            .or_else(|| line.strip_prefix("packageName="))
        {
            if let (Some(mut track), Some(playing)) = (current.take(), state.take()) {
                track.playing = playing;
                if playing {
                    return Some(track);
                }
                if best.is_none() {
                    best = Some(track);
                }
            }
            current = (pkg != "local.tablet.companion").then(Track::default);
        } else if line == "active=false" {
            current = None;
        } else if let Some(rest) = line.strip_prefix("state=PlaybackState") {
            if let Some((_, value)) = rest.split_once("state=") {
                // Android may report either "3" or "PLAYING(3)".
                let value = value.trim_start_matches(|c: char| {
                    c.is_ascii_uppercase() || c == '_' || c == '(' || c == ' '
                });
                state = match value.split(|c: char| !c.is_ascii_digit()).next()? {
                    "3" | "6" => Some(true),
                    "1" | "2" => Some(false),
                    _ => None,
                };
            }
        } else if line.starts_with("metadata:")
            && let Some(track) = current.as_mut()
            && let Some((_, desc)) = line.split_once("description=")
        {
            let mut fields = desc.splitn(3, ", ").map(|s| {
                if s == "null" {
                    String::new()
                } else {
                    s.chars().take(240).collect()
                }
            });
            track.title = fields.next().unwrap_or_default();
            track.artist = fields.next().unwrap_or_default();
        }
    }
    best
}

fn shell(serial: &str, args: &[&str]) -> Option<String> {
    let result = std::process::Command::new("/usr/bin/timeout")
        .args(["-k", "1", "3"])
        .arg(crate::adb_path())
        .args(["-s", serial, "shell"])
        .args(args)
        .output()
        .ok()?;
    result
        .status
        .success()
        .then(|| String::from_utf8_lossy(&result.stdout).into_owned())
}

impl Target {
    fn dispatch(&mut self, method: &str, track: &mut Track) -> bool {
        let (key, byte, playing) = match method {
            "Play" => ("126", b'p', true),
            "Pause" => ("127", b's', false),
            "Stop" => ("86", b's', false),
            "PlayPause" => (
                "85",
                if track.playing { b's' } else { b'p' },
                !track.playing,
            ),
            "Next" => ("87", b'n', track.playing),
            "Previous" => ("88", b'b', track.playing),
            _ => return false,
        };
        let ok = match self {
            Self::Adb(serial) => shell(serial, &["input", "keyevent", key]).is_some(),
            // The negotiated Android capture protocol only supports pause for Stop.
            Self::Invite(pipe) => pipe.write_all(&[byte]).is_ok(),
        };
        if ok {
            track.playing = playing;
        }
        ok
    }
}

pub struct Player {
    _live: Arc<()>,
}

impl Player {
    pub fn start(name: &str, target: Target) -> Self {
        let live = Arc::new(());
        let weak = Arc::downgrade(&live);
        let name = name.to_owned();
        let _ = std::thread::Builder::new()
            .name("cpyshare-mpris".into())
            .spawn(move || {
                let context = glib::MainContext::new();
                let _ = context.with_thread_default(|| {
                    if let Err(e) = serve(&context, weak, &name, target) {
                        eprintln!("Desktop media controls unavailable: {e}");
                    }
                });
            });
        Self { _live: live }
    }
}

fn serve(
    context: &glib::MainContext,
    live: Weak<()>,
    name: &str,
    target: Target,
) -> Result<(), glib::Error> {
    use gio::DBusConnectionFlags as Flags;
    let addr = gio::dbus_address_get_for_bus_sync(gio::BusType::Session, gio::Cancellable::NONE)?;
    let bus = gio::DBusConnection::for_address_sync(
        &addr,
        Flags::AUTHENTICATION_CLIENT | Flags::MESSAGE_BUS_CONNECTION,
        None,
        gio::Cancellable::NONE,
    )?;
    let xml = gio::DBusNodeInfo::for_xml(include_str!("mpris.xml"))?;
    let identity = format!("cpyshare · {name}");
    let root = bus
        .register_object(PATH, &xml.lookup_interface(ROOT).unwrap())
        .property(move |_, _, _, _, key| match key {
            "Identity" => identity.to_variant(),
            "SupportedUriSchemes" | "SupportedMimeTypes" => Vec::<String>::new().to_variant(),
            _ => false.to_variant(),
        })
        .method_call(|_, _, _, _, _, _, call| {
            call.return_dbus_error(
                "org.freedesktop.DBus.Error.NotSupported",
                "Control the session in cpyshare",
            )
        })
        .build()?;
    let serial = match &target {
        Target::Adb(serial) => Some(serial.clone()),
        _ => None,
    };
    let track = Rc::new(RefCell::new(Track {
        playing: true,
        ..Default::default()
    }));
    let state = track.clone();
    let label = name.to_string();
    let source = RefCell::new(target);
    let status = track.clone();
    let session = live.clone();
    let player = bus
        .register_object(PATH, &xml.lookup_interface(PLAYER).unwrap())
        .property(move |_, _, _, _, key| match key {
            "Metadata" | "PlaybackStatus" => state.borrow().properties(&label)[key].clone(),
            "Rate" | "MinimumRate" | "MaximumRate" => 1.0.to_variant(),
            "CanSeek" => false.to_variant(),
            _ => true.to_variant(),
        })
        .method_call(move |_, _, _, _, method, _, call| {
            if session.upgrade().is_some()
                && source
                    .borrow_mut()
                    .dispatch(method, &mut status.borrow_mut())
            {
                call.return_value(None);
            } else {
                call.return_dbus_error("org.freedesktop.DBus.Error.Failed", "Source unavailable");
            }
        })
        .build()?;
    // A reconnect may overlap teardown of the old session.
    let suffix = bus
        .unique_name()
        .unwrap()
        .trim_start_matches(':')
        .replace('.', "_");
    let id = format!("org.mpris.MediaPlayer2.cpyshare.instance{suffix}");
    bus.call_sync(
        Some("org.freedesktop.DBus"),
        "/org/freedesktop/DBus",
        "org.freedesktop.DBus",
        "RequestName",
        Some(&(id, 4u32).to_variant()),
        None,
        gio::DBusCallFlags::NONE,
        2000,
        gio::Cancellable::NONE,
    )?;
    let mut last = track.borrow().clone();
    let mut next = Instant::now();
    while live.upgrade().is_some() && !bus.is_closed() {
        if let Some(serial) = &serial
            && Instant::now() >= next
        {
            let serial = serial.clone();
            let before = track.borrow().clone();
            let result = context.block_on(gio::spawn_blocking(move || {
                const DUMP: &str = "dumpsys -t 2 media_session | grep -E \
                    '^[[:space:]]*(package(Name)?=|active=|state=PlaybackState|metadata:)' | head -c 49152";
                shell(&serial, &[DUMP]).and_then(|text| snapshot(&text))
            }));
            if *track.borrow() == before {
                let fresh = result.ok().flatten().unwrap_or(Track {
                    playing: before.playing,
                    ..Default::default()
                });
                track.replace(fresh);
            }
            next = Instant::now() + Duration::from_secs(3);
        }
        if *track.borrow() != last {
            last = track.borrow().clone();
            let params = (PLAYER, last.properties(name), Vec::<String>::new()).to_variant();
            let _ = bus.emit_signal(
                None,
                PATH,
                "org.freedesktop.DBus.Properties",
                "PropertiesChanged",
                Some(&params),
            );
        }
        context.block_on(glib::timeout_future(Duration::from_millis(120)));
    }
    let _ = bus.unregister_object(player);
    let _ = bus.unregister_object(root);
    // GDBus queues registration cleanup (including the invite pipe) on this context.
    while context.iteration(false) {}
    bus.close_sync(gio::Cancellable::NONE)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn current_session_only() {
        let text = "packageName=old\nactive=false\nstate=PlaybackState {state=3}\npackage=first\nstate=PlaybackState {state=2}\nmetadata: description=Old, First\npackage=second\nstate=PlaybackState {state=PLAYING(3), position=5}\nmetadata: description=New, Second, Album";
        let t = snapshot(text).unwrap();
        assert!(t.playing);
        assert_eq!((t.title.as_str(), t.artist.as_str()), ("New", "Second"));
        assert!(
            snapshot("package=local.tablet.companion\nstate=PlaybackState {state=3}").is_none()
        );
    }

    #[test]
    #[ignore = "run under dbus-run-session with gdbus installed"]
    fn desktop_transport() {
        use std::process::{Command, Stdio};
        let mut sink = Command::new("cat")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let player = Player::start("Test Android", Target::Invite(sink.stdin.take().unwrap()));
        let mut dest = String::new();
        for _ in 0..50 {
            let names = Command::new("gdbus")
                .args([
                    "call",
                    "--session",
                    "--dest",
                    "org.freedesktop.DBus",
                    "--object-path",
                    "/org/freedesktop/DBus",
                    "--method",
                    "org.freedesktop.DBus.ListNames",
                ])
                .output()
                .unwrap();
            if let Some(name) = String::from_utf8_lossy(&names.stdout)
                .split('\'')
                .find(|s| s.starts_with("org.mpris.MediaPlayer2.cpyshare."))
            {
                dest = name.to_string();
                break;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        assert!(!dest.is_empty());
        let call = |method: &str, args: &[&str]| {
            Command::new("gdbus")
                .args([
                    "call",
                    "--session",
                    "--dest",
                    &dest,
                    "--object-path",
                    PATH,
                    "--method",
                    method,
                ])
                .args(args)
                .output()
                .unwrap()
        };
        let props = "org.freedesktop.DBus.Properties.GetAll";
        let info = call(props, &[PLAYER]);
        assert!(
            String::from_utf8_lossy(&info.stdout).contains("Test Android"),
            "{info:?}"
        );
        for method in ["Pause", "PlayPause", "Previous", "Next", "Stop"] {
            let reply = call(&format!("{PLAYER}.{method}"), &[]);
            assert!(reply.status.success(), "{reply:?}");
        }
        assert!(String::from_utf8_lossy(&call(props, &[PLAYER]).stdout).contains("Paused"));
        drop(player);
        for _ in 0..50 {
            if sink.try_wait().unwrap().is_some() {
                break;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        assert!(sink.try_wait().unwrap().is_some());
        assert_eq!(sink.wait_with_output().unwrap().stdout, b"spbns");
        assert!(!call(props, &[PLAYER]).status.success());
    }
}
