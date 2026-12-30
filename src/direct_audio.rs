//! Single-use Android audio receiver. No ADB profile or pairing required.
use gtk::{glib, prelude::*};
use std::cell::RefCell;
use std::io::{BufRead, BufReader, Write};
use std::process::{Child, Command, Stdio};
use std::rc::Rc;
use std::time::Duration;

struct Player(Child, Option<crate::mpris::Player>);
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
        None,
    );
    writeln!(child.0.stdin.as_mut().unwrap(), "{}", invite.trim())?;
    Ok(child)
}

pub fn receiver() -> gtk::Expander {
    let panel = gtk::Expander::new(Some("Receive Android audio over Wi-Fi or VPN"));
    let body = gtk::Box::new(gtk::Orientation::Vertical, 8);
    let status = gtk::Label::builder().wrap(true).xalign(0.)
        .label("On Android choose Audio streaming → Share → Start sharing. Paste its private invite here. Use your own trusted network.").build();
    let entry = gtk::Entry::builder()
        .visibility(false)
        .max_length(160)
        .placeholder_text("Paste one-time invite")
        .build();
    let button = gtk::Button::with_label("Listen");
    crate::appearance::session_action(&button, false);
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
            crate::appearance::session_action(&b, false);
            e.set_sensitive(true);
        }
        glib::ControlFlow::Continue
    });
    button.connect_clicked(move |b| {
        if player.borrow_mut().take().is_some() {
            b.set_label("Listen");
            crate::appearance::session_action(b, false);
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
        crate::appearance::session_action(b, true);
        let weak = Rc::downgrade(&player);
        let info = status.downgrade();
        glib::spawn_future_local(async move {
            let ready = gtk::gio::spawn_blocking(move || {
                BufReader::new(stdout).lines().next().and_then(Result::ok)
            })
            .await;
            if let Ok(Some(line)) = ready
                && let (Some(p), Some(label)) = (weak.upgrade(), info.upgrade())
                && let Some(child) = p.borrow_mut().as_mut().filter(|c| c.0.id() == pid)
            {
                if line == "Playing remote" && let Some(pipe) = child.0.stdin.take() {
                    child.1 = Some(crate::mpris::Player::start(
                        "Android audio", crate::mpris::Target::Invite(pipe),
                    ));
                }
                label.set_text("Listening · 48 kHz stereo. Closing this window ends playback.");
            }
        });
    });
    panel
}

fn helper() -> Command {
    Command::new(glib::home_dir().join(".local/bin/cpyshare-bridge"))
}

#[derive(serde::Deserialize)]
struct Sources {
    saved: Option<String>,
    devices: Vec<String>,
    addresses: Vec<String>,
}

