//! RustDesk manages login and the remote session. The portal grants one window only.
use gtk::{gio, glib, prelude::*};
use std::{cell::RefCell, ffi::OsStr, process::Command};

const PY: &str = "/usr/bin/python3";
const WORKER: &str = include_str!("window_share.py");
thread_local! {
    static RELAY:RefCell<Option<gio::Subprocess>>=const {RefCell::new(None)};
}
pub fn stop() {
    if let Some(child) = RELAY.take() {
        child.force_exit()
    }
}
fn launch() -> bool {
    let mut native = Command::new("rustdesk");
    let mut flatpak = Command::new("flatpak");
    flatpak.args(["run", "com.rustdesk.RustDesk"]);
    for cmd in [&mut native, &mut flatpak] {
        if let Ok(mut child) = cmd.spawn() {
            std::thread::spawn(move || {
                let _ = child.wait();
            });
            return true;
        }
    }
    false
}

fn text(value: &str) -> gtk::Label {
    gtk::Label::builder()
        .wrap(true)
        .xalign(0.)
        .label(value)
        .build()
}

pub fn panel() -> gtk::Box {
    let card = gtk::Box::new(gtk::Orientation::Vertical, 8);
    card.add_css_class("cp-panel");
    let exp = gtk::Expander::new(Some("Share a RustDesk window · Alpha"));
    let body = gtk::Box::new(gtk::Orientation::Vertical, 8);
    body.set_margin_top(8);
    body.append(&text("Connect in RustDesk first. Choose only the session window in the system picker. Everything visible inside it is shared, including dialogs. Video only."));
    let launch_button = gtk::Button::with_label("Open RustDesk");
    body.append(&launch_button);
    let address = gtk::ComboBoxText::new();
    address.set_tooltip_text(Some("Linux address reachable from Android"));
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    row.append(&text("PC address"));
    address.set_hexpand(true);
    row.append(&address);
    body.append(&row);
    let button = gtk::Button::with_label("Choose window");
    crate::appearance::session_action(&button, false);
    body.append(&button);
    let status = text("");
    status.add_css_class("caption");
    body.append(&status);
    let qr = gtk::Box::new(gtk::Orientation::Vertical, 0);
    body.append(&qr);
    let msg = status.clone();
    launch_button.connect_clicked(move |_| {
        msg.set_text(if launch() {
            "Connect to your remote computer before sharing."
        } else {
            "Install RustDesk as a native app or Flatpak first."
        });
    });
    let (picker, msg) = (address.clone(), status.clone());
    exp.connect_expanded_notify(move |exp| {
        if !exp.is_expanded() || picker.active().is_some() {
            return;
        }
        let (picker, msg) = (picker.clone(), msg.clone());
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(|| {
                Command::new(PY)
                    .args(["-I", "-c", WORKER, "addresses"])
                    .output()
            })
            .await;
            if let Ok(Ok(out)) = result
                && picker.active().is_none()
            {
                for ip in String::from_utf8_lossy(&out.stdout).lines() {
                    if ip.parse::<std::net::Ipv4Addr>().is_ok() {
                        picker.append_text(ip)
                    }
                }
                picker.set_active(Some(0));
            }
            if picker.active().is_none() {
                msg.set_text(
                    "No private IPv4 address found. Check the network, Python 3 and iproute2.",
                )
            }
        });
    });
    let header = exp.downgrade();
    button.connect_clicked(move |b| {
        if RELAY.with_borrow(Option::is_some) {
            b.set_sensitive(false);
            stop();
            return;
        }
        let Some(host) = address.active_text() else {
            status.set_text("Choose the PC address first.");
            return;
        };
        let args = [PY, "-I", "-c", WORKER, host.as_str()];
        let flags = gio::SubprocessFlags::STDOUT_PIPE | gio::SubprocessFlags::STDIN_PIPE;
        let Ok(child) = gio::Subprocess::newv(&args.map(OsStr::new), flags) else {
            status.set_text("Check Python 3 installation.");
            return;
        };
        let reader = gio::DataInputStream::new(&child.stdout_pipe().unwrap());
        RELAY.set(Some(child.clone()));
        b.set_label("Stop sharing");
        crate::appearance::session_action(b, true);
        address.set_sensitive(false);
        let header = header.clone();
        if let Some(exp) = header.upgrade() {
            exp.set_label(Some("Window sharing active · Expand to stop"));
        }
        status.set_text("Choose the connected RustDesk window in the system picker.");
        let (b, qr, msg, picker) = (b.clone(), qr.clone(), status.clone(), address.clone());
        glib::spawn_future_local(async move {
            let mut final_msg = "Sharing stopped.".to_string();
            while let Ok(Some(line)) = reader.read_line_utf8_future(glib::Priority::DEFAULT).await {
                if let Some(image) = qr.first_child() {
                    qr.remove(&image)
                }
                if line.starts_with("cpyv/") {
                    let Ok(code) =
                        qrcodegen::QrCode::encode_text(&line, qrcodegen::QrCodeEcc::Medium)
                    else {
                        final_msg = "Could not create invite.".to_string();
                        child.force_exit();
                        break;
                    };
                    msg.set_text(concat!(
                        "On Android, open Mirroring controls → View → Scan screen QR. ",
                        "Private invite for one viewer, valid for two minutes."
                    ));
                    qr.append(&crate::adb_qr::image(code));
                } else {
                    msg.set_text(&line);
                    if !line.starts_with("Sharing the selected window") {
                        final_msg = line.to_string()
                    }
                }
            }
            let _ = child.wait_future().await;
            RELAY.with_borrow_mut(|slot| {
                if slot.as_ref() == Some(&child) {
                    slot.take();
                }
            });
            if let Some(image) = qr.first_child() {
                qr.remove(&image)
            }
            msg.set_text(&final_msg);
            b.set_sensitive(true);
            b.set_label("Choose window");
            if let Some(exp) = header.upgrade() {
                exp.set_label(Some("Share a RustDesk window · Alpha"));
            }
            crate::appearance::session_action(&b, false);
            picker.set_sensitive(true);
        });
    });
    // Never leave a relay running after the dashboard is replaced.
    card.connect_unrealize(|_| stop());
    exp.set_child(Some(&body));
    card.append(&exp);
    card
}
