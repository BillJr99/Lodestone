//! The packet terminal's App-level behaviour (M5 slice 3): one engine poll per tick, an outbound frame offered
//! until the radio task takes it, a release that keeps the engine until the session ends, and CR line ends.
//!
//! Red on 6f11989d: the screen's `tick` polled the engine a second time in the same tick (so the frame the first
//! poll built was dropped), `packet_outbound` was `cfg(target_os = "none")` (so the host could not drive it at
//! all), and `send_line` sent no CR.

use super::*;
use crate::chan::{channel, Table};
use crate::data::Data;
use crate::keys::{KeyEvent, Press};
use crate::packet::{EngineState, SCROLL_BYTES};
use crate::screens::packet::{self, Packet};
use crate::screens::View;
use crate::slot::DEFAULT_CFG;
use crate::tests::{alert, set};
use ferrite_core::msg::LiveAll;
use uaprs::ax25::Address;
use uaprs::conn::{Event, Session};

static ZONES: [&[u8]; 1] = [b"Local"];
static CHANNELS: [Channel; 1] = [channel(0, 0, 14_652_000, "Calling", DEFAULT_CFG)];

/// The terminal's stored lines and targets, so a test can see what the editor wrote.
struct Rec {
    table: Table<'static>,
    short: std::cell::RefCell<[[u8; crate::packet::SHORTCUT_LEN]; 10]>,
    targets: std::cell::RefCell<[[u8; crate::packet::TARGET_LEN]; 5]>,
    state: std::cell::RefCell<Option<crate::data::PacketState>>,
}

impl Data for Rec {
    fn packet_short(&self) -> [[u8; crate::packet::SHORTCUT_LEN]; 10] {
        *self.short.borrow()
    }
    fn packet_targets(&self) -> [[u8; crate::packet::TARGET_LEN]; 5] {
        *self.targets.borrow()
    }
    fn put_packet_short(&self, d: u8, line: &[u8]) {
        let mut rows = *self.short.borrow();
        let at = d as usize % 10;
        let mut row = [0u8; crate::packet::SHORTCUT_LEN];
        let n = line.len().min(crate::packet::SHORTCUT_LEN);
        row[..n].copy_from_slice(&line[..n]);
        rows[at] = row;
        *self.short.borrow_mut() = rows;
    }
    fn put_packet_target(&self, to: &[u8]) {
        let rows = *self.targets.borrow();
        let mut row = [0u8; crate::packet::TARGET_LEN];
        let n = to.len().min(crate::packet::TARGET_LEN);
        row[..n].copy_from_slice(&to[..n]);
        let mut next = [row, [0; crate::packet::TARGET_LEN], [0; crate::packet::TARGET_LEN], [0; crate::packet::TARGET_LEN], [0; crate::packet::TARGET_LEN]];
        let mut at = 1;
        for r in rows {
            if at == next.len() || r.iter().all(|&c| c == 0) || r == row {
                continue;
            }
            next[at] = r;
            at += 1;
        }
        *self.targets.borrow_mut() = next;
    }
    fn set_packet(&self, p: crate::data::PacketState) {
        *self.state.borrow_mut() = Some(p);
    }
    fn packet(&self) -> Option<crate::data::PacketState> {
        *self.state.borrow()
    }
}

impl crate::chan::ChannelStore for Rec {
    fn data(&self) -> &dyn Data {
        self
    }
    fn zones(&self) -> crate::chan::ZoneId {
        self.table.zones()
    }
    fn zone_name(&self, z: crate::chan::ZoneId) -> Option<crate::chan::Name> {
        self.table.zone_name(z)
    }
    fn zone_len(&self, z: crate::chan::ZoneId) -> u16 {
        self.table.zone_len(z)
    }
    fn zone_at(&self, z: crate::chan::ZoneId, i: u16) -> Option<crate::chan::Channel> {
        self.table.zone_at(z, i)
    }
    fn count(&self) -> u16 {
        self.table.count()
    }
    fn by_number(&self, i: u16) -> Option<crate::chan::Channel> {
        self.table.by_number(i)
    }
}

fn rec() -> Rec {
    Rec {
        table: Table { zones: &ZONES, channels: &CHANNELS },
        short: std::cell::RefCell::new([[0; crate::packet::SHORTCUT_LEN]; 10]),
        targets: std::cell::RefCell::new([[0; crate::packet::TARGET_LEN]; 5]),
        state: std::cell::RefCell::new(None),
    }
}

