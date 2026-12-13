//! Optional user desktop integration. Neither option starts a mirror.
use crate::on_off;
use gtk::{gio, glib, prelude::*};
use std::fs;
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::process::Command;

const UUID: &str = "panel@cpyshare-control.local";
const LAUNCHER: &str = "local.cpyshare.control.desktop";
const MARKER: &str = "X-Cpyshare-Control-Managed=true";
const MODERN: &str = include_str!("../packaging/gnome/extension.js");
const LEGACY: &str = include_str!("../packaging/gnome/legacy.js");

fn login_file() -> PathBuf {
    glib::user_config_dir().join("autostart").join(LAUNCHER)
}

fn extension_dir() -> PathBuf {
    glib::user_data_dir()
        .join("gnome-shell/extensions")
        .join(UUID)
}

fn set_login(file: &Path, launcher: &Path, enable: bool) -> io::Result<()> {
    if file.is_symlink()
        || (file.exists() && !fs::read_to_string(file)?.lines().any(|l| l == MARKER))
    {
        return Err(io::Error::other(
            "An existing login entry is managed outside cpyshare control.",
        ));
    }
    if !enable {
        if file.exists() {
            fs::remove_file(file)?;
        }
        return Ok(());
    }
    // Reuse the installer's escaped absolute Exec path, including spaces and %.
    let entry = fs::read_to_string(launcher)
        .map_err(|_| io::Error::other("Run ./install.sh to install the desktop launcher first."))?;
    let exec = entry
        .lines()
        .find(|line| line.starts_with("Exec="))
        .ok_or_else(|| io::Error::other("The installed launcher is missing Exec."))?;
    fs::create_dir_all(file.parent().unwrap())?;
    let text = format!(
        "[Desktop Entry]\nType=Application\nName=cpyshare control\n{exec}\nIcon=local.cpyshare.control\nTerminal=false\n{MARKER}\n"
    );
    gio::File::for_path(file)
        .replace_contents(
            text.as_bytes(),
            None,
            false,
            gio::FileCreateFlags::PRIVATE | gio::FileCreateFlags::REPLACE_DESTINATION,
            gio::Cancellable::NONE,
        )
        .map_err(io::Error::other)?;
    Ok(())
}

fn install(dir: &Path, version: u32) -> io::Result<()> {
    let (source, versions) = match version {
        42..=44 => (LEGACY, 42..=44),
        45..=51 => (MODERN, 45..=51),
        _ => {
            return Err(io::Error::other(
                "This extension supports GNOME Shell 42–51.",
            ));
        }
    };
    let metadata = serde_json::json!({
        "uuid":UUID, "name":"cpyshare control", "description":"Open cpyshare control from the top bar.",
        "version":1, "shell-version":versions.map(|v|v.to_string()).collect::<Vec<_>>(),
        "url":"https://github.com/mrme2tiri-hash/cpyshare-control"
    });
    let parent = dir.parent().unwrap();
    fs::create_dir_all(parent)?;
    // Publish a complete extension, never partially overwrite another installation.
    let tmp = parent.join(format!(".cpyshare-{}", glib::uuid_string_random()));
    fs::create_dir(&tmp)?;
    let result = (|| {
        fs::File::create_new(tmp.join("extension.js"))?.write_all(source.as_bytes())?;
        fs::File::create_new(tmp.join("metadata.json"))?
            .write_all(metadata.to_string().as_bytes())?;
        if dir.try_exists()? || dir.is_symlink() {
            return Err(io::Error::other(
                "An extension already exists at this location.",
            ));
        }
        fs::rename(&tmp, dir)
    })();
    if result.is_err() {
        let _ = fs::remove_dir_all(&tmp);
    }
    result
}

fn owned(dir: &Path) -> bool {
    !dir.is_symlink()
        && !dir.join("extension.js").is_symlink()
        && fs::read_to_string(dir.join("extension.js"))
            .is_ok_and(|js| js.starts_with("// Installed by cpyshare control\n"))
}

