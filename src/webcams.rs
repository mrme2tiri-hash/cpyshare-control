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
    Ok(format!("cpyshare-webcam@{id}.service"))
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
        "cpyshare-webcam@*.service",
        "cpyshare-webcam.service",
    ])?;
    Ok(output
        .lines()
        .filter_map(|line| {
            let name = line.split_whitespace().next()?;
            if name == "cpyshare-webcam.service"
                || (name.starts_with("cpyshare-webcam@") && name.ends_with(".service"))
            {
                Some(name.to_string())
            } else {
                None
            }
        })
        .collect())
}

fn description(name: &str) -> String {
    if name == "cpyshare-webcam.service" {
        return "Legacy webcam service (device not identified)".into();
    }
    let id = name
        .trim_start_matches("cpyshare-webcam@")
        .trim_end_matches(".service");
    crate::profiles::profile_by_id(id)
        .map(|device| format!("{} [{id}]", device.name))
        .unwrap_or_else(|_| id.into())
}

pub(crate) fn routed(id: &str) -> io::Result<bool> {
    let record = crate::webcam_outputs::resolve(id)?;
    let sink = record["identity"]["node"]
        .as_str()
        .ok_or_else(|| io::Error::other("Runtime webcam output is missing"))?;

    let state = ctl(&["show", "--property=ActiveState", "--value", &unit(id)?])?;
    if state != "active" {
        return Ok(false);
    }

    let output = Command::new("timeout")
        .args([
            "--signal=TERM",
            "--kill-after=1s",
            "3s",
            "v4l2-ctl",
            "--device",
            sink,
            "--stream-mmap=2",
            "--stream-count=2",
            "--stream-to=/dev/null",
            "--stream-poll",
        ])
        .output()?;

    if output.status.success() {
        return Ok(true);
    }
    if output.status.code() == Some(124) {
        return Ok(false);
    }
    // Startup may briefly precede capture capability becoming available.
    eprintln!(
        "Webcam readiness for {id}: {}",
        String::from_utf8_lossy(&output.stderr).trim()
    );
    Ok(false)
}

