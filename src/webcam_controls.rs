use crate::on_off;
use gtk::prelude::*;
use gtk::{gio, glib};
use serde_json::{Value, json};
use std::cell::Cell;
use std::io;
use std::process::Command;
use std::rc::Rc;
use std::sync::Mutex;
use std::time::{Duration, Instant};

// One GUI process: serialize webcam switch actions and settings restarts.
pub(crate) static OPERATIONS: Mutex<()> = Mutex::new(());

pub(crate) fn read_settings(id: &str) -> io::Result<Option<Value>> {
    let path = crate::profiles::directory()?.join("webcams.json");
    let bytes = match std::fs::read(path) {
        Ok(bytes) => bytes,
        Err(error) if error.kind() == io::ErrorKind::NotFound => {
            return Ok(None);
        }
        Err(error) => return Err(error),
    };
    let data: Value = serde_json::from_slice(&bytes).map_err(io::Error::other)?;
    if data["version"].as_u64() != Some(1) {
        return Err(io::Error::other("Unsupported webcam configuration"));
    }
    match data["devices"].get(id) {
        Some(value) if value.is_object() => Ok(Some(value.clone())),
        Some(_) => Err(io::Error::other("Invalid webcam settings")),
        None => Ok(None),
    }
}

pub(crate) fn settings(id: &str) -> io::Result<Value> {
    match read_settings(id)? {
        Some(current) => Ok(current),
        None => crate::webcam_outputs::prepare_settings(id),
    }
}

fn service(id: &str) -> io::Result<String> {
    crate::sessions::unit(id)?;
    Ok(format!("cpyshare-webcam@{id}.service"))
}

fn active(id: &str) -> io::Result<bool> {
    let output = Command::new("systemctl")
        .args([
            "--user",
            "--no-pager",
            "show",
            "--property=ActiveState",
            "--value",
            &service(id)?,
        ])
        .output()?;
    if !output.status.success() {
        return Err(io::Error::other(
            String::from_utf8_lossy(&output.stderr).into_owned(),
        ));
    }
    Ok(String::from_utf8_lossy(&output.stdout).trim() == "active")
}

pub(crate) fn save(id: &str, patch: &Value) -> io::Result<()> {
    let _operation = OPERATIONS
        .lock()
        .map_err(|_| io::Error::other("Webcam operation lock is poisoned"))?;
    let helper = std::path::PathBuf::from(
        std::env::var_os("HOME").ok_or_else(|| io::Error::other("HOME is missing"))?,
    )
    .join(".local/bin/cpyshare-webcam-settings");
    let output = Command::new(helper)
        .args(["set", id, &patch.to_string()])
        .output()?;
    if !output.status.success() {
        return Err(io::Error::other(
            String::from_utf8_lossy(&output.stderr).into_owned(),
        ));
    }
    if active(id)? {
        let deadline = Instant::now() + Duration::from_secs(12);
        loop {
            if crate::webcams::routed(id)? {
                break;
            }
            if Instant::now() >= deadline {
                return Err(io::Error::other(
                    "Settings saved, but webcam frames are not ready; check the instance journal",
                ));
            }
            std::thread::sleep(Duration::from_millis(300));
        }
    }
    Ok(())
}

pub(crate) fn orientation(rotation: u32, mirror: bool, flip: bool) -> String {
    // Exchange the two UI actions at every angle, as requested.
    match (mirror, flip) {
        (false, false) => format!("{rotation}"),
        (true, false) => format!("flip{}", (rotation + 180) % 360),
        (false, true) => format!("flip{rotation}"),
        (true, true) => format!("{}", (rotation + 180) % 360),
    }
}

pub(crate) fn initial_transform(value: &Value) -> (u32, bool, bool) {
    if let (Some(rotation), Some(mirror), Some(flip)) = (
        value["ui_rotation"].as_u64(),
        value["ui_mirror"].as_bool(),
        value["ui_flip"].as_bool(),
    ) {
        if [0, 90, 180, 270].contains(&rotation)
            && value["orientation"].as_str()
                == Some(orientation(rotation as u32, mirror, flip).as_str())
        {
            return (rotation as u32, mirror, flip);
        }
    }
    let raw = value["orientation"].as_str().unwrap_or("0");
    let reflected = raw.starts_with("flip");
    let angle = raw.trim_start_matches("flip").parse::<u32>().unwrap_or(0);
    (
        if [0, 90, 180, 270].contains(&angle) {
            angle
        } else {
            0
        },
        false,
        reflected,
    )
}

