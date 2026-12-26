use std::io;
use std::process::Command;

pub(crate) fn systemctl(args: &[&str]) -> io::Result<String> {
    let output = Command::new("systemctl")
        .arg("--user")
        .args(args)
        .output()?;
    if !output.status.success() {
        return Err(io::Error::other(format!(
            "systemctl {} failed: {}",
            args.join(" "),
            String::from_utf8_lossy(&output.stderr).trim()
        )));
    }
    Ok(String::from_utf8_lossy(&output.stdout).trim().to_string())
}

pub fn unit(device_id: &str) -> io::Result<String> {
    if device_id.is_empty()
        || !device_id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Invalid device profile ID",
        ));
    }
    Ok(format!("cpyshare-scrcpy@{device_id}.service"))
}

pub fn running() -> io::Result<Vec<String>> {
    let output = systemctl(&[
        "list-units",
        "--plain",
        "--no-legend",
        "--no-pager",
        "--state=active,activating",
        "cpyshare-scrcpy@*.service",
    ])?;
    Ok(output
        .lines()
        .filter_map(|line| {
            let name = line.split_whitespace().next()?;
            let id = name
                .strip_prefix("cpyshare-scrcpy@")?
                .strip_suffix(".service")?;
            Some(id.to_string())
        })
        .collect())
}

pub fn is_running(device_id: &str) -> io::Result<bool> {
    let name = unit(device_id)?;
    let state = systemctl(&["show", "--property=ActiveState", "--value", &name])?;
    Ok(matches!(state.as_str(), "active" | "activating"))
}

/// Each supervisor publishes its own human-readable status. systemd scopes it
/// to the unit, so concurrent devices never share a process list or status file.
pub fn report(message: &str) {
    use std::os::linux::net::SocketAddrExt;
    use std::os::unix::ffi::OsStrExt;
    use std::os::unix::net::{SocketAddr, UnixDatagram};
    let Some(path) = std::env::var_os("NOTIFY_SOCKET") else {
        return;
    };
    let destination = match path.as_bytes().strip_prefix(b"@") {
        Some(name) => SocketAddr::from_abstract_name(name),
        None => SocketAddr::from_pathname(path),
    };
    if let (Ok(address), Ok(socket)) = (destination, UnixDatagram::unbound()) {
        let _ = socket.set_nonblocking(true);
        let _ = socket.send_to_addr(format!("STATUS={message}").as_bytes(), &address);
    }
}

#[derive(Debug, PartialEq)]
pub struct DisplayState {
    pub running: bool,
    pub summary: String,
}

fn parse_state(properties: &str) -> io::Result<DisplayState> {
    let get = |key: &str| properties.lines().find_map(|line| line.strip_prefix(key));
    let (running, summary) = match get("ActiveState=") {
        Some("active") => (
            true,
            get("StatusText=")
                .filter(|s| !s.is_empty())
                .unwrap_or("Session running"),
        ),
        Some("activating") => (true, "Starting session…"),
        Some("failed") => (false, "Session failed"),
        Some("inactive") => (false, "Session stopped"),
        _ => return Err(io::Error::other("Session changing state…")),
    };
    Ok(DisplayState {
        running,
        summary: summary.into(),
    })
}

pub fn display_state(device_id: &str) -> io::Result<DisplayState> {
    let name = unit(device_id)?;
    let properties = systemctl(&["show", "--property=ActiveState,StatusText", &name])?;
    parse_state(&properties)
}

pub fn start(device_id: &str) -> io::Result<()> {
    crate::profiles::profile_by_id(device_id)?;
    let name = unit(device_id)?;
    systemctl(&["start", &name])?;
    Ok(())
}

pub fn stop(device_id: &str) -> io::Result<()> {
    let name = unit(device_id)?;
    systemctl(&["stop", &name])?;
    Ok(())
}

// Only an explicit session Stop should end independently started capture.
// Internal restarts and preference changes still use stop() above.
pub fn stop_streams(id: &str) -> io::Result<()> {
    let mirror = unit(id)?;
    let mic = format!("cpyshare-mic@{id}.service");
    let webcam = format!("cpyshare-webcam@{id}.service");
    let mut args = vec!["stop", mirror.as_str(), mic.as_str(), webcam.as_str()];
    let link = glib_runtime_link();
    if link["device"].as_str() == Some(id) && link["pin"].as_str() == Some("") {
        args.push("cpyshare-audio-share.service");
    }
    systemctl(&args)?;
    Ok(())
}

fn glib_runtime_link() -> serde_json::Value {
    let path = gtk::glib::user_runtime_dir().join("cpyshare-control-companion/link.json");
    std::fs::read(path)
        .ok()
        .and_then(|b| serde_json::from_slice(&b).ok())
        .unwrap_or_default()
}

pub fn restart_if_running(device_id: &str) -> io::Result<()> {
    if is_running(device_id)? {
        let name = unit(device_id)?;
        systemctl(&["restart", &name])?;
    }
    Ok(())
}

pub fn stop_all() -> io::Result<()> {
    let ids = running()?;
    for id in ids {
        stop(&id)?;
    }
    systemctl(&["stop", "cpyshare-scrcpy.service"])?;
    Ok(())
}

