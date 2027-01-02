//! APRS messages (chapter 25): the list's states and keys, stopping and sending again, and compose's less
//! common keys and refusals.

use super::*;
use crate::data::{Data, Draft, MsgState, Op};
use crate::screens::msgs::{self, Compose, Msgs};
use ferrite_ui::text::Buf;

fn sel(t: &T) -> u16 {
    match t.screen() {
        Screen::Msgs(m) => m.cur.sel,
        s => panic!("not the messages: {}", s.name()),
    }
}

/// Compose on a draft to `to` with `text`, the cursor on the text.
fn compose(t: &mut T, to: &[u8], text: &[u8]) {
    let mut d = Draft::default();
    d.to.set(to);
    d.text.set(text);
    t.s.request(Op::Draft(d));
    t.open(Dest::Compose);
    assert_eq!(t.name(), "Compose message");
}

fn draft(t: &T) -> String {
    String::from_utf8_lossy(t.s.draft().text.as_bytes()).into_owned()
}

/// APRS-13: a compose draft is still there when the screen is left and opened again.
#[test]
fn compose_draft_comes_back_after_leaving() {
    let mut t = T::new();
    compose(&mut t, b"N0CALL-11", b"hello there");
    t.app.back();
    assert!(!matches!(t.screen(), Screen::Compose(_)));
    t.open(Dest::Compose);
    assert_eq!(draft(&t), "hello there", "the draft comes back");
    assert_eq!(t.s.draft().to.as_bytes(), b"N0CALL-11");
}

/// APRS-13: the message list grouped by thread keeps each message's state reachable
/// (new, acked, "try n/5", failed) inside its callsign-SSID thread; its hints; BACK leaves.
#[test]
fn list_shows_states() {
    let mut t = T::new();
    t.open(Dest::AprsMessages);
    t.reads("title=\"Messages\"");
    t.reads("hints \"OK\" \"Open\" \"#\" \"New\" \"Hold MENU\" \"More\"");
    t.tap(Key::Digit(5)); // nothing
    assert_eq!(t.name(), "APRS messages");

    // M3: the top-level list is grouped by callsign-SSID thread, newest first:
    // 3 thread rows after the 3 POCSAG page rows (DEC-22 pages come first, thread_start = 3).
    // Enter each thread with OK and read its per-message states inside. A page row exists the
    // whole time, so the pager route must not fire from inside a thread (msgs.rs guard).
    // Row 3 is N0CALL-11 (a new inbound message and an acked ours, oldest first).
    t.taps(&[Key::Down; 3]); // to the N0CALL-11 thread row
    t.tap(Key::Menu); // open the thread
    t.shows("acked");
    t.shows("new");
    t.tap(Key::Menu); // open a message in the thread: the pager must not take over
    assert_eq!(t.name(), "APRS message", "the message page, not the pocsag log");
    t.tap(Key::Exit); // back to the thread's messages
    t.tap(Key::Menu); // re-open the message
    assert_eq!(t.name(), "APRS message");
    t.tap(Key::Exit); // back to the thread's messages
    t.tap(Key::Exit); // back to the thread list
    assert_eq!(t.name(), "APRS messages", "BACK: the grouped list");

    // Row 4 is N0CALL-1 (a retrying message and a read one, oldest first).
    t.tap(Key::Down);
    t.tap(Key::Menu); // open N0CALL-1's thread
    t.shows("try 2/5");
    t.hides("failed");
    t.taps(&[Key::Down; 2]); // wraps inside the thread; the pager rows above do not take over
    t.shows("try 2/5");
    t.tap(Key::Menu); // open a message in the thread
    assert_eq!(t.name(), "APRS message");
    t.tap(Key::Exit); // back to the thread's messages
    t.tap(Key::Exit); // back to the thread list

    // Row 5 is N0CALL-6 (a failed message), the oldest thread.
    t.tap(Key::Down);
    t.tap(Key::Menu); // open N0CALL-6's thread
    t.shows("failed");
    t.tap(Key::Menu); // open the failed message
    assert_eq!(t.name(), "APRS message");
    t.tap(Key::Exit); // back to the thread's messages
    t.tap(Key::Exit); // back to the thread list
    assert_eq!(t.name(), "APRS messages");
    t.tap(Key::Exit);
    assert_eq!(t.screen(), Screen::Home);
}