#[test]
fn packet_defaults_match_the_digits_on_the_terminal() {
    let st = rec();
    let mut buf = [0u8; crate::screens::packet::SHORTCUT_MAX];
    for (digit, expected) in ["", "L", "R", "S", "B", "", "", "", "", ""].iter().enumerate() {
        let line = crate::screens::packet::shortcut(&mut buf, &st, digit as u8);
        assert_eq!(line, expected.as_bytes(), "digit {digit}");
    }
}

/// Digits send their shortcut lines out of the open session, and digit 0 opens the free-line editor instead:
/// behavior on top of the label mapping `packet_defaults_match_the_digits_on_the_terminal` already pins.
#[test]
fn digit_keys_send_their_shortcut_lines_and_zero_opens_the_editor() {
    let st = rec();
    let mut app = App::new(set(), alert());
    open_terminal(&mut app, &st, b"K1ABC-2");
    let mut peer = Peer::new(callsign(b"K1ABC-2"), callsign(b"N0CALL-1"));
    let mut now = 1000u32;
    let press = |key| KeyEvent { key, press: Press::Short };
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(peer.session.state(), uaprs::conn::State::Connected);
    app.screen = Screen::Packet(Packet::default());
    Packet::default().key(&mut app, press(Key::Digit(1)), &st);
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(peer.heard.as_slice(), b"L\r");

    Packet::default().key(&mut app, press(Key::Digit(0)), &st);
    let Screen::Text(editor) = app.screen else { panic!("expected free-line editor") };
    assert!(app.text.is_empty());
    for _ in 0..5 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(peer.heard.as_slice(), b"L\r", "opening the editor must send nothing");
    app.text.set(b"HELP");
    editor.key(&mut app, press(Key::Menu), &st);
    assert!(matches!(app.screen, Screen::Packet(_)));
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(peer.heard.as_slice(), b"L\rHELP\r");
    assert!(st.packet_short()[0].iter().all(|&b| b == 0), "free lines are never stored");
}

/// A refused target must preserve the last valid peer through dialing, connection and release.
#[test]
fn terminal_and_target_editor_hold_up_in_every_packet_state() {
    let st = rec();
    let mut app = App::new(set(), alert());
    app.set.set_callsign(b"N0CALL-1");
    app.screen = Screen::Packet(Packet::default());
    let press = |key| KeyEvent { key, press: Press::Short };
    // Closed: no session. OK asks for a peer; a refused peer stores nothing.
    Packet::default().key(&mut app, press(Key::Menu), &st);
    assert!(matches!(app.screen, Screen::Text(_)), "OK with no session asks for a peer");
    packet::keep_target(&mut app, &st, b"not a call");
    assert!(app.packet.is_none(), "a refused peer opens nothing");
    assert_eq!(st.targets.borrow()[0], [0; crate::packet::TARGET_LEN], "nothing stored");
    // Dialing: a good peer opens the session and is stored at once.
    packet::keep_target(&mut app, &st, b"K1ABC-2");
    assert!(app.packet.is_some(), "a peer opens the session");
    let saved = st.targets.borrow()[0];
    assert_eq!(&saved[..7], b"K1ABC-2", "the good target is stored");
    app.screen = Screen::Packet(Packet::default());
    let mut peer = Peer::new(callsign(b"K1ABC-2"), callsign(b"N0CALL-1"));
    let mut now = 1000u32;
    // A digit while dialing sends nothing and keeps the session dialing.
    Packet::default().key(&mut app, press(Key::Digit(1)), &st);
    assert!(app.packet.is_some(), "a busy send keeps the session");
    // A refused peer while dialing keeps the session and the stored target.
    packet::keep_target(&mut app, &st, b"not a call");
    assert!(app.packet.is_some(), "a refused peer keeps the dialing session");
    assert_eq!(st.targets.borrow()[0], saved, "a refused peer keeps the stored target");
    // OK while dialing redials and stays on the terminal.
    Packet::default().key(&mut app, press(Key::Menu), &st);
    assert!(matches!(app.screen, Screen::Packet(_)), "OK while dialing stays on the terminal");
    assert!(app.packet.is_some(), "a redial keeps the session");
    // Connected on both ends: twenty turns always settle the handshake.
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(peer.session.state(), uaprs::conn::State::Connected, "the peer is up");
    assert_eq!(stored(&st).map(|p| p.state), Some(EngineState::Connected), "our side is up too");
    app.screen = Screen::Packet(Packet::default());
    Packet::default().key(&mut app, press(Key::Digit(1)), &st);
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(peer.heard.as_slice(), b"L\r", "the connected shortcut goes out, and only it");
    // A refused peer while connected keeps the session and the stored target.
    packet::keep_target(&mut app, &st, b"not a call");
    assert!(app.packet.is_some(), "a refused peer keeps the live session");
    assert_eq!(st.targets.borrow()[0], saved, "a refused peer keeps the stored target");
    // BACK releases: the screen leaves but the engine stays for the DISC.
    Packet::default().key(&mut app, press(Key::Exit), &st);
    assert!(!matches!(app.screen, Screen::Packet(_)), "BACK leaves the terminal");
    assert!(app.packet.is_some(), "BACK keeps the engine until the release ends");
}

