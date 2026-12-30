//! Companion setup over the selected device's authorized USB or wireless ADB connection.
use crate::{on_off, profiles};
use gtk::prelude::*;
use gtk::{gio, glib};
use serde::Deserialize;
use std::cell::{Cell, RefCell};
use std::path::PathBuf;
use std::process::Command;
use std::rc::Rc;
use std::time::Duration;

pub const LEGACY_WARNING: &str = "Legacy ADB on port 5555 is unencrypted. Use it only on a secure network you control. We strongly advise against using it on someone else’s Wi-Fi or any public or shared network. Prefer USB or Android Wireless debugging.";
const UNKNOWN_WARNING: &str = "ADB encryption could not be verified. Treat this connection as unencrypted. Use only a secure network you control. Avoid public, shared or someone else’s Wi-Fi.";

#[derive(Default, Deserialize)]
#[serde(default)]
struct State {
    expires: i64,
    other_link: bool,
    eligible: bool,
    resume: bool,
    attached: bool,
    verified: bool,
    connected: bool,
    paired: bool,
    server: bool,
    running: bool,
    listening: bool,
    override_echo: bool,
    pin: String,
    fingerprint: String,
    transport: String,
    endpoint: String,
    target: String,
    first: bool,
    update: bool,
    updated: bool,
    detail: String,
}

impl State {
    fn pair_payload(&self) -> Option<String> {
        (self.connected
            && self.verified
            && !self.paired
            && self.pin.len() == 8
            && self.pin.bytes().all(|v| v.is_ascii_digit())
            && self.fingerprint.len() == 64
            && self
                .fingerprint
                .bytes()
                .all(|v| v.is_ascii_hexdigit() && !v.is_ascii_uppercase()))
        .then(|| format!("cpypair1/{}/{}", self.fingerprint, self.pin))
    }

    fn warning(&self) -> &'static str {
        match self.transport.as_str() {
            "Legacy 5555" => LEGACY_WARNING,
            "Unverified Wi-Fi" => UNKNOWN_WARNING,
            _ => "",
        }
    }

    fn connection_text(&self) -> String {
        if self.other_link {
            return "Companion linked to another profile.".into();
        }
        if self.paired {
            return match self.transport.as_str() {
                "USB" => "Paired over USB".into(),
                "Legacy 5555" => "Paired over legacy Wi-Fi · Port 5555".into(),
                _ => "Paired over Wi-Fi".into(),
            };
        }
        if self.connected {
            return if self.transport == "Reconnecting" {
                "Reconnecting to your paired device…".into()
            } else if !self.pin.is_empty() {
                format!(
                    "{} · Scan the QR or enter the code on the device within 90 seconds.",
                    self.transport
                )
            } else {
                "Waiting for the companion…".into()
            };
        }
        if !self.attached {
            return "Waiting for an authorized USB or Wi-Fi connection.".into();
        }
        let route = if self.endpoint.is_empty() {
            "USB".to_owned()
        } else {
            format!("{} · {}", self.transport, self.endpoint)
        };
        let instruction = if self.updated {
            "Pairing required after update. Choose Pair device."
        } else if self.resume {
            "Choose Reconnect to restore controls."
        } else if self.verified {
            "Pairing required for companion controls. Unlock Android and choose Pair device."
        } else if self.update {
            "Update the companion to match this PC."
        } else {
            "Install the signed companion on this device."
        };
        format!("{route} · {instruction}")
    }

    fn ready(&self) -> bool {
        self.attached && self.verified && self.connected && self.paired && self.server
    }

    fn hint(&self) -> &str {
        if self.running {
            match (self.listening, self.override_echo) {
                (true, true) => "Listening on Android · Echo protection off",
                (false, true) => "Sharing · Listener inactive · Echo protection off",
                (true, false) => {
                    "Listening on Android. Route individual apps to cpyshare Speakers."
                }
                _ => "Sharing. Resume with PC → Device on Android.",
            }
        } else if !self.server {
            "Download the Audio Share server from GitHub to this PC (x86-64 Linux)."
        } else if self.ready() {
            "Turn on sharing to start listening on the paired device."
        } else {
            "Playback unlocks after installation and pairing."
        }
    }
}

