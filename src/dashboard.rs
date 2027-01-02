//! Native control panel. Device selection rebuilds the window, so keep the
//! active service ID fixed for this window's lifetime and release polls on close.
use crate::{DeviceControls, engine, profiles, sessions};
use adw::prelude::*;
use gtk::{gio, glib};
use std::cell::Cell;
use std::rc::Rc;
use std::time::Duration;

const WIDTH: i32 = 548;
const HEIGHT: i32 = 804;
pub(crate) type Profile = &'static [(&'static str, &'static str)];
pub(crate) const LATENCY: Profile = &[("MAX_SIZE", "800"), ("MAX_FPS", "30"), ("VIDEO_BR", "4M")];
pub(crate) const QUALITY: Profile = &[("MAX_SIZE", "1280"), ("MAX_FPS", "30"), ("VIDEO_BR", "8M")];

pub fn install_style() {
    let css = gtk::CssProvider::new();
    css.load_from_data("
        .cpyshare-help > button { padding: 3px; min-width: 22px; min-height: 22px; }
        .cpyshare-help > button label { min-width: 18px; min-height: 18px; padding: 0;
            border: 1px solid alpha(currentColor, 0.65); border-radius: 50%; font-weight: bold; }
        .cpyshare-help > button arrow { -gtk-icon-source: none; min-width: 0; min-height: 0; margin: 0; }
        .cpyshare-tabs button { min-width: 54px; padding: 5px 9px; }
        .cpyshare-choice button { background: transparent; box-shadow: none; padding: 2px 6px; }
        .cpyshare-choice button:hover { background-color: alpha(currentColor, 0.07); }
        .cpyshare-choice { font-weight: bold; font-size: 1.18em; }
        .cpyshare-icon { border-radius: 14px; padding: 11px; background: alpha(@accent_color, 0.13); color: @accent_color; }
        .cpyshare-controls > row { padding: 0 14px; min-height: 50px; }
        .cpyshare-capture { padding: 8px 10px 10px; }
        .on-off button { min-width: 32px; min-height: 28px; padding: 1px 9px; font-size: 0.88em; font-weight: bold; }
        .on-off button.on:checked { background-color: @accent_bg_color; color: @accent_fg_color; }
        .on-off button.off:checked { background-color: alpha(currentColor, 0.19); }
        .on-off button:not(:checked) { background-color: alpha(currentColor, 0.05); font-weight: normal; }
        .on-off button:not(:checked):hover { background-color: alpha(currentColor, 0.12); }
    ");
    if let Some(display) = gtk::gdk::Display::default() {
        crate::appearance::install(&display);
        gtk::style_context_add_provider_for_display(
            &display,
            &css,
            gtk::STYLE_PROVIDER_PRIORITY_APPLICATION,
        );
    }
}

fn label(text: &str) -> gtk::Label {
    gtk::Label::builder()
        .label(text)
        .xalign(0.0)
        .wrap(true)
        .wrap_mode(gtk::pango::WrapMode::WordChar)
        .build()
}

fn column(gap: i32) -> gtk::Box {
    gtk::Box::new(gtk::Orientation::Vertical, gap)
}

fn page(body: &gtk::Box) -> gtk::ScrolledWindow {
    body.set_margin_start(18);
    body.set_margin_end(18);
    body.set_margin_top(16);
    body.set_margin_bottom(16);
    gtk::ScrolledWindow::builder()
        .child(body)
        .hscrollbar_policy(gtk::PolicyType::Never)
        .vexpand(true)
        .build()
}

fn group() -> gtk::ListBox {
    let list = gtk::ListBox::new();
    list.set_selection_mode(gtk::SelectionMode::None);
    list.add_css_class("boxed-list");
    list.add_css_class("cpyshare-controls");
    list
}

fn item(list: &gtk::ListBox, icon: &str, controls: &gtk::Box) -> gtk::ListBoxRow {
    if !icon.is_empty() {
        let image = gtk::Image::from_icon_name(icon);
        image.add_css_class("dim-label");
        image.set_margin_end(4);
        controls.prepend(&image);
    }
    controls.set_valign(gtk::Align::Center);
    let row = gtk::ListBoxRow::builder()
        .child(controls)
        .activatable(false)
        .selectable(false)
        .build();
    list.append(&row);
    row
}

pub(crate) fn has_settings(values: Profile) -> bool {
    values
        .iter()
        .all(|(key, value)| crate::env_get(key).as_deref() == Some(*value))
}

#[derive(Clone)]
pub(super) struct Presets {
    name: gtk::Label,
    latency: gtk::ToggleButton,
    quality: gtk::ToggleButton,
}

impl Presets {
    pub(super) fn sync(&self) {
        let low = has_settings(LATENCY);
        let high = has_settings(QUALITY);
        self.latency.set_active(low);
        self.quality.set_active(high);
        self.name
            .set_text(if low || high { "Preset" } else { "Custom" });
    }
}

fn presets(status: &gtk::Label) -> (gtk::Box, gtk::Box, gtk::Box) {
    let buttons = Presets {
        name: label("Preset"),
        latency: gtk::ToggleButton::with_label("Latency"),
        quality: gtk::ToggleButton::with_label("Quality"),
    };
    buttons.quality.set_group(Some(&buttons.latency));
    buttons.name.set_hexpand(true);
    buttons.sync();
    let (advanced, audio_settings, entries) = crate::settings_box(status, &buttons);
    let choices = gtk::Box::new(gtk::Orientation::Horizontal, 0);
    choices.add_css_class("linked");
    for (button, values) in [(&buttons.latency, LATENCY), (&buttons.quality, QUALITY)] {
        let (status, entries, name) = (status.clone(), entries.clone(), buttons.name.clone());
        button.connect_clicked(move |_| {
            if !has_settings(values) {
                crate::apply_profile(&status, &entries, values);
            }
            name.set_text("Preset");
        });
        choices.append(button);
    }
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    row.append(&buttons.name);
    row.append(&choices);
    (row, advanced, audio_settings)
}

fn connection_hint(device: &profiles::DeviceProfile) -> String {
    let has_usb = device.settings.get("USB").is_some_and(|s| !s.is_empty());
    let saved = engine::wifi_candidates(&device.settings);
    let port = saved
        .first()
        .and_then(|address| address.rsplit_once(':'))
        .and_then(|(_, port)| port.parse::<u16>().ok());
    match (has_usb, port) {
        (true, Some(port)) => format!("USB first · Saved Wi-Fi port {port}"),
        (true, None) => "Save a Wi-Fi address for wireless fallback".into(),
        (false, Some(port)) => format!("Saved Wi-Fi port {port}"),
        _ => "Add a connection in Preferences".into(),
    }
}

fn live_controls(profile: &profiles::DeviceProfile, status: &gtk::Label) -> gtk::Box {
    let id = &profile.id;
    let live_controls = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    live_controls.add_css_class("live-actions");
    for (action, title) in [
        ("power", "Send Power"),
        ("stay.on", "Stay awake"),
        ("stay.off", "Allow sleep"),
    ] {
        let button = gtk::Button::with_label(title);
        let (id, status) = (id.clone(), status.clone());
        button.set_hexpand(true);
        button.connect_clicked(move |b| {
            b.set_sensitive(false);
            let (id, status, b) = (id.clone(), status.clone(), b.clone());
            glib::spawn_future_local(async move {
                let result = gio::spawn_blocking(move || crate::companion::live(&id, action)).await;
                b.set_sensitive(true);
                status.set_text(match result {
                    Ok(Ok(_)) => "Command sent.",
                    _ => "Start video mirroring and check the ADB connection.",
                });
            });
        });
        live_controls.append(&button);
    }
    let stream = column(6);
    stream.append(&label("Stay awake applies while plugged in"));
    stream.append(&live_controls);
    live_controls.append(&crate::keypad::button(profile));
    stream
}

fn session(
    id: String,
    summary: &gtk::Label,
    hint: &gtk::Label,
    restart: &gtk::Button,
    live_panel: &gtk::Box,
    message: &gtk::Label,
) -> gtk::Button {
    let action = gtk::Button::new();
    let content = adw::ButtonContent::builder()
        .icon_name("media-playback-start-symbolic")
        .label("Start")
        .build();
    action.set_child(Some(&content));
    action.set_sensitive(false);
    action.add_css_class("pill");
    crate::appearance::session_action(&action, false);
    let running = Rc::new(Cell::new(false));
    let pending = Rc::new(Cell::new(false));
    let generation = Rc::new(Cell::new(0u64));
    {
        let (id, message, summary) = (id.clone(), message.clone(), summary.clone());
        let (running, pending, generation) = (running.clone(), pending.clone(), generation.clone());
        action.connect_clicked(move |button| {
            if !running.get()
                && crate::env_get("ENABLE_AUDIO").as_deref() == Some("0")
                && crate::env_get("ENABLE_VIDEO").as_deref() == Some("0")
            {
                message.set_text("Enable video or audio before starting.");
                return;
            }
            if pending.replace(true) {
                return;
            }
            generation.set(generation.get().wrapping_add(1));
            button.set_sensitive(false);
            let stop = running.get();
            summary.set_text(if stop { "Stopping…" } else { "Starting…" });
            message.set_text("");
            let (id, pending, message) = (id.clone(), pending.clone(), message.clone());
            glib::spawn_future_local(async move {
                match gio::spawn_blocking(move || {
                    if stop {
                        crate::external::stop(&id)
                    } else {
                        sessions::start(&id)
                    }
                })
                .await
                {
                    Ok(Ok(())) => {}
                    Ok(Err(e)) => message.set_text(&format!("Session action failed: {e}")),
                    Err(_) => message.set_text("Session action failed."),
                }
                pending.set(false);
            });
        });
    }
    let live_panel = live_panel.downgrade();
    let restart = restart.downgrade();
    let weak = action.downgrade();
    let summary = summary.clone();
    let hint = hint.clone();
    glib::spawn_future_local(async move {
        while weak.upgrade().is_some() {
            if !pending.get() {
                let current = generation.get();
                let selected = id.clone();
                let result = gio::spawn_blocking(move || {
                    let id = selected;
                    let state = crate::external::display(&id)?;
                    let device = profiles::profile_by_id(&id)?;
                    let managed_video = state.0.running && !state.1.video()
                        && crate::engine::session_env(&device).get("ENABLE_VIDEO").is_none_or(|v| v != "0")
                        && sessions::is_running(&id)?;
                    Ok::<_, std::io::Error>((state, connection_hint(&device), managed_video))
                })
                .await;
                let Some(button) = weak.upgrade() else {
                    break;
                };
                if current == generation.get() && !pending.get() {
                    match result {
                        Ok(Ok(((state, options), detail, managed_video))) => {
                            if let Some(panel) = live_panel.upgrade() {
                                panel.set_visible(managed_video);
                            }
                            crate::external::refresh(&id, &options);
                            if let Some(restart) = restart.upgrade() {
                                restart.set_visible(options.video() || managed_video);
                                restart.set_label(if options.video() {"Restart video"} else {"Restart session"});
                                restart.set_tooltip_text(Some(if options.video() {crate::external::RESTART_NOTE} else {"Restart this device’s video and playback"}));
                            }
                            let detail = if options.video() {
                                if options.fullscreen_pending {
                                    "Restart video to apply fullscreen.".to_owned()
                                } else if !options.usb.is_empty() && options.usb != options.serial {
                                    "Restart video to use USB.".to_owned()
                                } else {
                                    "Edit settings, then restart video.".to_owned()
                                }
                            } else if !options.usb.is_empty() && !detail.starts_with("USB") {
                                format!("USB connected · {detail}")
                            } else {
                                detail
                            };
                            running.set(state.running);
                            if hint.text() != detail {
                                hint.set_text(&detail);
                            }
                            if state.running {
                                summary.add_css_class("accent");
                            } else {
                                summary.remove_css_class("accent");
                            }
                            let verb = if state.running { "Stop" } else { "Start" };
                            if content.label() != verb {
                                content.set_label(verb);
                                content.set_icon_name(if state.running {
                                    "media-playback-stop-symbolic"
                                } else {
                                    "media-playback-start-symbolic"
                                });
                                crate::appearance::session_action(&button, state.running);
                            }
                            if summary.text() != state.summary {
                                summary.set_text(&state.summary);
                            }
                            summary.set_tooltip_text(None);
                            button.set_sensitive(true);
                        }
                        error => {
                            button.set_sensitive(false);
                            summary.remove_css_class("accent");
                            if let Some(panel) = live_panel.upgrade() { panel.set_visible(false); }
                            if let Some(restart) = restart.upgrade() { restart.set_visible(false); }
                            summary.set_text("Service unavailable");
                            summary.set_tooltip_text(Some(&format!("{error:?}")));
                        }
                    }
                }
            }
            glib::timeout_future(Duration::from_secs(1)).await;
        }
    });
    action
}

fn connection_tools(status: &gtk::Label) -> gtk::Box {
    let body = column(8);
    let recover = gtk::Button::with_label("Recover selected device");
    let st = status.clone();
    recover.connect_clicked(move |_| crate::recover(&st));
    let details = label("");
    details.set_selectable(true);
    let update = gtk::Button::with_label("Refresh connection details");
    let result = details.clone();
    update.connect_clicked(move |button| {
        let (button, result) = (button.clone(), result.clone());
        button.set_sensitive(false);
        glib::spawn_future_local(async move {
            let text = gio::spawn_blocking(crate::status_text)
                .await
                .unwrap_or_else(|_| "Status unavailable".into());
            result.set_text(&text);
            button.set_sensitive(true);
        });
    });
    body.append(&recover);
    body.append(&update);
    body.append(&details);
    body
}

fn diagnostics() -> gtk::Box {
    let body = column(12);

    body.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    body.append(&crate::log_box());
    body.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    let heading = label("Uninstall cpyshare control");
    heading.add_css_class("heading");
    body.append(&heading);
    body.append(&label("Copy and paste this command into a terminal. Close the app before pressing Enter. Review the removal list before confirming. Profiles and the Android app are kept."));
    let packages = gtk::CheckButton::with_label("Review packages installed by cpyshare");
    packages.set_active(true);
    let mixer = gtk::CheckButton::with_label("Include pavucontrol even without a record");
    mixer.set_tooltip_text(Some(
        "Only select this if you want to remove pavucontrol even if it was already installed.",
    ));
    let preview = gtk::CheckButton::with_label("Preview only");
    let command = label("");
    command.set_selectable(true);
    let copy = gtk::Button::with_label("Copy uninstall command");
    let options = [packages, mixer, preview];
    let refresh = {
        let options = options.clone().map(|o| o.downgrade());
        let command = command.clone();
        let copy = copy.clone();
        move || {
            let mut text = String::from("~/.local/bin/cpyshare-uninstall");
            for (option, flag) in
                options
                    .iter()
                    .zip([" --remove-packages", " --remove-pavucontrol", " --dry-run"])
            {
                if option.upgrade().is_some_and(|o| o.is_active()) {
                    text.push_str(flag)
                }
            }
            command.set_text(&text);
            copy.set_label("Copy uninstall command");
        }
    };
    refresh();
    for option in options {
        let update = refresh.clone();
        option.connect_toggled(move |_| update());
        body.append(&option);
    }
    body.append(&command);
    copy.connect_clicked(move |b| {
        b.clipboard().set_text(&command.text());
        b.set_label("Copied");
    });
    body.append(&copy);
    body
}

const FAQ: &str = include_str!("../companion/android/assets/help.tsv");

fn topics() -> impl Iterator<Item = (&'static str, &'static str, &'static str)> {
    FAQ.lines().filter_map(|line| {
        let mut fields = line.splitn(3, '\t');
        Some((fields.next()?, fields.next()?, fields.next()?))
    })
}

pub(crate) fn help(key: &str) -> gtk::MenuButton {
    let (_, question, answer) = topics().find(|t| t.0 == key).expect("known help topic");
    let pop = gtk::Popover::new();
    let content = column(6);
    let title = label(question);
    title.add_css_class("heading");
    title.set_max_width_chars(32);
    let brief = include_str!("../companion/android/assets/brief.tsv")
        .lines()
        .filter_map(|line| line.split_once('\t'))
        .find(|(topic, _)| *topic == key)
        .map_or(answer, |(_, summary)| summary);
    let text = label(brief);
    text.set_max_width_chars(34);
    content.append(&title);
    content.append(&text);
    let faq = gtk::Button::with_label("FAQ");
    let detail = text.clone();
    faq.connect_clicked(move |button| {
        detail.set_text(answer);
        button.set_visible(false);
    });
    content.append(&faq);
    pop.connect_closed(move |_| {
        text.set_text(brief);
        faq.set_visible(true);
    });
    pop.set_child(Some(&content));
    let button = gtk::MenuButton::builder()
        .label("?")
        .tooltip_text(question)
        .valign(gtk::Align::Center)
        .popover(&pop)
        .build();
    button.add_css_class("flat");
    button.add_css_class("circular");
    button.add_css_class("cpyshare-help");
    // A custom child suppresses GTK's menu arrow. Older GTK uses the CSS fallback.
    if button.has_property("child") {
        button.set_property("child", gtk::Label::new(Some("?")));
    }
    button
}

fn heading(title: &str, topic: &str) -> gtk::Box {
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 5);
    let title = label(title);
    title.add_css_class("heading");
    row.append(&title);
    row.append(&help(topic));
    row
}

