//! M5 slice 3, C3f: the connected packet session in the simulator. The key, sweep and monkey harnesses open Packet
//! only as a disconnected screen (`sim/tests/keymap.rs` records `Not connected` for every digit); this test drives
//! the same loopback the App's own tests drive (`crates/ferrite-app/src/tests/packet_app.rs`): the terminal's frame
//! out to a peer `Session`, the peer's answer back in as heard. It checks the dial, the connected header, a shortcut
//! line out and an incoming line drawn, so the screen's connected path is exercised where a person uses it.

mod common;

use common::Radio;
use ferrite_app::aprs_live::uaprs::ax25::Address;
use ferrite_app::aprs_live::uaprs::conn::{Event, Session, State};
use ferrite_core::keys::Key;

/// A peer callsign from text, as the target editor stores it.
fn addr(call: &str) -> Address {
    Address::from_text(call.as_bytes()).expect("a valid callsign")
}

/// One loopback turn: the terminal's offered frame goes to the peer, then the peer's frames come back as heard and
/// its data is appended to `heard`. The radio's own tick (in `wait`) polls the engine first, as the UI task does.
fn turn(r: &mut Radio, peer: &mut Session, heard: &mut Vec<u8>) {
    r.wait(100);
    if let Some((frame, len)) = r.sim.app_mut().packet_take() {
        r.sim.app_mut().packet_taken();
        peer.feed(&frame[..len], r.t);
    }
    peer.tick(r.t);
    while let Some(ev) = peer.poll() {
        match ev {
            Event::SendBytes(f) => {
                let mut buf = [0u8; 128];
                let n = f.write(&mut buf).expect("a frame writes");
                r.sim.app_mut().packet_heard_frame(&buf[..n]);
            }
            Event::Data(d) => heard.extend_from_slice(d),
            Event::Connected | Event::Reset { .. } | Event::Disconnected(_) => {}
        }
    }
}

/// The terminal's connected path: OK opens the peer editor, `#` switches to digits, `123` is a valid peer, OK dials
/// it, the peer answers, the header reads `Connected`, digit 1 sends the `L` shortcut with a CR, and a line the peer
/// sends comes back and is drawn below the header.
#[test]
fn packet_connects_sends_and_draws_an_incoming_line() {
    let mut r = Radio::new();
    r.sim.jump(73); // nav::ALL's last entry, C3f Packet
    r.wait(300);
    r.expect_screen("Packet terminal").expect_text("Not connected");
    r.press(Key::Menu); // OK: the peer editor
    r.expect_screen("Text entry");
    r.press(Key::Hash); // caps to digits, so the keys type the peer's callsign
    r.type_("123");
    r.press(Key::Menu); // OK: dial it
    r.expect_screen("Packet terminal").expect_text("Try 1/6");
    let mut peer = Session::new(addr("123"), Address::from_text(r.sim.app().callsign()).expect("sample callsign"));
    let mut heard = Vec::new();
    for _ in 0..20 {
        turn(&mut r, &mut peer, &mut heard);
        if peer.state() == State::Connected {
            break;
        }
    }
    assert_eq!(peer.state(), State::Connected, "the peer answered the dial");
    r.wait(100);
    r.expect_text("Connected");
    r.press(Key::Digit(1)); // the L shortcut
    turn(&mut r, &mut peer, &mut heard);
    assert!(heard.starts_with(b"L\r"), "the shortcut goes out with a CR: {heard:?}");
    peer.send(b"hi\r", r.t).expect("the peer is connected");
    turn(&mut r, &mut peer, &mut heard);
    r.wait(100);
    r.expect_text("hi");
}
