use crate::on_off;
use gtk::prelude::*;
use gtk::{gio, glib};
use std::cell::{Cell, RefCell};
use std::io;
use std::rc::Rc;

const KEY: &str = "DEVICE_SCREEN_ON";

struct Snapshot {
    id: String,
    name: String,
    on: bool,
    connected: bool,
}

fn matching_serial<'a>(device: &'a crate::profiles::DeviceProfile, list: &str) -> Option<&'a str> {
    [
        "USB",
        "LAST_WIFI",
        "WIFI",
        "WIRELESS_ADDR",
        "LAST_CONNECT",
        "LEGACY_ADDR",
    ]
    .iter()
    .filter_map(|key| device.settings.get(*key).map(String::as_str))
    .find(|serial| {
        !serial.is_empty()
            && list.lines().skip(1).any(|line| {
                let mut fields = line.split_whitespace();
                fields.next() == Some(*serial) && fields.next() == Some("device")
            })
    })
}

pub(crate) fn connected_serial(
    device: &crate::profiles::DeviceProfile,
) -> io::Result<Option<String>> {
    let output = std::process::Command::new("/usr/bin/timeout")
        .args(["--kill-after=1s", "3s"])
        .arg(crate::adb_path())
        .arg("devices")
        .output()?;
    if !output.status.success() {
        return Err(io::Error::other("Cannot read connected ADB devices"));
    }
    let list = String::from_utf8_lossy(&output.stdout);
    let saved = matching_serial(device, &list);
    if device.settings.get("USB").is_none_or(String::is_empty)
        && list.lines().skip(1).any(|line| {
            let mut fields = line.split_whitespace();
            fields
                .next()
                .is_some_and(|s| !s.contains(':') && !s.contains("_adb-tls-"))
                && fields.next() == Some("device")
        })
    {
        let usb = crate::external::scan(&device.id)?.usb;
        if !usb.is_empty() {
            return Ok(Some(usb));
        }
    }
    Ok(saved.map(str::to_owned))
}

fn snapshot() -> io::Result<Snapshot> {
    let device = crate::profiles::active_profile()?;
    let connected = connected_serial(&device)?.is_some();
    Ok(Snapshot {
        id: device.id,
        name: device.name,
        on: device
            .settings
            .get(KEY)
            .map(|value| value == "1")
            .unwrap_or(false),
        connected,
    })
}

pub fn row(status: &gtk::Label) -> gtk::Box {
    let (buttons, action) =
        on_off::new("Device screen", crate::env_get(KEY).as_deref() == Some("1"));
    action.set_enabled(false);
    buttons.set_tooltip_text(Some(
        "Change the panel during mirroring and save it for the next session.",
    ));
    let busy = Rc::new(Cell::new(false));
    let polling = Rc::new(Cell::new(false));
    let target = Rc::new(RefCell::new(None::<String>));

    {
        let busy = busy.clone();
        let target = target.clone();
        let status = status.clone();
        on_off::connect(&action, move |action, requested| {
            let Some(expected_id) = target.borrow().clone() else {
                return;
            };
            if busy.replace(true) {
                return;
            }
            action.set_enabled(false);
            let (action, status, busy) = (action.clone(), status.clone(), busy.clone());
            glib::spawn_future_local(async move {
                let outcome = gio::spawn_blocking(move || -> io::Result<String> {
                    let current = snapshot()?;
                    if current.id != expected_id {
                        return Err(io::Error::other("Selected device changed. Try again."));
                    }
                    if !current.connected {
                        return Err(io::Error::other("Selected device is disconnected."));
                    }
                    if crate::sessions::is_running(&expected_id)? && crate::env_get("ENABLE_VIDEO").as_deref() != Some("0") {
                        crate::companion::live(&expected_id, if requested { "screen.on" } else { "screen.off" })?;
                    }
                    crate::profiles::update_device_settings(
                        &expected_id,
                        &[(KEY, if requested { "1" } else { "0" })],
                    )?;
                    Ok(current.name)
                })
                .await;
                match outcome {
                    Ok(Ok(name)) => {
                        on_off::set(&action, requested);
                        status.set_text(&format!(
                            "Device screen {} saved for {name}.",
                            if requested { "ON" } else { "OFF" }
                        ));
                    }
                    Ok(Err(error)) => status.set_text(&format!("Device screen: {error}")),
                    Err(_) => status.set_text("Device screen preference task failed"),
                }
                // The next poll verifies the selected device before enabling input.
                busy.set(false);
            });
        });
    }
    {
        let weak = action.downgrade();
        glib::timeout_add_local(std::time::Duration::from_millis(1500), move || {
            let Some(action) = weak.upgrade() else {
                return glib::ControlFlow::Break;
            };
            if busy.get() || polling.replace(true) {
                return glib::ControlFlow::Continue;
            }
            let (busy, polling, target) = (busy.clone(), polling.clone(), target.clone());
            glib::spawn_future_local(async move {
                let outcome = gio::spawn_blocking(|| {
                    let mut state = snapshot()?;
                    if state.connected && crate::sessions::is_running(&state.id).unwrap_or(false)
                        && let Ok(info) = crate::companion::live(&state.id, "panel")
                        && let Some(actual) = info["screen"].as_bool()
                    {
                        state.on = actual;
                    }
                    Ok::<_, io::Error>(state)
                }).await;
                if !busy.get() {
                    match outcome {
                        Ok(Ok(state)) => {
                            let live = crate::external::current(&state.id)
                                .and_then(|s| s.options.get("screen").copied());
                            on_off::set(&action, live.unwrap_or(state.on));
                            target.replace(Some(state.id));
                            action.set_enabled(state.connected);
                        }
                        _ => {
                            target.replace(None);
                            action.set_enabled(false);
                        }
                    }
                }
                polling.set(false);
            });
            glib::ControlFlow::Continue
        });
    }
    crate::control_row("Device screen", &buttons)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn use_only_authorized_profile_transports_and_prefer_usb() {
        let profile = crate::profiles::DeviceProfile {
            id: "demo".into(),
            name: "Demo".into(),
            settings: [
                ("USB".into(), "cable".into()),
                ("LAST_WIFI".into(), "wifi".into()),
            ]
            .into(),
        };
        let list = "List of devices attached\nother device\nwifi device\ncable device\n";
        assert_eq!(matching_serial(&profile, list), Some("cable"));
        let wireless = list.replace("cable device", "cable unauthorized");
        assert_eq!(matching_serial(&profile, &wireless), Some("wifi"));
        assert_eq!(
            matching_serial(&profile, &wireless.replace("wifi device", "wifi offline")),
            None
        );
    }
}
