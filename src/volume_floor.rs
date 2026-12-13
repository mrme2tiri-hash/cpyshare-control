//! Device-specific workaround for silent playback capture at media volume zero.
use crate::{device_screen, engine, mixer, on_off, profiles};
use gtk::{gio, glib, prelude::*};
use std::cell::Cell;
use std::collections::HashMap;
use std::io;
use std::rc::Rc;
use std::time::Duration;

pub(crate) const KEY: &str = "AUDIO_FLOOR";
const TITLE: &str = "Keep volume above 0";
const NOTE: &str = "During duplication, one Volume Up press at zero can make the device audible at its lowest step.";

pub fn enabled(shared: &HashMap<String, String>, settings: &HashMap<String, String>) -> bool {
    shared
        .get(KEY)
        .or_else(|| settings.get(KEY))
        .is_some_and(|v| v == "1")
}

fn hint_polls(
    previous: u8,
    duplicating: bool,
    floor: bool,
    index: Option<u32>,
    silent: bool,
) -> u8 {
    if duplicating && !floor && index == Some(0) && silent {
        previous.saturating_add(1)
    } else {
        0
    }
}

struct State {
    connected: bool,
    global: bool,
    on: bool,
    duplicating: bool,
    index: Option<u32>,
}

fn state(id: &str, check_volume: bool) -> io::Result<State> {
    let device = profiles::active_profile()?;
    if device.id != id {
        return Err(io::Error::other("Selected device changed."));
    }
    let serial = device_screen::connected_serial(&device)?;
    let shared = engine::session_env(&device);
    let global = shared.contains_key(KEY);
    let on = enabled(&shared, &device.settings);
    let duplicating = ["ENABLE_AUDIO", "AUDIO_DUP"]
        .iter()
        .all(|key| shared.get(*key).is_none_or(|v| v == "1"));
    let index = if check_volume && duplicating && !global && !on {
        serial.as_deref().and_then(engine::volume_index)
    } else {
        None
    };
    Ok(State {
        connected: serial.is_some(),
        global,
        on,
        duplicating,
        index,
    })
}

pub(crate) fn save(id: &str, requested: bool) -> io::Result<()> {
    let current = state(id, false)?;
    if !current.connected {
        return Err(io::Error::other("Connect the selected device first."));
    }
    if current.global {
        return Err(io::Error::other(
            "AUDIO_FLOOR is set for all devices in the shared env file.",
        ));
    }
    profiles::update_device_settings(id, &[(KEY, if requested { "1" } else { "0" })])
}

fn note(text: &str) -> gtk::Label {
    gtk::Label::builder()
        .label(text)
        .wrap(true)
        .xalign(0.0)
        .build()
}

pub fn controls(id: &str, status: &gtk::Label, silence: mixer::Silence) -> (gtk::Box, gtk::Box) {
    let (buttons, action) = on_off::new(TITLE, false);
    action.set_enabled(false);
    buttons.set_tooltip_text(Some(NOTE));
    let row = crate::control_row(TITLE, &buttons);
    let info = gtk::Box::new(gtk::Orientation::Vertical, 6);
    let notice = note("If the PC goes silent at zero, try Keep volume above 0.");
    info.append(&notice);
    info.append(&note(NOTE));
    let global = note(
        "AUDIO_FLOOR in the shared env file controls all devices. Remove that line to choose per device.",
    );
    global.set_visible(false);
    info.append(&global);
    let hint = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    hint.append(&note(
        "No sound at volume 0? This device may mute capture at 0. Paused media can also be silent.",
    ));
    let enable = gtk::Button::with_label("Enable");
    enable.set_valign(gtk::Align::Center);
    enable.set_tooltip_text(Some(NOTE));
    hint.append(&enable);
    hint.set_visible(false);
    info.append(&hint);

    let refresh_notice = {
        let notice = notice.clone();
        let global = global.clone();
        let hint = hint.downgrade();
        let action = action.downgrade();
        move || {
            notice.set_visible(
                !global.is_visible()
                    && !hint.upgrade().is_some_and(|h| h.is_visible())
                    && !action.upgrade().is_some_and(|a| on_off::active(&a))
                    && crate::env_get("AUDIO_DUP").is_none_or(|v| v == "1"),
            );
        }
    };
    refresh_notice();
    crate::watch_stream(&info, refresh_notice.clone());

    let busy = Rc::new(Cell::new(false));
    {
        let action = action.clone();
        enable.connect_clicked(move |_| action.activate(Some(&"ON".to_variant())));
    }
    {
        let (id, busy, status) = (id.to_owned(), busy.clone(), status.clone());
        let hint = hint.downgrade();
        on_off::connect(&action, move |action, requested| {
            if busy.replace(true) {
                return;
            }
            action.set_enabled(false);
            if let Some(hint) = hint.upgrade() {
                hint.set_visible(false);
            }
            let (id, busy, action, status) =
                (id.clone(), busy.clone(), action.clone(), status.clone());
            glib::spawn_future_local(async move {
                match gio::spawn_blocking(move || save(&id, requested)).await {
                    Ok(Ok(())) => {
                        on_off::set(&action, requested);
                        crate::clear_message(&status);
                    }
                    Ok(Err(err)) => status.set_text(&format!("{TITLE}: {err}")),
                    Err(_) => status.set_text("Could not save the volume preference."),
                }
                busy.set(false);
            });
        });
    }

    let weak = row.downgrade();
    let id = id.to_owned();
    glib::spawn_future_local(async move {
        let mut count = 0;
        while let Some(row) = weak.upgrade() {
            if row.is_mapped() && !busy.get() {
                let id = id.clone();
                let check = silence.sustained();
                let result = gio::spawn_blocking(move || state(&id, check)).await;
                if let Ok(Ok(current)) = result
                    && row.is_mapped()
                    && !busy.get()
                {
                    on_off::set(&action, current.on);
                    global.set_visible(current.global);
                    action.set_enabled(current.connected && !current.global);
                    count = hint_polls(
                        count,
                        current.duplicating,
                        current.on,
                        current.index,
                        silence.sustained(),
                    );
                } else {
                    action.set_enabled(false);
                    count = 0;
                }
            } else {
                count = 0;
                action.set_enabled(false);
            }
            hint.set_visible(count >= 3);
            if row.is_mapped() {
                refresh_notice();
            }
            drop(row);
            glib::timeout_future(Duration::from_secs(2)).await;
        }
    });
    (row, info)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preferences_are_local_unless_the_shared_file_overrides_them() {
        let a = HashMap::from([(KEY.to_owned(), "1".into())]);
        let b = HashMap::new();
        assert!(profiles::DEVICE_KEYS.contains(&KEY));
        assert!(enabled(&b, &a));
        assert!(!enabled(&b, &b));
        assert!(enabled(&a, &b));
        for value in ["0", "", "invalid"] {
            assert!(!enabled(&HashMap::from([(KEY.into(), value.into())]), &a));
        }
    }

    #[test]
    fn hint_requires_consecutive_silent_zeroes_while_duplicating() {
        let mut count = 0;
        for expected in [1, 2, 3] {
            count = hint_polls(count, true, false, Some(0), true);
            assert_eq!(count, expected);
        }
        assert_eq!(hint_polls(count, false, false, Some(0), true), 0);
        assert_eq!(hint_polls(count, true, true, Some(0), true), 0);
        assert_eq!(hint_polls(count, true, false, Some(0), false), 0);
        assert_eq!(hint_polls(count, true, false, Some(3), true), 0);
        assert_eq!(hint_polls(count, true, false, None, true), 0);
    }
}
