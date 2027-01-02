//! Held items: a page over a list acts on the item picked, not the row now under it, when the list moves
//! (Ferrite 5c7ec72b, adapted). Each test moves the list between the page opening and its OK key and checks
//! that the action still lands on the picked item; on master each fails on the wrong row.

use super::*;
use crate::chan::{ChanWrite, Channel, ChannelStore, Name, ZoneId};
use crate::data::{Data, Fix, Op, Pos};
use crate::screens::browse::{Browse, Mode, PICKER};
use crate::screens::gps::Page as GpsPage;
use crate::screens::lists::Cursor;
use crate::screens::msgs::Msgs;
use crate::screens::opts::Of;
use crate::screens::scanlists::Page as PresetPage;

/// Browser actions: the picked channel is deleted even after a channel before it goes and the list shifts.
#[test]
fn browser_actions_follow_the_channel_when_the_list_moves() {
    let mut t = T::new();
    t.open(Dest::Browse);
    t.tap(Key::Menu); // the first zone (Simplex)
    t.knob(1); // channel 1, "Calling 70 cm"
    t.tap(Key::Menu); // its actions
    assert!(matches!(t.screen(), Screen::Browse(b) if b.mode == Mode::Actions(0)));
    // Console deletes channel 0; the list shifts up a row.
    assert!(t.s.request(Op::DeleteChannel(0)));
    t.wait(100); // the hold follows the picked channel to row 0
    for _ in 0..7 {
        t.knob(1); // Delete
    }
    t.tap(Key::Menu); // the confirm asks
    t.tap(Key::Menu); // OK deletes
    assert!(t.s.get(1).is_none(), "the picked channel (1) was deleted");
    assert!(t.s.get(2).is_some(), "the channel now in its old row (2) was not");
}

/// Browser Move: the moved channel is the picked one, not the one that took its row.
#[test]
fn browser_move_follows_the_channel_when_the_list_moves() {
    let mut t = T::new();
    t.open(Dest::Browse);
    t.tap(Key::Menu); // first zone
    t.knob(1); // channel 1
    t.tap(Key::Menu); // actions
    t.knob(2); // Move
    t.tap(Key::Menu); // the zone picker
    t.knob(1); // zone 1 (Repeaters)
    assert!(t.s.request(Op::DeleteChannel(0)));
    t.wait(100);
    t.tap(Key::Menu); // Move it
    assert_eq!(t.s.get(1).unwrap().zone, 1, "the picked channel moved");
    assert_eq!(t.s.get(2).unwrap().zone, 0, "the channel now in its old row stayed");
}

/// Browser confirm: a channel replaced at the same number is not deleted at the confirm's OK.
#[test]
fn browser_confirm_checks_the_channel_content_at_ok() {
    let mut t = T::new();
    t.open(Dest::Browse);
    t.tap(Key::Menu);
    t.knob(1);
    t.tap(Key::Menu); // actions
    for _ in 0..7 {
        t.knob(1); // Delete
    }
    t.tap(Key::Menu); // the confirm asks for channel 1
    // Console replaces channel 1 with a different channel at the same number.
    let mut c = t.s.get(1).unwrap();
    c.set_name(b"Replaced");
    t.s.apply(ChanWrite::Put { ch: c, from: None });
    t.wait(100);
    t.tap(Key::Menu); // OK
    assert!(t.s.get(1).is_some(), "the replaced channel was not deleted");
    assert_eq!(t.s.get(1).unwrap().name(), b"Replaced");
    assert!(t.toast().contains("Channel / changed"), "{}", t.toast());
}

/// Browser confirm: the channel deleted while the confirm is up closes it and the actions, nothing written.
#[test]
fn browser_confirm_closes_when_the_channel_goes() {
    let mut t = T::new();
    t.open(Dest::Browse);
    t.tap(Key::Menu);
    t.knob(1);
    t.tap(Key::Menu); // actions
    for _ in 0..7 {
        t.knob(1); // Delete
    }
    t.tap(Key::Menu); // the confirm asks
    assert!(matches!(t.screen(), Screen::Confirm(_)));
    assert!(t.s.request(Op::DeleteChannel(1)));
    t.wait(100);
    assert!(matches!(t.screen(), Screen::Browse(b) if b.mode == Mode::List), "the confirm and actions closed");
    assert!(t.toast().contains("Channel / left the list"), "{}", t.toast());
}

