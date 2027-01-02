//! SSTV-5.6 (TX-24.2): PTT while a picture goes out. A Discord report (0.9.9): PTT pressed by mistake during a
//! send went home and keyed; the Radio task refused it (a transmission under way), the Transmit screen answered
//! with an unkey that cut the picture's carrier, and the SSTV screen opened again stayed on "Sending" with BACK dead.

use super::*;
use crate::screens::nav::Dest;
use crate::screens::transmit::{data_unkey, sstv_key, TxRefused};
use ferrite_core::sstv::TEST_CARD;
use ferrite_core::txplan::{Refusal, Region};

/// A radio that transmits, a callsign, the SSTV screen open and the test card going out on A as the UI task sends
/// it (keyed for data, the picture handed over).
fn sending() -> T {
    let mut t = T::new();
    t.app.radio.tx_built = true;
    t.app.set_region(Some(Region::Us), false);
    for &b in b"VE7GPL" {
        t.app.set.callsign.push(b);
    }
    t.open(Dest::Sstv);
    assert!(matches!(t.app.screen(), Screen::Sstv(_)));
    t.app.sstv_send(8, TEST_CARD);
    let send = t.app.sstv.send.expect("a picture to send");
    assert!(sstv_key(&mut t.app, 0, 0), "keyed for data");
    t.app.sstv.send = None;
    t.app.sstv_sending(&send);
    t.live.tx.keyed = true;
    t.wait(200);
    t.cmds();
    t
}

fn transmits(c: &[RadioCmd]) -> bool {
    c.iter().any(|c| matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TxCut { .. } | RadioCmd::TransmitData { on: false, .. }))
}

/// SSTV-5.6: on the SSTV screen PTT does nothing but say so: the screen stays, nothing keys or unkeys, and BACK
/// still stops the picture; once it has ended BACK leaves the screen.
#[test]
fn ptt_while_sending_leaves_the_picture_going() {
    let mut t = sending();
    t.press(Key::PTT, 300);
    assert!(matches!(t.app.screen(), Screen::Sstv(_)), "still on SSTV: {:?}", t.app.screen());
    assert_eq!(t.app.radio.keyed, None);
    let c = t.cmds();
    assert!(!transmits(&c), "PTT neither keys nor unkeys during a picture: {c:?}");
    assert!(t.app.toast.is_some_and(|x| x.head.as_bytes() == b"Sending SSTV"), "the toast says why");
    let (h, b) = (b"Sending SSTV", b"BACK stops it");
    assert!(ferrite_ui::widgets::toast_fits(h, b, false), "HOME-9: one line");
    // BACK stops it (the UI task's stop), and the picture's end frees the screen
    t.tap(Key::Exit);
    assert!(t.app.sstv.stop, "BACK still stops the picture");
    data_unkey(&mut t.app, 0);
    t.app.sstv_sent(false);
    t.live.tx.keyed = false;
    t.tap(Key::Exit);
    assert_eq!(t.app.screen(), Screen::Home, "BACK leaves once the picture has ended");
}

/// SSTV-5.6, TX-24.2: off the SSTV screen (any PTT path: KEY-7's from any screen, VOX, a remote key-up) a data
/// key-up under way refuses the key-up in the UI, before the Radio task hears of it, so nothing answers it with an
/// unkey that would cut the picture.
#[test]
fn ptt_during_a_data_key_up_is_refused_before_the_radio() {
    let mut t = sending();
    t.app.go_home();
    t.cmds();
    let s = store();
    t.app.key_down(Key::PTT, t.t, &s);
    assert_eq!(t.app.screen(), Screen::TxRefused(TxRefused { why: Refusal::InProgress, slot: 0 }));
    t.app.key_up(Key::PTT, t.t + 300, &s);
    t.wait(300);
    assert_eq!(t.app.radio.keyed, None);
    let c = t.cmds();
    assert!(!transmits(&c), "{c:?}");
    assert!(!c.iter().any(|x| matches!(x, RadioCmd::Beep { .. })), "no refusal beep while DAC1 plays the picture: {c:?}");
    // the picture's end: PTT keys again
    data_unkey(&mut t.app, 0);
    t.app.sstv_sent(true);
    t.live.tx.keyed = false;
    t.tap(Key::Exit);
    t.app.go_home();
    t.app.key_down(Key::PTT, t.t, &s);
    assert!(matches!(t.app.screen(), Screen::Transmit(_)), "{:?}", t.app.screen());
}

