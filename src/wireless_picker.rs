use crate::{pairing_fields as fields, profiles};
use gtk::prelude::*;
use gtk::{gio, glib};
use std::cell::Cell;
use std::collections::BTreeMap;
use std::net::IpAddr;
use std::rc::Rc;
use std::time::Duration;

#[derive(Clone)]
pub struct Port {
    entry: gtk::Entry,
    automatic: Rc<Cell<bool>>,
}

impl Port {
    pub fn new(entry: &gtk::Entry) -> Self {
        let automatic = Rc::new(Cell::new(true));
        let flag = automatic.clone();
        entry.connect_changed(move |entry| flag.set(entry.text().is_empty()));
        Self { entry: entry.clone(), automatic }
    }

    pub fn fill(&self, port: Option<u16>) {
        if self.automatic.get() {
            let value = port.map(|p| p.to_string()).unwrap_or_default();
            if self.entry.text().as_str() != value {
                self.entry.set_text(&value);
                self.automatic.set(true);
            }
        }
    }

    pub fn reset(&self) {
        self.entry.set_text("");
        self.automatic.set(true);
    }
}

fn saved_hosts() -> BTreeMap<IpAddr, String> {
    let mut hosts = BTreeMap::new();
    if let Ok(store) = profiles::DeviceStore::load_or_migrate() {
        for device in store.devices {
            for key in ["WIRELESS_ADDR", "LAST_CONNECT", "WIFI", "LAST_WIFI", "LEGACY_ADDR"] {
                if let Some((host, _)) = device.settings.get(key).and_then(|v| fields::split(v)) {
                    if let Ok(ip) = host.parse::<IpAddr>() {
                        let label = hosts.entry(ip).or_insert_with(|| device.name.clone());
                        if *label != device.name {
                            label.clear();
                        }
                    }
                }
            }
        }
    }
    hosts
}

// Only the visible form polls. A weak menu reference lets a closed form expire.
// Never retain the menu or its parent in the callback.
pub fn menu(ip: &gtk::Entry, refresh: impl Fn(&str, &str) + 'static) -> gtk::MenuButton {
    let menu = gtk::MenuButton::builder().icon_name("pan-down-symbolic").build();
    menu.set_tooltip_text(Some("Nearby and saved addresses. You can also type an IP."));
    let pop = gtk::Popover::new();
    let scroll = gtk::ScrolledWindow::builder()
        .min_content_width(260)
        .max_content_height(240)
        .propagate_natural_height(true)
        .build();
    let list = gtk::Box::new(gtk::Orientation::Vertical, 4);
    scroll.set_child(Some(&list));
    pop.set_child(Some(&scroll));
    menu.set_popover(Some(&pop));
    let weak = menu.downgrade();
    let pop = pop.downgrade();
    let ip = ip.clone();
    let saved = saved_hosts();
    glib::spawn_future_local(async move {
        let mut last = None;
        while let Some(visible) = weak.upgrade().map(|m| m.is_mapped()) {
            if visible {
                let found = gio::spawn_blocking(|| {
                    (fields::services().ok(), fields::vpn_peers())
                }).await;
                if !weak.upgrade().is_some_and(|m| m.is_mapped()) {
                    continue;
                }
                let (services, peers) = found.unwrap_or_default();
                let mut choices = BTreeMap::new();
                for (host, name) in &saved {
                    let label = if name.is_empty() { "Saved".to_owned() } else { format!("Saved · {name}") };
                    choices.insert(*host, label);
                }
                for (host, name) in peers {
                    choices.entry(host).or_insert_with(|| format!("Tailscale · {name}"));
                }
                if let Some(text) = services {
                    for host in fields::nearby(&text) {
                        let label = match saved.get(&host).filter(|s| !s.is_empty()) {
                            Some(name) => format!("Nearby · saved as {name}"),
                            None => "Nearby".to_owned(),
                        };
                        choices.insert(host, label);
                    }
                    refresh(text.as_str(), ip.text().trim());
                }
                if last.as_ref() != Some(&choices) {
                    while let Some(child) = list.first_child() {
                        list.remove(&child);
                    }
                    if choices.is_empty() {
                        list.append(&gtk::Label::new(Some("No devices found. Enter an IP manually.")));
                    }
                    for (host, name) in &choices {
                        let row = gtk::Button::with_label(&format!("{host} · {name}"));
                        let (ip, pop, address) = (ip.clone(), pop.clone(), host.to_string());
                        row.connect_clicked(move |_| {
                            if ip.text().as_str() != address {
                                ip.set_text(&address);
                            }
                            if let Some(pop) = pop.upgrade() {
                                pop.popdown();
                            }
                        });
                        list.append(&row);
                    }
                    last = Some(choices);
                }
            }
            glib::timeout_future(Duration::from_secs(2)).await;
        }
    });
    menu
}