/// Channel editor: a channel renumbered in its editor is still the one the browser's actions act on after
/// BACK, though its row moved.
#[test]
fn channel_editor_renumber_keeps_the_actions_on_its_channel() {
    let mut t = T::new();
    t.open(Dest::Browse);
    t.tap(Key::Menu); // first zone
    t.knob(1); // channel 1
    t.tap(Key::Menu); // actions
    t.tap(Key::Menu); // Edit (row 0) -> the channel editor
    assert!(matches!(t.screen(), Screen::ChEdit(_)));
    // The Number cell is the eleventh grid cell (0 zone, 1 name, 2 freq, 3.. the grid), cell 13.
    if let Screen::ChEdit(mut e) = t.screen() {
        e.cell = 13;
        t.app.screen = Screen::ChEdit(e);
    }
    let next = (2u16..).find(|&n| t.s.get(n).is_none()).unwrap();
    t.knob(1); // the next free number
    assert_eq!(t.app.slot(0).ch.unwrap().num, next, "the editor renumbered it");
    t.tap(Key::Exit); // BACK to the browser's actions
    let b = match t.screen() {
        Screen::Browse(b) => b,
        s => panic!("not the browser: {}", s.name()),
    };
    assert!(matches!(b.mode, Mode::Actions(_)), "the actions are still up");
    assert_eq!(t.s.zone_at(0, b.cur.sel).map(|c| c.num), Some(next), "the actions are on the renumbered channel");
}

/// Save never writes over a channel Console wrote at the form's number meanwhile: it offers the next free one.
#[test]
fn save_does_not_overwrite_a_channel_written_meanwhile() {
    let mut t = T::ready();
    t.open(Dest::SaveChannel);
    t.knob(0); // the form gets its number
    let n = match t.screen() {
        Screen::Save(s) => s.num,
        s => panic!("not the save form: {}", s.name()),
    };
    let mut ch = t.s.zone_at(0, 0).unwrap();
    ch.num = n;
    ch.set_name(b"Console");
    t.s.apply(ChanWrite::Put { ch, from: None });
    // Down to the Save row and OK.
    for _ in 0..3 {
        t.tap(Key::Down);
    }
    t.tap(Key::Menu);
    assert!(t.s.get(n).is_some(), "the channel Console wrote is still there");
    assert_eq!(t.s.get(n).unwrap().name(), b"Console");
    let s = match t.screen() {
        Screen::Save(s) => s,
        s => panic!("the form should stay: {}", s.name()),
    };
    assert_ne!(s.num, n, "the form offers another number");
    assert!(t.toast().contains("is taken"), "{}", t.toast());
}

/// Range presets: the editor follows its preset when the list moves, so the knob changes that preset.
#[test]
fn preset_editor_follows_the_preset_when_the_list_moves() {
    let mut t = T::new();
    t.open(Dest::RangePresets);
    t.knob(1); // preset 1, "70 cm"
    t.tap(Key::Menu); // its editor
    assert!(matches!(t.screen(), Screen::ScanLists(s) if matches!(s.page, PresetPage::Edit(0))));
    assert!(t.s.request(Op::DeletePreset(0))); // Console deletes "2 m"; "70 cm" moves to 0
    t.wait(100);
    let s = match t.screen() {
        Screen::ScanLists(s) => s,
        s => panic!("not the presets: {}", s.name()),
    };
    assert_eq!(s.cur.sel, 0, "the editor followed 70 cm to row 0");
    let before = t.s.preset(0).unwrap();
    t.tap(Key::Down);
    t.tap(Key::Down); // the End row
    t.knob(1);
    assert_eq!(t.s.preset(0).unwrap().end, before.end + 10_000, "70 cm's end changed");
    assert_eq!(t.s.preset(1).unwrap().name.as_bytes(), b"Airband", "Airband stayed as it was");
}

