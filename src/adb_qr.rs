use gtk::{gio, glib, prelude::*};
use std::io::{Read, Write};
use std::time::{Duration, Instant};

fn endpoint(text: &str, name: &str, host: &str) -> Option<String> {
    let line = text
        .lines()
        .find(|line| line.split_whitespace().next() == Some(name))?;
    let port = crate::pairing_fields::unique_port(line, host, "_adb-tls-pairing")?;
    crate::pairing_fields::address(host, &port.to_string()).ok()
}

fn pair(address: &str, secret: &str) -> std::io::Result<bool> {
    use std::process::{Command, Stdio};
    // Keep the QR secret out of the process list.
    let mut child = Command::new("/usr/bin/timeout")
        .args(["--kill-after=1s", "15s"])
        .arg(crate::adb_path())
        .args(["pair", address])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let sent = writeln!(child.stdin.take().unwrap(), "{secret}");
    let out = child.wait_with_output()?;
    sent?;
    Ok(out.status.success()
        && String::from_utf8_lossy(&out.stdout)
            .to_lowercase()
            .contains("successfully paired"))
}

pub fn button(ip: &gtk::Entry, result: &gtk::Label) -> gtk::Button {
    let button = gtk::Button::with_label("Pair with QR code");
    let ip = ip.clone();
    let result = result.clone();
    button.connect_clicked(move |b| {
        let host = ip.text().trim().to_owned();
        if crate::pairing_fields::address(&host, "1").is_err() {
            result.set_text("Enter the device IP address first.");
            ip.grab_focus();
            return;
        }
        let Some(parent) = b.root().and_then(|r| r.downcast::<gtk::Window>().ok()) else {return};
        let result = result.clone();
        glib::spawn_future_local(async move {
            let mut random = [0u8; 24];
            if std::fs::File::open("/dev/urandom").and_then(|mut f| f.read_exact(&mut random)).is_err() {
                result.set_text("Could not generate a pairing secret.");
                return;
            }
            let hex = random.iter().map(|b| format!("{b:02x}")).collect::<String>();
            let name = format!("studio-{}", &hex[..16]);
            let secret = hex[16..].to_string();
            let payload = format!("WIFI:T:ADB;S:{name};P:{secret};;");
            let Ok(qr) = qrcodegen::QrCode::encode_text(&payload, qrcodegen::QrCodeEcc::Medium) else {return};
            let dialog = gtk::MessageDialog::builder().transient_for(&parent).modal(true)
                .destroy_with_parent(true).text("Pair with QR code")
                .secondary_text(format!("On {host}, open Wireless debugging → Pair device with QR code. Scan within two minutes. This grants debugging access."))
                .build();
            dialog.add_button("Cancel", gtk::ResponseType::Cancel);
            dialog.connect_response(|d,_| d.hide());
            let image = gtk::DrawingArea::new();
            image.set_size_request(280, 280);
            image.set_draw_func(move |_, cr, w, h| {
                let n = qr.size();
                let scale = w.min(h)/(n+8);
                cr.set_source_rgb(1.,1.,1.);
                let _ = cr.paint();
                cr.translate(((w-scale*n)/2) as f64, ((h-scale*n)/2) as f64);
                cr.set_source_rgb(0.04,0.10,0.18);
                for y in 0..n {
                    for x in 0..n {
                        if qr.get_module(x,y) {
                            cr.rectangle((x*scale) as f64,(y*scale) as f64,scale as f64,scale as f64);
                        }
                    }
                }
                let _ = cr.fill();
            });
            dialog.content_area().append(&image);
            dialog.present();
            let until = Instant::now()+Duration::from_secs(120);
            while dialog.is_visible() && Instant::now()<until {
                let listing = gio::spawn_blocking(|| crate::add_device_pairing::adb(&["mdns","services"], "3s")).await;
                if !dialog.is_visible() || Instant::now()>=until {break}
                if let Ok(Ok(out)) = listing && let Some(address) = endpoint(&String::from_utf8_lossy(&out.stdout), &name, &host) {
                    dialog.close();
                    result.set_text("Pairing…");
                    let ok = gio::spawn_blocking(move || pair(&address,&secret)).await;
                    result.set_text(if matches!(ok,Ok(Ok(true))) {
                        "Paired. Enter the connection port shown in Wireless debugging."
                    } else { "QR pairing failed. Try a new QR or pair with code." });
                    return;
                }
                glib::timeout_future(Duration::from_secs(1)).await;
            }
            if dialog.is_visible() {
                dialog.close();
                result.set_text("QR expired. If discovery is blocked, pair with code.");
            }
        });
    });
    button
}

#[test]
fn qr_requires_matching_instance_and_host() {
    let listing = "studio-test _adb-tls-pairing._tcp. 192.168.1.2:38000";
    assert_eq!(
        endpoint(listing, "studio-test", "192.168.1.2").as_deref(),
        Some("192.168.1.2:38000")
    );
    assert!(endpoint(listing, "studio-test", "192.168.1.3").is_none());
    assert!(endpoint(listing, "studio-old", "192.168.1.2").is_none());
}
