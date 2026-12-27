//! Optional, local-only setup. No command, device name or path comes from ADB.
use gtk::{gio, glib, prelude::*};
use serde::Deserialize;
use std::cell::Cell;
use std::io::Write;
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::process::{Command, Stdio};
use std::rc::Rc;

#[derive(Deserialize)]
struct Plan {
    mode: String,
    helper: bool,
    load: bool,
    packages: Vec<String>,
}

impl Plan {
    fn summary(&self) -> String {
        let mut lines = Vec::new();
        if !self.packages.is_empty() {
            lines.push(format!(
                "Install system packages and dependencies: {}",
                self.packages.join(", ")
            ));
        }
        if self.load {
            lines.push("Load the v4l2loopback kernel driver".into());
            if matches!(self.mode.as_str(), "static" | "missing") {
                lines.push("On older drivers, reserve one camera for the selected device until reboot. The paired companion can use it after approval.".into());
            }
        }
        if self.helper {
            lines.push("Install the system webcam helper and its Polkit policy".into())
        }
        lines.join("\n")
    }
}

pub(crate) fn static_camera() -> bool {
    Path::new("/run/cpyshare-static-webcam.json")
        .symlink_metadata()
        .is_ok_and(|m| m.is_file() && m.uid() == 0 && m.mode() & 0o022 == 0)
}

pub fn ready() -> bool {
    if !Path::new("/usr/bin/v4l2-ctl").is_file() {
        return false;
    }
    if static_camera() {
        return Path::new("/sys/module/v4l2loopback").exists();
    }
    let Some(launcher) = crate::webcam_outputs::allocator() else {
        return false;
    };
    let policy = if launcher.ends_with("tablet-gui-v4l2") {
        "/usr/share/polkit-1/actions/org.tabletgui.v4l2.ensure.policy"
    } else {
        "/usr/share/polkit-1/actions/org.cpyshare.control.v4l2.ensure.policy"
    };
    let trusted = |path: &str, executable: bool| {
        Path::new(path).symlink_metadata().is_ok_and(|m| {
            m.is_file()
                && m.uid() == 0
                && m.mode() & 0o022 == 0
                && (!executable || m.mode() & 0o111 != 0)
        })
    };
    trusted(launcher, true)
        && trusted(&format!("{launcher}-core.py"), false)
        && trusted(policy, false)
        && Path::new("/usr/bin/v4l2loopback-ctl").is_file()
        && Path::new("/dev/v4l2loopback").exists()
}

fn script(install: bool) -> String {
    let probe = include_str!("../packaging/webcam-setup.py");
    if !install {
        return format!("{probe}\nprint(json.dumps(probe()))\n");
    }
    let allocator = include_str!("../packaging/install-v4l2-helper.py");
    let payload = serde_json::to_string(&[
        include_str!("../packaging/helpers/cpyshare-control-v4l2"),
        include_str!("../packaging/helpers/cpyshare-control-v4l2-launcher"),
        include_str!("../packaging/polkit/org.cpyshare.control.v4l2.ensure.policy"),
    ])
    .unwrap();
    // Use the CLI installer's validation and no-overwrite logic, but take
    // all content from the compiled application, never the current directory.
    format!(
        "__name__ = 'desktop_setup'\n{allocator}\n{probe}\napply(json.loads(sys.argv[1]), {payload}, install_allocator, sys.argv[2])\n"
    )
}