/// Range presets: the delete confirm follows its preset when the list moves, so it deletes that preset.
#[test]
fn preset_delete_confirm_follows_the_preset() {
    let mut t = T::new();
    t.open(Dest::RangePresets);
    t.knob(1); // "70 cm"
    t.tap(Key::Star); // the confirm asks for preset 1
    assert!(matches!(t.screen(), Screen::Confirm(_)));
    assert!(t.s.request(Op::DeletePreset(0))); // "2 m" goes; "70 cm" moves to 0
    t.wait(100);
    t.tap(Key::Menu); // OK deletes
    assert_eq!(t.s.presets(), 2);
    assert_eq!(t.s.preset(0).unwrap().name.as_bytes(), b"Airband", "70 cm was deleted, not Airband");
}

/// Zones: a move to a zone Console deleted while the picker was open writes nothing and says so.
#[test]
fn zone_move_to_a_deleted_zone_writes_nothing() {
    let mut t = T::new();
    t.open(Dest::Browse);
    t.tap(Key::Menu); // first zone
    t.knob(1); // channel 1
    t.tap(Key::Menu); // actions
    t.knob(2); // Move
    t.tap(Key::Menu); // the zone picker
    t.knob(-1);
    t.knob(-1); // the last zone (5)
    assert!(t.s.request(Op::DeleteZone(5))); // Console deletes it
    t.wait(100);
    t.tap(Key::Menu); // Move it
    assert_eq!(t.s.get(1).unwrap().zone, 0, "the channel did not move to the deleted zone");
    assert!(t.toast().contains("deleted meanwhile"), "{}", t.toast());
}

/// GPS Go to: a waypoint marked on top shifts the list; Go to stays on its waypoint.
#[test]
fn go_to_follows_its_waypoint_when_one_is_marked_on_top() {
    let mut t = T::new();
    t.open(Dest::WaypointGo);
    t.knob(2); // Trailhead P2
    let p = Pos { lat: 380_000_000, lon: -1_230_000_000 };
    assert!(t.s.request(Op::AddWaypoint(p, ferrite_ui::text::Buf::from(b"New".as_slice()))));
    t.wait(100);
    let g = match t.screen() {
        Screen::Gps(g) => g,
        s => panic!("not the GPS: {}", s.name()),
    };
    assert_eq!(g.page, GpsPage::Go);
    assert_eq!(t.s.data().waypoint(g.cur.sel).unwrap().name.as_bytes(), b"Trailhead P2", "Go to stayed on its waypoint");
}

/// GPS Go to: the waypoint gone, its page closes to the list with a toast.
#[test]
fn go_to_closes_when_its_waypoint_goes() {
    let mut t = T::new();
    t.open(Dest::WaypointGo);
    t.knob(2);
    assert!(t.s.request(Op::DeleteWaypoint(2)));
    t.wait(100);
    assert!(matches!(t.screen(), Screen::Gps(g) if g.page == GpsPage::Waypoints), "the Go page closed");
    assert!(t.toast().contains("Waypoint / left the list"), "{}", t.toast());
}

/// Range presets: a foreign write under the delete confirm is refused, nothing written.
#[test]
fn preset_delete_refuses_a_foreign_change() {
    let mut t = T::new();
    t.open(Dest::RangePresets);
    t.knob(1); // "70 cm"
    t.tap(Key::Star); // the confirm asks for preset 1
    assert!(matches!(t.screen(), Screen::Confirm(_)));
    let mut other = t.s.preset(1).unwrap();
    other.start += 10_000; // Console writes another preset at that place
    assert!(t.s.request(Op::Preset(1, other)));
    t.wait(100);
    t.tap(Key::Menu); // OK
    assert!(t.s.preset(1).is_some(), "the foreign preset was not deleted");
    assert_eq!(t.s.preset(1).unwrap().start, other.start);
    assert!(t.toast().contains("Range / changed"), "{}", t.toast());
}

/// Range presets: our own editor steps keep working, the store's write landing between them.
#[test]
fn preset_editor_own_steps_keep_working() {
    let mut t = T::new();
    t.open(Dest::RangePresets);
    t.knob(1); // "70 cm"
    t.tap(Key::Menu); // its editor
    t.tap(Key::Down);
    t.tap(Key::Down); // the End row
    let before = t.s.preset(1).unwrap().end;
    t.knob(1);
    t.knob(1);
    assert_eq!(t.s.preset(1).unwrap().end, before + 20_000, "both own steps landed");
}

