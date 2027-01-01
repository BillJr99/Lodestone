//! UPD-21 – UPD-23 (decision 335): the simulator with no SPI parts (`--no-parts`), as a radio whose update file's
//! parts weren't written: every user of a part falls back. A menu note is left out, the self-test says the parts
//! are missing, the terminal is the plain command line (TERM-47) and refusals say the text pack is missing, and the
//! boot screen shows the wordmark as text; a transmit refusal shows its number (TX-20). One test: the parts are the
//! process's.

mod common;

use common::Radio;
use ferrite_ui::fb::FrameBuffer;

/// UPD-21, UPD-22, UPD-23: no parts, every fallback.
#[test]
fn no_parts_every_fallback() {
    assert_eq!(ferrite_sim::parts::none(), 0);
    assert!(!ferrite_ui::logo::present() && !ferrite_app::text::present());
    assert!(!ferrite_ui::names::present());
    // Without its part predictive text offers no words; the short forms and quick messages stay (decision 345).
    assert!(!ferrite_app::words::present() && ferrite_app::words::count(b"43") == 0);
    assert!(!ferrite_app::words::quick(0).is_empty() && ferrite_app::words::short(b"thanks").is_some());
    // UPD-22: setup on blank flash and an ordinary power-on both schedule the notice.
    expect_pack_notice_once(&mut Radio::blank());
    let mut r = Radio::new();
    expect_pack_notice_once(&mut r);
    // A toast whose body is in the pack: its head alone.
    r.menu("0 1").type_("9").expect_text("No item").expect_no_text("with that number");
    // PIN-3, UPD-22: a PIN error body stays in MCU flash, so it shows whole without the pack.
    r.home().run("menu 0 9 3 1; press OK").expect_text("4 to 6 digits");
    // Remote keys stay off. Use the local menu to cycle Off, Tracker, On, KISS and back to Off. KISS on Bluetooth
    // with Bluetooth off waits, and the body is in MCU flash, so it shows whole without the pack (KISS-6.3).
    r.run("menu 0 5 3; press OK; press OK; press OK").expect_text("KISS").expect_text("Bluetooth is off: 0 9 2 1");
    r.run("press OK");
    r.expect_text("KISS off").expect_no_text("slot C restored");
    r.menu("0 1").expect_text("Watch").expect_no_text("Which slots are heard besides the active one.");
    // The self-test (# then ▶▶): its note says the text pack is missing, and its "SPI parts" row counts 0.
    r.home();
    r.press(ferrite_core::keys::Key::Hash);
    r.press(ferrite_core::keys::Key::Right);
    r.press(ferrite_core::keys::Key::Right);
    r.expect_text("0 of 4").expect_text("Text pack missing");
    // TX-20, UPD-22 (ferrite#470): a transmit refusal without its text says its number; the fix still shows.
    r.home().run("type 1215; press OK; wait 300ms; down PTT; wait 300ms");
    r.expect_screen("Transmit refused").expect_text("TX refused (code 12)").expect_text("Mode");
    r.run("up PTT; press BACK; wait 200ms");
    // The terminal: the plain command line, `help` saying the pack is missing, a refusal's fallback.
    r.sim.term_feed(b"\r");
    r.wait(400);
    let s = String::from_utf8_lossy(&r.sim.term_take()).to_string();
    assert!(s.contains("Lodestone terminal") && s.contains("type a command") && s.ends_with("> "), "{s:?}");
    r.sim.term_feed(b"help\r");
    r.wait(400);
    let s = String::from_utf8_lossy(&r.sim.term_take()).to_string();
    assert!(s.contains("the text pack is missing"), "{s:?}");
    r.sim.term_feed(b"ch\r");
    r.wait(400);
    let s = String::from_utf8_lossy(&r.sim.term_take()).to_string();
    assert!(s.contains("text pack is missing"), "{s:?}");
    // LINK-5, UPD-22 (ferrite#470): a link refusal whose sentence is in the pack says the pack is missing instead.
    link_refusal_without_pack(&mut r);
    r.sim.term_feed(b"get 0 7 1\r");
    r.wait(400);
    let s = String::from_utf8_lossy(&r.sim.term_take()).to_string();
    assert!(s.contains("0 7 1 Theme"), "commands still answer: {s:?}");
    // The boot screen: the wordmark as text, which needs no part. The animated mark is gone.
    let checks = [ferrite_ui::boot::Check { label: "MCU", value: "", state: ferrite_ui::boot::State::Ok }];
    let info = ferrite_ui::boot::BootInfo { version: "v0", callsign: None, line: None, owner: None, checks: &checks, note: None };
    let mut fb = FrameBuffer::new();
    ferrite_ui::boot::draw(&mut fb, &info);
    let bg = fb.at(2, 40);
    assert!((64..176).all(|x| (28..140).all(|y| fb.at(x, y) == bg)), "no mark in code or otherwise");
    assert!((60..180).any(|x| (150..190).any(|y| fb.at(x, y) != bg)), "the wordmark");

    // A boot reset schedules a fresh notice. Leave the reset unconfirmed.
    r.sim.app_mut().power_on_reset();
    r.wait(common::FRAME);
    expect_pack_notice_once(&mut r);
}

