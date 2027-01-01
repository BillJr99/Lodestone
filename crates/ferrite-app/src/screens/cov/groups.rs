//! The settings groups (chapter 11 and appendix A): rows that show their state (the power-on text, a group's
//! first setting), OK on the power-on text, the calibration's names, Dry TX from the link.

use super::*;
use crate::screens::groups::{self, Group};
use ferrite_core::msg::CalState;
use ferrite_ui::text::Buf;

fn row(t: &T, path: &[u8]) -> String {
    let mut b = Buf::<24>::new();
    groups::wired(&t.app, &t.dev, path, &mut b);
    String::from_utf8_lossy(b.as_bytes()).into_owned()
}

/// BOOT-9: the power-on message row shows its text when Text is chosen; OK on it edits the text.
#[test]
fn power_on_text() {
    let mut t = T::new();
    t.app.set.pon = 2;
    t.app.set.pon_text = crate::settings::Text::EMPTY;
    for &c in b"HELLO" {
        t.app.set.pon_text.push(c);
    }
    assert_eq!(row(&t, &[7, 3, 2]), "HELLO");
    t.open(Dest::Sub(7, 3));
    t.tap(Key::Digit(2));
    t.tap(Key::Menu);
    assert!(matches!(t.screen(), Screen::Text(x) if x.to == crate::screens::text::TextFor::PowerOn), "{}", t.name());
    assert_eq!(t.app.text.as_bytes(), b"HELLO");
}

/// A group's row shows its list's first setting (here Weather alerts' SAME); the group opens, and a third-level
/// list has no mockup.
#[test]
fn rows_with_state() {
    let mut t = T::new();
    assert_eq!(row(&t, &[4, 4]), "On");
    t.open(Dest::Group(4));
    assert_eq!(t.screen().mockup(), Some("MenuGroup.png"));
    assert_eq!(Screen::Group(Group { g: 4, sub: 4, row: 0 }).mockup(), None, "a third-level list has none");
}

/// MENU-12.2 (ferrite#907): More's rows say what is new under them: the event log on Decoders and alerts, the unread
/// messages on APRS. The log's entries once showed on APRS, where nothing was new.
#[test]
fn new_counts_on_their_own_groups() {
    let mut t = T::new();
    let v = |t: &T, i| crate::screens::advanced::group_value(&t.app, 0, &t.dev, i).as_bytes().to_vec();
    (t.app.log_unread, t.app.inbox, t.app.pages_unread) = (115, 0, 0);
    assert_eq!((v(&t, 3), v(&t, 4)), (b"New".to_vec(), std::vec![]), "log entries only: nothing on APRS");
    (t.app.log_unread, t.app.inbox, t.app.pages_unread) = (5, 2, 1);
    assert_eq!((v(&t, 3), v(&t, 4)), (b"New".to_vec(), b"3 new".to_vec()), "the messages, as the envelope counts them");
    t.app.log_unread = 0;
    (t.app.inbox, t.app.pages_unread) = (0, 0);
    assert_eq!((v(&t, 3), v(&t, 4)), (b"Off".to_vec(), std::vec![]), "all read");
}

/// APRS-49 (ferrite#634, upstream `0327aa8f`): 0 5 9 4 is called Deviation: the old TX level name read as
/// transmit power, and the APRS power is 0 5 6 3. RED: the row still says TX level.
#[test]
fn deviation_row_name() {
    let mut t = T::new();
    t.open(Dest::Sub(5, 9));
    t.shows("Deviation");
}

/// DISP-18 (ferrite#907/edf36337): the Theme colour row's help names hues that are in its list, and says how many
/// more there are.
#[test]
fn theme_colour_help_names_real_hues() {
    let e = Group { g: 7, sub: 3, row: 4 }.items().get(3).unwrap();
    assert_eq!(e.name(), "Theme colour");
    let text = groups::Help::Note(e.help()).load();
    let text = core::str::from_utf8(text.as_bytes()).unwrap();
    let list = text.split(": ").nth(1).expect("the hues after the colon").trim_end_matches('.');
    let (names, more) = list.split_once(" and ").unwrap();
    let names: std::vec::Vec<_> = names.split(", ").collect();
    for n in &names {
        assert!(ferrite_ui::theme::HUES.iter().any(|h| h == *n), "{n} isn't a hue of 0 7 3 4");
    }
    assert_eq!((more, ferrite_ui::theme::HUES.len() as usize), ("eight more", names.len() + 8));
}

/// CAL-5, CAL-6: the calibration state's names.
#[test]
fn calibration_names() {
    for (c, want) in [
        (CalState::Unknown, "Not checked"),
        (CalState::Ok, "Valid"),
        (CalState::Blank, "Blank: TX locked"),
        (CalState::Invalid, "Invalid: TX locked"),
        (CalState::CrcMismatch, "Changed: TX locked"),
    ] {
        assert_eq!(groups::cal_text(c), want);
    }
}

/// TX-48: Dry TX changes from the radio's own keys only, never the link's remote keys.
#[test]
fn dry_tx_not_from_the_link() {
    let mut t = T::ready();
    t.app.remote_in = true;
    assert!(!groups::change(&mut t.app, &[8, 8, 5], 1));
    assert!(!t.app.dry_tx());
    t.app.remote_in = false;
    assert!(groups::change(&mut t.app, &[8, 8, 5], 1));
    assert!(t.app.dry_tx());
}

/// MENU-14, TX-48: 8 8 5's two greyed reasons fit: on the help line with the row picked, in the toast a turn
/// shows, and as its value with another row picked.
#[test]
fn dry_tx_reasons_fit() {
    for (built, remote, why) in [(false, false, "not in this build"), (true, true, "on the radio only")] {
        let mut t = T::ready();
        t.dev.tx_built = built; // the app's copy follows the device's each tick
        t.app.radio.tx_built = built;
        t.app.remote_in = remote;
        t.app.screen = Screen::Group(Group { g: 8, sub: 8, row: 4 });
        t.draw();
        t.shows(why);
        t.knob(1);
        assert!(t.toast().ends_with(why), "{}", t.toast());
        t.draw();
        t.app.screen = Screen::Group(Group { g: 8, sub: 8, row: 0 }); // another row picked: the reason as 5's value
        t.draw();
        t.shows(why);
    }
}