// Keep the desktop and command-line installers on the same pinned release.
// Online installs discard the checkout, so embed the script in the binary.
pub(crate) fn install_audio_share() -> Result<(), String> {
    // Desktop and paired companion may request the same download together.
    let directory = PathBuf::from(std::env::var_os("HOME").ok_or("Missing home folder.")?)
        .join(".local/lib/cpyshare-control");
    std::fs::create_dir_all(&directory).map_err(|e| e.to_string())?;
    let lock = std::fs::File::open(&directory).map_err(|e| e.to_string())?;
    lock.try_lock()
        .map_err(|_| "Audio Share installation is already in progress.")?;
    if directory.join("audio-share/as-cmd").is_file() {
        use std::os::unix::fs::PermissionsExt;
        if std::fs::metadata(directory.join("audio-share/as-cmd"))
            .is_ok_and(|m| m.permissions().mode() & 0o111 != 0)
        {
            return Ok(());
        }
    }
    let output = Command::new("bash")
        .args(["-c", include_str!("../install-audio-share.sh")])
        .output()
        .map_err(|error| format!("Could not start the Audio Share installer: {error}"))?;
    if output.status.success() {
        return Ok(());
    }
    let stderr = String::from_utf8_lossy(&output.stderr);
    let detail = stderr
        .lines()
        .rev()
        .find(|line| !line.trim().is_empty())
        .unwrap_or("Check the network and try again.");
    Err(format!("Audio Share installation failed. {detail}"))
}

fn request(action: &str, id: &str, target: &str, minutes: i32) -> Result<State, String> {
    let home = std::env::var_os("HOME").ok_or("Missing home folder.")?;
    let result = Command::new(PathBuf::from(home).join(".local/bin/cpyshare-companion"))
        .args([action, id, target, &minutes.to_string()])
        .output()
        .map_err(|_| "Run ./install.sh to install the companion helper.")?;
    if !result.status.success() {
        return Err(String::from_utf8_lossy(&result.stderr).trim().to_string());
    }
    serde_json::from_slice(&result.stdout)
        .map_err(|_| "Could not read the companion status.".into())
}

fn label(text: &str) -> gtk::Label {
    gtk::Label::builder()
        .label(text)
        .xalign(0.)
        .wrap(true)
        .wrap_mode(gtk::pango::WrapMode::WordChar)
        .build()
}

struct Panel {
    id: String,
    name: crate::dashboard::DisplayName,
    install: gtk::Button,
    link: gtk::Button,
    forget: gtk::Button,
    time_row: gtk::Box,
    duration: gtk::SpinButton,
    forever: gtk::CheckButton,
    lease: gtk::Label,
    connection: gtk::Label,
    warning: gtk::Label,
    code: gtk::Label,
    qr: gtk::DrawingArea,
    copy: gtk::Button,
    audio: gio::SimpleAction,
    install_audio: gtk::Button,
    installing_audio: Cell<bool>,
    audio_error: gtk::Label,
    hint: gtk::Label,
    error: gtk::Label,
    busy: Cell<bool>,
    polling: Cell<bool>,
    revision: Cell<u64>,
    state: RefCell<State>,
}