/// M3 regression: deleting from an open thread must delete that thread's message and leave
/// the other peer's messages intact (options resolved the thread-local cursor through the
/// flat list index, so a delete in the second thread took the first thread's row).
#[test]
fn delete_from_a_thread_deletes_only_that_thread() {
    let mut t = T::new();
    t.open(Dest::AprsMessages);
    let n = t.s.messages();
    // N0CALL-1 is thread 1 (list rows: 3 pages, then N0CALL-11, N0CALL-1, N0CALL-6).
    t.taps(&[Key::Down; 4]); // to the N0CALL-1 thread row
    t.tap(Key::Menu); // open the N0CALL-1 thread
    t.tap(Key::Down); // its messages are oldest first: the retrying one is second (the newest)
    t.tap(Key::Menu); // open it
    assert_eq!(t.name(), "APRS message");
    t.hold(Key::Menu); // its options
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == crate::screens::opts::Of::MsgSending), "{}", t.name());
    t.taps(&[Key::Down, Key::Menu, Key::Menu]); // Delete message (asked first, then confirmed)
    assert_eq!(t.toast(), "Message deleted / N0CALL-1");
    assert_eq!(t.s.messages(), n - 1);
    // The delete returns to the grouped list, not the (now stale) thread ordinal.
    assert!(matches!(t.screen(), Screen::Msgs(m) if m.thread_idx.is_none() && !m.open), "{}", t.name());
    // The first thread's messages survive: N0CALL-11's newest is still on my way.
    let ke9: Vec<_> = (0..t.s.messages())
        .filter_map(|i| t.s.message(i))
        .filter(|m| m.peer.as_bytes() == b"N0CALL-11")
        .collect();
    assert_eq!(ke9.len(), 2, "both N0CALL-11 messages intact");
    assert!((0..t.s.messages()).any(|i| t.s.message(i).is_some_and(|m| m.peer.as_bytes() == b"N0CALL-6")), "N0CALL-6 message intact");
    assert!((0..t.s.messages()).any(|i| t.s.message(i).is_some_and(|m| m.peer.as_bytes() == b"N0CALL-1")), "the other N0CALL-1 message survives");
}

/// M3 regression, sole-message thread: deleting N0CALL-6's only (newest) message removes the
/// thread, and the view must fall back to the grouped list, never onto another peer's thread.
#[test]
fn delete_sole_message_thread_returns_to_grouped_list() {
    let mut t = T::new();
    t.open(Dest::AprsMessages);
    let n = t.s.messages();
    t.taps(&[Key::Down; 5]); // to the N0CALL-6 thread row (3 pages, then N0CALL-11, N0CALL-1, N0CALL-6)
    t.tap(Key::Menu); // open the N0CALL-6 thread
    t.tap(Key::Menu); // open its only message (the failed one)
    assert_eq!(t.name(), "APRS message");
    t.hold(Key::Menu); // a failed one of ours: Send again, then Delete message
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == crate::screens::opts::Of::MsgEnded), "{}", t.name());
    t.taps(&[Key::Down, Key::Menu, Key::Menu]); // Delete message (asked first, then confirmed)
    assert_eq!(t.toast(), "Message deleted / N0CALL-6");
    assert_eq!(t.s.messages(), n - 1);
    assert!(matches!(t.screen(), Screen::Msgs(m) if m.thread_idx.is_none() && !m.open), "{}", t.name());
    // The grouped list, showing the surviving peers and no N0CALL-6 message.
    t.draw();
    t.shows("N0CALL-11");
    t.shows("N0CALL-1");
    t.hides("73, thanks for the QSO");

    // And the view is the grouped list, not another peer's thread: opening the row under the
    // cursor cannot land in N0CALL-11's or N0CALL-1's conversation by stale ordinal, because
    // thread_idx is None. Walk the whole grouped list down to the last thread row and open it.
    t.taps(&[Key::Down; 4]); // Three pages and two surviving threads, from row zero to the last row.
    t.tap(Key::Menu);
    t.hides("73, thanks for the QSO");
    t.tap(Key::Exit); // back to the grouped list
    assert_eq!(t.name(), "APRS messages");
}