fn configure(dir: &Path, remove: bool) -> io::Result<String> {
    if !remove && !dir.exists() {
        let version = Command::new("timeout")
            .args(["5s", "gnome-shell", "--version"])
            .env("LC_ALL", "C")
            .output()
            .ok()
            .filter(|o| o.status.success())
            .and_then(|o| {
                String::from_utf8_lossy(&o.stdout)
                    .split_whitespace()
                    .find_map(|s| s.split('.').next()?.parse().ok())
            })
            .ok_or_else(|| {
                io::Error::other(
                    "GNOME Shell was not found. Login startup still works on other desktops.",
                )
            })?;
        install(dir, version)?;
    }
    if !owned(dir) {
        return Err(io::Error::other(
            "This extension folder is not managed by cpyshare control.",
        ));
    }
    let verb = if remove { "disable" } else { "enable" };
    let success = Command::new("timeout")
        .args(["5s", "gnome-extensions", verb, UUID])
        .output()
        .is_ok_and(|o| o.status.success());
    if remove {
        for name in ["metadata.json", "extension.js"] {
            let path = dir.join(name);
            if path.exists() || path.is_symlink() {
                fs::remove_file(path)?;
            }
        }
        if fs::read_dir(dir)?.next().is_none() {
            fs::remove_dir(dir)?;
        }
        return Ok(if success {
            "Extension removed."
        } else {
            "Extension removed. Log out and back in if the icon remains."
        }
        .into());
    }
    Ok("Installed. Log out and back in, then choose Enable in Tools or turn on cpyshare control in GNOME Extensions.".into())
}

fn extension_enabled() -> bool {
    Command::new("timeout")
        .args(["5s", "gnome-extensions", "list", "--enabled"])
        .output()
        .is_ok_and(|o| {
            o.status.success()
                && String::from_utf8_lossy(&o.stdout)
                    .lines()
                    .any(|line| line == UUID)
        })
}

fn update_extension(
    add: gtk::Button,
    remove: gtk::Button,
    info: gtk::Label,
    dir: PathBuf,
    change: Option<bool>,
) {
    add.set_sensitive(false);
    remove.set_sensitive(false);
    glib::spawn_future_local(async move {
        let result = gio::spawn_blocking(move || {
            let message = change.map(|deleting| configure(&dir, deleting)).transpose();
            let installed = owned(&dir);
            (installed, installed && extension_enabled(), message)
        })
        .await;
        match result {
            Ok((installed, enabled, message)) => {
                add.set_label(if enabled {
                    "GNOME extension enabled"
                } else if installed {
                    "Enable GNOME extension"
                } else {
                    "Install GNOME extension"
                });
                add.set_sensitive(!enabled);
                remove.set_visible(installed);
                match message {
                    Err(e)=>info.set_text(&e.to_string()),
                    _ if enabled=>info.set_text("Use the top-bar menu to open the app. If the icon is missing, log out and back in."),
                    Ok(Some(text))=>info.set_text(&text),
                    Ok(None)=>info.set_text("Installed for this account. Enable the extension to show the top-bar menu."),
                }
            }
            Err(_) => {
                info.set_text("Extension setup failed.");
                add.set_sensitive(true);
            }
        }
        remove.set_sensitive(true);
    });
}