impl Panel {
    fn render(&self) {
        let s = self.state.borrow();
        self.install.set_label(if s.verified {
            "Installed"
        } else if s.update {
            "Update companion"
        } else {
            "Install companion"
        });
        self.install
            .set_sensitive(s.attached && !s.verified && !s.connected);
        let remembered = s.expires > 0;
        let editable = !s.connected && s.eligible && !s.resume;
        self.install.set_visible(!s.verified && !s.connected);
        self.time_row.set_visible(editable);
        self.forever.set_visible(editable);
        self.forever.set_sensitive(editable);
        self.duration
            .set_sensitive(editable && !self.forever.is_active());
        self.forget.set_visible(remembered);
        self.forget.set_sensitive(!self.busy.get());
        let expiry = glib::DateTime::from_unix_local(s.expires)
            .ok()
            .and_then(|v| v.format("%x %H:%M").ok())
            .unwrap_or_default();
        self.lease.set_visible(!s.paired);
        self.lease.set_text(&if s.updated {
            "The previous pairing cannot be reused with this APK.".into()
        } else if s.expires == 253402300799 {
            "Paired until revoked. Forget pairing ends access.".into()
        } else if remembered {
            format!(
                "Remembered until {expiry}. Pausing keeps the original expiry. Forget ends access."
            )
        } else if s.connected && self.forever.is_active() {
            "Until revoked".into()
        } else if s.connected && self.duration.value_as_int() > 0 {
            format!("Remember for {} minutes.", self.duration.value_as_int())
        } else if s.connected {
            "This pairing ends with the session.".into()
        } else if s.eligible {
            "0 = this session only. Choose up to 10,080 minutes (7 days) before pairing.".into()
        } else {
            "A stable device identity is needed to remember pairing.".into()
        });
        self.link.set_label(if s.connected && remembered {
            "Pause link"
        } else if s.connected {
            "Disconnect"
        } else if s.resume {
            "Reconnect"
        } else {
            "Pair device"
        });
        if s.connected || s.resume {
            crate::appearance::session_action(&self.link, s.connected);
        } else {
            self.link.remove_css_class("cpyshare-start");
            self.link.remove_css_class("cpyshare-stop");
        }
        self.link
            .set_sensitive(s.connected || (s.attached && s.verified));
        let connection = if s.paired {
            let duration = match s.expires {
                0 => "This session only".to_owned(),
                253402300799 => "Until revoked".to_owned(),
                _ => format!("Until {expiry}"),
            };
            format!("{} · {duration}", s.connection_text())
        } else {
            s.connection_text()
        };
        self.connection.set_text(&connection);
        self.warning.set_text(s.warning());
        self.warning.set_visible(!s.warning().is_empty());
        if self.code.text() != s.pin {
            self.code.set_text(&s.pin);
            self.copy.set_label("Copy code");
        }
        let show_code = s.pin.len() == 8 && s.pin.bytes().all(|c| c.is_ascii_digit());
        self.qr.set_visible(s.pair_payload().is_some());
        self.qr.queue_draw();
        self.copy.set_visible(show_code);
        self.code.set_visible(show_code);
        if let Some(row) = self.code.parent() {
            row.set_visible(show_code);
        }
        on_off::set(&self.audio, s.running);
        // Never block OFF, even if a cable was just unplugged.
        self.audio.set_enabled(s.running || s.ready());
        self.install_audio.set_visible(!s.server);
        self.audio_error
            .set_visible(!s.server && !self.audio_error.text().is_empty());
        self.hint.set_text(s.hint());
    }

