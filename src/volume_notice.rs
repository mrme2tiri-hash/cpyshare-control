//! One read-only playback reminder for the lifetime of a device supervisor.
use crate::engine;
use gtk::{gio, glib, prelude::*};
use std::collections::HashMap;
use std::path::PathBuf;
use std::process::Command;
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Cause {
    Stream,
    Output,
    Android,
}

fn check(id: &str, serial: &str, check_android: bool) -> Option<Cause> {
    let helper = PathBuf::from(std::env::var_os("HOME")?).join(".local/bin/cpyshare-companion");
    if !helper.is_file()
        || (std::env::var_os("DBUS_SESSION_BUS_ADDRESS").is_none()
            && !PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR")?)
                .join("bus")
                .exists())
    {
        return None;
    }
    let zero = check_android && engine::volume_index(serial) == Some(0);
    let out = Command::new("timeout")
        .args(["--kill-after=1s", "6s"])
        .arg(helper)
        .args(["playback-check", id, if zero { "signal" } else { "volume" }])
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    match out.stdout.as_slice() {
        b"stream\n" => Some(Cause::Stream),
        b"output\n" => Some(Cause::Output),
        b"silent\n" if zero && engine::volume_index(serial) == Some(0) => Some(Cause::Android),
        _ => None,
    }
}

fn notify(cause: Cause, locked: bool) -> Result<(), glib::Error> {
    let message = match cause {
        Cause::Stream => {
            "Device → PC is muted or at zero. Raise its volume in Device settings → Audio or in the companion’s Audio section."
        }
        Cause::Output => {
            "The PC output is muted or at zero. Raise the output volume in Linux sound settings."
        }
        Cause::Android if locked => {
            "No sound at zero? Raise Android media volume one step. The PC’s shared AUDIO_FLOOR setting is off."
        }
        Cause::Android => {
            "No sound at zero? Raise Android media volume one step or enable Keep volume above 0 in Device settings → Audio or the companion’s Audio section. The device may be audible."
        }
    };
    let bus = gio::bus_get_sync(gio::BusType::Session, None::<&gio::Cancellable>)?;
    let hints = HashMap::from([("desktop-entry", "local.cpyshare.control".to_variant())]);
    let args = (
        "cpyshare control",
        0u32,
        "local.cpyshare.control",
        "Device audio is silent",
        message,
        Vec::<String>::new(),
        hints,
        8000i32,
    )
        .to_variant();
    bus.call_sync(
        Some("org.freedesktop.Notifications"),
        "/org/freedesktop/Notifications",
        "org.freedesktop.Notifications",
        "Notify",
        Some(&args),
        None,
        gio::DBusCallFlags::NONE,
        2500,
        None::<&gio::Cancellable>,
    )?;
    Ok(())
}

#[derive(Default)]
pub struct Session {
    sent: bool,
    stream: Option<(u32, bool)>,
    candidate: Option<Cause>,
    pending: Option<JoinHandle<Option<Cause>>>,
    next: Option<Instant>,
}

impl Session {
    fn select(&mut self, stream: Option<(u32, bool)>) {
        if self.stream != stream {
            // Forget a stale worker, but keep the cap across audio restarts,
            // changed settings and USB/Wi-Fi handovers.
            self.stream = stream;
            self.pending = None;
            self.candidate = None;
            self.next = Some(Instant::now() + Duration::from_secs(4));
        }
    }

    fn observe(&mut self, result: Option<Cause>) -> Option<Cause> {
        if !self.sent && result.is_some() && self.candidate == result {
            self.sent = true;
            return result;
        }
        self.candidate = result;
        self.next =
            Some(Instant::now() + Duration::from_secs(if result.is_some() { 2 } else { 10 }));
        None
    }

    pub fn poll(&mut self, id: &str, serial: &str, stream: Option<(u32, bool)>, locked: bool) {
        if self.sent {
            return;
        }
        self.select(stream);
        let Some((_, check_android)) = stream else {
            return;
        };
        if self.pending.as_ref().is_some_and(|job| job.is_finished()) {
            let result = self.pending.take().unwrap().join().ok().flatten();
            if let Some(cause) = self.observe(result) {
                thread::spawn(move || {
                    if let Err(e) = notify(cause, locked) {
                        eprintln!("Playback notification unavailable: {e}");
                    }
                });
            }
        } else if self.pending.is_none() && self.next.is_some_and(|t| Instant::now() >= t) {
            let (id, serial) = (id.to_owned(), serial.to_owned());
            self.pending = Some(thread::spawn(move || check(&id, &serial, check_android)));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn require_repeated_evidence_on_the_same_stream_before_notifying() {
        let mut session = Session::default();
        session.select(Some((1, true)));
        assert_eq!(session.observe(Some(Cause::Android)), None);
        assert_eq!(session.observe(None), None);
        assert_eq!(session.observe(Some(Cause::Android)), None);
        session.select(Some((1, false)));
        assert_eq!(session.observe(Some(Cause::Stream)), None);
        session.select(Some((2, false)));
        assert_eq!(session.observe(Some(Cause::Stream)), None);
        assert_eq!(session.observe(Some(Cause::Output)), None);
        assert_eq!(session.observe(Some(Cause::Output)), Some(Cause::Output));
    }

    #[test]
    fn one_reminder_even_across_reconnections_and_different_causes() {
        for _ in 0..2 {
            let mut session = Session::default();
            session.select(Some((1, true)));
            assert_eq!(session.observe(Some(Cause::Android)), None);
            assert_eq!(session.observe(Some(Cause::Android)), Some(Cause::Android));
            session.select(None);
            session.select(Some((2, true)));
            for cause in [Cause::Android, Cause::Output, Cause::Stream] {
                assert_eq!(session.observe(Some(cause)), None);
                assert_eq!(session.observe(Some(cause)), None);
            }
        }
    }
}