pub fn switch_to(device_id: &str) -> io::Result<()> {
    crate::profiles::profile_by_id(device_id)?;
    unit(device_id)?;
    stop_all()?;
    start(device_id)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_live_session_can_display_its_transport() {
        let props = "StatusText=Mirroring via USB\nActiveState=active";
        assert_eq!(parse_state(props).unwrap().summary, "Mirroring via USB");
        let stopped = parse_state("ActiveState=inactive\nStatusText=Mirroring via USB").unwrap();
        assert!(!stopped.running);
        assert_eq!(stopped.summary, "Session stopped");
        assert!(parse_state("StatusText=Mirroring via USB").is_err());
    }

    #[test]
    fn handles_previous_supervisor_without_notifications() {
        let state = parse_state("ActiveState=active\nStatusText=").unwrap();
        assert!(state.running);
        assert_eq!(state.summary, "Session running");
    }

    #[test]
    fn builds_device_unit_name() {
        assert_eq!(
            unit("sample-device").unwrap(),
            "cpyshare-scrcpy@sample-device.service"
        );
    }

    #[test]
    fn rejects_unsafe_device_ids() {
        for id in [
            "",
            "../tablet",
            "phone/name",
            "phone name",
            "phone.service\n",
        ] {
            assert!(unit(id).is_err());
        }
    }
}

pub fn startup_device() -> io::Result<Option<String>> {
    let store = crate::profiles::DeviceStore::load()?;
    for device in &store.devices {
        let name = unit(&device.id)?;
        let output = Command::new("systemctl")
            .args(["--user", "is-enabled", &name])
            .output()?;
        let state = String::from_utf8_lossy(&output.stdout);
        if state.trim() == "enabled" {
            return Ok(Some(device.id.clone()));
        }
    }
    let output = Command::new("systemctl")
        .args(["--user", "is-enabled", "cpyshare-scrcpy.service"])
        .output()?;
    if String::from_utf8_lossy(&output.stdout).trim() == "enabled"
        && !store.active_device.is_empty()
    {
        return Ok(Some(store.active_device));
    }
    Ok(None)
}

pub fn set_startup_device(device_id: Option<&str>) -> io::Result<()> {
    let selected = match device_id {
        Some(id) => {
            crate::profiles::profile_by_id(id)?;
            Some(unit(id)?)
        }
        None => None,
    };

    if let Some(name) = selected.as_ref() {
        let load_state = systemctl(&["show", "--property=LoadState", "--value", name])?;
        if load_state != "loaded" {
            return Err(io::Error::other(
                "Per-device service template is not installed yet",
            ));
        }
    }

    let listed = systemctl(&["list-unit-files", "--no-legend", "--no-pager"])?;
    for line in listed.lines() {
        let mut columns = line.split_whitespace();
        let Some(name) = columns.next() else {
            continue;
        };
        let state = columns.next().unwrap_or("");
        if name.starts_with("cpyshare-scrcpy@") && name.ends_with(".service") && state == "enabled"
        {
            systemctl(&["disable", name])?;
        }
    }
    systemctl(&["disable", "cpyshare-scrcpy.service"])?;

    if let Some(name) = selected {
        systemctl(&["enable", &name])?;
    }
    Ok(())
}

pub fn remove_device(device_id: &str) -> io::Result<()> {
    let name = unit(device_id)?;
    crate::profiles::with_store(|store| {
        if !store.devices.iter().any(|device| device.id == device_id) {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                "Device profile does not exist",
            ));
        }
        let dir = crate::profiles::directory()?;
        std::fs::copy(
            dir.join("devices.json"),
            dir.join("devices.before-remove.json"),
        )?;

        if glib_runtime_link()["device"].as_str() == Some(device_id) {
            systemctl(&["stop", "cpyshare-companion.service"])?;
        }
        let lease = dir.join("leases").join(format!("{device_id}.json"));
        if let Err(e) = std::fs::remove_file(lease)
            && e.kind() != io::ErrorKind::NotFound
        {
            return Err(e);
        }
        crate::usb_start::forget(device_id)?;
        systemctl(&["disable", "--now", &name])?;
        forget_profile(store, device_id);
        Ok(())
    })?;

    let status = crate::profiles::directory()?.join(format!("status-{device_id}"));
    if let Err(e) = std::fs::remove_file(status)
        && e.kind() != io::ErrorKind::NotFound
    {
        eprintln!("Profile removed, but status cleanup failed: {e}");
    }
    Ok(())
}

fn forget_profile(store: &mut crate::profiles::DeviceStore, id: &str) {
    store.devices.retain(|device| device.id != id);
    if store.active_device == id {
        store.active_device = store
            .devices
            .first()
            .map(|device| device.id.clone())
            .unwrap_or_default();
    }
}

#[test]
fn removal_selects_a_remaining_device_or_returns_to_setup() {
    use crate::profiles::{DeviceProfile, DeviceStore};
    let mut store = DeviceStore {
        version: 1,
        active_device: "second".into(),
        devices: ["first", "second", "third"]
            .into_iter()
            .map(|id| DeviceProfile {
                id: id.into(),
                name: id.into(),
                settings: Default::default(),
            })
            .collect(),
    };
    forget_profile(&mut store, "third");
    assert_eq!(store.active_device, "second");
    forget_profile(&mut store, "second");
    assert_eq!(store.active().unwrap().id, "first");
    forget_profile(&mut store, "first");
    assert!(store.devices.is_empty() && store.active_device.is_empty());
    store.validate().unwrap();
}