fn faq() -> gtk::Box {
    let body = column(10);
    let title = label("Frequently asked questions");
    title.add_css_class("title-3");
    body.append(&title);
    let search = gtk::SearchEntry::builder()
        .placeholder_text("Search questions and answers")
        .build();
    body.append(&search);
    let mut rows = vec![];
    for (_, question, answer) in topics() {
        let item = gtk::Expander::new(None);
        item.set_label_widget(Some(&label(question)));
        let text = label(answer);
        text.set_margin_top(6);
        text.set_margin_start(18);
        text.set_selectable(true);
        item.set_child(Some(&text));
        body.append(&item);
        rows.push((item, format!("{question} {answer}").to_lowercase()));
    }
    let empty = label("No matching questions.");
    empty.set_visible(false);
    body.append(&empty);
    search.connect_search_changed(move |field| {
        let query = field.text().trim().to_lowercase();
        let mut found = false;
        for (row, words) in &rows {
            let visible = words.contains(&query);
            row.set_visible(visible);
            found |= visible;
        }
        empty.set_visible(!found);
    });
    body.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    body.append(&label(concat!(
        "cpyshare control ",
        env!("CARGO_PKG_VERSION"),
        " · Apache 2.0\nWith scrcpy, Android Debug Bridge, Audio Share, adblib and ZXing."
    )));
    body.append(&gtk::LinkButton::with_label(
        env!("CARGO_PKG_REPOSITORY"),
        "Project on GitHub",
    ));
    body
}

