//! Use an external video until the user explicitly replaces it. Window and
//! stream preferences remain editable and describe the next managed launch.
use crate::{profiles, sessions};
use gtk::{gio, glib, prelude::*};
use std::{collections::HashMap, io, process::Command};

const WINDOW_OPTIONS: [(&str, &str); 4] = [
    ("fullscreen", "WINDOW_FULLSCREEN"),
    ("borderless", "WINDOW_BORDERLESS"),
    ("cursor", "MOUSE_FREE"),
    ("screen", "DEVICE_SCREEN_ON"),
];

pub type Options = HashMap<String, bool>;
#[derive(Default, Debug, serde::Deserialize, Clone)]
pub struct Streams {
    pub options: Options,
    pub videos: String,
    pub serial: String,
    pub usb: String,
    #[serde(skip)]
    pub fullscreen_pending: bool,
    pub bundled: bool,
    pub separate: bool,
}

impl Streams {
    pub fn video(&self) -> bool {
        !self.videos.is_empty()
    }
    pub fn audio(&self) -> bool {
        self.bundled || self.separate
    }
    pub fn summary(&self) -> String {
        let mut flags = vec![if !self.usb.is_empty() && self.serial == self.usb {
            "External video via USB"
        } else if self.serial.contains(':') || self.serial.contains("_adb-tls-") {
            "External video via Wi-Fi"
        } else {
            "External video"
        }];
        for (key, label) in [
            ("fullscreen", "fullscreen"),
            ("borderless", "borderless"),
            ("cursor", "cursor"),
            ("duplicate", "duplicate audio"),
        ] {
            if self.options.get(key) == Some(&true) {
                flags.push(label);
            }
        }
        flags.join(" · ")
    }
}

fn clients(id: &str, mode: &str, expected: &str) -> io::Result<Streams> {
    let device = profiles::profile_by_id(id)?;
    let mut profile = device.settings;
    profile.insert("id".into(), id.into());
    let mut child = Command::new("python3")
        .args(["-I", "-c", include_str!("external.py"), mode, expected])
        .arg(crate::adb_path())
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .spawn()?;
    let sent = serde_json::to_writer(child.stdin.take().unwrap(), &profile);
    let out = child.wait_with_output()?;
    sent?;
    if !out.status.success() {
        let msg = String::from_utf8_lossy(&out.stderr);
        return Err(io::Error::other(if msg.starts_with("The external") {
            msg.trim().to_owned()
        } else {
            "Could not check external mirror clients.".into()
        }));
    }
    Ok(serde_json::from_slice(&out.stdout)?)
}

pub fn scan(id: &str) -> io::Result<Streams> {
    clients(id, "status", "")
}
pub fn stop(id: &str) -> io::Result<()> {
    let services = sessions::stop_streams(id);
    clients(id, "stop", "")?;
    services
}

// Tools explicitly requests all sessions. Device switching still stops only
// managed mirrors via sessions::stop_all().
pub fn stop_all() -> io::Result<()> {
    let devices = profiles::DeviceStore::load_or_migrate()?.devices;
    let mut result = sessions::stop_all();
    for device in devices {
        result = result.and(stop(&device.id));
    }
    result
}

pub fn display(id: &str) -> io::Result<(sessions::DisplayState, Streams)> {
    let mut state = sessions::display_state(id)?;
    let mut streams = scan(id)?;
    if streams.video() {
        // A separate playback child owned by the supervisor follows ENABLE_AUDIO.
        let playing = streams.audio()
            || (state.running && crate::env_get("ENABLE_AUDIO").as_deref() != Some("0"));
        streams.options.insert("playback".into(), playing);
        state.running = true;
        state.summary = streams.summary();
        // An external flag fills in a missing preference. A saved choice,
        // including an explicit OFF, always wins on subsequent polls.
        let device = profiles::profile_by_id(id)?;
        streams.fullscreen_pending = device
            .settings
            .get("WINDOW_FULLSCREEN")
            .is_some_and(|v| v == "1")
            && streams.options.get("fullscreen") != Some(&true);
        for (name, key) in WINDOW_OPTIONS {
            if device.settings.contains_key(key) {
                streams.options.remove(name);
            }
        }
    } else if streams.audio() {
        state.running = true;
        state.summary = "External audio active".into();
        streams.options.remove("video");
    }
    Ok((state, streams))
}

