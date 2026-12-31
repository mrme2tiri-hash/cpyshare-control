//! View-only Android MediaProjection receiver, independent of ADB profiles.
use gtk::{glib, prelude::*};
use std::cell::RefCell;
use std::io::Write;
use std::process::{Child, Command, Stdio};
use std::rc::Rc;
use std::time::Duration;

struct Viewer(Option<Child>);
impl Drop for Viewer {
    fn drop(&mut self) {
        // EOF asks the helper to close its TLS connection and reap the player.
        if let Some(mut child) = self.0.take() {
            child.stdin.take();
            std::thread::spawn(move || {
                let _ = child.wait();
            });
        }
    }
}

fn launch(invite: &str, mode: u32) -> std::io::Result<Viewer> {
    let path = glib::home_dir().join(".local/bin/cpyshare-companion");
    let mut viewer = Viewer(Some(
        Command::new(path)
            .arg("view-screen")
            .stdin(Stdio::piped())
            .spawn()?,
    ));
    writeln!(
        viewer.0.as_mut().unwrap().stdin.as_mut().unwrap(),
        "{invite}\n{mode}"
    )?;
    Ok(viewer)
}

pub fn receiver() -> gtk::Expander {
    let panel = gtk::Expander::new(Some("View without ADB"));
    let body = gtk::Box::new(gtk::Orientation::Vertical, 8);
    body.add_css_class("cp-panel");
    let help = gtk::Label::builder().wrap(true).xalign(0.)
        .label("On Android open Mirroring controls → Share → Start sharing. Copy the private invite. Video only, without remote control.").build();
    let entry = gtk::Entry::builder()
        .visibility(false)
        .max_length(160)
        .placeholder_text("Paste screen invite")
        .build();
    let mode = gtk::DropDown::from_strings(&["Latency", "Adaptive", "Quality"]);
    mode.set_selected(1);
    mode.set_tooltip_text(Some("Video mode"));
    let button = gtk::Button::with_label("View screen");
    crate::appearance::session_action(&button, false);
    let status = gtk::Label::builder().wrap(true).xalign(0.).build();
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    row.set_homogeneous(true);
    row.append(&mode);
    row.append(&button);
    body.append(&help);
    body.append(&entry);
    body.append(&row);
    body.append(&status);
    panel.set_child(Some(&body));

    let running = Rc::new(RefCell::new(None::<Viewer>));
    let weak = Rc::downgrade(&running);
    mode.connect_selected_notify(move |m| {
        if let Some(state) = weak.upgrade()
            && let Some(viewer) = state.borrow_mut().as_mut()
            && let Some(input) = viewer.0.as_mut().unwrap().stdin.as_mut()
        {
            let _ = writeln!(input, "{}", m.selected());
        }
    });
    let weak = Rc::downgrade(&running);
    let btn = button.downgrade();
    let field = entry.downgrade();
    let info = status.downgrade();
    glib::timeout_add_local(Duration::from_millis(300), move || {
        let (Some(state), Some(b), Some(e), Some(s)) = (
            weak.upgrade(),
            btn.upgrade(),
            field.upgrade(),
            info.upgrade(),
        ) else {
            return glib::ControlFlow::Break;
        };
        let mut current = state.borrow_mut();
        if let Some(viewer) = current.as_mut()
            && let Ok(Some(exit)) = viewer.0.as_mut().unwrap().try_wait()
        {
            *current = None;
            b.set_label("View screen");
            crate::appearance::session_action(&b, false);
            e.set_sensitive(true);
            s.set_text(match exit.code() {
                Some(0) => "Viewing ended.",
                Some(2) => "Install ffplay from FFmpeg to view a screen.",
                Some(3) => "Could not open the video window. Check ffplay and H.264 support.",
                _ => "Check your network and paste a fresh screen invite.",
            });
        }
        glib::ControlFlow::Continue
    });
    button.connect_clicked(move |b| {
        if running.borrow_mut().take().is_some() {
            b.set_label("View screen");
            crate::appearance::session_action(b, false);
            status.set_text("Stopped.");
            entry.set_sensitive(true);
            return;
        }
        let value = entry.text();
        let invite = value.trim();
        if !invite.starts_with("cpyv/") || invite.contains(char::is_whitespace) {
            status.set_text("Paste the screen invite from Android, starting with cpyv/.");
            return;
        }
        match launch(invite, mode.selected()) {
            Ok(viewer) => {
                *running.borrow_mut() = Some(viewer);
                entry.set_text("");
                entry.set_sensitive(false);
                b.set_label("Stop viewing");
                crate::appearance::session_action(b, true);
                status.set_text("In the video window, press F for fullscreen or Q to close.");
            }
            Err(_) => status.set_text("Could not start the cpyshare companion helper."),
        }
    });
    panel
}