/// Nearby: a fix that re-sorts the list moves the actions' held channel with it.
#[test]
fn nearby_actions_follow_the_channel_when_the_fix_moves_the_list() {
    let mut t = T::new();
    t.open(Dest::Browse);
    let z = t.s.zones();
    t.app.screen = Screen::Browse(Browse { view: PICKER, cur: Cursor { sel: z + 7, top: z + 7 - 8.min(z + 7) }, ..Browse::new() });
    t.draw();
    t.tap(Key::Menu); // the Nearby view
    let b = match t.screen() {
        Screen::Browse(b) => b,
        s => panic!("not the browser: {}", s.name()),
    };
    let here = t.s.data().fix().unwrap().pos;
    let mut rows = [None; crate::screens::zones::NEAR_MAX];
    crate::screens::zones::nearest(&t.s, here, false, &mut rows);
    let picked = rows[b.cur.sel as usize].unwrap().num;
    let other = rows[1].unwrap().num;
    t.tap(Key::Menu); // its actions
    assert!(matches!(t.screen(), Screen::Browse(b) if b.mode == Mode::Actions(0)));
    // the fix moves to the second row's channel: the order swaps
    let at = t.s.position(other).unwrap();
    t.s.fix.set(Some(Fix { pos: at, ..t.s.data().fix().unwrap() }));
    t.wait(100);
    t.knob(5); // Skip
    t.tap(Key::Menu);
    assert!(t.s.get(picked).unwrap().skip(), "the picked channel was skipped");
    assert!(!t.s.get(other).unwrap().skip(), "the channel that took its row was not");
}

/// A new zone with 300 zones opens the new one, not zone 255.
#[test]
fn new_zone_with_300_zones_opens_the_new_one() {
    struct ManyZones {
        n: core::cell::Cell<ZoneId>,
    }
    impl Data for ManyZones {
        fn version(&self) -> u32 {
            1
        }
    }
    impl ChannelStore for ManyZones {
        fn zones(&self) -> ZoneId {
            self.n.get()
        }
        fn zone_name(&self, z: ZoneId) -> Option<Name> {
            (z < self.n.get()).then(|| Name::from(&b"Z"[..]))
        }
        fn zone_len(&self, _: ZoneId) -> u16 {
            0
        }
        fn zone_at(&self, _: ZoneId, _: u16) -> Option<Channel> {
            None
        }
        fn count(&self) -> u16 {
            0
        }
        fn data(&self) -> &dyn Data {
            self
        }
    }
    let mut t = T::new();
    t.open(Dest::Zones);
    let many = ManyZones { n: core::cell::Cell::new(300) };
    crate::screens::held::wait_new(&mut t.app, true, 300, &many);
    many.n.set(301); // the radio's store writes the new zone
    t.app.tick_keys(t.t, &many);
    match t.screen() {
        Screen::Zones(z) => assert_eq!(z.cur.sel, 300, "the new zone is opened"),
        s => panic!("not the zones: {}", s.name()),
    }
}

/// A key held when its page closes is dropped: its Short does not act on the list below.
#[test]
fn held_key_is_dropped_when_its_page_closes() {
    let mut t = T::new();
    t.open(Dest::RangePresets);
    t.knob(1); // "70 cm"
    t.tap(Key::Menu); // its editor
    assert!(matches!(t.screen(), Screen::ScanLists(s) if matches!(s.page, PresetPage::Edit(0))));
    t.down(Key::Star, true); // a key held on the editor
    assert!(t.s.request(Op::DeletePreset(1))); // Console deletes the picked preset
    t.wait(100); // the editor closes
    assert!(matches!(t.screen(), Screen::ScanLists(s) if matches!(s.page, PresetPage::Presets)), "the editor closed");
    assert!(t.toast().contains("Range / left the list"), "{}", t.toast());
    t.down(Key::Star, false); // the release must not ask on the list below
    assert!(matches!(t.screen(), Screen::ScanLists(s) if matches!(s.page, PresetPage::Presets)), "no confirm from the dropped key");
}