fn tabs(body: &gtk::Box, primary: bool) -> gtk::Stack {
    let stack = gtk::Stack::new();
    stack.set_vhomogeneous(false);
    stack.set_hhomogeneous(false);
    let switch = gtk::StackSwitcher::new();
    switch.set_stack(Some(&stack));
    switch.set_margin_start(18);
    switch.set_margin_end(18);
    switch.set_hexpand(true);
    switch.set_halign(gtk::Align::Fill);
    if primary {
        if let Some(layout) = switch.layout_manager().and_downcast::<gtk::BoxLayout>() {
            layout.set_homogeneous(true);
        }
    } else {
        switch.add_css_class("secondary-tabs");
    }
    switch.add_css_class("cpyshare-tabs");
    body.append(&switch);
    body.append(&stack);
    stack
}

pub(crate) type DisplayName = Rc<std::cell::RefCell<String>>;

fn profile_editor(
    profile: &profiles::DeviceProfile,
    devices: &DeviceControls,
    startup: &gtk::ComboBoxText,
    display_name: DisplayName,
) -> gtk::Box {
    let area = column(8);
    let line = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    let name = gtk::Entry::builder()
        .text(&profile.name)
        .max_length(48)
        .hexpand(true)
        .build();
    let save = gtk::Button::with_label("Save name");
    let submit = save.downgrade();
    name.connect_activate(move |_| {
        if let Some(button) = submit.upgrade() {
            button.emit_clicked();
        }
    });
    let feedback = devices.result.clone();
    let id = profile.id.clone();
    let pickers = [devices.picker.downgrade(), startup.downgrade()];
    line.append(&name);
    line.append(&save);
    area.append(&label("Device name"));
    area.append(&line);
    save.connect_clicked(move |_| {
        let value = name.text().trim().to_string();
        if let Err(e) = profiles::with_store(|store| store.rename(&id, &value)) {
            feedback.set_text(&e.to_string());
            return;
        }
        display_name.replace(value.clone());
        // Relabel by ID without changing either selection or rebuilding the window.
        for picker in pickers.iter().filter_map(|p| p.upgrade()) {
            if let Some(model) = picker.model().and_downcast::<gtk::ListStore>() {
                model.foreach(|_, _, iter| {
                    if model.get::<String>(iter, picker.id_column()) != id {
                        return false;
                    }
                    model.set(iter, &[(0, &value)]);
                    true
                });
            }
        }
        name.set_text(&value);
        feedback.set_text("Name saved. Existing streams keep their labels until restarted.");
    });
    area.append(&heading("Connection · Automatic", "transport"));
    let usb = profile
        .settings
        .get("USB")
        .map(String::as_str)
        .filter(|s| !s.is_empty())
        .unwrap_or("No saved serial");
    let serial = label(&format!("USB first · {usb}"));
    serial.set_selectable(true);
    area.append(&serial);
    area
}

