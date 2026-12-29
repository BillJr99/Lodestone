//! Regressions driven through the production text extracted into `lode_m5_packet_direct::real`.
//!
//! Every function under test is lifted verbatim from `firmware/src/tasks/aprs.rs` and the UI packet
//! block from `firmware/src/tasks/ui.rs` by `generate.py` at build time; the assertions here only
//! supply inputs and read results.

use lode_m5_packet_direct::real::{
    App, Aprs, CLEAR_WAIT_MS, Cfg, Extra, Frame, FRAME_MAX, LiveAll, Store, Tx,
};

const LINE: &[u8] = b"HELLO-1>APRS,WIDE1-1:>hi";

fn bytes_of(bytes: &[u8]) -> [u8; FRAME_MAX] {
    let mut b = [0u8; FRAME_MAX];
    let len = bytes.len().min(FRAME_MAX);
    b[..len].copy_from_slice(&bytes[..len]);
    b
}

fn frame(bytes: &[u8]) -> Frame {
    Frame { len: bytes.len().min(FRAME_MAX) as u16, b: bytes_of(bytes), ..Default::default() }
}

fn app_with(bytes: &[u8]) -> App {
    let mut wire = [0u8; 128];
    wire[..bytes.len()].copy_from_slice(bytes);
    App { engine_open: true, handed_off: false, packet_frame: Some((wire, bytes.len())), busy: false, key_ok: true }
}

fn extra() -> Extra {
    Extra { cfg: Cfg { power: 1 }, aprs: Default::default() }
}

fn store() -> Store {
    Store::new(extra())
}

fn live(carrier: bool) -> LiveAll {
    let mut l = LiveAll::default();
    l.slots[2].carrier = carrier;
    l
}

fn keyed_on_c() -> LiveAll {
    let mut l = live(false);
    l.tx.keyed = true;
    l.tx.slot = 2;
    l
}

/// The real `Aprs::poll` arms.
fn drive(a: &mut Aprs, app: &mut App, st: &Store, l: &LiveAll, ex: &mut Extra, at: u32) {
    a.drive(app, st, l, ex, at, at / 1000);
}

/// The real UI packet block.
fn ui(a: &mut Aprs, app: &mut App, st: &Store, l: LiveAll, at: u32, house: bool) {
    lode_m5_packet_direct::real::ui_packet_turn(a, app, st, l, at, house);
}

#[test]
fn waiting_then_keyed_tells_the_engine() {
    let mut a = Aprs::fresh(0);
    let mut app = app_with(LINE);
    let st = store();
    let mut ex = extra();
    assert!(a.packet_take(&mut app, &st, &live(false), 0));

    drive(&mut a, &mut app, &st, &live(true), &mut ex, 100);
    assert!(matches!(a.tx, Tx::Clearing { what: "Packet" }));
    assert_eq!(&a.frame.b[..a.frame.len as usize], &LINE[..]);

    drive(&mut a, &mut app, &st, &live(false), &mut ex, 200);
    assert!(matches!(a.tx, Tx::Keying { what: "Packet", .. }));

    drive(&mut a, &mut app, &st, &keyed_on_c(), &mut ex, 300);
    assert!(matches!(a.tx, Tx::Playing { .. }));
    assert!(a.packet_keyed, "the confirmed key-up must tell the engine");
    ui(&mut a, &mut app, &st, live(false), 310, false);
    assert!(!a.packet_keyed());
    assert!(app.packet_open());
    assert!(app.packet_frame.is_none());
}