fn expect_pack_notice_once(r: &mut Radio) {
    r.expect_text("No text pack").expect_text("reinstall the .ffw");
    r.wait(3500).expect_no_text("No text pack").expect_no_text("reinstall the .ffw");
}

/// A channel written over the link with a name that isn't ASCII: `Invalid`, and the terminal's missing-pack line
/// as the reason (its own sentence is in the pack).
fn link_refusal_without_pack(r: &mut Radio) {
    use ferrite_core::link::{self as wire, msg, what, MAX_WIRE, PROTOCOL};
    let ask = |r: &mut Radio, ty: u8, seq: u8, payload: &[u8]| {
        let mut w = [0u8; MAX_WIRE];
        let n = wire::build(ty, seq, payload, &mut w).unwrap();
        let mut bytes = vec![0u8];
        bytes.extend_from_slice(&w[..n]);
        r.sim.term_feed(&bytes);
        let mut out = Vec::new();
        for _ in 0..50 {
            r.wait(20);
            out.extend(r.sim.term_take());
            if out.contains(&0) {
                break;
            }
        }
        let end = out.iter().position(|&b| b == 0).expect("an answer");
        wire::parse(&mut out[..end]).expect("a good frame").payload.to_vec()
    };
    let a = ask(r, msg::HELLO, 1, &[PROTOCOL, 0, 0, 0, 0, 0, 0, 0, 0]);
    assert_eq!(&a[..2], &[0, PROTOCOL]);
    let rd = ask(r, msg::READ_MANY, 2, &[what::CHANNEL, 0, 0, 1, 0]);
    let total = rd[5] as usize;
    let mut rec = rd[6..6 + total].to_vec();
    rec[8] = 0xC3; // not ASCII
    let mut p = vec![what::CHANNEL, 0, 0, total as u8];
    p.extend_from_slice(&rec);
    let a = ask(r, msg::WRITE_MANY, 3, &p);
    let s = String::from_utf8_lossy(&a).to_string();
    assert!(s.contains("text pack is missing"), "{s:?}");

    // A satellite record whose status byte is not one of the three: the decoder's own reason
    // is a pack text too, so without the pack it also says the pack is missing.
    let sat = vec![9u8; ferrite_core::sat::wire::REC_LEN];
    let mut p = vec![what::SAT, 1, 0, sat.len() as u8];
    p.extend_from_slice(&sat);
    let a = ask(r, msg::WRITE_MANY, 4, &p);
    let s = String::from_utf8_lossy(&a).to_string();
    assert!(s.contains("text pack is missing"), "sat: {s:?}");

    // The issue's channel record (valid except its tone word), with power moved out of range:
    // out_of_range keeps its own short line, so without the pack it still shows.
    let ex = [221u8, 4, 0, 0, 96, 146, 223, 0, 82, 38, 60, 61, 67, 36, 114, 69, 43, 0, 0, 0, 0, 0, 0, 0,
              6, 0, 1, 0, 89, 128, 32, 161, 7, 0, 3, 6, 7, 2, 0, 232, 115];
    let mut p = vec![what::CHANNEL];
    p.extend_from_slice(&300u16.to_le_bytes());
    p.push(ex.len() as u8);
    p.extend_from_slice(&ex);
    let a = ask(r, msg::WRITE_MANY, 5, &p);
    let s = String::from_utf8_lossy(&a).to_string();
    assert!(s.contains("power: 0 to 2"), "channel power: {s:?}");

    // The same record with an RX frequency no channel holds: term::cmd::check keeps its own short
    // line too, so without the pack it still shows.
    let mut rxbad = ex;
    // 100 kHz: below every band, so the RX-range check is the one that answers.
    rxbad[4..8].copy_from_slice(&10_000u32.to_le_bytes());
    // Clear what out_of_range checks first: the tone words, the transmit
    // offset, the power level (record byte 34) and the busy lockout.
    rxbad[26..30].fill(0);
    rxbad[34] = 0;
    rxbad[37] = 0;
    let mut p = vec![what::CHANNEL];
    p.extend_from_slice(&300u16.to_le_bytes());
    p.push(rxbad.len() as u8);
    p.extend_from_slice(&rxbad);
    let a = ask(r, msg::WRITE_MANY, 6, &p);
    let s = String::from_utf8_lossy(&a).to_string();
    assert!(s.contains("rx: 0.15-64 MHz"), "channel rx: {s:?}");

    r.wait(11_000); // the link's hold: Enter is the terminal's again
}