/// INBOX-3.1: moving onto an unread message while one is open reads it.
#[test]
fn moving_in_an_open_message_reads_the_next() {
    let mut t = T::new();
    t.open(Dest::AprsMessages);
    t.tap(Key::Down);
    t.tap(Key::Menu); // open the second
    assert_eq!(t.name(), "APRS message");
    t.reads("title=\"Message\"");
    t.reads("hints \"OK\" \"Reply\"");
    assert_eq!(t.s.message(0).unwrap().state, MsgState::Unread);
    t.tap(Key::Up);
    assert_eq!(sel(&t), 0);
    assert_eq!(t.s.message(0).unwrap().state, MsgState::Read, "read as it opens");
    t.tap(Key::Exit);
    assert_eq!(t.name(), "APRS messages", "BACK: the list");
}

/// APRS-13.1, APRS-13.2: hold MENU on one being sent or one that ended opens its own options; stopping one
/// being sent cancels it (drawn "cancelled"), and one that ended goes again as the newest.
#[test]
fn stop_and_send_again() {
    let mut t = T::new();
    t.open(Dest::AprsMessages);
    t.taps(&[Key::Down; 4]); // N0CALL-1, retrying (DEC-22: two pages are newer)
    t.hold(Key::Menu);
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == crate::screens::opts::Of::MsgSending), "{}", t.name());
    t.tap(Key::Exit);
    // From the list: stop it.
    t.app.screen = Screen::Msgs(Msgs { cur: crate::screens::lists::Cursor { sel: 4, top: 0 }, open: false, thread_idx: None });
    msgs::stop_or_resend(&mut t.app, &t.s, true);
    assert_eq!(t.toast(), "Not sending / N0CALL-1", "the sample's own rows can't change");
    compose(&mut t, b"N0CALL-11", b"Test");
    t.tap(Key::Menu);
    assert_eq!(t.toast(), "Message queued / N0CALL-11");
    t.app.screen = Screen::Msgs(Msgs { cur: Default::default(), open: false, thread_idx: None });
    msgs::stop_or_resend(&mut t.app, &t.s, true);
    assert_eq!(t.toast(), "Sending stopped / N0CALL-11");
    assert_eq!(t.s.message(0).unwrap().state, MsgState::Cancelled);
    t.draw();
    t.shows("cancelled");
    t.hold(Key::Menu);
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == crate::screens::opts::Of::MsgEnded), "{}", t.name());
    t.tap(Key::Exit);
    // Send again: refused without a callsign, or while KISS holds APRS; then queued as the newest.
    t.app.screen = Screen::Msgs(Msgs { cur: Default::default(), open: false, thread_idx: None });
    t.s.call.set(None);
    msgs::stop_or_resend(&mut t.app, &t.s, false);
    assert_eq!(t.toast(), "Not sent / MENU 0 8 6 1");
    t.s.call.set(Some(Buf::from(b"VA7FER")));
    t.app.set.bt = true;
    t.app.set.kiss_port = 2;
    msgs::stop_or_resend(&mut t.app, &t.s, false);
    assert_eq!(t.toast(), "Not sent / KISS on: the app sends");
    t.app.set.kiss_port = 0;
    let n = t.s.messages();
    msgs::stop_or_resend(&mut t.app, &t.s, false);
    assert_eq!(t.toast(), "Message queued / N0CALL-11");
    assert_eq!(t.s.messages(), n + 1);
    assert_eq!(t.s.message(0).unwrap().state, MsgState::Pending);
}

/// KEY-12: multi-tap compose: * cycles the case, # is a space, \u{25b2}\u{25bc} move between the fields, BACK on an
/// empty message goes to the recipient, OK on the recipient to the message; the 67th character is the last.
#[test]
fn multitap_keys() {
    let mut t = T::new();
    t.app.set.predictive = false;
    compose(&mut t, b"N0CALL-11", b"");
    t.tap(Key::Digit(2)); // a
    t.tap(Key::Hash); // capitals
    t.tap(Key::Digit(3)); // D
    t.tap(Key::Star);
    t.tap(Key::Hash); // digits
    t.tap(Key::Digit(7));
    assert_eq!(draft(&t), "aD 7");
    t.reads("compose");
    t.reads("\"aD 7\"");
    t.tap(Key::Up); // to the recipient
    assert!(matches!(t.screen(), Screen::Compose(c) if c.field == 0));
    t.tap(Key::Menu); // OK: on to the message
    assert!(matches!(t.screen(), Screen::Compose(c) if c.field == 1));
    for _ in 0..4 {
        t.tap(Key::Exit);
    }
    assert_eq!(draft(&t), "", "BACK deletes the text");
    t.tap(Key::Exit); // an empty message: BACK goes to the recipient
    assert!(matches!(t.screen(), Screen::Compose(c) if c.field == 0));
    t.tap(Key::Down); // and back to the text, the cursor at its end
    assert_eq!(draft(&t), "");
    // TEXT-5: full at 67.
    let mut d = t.s.draft();
    d.text.set(&[b'x'; 67]);
    t.s.request(Op::Draft(d));
    t.tap(Key::Star); // no room: nothing
    t.tap(Key::Digit(2));
    assert_eq!(t.toast(), "67 characters / the APRS limit");
    assert_eq!(draft(&t).len(), 67);
}