fn run(plan: Option<(&str, &str)>) -> Result<String, String> {
    let mut command = if plan.is_some() {
        let mut pk = Command::new("/usr/bin/pkexec");
        pk.args(["--disable-internal-agent", "/usr/bin/python3"]);
        pk
    } else {
        Command::new("/usr/bin/python3")
    };
    command.args(["-I", "-"]);
    if let Some((review, profile)) = plan {
        command.arg(review).arg(profile);
    }
    let mut child = command
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| format!("Cannot start webcam setup. Check Python 3 and pkexec. {e}"))?;
    let written = child
        .stdin
        .take()
        .unwrap()
        .write_all(script(plan.is_some()).as_bytes());
    let out = child.wait_with_output().map_err(|e| e.to_string())?;
    if !out.status.success() {
        return Err(match out.status.code() {
            Some(126) => "Webcam setup cancelled.".into(),
            Some(127) => "Administrator authorization failed. Check your desktop’s Polkit authentication agent.".into(),
            _ => String::from_utf8_lossy(&out.stderr).trim().to_string(),
        });
    }
    written.map_err(|e| e.to_string())?;
    Ok(String::from_utf8_lossy(&out.stdout).trim().to_string())
}

async fn setup(
    button: &gtk::Button,
    status: &gtk::Label,
    remote: bool,
    profile: String,
) -> Result<(), String> {
    status.set_text("Checking webcam support…");
    let raw = gio::spawn_blocking(|| run(None))
        .await
        .map_err(|_| "Webcam check failed.")??;
    let plan: Plan =
        serde_json::from_str(&raw).map_err(|_| "Could not read webcam prerequisites.")?;
    let steps = plan.summary();
    if steps.is_empty() {
        return if ready() {
            Ok(())
        } else {
            Err("Check webcam helper permissions with cpyshare-control-doctor.".into())
        };
    }
    let Some(parent) = button.root().and_then(|r| r.downcast::<gtk::Window>().ok()) else {
        return Err("Webcam setup cancelled.".into());
    };
    let text = format!(
        "Administrator (root) access is required. Use at your own risk.\n\n{steps}\n\nThese changes affect the whole PC. Kernel driver installation may require a reboot or Secure Boot key enrollment.\n\nApprove only on this PC. Use USB or Android Wireless debugging on a trusted private network. Avoid legacy port 5555. The camera will stay off."
    );
    let dialog = gtk::MessageDialog::builder()
        .transient_for(&parent)
        .modal(true)
        .destroy_with_parent(true)
        .text(if remote {
            "Companion request: install webcam support on this PC?"
        } else {
            "Install webcam support?"
        })
        .secondary_text(text)
        .build();
    dialog.add_css_class("cpyshare-dialog");
    dialog.add_button("Cancel", gtk::ResponseType::Cancel);
    dialog
        .add_button("Install Webcam", gtk::ResponseType::Accept)
        .add_css_class("suggested-action");
    dialog.set_default_response(gtk::ResponseType::Cancel);
    let response = dialog.run_future().await;
    dialog.close();
    if response != gtk::ResponseType::Accept {
        return Err("Webcam setup cancelled.".into());
    }
    status.set_text("Installing webcam support… Approve the system prompt on this PC. Driver builds can take several minutes.");
    gio::spawn_blocking(move || {
        run(Some((&raw, &profile)))?;
        if static_camera() {
            crate::webcam_outputs::prepare_settings(&profile).map_err(|e| e.to_string())?;
            crate::webcam_outputs::resolve(&profile).map_err(|e| e.to_string())?;
        }
        Ok::<(), String>(())
    })
    .await
    .map_err(|_| "Webcam installation interrupted.")??;
    if !ready() {
        return Err("Webcam setup is incomplete. Check your kernel driver and try again.".into());
    }
    Ok(())
}

// The authenticated bridge can only ask the desktop to display a review.
// It never calls pkexec and cannot send an approval response.
pub fn request_review(id: &str) -> std::io::Result<()> {
    let bus = gio::bus_get_sync(gio::BusType::Session, None::<&gio::Cancellable>)
        .map_err(|_| std::io::Error::other("Open cpyshare control on the PC and try again."))?;
    let args = (
        "review-webcam",
        vec![id.to_variant()],
        std::collections::HashMap::<String, glib::Variant>::new(),
    )
        .to_variant();
    bus.call_sync(
        Some("local.cpyshare.control"),
        "/local/cpyshare/control",
        "org.freedesktop.Application",
        "ActivateAction",
        Some(&args),
        None,
        gio::DBusCallFlags::NONE,
        5000,
        None::<&gio::Cancellable>,
    )
    .map_err(|_| std::io::Error::other("Open cpyshare control on the PC and try again."))?;
    Ok(())
}