/// A PTT held when a page closes still unkeys at its release.
#[test]
fn ptt_release_unkeys_after_a_page_closes() {
    let mut t = T::ready();
    t.app.key_down(Key::PTT, t.t, &t.s);
    assert!(t.app.radio.keyed.is_some(), "PTT keys");
    t.app.open(Dest::RangePresets);
    t.tap(Key::Menu); // the editor on preset 0
    assert!(matches!(t.screen(), Screen::ScanLists(s) if matches!(s.page, PresetPage::Edit(0))));
    assert!(t.s.request(Op::DeletePreset(0))); // the picked preset goes
    t.app.key_up(Key::PTT, t.t + 100, &t.s);
    assert!(t.app.radio.keyed.is_none(), "PTT release still unkeys");
}

/// The channel editor's own name change follows the hold: BACK, then Delete + OK deletes that channel.
#[test]
fn channel_editor_name_change_then_delete() {
    let mut t = T::new();
    t.open(Dest::Browse);
    t.tap(Key::Menu); // first zone
    t.knob(1); // channel 1
    t.tap(Key::Menu); // actions
    t.tap(Key::Menu); // Edit -> the channel editor
    assert!(matches!(t.screen(), Screen::ChEdit(_)));
    t.app.screen = Screen::ChEdit(crate::screens::chedit::ChEdit { cell: 1 });
    t.tap(Key::Menu); // the name's text
    assert!(matches!(t.screen(), Screen::Text(_)));
    t.app.text = ferrite_ui::text::Buf::from(b"Renamed");
    t.tap(Key::Menu); // OK keeps it
    assert!(matches!(t.screen(), Screen::ChEdit(_)), "back to the editor");
    t.tap(Key::Exit); // BACK to the browser's actions
    assert!(matches!(t.screen(), Screen::Browse(b) if matches!(b.mode, Mode::Actions(_))));
    for _ in 0..7 {
        t.knob(1); // Delete
    }
    t.tap(Key::Menu); // the confirm
    t.tap(Key::Menu); // OK
    assert!(t.s.get(1).is_none(), "the renamed channel was deleted");
}

/// The channel editor's name cell refuses a foreign write at its OK, nothing written.
#[test]
fn channel_editor_refuses_a_foreign_write() {
    let mut t = T::new();
    t.open(Dest::Browse);
    t.tap(Key::Menu); // first zone
    t.knob(1); // channel 1
    t.tap(Key::Menu); // actions
    t.tap(Key::Menu); // Edit -> the channel editor
    assert!(matches!(t.screen(), Screen::ChEdit(_)));
    t.app.screen = Screen::ChEdit(crate::screens::chedit::ChEdit { cell: 1 });
    t.tap(Key::Menu); // the name's text
    assert!(matches!(t.screen(), Screen::Text(_)));
    let mut c = t.s.get(1).unwrap();
    c.set_name(b"Console"); // Console writes a different channel at number 1
    t.s.apply(ChanWrite::Put { ch: c, from: None });
    t.wait(100);
    t.app.text = ferrite_ui::text::Buf::from(b"New");
    t.tap(Key::Menu); // OK
    assert_eq!(t.s.get(1).unwrap().name(), b"Console", "the foreign write survived");
    assert!(t.toast().contains("Channel / changed"), "{}", t.toast());
}

/// A hold that ended refuses a second OK: the deleted channel is not recreated.
#[test]
fn a_ended_hold_refuses_a_second_ok() {
    let mut t = T::new();
    t.open(Dest::Browse);
    t.tap(Key::Menu);
    t.knob(1);
    t.tap(Key::Menu); // actions
    t.tap(Key::Menu); // Edit -> the editor
    t.app.screen = Screen::ChEdit(crate::screens::chedit::ChEdit { cell: 1 });
    t.tap(Key::Menu); // the name's text
    assert!(matches!(t.screen(), Screen::Text(_)));
    assert!(t.s.request(Op::DeleteChannel(1))); // Console deletes the channel
    t.wait(300); // the hold searches, then ends
    t.app.text = ferrite_ui::text::Buf::from(b"New");
    t.tap(Key::Menu); // OK
    assert!(t.s.get(1).is_none(), "the deleted channel was not recreated");
    assert!(t.toast().contains("Channel / left the list"), "{}", t.toast());
}

