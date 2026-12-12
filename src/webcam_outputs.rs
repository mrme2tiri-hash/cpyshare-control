use serde_json::Value;
use std::io;
use std::process::Command;

fn output_helper() -> io::Result<std::path::PathBuf> {
    Ok(std::path::PathBuf::from(
        std::env::var_os("HOME").ok_or_else(|| io::Error::other("HOME is missing"))?,
    )
    .join(".local/bin/cpyshare-webcam-output"))
}

fn helper(action: &str, id: &str) -> io::Result<Value> {
    crate::sessions::unit(id)?;
    let output = Command::new(output_helper()?).args([action, id]).output()?;
    if !output.status.success() {
        return Err(io::Error::other(format!(
            "Webcam output {action}: {}",
            String::from_utf8_lossy(&output.stderr).trim()
        )));
    }
    serde_json::from_slice(&output.stdout).map_err(io::Error::other)
}

pub(crate) fn prepare_settings(id: &str) -> io::Result<Value> {
    helper("prepare", id)
}

pub(crate) fn resolve(id: &str) -> io::Result<Value> {
    helper("resolve", id)
}

pub(crate) fn ensure(id: &str) -> io::Result<()> {
    let device = crate::profiles::profile_by_id(id)?;
    helper("prepare", id)?;
    let expected = format!("{} Webcam", device.name);
    if crate::webcam_setup::static_camera() {
        let record = resolve(id).map_err(|e| io::Error::other(format!(
            "One webcam per boot on this driver. Reboot and install for this device to switch. {e}"
        )))?;
        if record["static"] != true {
            return Err(io::Error::other("Missing single-camera reservation"));
        }
        return Ok(());
    }
    if let Ok(record) = resolve(id) {
        if record["label"].as_str() == Some(expected.as_str()) {
            return Ok(());
        }
    }
    let output = Command::new("/usr/bin/id").arg("-u").output()?;
    if !output.status.success() {
        return Err(io::Error::other("Cannot determine current user ID"));
    }
    let uid = String::from_utf8_lossy(&output.stdout).trim().to_string();
    uid.parse::<u32>().map_err(io::Error::other)?;

    // This runs in the existing blocking worker, never inside the user service.
    let allocator = allocator().ok_or_else(|| {
        io::Error::other("Webcam helper missing. Run ./install.sh --with-webcam on the PC.")
    })?;
    let authorization = Command::new("/usr/bin/pkexec")
        .args([
            allocator,
            "ensure",
            "--uid",
            &uid,
            "--profile",
            id,
            "--name",
            &device.name,
        ])
        .output()?;
    if !authorization.status.success() {
        return Err(io::Error::other(format!(
            "Webcam provisioning cancelled or failed ({}): {}",
            authorization.status,
            String::from_utf8_lossy(&authorization.stderr).trim()
        )));
    }
    let record = resolve(id)?;
    if record["label"].as_str() != Some(expected.as_str()) {
        return Err(io::Error::other(
            "Allocated output name does not match the device",
        ));
    }
    Ok(())
}

pub(crate) fn allocator() -> Option<&'static str> {
    [
        "/usr/local/libexec/cpyshare-control-v4l2",
        "/usr/local/libexec/tablet-gui-v4l2",
    ]
    .into_iter()
    .find(|p| std::path::Path::new(p).is_file())
}