fn apply(id: &str, enable: bool, replace: &[String], provision: bool) -> io::Result<()> {
    let _operation = crate::webcam_controls::OPERATIONS
        .lock()
        .map_err(|_| io::Error::other("Webcam operation lock is poisoned"))?;
    let target = unit(id)?;
    if !enable {
        ctl(&["stop", &target])?;
        return Ok(());
    }

    crate::profiles::profile_by_id(id)?;
    let already_running = active(&target)?;
    if provision {
        crate::webcam_outputs::ensure(id)?;
    } else {
        // Provisioning needs local desktop authorization. A paired tablet
        // may only use its existing, correctly labelled output.
        let expected = format!("{} Webcam", crate::profiles::profile_by_id(id)?.name);
        if !crate::webcam_outputs::resolve(id)
            .is_ok_and(|record| record["label"].as_str() == Some(expected.as_str()))
        {
            return Err(io::Error::other(
                "Set up this webcam once in cpyshare control on the PC.",
            ));
        }
    }
    ctl(&["start", &target])?;

    let ready = (|| -> io::Result<()> {
        let deadline = Instant::now() + Duration::from_secs(12);
        loop {
            if routed(id)? {
                return Ok(());
            }
            if Instant::now() >= deadline {
                return Err(io::Error::other(
                    "Webcam frames were not ready within 12 seconds; \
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
            "Another webcam is active. Switch devices on the PC.",
        ));
    }
    apply(id, enable, &[], false)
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
        let outcome = gio::spawn_blocking(move || apply(&id, enable, &replace, true)).await;

        match outcome {
            Ok(Ok(())) => status.set_text(if enable {
                "Selected device webcam is running."
            } else {
                "Selected device webcam stopped."
            }),
            Ok(Err(error)) => status.set_text(&format!(
                "Webcam action failed: {error}\n\
                 Check webcam states before retrying."
            )),
            Err(_) => status.set_text("Webcam task failed unexpectedly."),
        }

        let state = gio::spawn_blocking(move || active(&unit(&checked_id)?)).await;
        if let Ok(Ok(enabled)) = state {
            on_off::set(&action, enabled);
        }
        busy.set(false);
        action.set_enabled(true);
    });
}

const SETUP: &str = "curl -qfsSL --proto '=https' --proto-redir '=https' https://raw.githubusercontent.com/mrme2tiri-hash/cpyshare-control/master/install-online.sh -o install-online.sh && bash install-online.sh mrme2tiri-hash/cpyshare-control --curl --with-webcam";

fn setup_help(helper: bool, tool: bool, module: bool) -> Option<(&'static str, &'static str)> {
    if !helper || !tool {
        Some((
            "Webcam support needs a one-time installation on this PC. Close cpyshare control, then run this command in a terminal as your normal user. Review the administrator prompt for the system webcam helper. Reopen the app when it finishes.",
            SETUP,
        ))
    } else if !module {
        Some((
            "The virtual camera driver is unavailable. Load it in a terminal and retry. If the module is missing on Zorin or Ubuntu, install v4l2loopback-dkms and the headers for your running kernel first.",
            "sudo modprobe v4l2loopback",
        ))
    } else {
        None
    }
}

fn show_setup(buttons: &gtk::Box, explanation: &str, command: &'static str) {
    let dialog = gtk::Dialog::builder()
        .title("Set up webcam")
        .modal(true)
        .default_width(420)
        .build();
    if let Some(window) = buttons
        .root()
        .and_then(|root| root.downcast::<gtk::Window>().ok())
    {
        dialog.set_transient_for(Some(&window));
    }
    let body = gtk::Box::new(gtk::Orientation::Vertical, 12);
    body.set_margin_start(18);
    body.set_margin_end(18);
    body.set_margin_top(16);
    body.set_margin_bottom(16);
    for text in [explanation, command] {
        let line = gtk::Label::builder()
            .label(text)
            .wrap(true)
            .wrap_mode(gtk::pango::WrapMode::WordChar)
            .xalign(0.)
            .selectable(true)
            .build();
        body.append(&line);
    }
    dialog.content_area().append(&body);
    dialog.add_button("Close", gtk::ResponseType::Close);
    dialog.add_button("Copy command", gtk::ResponseType::Accept);
    dialog.connect_response(move |dialog, response| {
        if response == gtk::ResponseType::Accept {
            dialog.clipboard().set_text(command);
        }
        dialog.close();
    });
    dialog.present();
}

#[test]
fn setup_distinguishes_optional_tools_and_driver() {
    for flags in [
        (false, true, true),
        (false, false, false),
        (true, false, true),
    ] {
        assert!(
            setup_help(flags.0, flags.1, flags.2)
                .unwrap()
                .1
                .ends_with("--with-webcam")
        );
    }
    assert_eq!(
        setup_help(true, true, false).unwrap().1,
        "sudo modprobe v4l2loopback"
    );
    assert!(setup_help(true, true, true).is_none());
}

pub fn row(status: &gtk::Label) -> gtk::Box {
    let row = gtk::Box::new(gtk::Orientation::Vertical, 6);
    let label = gtk::Label::new(Some("Webcam"));
    let (buttons, action) = on_off::new("Webcam", false);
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

            if enable
                && let Some((message, command)) = setup_help(
                    crate::webcam_outputs::allocator().is_some(),
                    std::path::Path::new("/usr/bin/v4l2loopback-ctl").is_file(),
                    std::path::Path::new("/dev/v4l2loopback").exists(),
                )
                && let Some(buttons) = parent.upgrade()
            {
                show_setup(&buttons, message, command);
                return;
            }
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
                            eprintln!("Cannot check webcam services: {failure:?}");
                            status.set_text("Couldn’t check webcam services. Try again.");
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
                    .title("Switch webcam or run together?")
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
                    "Webcams already running:\n{names}\n\n\
                     Start webcam for {}?\n\n\
                     Run together keeps those webcams.\n\
                     Switch starts this webcam, verifies camera frames, then \
                     stops the webcams listed above.\n\
                     Screen mirroring, playback audio and microphones are unchanged.",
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
                            status.set_text("Webcam choice cancelled.");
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
    fn builds_webcam_unit() {
        assert_eq!(
            unit("sample-device").unwrap(),
            "cpyshare-webcam@sample-device.service"
        );
    }

    #[test]
    fn rejects_unsafe_webcam_ids() {
        for id in ["", "../phone", "phone/name", "phone name", "phone\n"] {
            assert!(unit(id).is_err());
        }
    }
}
