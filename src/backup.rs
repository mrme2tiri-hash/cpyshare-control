use crate::{
    appearance,
    companion::{bitrate, number},
    profiles::{self, DeviceProfile, DeviceStore},
};
use adw::prelude::*;
use gtk::{ResponseType, glib};
use serde::{Deserialize, Serialize};
use std::{
    fs,
    io::{self, Read, Write},
    os::unix::fs::OpenOptionsExt,
    path::Path,
};

const FORMAT: &str = "cpyshare-linux-1";
const LIMIT: u64 = 2 * 1024 * 1024;
const ADDRESSES: [&str; 5] = [
    "WIFI",
    "LEGACY_ADDR",
    "WIRELESS_ADDR",
    "LAST_WIFI",
    "LAST_CONNECT",
];

#[derive(Serialize, Deserialize)]
struct Backup {
    format: String,
    theme: String,
    profiles: DeviceStore,
}

fn valid(k: &str, v: &str) -> bool {
    match k {
        "USB" => {
            v.len() <= 256
                && !v.starts_with('-')
                && v.bytes()
                    .all(|c| c.is_ascii_alphanumeric() || b"-_.".contains(&c))
        }
        "TRANSPORT_MODE" => matches!(v, "auto" | "usb" | "wifi"),
        "MAX_SIZE" => number(v, 0, 16384),
        "MAX_FPS" => number(v, 0, 240),
        "AUDIO_BUF" => number(v, 0, 5000),
        "AUDIO_BR" => bitrate(v, 1_000_000),
        "VIDEO_BR" => bitrate(v, 100_000_000),
        "WINDOW_BORDERLESS" | "WINDOW_FULLSCREEN" | "MOUSE_FREE" | "DEVICE_SCREEN_ON"
        | "AUDIO_FLOOR" | "AUDIO_DUP" | "ENABLE_VIDEO" | "ENABLE_AUDIO" => matches!(v, "0" | "1"),
        _ if ADDRESSES.contains(&k) => {
            v.is_empty()
                || v.parse::<std::net::SocketAddr>().is_ok_and(|s| {
                    s.port() != 0
                        && !s.ip().is_loopback()
                        && !s.ip().is_unspecified()
                        && !s.ip().is_multicast()
                })
        }
        _ => false,
    }
}

fn portable(
    mut profiles: DeviceStore,
    defaults: &std::collections::HashMap<String, String>,
    theme: &str,
) -> Backup {
    for p in &mut profiles.devices {
        p.settings
            .retain(|k, _| !matches!(k.as_str(), "COMPANION_ID" | "DASHBOARD_ID" | "KEYPAD_ID"));
        for &key in profiles::VIDEO_KEYS.iter().chain(profiles::AUDIO_KEYS) {
            if let Some(value) = defaults.get(key) {
                p.settings
                    .entry(key.into())
                    .or_insert_with(|| value.clone());
            }
        }
    }
    Backup {
        format: FORMAT.into(),
        theme: theme.into(),
        profiles,
    }
}

impl Backup {
    fn check(&self) -> io::Result<()> {
        self.profiles.validate()?;
        if self.format != FORMAT
            || !appearance::THEMES.contains(&self.theme.as_str())
            || self.profiles.devices.len() > 500
            || self.profiles.devices.iter().any(|d| {
                d.name.trim().is_empty()
                    || d.name.chars().count() > 48
                    || d.name.chars().any(char::is_control)
                    || d.settings.iter().any(|(k, v)| !valid(k, v))
            })
        {
            return Err(io::Error::other(
                "Unsupported backup or invalid device settings.",
            ));
        }
        Ok(())
    }
    fn merge(&self, store: &mut DeviceStore) -> usize {
        let stamp = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let first = store.devices.is_empty();
        let mut count = 0;
        for (i, p) in self.profiles.devices.iter().enumerate() {
            if store.devices.iter().any(|other| overlaps(p, other)) {
                continue;
            }
            // New IDs cannot inherit leases, services or permissions from an old installation.
            let id = format!("device-{stamp}-{i}");
            if store.devices.is_empty() || (first && p.id == self.profiles.active_device) {
                store.active_device = id.clone();
            }
            store.devices.push(DeviceProfile { id, ..p.clone() });
            count += 1;
        }
        count
    }
}

