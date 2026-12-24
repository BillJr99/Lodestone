//! M16: a data transmission from the terminal, for the satellite gateway's scheduler and a phone app that
//! already talks the link's commands. `tx A|on` keys an APRS/KISS frame or an SSTV picture; `tx off` ends it.
//!
//! The command is the terminal's own line command (TERM-12), so it lives beside `key` and `knob`: it reaches
//! [`crate::screens::transmit`] through the same checks as the firmware tasks do, and a refusal is a refusal,
//! not a second set of rules.

use super::*;
use ferrite_core::msg::RadioCmd;
use ferrite_core::txplan::Region;

/// One line through the command runner: its answer, or the refusal's text.
fn tx<S: ChannelStore + Apply>(r: &mut Rig<S>, line: &str) -> Result<String, String> {
    let out = cmd::run(&mut r.app, &r.store, &r.dev, line.as_bytes(), false);
    while let Some(w) = r.app.pop_write() {
        r.store.apply(w);
    }
    match out {
        Ok(cmd::Done::Said(m)) => Ok(String::from_utf8_lossy(m.as_bytes()).into_owned()),
        Ok(cmd::Done::Nothing) => Ok(String::new()),
        Ok(_) => Ok("<more>".into()),
        Err(m) => Err(String::from_utf8_lossy(m.as_bytes()).into_owned()),
    }
}

/// A transmitting radio with a callsign, so a key-up gets past the automatic-transmission checks.
fn able() -> Rig<Sample> {
    let mut r = Rig::main();
    r.app.radio.tx_built = true;
    r.app.set_region(Some(Region::Us), false);
    for &b in b"VE7XYZ" {
        r.app.set.callsign.push(b);
    }
    while r.app.pop_cmd().is_some() {}
    r
}

/// M16: `tx A` keys a data transmission on the active slot, exactly as the APRS task's frame does: the plan goes
/// first, then the key-up.
#[test]
fn tx_keys_a_data_transmission_on_the_active_slot() {
    let mut r = able();
    assert_eq!(tx(&mut r, "tx A").unwrap(), "Keyed A");
    let c: Vec<RadioCmd> = core::iter::from_fn(|| r.app.pop_cmd()).collect();
    assert!(c.iter().any(|c| matches!(c, RadioCmd::TxPlan { .. })), "the plan goes first: {c:?}");
    assert!(c.contains(&RadioCmd::TransmitData { slot: 0, power: 0, on: true }), "{c:?}");
    assert!(r.app.radio.data_keyed, "the UI marks the data key-up, as the APRS task's does");
}

/// M16: `tx on` is the same key-up without naming a slot, and `tx off` ends it.
#[test]
fn tx_on_and_off() {
    let mut r = able();
    assert_eq!(tx(&mut r, "tx on").unwrap(), "Keyed A");
    assert!(r.app.radio.data_keyed);
    while r.app.pop_cmd().is_some() {}
    assert_eq!(tx(&mut r, "tx off").unwrap(), "Ended");
    assert!(!r.app.radio.data_keyed, "the data key-up ended");
    let c: Vec<RadioCmd> = core::iter::from_fn(|| r.app.pop_cmd()).collect();
    assert!(c.contains(&RadioCmd::TransmitData { slot: 0, power: 0, on: false }), "{c:?}");
}

/// M16: an unknown word is refused with what the command takes, not silently ignored.
#[test]
fn tx_refuses_an_unknown_word() {
    let mut r = able();
    assert!(tx(&mut r, "tx frob").unwrap_err().contains("tx"));
    assert!(tx(&mut r, "tx A extra").unwrap_err().contains("tx"), "one word only");
    assert!(tx(&mut r, "tx").unwrap_err().contains("tx"));
}

/// M16: nothing keys while a slot is off, the same refusal PTT gets (HOME-15.4).
#[test]
fn tx_refuses_while_the_slot_is_off() {
    let mut r = able();
    r.app.off = 1;
    assert!(tx(&mut r, "tx A").unwrap_err().contains("off"), "{}", tx(&mut r, "tx A").unwrap_err());
    assert!(!r.app.radio.data_keyed);
}

/// M16: nothing keys while another transmission runs (TX-24.2), and the PIN keeps it off (PIN-11).
#[test]
fn tx_waits_for_another_transmission_and_the_pin() {
    let mut r = able();
    r.app.radio.keyed = Some(0);
    assert!(tx(&mut r, "tx A").is_err(), "a voice transmission holds the transmitter");
    r.app.radio.keyed = None;
    (r.app.set.pin, r.app.set.pin_len, r.app.set.pin_mode) = (1234, 4, 1);
    r.app.power_on(true);
    assert!(r.app.pin_locked());
    assert!(tx(&mut r, "tx A").is_err(), "nothing sends while the power-on PIN is up");
    assert!(!r.app.radio.data_keyed);
}

/// M16: a receive-only build cannot transmit, and says which build it has (TX-20).
#[test]
fn tx_refuses_on_a_receive_only_build() {
    let mut r = able();
    r.app.radio.tx_built = false;
    assert!(tx(&mut r, "tx A").unwrap_err().contains("receive-only"), "{}", tx(&mut r, "tx A").unwrap_err());
}
