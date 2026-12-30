use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs::{self, OpenOptions};
use std::io::{self, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

pub const AUDIO_KEYS: &[&str] = &["ENABLE_AUDIO", "AUDIO_DUP", "AUDIO_BR", "AUDIO_BUF"];

pub const VIDEO_KEYS: &[&str] = &["ENABLE_VIDEO", "MAX_SIZE", "MAX_FPS", "VIDEO_BR"];

pub fn device_key(key: &str) -> bool {
    DEVICE_KEYS.contains(&key) || AUDIO_KEYS.contains(&key) || VIDEO_KEYS.contains(&key)
}

pub const DEVICE_KEYS: &[&str] = &[
    "DEVICE_SCREEN_ON",
    "AUDIO_FLOOR",
    "USB",
    "COMPANION_ID",
    "DASHBOARD_ID",
    "KEYPAD_ID",
    "WIFI",
    "LAST_CONNECT",
    "LAST_WIFI",
    "WIRELESS_ADDR",
    "LEGACY_ADDR",
    "TRANSPORT_MODE",
    "WINDOW_BORDERLESS",
    "WINDOW_FULLSCREEN",
    "MOUSE_FREE",
];

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct DeviceProfile {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub settings: HashMap<String, String>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct DeviceStore {
    pub version: u32,
    pub active_device: String,
    pub devices: Vec<DeviceProfile>,
}

fn invalid(message: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message.into())
}

pub fn directory() -> io::Result<PathBuf> {
    let home = std::env::var_os("HOME").ok_or_else(|| invalid("HOME is not set"))?;
    Ok(PathBuf::from(home).join(".config/cpyshare-control"))
}

impl DeviceStore {
    pub fn active(&self) -> io::Result<&DeviceProfile> {
        self.devices
            .iter()
            .find(|d| d.id == self.active_device)
            .ok_or_else(|| invalid("Selected device profile does not exist"))
    }

    pub fn rename(&mut self, id: &str, name: &str) -> io::Result<()> {
        let name = name.trim();
        if self.active_device != id {
            return Err(invalid("The selection changed. Reopen Rename device."));
        }
        if name.is_empty() || name.chars().count() > 48 || name.chars().any(char::is_control) {
            return Err(invalid("Use a name with 1 to 48 printable characters."));
        }
        if self
            .devices
            .iter()
            .any(|d| d.id != id && d.name.trim().to_lowercase() == name.to_lowercase())
        {
            return Err(invalid("Another device already uses this name."));
        }
        self.devices
            .iter_mut()
            .find(|d| d.id == id)
            .ok_or_else(|| invalid("Device no longer exists"))?
            .name = name.to_owned();
        Ok(())
    }

    pub fn validate(&self) -> io::Result<()> {
        if self.version != 1 {
            return Err(invalid("Unsupported device-store version"));
        }
        let mut ids = std::collections::HashSet::new();
        for device in &self.devices {
            if device.id.trim().is_empty() || device.name.trim().is_empty() {
                return Err(invalid("Device ID and name must not be empty"));
            }
            if !ids.insert(&device.id) {
                return Err(invalid("Duplicate device profile ID"));
            }
            if device.settings.keys().any(|k| !device_key(k)) {
                return Err(invalid("Unknown device setting"));
            }
        }
        if !self.devices.is_empty() || !self.active_device.is_empty() {
            self.active()?;
        }
        Ok(())
    }

    pub fn load() -> io::Result<Self> {
        let text = fs::read_to_string(directory()?.join("devices.json"))?;
        let store: Self = serde_json::from_str(&text)
            .map_err(|e| invalid(format!("Cannot read device profiles: {e}")))?;
        store.validate()?;
        Ok(store)
    }

    pub fn save(&self) -> io::Result<()> {
        self.validate()?;
        let dir = directory()?;
        fs::create_dir_all(&dir)?;
        let bytes = serde_json::to_vec_pretty(self).map_err(|e| invalid(e.to_string()))?;
        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|e| invalid(e.to_string()))?
            .as_nanos();
        let temp = dir.join(format!(".devices-{}-{stamp}.tmp", std::process::id()));
        let result = (|| {
            let mut file = OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .open(&temp)?;
            file.write_all(&bytes)?;
            file.write_all(b"\n")?;
            file.sync_all()?;
            fs::rename(&temp, dir.join("devices.json"))?;
            Ok(())
        })();
        if result.is_err() {
            let _ = fs::remove_file(&temp);
        }
        result
    }

    pub fn load_or_migrate() -> io::Result<Self> {
        match Self::load() {
            Ok(store) => return Ok(store),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }

        let dir = directory()?;
        fs::create_dir_all(&dir)?;
        let store = Self {
            version: 1,
            active_device: String::new(),
            devices: Vec::new(),
        };
        store.save()?;
        Ok(store)
    }
}