/// The SSTV screen open with a picture coming in: `lines` rows already in.
fn receiving(lines: u16) -> T {
    let mut t = T::new();
    t.app.radio.tx_built = true;
    t.app.set_region(Some(Region::Us), false);
    for &b in b"VE7GPL" {
        t.app.set.callsign.push(b);
    }
    t.open(Dest::Sstv);
    assert!(matches!(t.app.screen(), Screen::Sstv(_)));
    let st = store();
    let row = [0u16; ferrite_core::sstv::WIDTH];
    t.app.sstv_event(ferrite_core::sstv::Event::Start(8), &row, &st);
    for y in 0..lines {
        t.app.sstv_event(ferrite_core::sstv::Event::Line(y, 0), &row, &st);
    }
    assert_eq!(t.app.sstv.rx.as_ref().map(|r| r.lines), Some(lines));
    t
}

/// The firmware SSTV task's poll: the SSTV screen gone ends the receive (SSTV-1).
fn poll_sstv(t: &mut T) {
    let st = store();
    if t.app.sstv_screen_gone() {
        t.app.sstv_close(&st);
    }
}

/// A press the UI refuses while a picture comes in must not leave the SSTV screen or end the picture: the
/// decoder keeps filling it and the next line is still accepted (lode-ferrite-rest tx-exclusive review F1).
#[test]
fn a_refused_physical_ptt_keeps_the_sstv_screen_and_the_picture() {
    let mut t = receiving(50);
    let s = store();
    t.app.key_down(Key::PTT, t.t, &s);
    assert!(matches!(t.app.screen(), Screen::Sstv(_)), "the screen stays: {:?}", t.app.screen());
    poll_sstv(&mut t);
    assert_eq!(t.app.sstv.rx.as_ref().map(|r| r.lines), Some(50), "the picture survives the press");
    let row = [0u16; ferrite_core::sstv::WIDTH];
    t.app.sstv_event(ferrite_core::sstv::Event::Line(50, 0), &row, &s);
    assert_eq!(t.app.sstv.rx.as_ref().map(|r| r.lines), Some(51), "the next line is still accepted");
    assert_eq!(t.app.radio.keyed, None, "nothing keys");
    assert!(
        t.app.toast.is_some_and(|x| x.head.as_bytes() == b"SSTV receiving"),
        "a short toast says why"
    );
    while let Some(c) = t.app.pop_cmd() {
        assert!(!matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TxPlan { .. }), "{c:?}");
    }
}

/// The same for a synthesized PTT (VOX, a remote key): refused, and the picture carries on.
#[test]
fn a_refused_virtual_ptt_keeps_the_picture() {
    let mut t = receiving(50);
    let s = store();
    t.app.virtual_ptt = true;
    t.app.key_down(Key::PTT, t.t, &s);
    t.app.virtual_ptt = false;
    poll_sstv(&mut t);
    assert_eq!(t.app.sstv.rx.as_ref().map(|r| r.lines), Some(50), "the picture survives the press");
    let row = [0u16; ferrite_core::sstv::WIDTH];
    t.app.sstv_event(ferrite_core::sstv::Event::Line(50, 0), &row, &s);
    assert_eq!(t.app.sstv.rx.as_ref().map(|r| r.lines), Some(51), "the next line is still accepted");
    assert_eq!(t.app.radio.keyed, None, "nothing keys");
}

