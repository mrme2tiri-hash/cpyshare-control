use gtk::prelude::*;
use gtk::{gio, glib};
use std::cell::{Cell, RefCell};
use std::ffi::OsStr;
use std::process::Command;
use std::rc::{Rc, Weak};
use std::time::Duration;

fn pcm_levels(bytes: &[u8], pending: &mut Option<u8>) -> Option<(f64, f64)> {
    let mut data = Vec::with_capacity(bytes.len() + 1);
    if let Some(byte) = pending.take() {
        data.push(byte);
    }
    data.extend_from_slice(bytes);
    if data.len() % 2 != 0 {
        *pending = data.pop();
    }
    let mut count = 0usize;
    let mut sum = 0.0f64;
    let mut peak = 0.0f64;
    for sample in data.chunks_exact(2) {
        let value = i16::from_le_bytes([sample[0], sample[1]]) as f64 / 32768.0;
        count += 1;
        sum += value * value;
        peak = peak.max(value.abs());
    }
    (count > 0).then(|| (peak, (sum / count as f64).sqrt()))
}

fn meter_fraction(rms: f64) -> f64 {
    if rms <= 0.0 {
        0.0
    } else {
        ((20.0 * rms.log10() + 60.0) / 60.0).clamp(0.0, 1.0)
    }
}

fn selected_source() -> Result<(String, String, bool), String> {
    let device = crate::profiles::active_profile().map_err(|_| "No device selected".to_string())?;
    crate::sessions::unit(&device.id).map_err(|error| error.to_string())?;
    let source = format!("cpyshare_Mic_{}", device.id);
    let result = Command::new("/usr/bin/timeout")
        .args([
            "--signal=TERM",
            "--kill-after=1s",
            "3s",
            "/usr/bin/pactl",
            "list",
            "short",
            "sources",
        ])
        .output()
        .map_err(|error| error.to_string())?;
    if !result.status.success() {
        return Err("Cannot inspect microphone sources".into());
    }
    let present = source_present(&String::from_utf8_lossy(&result.stdout), &source);
    Ok((source, device.name, present))
}

fn source_present(list: &str, source: &str) -> bool {
    list.lines()
        .any(|line| line.split_ascii_whitespace().nth(1) == Some(source))
}

struct Meter {
    shown: Cell<bool>,
    generation: Cell<u64>,
    query_serial: Cell<u64>,
    query_busy: Cell<bool>,
    source: RefCell<String>,
    pending: RefCell<Option<u8>>,
    child: RefCell<Option<gio::Subprocess>>,
    cancellable: RefCell<Option<gio::Cancellable>>,
    level: glib::WeakRef<gtk::LevelBar>,
    label: glib::WeakRef<gtk::Label>,
}

impl Meter {
    fn message(&self, text: &str) {
        if let Some(label) = self.label.upgrade() {
            label.set_text(text);
            label.set_tooltip_text(Some(text));
        }
    }

    fn stop_reader(&self) {
        self.generation.set(self.generation.get().wrapping_add(1));
        if let Some(cancel) = self.cancellable.borrow_mut().take() {
            cancel.cancel();
        }
        if let Some(child) = self.child.borrow_mut().take() {
            // Only this meter's subprocess, never microphone capture or another reader.
            child.force_exit();
            child.wait_async(None::<&gio::Cancellable>, |_| {});
        }
        self.source.borrow_mut().clear();
        *self.pending.borrow_mut() = None;
        if let Some(level) = self.level.upgrade() {
            level.set_value(0.0);
            level.set_tooltip_text(Some("No microphone samples"));
        }
    }

    fn hide(&self) {
        self.shown.set(false);
        self.query_serial
            .set(self.query_serial.get().wrapping_add(1));
        self.query_busy.set(false);
        self.stop_reader();
    }

    fn start_reader(self: &Rc<Self>, source: &str, name: &str) {
        self.stop_reader();
        let args = [
            "/usr/bin/parec",
            "-d",
            source,
            "--raw",
            "--format=s16le",
            "--rate=16000",
            "--channels=1",
            "--latency-msec=50",
        ];
        let argv = args.iter().map(OsStr::new).collect::<Vec<_>>();
        let child = match gio::Subprocess::newv(
            &argv,
            gio::SubprocessFlags::STDOUT_PIPE | gio::SubprocessFlags::STDERR_SILENCE,
        ) {
            Ok(child) => child,
            Err(error) => {
                self.message(&format!("Mic meter: {error}"));
                return;
            }
        };
        let Some(stream) = child.stdout_pipe() else {
            child.force_exit();
            child.wait_async(None::<&gio::Cancellable>, |_| {});
            self.message("Mic meter: no audio pipe");
            return;
        };
        *self.source.borrow_mut() = source.to_string();
        *self.child.borrow_mut() = Some(child);
        *self.cancellable.borrow_mut() = Some(gio::Cancellable::new());
        self.message(&format!("Mic level — {name}"));
        read_next(Rc::downgrade(self), stream, self.generation.get());
    }

