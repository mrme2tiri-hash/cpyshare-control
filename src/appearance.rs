//! Local desktop appearance. The selected palette is shared by every profile.
use crate::profiles;
use adw::prelude::*;

thread_local! {
    static CSS: gtk::CssProvider = gtk::CssProvider::new();
}

pub(crate) const THEMES: [&str; 3] = ["Blue", "AMOLED Dark", "Light"];

pub(crate) fn selected() -> usize {
    profiles::directory()
        .ok()
        .and_then(|dir| std::fs::read_to_string(dir.join("theme")).ok())
        .and_then(|name| THEMES.iter().position(|v| *v == name.trim()))
        .unwrap_or(0)
}

pub(crate) fn apply(index: usize) {
    let (page, card, fill, ink, accent, on) = match index {
        1 => (
            "#000000", "#151515", "#292929", "#ffffff", "#ffffff", "#000000",
        ),
        2 => (
            "#f3f6fa", "#ffffff", "#e2eaf5", "#142237", "#155ea8", "#ffffff",
        ),
        _ => (
            "#0e1621", "#192638", "#2a3c53", "#f0f5ff", "#9ecbff", "#102034",
        ),
    };
    adw::StyleManager::default().set_color_scheme(if index == 2 {
        adw::ColorScheme::ForceLight
    } else {
        adw::ColorScheme::ForceDark
    });
    let (start, stop) = if index == 2 {
        ("#00582e", "#96152b")
    } else {
        ("#99f5c2", "#ffb6bc")
    };
    let colors = format!(
        "@define-color cp_page {page};
        @define-color cp_start {start};
        @define-color cp_stop {stop};
        @define-color cp_card {card};
        @define-color cp_fill {fill};
        @define-color cp_ink {ink};
        @define-color cp_accent {accent};
        @define-color cp_on {on};"
    );
    CSS.with(|css| css.load_from_data(&(colors + include_str!("appearance.css"))));
}

pub fn install(display: &gtk::gdk::Display) {
    apply(selected());
    CSS.with(|css| {
        gtk::style_context_add_provider_for_display(
            display,
            css,
            gtk::STYLE_PROVIDER_PRIORITY_APPLICATION + 1,
        )
    });
}

pub fn picker(status: &gtk::Label) -> (gtk::Box, gtk::DropDown) {
    let row = gtk::Box::new(gtk::Orientation::Horizontal, 10);
    row.add_css_class("cp-panel");
    let label = gtk::Label::new(Some("Theme"));
    label.set_hexpand(true);
    label.set_xalign(0.0);
    row.append(&label);
    let picker = gtk::DropDown::from_strings(&THEMES);
    picker.set_selected(selected() as u32);
    let status = status.clone();
    picker.connect_selected_notify(move |picker| {
        let index = picker.selected() as usize;
        if let Some(name) = THEMES.get(index) {
            apply(index);
            if let Err(error) = profiles::directory().and_then(|dir| {
                std::fs::create_dir_all(&dir)?;
                std::fs::write(dir.join("theme"), name)
            }) {
                status.set_text(&format!("Could not save theme: {error}"));
            }
        }
    });
    row.append(&picker);
    (row, picker)
}

// The footer and General use a single selection and persistence handler.
pub fn shortcut(picker: &gtk::DropDown) -> gtk::MenuButton {
    let pop = gtk::Popover::new();
    let options = gtk::Box::new(gtk::Orientation::Vertical, 4);
    for (index, theme) in THEMES.iter().enumerate() {
        let choice = gtk::Button::with_label(theme);
        let current = picker.clone();
        let popup = pop.downgrade();
        let weak = choice.downgrade();
        pop.connect_show(move |_| {
            if let Some(choice) = weak.upgrade() {
                if current.selected() == index as u32 {
                    choice.add_css_class("suggested-action");
                } else {
                    choice.remove_css_class("suggested-action");
                }
            }
        });
        let picker = picker.clone();
        choice.connect_clicked(move |_| {
            picker.set_selected(index as u32);
            if let Some(popup) = popup.upgrade() {
                popup.popdown();
            }
        });
        options.append(&choice);
    }
    pop.set_child(Some(&options));
    let button = gtk::MenuButton::builder()
        .label("Theme")
        .direction(gtk::ArrowType::Up)
        .popover(&pop)
        .build();
    button.add_css_class("cp-theme");
    button
}

// Running sessions offer a stop action. Keep unrelated primary actions in the theme accent.
pub fn session_action(button: &gtk::Button, running: bool) {
    let (active, inactive) = if running {
        ("cpyshare-stop", "cpyshare-start")
    } else {
        ("cpyshare-start", "cpyshare-stop")
    };
    if !button.has_css_class(active) {
        button.remove_css_class(inactive);
        button.add_css_class(active);
    }
}