/// KEY-12 (ferrite#466: Compose on text entry's multi-tap step): a key tapped again goes round its letters and
/// back to the first; on the recipient 1 types only "-" and 1, round again, and letters are capitals.
#[test]
fn multitap_goes_round() {
    let mut t = T::new();
    t.app.set.predictive = false;
    compose(&mut t, b"N0CALL-11", b"");
    for _ in 0..5 {
        t.tap(Key::Digit(2)); // a b c 2 a
    }
    assert_eq!(draft(&t), "a");
    t.wait(1100);
    for _ in 0..12 {
        t.tap(Key::Digit(1)); // . , ? ! ' / - @ : + 1, then . again
    }
    assert_eq!(draft(&t), "a.");
    t.tap(Key::Up); // the recipient
    for _ in 0..4 {
        t.tap(Key::Exit);
    }
    t.wait(1100);
    let to = |t: &T| t.s.draft().to;
    t.tap(Key::Digit(1));
    assert_eq!(to(&t).as_bytes(), b"N0CAL-");
    t.tap(Key::Digit(1));
    assert_eq!(to(&t).as_bytes(), b"N0CAL1");
    t.tap(Key::Digit(1));
    assert_eq!(to(&t).as_bytes(), b"N0CAL-");
    t.wait(1100);
    t.tap(Key::Digit(0)); // " 0": only the 0, a second tap stays on it
    t.tap(Key::Digit(0));
    assert_eq!(to(&t).as_bytes(), b"N0CAL-0");
}

/// APRS-17.8: V/M in compose sends a beacon (asked of the APRS task); the draft stays.
#[test]
fn vm_in_compose_is_a_beacon() {
    let mut t = T::new();
    t.app.set_aprs_mode(true);
    compose(&mut t, b"N0CALL-11", b"Hi");
    t.tap(Key::VfoMem);
    assert!(t.s.beacon_asked());
    assert_eq!(draft(&t), "Hi");
}

/// TEXT-2: in predictive entry * cycles the next word's case; \u{25b2}\u{25bc} go through the candidates; OK takes the
/// word and sends.
#[test]
fn predictive_case_pick_and_ok() {
    let mut t = T::new();
    compose(&mut t, b"N0CALL-11", b"");
    for k in [4, 6, 6, 3] {
        t.tap(Key::Digit(k)); // home / good / gone...
    }
    t.tap(Key::Down);
    t.tap(Key::Up);
    t.reads("compose");
    let n = t.s.messages();
    t.tap(Key::Menu); // the word goes in, then sends
    assert_eq!(t.s.messages(), n + 1);
    let m = t.s.message(0).unwrap();
    assert!(m.text.as_bytes()[0].is_ascii_uppercase(), "a capital starts it: {:?}", core::str::from_utf8(m.text.as_bytes()));
}

/// TEXT-3: OK with keys that spell nothing doesn't send: "No word"; the same for PTT's send.
#[test]
fn predictive_no_word_does_not_send() {
    let mut t = T::new();
    compose(&mut t, b"N0CALL-11", b"Hi ");
    for _ in 0..4 {
        t.tap(Key::Digit(9));
    }
    let n = t.s.messages();
    t.tap(Key::Menu);
    assert_eq!(t.toast(), "No word / # to spell it");
    assert_eq!(t.s.messages(), n);
    msgs::send(&mut t.app, &t.s);
    assert_eq!(t.s.messages(), n, "send refuses the same");
    // TEXT-10: # with keys that spell nothing: they go, and multi-tap's abc starts
    t.tap(Key::Hash);
    assert!(!t.app.set.predictive);
    assert!(t.app.text.is_empty());
}