/// LINK-20.3: a remote key-up refused while a picture comes in still carries its reason, and the picture
/// carries on (the refusal no longer opens the refused screen over the SSTV screen).
#[test]
fn a_remote_ptt_is_refused_with_its_reason_and_the_picture_carries_on() {
    let mut t = receiving(50);
    t.app.set.remote_keys = true;
    let s = store();
    let err = t.app.remote_key(0, crate::remote::BY_CABLE, t.t, &s).unwrap_err();
    assert_eq!(crate::text::load(err).as_str(), "SSTV receiving", "the caller hears why");
    assert!(!t.app.remote_keyed(), "nothing keyed");
    poll_sstv(&mut t);
    assert!(matches!(t.app.screen(), Screen::Sstv(_)), "the screen stays: {:?}", t.app.screen());
    assert_eq!(t.app.sstv.rx.as_ref().map(|r| r.lines), Some(50), "the picture survives the key-up");
    let row = [0u16; ferrite_core::sstv::WIDTH];
    t.app.sstv_event(ferrite_core::sstv::Event::Line(50, 0), &row, &s);
    assert_eq!(t.app.sstv.rx.as_ref().map(|r| r.lines), Some(51), "the next line is still accepted");
}

/// TX-3: a real emergency outranks the picture. The prompt opens, and the firmware's poll then ends the
/// half-received picture (the screen is no longer the SSTV one).
#[test]
fn an_emergency_prompt_outranks_the_picture() {
    let mut t = receiving(50);
    t.app.set_region(Some(Region::Us), true); // Extend TX: 406 MHz is a distress frequency outside the ham bands
    let a = t.app.active as usize;
    t.app.slots[a].vfo = ferrite_core::freq::mhz(406); // a distress frequency
    t.app.slots[a].vfo_mode = true;
    let s = store();
    t.app.key_down(Key::PTT, t.t, &s);
    assert!(matches!(t.app.screen(), Screen::Emergency(_)), "the prompt opens: {:?}", t.app.screen());
    poll_sstv(&mut t);
    assert!(t.app.sstv.rx.is_none(), "the emergency outranks the half-received picture");
}

/// A physical PTT held past the end of a picture does not key when the picture ends; it keys on a fresh press
/// after the release.
#[test]
fn a_held_ptt_does_not_key_when_the_picture_ends() {
    let mut t = receiving(50);
    let s = store();
    t.app.key_down(Key::PTT, t.t, &s);
    let row = [0u16; ferrite_core::sstv::WIDTH];
    t.app.sstv_event(ferrite_core::sstv::Event::End(true), &row, &s);
    assert_eq!(t.app.radio.keyed, None, "nothing keys when the picture ends");
    assert!(t.app.sstv.rx.is_none(), "the picture is over");
    t.app.key_up(Key::PTT, t.t + 300, &s);
    assert_eq!(t.app.radio.keyed, None, "release keys nothing");
    t.app.key_down(Key::PTT, t.t + 400, &s);
    assert!(matches!(t.app.screen(), Screen::Transmit(_)), "a fresh press keys: {:?}", t.app.screen());
}

/// HOME-15.4 (80bae8f8): a picture never goes out on a slot turned off.
#[test]
fn a_picture_never_sends_on_a_slot_turned_off() {
    let mut t = T::new();
    t.app.radio.tx_built = true;
    t.app.set_region(Some(Region::Us), false);
    for &b in b"VE7GPL" {
        t.app.set.callsign.push(b);
    }
    t.open(Dest::Sstv);
    t.cmds();
    t.app.off = 0b010; // B off
    assert!(!sstv_key(&mut t.app, 1, 0), "HOME-15.4: never key an off slot");
    let c = t.cmds();
    assert!(!c.iter().any(|x| matches!(x, RadioCmd::TransmitData { .. })), "{c:?}");
}