#[test]
fn give_up_then_a_fresh_session_takes_its_frame() {
    let mut a = Aprs::fresh(0x2545_F491);
    let mut app = app_with(LINE);
    let st = store();
    let mut ex = extra();
    assert!(a.packet_take(&mut app, &st, &live(false), 0));

    drive(&mut a, &mut app, &st, &live(true), &mut ex, 100);
    drive(&mut a, &mut app, &st, &live(true), &mut ex, CLEAR_WAIT_MS + 1);
    assert!(matches!(a.tx, Tx::Idle), "GiveUp ends the attempt");
    assert!(a.packet_keyed, "GiveUp tells the engine the frame is gone");
    assert!(a.packet_keyed());

    let mut next = app_with(LINE);
    assert!(a.packet_take(&mut next, &st, &live(false), CLEAR_WAIT_MS + 2));
}

#[test]
fn a_refused_key_up_releases_the_offer_for_a_fresh_frame() {
    let mut a = Aprs::fresh(0);
    let mut app = app_with(LINE);
    let st = store();
    let mut ex = extra();
    assert!(a.packet_take(&mut app, &st, &live(false), 0));

    drive(&mut a, &mut app, &st, &live(false), &mut ex, 100);
    assert!(matches!(a.tx, Tx::Keying { refusals: 0, .. }));

    let mut refused = live(false);
    refused.tx.refused = true;
    refused.tx.refusals = 1;
    drive(&mut a, &mut app, &st, &refused, &mut ex, 200);
    assert!(matches!(a.tx, Tx::Idle));
    ui(&mut a, &mut app, &st, live(false), 250, false);
    assert!(app.packet_frame.is_none());

    let mut next = app_with(LINE);
    assert!(a.packet_take(&mut next, &st, &live(false), 300));
}

#[test]
fn a_take_does_not_clobber_a_frame_in_flight() {
    let mut a = Aprs::fresh(0);
    let mut app = app_with(LINE);
    let st = store();
    a.tx = Tx::Playing { at_ms: 0 };
    a.frame = frame(b"BEACON-IN-FLIGHT");
    assert!(!a.packet_take(&mut app, &st, &live(false), 100));
    assert_eq!(&a.frame.b[..a.frame.len as usize], b"BEACON-IN-FLIGHT");
    assert!(matches!(a.tx, Tx::Playing { .. }));
}

#[test]
fn a_take_waits_for_a_busy_app() {
    let mut a = Aprs::fresh(0);
    let mut app = app_with(LINE);
    let st = store();
    app.busy = true;
    assert!(!a.packet_take(&mut app, &st, &live(false), 100));
    app.busy = false;
    assert!(a.packet_take(&mut app, &st, &live(false), 100));
}

/// Drain a completed handoff even when its engine has closed. Otherwise the next
/// session can lose its first frame to the previous session's confirmation.
#[test]
fn ui_closed_session_stale_latch_does_not_eat_the_next_session() {
    let mut a = Aprs::fresh(0);
    let mut app = app_with(LINE);
    let st = store();
    let mut ex = extra();

    ui(&mut a, &mut app, &st, live(false), 0, false);
    assert!(matches!(a.tx, Tx::Clearing { what: "Packet" }));

    drive(&mut a, &mut app, &st, &live(false), &mut ex, 100);
    assert!(matches!(a.tx, Tx::Keying { what: "Packet", .. }));
    drive(&mut a, &mut app, &st, &keyed_on_c(), &mut ex, 200);
    assert!(a.packet_keyed, "the key-up finished with the latch set");

    // The session releases and the engine goes away before the latch is drained.
    app.engine_open = false;
    app.packet_frame = None;
    ui(&mut a, &mut app, &st, live(false), 300, false);

    // Playback ends; the task's transmitter returns to idle.
    drive(&mut a, &mut app, &st, &live(false), &mut ex, 400);
    assert!(matches!(a.tx, Tx::Idle));

    // A new session opens with its own offered frame.
    let mut next = app_with(LINE);
    ui(&mut a, &mut next, &st, live(false), 500, false);
    assert!(
        matches!(a.tx, Tx::Clearing { what: "Packet" }),
        "the new session's frame must be taken"
    );
    assert!(next.packet_frame.is_some(), "and stay offered until packet_taken");
}