/// TEXT-3, TEXT-12: keys that spell nothing stop a held digit, 1's mark and \u{25c0} too ("No word"); PTT's send takes
/// a word being predicted as it stands.
#[test]
fn predictive_no_word_other_keys() {
    let mut t = T::new();
    compose(&mut t, b"N0CALL-11", b"Hi ");
    for _ in 0..4 {
        t.tap(Key::Digit(9));
    }
    for k in [Key::Digit(1), Key::Left] {
        t.app.toast = None;
        t.tap(k);
        assert_eq!(t.toast(), "No word / # to spell it", "{k:?}");
    }
    t.app.toast = None;
    t.hold(Key::Digit(7));
    assert_eq!(t.toast(), "No word / # to spell it");
    assert_eq!(draft(&t), "Hi ");
    for _ in 0..4 {
        t.tap(Key::Exit);
    }
    for k in [4, 6, 6, 3] {
        t.tap(Key::Digit(k));
    }
    let n = t.s.messages();
    msgs::send(&mut t.app, &t.s);
    assert_eq!(t.s.messages(), n + 1, "sent with the word in it");
    assert!(t.s.message(0).unwrap().text.as_bytes().starts_with(b"Hi "));
}

/// TEXT-5: holding a digit, or 1's mark, past the limit beeps and says so; a word too long for the room too.
#[test]
fn predictive_limit_paths() {
    let mut t = T::new();
    compose(&mut t, b"N0CALL-11", &[b'x'; 67]);
    t.hold(Key::Digit(7));
    assert_eq!(t.toast(), "67 characters / the APRS limit");
    t.app.toast = None;
    t.tap(Key::Digit(1));
    assert_eq!(t.toast(), "67 characters / the APRS limit");
    assert_eq!(draft(&t).len(), 67);
    // a word typed with one place left: its keys beep at the second
    compose(&mut t, b"N0CALL-11", &[b'x'; 66]);
    t.tap(Key::Digit(4));
    t.app.toast = None;
    t.tap(Key::Digit(6));
    assert_eq!(t.toast(), "67 characters / the APRS limit");
}

/// SETUP-13.1, KISS-10, APRS-8: send refuses a callsign over 6, KISS holding APRS, and an empty message.
#[test]
fn send_refusals() {
    let mut t = T::new();
    compose(&mut t, b"N0CALL-11", b"");
    t.tap(Key::Menu); // empty: the quick list's first goes in (TEXT-6)
    let mut d = t.s.draft();
    d.text.clear();
    t.s.request(Op::Draft(d));
    t.app.set.predictive = false;
    t.tap(Key::Menu);
    assert_eq!(t.toast(), "Nothing to send / write a message");
    t.s.call.set(Some(Buf::from(b"VA7FERXY")));
    msgs::send(&mut t.app, &t.s);
    assert_eq!(t.toast(), "Callsign over 6 / no APRS");
    t.app.set.bt = true;
    t.app.set.kiss_port = 2;
    msgs::send(&mut t.app, &t.s);
    assert_eq!(t.toast(), "Not sent / KISS on: the app sends");
}

/// APRS-39, TEXT-10: a message to a service stays in multi-tap: # goes round abc, ABC, 123 without T9, and the
/// choice of T9 is kept for the next message.
#[test]
fn service_recipient_stays_multitap() {
    let mut t = T::new();
    compose(&mut t, b"WXBOT", b"");
    for _ in 0..4 {
        t.tap(Key::Hash);
        assert!(t.app.set.predictive, "the choice is kept");
    }
    // abc, ABC, 123, abc, ABC (the service's format shows where the mode would)
    assert!(matches!(t.app.screen, Screen::Compose(c) if c.case == 1), "{:?}", t.app.screen);
}

/// TEXT-10 (Daria, an alpha tester): # goes round T9, abc, ABC, 123 and back to T9 on a message, the hint bar
/// naming the next; hold * no longer switches.
#[test]
fn hash_cycles_t9_and_multitap() {
    let mut t = T::new();
    compose(&mut t, b"N0CALL-11", b"");
    t.shows("Typing: T9");
    for want in ["abc", "ABC", "123", "T9"] {
        t.tap(Key::Hash);
        t.shows(&std::format!("Typing: {want}"));
        assert_eq!(t.app.set.predictive, want == "T9");
    }
    t.hold(Key::Star);
    assert!(t.app.set.predictive, "hold * changes nothing");
    // a word in progress goes in before multi-tap starts
    for k in [4, 6, 6, 3] {
        t.tap(Key::Digit(k));
    }
    t.tap(Key::Hash);
    assert!(!t.app.set.predictive && t.app.text.is_empty());
    let d = t.s.draft();
    assert_eq!(d.text.len(), 4, "the word kept: {:?}", core::str::from_utf8(d.text.as_bytes()));
}

