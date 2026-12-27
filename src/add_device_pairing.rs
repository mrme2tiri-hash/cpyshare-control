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

fn unsupported_server(text: &str) -> bool {
    text.to_ascii_lowercase().contains("unknown host service")
}

fn restart_server() -> io::Result<()> {
    for command in ["kill-server", "start-server"] {
        if !adb(&[command], "10s")?.status.success() {
            return Err(io::Error::other(format!(
                "ADB {command} failed. Close other Android tools and restart ADB from the terminal."
            )));
        }
    }
    Ok(())
}

async fn offer_restart(result: &gtk::Label) -> io::Result<()> {
    let Some(parent) = result
        .root()
        .and_then(|root| root.downcast::<gtk::Window>().ok())
    else {
        return Err(io::Error::other(
            "The running ADB server does not support pairing.",
        ));
    };
    if [
        "ADB_SERVER_SOCKET",
        "ANDROID_ADB_SERVER_ADDRESS",
        "ANDROID_ADB_SERVER_PORT",
    ]
    .iter()
    .any(|key| std::env::var_os(key).is_some())
    {
        return Err(io::Error::other(
            "The configured ADB server does not support pairing. Update that server manually.",
        ));
    }
    let dialog = gtk::MessageDialog::builder()
        .transient_for(&parent).modal(true).destroy_with_parent(true)
        .text("Restart the ADB server?")
        .secondary_text("The running ADB server did not recognize wireless pairing. Restarting it with cpyshare’s ADB will disconnect all ADB sessions on this PC, including USB and scrcpy. Close other Android tools first.")
        .build();
    dialog.add_css_class("cpyshare-dialog");
    dialog.add_button("Cancel", gtk::ResponseType::Cancel);
    dialog.add_button("Restart ADB", gtk::ResponseType::Accept);
    dialog.set_default_response(gtk::ResponseType::Cancel);
    let response = dialog.run_future().await;
    dialog.close();
    if response != gtk::ResponseType::Accept {
        return Err(io::Error::other(
            "Pairing failed. The running ADB server does not support pairing. Restart cancelled.",
        ));
    }
    result.set_text("Restarting ADB…");
    gio::spawn_blocking(restart_server)
        .await
        .map_err(|_| io::Error::other("ADB restart task failed."))??;
    Err(io::Error::other(
        "ADB restarted. Open a fresh pairing dialog on Android, enter its new port and code, then press Pair again.",
    ))
}

pub async fn pair_code(result: &gtk::Label, address: String, code: String) -> io::Result<()> {
    let (output, code) =
        gio::spawn_blocking(move || (adb(&["pair", &address, &code], "15s"), code))
            .await
            .map_err(|_| io::Error::other("Pairing task failed unexpectedly."))?;
    let output = output?;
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
        if unsupported_server(&text) {
            return offer_restart(result).await;
        }
        let detail = text.trim().replace(&code, "[redacted]");
        return Err(io::Error::other(if detail.is_empty() {
            "Pairing failed. Check the pairing IP, port and code.".to_string()
        } else {
            format!(
                "Pairing failed: {}",
                detail.lines().take(2).collect::<Vec<_>>().join(" ")
            )
        }));
    }
    Ok(())
}

pub fn connection_address(ip: &str) -> io::Result<Option<String>> {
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
                let outcome = match pair_code(&result, address, secret).await {
                    Ok(()) => gio::spawn_blocking(move || connection_address(&host)).await,
                    Err(error) => Ok(Err(error)),
                };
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
    let automatic = crate::wireless_picker::Port::new(&port);
    let reset = automatic.clone();
    let secret = code.clone();
    ip.connect_changed(move |_| {
        reset.reset();
        secret.set_text("");
    });
    let menu = crate::wireless_picker::menu(&ip, move |text, host| {
        automatic.fill(crate::pairing_fields::unique_port(text, host, "_adb-tls-pairing"));
    });
    address_row.append(&ip);
    address_row.append(&menu);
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
    fn only_prompt_for_incompatible_server() {
        assert!(unsupported_server("adb: error: unknown host service"));
        assert!(!unsupported_server("adb: unknown command pair"));
        assert!(!unsupported_server(
            "Failed: Wrong password or connection was dropped"
        ));
        assert!(!unsupported_server("Connection refused"));
    }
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
