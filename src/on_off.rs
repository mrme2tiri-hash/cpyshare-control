//! Two explicit choices backed by a single confirmed boolean value.
//! Updating the value after a poll must never invoke the user's action.
use gtk::prelude::*;
use gtk::{gio, glib};

fn value(on: bool) -> glib::Variant {
    if on { "ON" } else { "OFF" }.to_variant()
}

pub fn new(name: &str, initial: bool) -> (gtk::Box, gio::SimpleAction) {
    let action =
        gio::SimpleAction::new_stateful("set", Some(glib::VariantTy::STRING), &value(initial));
    let actions = gio::SimpleActionGroup::new();
    actions.add_action(&action);
    let buttons = gtk::Box::new(gtk::Orientation::Horizontal, 0);
    buttons.set_valign(gtk::Align::Center);
    buttons.set_halign(gtk::Align::Center);
    buttons.set_homogeneous(true);
    buttons.add_css_class("linked");
    buttons.add_css_class("on-off");
    buttons.set_tooltip_text(Some(name));
    buttons.insert_action_group("choice", Some(&actions));
    for text in ["OFF", "ON"] {
        let button = gtk::ToggleButton::with_label(text);
        button.add_css_class(if text == "ON" { "on" } else { "off" });
        button.set_action_target_value(Some(&text.to_variant()));
        button.set_action_name(Some("choice.set"));
        buttons.append(&button);
    }
    (buttons, action)
}

pub fn set(action: &gio::SimpleAction, on: bool) {
    if active(action) != on {
        action.set_state(&value(on));
    }
}

pub fn active(action: &gio::SimpleAction) -> bool {
    action.state().is_some_and(|s| s.str() == Some("ON"))
}

// Only the caller knows when a preference was saved or a service became
// active. Keep showing the previous selection until it confirms with set().
pub fn connect(action: &gio::SimpleAction, request: impl Fn(&gio::SimpleAction, bool) + 'static) {
    action.connect_change_state(move |action, target| {
        let requested = match target.and_then(|t| t.str()) {
            Some("ON") => true,
            Some("OFF") => false,
            _ => return,
        };
        if requested != active(action) {
            request(action, requested);
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{cell::Cell, rc::Rc};

    #[test]
    fn only_a_new_user_request_triggers_work() {
        let action =
            gio::SimpleAction::new_stateful("set", Some(glib::VariantTy::STRING), &value(false));
        let calls = Rc::new(Cell::new(0));
        let counter = calls.clone();
        connect(&action, move |_, requested| {
            assert!(requested);
            counter.set(counter.get() + 1);
        });
        action.activate(Some(&value(false)));
        assert_eq!(calls.get(), 0);
        action.activate(Some(&value(true)));
        assert_eq!(calls.get(), 1);
        assert!(!active(&action));
        set(&action, true);
        assert!(active(&action));
        action.activate(Some(&value(true)));
        set(&action, false);
        assert_eq!(calls.get(), 1);
    }
}