/// A completion that arrives after the offering engine was replaced is late: the latch belongs to
/// the old session and must not be drained into the new engine's first offered frame.
#[test]
fn late_completion_after_engine_replacement_does_not_eat_the_new_session() {
    let mut a = Aprs::fresh(0);
    let mut first = app_with(LINE);
    let st = store();
    let mut ex = extra();

    // Session A offers its line and the task starts keying it.
    assert!(a.packet_take(&mut first, &st, &live(false), 0));
    drive(&mut a, &mut first, &st, &live(false), &mut ex, 100);
    assert!(matches!(a.tx, Tx::Keying { what: "Packet", .. }));

    // Rapid close/reopen: A's engine is replaced by B's before the radio answers the key-up.
    let mut next = app_with(LINE);

    // The answer is late and lands while B is the current engine.
    drive(&mut a, &mut next, &st, &keyed_on_c(), &mut ex, 200);
    assert!(matches!(a.tx, Tx::Playing { .. }));
    assert!(a.packet_keyed, "the old frame's completion raised the latch");

    // Draining it must leave B's offered frame alone; B has not been keyed yet.
    ui(&mut a, &mut next, &st, live(false), 300, false);
    assert!(
        next.packet_frame.is_some(),
        "a late completion from the previous session must not take the new session's frame"
    );
}

#[test]
fn a_replaced_session_cannot_key_the_previous_offer() {
    let mut a = Aprs::fresh(0);
    let mut old = app_with(LINE);
    let st = store();
    let mut ex = extra();
    assert!(a.packet_take(&mut old, &st, &live(false), 0));
    let mut new = app_with(LINE);
    drive(&mut a, &mut new, &st, &live(false), &mut ex, 100);
    assert!(matches!(a.tx, Tx::Idle), "never key a previous session's waiting frame");
    assert!(new.packet_frame.is_some());
    assert!(a.packet_take(&mut new, &st, &live(false), 200));
}

#[test]
fn a_persistent_refusal_does_not_loop_on_the_same_offer() {
    let mut a = Aprs::fresh(0);
    let mut app = app_with(LINE);
    let st = store();
    let mut ex = extra();

    // No new frame is ever supplied: the same engine and the same offer run through every turn.
    let mut refusals = 0u32;
    for step in 0..2000u32 {
        let at = step * 10;
        ui(&mut a, &mut app, &st, live(false), at, false);
        drive(&mut a, &mut app, &st, &live(false), &mut ex, at + 1);
        if !matches!(a.tx, Tx::Keying { what: "Packet", .. }) {
            continue;
        }
        let mut refused = live(false);
        refused.tx.refused = true;
        refused.tx.refusals = 1;
        drive(&mut a, &mut app, &st, &refused, &mut ex, at + 2);
        if matches!(a.tx, Tx::Idle) {
            refusals += 1;
        }
    }

    assert_eq!(refusals, 1);
    assert_eq!(st.logs.get(), 1);
    assert!(app.packet_frame.is_none());
    assert!(matches!(a.tx, Tx::Idle));
}

#[test]
fn a_blocked_or_timed_out_key_up_releases_the_offer() {
    for key_ok in [false, true] {
        let mut a = Aprs::fresh(0);
        let mut app = app_with(LINE);
        app.key_ok = key_ok;
        let st = store();
        let mut ex = extra();
        ui(&mut a, &mut app, &st, live(false), 0, false);
        drive(&mut a, &mut app, &st, &live(false), &mut ex, 100);
        if key_ok {
            assert!(matches!(a.tx, Tx::Keying { .. }));
            drive(&mut a, &mut app, &st, &live(false), &mut ex, 2000);
        }
        assert!(matches!(a.tx, Tx::Idle));
        ui(&mut a, &mut app, &st, live(false), 2100, false);
        assert!(app.packet_frame.is_none());
        assert!(!a.packet_keyed);
    }
}