pub const RESTART_NOTE: &str = "Replace the external video with a cpyshare window using your saved settings? Audio from the same process or scrcpy service will restart. Separate audio, microphone and webcam streams stay open.";

fn save(key: &str, on: bool) -> io::Result<()> {
    let value = if on { "1" } else { "0" };
    crate::env_set(key, value);
    if crate::env_get(key).as_deref() != Some(value) {
        return Err(io::Error::other("Could not save stream settings."));
    }
    Ok(())
}

// The supervisor may already be running audio for this external window.
// A disappearance alone (e.g. the user closed the window) is not a request
// to launch video. Match the exact process IDs and start times seen at restart.
fn handoff_path(id: &str) -> io::Result<std::path::PathBuf> {
    sessions::unit(id)?;
    Ok(glib::user_runtime_dir()
        .join("cpyshare-control")
        .join(format!("video-{id}.handoff")))
}

pub fn take_handoff(id: &str, previous: &str) -> bool {
    let Ok(path) = handoff_path(id) else {
        return false;
    };
    let Ok(expected) = std::fs::read_to_string(&path) else {
        return false;
    };
    let _ = std::fs::remove_file(path);
    !previous.is_empty() && previous == expected
}

fn close_video(id: &str, expected: &str, restart: bool) -> io::Result<()> {
    if restart {
        let path = handoff_path(id)?;
        std::fs::create_dir_all(path.parent().unwrap())?;
        std::fs::write(path, expected)?;
    }
    if let Err(e) = clients(id, "video", expected) {
        take_handoff(id, expected);
        return Err(e);
    }
    Ok(())
}

pub fn replace(id: &str, expected: &str, video: bool, playback: Option<bool>) -> io::Result<()> {
    let (_, live) = display(id)?;
    if !live.video() || live.videos != expected || profiles::active_profile()?.id != id {
        return Err(io::Error::other("The selected video changed. Try again."));
    }
    let audio = playback.unwrap_or(live.options["playback"]);
    if sessions::running()?.iter().any(|other| other != id)
        && (crate::env_get("ENABLE_AUDIO").as_deref() != Some("0")) != audio
    {
        return Err(io::Error::other(
            "Another mirror uses the shared playback setting. Stop it before changing playback.",
        ));
    }
    if video {
        let defaults: Vec<_> = WINDOW_OPTIONS
            .iter()
            .filter_map(|&(name, key)| {
                let value = *live.options.get(name)?;
                Some((
                    key,
                    if crate::window_preference_flag(key, value) {
                        "1"
                    } else {
                        "0"
                    },
                ))
            })
            .collect();
        if !defaults.is_empty() {
            profiles::update_device_settings(id, &defaults)?;
        }
    }
    save("ENABLE_VIDEO", video)?;
    save("ENABLE_AUDIO", audio)?;
    if video || (audio && !live.separate) {
        // Check the user service before closing the external window. Starting
        // an already running supervisor doesn't disturb its audio child.
        sessions::start(id)?;
    }
    close_video(id, expected, video)?;
    if !audio && live.separate {
        clients(id, "audio", "")?;
    }
    if scan(id)?.video() {
        return Err(io::Error::other(
            "Another external mirror is already running.",
        ));
    }
    if !video && (!audio || live.separate) {
        sessions::stop(id)?;
    }
    Ok(())
}

// Handle Play audio separately from the external window. A combined client
// requires a confirmed replacement to detach its audio.
pub fn playback(id: &str, on: bool) -> io::Result<()> {
    if profiles::active_profile()?.id != id {
        return Err(io::Error::other("Selected device changed."));
    }
    let live = scan(id)?;
    if sessions::running()?.iter().any(|other| other != id)
        && (crate::env_get("ENABLE_AUDIO").as_deref() != Some("0")) != on
    {
        return Err(io::Error::other(
            "Another mirror uses the shared playback setting.",
        ));
    }
    if !on && live.bundled {
        return Err(io::Error::other(
            "Restart video to detach the external audio.",
        ));
    }
    save("ENABLE_AUDIO", on)?;
    if !on && live.separate {
        clients(id, "audio", "")?;
    }
    if live.video() && on && !live.audio() {
        sessions::start(id)?;
    }
    Ok(())
}

