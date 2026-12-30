//! A single manual input session. No editable field, command-line keys or history.
use gtk::{gdk, glib, prelude::*};
use std::io::{BufRead, BufReader, Write};
use std::process::{Command, Stdio};
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
    mpsc,
};
use std::time::Duration;

fn session(
    id: String,
    input: mpsc::Receiver<u8>,
    ack: mpsc::Sender<i8>,
    closed: Arc<AtomicBool>,
) -> Option<()> {
    let helper =
        std::path::PathBuf::from(std::env::var_os("HOME")?).join(".local/bin/cpyshare-companion");
    let mut child = Command::new(helper)
        .args(["keypad", &id])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .ok()?;
    let result = (|| {
        let mut output = BufReader::new(child.stdout.take()?);
        let mut reply = || {
            let mut line = String::new();
            output.read_line(&mut line).ok()?;
            serde_json::from_str::<serde_json::Value>(&line).ok()
        };
        let mut status = reply()?;
        if status["warning"] == true {
            ack.send(3).ok()?;
            if input.recv_timeout(Duration::from_secs(45)).ok()? != 0
                || closed.load(Ordering::Acquire)
            {
                return None;
            }
            child.stdin.as_mut()?.write_all(b"!").ok()?;
            status = reply()?;
        }
        if status["ready"] != true {
            return None;
        }
        ack.send(0).ok()?;
        loop {
            let key = match input.recv_timeout(Duration::from_millis(500)) {
                Ok(key) => key,
                Err(mpsc::RecvTimeoutError::Timeout) => 127,
                Err(_) => break,
            };
            if closed.load(Ordering::Acquire) {
                break;
            }
            child.stdin.as_mut()?.write_all(&[key]).ok()?;
            let response = reply()?;
            if response["unlocked"] == true {
                ack.send(2).ok()?;
                break;
            }
            if key == 127 && response["locked"] == true {
                continue;
            }
            if response["sent"] != true {
                return None;
            }
            ack.send(match key {
                8 => -1,
                13 => 4,
                _ => 1,
            })
            .ok()?;
        }
        Some(())
    })();
    drop(child.stdin.take());
    let _ = child.wait();
    result
}

pub fn button(profile: &crate::profiles::DeviceProfile) -> gtk::Button {
    let button = gtk::Button::with_label("PIN or password");
    let (id, name) = (profile.id.clone(), profile.name.clone());
    button.connect_clicked(move |b| {
        let Some(parent) = b.root().and_then(|r| r.downcast::<gtk::Window>().ok()) else {
            return;
        };
        open(&parent, &id, &name);
    });
    button
}