struct Preferences {
    body: gtk::Box,
    scope: gtk::Stack,
    general: gtk::Stack,
    theme: gtk::DropDown,
    device: gtk::Stack,
    picker: gtk::Box,
}

fn preferences(
    profile: &profiles::DeviceProfile,
    status: &gtk::Label,
    devices: &DeviceControls,
    advanced: &gtk::Box,
    audio_settings: &gtk::Box,
) -> Preferences {
    let id = &profile.id;
    let body = column(8);
    body.set_margin_top(10);
    let scope = tabs(&body, true);
    let device_body = column(8);
    let general_body = column(8);
    scope.add_titled(&device_body, Some("device"), "Device settings");
    scope.add_titled(&general_body, Some("general"), "General");
    scope.add_titled(&page(&faq()), Some("help"), "Help");
    let picker = column(0);
    picker.set_hexpand(true);
    picker.set_margin_start(18);
    picker.set_margin_end(18);
    device_body.append(&picker);
    let tabs = tabs(&device_body, false);
    let general = self::tabs(&general_body, false);

    let app = column(12);
    let (theme_row, theme) = crate::appearance::picker(status);
    app.append(&theme_row);
    app.append(&crate::desktop::controls());
    let (login, startup) = crate::login_row();
    app.append(&login);
    general.add_titled(&page(&app), Some("app"), "App");
    let shared = column(12);
    let title = label("Audio streaming");
    title.add_css_class("title-3");
    shared.append(&title);
    shared.append(&heading("Device A → PC → Device B", "bridge"));
    let bridge = crate::direct_audio::bridge();
    shared.append(&bridge);
    shared.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    shared.append(&heading("Device → PC", "direct"));
    shared.append(&crate::direct_audio::receiver());
    general.add_titled(&page(&shared), Some("audio"), "Audio");
    let tools = diagnostics();
    let faq_link = gtk::Button::with_label("FAQ & Help");
    let target = scope.downgrade();
    faq_link.connect_clicked(move |_| {
        if let Some(stack) = target.upgrade() {
            stack.set_visible_child_name("help");
        }
    });
    tools.prepend(&faq_link);
    general.add_titled(&page(&tools), Some("extra"), "Extra");

    let device = column(12);
    let display_name = Rc::new(std::cell::RefCell::new(profile.name.clone()));
    let (companion, pc_audio) = crate::audio_share::panels(display_name.clone());
    let editor = profile_editor(profile, devices, &startup, display_name.clone());
    editor.add_css_class("cp-panel");
    device.append(&editor);
    let pairing = crate::pairing_box(status);
    pairing.add_css_class("cp-panel");
    device.append(&pairing);
    let warning = label(crate::audio_share::LEGACY_WARNING);
    warning.add_css_class("warning");
    device.append(&warning);
    device.append(&gtk::Separator::new(gtk::Orientation::Horizontal));

    device.append(&heading("Automation", "startup"));
    device.append(&crate::usb_start::controls(id));
    device.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    device.append(&connection_tools(status));
    device.append(&devices.add);
    device.append(&devices.remove);
    tabs.add_titled(&page(&device), Some("profile"), "Profile");

    let companion_page = column(12);
    companion_page.append(&heading("Companion pairing", "pair"));
    companion.add_css_class("cp-panel");
    companion_page.append(&companion);
    for (permission, title) in [
        ("DASHBOARD_ID", "Allow control and preview of all PC profiles"),
        ("KEYPAD_ID", "Allow manual lock-screen keys on other profiles"),
    ] {
        let check = gtk::CheckButton::with_label(title);
        let identity = profile.settings.get("COMPANION_ID");
        check.set_active(identity.is_some() && identity == profile.settings.get(permission));
        let (id, status) = (id.clone(), status.clone());
        check.connect_toggled(move |check| {
            let result = profiles::with_store(|store| {
                let controller = store.devices.iter_mut().find(|d| d.id == id && d.id == store.active_device)
                    .ok_or_else(|| std::io::Error::other("Reopen the selected profile."))?;
                if check.is_active() {
                    let identity = controller.settings.get("COMPANION_ID")
                        .ok_or_else(|| std::io::Error::other("Pair this controller first."))?.clone();
                    controller.settings.insert(permission.into(), identity);
                } else {
                    controller.settings.remove(permission);
                }
                Ok(())
            });
            if let Err(e) = result {
                status.set_text(&e.to_string());
                if check.is_active() { check.set_active(false); }
            }
        });
        companion_page.append(&check);
    }
    tabs.add_titled(&page(&companion_page), Some("companion"), "Companion");

    let stream = column(14);
    let window = group();
    let (fullscreen, active) =
        crate::window_preference_row("Fullscreen", "WINDOW_FULLSCREEN", status);
    let (borderless, _) =
        crate::window_preference_row("Borderless window", "WINDOW_BORDERLESS", status);
    item(&window, "", &fullscreen);
    let borderless_row = item(&window, "", &borderless);
    borderless_row.set_tooltip_text(Some(
        "Fullscreen takes priority. Turn it off to use your saved borderless preference.",
    ));
    borderless_row.set_sensitive(!crate::on_off::active(&active));
    active.connect_state_notify(move |action| {
        borderless_row.set_sensitive(!crate::on_off::active(action));
    });
    stream.append(&window);
    stream.prepend(&heading("Window", "video"));
    let audio = column(10);
    audio.append(&heading("Device → PC", "duplicate"));
    let silence = crate::mixer::Silence::default();
    let (playback, share_volume) = crate::mixer::panel(id.to_owned(), silence.clone());
    let sound = group();
    item(
        &sound,
        "",
        &crate::flag_row("Duplicate audio", "AUDIO_DUP", status),
    );
    let (floor, info) = crate::volume_floor::controls(id, status, silence);
    item(&sound, "", &floor);
    audio.append(&sound);
    audio.append(&info);
    audio.append(&playback);
    audio.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    audio.append(&heading("PC → Device", "share"));
    audio.append(&pc_audio);
    audio.append(&share_volume);
    audio.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    audio.append(&heading("Device A → PC → Device B", "bridge"));
    let shortcut = gtk::Button::with_label("PC audio bridge  ·  General settings  ›");
    let (root, target) = (scope.downgrade(), general.downgrade());
    shortcut.connect_clicked(move |_| {
        if let (Some(root), Some(target)) = (root.upgrade(), target.upgrade()) {
            root.set_visible_child_name("general");
            target.set_visible_child_name("audio");
            bridge.set_expanded(true);
        }
    });
    audio.append(&shortcut);
    audio.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    let quality = label("Mirroring audio quality");
    quality.add_css_class("heading");
    audio.append(&quality);
    audio.append(audio_settings);
    tabs.add_titled(&page(&audio), Some("audio"), "Audio");
    let video_title = label("Video settings");
    video_title.add_css_class("heading");
    stream.append(&video_title);
    stream.append(advanced);
    stream.append(&live_controls(profile, status));
    tabs.add_titled(&page(&stream), Some("stream"), "Video");

    let capture = column(14);
    capture.append(&heading("Microphone & webcam", "camera"));
    capture.append(&crate::mic_meter::row());
    capture.append(&crate::webcam_controls::controls(status, display_name));
    tabs.add_titled(&page(&capture), Some("capture"), "Mic & camera");
    // Distribute spare width without forcing the longest label onto every tab.
    for stack in [&scope, &tabs, &general] {
        if let Some(switch) = stack.prev_sibling() {
            let mut child = switch.first_child();
            while let Some(button) = child {
                button.set_hexpand(true);
                child = button.next_sibling();
            }
        }
    }
    Preferences {
        body,
        scope,
        general,
        theme,
        device: tabs,
        picker,
    }
}