fn preview_label(value: &Value) -> String {
    if value["preview"].as_bool() != Some(true) {
        return "Preview for 20 seconds".into();
    }
    let Some(deadline) = value["preview_deadline_ms"].as_u64() else {
        return "Stop preview (starting...)".into();
    };
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64;
    let seconds = deadline.saturating_sub(now).saturating_add(999) / 1000;
    if seconds == 0 {
        "Stop preview (closing...)".into()
    } else {
        format!("Stop preview ({}s)", seconds.min(20))
    }
}

#[derive(Clone)]
struct Ui {
    id: String,
    name: crate::dashboard::DisplayName,
    root: glib::WeakRef<gtk::Box>,
    status: glib::WeakRef<gtk::Label>,
    busy: Rc<Cell<bool>>,
}

impl Ui {
    fn submit(&self, patch: Value) {
        self.submit_then(patch, || {});
    }

    fn submit_then(&self, patch: Value, on_success: impl FnOnce() + 'static) {
        if self.busy.replace(true) {
            return;
        }
        if let Some(root) = self.root.upgrade() {
            root.set_sensitive(false);
        }
        if let Some(status) = self.status.upgrade() {
            status.set_text(&format!(
                "Applying webcam settings for {}...",
                self.name.borrow()
            ));
        }
        let ui = self.clone();
        let id = ui.id.clone();
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || save(&id, &patch)).await;
            let message = match result {
                Ok(Ok(())) => {
                    on_success();
                    format!("Webcam settings applied to {}.", ui.name.borrow())
                }
                Ok(Err(error)) => format!("Webcam settings for {}: {error}", ui.name.borrow()),
                Err(_) => "Webcam settings task failed unexpectedly.".into(),
            };
            if let Some(status) = ui.status.upgrade() {
                status.set_text(&message);
            }
            if let Some(root) = ui.root.upgrade() {
                root.set_sensitive(true);
            }
            ui.busy.set(false);
        });
    }
}

