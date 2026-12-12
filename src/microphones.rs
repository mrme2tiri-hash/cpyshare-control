use crate::on_off;
use gtk::prelude::*;
use gtk::{gio, glib};
use std::cell::Cell;
use std::io;
use std::process::Command;
use std::rc::Rc;
use std::time::{Duration, Instant};

fn ctl(args: &[&str]) -> io::Result<String> {
    let output = Command::new("systemctl")
        .args(["--user", "--no-pager"])
        .args(args)
        .output()?;
    if !output.status.success() {
        return Err(io::Error::other(format!(
            "systemctl {}: {}",
            args.join(" "),
            String::from_utf8_lossy(&output.stderr).trim()
        )));
    }
    Ok(String::from_utf8_lossy(&output.stdout).trim().into())
}

fn unit(id: &str) -> io::Result<String> {
    crate::sessions::unit(id)?;
    Ok(format!("cpyshare-mic@{id}.service"))
}

fn active(name: &str) -> io::Result<bool> {
    let state = ctl(&["show", "--property=ActiveState", "--value", name])?;
    Ok(matches!(
        state.as_str(),
        "active" | "activating" | "reloading"
    ))
}

fn running() -> io::Result<Vec<String>> {
    let output = ctl(&[
        "list-units",
        "--plain",
        "--no-legend",
        "--state=active,activating,reloading",
        "cpyshare-mic@*.service",
        "cpyshare-mic.service",
    ])?;
    Ok(output
        .lines()
        .filter_map(|line| {
            let name = line.split_whitespace().next()?;
            if name == "cpyshare-mic.service"
                || (name.starts_with("cpyshare-mic@") && name.ends_with(".service"))
            {
                Some(name.to_string())
            } else {
                None
            }
        })
        .collect())
}

fn description(name: &str) -> String {
    if name == "cpyshare-mic.service" {
        return "Legacy microphone service (device not identified)".into();
    }
    let id = name
        .trim_start_matches("cpyshare-mic@")
        .trim_end_matches(".service");
    crate::profiles::profile_by_id(id)
        .map(|device| format!("{} [{id}]", device.name))
        .unwrap_or_else(|_| id.into())
}

fn pactl(kind: &str) -> io::Result<serde_json::Value> {
    let output = Command::new("pactl")
        .args(["-f", "json", "list", kind])
        .output()?;
    if !output.status.success() {
        return Err(io::Error::other(
            String::from_utf8_lossy(&output.stderr).into_owned(),
        ));
    }
    serde_json::from_slice(&output.stdout).map_err(io::Error::other)
}

fn routed(id: &str) -> io::Result<bool> {
    let sink = format!("cpyshare_mic_sink_{id}");
    let app = format!("cpyshareMic:{sink}");
    let sinks = pactl("sinks")?;
    let streams = pactl("sink-inputs")?;
    let Some(index) = sinks
        .as_array()
        .and_then(|items| items.iter().find(|s| s["name"].as_str() == Some(&sink)))
        .and_then(|s| s["index"].as_u64())
    else {
        return Ok(false);
    };
    Ok(streams.as_array().is_some_and(|items| {
        items.iter().any(|s| {
            s["properties"]["application.name"].as_str() == Some(&app)
                && s["sink"].as_u64() == Some(index)
        })
    }))
}

fn apply(id: &str, enable: bool, replace: &[String]) -> io::Result<()> {
    let target = unit(id)?;
    if !enable {
        ctl(&["stop", &target])?;
        return Ok(());
    }

    crate::profiles::profile_by_id(id)?;
    let already_running = active(&target)?;
    ctl(&["start", &target])?;

    let ready = (|| -> io::Result<()> {
        let deadline = Instant::now() + Duration::from_secs(12);
        loop {
            if routed(id)? {
                return Ok(());
            }
            if Instant::now() >= deadline {
                return Err(io::Error::other(
                    "Microphone routing was not ready within 12 seconds; \
                     check the instance journal.",
                ));
            }
            std::thread::sleep(Duration::from_millis(300));
        }
    })();

    if let Err(error) = ready {
        if !already_running {
            let _ = ctl(&["stop", &target]);
        }
        return Err(error);
    }

    // Only stop the exact conflicts presented to the user.
    for old in replace {
        if old != &target {
            ctl(&["stop", old])?;
        }
    }
    Ok(())
}

pub(crate) fn companion_active(id: &str) -> io::Result<bool> {
    active(&unit(id)?)
}

pub(crate) fn companion_set(id: &str, enable: bool) -> io::Result<()> {
    let target = unit(id)?;
    if enable && running()?.iter().any(|name| name != &target) {
        return Err(io::Error::other(
            "Another microphone is active. Switch devices on the PC.",
        ));
    }
    apply(id, enable, &[])
}

fn finish(
    action: gio::SimpleAction,
    status: gtk::Label,
    busy: Rc<Cell<bool>>,
    id: String,
    enable: bool,
    replace: Vec<String>,
) {
    glib::spawn_future_local(async move {
        let checked_id = id.clone();
        let outcome = gio::spawn_blocking(move || apply(&id, enable, &replace)).await;

        match outcome {
            Ok(Ok(())) => status.set_text(if enable {
                "Selected device microphone is running."
            } else {
                "Selected device microphone stopped."
            }),
            Ok(Err(error)) => status.set_text(&format!(
                "Microphone action failed: {error}\n\
                 Check microphone states before retrying."
            )),
            Err(_) => status.set_text("Microphone task failed unexpectedly."),
        }

        let state = gio::spawn_blocking(move || active(&unit(&checked_id)?)).await;
        if let Ok(Ok(enabled)) = state {
            on_off::set(&action, enabled);
        }
        busy.set(false);
        action.set_enabled(true);
    });
}

