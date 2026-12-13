//! One opt-in user service per profile. The normal mirror supervisor owns
//! streaming, wireless fallback and window settings after a USB arrival.
use crate::{external, on_off, profiles, sessions};
use gtk::{gio, glib, prelude::*};
use std::{io, process::Command, thread, time::Duration};

fn unit(id: &str) -> io::Result<String> {
    sessions::unit(id)?; // validate the instance before passing it to systemctl
    Ok(format!("cpyshare-usb@{id}.service"))
}

fn enabled(id: &str) -> io::Result<bool> {
    let output = Command::new("systemctl")
        .args(["--user", "is-enabled", &unit(id)?])
        .output()?;
    match String::from_utf8_lossy(&output.stdout).trim() {
        "enabled" | "enabled-runtime" => Ok(true),
        "disabled" => Ok(false),
        _ => Err(io::Error::other(
            "Cannot check USB startup. Run ./install.sh to update the user services.",
        )),
    }
}

fn configure(id: &str, on: bool) -> io::Result<()> {
    if on {
        let device = profiles::profile_by_id(id)?;
        if !["USB", "COMPANION_ID"]
            .iter()
            .any(|key| device.settings.get(*key).is_some_and(|v| !v.is_empty()))
        {
            return Err(io::Error::other(
                "Pair the companion or save a USB serial first so this device can be identified without Wi-Fi.",
            ));
        }
    }
    let verb = if on { "enable" } else { "disable" };
    sessions::systemctl(&[verb, "--now", &unit(id)?])?;
    Ok(())
}

pub fn forget(id: &str) -> io::Result<()> {
    // Older installations can lack this template.
    let name = unit(id)?;
    if sessions::systemctl(&["show", "--property=LoadState", "--value", &name])? != "not-found" {
        configure(id, false)?;
    }
    Ok(())
}

#[derive(Default)]
struct Attachment {
    handled: Option<String>,
    missing: u8,
}

impl Attachment {
    fn needs_check(&mut self, list: &str) -> bool {
        let mut candidate = false;
        for line in list.lines() {
            let mut fields = line.split_whitespace();
            let (Some(serial), Some(state)) = (fields.next(), fields.next()) else {
                continue;
            };
            if Some(serial) == self.handled.as_deref() {
                // ADB may briefly mark the cable offline while enabling TCP.
                self.missing = 0;
                return false;
            }
            if state == "device"
                && !serial.contains(':')
                && !serial.contains("_adb-tls-")
                && !serial.starts_with("emulator-")
            {
                candidate = true;
            }
        }
        if self.handled.is_some() {
            self.missing += 1;
            if self.missing < 2 {
                return false;
            }
            self.handled = None;
            self.missing = 0;
        }
        candidate
    }
}

fn listing() -> Option<String> {
    let out = Command::new("timeout")
        .args(["--kill-after=1s", "4s"])
        .arg(crate::adb_path())
        .arg("devices")
        .output()
        .ok()?;
    let list = String::from_utf8_lossy(&out.stdout);
    (out.status.success() && list.contains("List of devices attached")).then(|| list.into_owned())
}

fn arrival(id: &str, state: &mut Attachment) -> io::Result<()> {
    // Never infer identity from the number of connected devices. Reuse the
    // same authorized cable and companion digest checks as the dashboard.
    let live = external::scan(id)?;
    if live.usb.is_empty() {
        return Ok(());
    }
    let env = crate::engine::session_env(&profiles::profile_by_id(id)?);
    if env.is_empty() {
        return Ok(());
    }
    let off = |key| env.get(key).is_some_and(|v| v == "0");
    if !live.video() && !sessions::is_running(id)? && !(off("ENABLE_VIDEO") && off("ENABLE_AUDIO"))
    {
        sessions::start(id)?;
        println!("USB connected. Started the saved session.");
    }
    // Consume this attachment even when another launcher got there first,
    // or when both streams are off. Stop must never become an auto-restart.
    state.handled = Some(live.usb);
    Ok(())
}

pub fn watch(id: &str) -> io::Result<()> {
    unit(id)?;
    let mut state = Attachment::default();
    loop {
        if let Some(list) = listing()
            && state.needs_check(&list)
            && let Err(error) = arrival(id, &mut state)
        {
            eprintln!("USB startup: {error}");
            thread::sleep(Duration::from_secs(4));
        }
        thread::sleep(Duration::from_secs(1));
    }
}

pub fn controls(id: &str) -> gtk::Box {
    let area = gtk::Box::new(gtk::Orientation::Vertical, 6);
    let (buttons, action) = on_off::new("Start on USB", false);
    let info = gtk::Label::builder().xalign(0.).wrap(true).label(
        "Start this device when you plug it in or sign in with USB connected. Stop waits for the next plug-in.").build();
    area.append(&crate::control_row("Start on USB", &buttons));
    area.append(&info);
    action.set_enabled(false);
    let (profile, initial, note) = (id.to_owned(), action.clone(), info.clone());
    glib::spawn_future_local(async move {
        match gio::spawn_blocking(move || enabled(&profile)).await {
            Ok(Ok(on)) => {
                on_off::set(&initial, on);
                initial.set_enabled(true);
            }
            Ok(Err(e)) => note.set_text(&e.to_string()),
            Err(_) => note.set_text("Could not check USB startup."),
        }
    });
    let id = id.to_owned();
    on_off::connect(&action, move |action, on| {
        let (id, action, info) = (id.clone(), action.clone(), info.clone());
        action.set_enabled(false);
        glib::spawn_future_local(async move {
            match gio::spawn_blocking(move || configure(&id, on)).await {
                Ok(Ok(())) => {
                    on_off::set(&action, on);
                    info.set_text(if on {
                        "USB startup is on, even with the panel closed. Stop waits for the next plug-in."
                    } else {
                        "USB startup is off. Current sessions are unchanged."
                    });
                }
                Ok(Err(e)) => info.set_text(&e.to_string()),
                Err(_) => info.set_text("Could not change USB startup."),
            }
            action.set_enabled(true);
        });
    });
    area
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn one_start_per_attachment() {
        let mut state = Attachment::default();
        assert!(!state.needs_check(
            "demo unauthorized\n192.0.2.1:5555 device\nadb-abc._adb-tls-connect._tcp device"
        ));
        assert!(state.needs_check("demo device"));
        state.handled = Some("demo".into());
        assert!(!state.needs_check("demo device\nother device"));
        assert!(!state.needs_check(""));
        assert!(!state.needs_check("demo offline"));
        assert!(!state.needs_check("demo device"));
        assert!(!state.needs_check("other device"));
        assert!(state.needs_check("other device"));
        assert!(state.needs_check("demo device"));
    }
    #[test]
    fn watch_is_scoped_to_one_valid_profile() {
        assert_eq!(unit("demo-1").unwrap(), "cpyshare-usb@demo-1.service");
        assert!(unit("../wrong").is_err());
    }
}