fn overlaps(a: &DeviceProfile, b: &DeviceProfile) -> bool {
    a.name.trim().to_lowercase() == b.name.trim().to_lowercase()
        || a.settings
            .get("USB")
            .is_some_and(|s| !s.is_empty() && b.settings.get("USB") == Some(s))
        || ADDRESSES
            .iter()
            .filter_map(|k| a.settings.get(*k))
            .any(|v| !v.is_empty() && ADDRESSES.iter().any(|k| b.settings.get(*k) == Some(v)))
}

fn export(path: &Path) -> io::Result<()> {
    let data = portable(
        DeviceStore::load_or_migrate()?,
        &crate::engine::load_env(),
        appearance::THEMES[appearance::selected()],
    );
    data.check()?;
    let bytes = serde_json::to_vec_pretty(&data)?;
    if bytes.len() as u64 > LIMIT {
        return Err(io::Error::other("Backup too large."));
    }
    let mut file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(path)?;
    file.write_all(&bytes)?;
    file.sync_all()
}
fn read(path: &Path) -> io::Result<Backup> {
    if !path.is_file() {
        return Err(io::Error::other("Choose a local backup file."));
    }
    let mut bytes = Vec::new();
    fs::File::open(path)?
        .take(LIMIT + 1)
        .read_to_end(&mut bytes)?;
    if bytes.len() as u64 > LIMIT {
        return Err(io::Error::other("Backup too large."));
    }
    let data: Backup = serde_json::from_slice(&bytes)?;
    data.check()?;
    Ok(data)
}

async fn choose(win: &gtk::Window, save: bool) -> io::Result<()> {
    let chooser = gtk::FileChooserNative::new(
        Some(if save {
            "Save a new private backup"
        } else {
            "Restore a trusted backup"
        }),
        Some(win),
        if save {
            gtk::FileChooserAction::Save
        } else {
            gtk::FileChooserAction::Open
        },
        None,
        None,
    );
    if save {
        let stamp = glib::DateTime::now_local()
            .and_then(|d| d.format("%Y-%m-%d-%H%M%S"))
            .map_err(|_| io::Error::other("Clock unavailable"))?;
        chooser.set_current_name(&format!("cpyshare-linux-{stamp}.json"));
    }
    if chooser.run_future().await != ResponseType::Accept {
        return Ok(());
    }
    let path = chooser
        .file()
        .and_then(|f| f.path())
        .ok_or_else(|| io::Error::other("Choose a local file."))?;
    let message = if save {
        export(&path)?;
        "Backup saved. Keep it private.".to_string()
    } else {
        let data = read(&path)?;
        let description = format!(
            "{} profiles · {} theme. Existing names, serials and addresses will be skipped. Pair new devices again.",
            data.profiles.devices.len(),
            data.theme
        );
        let confirm = gtk::MessageDialog::builder()
            .transient_for(win)
            .modal(true)
            .text("Restore this backup?")
            .secondary_text(description)
            .build();
        confirm.add_button("Cancel", ResponseType::Cancel);
        confirm.add_button("Restore", ResponseType::Accept);
        let answer = confirm.run_future().await;
        confirm.close();
        if answer != ResponseType::Accept {
            return Ok(());
        }
        let n = profiles::with_store(|store| Ok(data.merge(store)))?;
        fs::write(profiles::directory()?.join("theme"), data.theme).map_err(|_| {
            io::Error::other("Profiles restored, but the theme could not be saved. Reopen the app.")
        })?;
        if let Some(app) = win.application().and_downcast::<adw::Application>() {
            appearance::apply(appearance::selected());
            crate::dashboard::show(&app);
            win.close();
            if let Some(window) = app.active_window() {
                notice(&window, &format!("Restored theme and added {n} profiles."));
            }
            return Ok(());
        }
        format!("Added {n} profiles. Reopen cpyshare to refresh your devices and theme.")
    };
    notice(win, &message);
    Ok(())
}
fn notice(win: &gtk::Window, message: &str) {
    let dialog = gtk::MessageDialog::builder()
        .transient_for(win)
        .modal(true)
        .text(message)
        .buttons(gtk::ButtonsType::Close)
        .build();
    dialog.connect_response(|d, _| d.close());
    dialog.present();
}
pub fn button() -> gtk::MenuButton {
    let pop = gtk::Popover::new();
    let menu = gtk::MenuButton::builder()
        .label("Backup")
        .direction(gtk::ArrowType::Up)
        .popover(&pop)
        .build();
    menu.add_css_class("cp-theme");
    menu.set_tooltip_text(Some("Back up or restore profiles and theme"));
    let row = gtk::Box::new(gtk::Orientation::Vertical, 4);
    row.set_homogeneous(true);
    for (title, save) in [("Back up profiles", true), ("Restore profiles", false)] {
        let button = gtk::Button::with_label(title);
        let popup = pop.downgrade();
        let parent = menu.downgrade();
        button.connect_clicked(move |_| {
            if let Some(p) = popup.upgrade() {
                p.popdown();
            }
            let Some(b) = parent.upgrade() else { return };
            if let Some(win) = b.root().and_then(|r| r.downcast::<gtk::Window>().ok()) {
                glib::spawn_future_local(async move {
                    if let Err(e) = choose(&win, save).await {
                        notice(&win, &e.to_string());
                    }
                });
            }
        });
        row.append(&button);
    }
    pop.set_child(Some(&row));
    menu
}