fn open(parent: &gtk::Window, id: &str, name: &str) {
    let window = gtk::Window::builder()
        .transient_for(parent)
        .destroy_with_parent(true)
        .title(format!("PIN or password · {name}"))
        .modal(true)
        .default_width(354)
        .build();
    window.add_css_class("cpyshare");
    let body = gtk::Box::new(gtk::Orientation::Vertical, 12);
    for f in [
        gtk::Box::set_margin_start,
        gtk::Box::set_margin_end,
        gtk::Box::set_margin_top,
        gtk::Box::set_margin_bottom,
    ] {
        f(&body, 18);
    }
    window.set_child(Some(&body));
    let title = gtk::Label::new(Some(name));
    title.add_css_class("title-2");
    body.append(&title);
    let hint = gtk::Label::new(Some("Waking device and swiping up…"));
    hint.set_wrap(true);
    hint.set_max_width_chars(36);
    hint.set_justify(gtk::Justification::Center);
    body.append(&hint);
    let dots = gtk::Label::new(None);
    dots.add_css_class("title-2");
    body.append(&dots);
    let grid = gtk::Grid::builder()
        .row_spacing(8)
        .column_spacing(8)
        .column_homogeneous(true)
        .build();
    grid.set_sensitive(false);
    body.append(&grid);
    let (send, input) = mpsc::sync_channel(32);
    let approve = gtk::Button::with_label("Continue on this trusted network");
    approve.set_visible(false);
    let approval = send.clone();
    approve.connect_clicked(move |button| {
        button.set_visible(false);
        let _ = approval.try_send(0);
    });
    body.append(&approve);
    let (ack, replies) = mpsc::channel();
    let closed = Arc::new(AtomicBool::new(false));
    let id = id.to_owned();
    let stop = closed.clone();
    std::thread::spawn(move || {
        session(id, input, ack, stop);
    });
    window.connect_hide(move |_| closed.store(true, Ordering::Release));
    let weak = grid.downgrade();
    let press = move |key| {
        if let Some(grid) = weak.upgrade()
            && grid.is_sensitive()
            && send.try_send(key).is_err()
        {
            grid.set_sensitive(false);
        }
    };
    for (i, key) in b"123456789\x080\r".iter().copied().enumerate() {
        let label = match key {
            8 => "Delete".into(),
            13 => "Enter".into(),
            _ => (key as char).to_string(),
        };
        let button = gtk::Button::with_label(&label);
        button.add_css_class(if key == 13 {
            "suggested-action"
        } else {
            "pill"
        });
        button.set_height_request(56);
        let click = press.clone();
        button.connect_clicked(move |_| click(key));
        grid.attach(&button, i as i32 % 3, i as i32 / 3, 1, 1);
    }
    let keyboard = gtk::EventControllerKey::new();
    keyboard.set_propagation_phase(gtk::PropagationPhase::Capture);
    let weak = window.downgrade();
    keyboard.connect_key_pressed(move |_, key, _, modifiers| {
        if key == gdk::Key::Escape {
            if let Some(window) = weak.upgrade() {
                window.close();
            }
        } else if !modifiers.intersects(
            gdk::ModifierType::CONTROL_MASK
                | gdk::ModifierType::ALT_MASK
                | gdk::ModifierType::SUPER_MASK,
        ) {
            match key {
                gdk::Key::BackSpace => press(8),
                gdk::Key::Return | gdk::Key::KP_Enter => press(13),
                _ => {
                    if let Some(ch) = key.to_unicode().filter(|c| (' '..='~').contains(c)) {
                        press(ch as u8)
                    }
                }
            }
        }
        glib::Propagation::Stop
    });
    window.add_controller(keyboard);
    let close = gtk::Button::with_label("Close");
    let weak = window.downgrade();
    close.connect_clicked(move |_| {
        if let Some(w) = weak.upgrade() {
            w.close();
        }
    });
    body.append(&close);
    let mut count = 0i32;
    let weak = window.downgrade();
    glib::timeout_add_local(Duration::from_millis(32), move || {
        let Some(window) = weak.upgrade().filter(|w| w.is_visible()) else {
            return glib::ControlFlow::Break;
        };
        match replies.try_recv() {
            Ok(3) => {
                hint.set_text("ADB encryption is unverified. Anyone monitoring this network may see your PIN or password. USB or verified Wireless debugging is safer.");
                approve.set_visible(true);
            }
            Ok(0) => {
                hint.set_text("Enter your PIN or password. Dots show keys sent, not whether Android accepted them.");
                grid.set_sensitive(true);
            }
            Ok(4) => {
                count = 0;
                dots.set_text("");
            }
            Ok(2) => {
                window.close();
                return glib::ControlFlow::Break;
            }
            Ok(change) => {
                count = (count + i32::from(change)).max(0);
                dots.set_text(&"•".repeat(count.min(18) as usize));
            }
            Err(mpsc::TryRecvError::Disconnected) => {
                grid.set_sensitive(false);
                approve.set_visible(false);
                hint.set_text("Input ended. Check the lock screen and ADB connection.");
                return glib::ControlFlow::Break;
            }
            _ => {}
        }
        glib::ControlFlow::Continue
    });
    window.present();
}