fn callsign(t: &[u8]) -> Address {
    Address::from_text(t).expect("a callsign")
}

/// An App on the packet terminal with a session open to `peer`, as OK on the peer editor leaves it.
fn open_terminal(app: &mut App, st: &Rec, peer: &[u8]) {
    app.set.set_callsign(b"N0CALL-1");
    app.screen = Screen::Packet(Packet::default());
    packet::keep_target(app, st, peer);
    assert!(app.packet.is_some(), "the session opened");
}

/// The engine's state as the store last saw it.
fn stored(st: &Rec) -> Option<crate::data::PacketState> {
    st.packet()
}

/// The peer's view of the wire: every byte the engine has sent, and the frames it answered.
struct Peer {
    session: Session,
    heard: std::vec::Vec<u8>,
}

impl Peer {
    fn new(ours: Address, theirs: Address) -> Self {
        Peer { session: Session::new(ours, theirs), heard: Vec::new() }
    }
}

/// A loopback wire: what the terminal sends goes to the peer, what the peer sends comes back. One `tick` and one
/// wire turn per call, as the radio's UI task and its APRS task run them.
fn wire(app: &mut App, st: &Rec, peer: &mut Peer, now: &mut u32) {
    *now += 100;
    // The radio's order in one pass (`firmware/src/tasks/ui.rs`): the App's tick polls the engine once and
    // leaves its frame offered, then the APRS task takes that one frame and keys it. The peer answers, and its
    // frames come back into the engine for the next tick.
    app.tick(*now, &LiveAll::default(), st);
    if let Some((frame, len)) = app.packet_take() {
        app.packet_taken();
        peer.session.feed(&frame[..len], *now);
        peer.session.tick(*now);
        while let Some(ev) = peer.session.poll() {
            match ev {
                Event::SendBytes(f) => {
                    let mut buf = [0u8; 128];
                    let n = f.write(&mut buf).expect("a frame writes");
                    app.packet_heard_frame(&buf[..n]);
                }
                Event::Data(d) => peer.heard.extend_from_slice(d),
                Event::Connected | Event::Reset { .. } | Event::Disconnected(_) => {}
            }
        }
    }
}

/// The terminal's line, as the peer's transcript sees it: CR-terminated.
#[test]
fn a_line_goes_out_with_a_cr_and_the_peer_reads_it_as_a_line() {
    let st = rec();
    let mut app = App::new(set(), alert());
    open_terminal(&mut app, &st, b"K1ABC-2");
    let mut peer = Peer::new(callsign(b"K1ABC-2"), callsign(b"N0CALL-1"));
    let mut now = 1000u32;
    // Dial first: a line is only accepted once the session is Connected.
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(peer.session.state(), uaprs::conn::State::Connected, "the session is up before the line");
    app.packet_send_line(b"L");
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    let sent: Vec<u8> = peer.heard.clone();
    assert!(sent.starts_with(b"L\r"), "the line goes out with a CR: {:?}", sent);
}