pub fn bridge() -> gtk::Expander {
    let panel = gtk::Expander::new(Some("PC audio bridge"));
    let body = gtk::Box::new(gtk::Orientation::Vertical, 8);
    panel.set_child(Some(&body));
    let hint = gtk::Label::builder().wrap(true).xalign(0.).label(
        "Wake the sharing device and authorize ADB. Stop other captures first. Its speakers may mute. ADB on port 5555 is unencrypted. Use only a private network you trust. Keep open for the initial stream.").build();
    body.append(&hint);
    let form = gtk::Box::new(gtk::Orientation::Vertical, 6);
    body.append(&form);
    let refresh = gtk::Button::with_label("Refresh authorized ADB sources");
    let source = gtk::ComboBoxText::new();
    let route = gtk::ComboBoxText::new();
    for (id, name) in [
        ("ask", "Let Android choose speakers"),
        ("phone", "Android only"),
        ("both", "Android + PC speakers"),
        ("pc", "PC speakers only"),
    ] {
        route.append(Some(id), name);
    }
    route.set_active(Some(0));
    let ip = gtk::Entry::builder()
        .placeholder_text("PC LAN or VPN IPv4 address")
        .build();
    let remember = gtk::CheckButton::with_label("Remember one listening device until revoked");
    let show_tv = gtk::CheckButton::with_label("Show private QR on sharing device");
    let forget = gtk::Button::with_label("Revoke saved bridge");
    forget.set_visible(false);
    let keep =
        gtk::CheckButton::with_label("Keep source speakers on (Android 13+, supported apps)");
    keep.set_visible(false);
    let duplicate = keep.clone();
    let address = ip.clone();
    let options = (remember.clone(), show_tv.clone());
    route.connect_changed(move |r| {
        let id = r.active_id();
        duplicate.set_visible(id.as_deref() != Some("ask"));
        let remote = id.as_deref() != Some("pc");
        address.set_sensitive(remote);
        options.0.set_sensitive(id.as_deref() == Some("ask"));
        options.1.set_sensitive(remote);
    });
    form.append(&refresh);
    form.append(&source);
    form.append(&route);
    form.append(&keep);
    form.append(&gtk::Label::new(Some("PC address for Android listeners")));
    form.append(&ip);
    let addresses = gtk::Label::builder().wrap(true).selectable(true).build();
    addresses.add_css_class("dim-label");
    addresses.set_visible(false);
    form.append(&addresses);
    form.append(&show_tv);
    form.append(&remember);
    let note = gtk::Label::builder().wrap(true).xalign(0.).label(
        "The first listening device to connect can start audio until revoked. Keep the code private. Showing it on the sharing device over legacy ADB exposes it to network eavesdroppers.").build();
    remember
        .bind_property("active", &note, "visible")
        .sync_create()
        .build();
    form.append(&note);
    form.append(&forget);
    let status = gtk::Label::builder().wrap(true).xalign(0.).build();
    let start = gtk::Button::with_label("Start bridge");
    crate::appearance::session_action(&start, false);
    body.append(&start);
    let restart = gtk::Button::with_label("Restart bridge audio");
    restart.set_visible(false);
    body.append(&restart);
    body.append(&status);
    let qr = gtk::Picture::new();
    let copy = gtk::Button::with_label("Copy private invite");
    copy.set_visible(false);
    body.append(&qr);
    body.append(&copy);
    let secret = Rc::new(RefCell::new(String::new()));
    let value = secret.clone();
    copy.connect_clicked(move |b| b.clipboard().set_text(&value.borrow()));

    let renew = refresh.downgrade();
    let message = status.clone();
    forget.connect_clicked(move |b| {
        let (button, refresh, status) = (b.clone(), renew.clone(), message.clone());
        button.set_sensitive(false);
        glib::spawn_future_local(async move {
            let ok = gtk::gio::spawn_blocking(|| {
                helper().arg("--forget").status().is_ok_and(|s| s.success())
            })
            .await;
            button.set_sensitive(true);
            if matches!(ok, Ok(true)) {
                if let Some(refresh) = refresh.upgrade() {
                    refresh.emit_clicked();
                }
            } else {
                status.set_text("Could not revoke. Check the user service.");
            }
        });
    });
    let revoke = forget.clone();
    let persist = remember.clone();
    let fields = (
        source.clone(),
        ip.clone(),
        status.clone(),
        start.downgrade(),
    );
    refresh.connect_clicked(move |b| {
        let (source, ip, status, start) = fields.clone();
        let addresses = addresses.clone();
        addresses.set_visible(false);
        let (forget, remember) = (revoke.clone(), persist.clone());
        let button = b.clone();
        button.set_sensitive(false);
        if let Some(s) = start.upgrade() {
            s.set_sensitive(false);
        }
        status.set_text("Checking ADB…");
        glib::spawn_future_local(async move {
            let result = gtk::gio::spawn_blocking(|| {
                let out = helper().arg("--list").output().ok()?;
                serde_json::from_slice::<Sources>(&out.stdout).ok()
            })
            .await;
            button.set_sensitive(true);
            if let Some(s) = start.upgrade() {
                s.set_sensitive(true);
            }
            let previous = source.active_text();
            source.remove_all();
            if let Ok(Some(list)) = result {
                forget.set_visible(list.saved.is_some());
                remember.set_visible(list.saved.is_none());
                if let Some(serial) = &list.saved {
                    remember.set_active(false);
                    forget.set_label(&format!("Revoke bridge · {serial}"));
                }
                for serial in &list.devices {
                    source.append(Some(serial), serial);
                }
                if list.devices.len() == 1 {
                    source.set_active(Some(0));
                } else {
                    source.set_active_id(previous.as_deref().or(list.saved.as_deref()));
                }
                addresses.set_text(&list.addresses.join("  ·  "));
                addresses.set_visible(list.addresses.len() > 1);
                if ip.text().is_empty()
                    && let Some(addr) = list.addresses.first()
                {
                    ip.set_text(addr);
                }
                status.set_text(if list.saved.is_some() {
                    "Saved. On the listening device, open Audio streaming → Listen → ADB mode → Via PC bridge."
                } else if list.devices.is_empty() {
                    "No authorized source. Connect with adb, then refresh."
                } else {
                    "Select the source and verify the PC address."
                });
            } else {
                status.set_text("Check adb and reinstall the bridge with ./install.sh.");
            }
        });
    });
    let initial = refresh.downgrade();
    panel.connect_expanded_notify(move |p| {
        if p.is_expanded()
            && let Some(b) = initial.upgrade()
            && b.is_sensitive()
        {
            b.emit_clicked();
        }
    });
    // Closing stdin asks the helper to release only its own scrcpy process.
    let pipe = Rc::new(RefCell::new(None::<std::process::ChildStdin>));
    let stream = Rc::downgrade(&pipe);
    restart.connect_clicked(move |b| {
        if let Some(pipe) = stream.upgrade()
            && let Some(input) = pipe.borrow_mut().as_mut()
            && input.write_all(b"R").is_ok()
        {
            b.set_sensitive(false);
        }
    });
    start.connect_clicked(move |b| {
        if let Some(mut input)=pipe.borrow_mut().take(){
            if restart.is_visible() {let _=input.write_all(b"S");}
            restart.set_visible(false);
            b.set_sensitive(false);
            status.set_text("Stopping…");
            return;
        }
        let Some(serial)=source.active_text() else {status.set_text("Select an authorized source first."); return;};
        let mut cmd=helper();
        if remember.is_visible() && remember.is_sensitive() && remember.is_active(){cmd.arg("--remember");}
        if keep.is_visible() && keep.is_active(){cmd.arg("--duplicate");}
        if show_tv.is_sensitive() && show_tv.is_active(){cmd.arg("--show-tv");}
        let Ok(mut child)=cmd.arg("--gui").arg(format!("--serial={serial}"))
            .arg(format!("--route={}",route.active_id().unwrap()))
            .arg(format!("--bind={}",ip.text().trim()))
            .stdin(Stdio::piped()).stdout(Stdio::piped()).spawn() else {
            status.set_text("Install the bridge with ./install.sh.");return;
        };
        *pipe.borrow_mut()=child.stdin.take();
        form.set_sensitive(false);
        b.set_label("Stop bridge");
        crate::appearance::session_action(b, true);
        status.set_text("Checking source…");
        let (tx,rx)=std::sync::mpsc::channel();
        std::thread::spawn(move || {
            for line in BufReader::new(child.stdout.take().unwrap()).lines().map_while(Result::ok) {
                if tx.send(line).is_err(){break;}
            }
            let _=child.wait();
        });
        let weak=b.downgrade();
        let refresh=refresh.downgrade();
        let (pipe,status,form,secret,qr,copy)=(Rc::downgrade(&pipe),status.clone(),form.clone(),secret.clone(),qr.clone(),copy.clone());
        let restart=restart.clone();
        let mut failed=false;
        glib::timeout_add_local(Duration::from_millis(150),move ||{
            let (Some(b),Some(pipe))=(weak.upgrade(),pipe.upgrade()) else {return glib::ControlFlow::Break;};
            let clear=||{
                secret.borrow_mut().clear();
                copy.set_visible(false);
                qr.set_pixbuf(None);
            };
            loop {
                match rx.try_recv(){
                    Ok(line) if line.starts_with("cpy1/") || line.starts_with("cpyb/") || line.starts_with("cpyr/")=>{
                        *secret.borrow_mut()=line;
                        copy.set_visible(true);
                        status.set_text("In Audio streaming → Listen, scan or paste this private invite within two minutes and tap Connect.");
                    }
                    Ok(line) if line.starts_with("QR ")=>{
                        let loader=gtk::gdk_pixbuf::PixbufLoader::new();
                        if loader.write(&glib::base64_decode(&line[3..])).is_ok() && loader.close().is_ok(){
                            qr.set_pixbuf(loader.pixbuf().as_ref());
                        }
                    }
                    Ok(line) if line.starts_with("Playing ") || line.starts_with("Error ")=>{
                        clear();
                        failed=line.starts_with("Error ");
                        restart.set_visible(!failed);
                        restart.set_sensitive(!failed);
                        status.set_text(&line);
                    }
                    Ok(line) if line.starts_with("Sharing device unavailable") || line.starts_with("TV unavailable")=>status.set_text(&line),
                    Ok(_)=>(),
                    Err(std::sync::mpsc::TryRecvError::Empty)=>return glib::ControlFlow::Continue,
                    Err(_)=>{
                        clear();
                        restart.set_visible(false);
                        pipe.borrow_mut().take();
                        form.set_sensitive(true);
                        b.set_sensitive(true);
                        b.set_label("Start bridge");
                        crate::appearance::session_action(&b, false);
                        if !failed && let Some(refresh)=refresh.upgrade(){refresh.emit_clicked();}
                        return glib::ControlFlow::Break;
                    }
                }
            }
        });
    });
    panel
}