impl DeviceProfile {
    fn set_preference(&mut self, key: &str, value: &str) {
        // Older versions reject unknown profile keys. Turning the opt-in
        // workaround off should leave the profile readable on those builds.
        if key == "AUDIO_FLOOR" && value == "0" {
            self.settings.remove(key);
        } else {
            self.settings.insert(key.into(), value.into());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disabling_the_floor_removes_only_the_new_preference() {
        let mut profile = DeviceProfile {
            id: "demo".into(),
            name: "Demo".into(),
            settings: HashMap::from([("USB".into(), "fixture".into())]),
        };
        let original = profile.settings.clone();
        profile.set_preference("AUDIO_FLOOR", "1");
        assert_eq!(profile.settings["AUDIO_FLOOR"], "1");
        profile.set_preference("AUDIO_FLOOR", "0");
        assert_eq!(profile.settings, original);
    }

    #[test]
    fn rejects_missing_active_device() {
        let store = DeviceStore {
            version: 1,
            active_device: "missing".into(),
            devices: vec![],
        };
        assert!(store.validate().is_err());
    }

    #[test]
    fn profile_json_round_trip() {
        let store = DeviceStore {
            version: 1,
            active_device: "phone".into(),
            devices: vec![DeviceProfile {
                id: "phone".into(),
                name: "Phone".into(),
                settings: HashMap::from([
                    ("USB".into(), "phone-serial".into()),
                    ("TRANSPORT_MODE".into(), "auto".into()),
                ]),
            }],
        };
        store.validate().unwrap();
        let text = serde_json::to_string(&store).unwrap();
        let decoded: DeviceStore = serde_json::from_str(&text).unwrap();
        assert_eq!(decoded.active().unwrap().name, "Phone");
        assert_eq!(decoded.active().unwrap().settings["USB"], "phone-serial");
    }
}

pub fn with_store<T>(operation: impl FnOnce(&mut DeviceStore) -> io::Result<T>) -> io::Result<T> {
    let dir = directory()?;
    fs::create_dir_all(&dir)?;
    let lock = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(dir.join("devices.lock"))?;
    lock.lock()?;

    let mut store = DeviceStore::load_or_migrate()?;
    let result = operation(&mut store)?;
    store.save()?;
    Ok(result)
}

pub fn update_device_settings(device_id: &str, updates: &[(&str, &str)]) -> io::Result<()> {
    if updates.iter().any(|(key, _)| !device_key(key)) {
        return Err(invalid("Unknown device setting"));
    }

    with_store(|store| {
        let device = store
            .devices
            .iter_mut()
            .find(|device| device.id == device_id)
            .ok_or_else(|| invalid("Device profile no longer exists"))?;
        for (key, value) in updates {
            device.set_preference(key, value);
        }
        Ok(())
    })
}

pub fn active_profile() -> io::Result<DeviceProfile> {
    let dir = directory()?;
    fs::create_dir_all(&dir)?;
    let lock = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(dir.join("devices.lock"))?;
    lock.lock()?;
    let store = DeviceStore::load_or_migrate()?;
    Ok(store.active()?.clone())
}

pub fn profile_by_id(id: &str) -> io::Result<DeviceProfile> {
    let dir = directory()?;
    fs::create_dir_all(&dir)?;
    let lock = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(dir.join("devices.lock"))?;
    lock.lock()?;

    let store = DeviceStore::load_or_migrate()?;
    store
        .devices
        .into_iter()
        .find(|device| device.id == id)
        .ok_or_else(|| invalid(format!("Device profile not found: {id}")))
}

#[test]
fn rename_changes_only_selected_display_name() {
    let mut store = DeviceStore {
        version: 1,
        active_device: "a".into(),
        devices: ["a", "b"]
            .into_iter()
            .map(|id| DeviceProfile {
                id: id.into(),
                name: id.into(),
                settings: HashMap::from([("USB".into(), id.into())]),
            })
            .collect(),
    };
    for bad in [" ", " B ", "two\nlines", &"x".repeat(49)] {
        assert!(store.rename("a", bad).is_err());
    }
    assert!(store.rename("b", "wrong").is_err());
    store.rename("a", "  Kitchen 🎵  ").unwrap();
    let active = store.active().unwrap();
    assert_eq!(active.id, "a");
    assert_eq!(active.settings["USB"], "a");
    assert_eq!(active.name, "Kitchen 🎵");
    assert_eq!(store.devices[1].name, "b");
}