pub fn register(app: &adw::Application) {
    let review = gio::SimpleAction::new("review-webcam", Some(glib::VariantTy::STRING));
    let weak = app.downgrade();
    review.connect_activate(move |_, parameter| {
        let Some(app) = weak.upgrade() else { return };
        let Some(id) = parameter.and_then(|v| v.str()) else {
            return;
        };
        if ready() || !crate::profiles::active_profile().is_ok_and(|d| d.id == id) {
            return;
        }
        if app.windows().is_empty() {
            app.activate();
        }
        for window in app.windows() {
            if let Some(win) = window.downcast_ref::<adw::ApplicationWindow>()
                && let Some(prompt) = win.lookup_action("webcam-request")
            {
                prompt.activate(parameter);
                break;
            }
        }
    });
    app.add_action(&review);
}

pub fn button(
    window: &adw::ApplicationWindow,
    id: &str,
    action: &gio::SimpleAction,
    status: &gtk::Label,
    busy: Rc<Cell<bool>>,
) -> gtk::Button {
    let install = gtk::Button::with_label("Install Webcam");
    install.add_css_class("suggested-action");
    install.set_visible(!ready());
    let remote = Rc::new(Cell::new(false));
    let prompt = gio::SimpleAction::new("webcam-request", Some(glib::VariantTy::STRING));
    let (weak, requested, profile) = (install.downgrade(), remote.clone(), id.to_owned());
    prompt.connect_activate(move |_, parameter| {
        if parameter.and_then(|v| v.str()) != Some(profile.as_str()) {
            return;
        }
        if let Some(button) = weak.upgrade()
            && button.is_sensitive()
            && !ready()
        {
            if let Some(parent) = button.root().and_then(|r| r.downcast::<gtk::Window>().ok()) {
                parent.present();
            }
            requested.set(true);
            button.emit_clicked();
            requested.set(false);
        }
    });
    window.add_action(&prompt);
    let (action, status) = (action.clone(), status.clone());
    let profile = id.to_owned();
    install.connect_clicked(move |button| {
        if busy.replace(true) {
            return;
        }
        button.set_sensitive(false);
        action.set_enabled(false);
        let profile = profile.clone();
        let from_companion = remote.get();
        let (button, status, busy) = (button.clone(), status.clone(), busy.clone());
        glib::spawn_future_local(async move {
            match setup(&button, &status, from_companion, profile).await {
                Ok(()) => {
                    status.set_text("Webcam support is ready. Turn Webcam ON to start capture.")
                }
                Err(e) => status.set_text(&e),
            }
            button.set_visible(!ready());
            button.set_sensitive(true);
            busy.set(false);
        });
    });
    install
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_missing_components_are_shown() {
        let mut p = Plan {
            mode: "dynamic".into(),
            helper: false,
            load: false,
            packages: vec![],
        };
        assert_eq!(p.summary(), "");
        p.load = true;
        assert_eq!(p.summary(), "Load the v4l2loopback kernel driver");
        p.mode = "static".into();
        assert!(p.summary().contains("until reboot"));
        p.helper = true;
        p.packages.push("v4l2loopback-utils".into());
        assert!(p.summary().contains("Polkit"));
        assert!(p.summary().contains("v4l2loopback-utils"));
    }
    #[test]
    fn read_only_probe_excludes_privileged_payload() {
        assert!(!script(false).contains("def install_allocator"));
        assert!(script(true).contains("def install_allocator"));
        assert!(!script(true).contains("curl "));
    }
}