#[cfg(test)]
mod tests {
    use super::*;
    fn sample() -> DeviceStore {
        serde_json::from_str(r#"{"version":1,"active_device":"phone","devices":[
 {"id":"phone","name":"Phone","settings":{"USB":"abc","COMPANION_ID":"secret","DASHBOARD_ID":"secret","KEYPAD_ID":"secret","MAX_FPS":"60"}},
 {"id":"tab","name":"Tablet","settings":{"WIFI":"192.168.1.5:5555"}}
 ]}"#).unwrap()
    }
    #[test]
    fn portable_round_trip() {
        let data = portable(sample(), &Default::default(), "Blue");
        let encoded = serde_json::to_string(&data).unwrap();
        assert!(!encoded.contains("secret"));
        let b: Backup = serde_json::from_str(&encoded).unwrap();
        b.check().unwrap();
        let mut store = DeviceStore {
            version: 1,
            active_device: String::new(),
            devices: vec![],
        };
        assert_eq!(b.merge(&mut store), 2);
        assert_ne!(store.active_device, "phone");
        assert_eq!(store.active().unwrap().settings["MAX_FPS"], "60");
        assert_eq!(b.merge(&mut store), 0);
        store.validate().unwrap();
    }
    #[test]
    fn rejects_privileges_and_bad_values() {
        for (k, v) in [
            ("KEYPAD_ID", "1"),
            ("DASHBOARD_ID", "1"),
            ("COMPANION_ID", "1"),
            ("USB", "--help"),
            ("WIFI", "localhost:4444"),
            ("MAX_FPS", "999"),
        ] {
            let mut b = portable(sample(), &Default::default(), "Blue");
            b.profiles.devices[0].settings.insert(k.into(), v.into());
            assert!(b.check().is_err());
        }
    }
    #[test]
    fn preserve_existing_profiles() {
        let mut store = sample();
        store.devices[0].name = "Primary".into();
        store.devices[1]
            .settings
            .insert("LEGACY_ADDR".into(), "192.168.1.5:5555".into());
        store.devices[1].name = "Secondary".into();
        assert_eq!(
            portable(sample(), &Default::default(), "Blue").merge(&mut store),
            0
        );
        assert_eq!(store.active().unwrap().name, "Primary");
        assert_eq!(store.active().unwrap().settings["COMPANION_ID"], "secret");
    }
}