/// APRS-39: GWALL, the graffiti wall (suggested by Daria, an alpha tester): a service, its format shown.
#[test]
fn gwall_is_a_service() {
    let k = crate::screens::contacts::service(b"GWALL").expect("GWALL is a service");
    assert_eq!(crate::screens::contacts::SERVICES[k].1, "Graffiti wall");
    for (call, _, f) in crate::screens::contacts::SERVICES {
        let line = std::format!("Format: {f}");
        let w = ferrite_ui::gfx::text4_width(line.as_bytes(), &ferrite_ui::assets::UI_12);
        assert!(w <= 224, "{call}'s format line is {w} px");
    }
    let mut t = T::new();
    compose(&mut t, b"GWALL", b"");
    t.draw();
    t.shows("Format: message (? for help)");
}

/// APRS-38: on an empty recipient the knob moves through the address book.
#[test]
fn knob_moves_the_address_book() {
    let mut t = T::new();
    compose(&mut t, b"", b"");
    let q = |t: &T| match t.screen() {
        Screen::Compose(c) => c.quick,
        _ => panic!(),
    };
    let q0 = q(&t);
    t.knob(1);
    assert_eq!(q(&t), q0 + 1);
    t.knob(-2);
    assert_ne!(q(&t), q0 + 1, "wraps backwards");
}

/// APRS-50: the comment's editor holds 40 characters and says so at the limit.
#[test]
fn comment_limit() {
    let mut t = T::new();
    t.app.set.predictive = false;
    t.open(Dest::AprsMessages); // the APRS settings load from their owner at the first tick
    t.app.set_aprs_comment(&[b'c'; 40]);
    t.app.screen = Screen::Compose(Compose::comment_edit());
    t.draw();
    assert_eq!(t.name(), "Comment");
    t.reads("title=\"Comment\"");
    t.wait(1100);
    t.tap(Key::Digit(2));
    assert_eq!(t.toast(), "40 characters / the comment limit");
}

/// APRS-46.1, MENU-23: hold MENU on a message, then Delete message and OK again: that one goes (an unread one
/// leaves the mail badge too), the list closes up under the cursor; from an open message, the list again.
#[test]
fn delete_one() {
    let mut t = T::new();
    t.open(Dest::AprsMessages);
    let n = t.s.messages();
    t.app.inbox = 1;
    // Grouped list (DEC-22: three POCSAG page rows first, then one row per thread). N0CALL-11's
    // thread row is row 3; inside it, oldest first, the unread one is second. Hold MENU there,
    // without opening it (opening would read it and take the badge down before the delete).
    t.taps(&[Key::Down; 3]);
    t.tap(Key::Menu); // open the N0CALL-11 thread
    t.tap(Key::Down); // the unread message (the acked one is first, oldest first)
    t.hold(Key::Menu);
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == crate::screens::opts::Of::Msg), "{}", t.name());
    t.shows("Delete message");
    t.tap(Key::Menu);
    assert_eq!(t.s.messages(), n, "asks first");
    t.tap(Key::Menu);
    assert_eq!(t.toast(), "Message deleted / N0CALL-11");
    assert_eq!(t.s.messages(), n - 1);
    assert_eq!(t.app.inbox, 0, "the badge's unread one");
    // Back on the grouped list (never the stale thread ordinal); its acked message survives.
    assert!(matches!(t.screen(), Screen::Msgs(m) if m.thread_idx.is_none() && !m.open), "{}", t.name());
    let ke9: Vec<_> = (0..t.s.messages())
        .filter_map(|i| t.s.message(i))
        .filter(|m| m.peer.as_bytes() == b"N0CALL-11")
        .collect();
    assert_eq!(ke9.len(), 1, "only the acked N0CALL-11 message survives");
    // Re-enter from Home so the walk below starts at row 0 (the delete carried the thread-local
    // cursor onto the grouped list). The last thread row (N0CALL-6, the failed one of ours), open
    // and deleted: the grouped list again, its thread gone, the other peers still there.
    t.tap(Key::Exit); // grouped list -> Home
    t.open(Dest::AprsMessages);
    t.taps(&[Key::Down; 5]); // three pages, N0CALL-11, N0CALL-1, then the last row: N0CALL-6
    t.tap(Key::Menu); // open the N0CALL-6 thread
    t.tap(Key::Menu); // open its only message
    assert_eq!(t.name(), "APRS message");
    t.hold(Key::Menu); // Send again, then Delete message
    t.taps(&[Key::Down, Key::Menu, Key::Menu]);
    assert_eq!(t.toast(), "Message deleted / N0CALL-6");
    assert_eq!(t.s.messages(), n - 2);
    assert!(matches!(t.screen(), Screen::Msgs(m) if m.thread_idx.is_none() && !m.open), "{}", t.name());
    assert!((0..t.s.messages()).all(|i| t.s.message(i).is_some_and(|m| m.peer.as_bytes() != b"N0CALL-6")), "N0CALL-6 thread gone");
    t.draw();
    t.shows("N0CALL-11");
    t.shows("N0CALL-1");
    t.hides("73, thanks for the QSO");
}