    fn install_server(self: &Rc<Self>) {
        if self.state.borrow().server || self.installing_audio.replace(true) {
            return;
        }
        self.audio_error.set_text("");
        self.audio_error.set_visible(false);
        self.install_audio.set_sensitive(false);
        self.install_audio.set_label("Installing Audio Share…");
        let panel = self.clone();
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(install_audio_share).await;
            panel.installing_audio.set(false);
            panel.install_audio.set_label("Install Audio Share");
            panel.install_audio.set_sensitive(true);
            match result {
                Ok(Ok(())) => {
                    // Ignore any inspection that began before the server was installed.
                    panel.revision.set(panel.revision.get().wrapping_add(1));
                    panel.install_audio.set_visible(false);
                    panel
                        .hint
                        .set_text("Audio Share installed. Checking playback…");
                    panel.run("inspect");
                }
                failed => {
                    let message = match failed {
                        Ok(Err(message)) => message,
                        _ => "Audio Share installation failed. Please try again.".into(),
                    };
                    panel.audio_error.set_text(&message);
                    panel.audio_error.set_visible(true);
                }
            }
        });
    }

    fn setup(self: &Rc<Self>, action: &'static str) {
        let state = self.state.borrow();
        let target = state.target.clone();
        if target.is_empty() || state.connected {
            return;
        }
        if state.warning().is_empty() && !state.first {
            drop(state);
            self.run_for(action, target);
            return;
        }
        let (button, confirmed) = match action {
            "connect" => ("Pair device", "confirm.connect"),
            "resume" => ("Reconnect", "confirm.resume"),
            _ if state.update => ("Update companion", "confirm.install"),
            _ => ("Install companion", "confirm.install"),
        };
        let dialog = gtk::Dialog::builder()
            .title(format!("{button} over {}?", state.transport))
            .default_width(420)
            .modal(true)
            .build();
        if let Some(window) = self
            .install
            .root()
            .and_then(|r| r.downcast::<gtk::Window>().ok())
        {
            dialog.set_transient_for(Some(&window));
        }
        dialog.add_css_class("cpyshare-dialog");
        dialog.add_button("Cancel", gtk::ResponseType::Cancel);
        let accept = dialog.add_button(button, gtk::ResponseType::Accept);
        dialog.set_default_response(gtk::ResponseType::Cancel);
        let mut message = format!(
            "{} · {}\n\nCheck that this address belongs to the selected device.",
            self.name.borrow(),
            state.endpoint
        );
        if state.first {
            message.push_str(" This profile has no saved USB serial. Continuing will remember a hash of this device’s identity for future connections.");
        }
        if !state.warning().is_empty() {
            accept.add_css_class("destructive-action");
            message.push_str("\n\n");
            message.push_str(state.warning());
        } else {
            accept.add_css_class("suggested-action");
        }
        let body = label(&message);
        body.set_margin_start(18);
        body.set_margin_end(18);
        body.set_margin_top(18);
        body.set_margin_bottom(18);
        dialog.content_area().append(&body);
        let panel = self.clone();
        dialog.connect_response(move |dialog, response| {
            dialog.close();
            if response == gtk::ResponseType::Accept {
                // Use the route shown in the dialog, even if polling has
                // since selected another. The helper rejects stale approvals.
                panel.run_for(confirmed, target.clone());
            }
        });
        dialog.present();
    }

    fn run(self: &Rc<Self>, action: &'static str) {
        self.run_for(action, String::new());
    }

    fn run_for(self: &Rc<Self>, action: &'static str, target: String) {
        let poll = action == "inspect";
        if self.busy.get() || (poll && self.polling.replace(true)) {
            return;
        }
        if !poll {
            self.busy.set(true);
            self.revision.set(self.revision.get().wrapping_add(1));
            self.error.set_text("");
            self.install.set_sensitive(false);
            self.link.set_sensitive(false);
            self.audio.set_enabled(false);
            self.connection.set_text(match action {
                "install" | "confirm.install" => "Installing… Check for a prompt on the device.",
                "connect" | "confirm.connect" => "Opening cpyshare control…",
                "disconnect" => "Disconnecting…",
                _ => "Updating playback…",
            });
        }
        let revision = self.revision.get();
        let panel = self.clone();
        let id = self.id.clone();
        let minutes = if action.ends_with("connect")
            && self.forever.is_sensitive()
            && self.forever.is_active()
        {
            i32::MAX
        } else if action.ends_with("connect") && self.duration.is_sensitive() {
            self.duration.update();
            self.duration.value_as_int()
        } else {
            0
        };
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || request(action, &id, &target, minutes)).await;
            if poll {
                panel.polling.set(false);
                if revision != panel.revision.get() {
                    return;
                }
            }
            match result {
                Ok(Ok(state)) => {
                    if !state.detail.is_empty()
                        || action != "inspect"
                        || !panel.state.borrow().attached && state.attached
                    {
                        panel.error.set_text(&state.detail);
                    }
                    panel.state.replace(state);
                }
                failed => {
                    let msg = match failed {
                        Ok(Err(message)) => message,
                        _ => "Companion status unavailable.".into(),
                    };
                    panel.error.set_text(&msg);
                    // Fail closed on loss of verification. Keep stop controls usable.
                    let mut state = panel.state.borrow_mut();
                    state.verified = false;
                    state.paired = false;
                    state.pin.clear();
                }
            }
            panel.busy.set(false);
            panel.render();
        });
    }
}