/// A key held when the alert opens is dropped: its release does not silence the alert.
#[test]
fn held_key_is_dropped_when_the_alert_opens() {
    let mut t = T::new();
    t.open(Dest::Browse);
    t.tap(Key::Menu);
    t.knob(1);
    t.tap(Key::Menu); // actions
    assert!(matches!(t.screen(), Screen::Browse(b) if b.mode == Mode::Actions(0)));
    t.down(Key::Menu, true); // hold MENU on the actions page
    let mut a = crate::screens::alert::AlertInfo::NONE;
    a.event.set(b"Severe thunderstorm warning");
    t.app.raise_alert(&a);
    assert!(matches!(t.screen(), Screen::Alert(_)));
    t.down(Key::Menu, false);
    match t.screen() {
        Screen::Alert(al) => assert!(!al.silenced, "the dropped key silenced the alert"),
        s => panic!("not the alert: {}", s.name()),
    }
}

/// A zone rename, then at once another edit of the same zone: no false "changed".
#[test]
fn zone_rename_then_another_edit_works() {
    let mut t = T::new();
    t.open(Dest::Zones);
    t.knob(1); // zone 1
    t.tap(Key::Slot); // its editor
    assert!(matches!(t.screen(), Screen::Zones(z) if z.edit().is_some()));
    t.tap(Key::Menu); // the Name row
    assert!(matches!(t.screen(), Screen::Text(_)));
    t.app.text = ferrite_ui::text::Buf::from(b"New name");
    t.tap(Key::Menu); // OK keeps it
    assert!(matches!(t.screen(), Screen::Zones(_)));
    t.tap(Key::Exit); // back to the list
    assert!(matches!(t.screen(), Screen::Zones(z) if z.edit().is_none()));
    t.tap(Key::Slot); // the same zone's editor again
    assert!(matches!(t.screen(), Screen::Zones(z) if z.edit().is_some()), "another edit works");
    t.tap(Key::Menu); // its Name row: no false "changed"
    assert!(matches!(t.screen(), Screen::Text(_)), "the rename stuck");
}

/// APRS-40: the contact's options act on the picked contact, not the one that takes its row when Console deletes
/// a contact before it.
#[test]
fn contact_options_follow_the_picked_contact() {
    let mut t = T::new();
    t.open(Dest::Contacts);
    t.knob(2); // N0CALL-11
    let picked = t.s.contact(2).unwrap().call;
    assert_eq!(picked.as_bytes(), b"N0CALL-11");
    t.hold(Key::Menu);
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == Of::Contacts));
    assert!(t.s.request(Op::DeleteContact(t.s.contact(0).unwrap().call)));
    t.wait(100);
    t.tap(Key::Digit(2)); // Delete
    t.tap(Key::Menu); // asks first
    t.tap(Key::Menu); // OK
    assert!(t.s.contact_of(picked.as_bytes()).is_none(), "the picked contact is gone");
    assert!(t.s.contact_of(b"N0CALL-4").is_some());
    assert!(t.s.contact_of(b"N0CALL-17").is_some());
}

/// APRS-38: compose's address book keeps the station picked when a contact before it goes.
#[test]
fn compose_book_keeps_the_station_picked() {
    let mut t = T::new();
    assert!(t.s.request(Op::Draft(Default::default())));
    t.open(Dest::Compose);
    t.knob(1); // the book's second row
    let d = t.s.data();
    let b = crate::screens::contacts::Book::new(d);
    let picked = b.row(d, 1).map(|r| r.1).expect("a book row");
    assert!(t.s.request(Op::DeleteContact(t.s.contact(0).unwrap().call)));
    t.wait(100);
    t.tap(Key::Menu); // OK writes to the picked station
    assert_eq!(t.s.draft().to.as_bytes(), picked.as_bytes());
}

/// APRS-41: the station page's options keep acting on the station picked when another station moves into its row.
#[test]
fn station_options_follow_the_station_picked() {
    let mut t = T::new();
    t.open(Dest::AprsHeard);
    t.knob(1); // the second heard station
    t.tap(Key::Menu); // its page
    let Screen::Aprs(a) = t.screen() else { panic!("{}", t.name()) };
    let picked = t.s.station(a.cur.sel).unwrap().call;
    t.hold(Key::Menu);
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == Of::Station));
    // Console/Pocket hears a new station at the top: the row under the page now names another one.
    let i = t.app.back.iter().rposition(|b| matches!(b, Some(Screen::Aprs(_)))).expect("the heard page");
    if let Some(Screen::Aprs(ref mut u)) = t.app.back[i] {
        u.cur.sel = (u.cur.sel + 1).min(t.s.stations().saturating_sub(1));
    }
    t.wait(100);
    t.tap(Key::Digit(1)); // Message
    t.tap(Key::Menu); // OK writes to the picked station
    assert_eq!(t.s.draft().to.as_bytes(), picked.as_bytes());
}