// Keep live indicators separate from editable launch preferences.
struct Binding {
    id: String,
    action: glib::WeakRef<gio::SimpleAction>,
    key: &'static str,
    saved: Box<dyn Fn() -> bool>,
    overridden: bool,
}
thread_local! {
    static CONTROLS: std::cell::RefCell<Vec<Binding>>=const{std::cell::RefCell::new(Vec::new())};
}
pub fn bind(action: &gio::SimpleAction, key: &'static str, saved: impl Fn() -> bool + 'static) {
    if let Ok(device) = profiles::active_profile() {
        CONTROLS.with_borrow_mut(|list| {
            list.push(Binding {
                id: device.id,
                action: action.downgrade(),
                key,
                saved: Box::new(saved),
                overridden: false,
            })
        });
    }
}
pub fn refresh(id: &str, streams: &Streams) {
    CURRENT.set(if streams.video() || streams.audio() {
        Some((id.into(), streams.clone()))
    } else {
        None
    });
    CONTROLS.with_borrow_mut(|list| {
        list.retain_mut(|binding| {
            let Some(action) = binding.action.upgrade() else {
                return false;
            };
            if binding.id == id && action.is_enabled() {
                if let Some(value) = streams.options.get(binding.key) {
                    binding.overridden = true;
                    crate::on_off::set(&action, *value);
                } else if binding.overridden {
                    binding.overridden = false;
                    crate::on_off::set(&action, (binding.saved)());
                }
            }
            true
        })
    });
}

thread_local! {
    static CURRENT: std::cell::RefCell<Option<(String,Streams)>> = const{std::cell::RefCell::new(None)};
}

pub fn current(id: &str) -> Option<Streams> {
    CURRENT.with_borrow(|slot| {
        slot.as_ref()
            .filter(|(selected, _)| selected == id)
            .map(|(_, s)| s.clone())
    })
}

#[derive(Clone, Copy)]
pub enum Change {
    Restart,
    VideoOff,
    Audio(bool),
}
impl Change {
    pub fn warning(self, live: &Streams) -> Option<&'static str> {
        match self {
            Self::Restart => Some(RESTART_NOTE),
            Self::VideoOff => Some(
                "Close the external video for this device? Separate streams stay open. Audio from the same process or scrcpy service will switch to cpyshare playback.",
            ),
            Self::Audio(false) if live.bundled => Some(
                "Audio and video share an external process or service. Restart video with saved settings and turn playback off?",
            ),
            _ => None,
        }
    }
    pub fn apply(self, id: &str, live: &Streams) -> io::Result<()> {
        match self {
            Self::Restart => replace(id, &live.videos, true, None),
            Self::VideoOff => replace(id, &live.videos, false, None),
            Self::Audio(false) if live.bundled => replace(id, &live.videos, true, Some(false)),
            Self::Audio(on) => playback(id, on),
        }
    }
}

pub fn change(
    id: String,
    live: Streams,
    change: Change,
    status: &gtk::Label,
    control: gtk::Widget,
) {
    let Some(parent) = control.root().and_downcast::<gtk::Window>() else {
        return;
    };
    let status = status.clone();
    control.set_sensitive(false);
    glib::spawn_future_local(async move {
        if let Some(note) = change.warning(&live) {
            let dialog = gtk::MessageDialog::builder()
                .transient_for(&parent)
                .modal(true)
                .destroy_with_parent(true)
                .text(if matches!(change, Change::VideoOff) {
                    "Turn video off?"
                } else {
                    "Restart video?"
                })
                .secondary_text(note)
                .build();
            dialog.add_button("Cancel", gtk::ResponseType::Cancel);
            dialog.add_button(
                if matches!(change, Change::VideoOff) {
                    "Turn off"
                } else {
                    "Restart video"
                },
                gtk::ResponseType::Accept,
            );
            dialog.set_default_response(gtk::ResponseType::Cancel);
            let answer = dialog.run_future().await;
            dialog.close();
            if answer != gtk::ResponseType::Accept {
                control.set_sensitive(true);
                return;
            }
        }
        let result = gio::spawn_blocking(move || change.apply(&id, &live)).await;
        match result {
            Ok(Ok(())) => crate::clear_message(&status),
            Ok(Err(e)) => status.set_text(&e.to_string()),
            Err(_) => status.set_text("Could not change the stream."),
        }
        control.set_sensitive(true);
    });
}
