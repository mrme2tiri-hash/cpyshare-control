//! View-only Android MediaProjection receiver, independent of ADB profiles.
use gtk::{glib, prelude::*};
use std::cell::{Cell, RefCell};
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

fn launch(invite: &str, mode: u32, button: &gtk::Button) -> std::io::Result<Viewer> {
    let path = glib::home_dir().join(".local/bin/cpyshare-companion");
    let mut command = Command::new(path);
    if let Some(surface) = button.native().and_then(|n| n.surface())
        && let Some(monitor) = button.display().monitor_at_surface(&surface)
    {
        let area = monitor.geometry();
        command.env(
            "CPYSHARE_VIEW_BOUNDS",
            format!("{}x{}", area.width(), area.height()),
        );
    }
    let mut viewer = Viewer(Some(
        command.arg("view-screen").stdin(Stdio::piped()).spawn()?,
    ));
    writeln!(
        viewer.0.as_mut().unwrap().stdin.as_mut().unwrap(),
        "{invite}\n{mode}"
    )?;
    Ok(viewer)
}

pub fn receiver() -> gtk::Box {
    let panel = gtk::Box::new(gtk::Orientation::Vertical, 0);
    panel.add_css_class("cp-panel");
    let header = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    let toggle = gtk::Button::new();
    toggle.set_hexpand(true);
    toggle.add_css_class("flat");
    let title = gtk::Box::new(gtk::Orientation::Horizontal, 10);
    title.append(&gtk::Image::from_icon_name("video-display-symbolic"));
    let name = gtk::Label::new(Some("View without ADB"));
    name.add_css_class("heading");
    name.set_hexpand(true);
    name.set_xalign(0.);
    title.append(&name);
    let arrow = gtk::Image::from_icon_name("pan-down-symbolic");
    title.append(&arrow);
    toggle.set_child(Some(&title));
    header.append(&toggle);
    header.append(&crate::dashboard::help("linuxview"));
    panel.append(&header);
    let reveal = gtk::Revealer::new();
    let body = gtk::Box::new(gtk::Orientation::Vertical, 10);
    body.set_margin_top(8);
    reveal.set_child(Some(&body));
    panel.append(&reveal);
    toggle.connect_clicked(move |_| {
        let open = !reveal.reveals_child();
        reveal.set_reveal_child(open);
        arrow.set_icon_name(Some(if open {
            "pan-up-symbolic"
        } else {
            "pan-down-symbolic"
        }));
    });
    let help = gtk::Label::builder()
        .wrap(true)
        .xalign(0.)
        .label("On Android choose Share → Start sharing → Copy invite.")
        .build();
    help.add_css_class("caption");
    let entry = gtk::Entry::builder()
        .visibility(false)
        .max_length(160)
        .placeholder_text("Paste screen invite")
        .build();
    let button = gtk::Button::with_label("View screen");
    crate::appearance::session_action(&button, false);
    let status = gtk::Label::builder().wrap(true).xalign(0.).build();
    status.add_css_class("caption");
    status.set_visible(false);
    status.connect_label_notify(|s| s.set_visible(!s.label().is_empty()));
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    let choices = gtk::Box::new(gtk::Orientation::Horizontal, 0);
    choices.set_homogeneous(true);
    choices.set_hexpand(true);
    choices.add_css_class("linked");
    let running = Rc::new(RefCell::new(None::<Viewer>));
    let mode = Rc::new(Cell::new(1u32));
    let mut group = None;
    for (i, label) in ["Latency", "Adaptive", "Quality"].iter().enumerate() {
        let choice = gtk::ToggleButton::with_label(label);
        if let Some(first) = &group {
            choice.set_group(Some(first));
        } else {
            group = Some(choice.clone());
        }
        choice.set_active(i == 1);
        let mode = mode.clone();
        let weak = Rc::downgrade(&running);
        choice.connect_toggled(move |b| {
            if !b.is_active() {
                return;
            }
            mode.set(i as u32);
            if let Some(state) = weak.upgrade()
                && let Some(viewer) = state.borrow_mut().as_mut()
                && let Some(input) = viewer.0.as_mut().unwrap().stdin.as_mut()
            {
                let _ = writeln!(input, "{i}");
            }
        });
        choices.append(&choice);
    }
    row.append(&choices);
    row.append(&crate::dashboard::help("videomode"));
    body.append(&help);
    body.append(&entry);
    body.append(&row);
    body.append(&button);
    body.append(&status);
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
                Some(4) => "Cannot reach the sender. Check the route and firewall.",
                Some(5) => "The sender refused the connection. Start sharing again.",
                Some(6) => "The sender could not be verified. Copy a fresh invite.",
                Some(7) => "The sender stopped responding. Check the connection.",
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
        match launch(invite, mode.get(), b) {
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
