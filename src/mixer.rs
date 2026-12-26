//! One local helper per visible mixer. Only percentages cross the pipe.
use gtk::{gio, glib, prelude::*};
use std::cell::Cell;
use std::io::{self, BufRead, BufReader, Write};
use std::process::{Child, ChildStdout, Command, Stdio};
use std::rc::Rc;
use std::time::{Duration, Instant};

struct Helper(Child, BufReader<ChildStdout>);

impl Helper {
    fn open(id: &str) -> io::Result<Self> {
        let home = std::env::var_os("HOME").ok_or_else(|| io::Error::other("Missing HOME"))?;
        let mut child =
            Command::new(std::path::PathBuf::from(home).join(".local/bin/cpyshare-companion"))
                .args(["mixer", id])
                .stdin(Stdio::piped())
                .stdout(Stdio::piped())
                .spawn()?;
        let output = child.stdout.take().unwrap();
        Ok(Self(child, BufReader::new(output)))
    }

    fn sample(&mut self, command: &str) -> io::Result<serde_json::Value> {
        writeln!(self.0.stdin.as_mut().unwrap(), "{command}")?;
        let mut line = String::new();
        self.1.read_line(&mut line)?;
        Ok(serde_json::from_str(&line)?)
    }
}

impl Drop for Helper {
    fn drop(&mut self) {
        self.0.stdin.take();
        let _ = self.0.wait();
    }
}

struct Channel {
    key: &'static str,
    scale: gtk::Scale,
    level: gtk::LevelBar,
    value: gtk::Label,
    pending: Rc<Cell<Option<u32>>>,
    updating: Rc<Cell<bool>>,
}

impl Channel {
    fn new(parent: &gtk::Box, key: &'static str, title: &str) -> Self {
        let row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
        let value = gtk::Label::new(Some("Inactive"));
        let scale = gtk::Scale::with_range(gtk::Orientation::Horizontal, 0., 100., 1.);
        scale.set_hexpand(true);
        scale.set_sensitive(false);
        scale.set_tooltip_text(Some(title));
        let level = gtk::LevelBar::for_interval(0., 100.);
        level.set_tooltip_text(Some("Signal level · −60 to 0 dBFS"));
        value.set_width_chars(8);
        value.set_xalign(1.);
        let heading = gtk::Label::new(Some(title));
        heading.set_hexpand(true);
        heading.set_xalign(0.);
        row.append(&heading);
        row.append(&value);
        parent.append(&row);
        parent.append(&scale);
        parent.append(&level);
        let pending = Rc::new(Cell::new(None));
        let updating = Rc::new(Cell::new(false));
        let (queue, guard, label) = (pending.clone(), updating.clone(), value.clone());
        scale.connect_value_changed(move |s| {
            if !guard.get() {
                let v = s.value().round() as u32;
                queue.set(Some(v));
                label.set_text(&format!("{v}%"));
            }
        });
        Self {
            key,
            scale,
            level,
            value,
            pending,
            updating,
        }
    }
    fn update(&self, data: &serde_json::Value) {
        let reading = &data[self.key];
        self.level
            .set_value(reading["level"].as_f64().unwrap_or(0.));
        if self.pending.get().is_some() {
            return;
        }
        let volume = reading["volume"].as_u64();
        self.scale.set_sensitive(volume.is_some());
        self.updating.set(true);
        self.scale.set_value(volume.unwrap_or(0) as f64);
        self.updating.set(false);
        self.value
            .set_text(&volume.map(|v| format!("{v}%")).unwrap_or_else(|| {
                if data.is_null() || data["unavailable"] == true {
                    "Unavailable".into()
                } else {
                    "Inactive".into()
                }
            }));
    }
}

// Reuse the selected device's existing meter. Missing or muted playback
// provides no evidence about the Android capture.
#[derive(Clone, Default)]
pub struct Silence(Rc<Cell<Option<(Instant, Instant)>>>);

impl Silence {
    fn update(&self, device: &serde_json::Value) {
        if device["volume"].as_u64().is_some_and(|v| v > 0) && device["level"].as_u64() == Some(0) {
            let now = Instant::now();
            let since = self
                .0
                .get()
                .filter(|(_, last)| last.elapsed() < Duration::from_secs(1))
                .map_or(now, |(since, _)| since);
            self.0.set(Some((since, now)));
        } else {
            self.0.set(None);
        }
    }

    pub fn sustained(&self) -> bool {
        self.0.get().is_some_and(|(since, last)| {
            last.elapsed() < Duration::from_secs(1) && since.elapsed() >= Duration::from_secs(4)
        })
    }
}

pub fn panel(id: String, silence: Silence) -> (gtk::Box, gtk::Box) {
    let area = gtk::Box::new(gtk::Orientation::Vertical, 5);
    let share = gtk::Box::new(gtk::Orientation::Vertical, 5);
    let channels = [
        Channel::new(&area, "device", "Playback volume"),
        Channel::new(&share, "share", "Audio Share volume"),
    ];
    let weak = area.downgrade();
    glib::spawn_future_local(async move {
        let mut helper: Option<Helper> = None;
        while let Some(widget) = weak.upgrade() {
            if widget.is_mapped() {
                let command = channels
                    .iter()
                    .find_map(|c| c.pending.take().map(|v| format!("{}.{v}", c.key)))
                    .unwrap_or_else(|| "mix".into());
                let profile = id.clone();
                let result = gio::spawn_blocking(move || -> io::Result<_> {
                    let mut session = match helper {
                        Some(h) => h,
                        None => Helper::open(&profile)?,
                    };
                    let sample = session.sample(&command)?;
                    Ok((session, sample))
                })
                .await;
                let data = match result {
                    Ok(Ok((h, data))) => {
                        helper = Some(h);
                        data
                    }
                    _ => {
                        helper = None;
                        serde_json::Value::Null
                    }
                };
                for c in &channels {
                    c.update(&data);
                }
                silence.update(&data["device"]);
            } else if let Some(h) = helper.take() {
                silence.0.set(None);
                let _ = gio::spawn_blocking(move || drop(h)).await;
            }
            drop(widget);
            glib::timeout_future(Duration::from_millis(if helper.is_some() {
                160
            } else {
                650
            }))
            .await;
        }
        let _ = gio::spawn_blocking(move || drop(helper)).await;
    });
    (area, share)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn only_a_fresh_unmuted_silent_device_meter_counts() {
        let silence = Silence::default();
        let quiet = json!({"volume": 80, "level": 0});
        silence.update(&quiet);
        assert!(!silence.sustained());
        let old = Instant::now() - Duration::from_secs(6);
        for invalid in [
            json!(null),
            json!({"volume": 90, "level": null}),
            json!({"volume": 0, "level": 0}),
            json!({"volume": 80, "level": 1}),
        ] {
            silence.0.set(Some((old, Instant::now())));
            silence.update(&quiet);
            assert!(silence.sustained());
            silence.update(&invalid);
            assert!(!silence.sustained());
        }
        silence.0.set(Some((old, old)));
        assert!(!silence.sustained());
    }
}