/// APRS-46.1: the message's options act on the message picked, not one that takes its row when an earlier message
/// is deleted while the options are open.
#[test]
fn message_delete_follows_the_picked_message() {
    let mut t = T::new();
    t.open(Dest::AprsMessages);
    t.taps(&[Key::Down; 4]); // the N0CALL-1 thread
    t.tap(Key::Menu); // open it
    let ti = match t.screen() { Screen::Msgs(s) => s.thread_idx.expect("a thread"), _ => panic!("{}", t.name()) };
    let target = (0..t.s.messages())
        .find(|&i| t.s.message(i).is_some_and(|m| m.text.as_bytes() == b"Net at 8 tonight?"))
        .expect("the message");
    let tid = crate::screens::held::message_id(&t.s.message(target).unwrap());
    let n = crate::screens::msgs::rows_count(t.s.data(), Some(ti));
    let sel = (0..n)
        .find(|&r| crate::screens::msgs::selected_message_id(t.s.data(), Some(ti), r) == Some(tid))
        .expect("its row in the thread");
    t.app.screen = Screen::Msgs(Msgs { cur: Cursor { sel, top: 0 }, open: false, thread_idx: Some(ti) });
    t.wait(100);
    t.hold(Key::Menu); // the message's options, held on this message
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == Of::Msg || o.of == Of::MsgEnded), "{:?}", t.screen());
    // Console deletes an earlier message; every row after it moves up.
    assert!(t.s.request(Op::DeleteMessage(0)));
    t.wait(100);
    t.tap(Key::Digit(1)); // Delete message
    t.tap(Key::Menu); // asks first
    t.tap(Key::Menu); // OK
    assert!((0..t.s.messages()).all(|i| crate::screens::held::message_id(&t.s.message(i).unwrap()) != tid),
        "the picked message is gone");
}

/// APRS-41: the station page's options refuse when the picked station has gone from the heard list. Whatever row
/// its page now names, no message is drafted, no contact written and no waypoint saved.
#[test]
fn station_options_refuse_when_the_station_goes() {
    for (what, digit) in [("Message", 1u8), ("Name", 2), ("Waypoint", 3)] {
        let mut t = T::new();
        t.open(Dest::AprsHeard);
        t.knob(1); // the second heard station
        t.tap(Key::Menu); // its page
        let Screen::Aprs(a) = t.screen() else { panic!("{}", t.name()) };
        let sel = a.cur.sel;
        let picked = t.s.station(sel).unwrap().call;
        t.hold(Key::Menu); // its options
        assert!(matches!(t.screen(), Screen::Options(o) if o.of == Of::Station));
        // Console clears the heard list; new stations take the rows, the picked one is gone.
        assert!(t.s.request(Op::ClearHeard));
        let mut now = 10;
        while t.s.stations() < 2 {
            t.s.aprs_tick(now, true, true);
            now += 1;
        }
        t.wait(100);
        let replacement = t.s.station(sel).unwrap().call;
        assert_ne!(replacement.as_bytes(), picked.as_bytes(), "{what}: the row names another station");
        t.tap(Key::Digit(digit));
        t.tap(Key::Menu); // OK
        assert!(matches!(t.screen(), Screen::Aprs(a) if !a.station), "{what}: back on the heard list: {}", t.name());
        assert!(t.toast().contains("Station /"), "{what}: {}", t.toast());
        match digit {
            1 => assert!(t.s.draft().to.as_bytes().is_empty(), "{what}: no message to the replacement"),
            2 => assert!(t.s.contact_of(replacement.as_bytes()).is_none(), "{what}: no contact for the replacement"),
            _ => assert!((0..t.s.waypoints()).all(|i| t.s.waypoint(i).map_or(true, |w| w.name.as_bytes() != replacement.as_bytes())), "{what}: no waypoint for the replacement"),
        }
    }
}

