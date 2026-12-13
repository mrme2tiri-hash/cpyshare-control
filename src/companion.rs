//! Commands for the one paired profile. All keys, actions and restart targets
//! are chosen here. No shell text, arbitrary ADB requests or paths cross the link.
use crate::{
    dashboard::{LATENCY, QUALITY, has_settings},
    env_get, env_set, microphones, profiles, sessions, webcam_controls as camera, webcams,
    window_preference_flag,
};
use serde_json::{Value, json};
use std::io;

fn preference(command: &str) -> Option<(&'static str, &'static str)> {
    let (name, action) = command.split_once('.')?;
    let key = match name {
        "cursor" => "MOUSE_FREE",
        "fullscreen" => "WINDOW_FULLSCREEN",
        "borderless" => "WINDOW_BORDERLESS",
        "screen" => "DEVICE_SCREEN_ON",
        _ => return None,
    };
    let on = match action {
        "on" => true,
        "off" => false,
        _ => return None,
    };
    Some((
        key,
        if window_preference_flag(key, on) {
            "1"
        } else {
            "0"
        },
    ))
}

fn number(text: &str, min: u32, max: u32) -> bool {
    text.bytes().all(|c| c.is_ascii_digit())
        && text.parse::<u32>().is_ok_and(|n| (min..=max).contains(&n))
}

fn bitrate(text: &str, max: u32) -> bool {
    let (digits, scale) = match text.as_bytes().last() {
        Some(b'k' | b'K') => (&text[..text.len() - 1], 1000),
        Some(b'm' | b'M') => (&text[..text.len() - 1], 1_000_000),
        _ => (text, 1),
    };
    number(digits, 1, max / scale)
}

fn stream_change(command: &str) -> io::Result<Option<Vec<(&'static str, &str)>>> {
    Ok(Some(match command {
        "video.on" => vec![("ENABLE_VIDEO", "1")],
        "video.off" => vec![("ENABLE_VIDEO", "0")],
        "duplicate.on" => vec![("AUDIO_DUP", "1")],
        "duplicate.off" => vec![("AUDIO_DUP", "0")],
        "playback.on" => vec![("ENABLE_AUDIO", "1")],
        "playback.off" => vec![("ENABLE_AUDIO", "0")],
        _ if command.starts_with("sound.") => {
            let Some((rate, buffer)) = command[6..].split_once(',') else {
                return Err(io::Error::other("Missing audio settings"));
            };
            if !bitrate(rate, 1_000_000) || !number(buffer, 0, 5000) {
                return Err(io::Error::other("Check audio bitrate and buffer"));
            }
            vec![("AUDIO_BR", rate), ("AUDIO_BUF", buffer)]
        }
        _ if command.starts_with("picture.") => {
            let parts: Vec<_> = command[8..].split(',').collect();
            if parts.len() != 3
                || !number(parts[0], 0, 16384)
                || !number(parts[1], 0, 240)
                || !bitrate(parts[2], 100_000_000)
            {
                return Err(io::Error::other("Check size, FPS and video bitrate"));
            }
            vec![
                ("MAX_SIZE", parts[0]),
                ("MAX_FPS", parts[1]),
                ("VIDEO_BR", parts[2]),
            ]
        }
        "preset.latency" => LATENCY.to_vec(),
        "preset.quality" => QUALITY.to_vec(),
        _ => {
            let Some(values) = command.strip_prefix("stream.") else {
                return Ok(None);
            };
            let parts: Vec<_> = values.split(',').collect();
            if parts.len() != 5
                || !number(parts[0], 0, 16384)
                || !number(parts[1], 0, 240)
                || !bitrate(parts[2], 100_000_000)
                || !bitrate(parts[3], 1_000_000)
                || !number(parts[4], 0, 5000)
            {
                return Err(io::Error::other(
                    "Check size, FPS, bitrates (such as 4M and 128K) and buffer in ms.",
                ));
            }
            crate::STREAM_FIELDS
                .iter()
                .zip(parts)
                .map(|((_, key, _), v)| (*key, v))
                .collect()
        }
    }))
}

fn camera_change(command: &str, settings: &Value) -> io::Result<Value> {
    let (mut rotation, mut mirror, mut flip) = camera::initial_transform(settings);
    match command {
        "camera.front" | "camera.back" => {
            return Ok(json!({"facing":&command[7..],"camera_id":""}));
        }
        "preview.on" | "preview.off" => return Ok(json!({"preview":command=="preview.on"})),
        "reflect.on" | "reflect.off" => mirror = command == "reflect.on",
        "flip.on" | "flip.off" => flip = command == "flip.on",
        "rotate.0" | "rotate.90" | "rotate.180" | "rotate.270" => {
            rotation = command[7..].parse().unwrap()
        }
        _ => return Err(io::Error::other("Unsupported control.")),
    }
    Ok(
        json!({"orientation":camera::orientation(rotation, mirror, flip),
              "ui_rotation":rotation,"ui_mirror":mirror,"ui_flip":flip}),
    )
}

