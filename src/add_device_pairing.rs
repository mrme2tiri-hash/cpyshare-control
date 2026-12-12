use gtk::prelude::*;
use gtk::{gio, glib};
use std::cell::RefCell;
use std::io;
use std::process::{Command, Output};
use std::rc::Rc;

fn input(ip: &str, port: &str, code: &str) -> Result<(String, String), &'static str> {
    let address = crate::pairing_fields::address(ip, port)?;
    let code = code.trim();
    if code.len() != 6 || !code.bytes().all(|value| value.is_ascii_digit()) {
        return Err("Enter the six-digit pairing code shown on Android.");
    }
    Ok((address, code.into()))
}

fn adb(args: &[&str], timeout: &str) -> io::Result<Output> {
    Command::new("/usr/bin/timeout")
        .args(["--kill-after=1s", timeout])
        .arg(crate::adb_path())
        .args(args)
        .output()
}

fn pair(ip: &str, address: &str, code: &str) -> io::Result<Option<String>> {
    let output = adb(&["pair", address, code], "15s")?;
    let text = format!(
        "{}\n{}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    if !output.status.success() || !text.to_ascii_lowercase().contains("successfully paired") {
        if output.status.code() == Some(124) || output.status.code() == Some(137) {
            return Err(io::Error::other(
                "Pairing timed out. Reopen Android's pairing-code dialog and try again.",
            ));
        }
        if text.contains("unknown command pair") {
            return Err(io::Error::other(crate::OLD_ADB));
        }
        let detail = text.trim().replace(code, "[redacted]");
        return Err(io::Error::other(if detail.is_empty() {
            "Pairing failed. Check the pairing IP, port and code.".to_string()
        } else {
            format!(
                "Pairing failed: {}",
                detail.lines().take(2).collect::<Vec<_>>().join(" ")
            )
        }));
    }
    let advertised = adb(&["mdns", "services"], "3s")
        .ok()
        .filter(|output| output.status.success())
        .map(|output| String::from_utf8_lossy(&output.stdout).into_owned())
        .unwrap_or_default();
    let ports = crate::pairing_fields::mdns_ports(&advertised, ip, "_adb-tls-connect");
    if let [port] = ports.as_slice() {
        return Ok(Some(
            crate::pairing_fields::address(ip, &port.to_string()).map_err(io::Error::other)?,
        ));
    }
    Ok(None)
}

pub fn row(wireless: &gtk::Entry) -> gtk::Expander {
    let expander = gtk::Expander::new(Some("Pair with code (optional)"));
    let form = gtk::Box::new(gtk::Orientation::Vertical, 6);
    form.set_margin_top(6);
    let ip = gtk::Entry::new();
    ip.set_placeholder_text(Some("Pairing IP"));
    ip.set_width_chars(15);
    ip.set_max_width_chars(15);
    ip.set_hexpand(false);
    let port = gtk::Entry::new();
    port.set_placeholder_text(Some("Pair port"));
    port.set_width_chars(7);
    port.set_max_width_chars(7);
    port.set_hexpand(false);
    port.set_tooltip_text(Some("Use the port in Android's Pair device with pairing code dialog, not the normal connection port."));
    let code = gtk::Entry::new();
    code.set_placeholder_text(Some("6-digit code"));
    code.set_width_chars(10);
    code.set_max_width_chars(10);
    code.set_max_length(6);
    code.set_visibility(false);
    code.set_input_purpose(gtk::InputPurpose::Digits);
    code.set_tooltip_text(Some(
        "Temporary pairing code; never saved to the device profile.",
    ));
    let result = gtk::Label::new(None);
    result.set_xalign(0.0);
    result.set_wrap(true);
    result.set_selectable(true);
    let button = gtk::Button::with_label("Pair");

    let previous_host = Rc::new(RefCell::new(String::new()));
    if let Some((host, _)) = crate::pairing_fields::split(&wireless.text()) {
        ip.set_text(&host);
        previous_host.replace(host);
    }
    {
        let weak_ip = ip.downgrade();
        wireless.connect_changed(move |wireless| {
            let Some(ip) = weak_ip.upgrade() else {
                return;
            };
            let Some((host, _)) = crate::pairing_fields::split(&wireless.text()) else {
                return;
            };
            if ip.text().is_empty() || ip.text().as_str() == previous_host.borrow().as_str() {
                ip.set_text(&host);
            }
            previous_host.replace(host);
        });
    }
    {
        let weak_form = form.downgrade();
        let (ip, port, code, result, wireless) = (
            ip.clone(),
            port.clone(),
            code.clone(),
            result.clone(),
            wireless.clone(),
        );
        button.connect_clicked(move |_| {
            let host = ip.text().trim().to_string();
            let (address, secret) = match input(&host, &port.text(), &code.text()) {
                Ok(value) => value,
                Err(error) => { result.set_text(error); return; }
            };
            let Some(form) = weak_form.upgrade() else { return; };
            form.set_sensitive(false);
            result.set_text("Pairing...");
            let original_wireless = wireless.text().to_string();
            let (weak_form, result, wireless, code) =
                (weak_form.clone(), result.clone(), wireless.clone(), code.clone());
            glib::spawn_future_local(async move {
                let outcome = gio::spawn_blocking(move || pair(&host, &address, &secret)).await;
                let Some(form) = weak_form.upgrade() else { return; };
                if form.root().is_none() { return; }
                form.set_sensitive(true);
                match outcome {
                    Ok(Ok(endpoint)) => {
                        code.set_text("");
                        if let Some(endpoint) = endpoint {
                            if wireless.text().as_str() == original_wireless {
                                wireless.set_text(&endpoint);
                                result.set_text("Paired. Connection address filled; review, then Add & select.");
                            } else {
                                result.set_text("Paired. Review the connection address, then Add & select.");
                            }
                        } else {
                            result.set_text("Paired. Enter the normal connection address above, then Add & select.");
                        }
                    }
                    Ok(Err(error)) => result.set_text(&error.to_string()),
                    Err(_) => result.set_text("Pairing task failed unexpectedly."),
                }
            });
        });
    }
    let address_row = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    address_row.append(&ip);
    address_row.append(&port);
    let code_row = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    code_row.append(&code);
    code_row.append(&button);
    form.append(&address_row);
    form.append(&code_row);
    form.append(&result);
    expander.set_child(Some(&form));
    expander
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn pairing_input_keeps_pairing_port() {
        assert_eq!(
            input("192.0.2.2", "40000", "012345").unwrap(),
            ("192.0.2.2:40000".into(), "012345".into())
        );
    }
    #[test]
    fn rejects_bad_code_or_endpoint() {
        for (ip, port, code) in [
            ("bad", "40000", "012345"),
            ("192.0.2.2", "0", "012345"),
            ("192.0.2.2", "40000", "12345"),
            ("192.0.2.2", "40000", "12a456"),
        ] {
            assert!(input(ip, port, code).is_err());
        }
    }
}