/// One engine poll per tick: the SABM the first poll builds reaches the peer.
#[test]
fn one_poll_per_tick_lets_the_sabm_out() {
    let st = rec();
    let mut app = App::new(set(), alert());
    open_terminal(&mut app, &st, b"K1ABC-2");
    let mut peer = Peer::new(callsign(b"K1ABC-2"), callsign(b"N0CALL-1"));
    let mut now = 1000u32;
    // The loopback is `wire` itself: it feeds the engine's frames to the peer and the peer's answers back.
    for _ in 0..40 {
        wire(&mut app, &st, &mut peer, &mut now);
        if peer.session.state() == uaprs::conn::State::Connected {
            break;
        }
    }
    assert_eq!(peer.session.state(), uaprs::conn::State::Connected,
        "the peer connected, so the SABM went out once and was answered");
}

/// The engine's frame waits on the wire while the session keeps moving: the peer's data still reaches the
/// scrollback, and only [`App::packet_taken`] lets the engine replace it.
#[test]
fn a_held_frame_does_not_freeze_the_session_and_a_taken_one_is_replaced() {
    let st = rec();
    let mut app = App::new(set(), alert());
    open_terminal(&mut app, &st, b"K1ABC-2");
    app.packet_send_line(b"L");
    let mut now = 1000u32;
    now += 100;
    app.tick(now, &LiveAll::default(), &st);
    let (first, n) = app.packet_take().expect("the frame is offered");
    let first = first[..n].to_vec();
    // A turn passes with the frame held: the session's own timer runs, and the same frame is still on offer.
    now += 100;
    app.tick(now, &LiveAll::default(), &st);
    let (again, m) = app.packet_take().expect("an untaken frame is still offered");
    assert_eq!(&first[..], &again[..m], "the held frame is unchanged until the task takes it");
    app.packet_taken();
    now += 100;
    app.tick(now, &LiveAll::default(), &st);
    assert!(app.packet_take().is_none(), "a taken frame is not offered again");
}

/// A DISC can replace a pending dial before the radio reports its result.
#[test]
fn release_does_not_inherit_the_pending_dials_confirmation() {
    let st = rec();
    let mut app = App::new(set(), alert());
    open_terminal(&mut app, &st, b"K1ABC-2");
    app.tick(1000, &LiveAll::default(), &st);
    assert!(!app.packet_handed_off());
    let (dial, n) = app.packet_take().expect("dial");
    assert!(app.packet_handed_off());
    app.packet_release();
    app.tick(1100, &LiveAll::default(), &st);
    assert!(!app.packet_handed_off(), "the release is a different frame");
    let (release, m) = app.packet_take().expect("release");
    assert_ne!(&dial[..n], &release[..m]);
    assert!(app.packet_handed_off());
    app.packet_taken();
    assert!(!app.packet_handed_off());
}

/// BACK releases the session: the DISC goes out, the peer ends the link, the engine is dropped and a second
/// session opens afterwards. A `cortex_m::singleton!` alone answers `Some` once per boot, so the second dial is
/// the regression this catches; and dropping the engine on BACK would lose the DISC (the peer stays connected).
#[test]
fn back_releases_the_session_and_a_second_session_opens() {
    let st = rec();
    let mut app = App::new(set(), alert());
    open_terminal(&mut app, &st, b"K1ABC-2");
    let mut peer = Peer::new(callsign(b"K1ABC-2"), callsign(b"N0CALL-1"));
    let mut now = 1000u32;
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(peer.session.state(), uaprs::conn::State::Connected, "the session is up");
    Packet::default().key(&mut app, KeyEvent { key: Key::Exit, press: Press::Short }, &st);
    for _ in 0..80 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert!(matches!(peer.session.state(), uaprs::conn::State::Disconnected),
        "the peer saw the release: {:?}", peer.session.state());
    assert!(app.packet.is_none(), "the engine is dropped once the session ended");
    // A second session opens, which a once-per-boot singleton would refuse.
    open_terminal(&mut app, &st, b"K1ABC-2");
    assert!(app.packet.is_some(), "a second session opens after BACK");
    let mut now2 = 2000u32;
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now2);
    }
    assert_eq!(peer.session.state(), uaprs::conn::State::Connected, "the second session connected");
}