fn enabled(device: &profiles::DeviceProfile, key: &str) -> bool {
    window_preference_flag(key, device.settings.get(key).is_some_and(|v| v == "1"))
}

fn status(id: &str) -> io::Result<Value> {
    let device = profiles::profile_by_id(id)?;
    let shared = crate::engine::load_env();
    let (state, external) = crate::external::display(id)?;
    let flag = |key| enabled(&device, key);
    let preset = if has_settings(LATENCY) {
        "latency"
    } else if has_settings(QUALITY) {
        "quality"
    } else {
        "custom"
    };
    // Missing capture helpers must never prevent basic mirroring or pairing.
    let config = camera::read_settings(id).ok().flatten().unwrap_or_default();
    let (rotation, reflect, flip) = camera::initial_transform(&config);
    let mut result = json!({
        "name":device.name, "mirror":state.running, "status":state.summary,
        "cursor":flag("MOUSE_FREE"), "fullscreen":flag("WINDOW_FULLSCREEN"),
        "borderless":flag("WINDOW_BORDERLESS"), "screen":flag("DEVICE_SCREEN_ON"),
        "video":env_get("ENABLE_VIDEO").as_deref()!=Some("0"),
        "duplicate":env_get("AUDIO_DUP").is_none_or(|value| value == "1"),
        "floor":crate::volume_floor::enabled(&shared, &device.settings),
        "floorOverride":shared.contains_key(crate::volume_floor::KEY),
        "playback":env_get("ENABLE_AUDIO").as_deref()!=Some("0"),
        "preset":preset, "stream":crate::stream_values(),
        "mic":microphones::companion_active(id).unwrap_or(false),
        "webcamInstalled":crate::webcam_setup::ready(),
        "webcamReady":webcams::companion_ready(id, &device.name),
        "webcam":webcams::companion_active(id).unwrap_or(false),
        "camera":config["facing"].as_str().unwrap_or("front"),
        "rotation":rotation, "reflect":reflect, "flip":flip,
        "preview":config["preview"].as_bool().unwrap_or(false)
    });
    for key in [
        "video",
        "playback",
        "fullscreen",
        "borderless",
        "cursor",
        "screen",
    ] {
        if let Some(value) = external.options.get(key) {
            result[key] = json!(value);
        }
    }
    if external.video() {
        result["status"] = json!(format!(
            "{} · Restart scrcpy to apply video settings",
            state.summary
        ));
    }
    Ok(result)
}

fn warning(message: &str) -> io::Result<Value> {
    Ok(json!({"confirm":message}))
}

fn valid_digest(value: &str) -> bool {
    value.len() == 64 && value.bytes().all(|c| c.is_ascii_hexdigit())
}

// The helper has checked the Android identity on the authorized ADB endpoint.
// Serialize first use with profile edits. Never reassign an existing binding.
pub fn remember(id: &str, usb: &str, digest: &str) -> io::Result<()> {
    if !valid_digest(digest) {
        return Err(io::Error::other("Invalid companion identity."));
    }
    profiles::with_store(|store| {
        let device = store
            .devices
            .iter_mut()
            .find(|p| p.id == id && p.id == store.active_device)
            .ok_or_else(|| io::Error::other("Selected device changed. Reopen Share."))?;
        if device.settings.get("USB").map_or("", String::as_str) != usb
            || device
                .settings
                .get("COMPANION_ID")
                .is_some_and(|saved| saved != digest)
        {
            return Err(io::Error::other(
                "Device identity changed. Check the selected profile.",
            ));
        }
        device.settings.insert("COMPANION_ID".into(), digest.into());
        Ok(())
    })
}

fn matches_profile(device: &profiles::DeviceProfile, id: &str, binding: &str) -> bool {
    if device.id != id || binding.is_empty() {
        return false;
    }
    if let Some(usb) = device.settings.get("USB").filter(|s| !s.is_empty()) {
        return usb == binding;
    }
    valid_digest(binding)
        && device
            .settings
            .get("COMPANION_ID")
            .is_some_and(|saved| saved == binding)
}

