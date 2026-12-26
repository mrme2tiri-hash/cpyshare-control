//! Single-use Android audio receiver. No ADB profile or pairing required.
use gtk::{glib, prelude::*};
use std::cell::RefCell;
use std::io::{BufRead, BufReader, Write};
use std::process::{Child, Command, Stdio};
use std::rc::Rc;
use std::time::Duration;

struct Player(Child);
impl Drop for Player {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn start(invite: &str) -> std::io::Result<Player> {
    let path = glib::home_dir().join(".local/bin/cpyshare-companion");
    let mut child = Player(
        Command::new(path)
            .arg("direct-audio")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()?,
    );
    writeln!(child.0.stdin.take().unwrap(), "{}", invite.trim())?;
    Ok(child)
}

pub fn receiver() -> gtk::Expander {
    let panel = gtk::Expander::new(Some("Receive Android audio over Wi-Fi"));
    let body = gtk::Box::new(gtk::Orientation::Vertical, 8);
    let status = gtk::Label::builder().wrap(true).xalign(0.)
        .label("On Android choose Direct audio → Start sharing audio. Paste its private invite here. Use your own trusted network.").build();
    let entry = gtk::Entry::builder()
        .visibility(false)
        .max_length(160)
        .placeholder_text("Paste one-time invite")
        .build();
    let button = gtk::Button::with_label("Listen");
    body.append(&status);
    body.append(&entry);
    body.append(&button);
    panel.set_child(Some(&body));
    let player = Rc::new(RefCell::new(None::<Player>));
    let weak = Rc::downgrade(&player);
    let btn = button.downgrade();
    let info = status.downgrade();
    let field = entry.downgrade();
    glib::timeout_add_local(Duration::from_millis(350), move || {
        let (Some(p), Some(b), Some(label), Some(e)) = (
            weak.upgrade(),
            btn.upgrade(),
            info.upgrade(),
            field.upgrade(),
        ) else {
            return glib::ControlFlow::Break;
        };
        let mut current = p.borrow_mut();
        if let Some(child) = current.as_mut()
            && let Ok(Some(exit)) = child.0.try_wait()
        {
            *current = None;
            label.set_text(if exit.success() {
                "Sender stopped."
            } else {
                "Audio ended. Check the network and pacat, then request a new invite."
            });
            b.set_label("Listen");
            e.set_sensitive(true);
        }
        glib::ControlFlow::Continue
    });
    button.connect_clicked(move |b| {
        if player.borrow_mut().take().is_some() {
            b.set_label("Listen");
            entry.set_sensitive(true);
            status.set_text("Stopped.");
            return;
        }
        if !entry.text().trim().starts_with("cpy1/") {
            status.set_text("Paste a cpyshare audio invite from Android.");
            return;
        }
        let Ok(mut process) = start(&entry.text()) else {
            status.set_text("Run ./install.sh to install the companion helper.");
            return;
        };
        let stdout = process.0.stdout.take().unwrap();
        let pid = process.0.id();
        *player.borrow_mut() = Some(process);
        entry.set_text("");
        entry.set_sensitive(false);
        status.set_text("Connecting…");
        b.set_label("Stop listening");
        let weak = Rc::downgrade(&player);
        let info = status.downgrade();
        glib::spawn_future_local(async move {
            let ready = gtk::gio::spawn_blocking(move || {
                BufReader::new(stdout).lines().next().and_then(Result::ok)
            })
            .await;
            if matches!(ready, Ok(Some(ref line)) if line == "Playing")
                && let (Some(p), Some(label)) = (weak.upgrade(), info.upgrade())
                && p.borrow().as_ref().is_some_and(|c| c.0.id() == pid)
            {
                label.set_text("Listening · 48 kHz stereo. Closing this window ends playback.");
            }
        });
    });
    panel
}
