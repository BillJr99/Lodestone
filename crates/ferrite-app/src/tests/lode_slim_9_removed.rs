//! Slice 9: the radio drops the event log viewer, diagnostics, About, key test and status screens.
//!
//! The menu test fails while the rows exist (before the removal) and passes once they are gone. The log store
//! and the decoder pop-ups stay: a decoder hit still fills the log's count and still toasts while Popups is on.
//! The sizemap JSON check lives in `tools/tests/test_lode_slim_9.py`, which runs `tools/sizemap.py` on the release
//! ELF and looks for the dropped screens' symbols.

use crate::screens::nav::{ALL, MENU0};
use std::vec::Vec;

/// Every menu label and MENU 0 path that must leave with the dropped screens.
const GONE: [&str; 7] = ["Event log", "Event detail", "Pages", "Status", "Receive", "About", "Key test"];

#[test]
fn removed_screens_are_gone_from_the_menu() {
    let labels: Vec<crate::text::Text> = ALL.iter().map(|d| crate::text::load(d.info().0)).collect();
    for gone in GONE {
        assert!(!labels.iter().any(|t| t.as_str() == gone), "the {gone} entry is still in the menu");
    }
    let menu0: Vec<crate::text::Text> = MENU0.iter().map(|(_, d)| crate::text::load(d.info().0)).collect();
    for gone in GONE {
        assert!(!menu0.iter().any(|t| t.as_str() == gone), "a MENU 0 path still opens {gone}");
    }
}

/// The log store and the decoder pop-ups stay: a decoder hit still fills the log's unread count and still toasts
/// while Popups is on, and still counts without a toast when Popups is off.
#[test]
fn the_log_store_still_fills_and_popups_still_show() {
    let mut app = crate::App::new(crate::tests::set(), crate::tests::alert());

    app.set.popups = true;
    let before = app.log_unread;
    app.notify_decode(b"DTMF", b"MEETING MOVED");
    assert_eq!(app.log_unread, before + 1, "in the log's count");
    assert!(app.toast.is_some(), "a toast with Popups on");

    app.set.popups = false;
    app.toast = None; // the first hit's toast is still up; the second must not make a new one
    let before = app.log_unread;
    app.notify_decode(b"DTMF", b"QUIET");
    assert_eq!(app.log_unread, before + 1, "still counted with Popups off");
    assert!(app.toast.is_none(), "no toast with Popups off");
}