/// APRS-6.4: a message to everyone shows above the stored messages (its addressee as the tag, unread dot); OK opens
/// it ("To CQ") and reads it without touching the envelope's count; OK again replies to its sender. The stored
/// messages below keep their own actions: hold MENU and delete takes the stored one under the cursor.
#[test]
fn notices_above_the_inbox() {
    let mut t = T::new();
    t.s.add_notice(crate::data::Notice { from: Buf::from(b"VE7GPL-7"), to: Buf::from(b"CQ"), text: Buf::from(b"anyone on?"), ago_s: 60, unread: true });
    t.app.inbox = 1;
    t.open(Dest::AprsMessages);
    t.shows("anyone on?");
    t.shows("VE7GPL-7");
    assert_eq!(sel(&t), 0);
    // Hold MENU on it: the messages' general options (nothing to stop, resend or delete)
    t.hold(Key::Menu);
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == crate::screens::opts::Of::Messages), "{}", t.name());
    t.tap(Key::Exit);
    // OK opens it, read; the envelope keeps its count (a notice isn't in it)
    t.tap(Key::Menu);
    assert!(matches!(t.screen(), Screen::Msgs(m) if m.open), "{}", t.name());
    t.draw();
    t.shows("To CQ");
    t.shows("anyone on?");
    assert!(!t.s.notice(0).unwrap().unread);
    assert_eq!(t.app.inbox, 1);
    // OK again: a reply to its sender
    t.tap(Key::Menu);
    assert_eq!(t.name(), "Compose message");
    assert_eq!(t.s.draft().to.as_bytes(), b"VE7GPL-7");
    // the first stored message is the next row: deleting there deletes it, not the notice
    t.open(Dest::AprsMessages);
    let n = t.s.messages();
    t.tap(Key::Down);
    assert_eq!(sel(&t), 1);
    t.hold(Key::Menu);
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == crate::screens::opts::Of::Msg), "{}", t.name());
    t.taps(&[Key::Menu, Key::Menu]); // Delete message, asked first
    assert_eq!(t.toast(), "Message deleted / N0CALL-11");
    assert_eq!(t.s.messages(), n - 1);
    assert_eq!(t.s.notices(), 1, "the notice stays");
}

#[test]
fn multitap_full_recipient_keeps_its_last_character() {
    let mut t = T::new();
    t.app.set.predictive = false;
    compose(&mut t, b"N0CALL-11", b"");
    t.taps(&[Key::Up, Key::Digit(2), Key::Digit(2)]);
    assert_eq!(t.s.draft().to.as_bytes(), b"N0CALL-11");
}

#[test]
fn multitap_cycles_until_one_second() {
    let mut t = T::new();
    t.app.set.predictive = false;
    compose(&mut t, b"N0CALL-11", b"");
    t.tap(Key::Digit(2));
    t.t += 830; // Each tap takes 150 ms. wait() rounds up to 100 ms steps.
    t.tap(Key::Digit(2));
    assert_eq!(draft(&t), "b");
    t.t += 850;
    t.tap(Key::Digit(2));
    assert_eq!(draft(&t), "ba");
}