pub fn controls() -> gtk::Box {
    let area = gtk::Box::new(gtk::Orientation::Vertical, 8);
    let note = |s: &str| gtk::Label::builder().label(s).xalign(0.).wrap(true).build();
    let heading = note("Desktop");
    heading.add_css_class("heading");
    area.append(&heading);
    let file = login_file();
    let enabled = fs::read_to_string(&file).is_ok_and(|s| {
        s.lines().any(|l| l == MARKER)
            && !s
                .lines()
                .any(|l| matches!(l, "Hidden=true" | "X-GNOME-Autostart-enabled=false"))
    });
    let (buttons, action) = on_off::new("Open app at login", enabled);
    area.append(&crate::control_row("Open app at login", &buttons));
    let login = note("Opens the control panel. Choose a mirror separately under Device.");
    area.append(&login);
    on_off::connect(&action, move |action, on| {
        let launcher = glib::home_dir()
            .join(".local/share/applications")
            .join(LAUNCHER);
        match set_login(&file, &launcher, on) {
            Ok(()) => {
                on_off::set(action, on);
                login.set_text(if on {
                    "The app will open at your next login."
                } else {
                    "App startup is off. Device startup is unchanged."
                });
            }
            Err(e) => login.set_text(&e.to_string()),
        }
    });
    let dir = extension_dir();
    let installed = owned(&dir);
    let info = note(
        "Add a GNOME top-bar shortcut to open or focus the app. Installs only for your account.",
    );
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    let add = gtk::Button::with_label("Install GNOME extension");
    add.set_hexpand(true);
    let remove = gtk::Button::with_label("Remove");
    remove.set_visible(installed);
    if installed {
        update_extension(add.clone(), remove.clone(), info.clone(), dir.clone(), None);
    }
    for (button, deleting) in [(&add, false), (&remove, true)] {
        let (add, remove, info, dir) = (
            add.downgrade(),
            remove.downgrade(),
            info.clone(),
            dir.clone(),
        );
        button.connect_clicked(move |_| {
            let (Some(add), Some(remove)) = (add.upgrade(), remove.upgrade()) else {
                return;
            };
            update_extension(add, remove, info.clone(), dir.clone(), Some(deleting));
        });
    }
    row.append(&add);
    row.append(&remove);
    area.append(&row);
    area.append(&info);
    area
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture() -> PathBuf {
        let path =
            std::env::temp_dir().join(format!("cpyshare test {}", glib::uuid_string_random()));
        fs::create_dir(&path).unwrap();
        path
    }

    #[test]
    fn login_preserves_installed_command_and_removes_only_our_entry() {
        let root = fixture();
        let launcher = root.join(LAUNCHER);
        let file = root.join("autostart").join(LAUNCHER);
        assert!(set_login(&file, &launcher, true).is_err());
        let exec = r#"Exec="/home/space name/100%%/.local/bin/cpyshare-control""#;
        fs::write(&launcher, format!("[Desktop Entry]\n{exec}\n")).unwrap();
        set_login(&file, &launcher, true).unwrap();
        let contents = fs::read_to_string(&file).unwrap();
        assert!(contents.lines().any(|l| l == exec));
        assert!(contents.contains(MARKER));
        assert!(!contents.contains("--supervise"));
        set_login(&file, &launcher, false).unwrap();
        assert!(!file.exists());
        fs::write(&file, "managed elsewhere").unwrap();
        for enable in [false, true] {
            assert!(set_login(&file, &launcher, enable).is_err());
        }
        assert_eq!(fs::read_to_string(&file).unwrap(), "managed elsewhere");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn extension_selects_compatible_loader_and_protects_existing_install() {
        let root = fixture();
        let dir = root.join(UUID);
        assert!(install(&dir, 41).is_err());
        assert!(!dir.exists());
        for version in [42, 44, 45, 50, 51] {
            install(&dir, version).unwrap();
            assert!(owned(&dir));
            let meta: serde_json::Value =
                serde_json::from_slice(&fs::read(dir.join("metadata.json")).unwrap()).unwrap();
            assert_eq!(meta["uuid"], UUID);
            assert!(
                meta["shell-version"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .any(|v| v == &version.to_string())
            );
            let script = fs::read_to_string(dir.join("extension.js")).unwrap();
            assert_eq!(script.contains("export default"), version >= 45);
            assert!(script.contains(LAUNCHER));
            assert!(install(&dir, version).is_err());
            fs::remove_dir_all(&dir).unwrap();
        }
        fs::remove_dir_all(root).unwrap();
    }
}