pub fn request(id: &str, binding: &str, raw: &str) -> io::Result<Value> {
    sessions::unit(id)?;
    let device = profiles::active_profile()?;
    if !matches_profile(&device, id, binding) {
        return Err(io::Error::other(
            "Selected device changed. Pair again on the PC.",
        ));
    }
    let confirmed = raw.starts_with("confirm.");
    let command = raw.strip_prefix("confirm.").unwrap_or(raw);
    if raw == "webcam.install" {
        if !crate::webcam_setup::ready() {
            crate::webcam_setup::request_review(id)?;
        }
        let mut result = status(id)?;
        result["webcamRequested"] = json!(true);
        return Ok(result);
    }
    if command == "share.install" {
        if !confirmed {
            return warning(
                "Download and install the verified Audio Share server on the paired Linux PC? Playback will stay off.",
            );
        }
        crate::audio_share::install_audio_share().map_err(io::Error::other)?;
        return Ok(json!({"installed":true}));
    }
    if command == "status" {
        return status(id);
    }
    if matches!(command, "floor.on" | "floor.off") {
        // The supervisor reads this per-device setting live, even in audio-only mode.
        crate::volume_floor::save(id, command == "floor.on")?;
        return status(id);
    }
    if command == "mirror.off" {
        crate::external::stop(id)?;
        return status(id);
    }
    let external = crate::external::scan(id)?;
    if external.video() || external.audio() {
        use crate::external::Change;
        let change = match command {
            "recover" if external.video() => Some(Change::Restart),
            "video.off" if external.video() => Some(Change::VideoOff),
            "playback.on" | "playback.off" => Some(Change::Audio(command == "playback.on")),
            "mirror.on" => return status(id),
            _ => None,
        };
        if let Some(change) = change {
            if !confirmed && let Some(note) = change.warning(&external) {
                return warning(note);
            }
            change.apply(id, &external)?;
            return status(id);
        }
    }
    let running = !external.video() && sessions::is_running(id)?;
    let video = env_get("ENABLE_VIDEO").as_deref() != Some("0");
    let audio = env_get("ENABLE_AUDIO").as_deref() != Some("0");
    let screen = enabled(&device, "DEVICE_SCREEN_ON");

    if let Some((key, value)) = preference(command) {
        if (!external.video() || device.settings.contains_key(key))
            && enabled(&device, key) == command.ends_with(".on")
        {
            return status(id);
        }
        let relaunch = running
            && video
            && !(key == "WINDOW_BORDERLESS" && enabled(&device, "WINDOW_FULLSCREEN"));
        if !confirmed && (relaunch || command == "screen.off") {
            let mut effect = String::new();
            if relaunch {
                effect.push_str("scrcpy will reopen the video window. The separate audio stream stays running. ");
            }
            if command == "screen.off" || (!screen && key != "DEVICE_SCREEN_ON") {
                effect.push_str("The device display will go dark when video starts. Use the PC mirror to turn Device screen back on.");
            }
            return warning(effect.trim());
        }
        profiles::update_device_settings(id, &[(key, value)])?;
    } else if let Some(changes) = stream_change(command)? {
        if changes
            .iter()
            .all(|(k, v)| env_get(k).as_deref() == Some(*v))
        {
            return status(id);
        }
        let audio_only = changes
            .iter()
            .all(|(key, _)| profiles::AUDIO_KEYS.contains(key));
        if !audio_only && sessions::running()?.iter().any(|other| other != id) {
            return Err(io::Error::other(
                "Other mirrors are using these shared settings. Change them on the PC.",
            ));
        }
        let next = |key, current| {
            changes
                .iter()
                .find(|(k, _)| *k == key)
                .map_or(current, |(_, v)| *v == "1")
        };
        let next_video = next("ENABLE_VIDEO", video);
        let stop = !next_video && !next("ENABLE_AUDIO", audio);
        let before = crate::video_settings();
        let video_change = ["ENABLE_VIDEO", "MAX_SIZE", "MAX_FPS", "VIDEO_BR"]
            .iter()
            .zip(&before)
            .any(|(key, old)| changes.iter().any(|(k, v)| k == key && *v != old));
        if running && !confirmed && (stop || video_change) {
            return warning(if stop {
                "Video and playback will both be off. This stops the scrcpy session and saves the shared PC settings."
            } else if next_video && !screen {
                "This saves shared PC settings and restarts the entire scrcpy session. The device display will go dark."
            } else {
                "This saves shared PC settings and restarts the entire scrcpy session. Video and playback may pause."
            });
        }
        if audio_only {
            profiles::update_device_settings(id, &changes)?;
        } else {
            for (key, value) in changes {
                env_set(key, value);
                if env_get(key).as_deref() != Some(value) {
                    return Err(io::Error::other("Could not save stream settings."));
                }
            }
        }
        if running {
            if stop {
                sessions::stop(id)?;
            } else if video_change {
                sessions::restart_if_running(id)?;
            }
        }
    } else {
        match command {
            "mirror.on" if !running => {
                if !video && !audio {
                    return Err(io::Error::other(
                        "Enable video or playback before starting.",
                    ));
                }
                if !confirmed && video && !screen {
                    return warning(
                        "Starting scrcpy will turn off the device display. Keep Device screen ON to use the device directly.",
                    );
                }
                sessions::start(id)?;
            }
            "mirror.on" => {}
            "recover" => {
                if !confirmed {
                    return warning(
                        "Restart scrcpy for this device? Video and playback may pause.",
                    );
                }
                sessions::restart_if_running(id)?;
            }
            "mic.on" | "mic.off" | "webcam.on" | "webcam.off" => {
                let on = command.ends_with(".on");
                let mic = command.starts_with("mic.");
                if on && !confirmed {
                    return warning(if mic {
                        "Share this device's microphone with apps on the paired PC?"
                    } else {
                        "Share this device's camera as a webcam on the paired PC?"
                    });
                }
                if mic {
                    microphones::companion_set(id, on)?;
                } else {
                    webcams::companion_set(id, on)?;
                }
            }
            _ => {
                let current = camera::settings(id)?;
                let patch = camera_change(command, &current)?;
                if patch
                    .as_object()
                    .unwrap()
                    .iter()
                    .any(|(k, v)| &current[k] != v)
                {
                    let active = webcams::companion_active(id)?;
                    if command == "preview.on" && !active {
                        return Err(io::Error::other("Turn on Webcam first."));
                    }
                    if active && !confirmed {
                        return warning(if command == "preview.on" {
                            "The scrcpy webcam will restart to show a PC preview, then restart again after 20 seconds. The mirror stays open."
                        } else {
                            "This restarts the scrcpy webcam. The mirror stays open."
                        });
                    }
                    camera::save(id, &patch)?;
                }
            }
        }
    }
    status(id)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn commands_require_the_selected_profile_and_its_usb_or_wireless_identity() {
        let mut device = profiles::DeviceProfile {
            id: "demo".into(),
            name: "Demo".into(),
            settings: Default::default(),
        };
        let hash = "ab".repeat(32);
        assert!(!matches_profile(&device, "demo", ""));
        assert!(!matches_profile(&device, "demo", &hash));
        device.settings.insert("COMPANION_ID".into(), "bad".into());
        assert!(!matches_profile(&device, "demo", "bad"));
        device.settings.insert("COMPANION_ID".into(), hash.clone());
        assert!(matches_profile(&device, "demo", &hash));
        assert!(!matches_profile(&device, "other", &hash));
        assert!(!matches_profile(&device, "demo", &"cd".repeat(32)));
        device.settings.insert("USB".into(), "demo-serial".into());
        assert!(!matches_profile(&device, "demo", &hash));
        assert!(matches_profile(&device, "demo", "demo-serial"));
    }

    #[test]
    fn only_window_preferences_are_writable() {
        for cmd in [
            "ENABLE_AUDIO",
            "shell",
            "USB",
            "mic.on",
            "webcam.on",
            "cursor.on; reboot",
            "cursor.",
        ] {
            assert_eq!(preference(cmd), None);
        }
        for name in ["cursor", "fullscreen", "borderless", "screen"] {
            for (suffix, on) in [("on", true), ("off", false)] {
                let (key, value) = preference(&format!("{name}.{suffix}")).unwrap();
                assert!(profiles::DEVICE_KEYS.contains(&key));
                assert_eq!(window_preference_flag(key, value == "1"), on);
            }
        }
    }
    #[test]
    fn independent_audio_and_video_edits() {
        assert_eq!(
            stream_change("sound.128K,40").unwrap().unwrap(),
            vec![("AUDIO_BR", "128K"), ("AUDIO_BUF", "40")]
        );
        assert_eq!(
            stream_change("picture.800,30,4M").unwrap().unwrap(),
            vec![("MAX_SIZE", "800"), ("MAX_FPS", "30"), ("VIDEO_BR", "4M")]
        );
        assert!(stream_change("sound.128K,5001").is_err());
        assert!(stream_change("picture.800,241,4M").is_err());
    }

    #[test]
    fn validate_all_stream_fields_before_saving() {
        assert_eq!(
            stream_change("stream.800,30,4M,128K,40").unwrap().unwrap(),
            LATENCY
        );
        for bad in [
            "800,30,4M,128K,-1",
            "800,30,4M,128K,100,extra",
            "800,30,4M,0,100",
            "800,30,4M,128K,0\nUSB=x",
            "800,30,4M,1G,100",
        ] {
            assert!(stream_change(&format!("stream.{bad}")).is_err());
        }
    }
    #[test]
    fn camera_transforms_preserve_other_axes() {
        let a = camera_change("rotate.90", &json!({})).unwrap();
        let b = camera_change("reflect.on", &a).unwrap();
        let c = camera_change("flip.on", &b).unwrap();
        assert_eq!(camera::initial_transform(&c), (90, true, true));
        assert!(camera_change("rotate.91", &a).is_err());
        assert!(camera_change("camera_id.3", &a).is_err());
    }
}