fn feedback(label: &gtk::Label) -> gtk::Box {
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    label.set_hexpand(true);
    label.set_max_width_chars(40);
    label.set_margin_start(16);
    let close = gtk::Button::from_icon_name("window-close-symbolic");
    close.add_css_class("flat");
    close.set_tooltip_text(Some("Dismiss"));
    let message = label.clone();
    close.connect_clicked(move |_| message.set_text(""));
    row.append(label);
    row.append(&close);
    row.set_visible(!label.text().is_empty());
    let weak = row.downgrade();
    label.connect_label_notify(move |label| {
        if let Some(row) = weak.upgrade() {
            row.set_visible(!label.text().is_empty());
        }
    });
    row
}

pub fn show(app: &adw::Application) {
    show_at(app, None);
}

pub fn show_at(app: &adw::Application, device_tab: Option<&str>) {
    let root = column(0);
    let header = adw::HeaderBar::new();
    root.append(&header);
    let win = adw::ApplicationWindow::builder()
        .application(app)
        .title("cpyshare control")
        .default_width(WIDTH)
        .default_height(HEIGHT)
        .content(&root)
        .build();
    win.add_css_class("cpyshare");
    let status = label("");
    let devices = crate::device_controls(&status);
    let body = column(16);
    let pages = gtk::Stack::new();
    pages.set_vhomogeneous(false);
    pages.set_hhomogeneous(false);
    pages.set_transition_type(gtk::StackTransitionType::Crossfade);
    pages.add_named(&page(&body), Some("session"));
    root.append(&pages);
    root.append(&feedback(&devices.result));
    root.append(&feedback(&status));

    let Ok(device) = profiles::active_profile() else {
        let welcome = adw::StatusPage::new();
        welcome.set_icon_name(Some("local.cpyshare.control"));
        welcome.set_title("Connect your first device");
        welcome.set_description(Some(
            "Add a USB serial or a Wi-Fi address to start mirroring.",
        ));
        devices.add.add_css_class("suggested-action");
        devices.add.add_css_class("pill");
        devices.add.set_halign(gtk::Align::Center);
        welcome.set_child(Some(&devices.add));
        body.append(&welcome);
        body.append(&crate::screen_view::receiver());
        body.append(&crate::rustdesk::panel());
        let audio = label("Audio streaming");
        audio.add_css_class("title-3");
        body.append(&audio);
        body.append(&crate::direct_audio::receiver());
        body.append(&crate::direct_audio::bridge());
        let tools = gtk::Expander::new(Some("Extra"));
        let options = column(10);
        options.append(&crate::desktop::controls());
        tools.set_child(Some(&options));
        body.append(&tools);
        let (_, theme) = crate::appearance::picker(&status);
        body.append(&crate::appearance::shortcut(&theme));
        body.append(&crate::backup::button());
        let help = gtk::Expander::new(Some("FAQ & Help"));
        help.set_child(Some(&faq()));
        body.append(&help);
        win.present();
        return;
    };

    let hero = gtk::Box::new(gtk::Orientation::Horizontal, 10);
    let image = gtk::Image::from_icon_name("tablet-symbolic");
    image.set_pixel_size(32);
    image.set_valign(gtk::Align::Center);
    image.add_css_class("cpyshare-icon");
    let identity = column(1);
    devices.picker.add_css_class("cpyshare-choice");
    devices.picker.set_tooltip_text(Some("Selected device"));
    let summary = label("Checking session…");

    summary.set_margin_start(6);
    summary.set_max_width_chars(30);
    let picker_row = gtk::Box::new(gtk::Orientation::Horizontal, 4);
    let remove = gtk::Button::from_icon_name("user-trash-symbolic");
    remove.set_tooltip_text(Some("Remove selected device…"));
    remove.add_css_class("flat");
    let feedback = devices.result.clone();
    remove.connect_clicked(move |button| crate::confirm_device_removal(button, &feedback));
    picker_row.append(&devices.picker);
    let rename = gtk::Button::from_icon_name("document-edit-symbolic");
    rename.set_tooltip_text(Some("Edit device profile…"));
    rename.add_css_class("flat");
    let add = gtk::Button::from_icon_name("list-add-symbolic");
    add.set_tooltip_text(Some("Add device…"));
    add.add_css_class("flat");
    let dialog = devices.add.clone();
    add.connect_clicked(move |_| dialog.emit_clicked());
    picker_row.append(&add);
    picker_row.append(&rename);
    picker_row.append(&remove);
    identity.append(&picker_row);
    identity.append(&summary);
    let hint_text = label(&connection_hint(&device));
    let restart = gtk::Button::with_label("Restart video");
    restart.set_visible(false);
    restart.set_tooltip_text(Some(crate::external::RESTART_NOTE));
    {
        let id = device.id.clone();
        let status = status.clone();
        restart.connect_clicked(move |button| {
            if let Some(live) = crate::external::current(&id)
                && live.video()
            {
                crate::external::change(
                    id.clone(),
                    live,
                    crate::external::Change::Restart,
                    &status,
                    button.clone().upcast(),
                );
            } else if button.label().as_deref() == Some("Restart session") {
                let Some(win) = button.root().and_then(|r| r.downcast::<gtk::Window>().ok()) else {return};
                let dialog = gtk::MessageDialog::builder().transient_for(&win).modal(true)
                    .text("Restart this session?").secondary_text("Video and playback will pause briefly.").build();
                dialog.add_button("Cancel", gtk::ResponseType::Cancel);
                dialog.add_button("Restart", gtk::ResponseType::Accept);
                let (id, status) = (id.clone(), status.clone());
                dialog.connect_response(move |d, response| {
                    d.close();
                    if response != gtk::ResponseType::Accept { return; }
                    let (id, status) = (id.clone(), status.clone());
                    glib::spawn_future_local(async move {
                        let outcome = gio::spawn_blocking(move || sessions::restart_if_running(&id)).await;
                        if !matches!(outcome, Ok(Ok(()))) {status.set_text("Could not restart this session.");}
                    });
                });
                dialog.present();
            }
        });
    }
    let live_panel = live_controls(&device, &status);
    live_panel.set_visible(false);
    let action = session(device.id.clone(), &summary, &hint_text, &restart, &live_panel, &status);
    hero.append(&image);
    hero.append(&identity);
    picker_row.append(&action);
    let title = label("Mirroring");
    title.add_css_class("title-2");
    let top = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    title.set_hexpand(true);
    top.append(&title);
    let audio_link = gtk::Button::with_label("Audio streaming");
    audio_link.add_css_class("cp-nav");
    top.append(&audio_link);
    body.append(&top);
    body.append(&crate::screen_view::receiver());
    body.append(&crate::rustdesk::panel());
    let session_card = column(8);
    session_card.add_css_class("cp-panel");
    session_card.append(&hero);
    body.append(&session_card);

    let hint = gtk::Box::new(gtk::Orientation::Horizontal, 10);
    hint.append(&gtk::Image::from_icon_name("network-wireless-symbolic"));
    hint_text.add_css_class("caption");
    hint_text.set_hexpand(true);
    hint.append(&hint_text);
    hint.append(&restart);

    session_card.append(&hint);
    session_card.append(&live_panel);
    let windows = gtk::Expander::new(Some("Android windows & connection health"));
    windows.set_child(Some(&crate::windows::panel(crate::windows::Target::Profile(device.id.clone()))));
    body.append(&windows);

    let (preset, advanced, audio_settings) = presets(&status);
    let list = group();
    let preset_row = item(&list, "power-profile-performance-symbolic", &preset);
    let video_row = item(
        &list,
        "video-display-symbolic",
        &crate::flag_row("Video and input", "ENABLE_VIDEO", &status),
    );
    item(
        &list,
        "audio-volume-high-symbolic",
        &crate::flag_row("Play audio", "ENABLE_AUDIO", &status),
    );
    item(
        &list,
        "tablet-symbolic",
        &crate::device_screen::row(&status),
    );
    let (cursor, _) = crate::window_preference_row("Cursor", "MOUSE_FREE", &status);
    // Phone and pointer, drawn in the current foreground at any scale.
    let pointer = gtk::DrawingArea::new();
    pointer.add_css_class("dim-label");
    pointer.set_margin_end(4);
    pointer.set_content_width(22);
    pointer.set_content_height(22);
    pointer.set_valign(gtk::Align::Center);
    pointer.set_draw_func(|area, cr, _, _| {
        cr.set_source_color(&area.style_context().color());
        cr.set_line_width(1.7);
        cr.set_line_join(gtk::cairo::LineJoin::Round);
        cr.set_line_cap(gtk::cairo::LineCap::Round);
        cr.move_to(16., 6.);
        cr.line_to(16., 3.);
        cr.curve_to(16., 2., 15., 1., 14., 1.);
        cr.line_to(4., 1.);
        cr.curve_to(3., 1., 2., 2., 2., 3.);
        cr.line_to(2., 19.);
        cr.curve_to(2., 20., 3., 21., 4., 21.);
        cr.line_to(10., 21.);
        cr.move_to(7., 4.);
        cr.line_to(11., 4.);
        cr.move_to(9., 9.);
        cr.line_to(21., 14.);
        cr.line_to(16., 16.);
        cr.line_to(14., 21.);
        cr.close_path();
        let _ = cr.stroke();
    });
    cursor.prepend(&pointer);
    item(&list, "", &cursor);
    body.append(&list);

    let capture = gtk::Box::new(gtk::Orientation::Horizontal, 10);
    capture.set_homogeneous(true);
    for control in [
        crate::microphones::row(&status),
        crate::webcams::row(&win, &device.id, &status),
    ] {
        control.add_css_class("card");
        control.add_css_class("cpyshare-capture");
        capture.append(&control);
    }
    body.append(&capture);
    let prefs = preferences(&device, &status, &devices, &advanced, &audio_settings);
    pages.add_named(&prefs.body, Some("preferences"));

    let compact = gtk::ToggleButton::new();
    compact.set_icon_name("view-restore-symbolic");
    compact.set_tooltip_text(Some("Compact view"));
    header.pack_start(&compact);
    let settings = gtk::ToggleButton::new();
    settings.set_icon_name("preferences-system-symbolic");
    settings.set_tooltip_text(Some("Preferences"));
    header.pack_end(&settings);
    let footer = gtk::Box::new(gtk::Orientation::Horizontal, 10);
    let preferences_link = gtk::Button::with_label("Preferences");
    footer.set_homogeneous(true);
    footer.add_css_class("dashboard-footer");
    let help_link = gtk::Button::with_label("FAQ & Help");
    for link in [&preferences_link, &help_link] {
        link.add_css_class("cp-nav");
    }
    footer.append(&preferences_link);
    footer.append(&crate::appearance::shortcut(&prefs.theme));
    footer.append(&crate::backup::button());
    footer.append(&help_link);
    body.append(&footer);
    let stop_all = gtk::Button::with_label("Stop all sessions");
    stop_all.add_css_class("cp-nav");
    crate::appearance::session_action(&stop_all, true);
    let feedback = status.clone();
    stop_all.connect_clicked(move |button| {
        let Some(window) = button.root().and_then(|r| r.downcast::<gtk::Window>().ok()) else {
            return;
        };
        let dialog = gtk::MessageDialog::builder()
            .transient_for(&window)
            .modal(true)
            .text("Stop all sessions?")
            .secondary_text("This stops mirroring, playback, microphone, webcam and Audio Share sessions across all devices.")
            .build();
        dialog.add_css_class("cpyshare-dialog");
        dialog.add_button("Cancel", gtk::ResponseType::Cancel);
        let confirm = dialog.add_button("Stop all", gtk::ResponseType::Accept);
        confirm.add_css_class("cpyshare-stop");
        dialog.set_default_response(gtk::ResponseType::Cancel);
        let status = feedback.clone();
        dialog.connect_response(move |dialog, response| {
            dialog.close();
            if response == gtk::ResponseType::Accept {
                crate::stop_all_sessions(&status);
            }
        });
        dialog.present();
    });
    body.append(&stop_all);
    for (link, page) in [
        (preferences_link, "device"),
        (audio_link, "general"),
        (help_link, "help"),
    ] {
        let open = settings.downgrade();
        let scope = prefs.scope.downgrade();
        let general = prefs.general.downgrade();
        link.connect_clicked(move |_| {
            if let (Some(open), Some(scope), Some(general)) =
                (open.upgrade(), scope.upgrade(), general.upgrade())
            {
                scope.set_visible_child_name(page);
                if page == "general" {
                    general.set_visible_child_name("audio");
                }
                open.set_active(true);
            }
        });
    }
    let open = settings.downgrade();
    let (scope, tab) = (prefs.scope.downgrade(), prefs.device.downgrade());
    rename.connect_clicked(move |_| {
        if let (Some(open), Some(scope), Some(tab)) =
            (open.upgrade(), scope.upgrade(), tab.upgrade())
        {
            scope.set_visible_child_name("device");
            tab.set_visible_child_name("profile");
            open.set_active(true);
        }
    });
    let picker = devices.picker;
    let slot = prefs.picker;
    let weak = win.downgrade();
    compact.connect_toggled(move |button| {
        let small = button.is_active();
        button.set_icon_name(if small {
            "view-fullscreen-symbolic"
        } else {
            "view-restore-symbolic"
        });
        button.set_tooltip_text(Some(if small { "Full view" } else { "Compact view" }));
        top.set_visible(!small);
        footer.set_visible(!small);
        stop_all.set_visible(!small);
        image.set_visible(!small);
        windows.set_visible(!small);
        video_row.set_visible(!small);
        preset_row.set_visible(!small);
        if let Some(window) = weak.upgrade() {
            window.set_default_size(WIDTH, if small { HEIGHT - 235 } else { HEIGHT });
        }
    });
    let tab = prefs.device.clone();
    let preferences = devices.preferences;
    let weak = win.downgrade();
    settings.connect_toggled(move |button| {
        let open = button.is_active();
        compact.set_sensitive(!open);
        if open {
            preferences.set(Some(&tab));
            picker_row.remove(&picker);
            slot.append(&picker);
        } else {
            preferences.set(None);
            slot.remove(&picker);
            picker_row.prepend(&picker);
        }
        button.set_icon_name(if open {
            "go-previous-symbolic"
        } else {
            "preferences-system-symbolic"
        });
        button.set_tooltip_text(Some(if open {
            "Back to session"
        } else {
            "Preferences"
        }));
        pages.set_visible_child_name(if open { "preferences" } else { "session" });
        if let Some(window) = weak.upgrade() {
            window.set_title(Some(if open {
                "Preferences"
            } else {
                "cpyshare control"
            }));
        }
    });
    if let Some(name) = device_tab {
        prefs.device.set_visible_child_name(name);
        settings.set_active(true);
    }
    win.present();
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn hint_follows_the_selected_devices_saved_port() {
        let mut device = profiles::DeviceProfile {
            id: "demo".into(),
            name: "Test".into(),
            settings: Default::default(),
        };
        device.settings.insert("USB".into(), "serial".into());
        assert!(!connection_hint(&device).contains("5555"));
        device
            .settings
            .insert("WIFI".into(), "192.0.2.1:5555".into());
        assert_eq!(
            connection_hint(&device),
            "USB first · Saved Wi-Fi port 5555"
        );
        device
            .settings
            .insert("LAST_WIFI".into(), "192.0.2.1:35551".into());
        assert_eq!(
            connection_hint(&device),
            "USB first · Saved Wi-Fi port 35551"
        );
        device.settings.remove("USB");
        assert_eq!(connection_hint(&device), "Saved Wi-Fi port 35551");
    }
}
