use crate::profiles;
use std::{collections::HashMap, io, process::Command};
pub type Options = HashMap<String, bool>;
pub fn scan(id: &str, stop: bool) -> io::Result<Options> {
    let device = profiles::profile_by_id(id)?;
    let mut targets = Vec::new();
    for key in [
        "USB",
        "WIFI",
        "WIRELESS_ADDR",
        "LAST_WIFI",
        "LAST_CONNECT",
        "LEGACY_ADDR",
    ] {
        if let Some(serial) = device.settings.get(key).filter(|v| !v.is_empty()) {
            targets.push(serial.clone());
        }
    }
    let out = Command::new("python3")
        .args([
            "-I",
            "-c",
            include_str!("external.py"),
            if stop { "stop" } else { "status" },
        ])
        .args(targets)
        .output()?;
    if !out.status.success() {
        return Err(io::Error::other("Could not check external mirror clients."));
    }
    Ok(serde_json::from_slice(&out.stdout)?)
}
pub fn stop(id: &str) -> io::Result<()> {
    let services = crate::sessions::stop_streams(id);
    scan(id, true)?;
    services
}

pub fn display(id: &str) -> io::Result<(crate::sessions::DisplayState, Options)> {
    let mut state = crate::sessions::display_state(id)?;
    let options = scan(id, false)?;
    if !options.is_empty() {
        state.running = true;
        state.summary = if options.get("video") == Some(&true) {
            "External mirror · Stop to change options"
        } else {
            "External audio active"
        }
        .into();
    }
    Ok((state, options))
}

// Reflect live options without rewriting saved preferences for the next launch.
use gtk::{gio, glib, prelude::*};
struct Binding {
    id: String,
    action: glib::WeakRef<gio::SimpleAction>,
    key: &'static str,
    saved: Box<dyn Fn() -> bool>,
    overridden: bool,
}
thread_local! {
 static SCREEN: std::cell::RefCell<Option<(String,bool)>>=const{std::cell::RefCell::new(None)};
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
pub fn screen(id: &str) -> Option<bool> {
    SCREEN.with_borrow(|value| {
        value
            .as_ref()
            .filter(|(selected, _)| selected == id)
            .map(|(_, on)| *on)
    })
}
pub fn refresh(id: &str, options: &Options) {
    SCREEN.set(options.get("screen").map(|v| (id.into(), *v)));
    CONTROLS.with_borrow_mut(|list| {
        list.retain_mut(|binding| {
            let Some(action) = binding.action.upgrade() else {
                return false;
            };
            if binding.id == id {
                if let Some(value) = options.get(binding.key) {
                    binding.overridden = true;
                    action.set_enabled(false);
                    crate::on_off::set(&action, *value);
                } else if binding.overridden {
                    binding.overridden = false;
                    crate::on_off::set(&action, (binding.saved)());
                    action.set_enabled(true);
                }
            }
            true
        })
    });
}
