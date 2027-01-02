//! scrcpy asks SDL for fullscreen before it shows the first frame. Some
//! compositors restore the initial window geometry while mapping the window.
//! Reassert fullscreen once after that transition, scoped to the video PID.
use std::process::Command;
use std::time::{Duration, Instant};

pub fn configure(command: &mut Command, fullscreen: bool) {
    if !fullscreen {
        return;
    }
    command
        .env("SDL_VIDEO_MINIMIZE_ON_FOCUS_LOSS", "0")
        .env("SDL_VIDEO_SYNC_WINDOW_OPERATIONS", "1");
    prefer_decorated_backend(command);
}

pub fn prefer_decorated_backend(command: &mut Command) {
    // Wayland deliberately has no API to resize another client's surface.
    // On a mixed desktop, let SDL3 use XWayland for this window only, with
    // native Wayland as fallback. Respect explicit driver choices.
    if std::env::var_os("DISPLAY").is_some()
        && std::env::var_os("WAYLAND_DISPLAY").is_some()
        && std::env::var_os("SDL_VIDEO_DRIVER").is_none()
        && std::env::var_os("SDL_VIDEODRIVER").is_none()
    {
        command.env("SDL_VIDEO_DRIVER", "x11,wayland");
    }
}

fn video_window(list: &str, pid: u32) -> Option<&str> {
    list.lines().find_map(|line| {
        let mut columns = line.split_whitespace();
        let id = columns.next()?;
        let _desktop = columns.next()?;
        let owner = columns.next()?.parse::<u32>().ok()?;
        let value = u32::from_str_radix(id.strip_prefix("0x")?, 16).ok()?;
        (value != 0 && pid != 0 && owner == pid).then_some(id)
    })
}

pub struct Startup {
    deadline: Instant,
    mapped: Option<(String, Instant)>,
}

impl Startup {
    pub fn for_args(args: &[String]) -> Option<Self> {
        (args.iter().any(|a| a == "--fullscreen") && std::env::var_os("DISPLAY").is_some()).then(
            || Self {
                deadline: Instant::now() + Duration::from_secs(10),
                mapped: None,
            },
        )
    }

    // Only the supervisor that still owns a live child calls this. Never
    // toggle, send keystrokes, match by window title or use the focused window.
    pub fn pending(&mut self, pid: u32) -> bool {
        let now = Instant::now();
        if now >= self.deadline {
            return false;
        }
        let Ok(list) = Command::new("wmctrl").arg("-lp").output() else {
            return false;
        };
        if !list.status.success() {
            // The window manager may not have published _NET_CLIENT_LIST yet.
            return true;
        }
        let text = String::from_utf8_lossy(&list.stdout);
        let Some(id) = video_window(&text, pid) else {
            self.mapped = None;
            return true;
        };
        match &self.mapped {
            Some((previous, mapped_at)) if previous == id => {
                if now.duration_since(*mapped_at) < Duration::from_millis(1500) {
                    return true;
                }
                let _ = Command::new("wmctrl")
                    .args(["-i", "-r", id, "-b", "add,fullscreen"])
                    .output();
                false
            }
            _ => {
                self.mapped = Some((id.into(), now));
                true
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_a_valid_window_of_the_video_child_is_eligible() {
        let list = "0x0081 0 123 machine Same title\n0x0071 2 1234 host Same title\n";
        assert_eq!(video_window(list, 1234), Some("0x0071"));
        assert_eq!(video_window(list, 12), None);
        assert_eq!(video_window("0x0000 1 4 host Untitled", 4), None);
        assert_eq!(video_window(":ACTIVE: 2 4 host Untitled", 4), None);
        assert_eq!(video_window("0x0081 0 0 machine Unknown", 0), None);
    }
    #[test]
    fn audio_and_normal_windows_keep_their_original_driver() {
        let mut normal = Command::new("scrcpy");
        configure(&mut normal, false);
        assert_eq!(normal.get_envs().count(), 0);
        assert!(Startup::for_args(&["--window-borderless".into()]).is_none());
        let mut full = Command::new("scrcpy");
        configure(&mut full, true);
        assert!(
            full.get_envs()
                .any(|(key, value)| key == "SDL_VIDEO_MINIMIZE_ON_FOCUS_LOSS"
                    && value == Some("0".as_ref()))
        );
    }
}