/// APRS-46.1: two identical messages; the held one is the older copy, so Delete removes it and the newer stays.
#[test]
fn message_delete_takes_the_nearest_equal_message() {
    let mut t = T::new();
    for _ in 0..2 {
        assert!(t.s.request(Op::Draft(crate::data::Draft { to: ferrite_ui::text::Buf::from(b"N0CALL-1"), text: ferrite_ui::text::Buf::from(b"Hello") })));
        assert!(t.s.request(Op::Send));
    }
    assert!(t.s.request(Op::StopMessage(1))); // the older copy (storage 1) is cancelled
    let d = t.s.data();
    let ti = (0..crate::screens::msgs::thread_count(d))
        .find(|&k| {
            crate::screens::msgs::msg_at(d, Some(k as u16), 0)
                .and_then(|m| d.message(m))
                .is_some_and(|m| m.peer.as_bytes() == b"N0CALL-1")
        })
        .expect("the N0CALL-1 thread") as u16;
    // the thread is oldest first: find the cancelled copy's row
    let n = crate::screens::msgs::rows_count(d, Some(ti));
    let row = (0..n)
        .find(|&r| {
            crate::screens::msgs::msg_at(d, Some(ti), r)
                .and_then(|k| d.message(k))
                .is_some_and(|m| m.state == crate::data::MsgState::Cancelled)
        })
        .expect("the cancelled copy");
    t.app.screen = Screen::Msgs(Msgs { cur: Cursor { sel: row, top: 0 }, open: false, thread_idx: Some(ti) });
    t.wait(100);
    t.hold(Key::Menu); // the older copy's options
    assert!(matches!(t.screen(), Screen::Options(o) if o.of == Of::MsgEnded), "{:?}", t.screen());
    t.tap(Key::Digit(2)); // Delete message
    t.tap(Key::Menu); // asks first
    t.tap(Key::Menu); // OK
    let m = t.s.message(0).expect("one message left");
    assert_eq!(m.state, crate::data::MsgState::Pending, "the newer copy is still there");
}

/// APRS-46.1: the held message gone, its options say so and close; never a silent no-op.
#[test]
fn message_options_refuse_when_the_message_goes() {
    let mut t = T::new();
    t.open(Dest::AprsMessages);
    t.taps(&[Key::Down; 4]); // the N0CALL-1 thread
    t.tap(Key::Menu); // open it
    let k = match t.screen() {
        Screen::Msgs(s) => crate::screens::msgs::msg_at(t.s.data(), s.thread_idx, s.cur.sel).expect("a message"),
        _ => panic!("{}", t.name()),
    };
    t.hold(Key::Menu); // the message's options
    assert!(matches!(t.screen(), Screen::Options(o) if matches!(o.of, Of::Msg | Of::MsgEnded | Of::MsgSending)));
    assert!(t.s.request(Op::DeleteMessage(k))); // Console deletes the held message
    t.wait(100);
    t.tap(Key::Digit(1)); // Delete message
    t.tap(Key::Menu); // asks first
    t.tap(Key::Menu); // OK
    assert!(t.toast().contains("Message / left the list"), "{}", t.toast());
    assert!(matches!(t.screen(), Screen::Msgs(s) if s.thread_idx.is_none()), "back on the list: {}", t.name());
}

/// APRS-38: compose's address book refuses when the picked station has gone; no recipient is written.
#[test]
fn compose_book_refuses_when_the_station_goes() {
    let mut t = T::new();
    assert!(t.s.request(Op::Draft(Default::default())));
    t.open(Dest::Compose);
    t.knob(3); // the book's fourth row (N0CALL-17: saved, never heard)
    let d = t.s.data();
    let b = crate::screens::contacts::Book::new(d);
    let picked = b.row(d, 3).map(|r| r.1).expect("a book row");
    assert!(t.s.request(Op::DeleteContact(picked))); // Console deletes the picked contact
    t.wait(100);
    t.tap(Key::Menu); // OK
    assert!(t.s.draft().to.as_bytes().is_empty(), "no recipient written");
    assert!(t.toast().contains("Station / left the list"), "{}", t.toast());
}