pub fn controls(status: &gtk::Label, name: crate::dashboard::DisplayName) -> gtk::Box {
    let root = gtk::Box::new(gtk::Orientation::Vertical, 8);
    let device = match crate::profiles::active_profile() {
        Ok(device) => device,
        Err(error) => {
            root.append(&gtk::Label::new(Some(&format!(
                "No webcam device: {error}"
            ))));
            return root;
        }
    };
    let current = match settings(&device.id) {
        Ok(current) => current,
        Err(error) => {
            root.append(&gtk::Label::new(Some(&error.to_string())));
            return root;
        }
    };
    let heading = gtk::Label::new(Some("Webcam controls"));
    heading.set_xalign(0.0);
    root.append(&heading);
    let ui = Ui {
        id: device.id,
        name,
        root: root.downgrade(),
        status: status.downgrade(),
        busy: Rc::new(Cell::new(false)),
    };

    let facing_row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let label = gtk::Label::new(Some("Camera facing"));
    label.set_hexpand(true);
    label.set_xalign(0.0);
    let facing = gtk::DropDown::from_strings(&["Front", "Back"]);
    facing.set_selected(if current["facing"].as_str() == Some("back") {
        1
    } else {
        0
    });
    let syncing = Rc::new(Cell::new(false));
    facing.connect_selected_notify({
        let syncing = syncing.clone();
        let ui = ui.clone();
        move |dropdown| {
            if syncing.get() {
                return;
            }
            ui.submit(json!({
                "facing": if dropdown.selected() == 1 { "back" } else { "front" },
                "camera_id": "",
            }))
        }
    });
    facing_row.append(&label);
    facing_row.append(&facing);
    root.append(&facing_row);

    let rotation = gtk::DropDown::from_strings(&["0°", "90°", "180°", "270°"]);
    let (angle, mirrored, flipped) = initial_transform(&current);
    rotation.set_selected(angle / 90);
    let (mirror_buttons, mirror) = on_off::new("Mirror left/right", mirrored);
    let (flip_buttons, flip) = on_off::new("Flip top/bottom", flipped);

    let transform = {
        let ui = ui.clone();
        let rotation = rotation.downgrade();
        let mirror = mirror.downgrade();
        let flip = flip.downgrade();
        move |new_mirror: Option<bool>, new_flip: Option<bool>| {
            if let (Some(rotation), Some(mirror), Some(flip)) =
                (rotation.upgrade(), mirror.upgrade(), flip.upgrade())
            {
                let angle = rotation.selected().min(3) * 90;
                let mirrored = new_mirror.unwrap_or_else(|| on_off::active(&mirror));
                let flipped = new_flip.unwrap_or_else(|| on_off::active(&flip));
                ui.submit_then(
                    json!({
                        "orientation": orientation(angle, mirrored, flipped),
                        "ui_rotation": angle, "ui_mirror": mirrored, "ui_flip": flipped,
                    }),
                    move || {
                        on_off::set(&mirror, mirrored);
                        on_off::set(&flip, flipped);
                    },
                );
            }
        }
    };
    rotation.connect_selected_notify({
        let action = transform.clone();
        let syncing = syncing.clone();
        move |_| {
            if !syncing.get() {
                action(None, None)
            }
        }
    });
    on_off::connect(&mirror, {
        let action = transform.clone();
        move |_, enabled| action(Some(enabled), None)
    });
    on_off::connect(&flip, move |_, enabled| transform(None, Some(enabled)));
    root.append(&crate::control_row("Rotation", &rotation));
    root.append(&crate::control_row("Mirror left/right", &mirror_buttons));
    root.append(&crate::control_row("Flip top/bottom", &flip_buttons));

    let preview = gtk::Button::with_label(&preview_label(&current));
    crate::appearance::session_action(&preview, current["preview"] == true);
    preview.set_tooltip_text(Some(
        "Start this webcam first. Preview expiry stays pinned to this device, even if the GUI closes."
    ));
    preview.connect_clicked({
        let ui = ui.clone();
        move |_| match settings(&ui.id) {
            Ok(current) => ui.submit(json!({
                "preview": current["preview"].as_bool() != Some(true),
            })),
            Err(error) => {
                if let Some(status) = ui.status.upgrade() {
                    status.set_text(&format!("Cannot read preview settings: {error}"));
                }
            }
        }
    });
    root.append(&preview);
    {
        let weak_root = root.downgrade();
        let weak_button = preview.downgrade();
        let id = ui.id.clone();
        glib::timeout_add_local(Duration::from_millis(200), move || {
            if weak_root.upgrade().is_none() {
                return glib::ControlFlow::Break;
            }
            if let (Some(button), Ok(current)) = (weak_button.upgrade(), settings(&id)) {
                button.set_label(&preview_label(&current));
                crate::appearance::session_action(&button, current["preview"] == true);
                if !ui.busy.get() {
                    let (angle, mirrored, flipped) = initial_transform(&current);
                    syncing.set(true);
                    facing.set_selected(if current["facing"] == "back" { 1 } else { 0 });
                    rotation.set_selected(angle / 90);
                    if on_off::active(&mirror) != mirrored {
                        on_off::set(&mirror, mirrored);
                    }
                    if on_off::active(&flip) != flipped {
                        on_off::set(&flip, flipped);
                    }
                    syncing.set(false);
                }
            }
            glib::ControlFlow::Continue
        });
    }
    root
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn button_actions_are_swapped_at_every_rotation() {
        for angle in [0, 90, 180, 270] {
            assert_eq!(orientation(angle, false, false), angle.to_string());
            assert_eq!(
                orientation(angle, true, false),
                format!("flip{}", (angle + 180) % 360)
            );
            assert_eq!(orientation(angle, false, true), format!("flip{angle}"));
            assert_eq!(
                orientation(angle, true, true),
                ((angle + 180) % 360).to_string()
            );
        }
    }
    #[test]
    fn migrated_flags_preserve_existing_capture_orientation() {
        let value = json!({"orientation":"flip90", "ui_rotation":270,
                          "ui_mirror":true, "ui_flip":false});
        assert_eq!(initial_transform(&value), (270, true, false));
        assert_eq!(orientation(270, true, false), "flip90");
        assert_eq!(
            initial_transform(&json!({"orientation":"0"})),
            (0, false, false)
        );
        assert_eq!(
            initial_transform(&json!({"orientation":"flip90"})),
            (90, false, true)
        );
    }
    #[test]
    fn preview_labels_handle_off_starting_and_expiry() {
        assert_eq!(
            preview_label(&json!({"preview":false})),
            "Preview for 20 seconds"
        );
        assert_eq!(
            preview_label(&json!({"preview":true})),
            "Stop preview (starting...)"
        );
        assert_eq!(
            preview_label(&json!({"preview":true,"preview_deadline_ms":0})),
            "Stop preview (closing...)"
        );
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_millis() as u64;
        assert_eq!(
            preview_label(&json!({"preview":true,"preview_deadline_ms":now+20_000})),
            "Stop preview (20s)"
        );
    }
}