pub fn row(status: &gtk::Label) -> gtk::Box {
    let row = gtk::Box::new(gtk::Orientation::Vertical, 6);
    let label = gtk::Label::new(Some("Microphone"));
    let (buttons, action) = on_off::new("Microphone", false);
    action.set_enabled(false);
    let busy = Rc::new(Cell::new(false));
    {
        let status = status.clone();
        let busy = busy.clone();
        let parent = buttons.downgrade();
        on_off::connect(&action, move |action, enable| {
            if busy.get() {
                return;
            }
            let device = match crate::profiles::active_profile() {
                Ok(device) => device,
                Err(error) => {
                    status.set_text(&format!("Cannot read device: {error}"));
                    return;
                }
            };

            busy.set(true);
            action.set_enabled(false);
            let action = action.clone();
            let parent = parent.clone();
            let status = status.clone();
            let busy = busy.clone();

            glib::spawn_future_local(async move {
                let target = match unit(&device.id) {
                    Ok(target) => target,
                    Err(error) => {
                        status.set_text(&error.to_string());
                        busy.set(false);
                        action.set_enabled(true);
                        return;
                    }
                };
                let conflicts = if enable {
                    match gio::spawn_blocking(move || {
                        running().map(|items| {
                            items
                                .into_iter()
                                .filter(|name| name != &target)
                                .collect::<Vec<_>>()
                        })
                    })
                    .await
                    {
                        Ok(Ok(items)) => items,
                        failure => {
                            eprintln!("Cannot check microphone services: {failure:?}");
                            status.set_text("Couldn’t check microphone services. Try again.");
                            busy.set(false);
                            action.set_enabled(true);
                            return;
                        }
                    }
                } else {
                    Vec::new()
                };

                if conflicts.is_empty() {
                    finish(action, status, busy, device.id, enable, vec![]);
                    return;
                }

                let dialog = gtk::Dialog::builder()
                    .title("Switch microphone or run together?")
                    .modal(true)
                    .default_width(460)
                    .build();
                if let Some(parent) = parent
                    .upgrade()
                    .and_then(|buttons| buttons.root())
                    .and_then(|root| root.downcast::<gtk::Window>().ok())
                {
                    dialog.set_transient_for(Some(&parent));
                }
                dialog.add_button("Cancel", gtk::ResponseType::Cancel);
                dialog.add_button("Switch", gtk::ResponseType::Other(1));
                dialog.add_button("Run together", gtk::ResponseType::Other(2));
                dialog.set_default_response(gtk::ResponseType::Cancel);

                let names = conflicts
                    .iter()
                    .map(|name| description(name))
                    .collect::<Vec<_>>()
                    .join("\n");
                let message = gtk::Label::new(Some(&format!(
                    "Microphones already running:\n{names}\n\n\
                     Start microphone for {}?\n\n\
                     Run together keeps those microphones.\n\
                     Switch starts this microphone, verifies routing, then \
                     stops the microphones listed above.\n\
                     Screen mirroring, playback audio and webcams are unchanged.",
                    device.name
                )));
                message.set_wrap(true);
                message.set_xalign(0.0);
                message.set_margin_top(16);
                message.set_margin_bottom(16);
                message.set_margin_start(16);
                message.set_margin_end(16);
                dialog.content_area().append(&message);

                dialog.connect_response(move |dialog, response| {
                    dialog.close();
                    match response {
                        gtk::ResponseType::Other(1) | gtk::ResponseType::Other(2) => {
                            let replace = if response == gtk::ResponseType::Other(1) {
                                conflicts.clone()
                            } else {
                                Vec::new()
                            };
                            finish(
                                action.clone(),
                                status.clone(),
                                busy.clone(),
                                device.id.clone(),
                                true,
                                replace,
                            );
                        }
                        _ => {
                            busy.set(false);
                            action.set_enabled(true);
                            status.set_text("Microphone choice cancelled.");
                        }
                    }
                });
                dialog.present();
            });
        });
    }

    // Refresh on opening and after service changes without firing a capture action.
    let weak = action.downgrade();
    glib::spawn_future_local(async move {
        while let Some(action) = weak.upgrade() {
            if !busy.get() {
                let state = gio::spawn_blocking(|| {
                    let device = crate::profiles::active_profile()?;
                    active(&unit(&device.id)?)
                })
                .await;
                if !busy.get() {
                    if let Ok(Ok(enabled)) = state {
                        on_off::set(&action, enabled);
                        action.set_enabled(true);
                    } else {
                        action.set_enabled(false);
                    }
                }
            }
            drop(action);
            glib::timeout_future(Duration::from_secs(2)).await;
        }
    });
    row.append(&label);
    row.append(&buttons);
    row
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_microphone_unit() {
        assert_eq!(
            unit("sample-device").unwrap(),
            "cpyshare-mic@sample-device.service"
        );
    }

    #[test]
    fn rejects_unsafe_microphone_ids() {
        for id in ["", "../phone", "phone/name", "phone name", "phone\n"] {
            assert!(unit(id).is_err());
        }
    }
}