/// Count writes for one received line and compare the result to a fresh render.
#[test]
fn packet_heard_line_redraw_stays_cheap() {
    let st = rec();
    let mut app = App::new(set(), alert());
    open_terminal(&mut app, &st, b"K1ABC-2");
    let mut peer = Peer::new(callsign(b"K1ABC-2"), callsign(b"N0CALL-1"));
    let mut now = 1000u32;
    app.screen = Screen::Packet(Packet::default());
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(peer.session.state(), uaprs::conn::State::Connected, "up before the peer line");
    let live = LiveAll::default();
    let dev = Device { clock_min: Some(14 * 60 + 32), gps: GpsState::Fix, battery_pct: 80, ..Default::default() };
    let mut fb = FrameBuffer::new();
    app.render(&mut fb, &live, &dev, &st);
    assert!(peer.session.send(b"peer line\r", now).is_ok(), "the peer has a line to send");
    let mut buf = [0u8; 1024];
    let mut fed = false;
    while let Some(ev) = peer.session.poll() {
        if let uaprs::conn::Event::SendBytes(f) = ev {
            let n = f.write(&mut buf).expect("one I frame fits");
            app.packet_heard_frame(&buf[..n]);
            fed = true;
        }
    }
    assert!(fed, "the peer emitted a frame");
    now += 100;
    app.tick(now, &LiveAll::default(), &st);
    let mut transcript = [0; SCROLL_BYTES];
    let n = app.packet_transcript(&mut transcript);
    assert!(transcript[..n].windows(9).any(|line| line == b"peer line"));
    assert!(matches!(app.screen, Screen::Packet(_)));
    fb.writes.iter_mut().for_each(|w| *w = 0);
    app.render(&mut fb, &live, &dev, &st);
    let screens = fb.writes.iter().map(|&w| w as f64).sum::<f64>() / 76_800.0;
    std::println!("Packet line redraw: {screens:.4} screens");
    let top = crate::screens::lists::LIST_Y as usize * 240;
    assert!(fb.writes[..top].iter().all(|&w| w == 0), "the peer line must not overwrite the header");
    assert!(fb.writes[top..280 * 240].iter().any(|&w| w > 0), "the peer line repainted the transcript");
    assert!(screens <= 1.0, "{screens:.2} screens for one heard line, at most a full repaint");
    fb.writes.fill(0);
    app.render(&mut fb, &live, &dev, &st);
    assert!(fb.writes.iter().all(|&n| n == 0), "an unchanged terminal stays idle");
    let mut fresh = FrameBuffer::new();
    app.redraw_all();
    app.render(&mut fresh, &live, &dev, &st);
    for y in 0..320 {
        for x in 0..240 {
            assert_eq!(fb.at(x, y), fresh.at(x, y), "stale pixel at {x},{y}");
        }
    }
}

/// The store's transcript splits on CR, LF and CRLF, and counts dropped lines not bytes.
#[test]
fn the_transcript_splits_on_cr_lf_and_crlf() {
    let mut all = [0u8; SCROLL_BYTES];
    let text: &[u8] = b"one\rtwo\nthree\r\nfour";
    let n = text.len().min(SCROLL_BYTES);
    all[..n].copy_from_slice(text);
    let got: [&[u8]; 4] = [
        packet::line_text(&all[..n], 0),
        packet::line_text(&all[..n], 1),
        packet::line_text(&all[..n], 2),
        packet::line_text(&all[..n], 3),
    ];
    assert_eq!(got, [&b"one"[..], &b"two"[..], &b"three"[..], &b"four"[..]], "CR, LF and CRLF all end a line");
    assert_eq!(packet::lines(&all[..n]), 4, "four lines");
}

/// The store keeps only the session's state, peer, tries and dropped count: the screen reads the engine.
#[test]
fn the_store_holds_the_session_state_not_a_second_transcript() {
    let st = rec();
    let mut app = App::new(set(), alert());
    open_terminal(&mut app, &st, b"K1ABC-2");
    let mut now = 1000u32;
    now += 100;
    app.tick(now, &LiveAll::default(), &st);
    let p = stored(&st).expect("the store has the session");
    assert_ne!(p.state, EngineState::Disconnected, "OK on the peer editor dials at once (M1)");
    assert!(p.theirs.as_bytes().starts_with(b"K1ABC-2"), "the peer is stored: {:?}", p.theirs.as_bytes());
    assert_eq!(p.dropped, 0, "a fresh session dropped nothing");
}

