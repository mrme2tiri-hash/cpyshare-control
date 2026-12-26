//! Native control panel. Device selection rebuilds the window, so keep the
//! active service ID fixed for this window's lifetime and release polls on close.
use crate::{DeviceControls, engine, profiles, sessions};
use adw::prelude::*;
use gtk::{gio, glib};
use std::cell::Cell;
use std::rc::Rc;
use std::time::Duration;

const WIDTH: i32 = 432;
const HEIGHT: i32 = 548;
pub(crate) type Profile = &'static [(&'static str, &'static str)];
pub(crate) const LATENCY: Profile = &[("MAX_SIZE", "800"), ("MAX_FPS", "30"), ("VIDEO_BR", "4M")];
pub(crate) const QUALITY: Profile = &[("MAX_SIZE", "1280"), ("MAX_FPS", "30"), ("VIDEO_BR", "8M")];

pub fn install_style() {
    let css = gtk::CssProvider::new();
    css.load_from_data("
        .cpyshare-tabs button { min-width: 54px; padding: 5px 9px; }
        .cpyshare-choice button { background: transparent; box-shadow: none; padding: 2px 6px; }
        .cpyshare-choice button:hover { background-color: alpha(currentColor, 0.07); }
        .cpyshare-choice { font-weight: bold; font-size: 1.18em; }
        .cpyshare-icon { border-radius: 14px; padding: 11px; background: alpha(@accent_color, 0.13); color: @accent_color; }
        .cpyshare-stop { color: @destructive_color; background-color: alpha(@destructive_color, 0.12); }
        .cpyshare-stop:hover { background-color: alpha(@destructive_color, 0.2); }
        .cpyshare-controls > row { padding: 0 14px; min-height: 50px; }
        .cpyshare-capture { padding: 8px 10px 10px; }
        .on-off button { min-width: 32px; min-height: 28px; padding: 1px 9px; font-size: 0.88em; font-weight: bold; }
        .on-off button.on:checked { background-color: @accent_bg_color; color: @accent_fg_color; }
        .on-off button.off:checked { background-color: alpha(currentColor, 0.19); }
        .on-off button:not(:checked) { background-color: alpha(currentColor, 0.05); font-weight: normal; }
        .on-off button:not(:checked):hover { background-color: alpha(currentColor, 0.12); }
    ");
    if let Some(display) = gtk::gdk::Display::default() {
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

fn session(
    id: String,
    summary: &gtk::Label,
    hint: &gtk::Label,
    restart: &gtk::Button,
    message: &gtk::Label,
) -> gtk::Button {
    let action = gtk::Button::with_label("Start");
    action.set_valign(gtk::Align::Center);
    action.set_sensitive(false);
    action.add_css_class("pill");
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
                    Ok::<_, std::io::Error>((state, connection_hint(&device)))
                })
                .await;
                let Some(button) = weak.upgrade() else {
                    break;
                };
                if current == generation.get() && !pending.get() {
                    match result {
                        Ok(Ok(((state, options), detail))) => {
                            crate::external::refresh(&id, &options);
                            if let Some(restart) = restart.upgrade() {
                                restart.set_visible(options.video());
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
                            let (verb, style) = if state.running {
                                ("Stop", "cpyshare-stop")
                            } else {
                                ("Start", "suggested-action")
                            };
                            if button.label().as_deref() != Some(verb)
                                || !button.has_css_class(style)
                            {
                                button.set_label(verb);
                                button.remove_css_class("cpyshare-stop");
                                button.remove_css_class("suggested-action");
                                button.add_css_class(style);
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

fn diagnostics(status: &gtk::Label) -> gtk::Box {
    let body = column(12);
    body.append(&crate::desktop::controls());
    body.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    let recover = gtk::Button::with_label("Recover selected device");
    let stop = gtk::Button::with_label("Stop all sessions");
    stop.add_css_class("destructive-action");
    let st = status.clone();
    recover.connect_clicked(move |_| crate::recover(&st));
    let st = status.clone();
    stop.connect_clicked(move |_| crate::stop_all_sessions(&st));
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
    body.append(&crate::log_box());
    body.append(&stop);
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

fn preferences(
    id: &str,
    status: &gtk::Label,
    devices: &DeviceControls,
    advanced: &gtk::Box,
    audio_settings: &gtk::Box,
) -> gtk::Box {
    let body = column(6);
    let tabs = gtk::Stack::new();
    tabs.set_vhomogeneous(false);
    let navigation = gtk::StackSwitcher::new();
    navigation.set_stack(Some(&tabs));
    navigation.add_css_class("cpyshare-tabs");
    navigation.set_halign(gtk::Align::Center);
    navigation.set_margin_top(10);
    body.append(&navigation);
    body.append(&tabs);

    let device = column(15);
    let (companion, pc_audio) = crate::audio_share::panels();
    device.append(&companion);
    device.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    device.append(&devices.add);
    device.append(&crate::usb_start::controls(id));
    device.append(&label("USB takes priority and prepares port 5555. Without USB, the last working Wi-Fi address is tried first."));
    device.append(&crate::pairing_box(status));
    let warning = label(crate::audio_share::LEGACY_WARNING);
    warning.add_css_class("warning");
    device.append(&warning);
    device.append(&gtk::Separator::new(gtk::Orientation::Horizontal));

    device.append(&devices.remove);
    tabs.add_titled(&page(&device), Some("device"), "Pairing");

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
    stream.append(&label("Fullscreen takes priority over Borderless. For an external mirror, choose Restart video on the main panel to apply these settings."));
    let audio = column(14);
    audio.append(&crate::direct_audio::bridge());
    audio.append(&crate::direct_audio::receiver());
    audio.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    let volumes = label("Audio volume and levels");
    volumes.add_css_class("heading");
    audio.append(&volumes);
    let silence = crate::mixer::Silence::default();
    audio.append(&crate::mixer::panel(id.to_owned(), silence.clone()));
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
    audio.append(&label("Duplicate audio ON keeps sound on Android 13+ too. Choose OFF for PC-only sound or if an app blocks duplication. Video stays on."));
    audio.append(audio_settings);
    audio.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    audio.append(&pc_audio);
    tabs.add_titled(&page(&audio), Some("audio"), "Audio");
    let heading = label("Video settings");
    heading.add_css_class("heading");
    stream.append(&heading);
    stream.append(advanced);
    tabs.add_titled(&page(&stream), Some("stream"), "Video");

    let capture = column(14);
    capture.append(&crate::mic_meter::row());
    capture.append(&crate::webcam_controls::controls(status));
    tabs.add_titled(&page(&capture), Some("capture"), "Mic & camera");
    let extra = diagnostics(status);
    extra.prepend(&crate::login_row());
    tabs.add_titled(&page(&extra), Some("tools"), "Extra");
    body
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
        body.append(&crate::direct_audio::receiver());
        body.append(&crate::direct_audio::bridge());
        let tools = gtk::Expander::new(Some("Tools"));
        tools.set_child(Some(&crate::desktop::controls()));
        body.append(&tools);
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
    rename.set_tooltip_text(Some("Rename selected device…"));
    rename.add_css_class("flat");
    rename.connect_clicked(move |button| {
        let Some(window) = button.root().and_then(|r| r.downcast::<gtk::Window>().ok()) else {
            return;
        };
        let Ok(current) = profiles::active_profile() else {
            return;
        };
        let dialog = gtk::Dialog::builder()
            .title("Rename device")
            .modal(true)
            .transient_for(&window)
            .default_width(360)
            .build();
        dialog.add_button("Cancel", gtk::ResponseType::Cancel);
        dialog
            .add_button("Rename", gtk::ResponseType::Accept)
            .add_css_class("suggested-action");
        dialog.set_default_response(gtk::ResponseType::Accept);
        let body = column(10);
        body.set_margin_start(16);
        body.set_margin_end(16);
        body.set_margin_top(16);
        body.set_margin_bottom(16);
        let entry = gtk::Entry::builder()
            .text(&current.name)
            .max_length(48)
            .activates_default(true)
            .build();
        let feedback =
            label("This changes the profile name. Open streams keep their labels until restarted.");
        body.append(&entry);
        body.append(&feedback);
        dialog.content_area().append(&body);
        dialog.connect_response(move |dialog, response| {
            if response == gtk::ResponseType::Accept {
                if let Err(e) =
                    profiles::with_store(|store| store.rename(&current.id, &entry.text()))
                {
                    feedback.set_text(&e.to_string());
                    return;
                }
                if let Some(app) = window.application().and_downcast::<adw::Application>() {
                    show(&app);
                    window.close();
                }
            }
            dialog.close();
        });
        dialog.present();
    });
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
            }
        });
    }
    let action = session(device.id.clone(), &summary, &hint_text, &restart, &status);
    hero.append(&image);
    hero.append(&identity);
    hero.append(&action);
    body.append(&hero);

    let hint = gtk::Box::new(gtk::Orientation::Horizontal, 10);
    hint.append(&gtk::Image::from_icon_name("network-wireless-symbolic"));
    hint_text.add_css_class("caption");
    hint_text.set_hexpand(true);
    hint.append(&hint_text);
    hint.append(&restart);

    body.append(&hint);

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
    item(&list, "input-mouse-symbolic", &cursor);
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
    pages.add_named(
        &preferences(&device.id, &status, &devices, &advanced, &audio_settings),
        Some("preferences"),
    );

    let compact = gtk::ToggleButton::new();
    compact.set_icon_name("view-restore-symbolic");
    compact.set_tooltip_text(Some("Compact view"));
    header.pack_start(&compact);
    let settings = gtk::ToggleButton::new();
    settings.set_icon_name("preferences-system-symbolic");
    settings.set_tooltip_text(Some("Preferences"));
    header.pack_end(&settings);
    let weak = win.downgrade();
    compact.connect_toggled(move |button| {
        let small = button.is_active();
        button.set_icon_name(if small {
            "view-fullscreen-symbolic"
        } else {
            "view-restore-symbolic"
        });
        button.set_tooltip_text(Some(if small { "Full view" } else { "Compact view" }));
        image.set_visible(!small);
        video_row.set_visible(!small);
        preset_row.set_visible(!small);
        if let Some(window) = weak.upgrade() {
            window.set_default_size(WIDTH, if small { HEIGHT - 100 } else { HEIGHT });
        }
    });
    let weak = win.downgrade();
    settings.connect_toggled(move |button| {
        let open = button.is_active();
        compact.set_sensitive(!open);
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
            window.set_default_size(
                WIDTH,
                if open {
                    585
                } else if compact.is_active() {
                    HEIGHT - 100
                } else {
                    HEIGHT
                },
            );
        }
    });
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