pub fn panels(name: crate::dashboard::DisplayName) -> (gtk::Box, gtk::Box) {
    let pairing = gtk::Box::new(gtk::Orientation::Vertical, 12);
    let page = gtk::Box::new(gtk::Orientation::Vertical, 12);
    let Ok(device) = profiles::active_profile() else {
        return (pairing, page);
    };

    let connection = label("Checking the device…");
    pairing.append(&connection);
    let warning = label("");
    warning.add_css_class("warning");
    warning.set_visible(false);
    pairing.append(&warning);
    let code = label("");
    code.add_css_class("title-1");
    code.add_css_class("accent");
    code.set_selectable(true);
    code.set_hexpand(true);
    let code_row = gtk::Box::new(gtk::Orientation::Horizontal, 12);
    code_row.set_visible(false);
    let copy = gtk::Button::with_label("Copy code");
    let digits = code.clone();
    copy.connect_clicked(move |button| {
        let pin = digits.text();
        if pin.len() == 8 && pin.bytes().all(|c| c.is_ascii_digit()) {
            button.clipboard().set_text(&pin);
            button.set_label("Copied");
        }
    });
    code_row.append(&code);
    code_row.append(&copy);
    let qr = gtk::DrawingArea::new();
    qr.set_content_width(245);
    qr.set_content_height(245);
    qr.set_halign(gtk::Align::Center);
    qr.set_visible(false);
    qr.set_tooltip_text(Some(
        "On Android choose Scan pairing QR. Keep this code private.",
    ));
    pairing.append(&qr);
    pairing.append(&code_row);
    let actions = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let install = gtk::Button::with_label("Install companion");
    install.set_sensitive(false);
    install.add_css_class("suggested-action");
    install.set_hexpand(true);
    let link = gtk::Button::with_label("Pair device");
    link.set_sensitive(false);
    link.set_hexpand(true);
    actions.append(&install);
    actions.append(&link);
    pairing.append(&actions);
    let duration = gtk::SpinButton::with_range(0., 10080., 1.);
    duration.set_numeric(true);
    duration.set_sensitive(false);
    let time_row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let caption = label("Remember pairing (minutes)");
    caption.set_hexpand(true);
    time_row.append(&caption);
    time_row.append(&duration);
    time_row.set_visible(false);
    pairing.append(&time_row);
    let forever = gtk::CheckButton::with_label("Until revoked");
    forever.set_sensitive(false);
    let spin = duration.clone();
    forever.connect_toggled(move |check| {
        spin.set_sensitive(check.is_sensitive() && !check.is_active())
    });
    forever.set_visible(false);
    pairing.append(&forever);
    let lease = label("");
    pairing.append(&lease);
    let forget = gtk::Button::with_label("Forget pairing");
    forget.set_visible(false);
    pairing.append(&forget);
    let title = label("Audio Share integration");
    title.add_css_class("heading");
    title.set_margin_top(6);
    let heading = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    heading.append(&title);
    heading.append(&crate::dashboard::help("echo"));
    page.append(&heading);
    let install_audio = gtk::Button::with_label("Install Audio Share");
    install_audio.add_css_class("suggested-action");
    install_audio.set_visible(false);
    page.append(&install_audio);
    let audio_error = label("");
    audio_error.add_css_class("error");
    audio_error.set_visible(false);
    page.append(&audio_error);
    let (buttons, audio) = on_off::new("PC to device", false);
    audio.set_enabled(false);
    let row = crate::control_row("Share PC audio", &buttons);
    row.add_css_class("card");
    row.add_css_class("cpyshare-capture");
    page.append(&row);
    let hint = label("");
    page.append(&hint);
    let error = label("");
    error.add_css_class("error");
    error.set_visible(false);
    error.connect_label_notify(|label| label.set_visible(!label.text().is_empty()));
    page.append(&error);
    // Installation and pairing failures must also be visible on the Companion tab.
    let pairing_error = label("");
    pairing_error.add_css_class("error");
    for property in ["label", "visible"] {
        error
            .bind_property(property, &pairing_error, property)
            .sync_create()
            .build();
    }
    pairing.append(&pairing_error);

    let panel = Rc::new(Panel {
        id: device.id,
        name,
        install,
        link,
        forget,
        time_row,
        duration,
        forever,
        lease,
        connection,
        warning,
        code,
        qr,
        copy,
        audio,
        install_audio,
        installing_audio: Cell::new(false),
        audio_error,
        hint,
        error,
        busy: Cell::new(false),
        polling: Cell::new(false),
        revision: Cell::new(0),
        state: RefCell::new(State::default()),
    });
    let weak = Rc::downgrade(&panel);
    panel.qr.set_draw_func(move |_, cr, width, height| {
        let Some(payload) = weak.upgrade().and_then(|p| p.state.borrow().pair_payload()) else {
            return;
        };
        let Ok(qr) = qrcodegen::QrCode::encode_text(&payload, qrcodegen::QrCodeEcc::Medium) else {
            return;
        };
        let size = qr.size();
        let scale = width.min(height) / (size + 8);
        cr.set_source_rgb(1., 1., 1.);
        let _ = cr.paint();
        cr.translate(
            ((width - size * scale) / 2) as f64,
            ((height - size * scale) / 2) as f64,
        );
        cr.scale(scale as f64, scale as f64);
        cr.set_source_rgb(0.04, 0.10, 0.18);
        for y in 0..size {
            for x in 0..size {
                if qr.get_module(x, y) {
                    cr.rectangle(x as f64, y as f64, 1., 1.);
                }
            }
        }
        let _ = cr.fill();
    });
    let weak = Rc::downgrade(&panel);
    panel.install_audio.connect_clicked(move |_| {
        if let Some(p) = weak.upgrade() {
            p.install_server();
        }
    });
    let weak = Rc::downgrade(&panel);
    panel.install.connect_clicked(move |_| {
        if let Some(p) = weak.upgrade() {
            p.setup("install");
        }
    });
    let weak = Rc::downgrade(&panel);
    panel.forget.connect_clicked(move |_| {
        if let Some(p) = weak.upgrade() {
            let connected = p.state.borrow().connected;
            p.run(if connected { "disconnect" } else { "forget" });
        }
    });
    let weak = Rc::downgrade(&panel);
    panel.link.connect_clicked(move |_| {
        if let Some(p) = weak.upgrade() {
            let s = p.state.borrow();
            let (connected, remembered, resume) = (s.connected, s.expires > 0, s.resume);
            drop(s);
            if connected {
                p.run(if remembered { "pause" } else { "disconnect" });
            } else if resume {
                p.setup("resume");
            } else {
                p.setup("connect");
            }
        }
    });
    let weak = Rc::downgrade(&panel);
    let bypass = gtk::CheckButton::with_label("I know what I’m doing");
    bypass.set_tooltip_text(Some(
        "Disable echo protection for the next start only. Feedback can be loud.",
    ));
    let advanced = gtk::Expander::new(Some("Override echo protection for next start"));
    advanced.set_child(Some(&bypass));
    page.append(&advanced);
    on_off::connect(&panel.audio, move |_, enabled| {
        if let Some(p) = weak.upgrade() {
            if !enabled || p.state.borrow().ready() {
                let action = if !enabled {
                    "stop"
                } else if bypass.is_active() {
                    bypass.set_active(false);
                    "start-override"
                } else {
                    "start"
                };
                p.run(action);
            }
        }
    });
    let companion = pairing.downgrade();
    let parent = page.downgrade();
    glib::spawn_future_local(async move {
        while let Some(widget) = parent.upgrade() {
            if widget.is_mapped() || companion.upgrade().is_some_and(|p| p.is_mapped()) {
                panel.run("inspect");
            }
            drop(widget);
            glib::timeout_future(Duration::from_millis(1500)).await;
        }
    });
    (pairing, page)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn pairing_qr_only_for_pending_verified_connection() {
        let mut state = State {
            connected: true,
            verified: true,
            fingerprint: "a".repeat(64),
            pin: "00001234".into(),
            ..Default::default()
        };
        assert_eq!(
            state.pair_payload(),
            Some(format!("cpypair1/{}/00001234", "a".repeat(64)))
        );
        state.paired = true;
        assert!(state.pair_payload().is_none());
        state.paired = false;
        state.verified = false;
        assert!(state.pair_payload().is_none());
    }

    #[test]
    fn share_warns_about_legacy_and_unverified_routes_even_after_pairing() {
        for (transport, expected) in [
            ("USB", ""),
            ("Wi-Fi", ""),
            ("Legacy 5555", LEGACY_WARNING),
            ("Unverified Wi-Fi", UNKNOWN_WARNING),
        ] {
            for paired in [false, true] {
                let state = State {
                    transport: transport.into(),
                    paired,
                    ..State::default()
                };
                assert_eq!(state.warning(), expected);
            }
        }
    }

    #[test]
    fn installation_does_not_imply_a_live_control_connection() {
        let mut state = State {
            attached: true,
            verified: true,
            transport: "Unverified Wi-Fi".into(),
            endpoint: "192.0.2.1:37113".into(),
            ..State::default()
        };
        assert!(state.connection_text().contains("Pairing required"));
        assert_eq!(state.warning(), UNKNOWN_WARNING);
        state.updated = true;
        assert!(state.connection_text().contains("Pair device"));
        state.updated = false;
        state.resume = true;
        assert!(state.connection_text().contains("Reconnect"));
        state.connected = true;
        state.paired = true;
        assert!(state.connection_text().starts_with("Paired"));
    }

    #[test]
    fn playback_is_locked_until_both_server_and_selected_companion_are_ready() {
        for mask in 0u8..32 {
            let state = State {
                attached: mask & 1 != 0,
                verified: mask & 2 != 0,
                connected: mask & 4 != 0,
                paired: mask & 8 != 0,
                server: mask & 16 != 0,
                ..State::default()
            };
            assert_eq!(state.ready(), mask == 31);
        }
    }
}