/// Once the session ends, the store holds the default: the screen does not keep showing the last state (H6).
#[test]
fn the_store_clears_when_the_session_ends() {
    let st = rec();
    let mut app = App::new(set(), alert());
    open_terminal(&mut app, &st, b"K1ABC-2");
    let mut peer = Peer::new(callsign(b"K1ABC-2"), callsign(b"N0CALL-1"));
    let mut now = 1000u32;
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(stored(&st).map(|p| p.state), Some(EngineState::Connected));
    Packet::default().key(&mut app, KeyEvent { key: Key::Exit, press: Press::Short }, &st);
    for _ in 0..80 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    let p = stored(&st).expect("the store still has a record");
    assert_eq!(p.state, EngineState::Disconnected, "a released session does not keep the last state");
    assert!(p.theirs.is_empty(), "no peer once the session is over");
}

/// Scrolling up through a transcript longer than the pane must draw once per new view and then stop: a held
/// key past the oldest line repaints nothing, and a forced full redraw leaves the same pixels behind.
#[test]
fn scrolling_past_the_oldest_line_stops_redrawing() {
    let st = rec();
    let mut app = App::new(set(), alert());
    open_terminal(&mut app, &st, b"K1ABC-2");
    let mut peer = Peer::new(callsign(b"K1ABC-2"), callsign(b"N0CALL-1"));
    let mut now = 1000u32;
    for _ in 0..20 {
        wire(&mut app, &st, &mut peer, &mut now);
    }
    assert_eq!(peer.session.state(), uaprs::conn::State::Connected, "up before the lines");
    // More lines than the pane shows, so there is an oldest line to reach.
    const LINES: u32 = 24;
    for i in 0..LINES {
        let mut line = [b'L', b'0', b'0', b'\r'];
        line[1] = b'0' + (i / 10) as u8;
        line[2] = b'0' + (i % 10) as u8;
        assert!(peer.session.send(&line, now).is_ok(), "the peer sends line {i}");
        let mut buf = [0u8; 128];
        while let Some(ev) = peer.session.poll() {
            if let Event::SendBytes(f) = ev {
                let n = f.write(&mut buf).expect("one I frame fits");
                app.packet_heard_frame(&buf[..n]);
            }
        }
        // Let the engine answer, so the peer's send window opens again.
        wire(&mut app, &st, &mut peer, &mut now);
    }
    let live = LiveAll::default();
    let dev = Device { clock_min: Some(14 * 60 + 32), gps: GpsState::Fix, battery_pct: 80, ..Default::default() };
    let mut fb = FrameBuffer::new();
    app.screen = Screen::Packet(Packet::default());
    app.render(&mut fb, &live, &dev, &st);
    let mut transcript = [0u8; SCROLL_BYTES];
    let n = app.packet_transcript(&mut transcript);
    let total = packet::lines(&transcript[..n]) as u32;
    assert!(total > 17, "the transcript must overflow the pane: {total} lines");
    // Each press up to the oldest draws once; every press after it draws nothing.
    fb.writes.fill(0);
    let mut drew = 0u32;
    let mut first_idle = None;
    for i in 0..64 {
        // Dispatch through the live view, so each press advances the stored scroll.
        app.screen.key(&mut app, KeyEvent { key: Key::Up, press: Press::Repeat }, &st);
        fb.writes.fill(0);
        app.render(&mut fb, &live, &dev, &st);
        if fb.writes.iter().any(|&w| w > 0) {
            drew += 1;
        } else if first_idle.is_none() {
            first_idle = Some(i);
        }
    }
    assert_eq!(drew, total - 1, "{} draws for {} lines: one per new view", drew, total);
    assert_eq!(first_idle, Some(total - 1), "the first silent press is the one past the oldest");
    // At the oldest line the screen is idle, and a forced full redraw matches the incremental pixels.
    fb.writes.fill(0);
    app.render(&mut fb, &live, &dev, &st);
    assert!(fb.writes.iter().all(|&w| w == 0), "the clamped scroll is idle");
    let mut fresh = FrameBuffer::new();
    app.redraw_all();
    app.render(&mut fresh, &live, &dev, &st);
    for y in 0..320 {
        for x in 0..240 {
            assert_eq!(fb.at(x, y), fresh.at(x, y), "stale pixel at {x},{y}");
        }
    }
}