    fn query(self: &Rc<Self>) {
        if !self.shown.get() || self.query_busy.replace(true) {
            return;
        }
        let serial = self.query_serial.get().wrapping_add(1);
        self.query_serial.set(serial);
        let weak = Rc::downgrade(self);
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(selected_source).await;
            let Some(meter) = weak.upgrade() else {
                return;
            };
            if !meter.shown.get() || meter.query_serial.get() != serial {
                return;
            }
            meter.query_busy.set(false);
            match result {
                Ok(Ok((source, name, true))) => {
                    let same = meter.source.borrow().as_str() == source.as_str()
                        && meter.child.borrow().is_some();
                    if !same {
                        meter.start_reader(&source, &name);
                    }
                }
                Ok(Ok((_, name, false))) => {
                    meter.stop_reader();
                    meter.message(&format!("Mic level — {name}: microphone not running"));
                }
                Ok(Err(error)) => {
                    meter.stop_reader();
                    meter.message(&format!("Mic level: {error}"));
                }
                Err(_) => {
                    meter.stop_reader();
                    meter.message("Mic level: source check failed");
                }
            }
        });
    }
}

impl Drop for Meter {
    fn drop(&mut self) {
        self.stop_reader();
    }
}

fn read_next(weak: Weak<Meter>, stream: gio::InputStream, generation: u64) {
    let Some(meter) = weak.upgrade() else {
        return;
    };
    if !meter.shown.get() || meter.generation.get() != generation {
        return;
    }
    let Some(cancel) = meter.cancellable.borrow().as_ref().cloned() else {
        return;
    };
    let next_stream = stream.clone();
    stream.read_bytes_async(
        1600,
        glib::Priority::DEFAULT,
        Some(&cancel),
        move |result| {
            let Some(meter) = weak.upgrade() else {
                return;
            };
            if !meter.shown.get() || meter.generation.get() != generation {
                return;
            }
            match result {
                Ok(bytes) if !bytes.is_empty() => {
                    if let Some((peak, rms)) =
                        pcm_levels(bytes.as_ref(), &mut meter.pending.borrow_mut())
                    {
                        if let Some(level) = meter.level.upgrade() {
                            level.set_value(meter_fraction(rms) * 10.0);
                            let rms_db = 20.0 * rms.max(1e-6).log10();
                            let peak_db = 20.0 * peak.max(1e-6).log10();
                            level.set_tooltip_text(Some(&format!(
                                "RMS {rms_db:.1} dBFS; peak {peak_db:.1} dBFS"
                            )));
                        }
                    }
                    read_next(weak, next_stream, generation);
                }
                _ => {
                    meter.stop_reader();
                    meter.message("Mic level: stream ended; waiting for microphone");
                }
            }
        },
    );
}

pub fn row() -> gtk::Box {
    let row = gtk::Box::new(gtk::Orientation::Vertical, 4);
    let label = gtk::Label::new(Some("Mic level: waiting for selected device"));
    label.set_xalign(0.0);
    label.set_max_width_chars(18);
    label.set_ellipsize(gtk::pango::EllipsizeMode::End);
    label.set_halign(gtk::Align::Start);
    label.set_hexpand(false);
    let level = gtk::LevelBar::new();
    level.set_mode(gtk::LevelBarMode::Discrete);
    level.set_min_value(0.0);
    level.set_max_value(10.0);
    level.set_width_request(50);
    level.set_halign(gtk::Align::Start);
    level.set_hexpand(false);
    level.add_offset_value("low", 3.0);
    level.add_offset_value("high", 8.0);
    level.add_offset_value("full", 9.5);
    row.append(&label);
    row.append(&level);
    let meter = Rc::new(Meter {
        shown: Cell::new(false),
        generation: Cell::new(0),
        query_serial: Cell::new(0),
        query_busy: Cell::new(false),
        source: RefCell::new(String::new()),
        pending: RefCell::new(None),
        child: RefCell::new(None),
        cancellable: RefCell::new(None),
        level: level.downgrade(),
        label: label.downgrade(),
    });
    row.connect_map({
        let meter = meter.clone();
        move |_| {
            meter.shown.set(true);
            meter.query();
        }
    });
    row.connect_unmap({
        let meter = meter.clone();
        move |_| meter.hide()
    });
    let weak = Rc::downgrade(&meter);
    glib::timeout_add_local(Duration::from_secs(1), move || {
        let Some(meter) = weak.upgrade() else {
            return glib::ControlFlow::Break;
        };
        meter.query();
        glib::ControlFlow::Continue
    });
    row
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn source_name_matches_exactly() {
        let listing = "2\tcpyshare_Mic_demo.monitor\tPipeWire\n3\tcpyshare_Mic_other\tPipeWire";
        assert!(source_present(listing, "cpyshare_Mic_other"));
        assert!(!source_present(listing, "cpyshare_Mic_demo"));
        assert!(!source_present("", "cpyshare_Mic_demo"));
    }
    #[test]
    fn silence_is_zero() {
        assert_eq!(pcm_levels(&[0, 0, 0, 0], &mut None), Some((0.0, 0.0)));
        assert_eq!(meter_fraction(0.0), 0.0);
    }
    #[test]
    fn decodes_little_endian_and_split_samples() {
        let mut pending = None;
        assert_eq!(pcm_levels(&[0], &mut pending), None);
        assert_eq!(pending, Some(0));
        assert_eq!(pcm_levels(&[64], &mut pending), Some((0.5, 0.5)));
        assert_eq!(pending, None);
        assert_eq!(pcm_levels(&[0, 128], &mut pending), Some((1.0, 1.0)));
    }
    #[test]
    fn meter_scale_is_finite_monotonic_and_clamped() {
        assert_eq!(meter_fraction(1e-9), 0.0);
        assert_eq!(meter_fraction(1.0), 1.0);
        assert_eq!(meter_fraction(2.0), 1.0);
        assert!(meter_fraction(0.1) > meter_fraction(0.01));
    }
}
