//! TX-L1: a key-up the Radio task takes late (it waited behind the SSB patch's load) is made only when it is still
//! wanted, whoever asked for it.

use super::*;
use crate::screens::transmit::{data_unkey, sstv_key};
use ferrite_core::cmdq::Unkeys;

/// The Radio task at last takes what waits: the key-ups it makes.
fn taken(t: &mut T, u: &mut Unkeys) -> usize {
    let mut made = 0;
    while let Some(c) = t.app.pop_cmd() {
        u.take(&c);
        made += usize::from(matches!(c, RadioCmd::Transmit { on: true, .. } | RadioCmd::TransmitData { on: true, .. }) && !u.over(t.app.unkeys_asked()));
    }
    made
}

fn ready() -> T {
    let mut t = T::new();
    t.app.radio.tx_built = true;
    t.app.set_region(Some(ferrite_core::txplan::Region::Us), false);
    t
}

#[test]
fn tx_l1_ptt() {
    let (mut t, mut u) = (ready(), Unkeys::default());
    t.press(Key::PTT, 300);
    assert_eq!(taken(&mut t, &mut u), 0, "let go before the Radio task came to it");
    let s = store();
    t.app.key_down(Key::PTT, t.t, &s);
    t.wait(2000);
    assert_eq!(taken(&mut t, &mut u), 1, "still held: keyed, late");
    t.app.key_up(Key::PTT, t.t, &s);
    assert_eq!(taken(&mut t, &mut u), 0);
    t.app.key_down(Key::PTT, t.t, &s);
    assert_eq!(taken(&mut t, &mut u), 1, "the next press keys at once");
}

#[test]
fn tx_l1_vox() {
    let (mut t, mut u) = (ready(), Unkeys::default());
    crate::screens::groups::change(&mut t.app, &[8, 2, 1], 1);
    for (late, made) in [(false, 1), (true, 0), (false, 1)] {
        t.live.tx.voice = true;
        t.wait(200);
        if !late {
            assert_eq!(taken(&mut t, &mut u), made, "no PTT is pressed, and speech still keys");
        }
        t.live.tx.voice = false;
        t.wait(200);
        assert_eq!(taken(&mut t, &mut u), 0);
    }
}

#[test]
fn tx_l1_data() {
    let (mut t, mut u) = (ready(), Unkeys::default());
    for &b in b"VE7GPL" {
        t.app.set.callsign.push(b);
    }
    for late in [false, true, false] {
        assert!(sstv_key(&mut t.app, 0, 0));
        if !late {
            assert_eq!(taken(&mut t, &mut u), 1, "a data key-up has no PTT, and is made");
        }
        data_unkey(&mut t.app, 0);
        assert_eq!(taken(&mut t, &mut u), 0);
    }
}

/// TX-L1, publisher coupling: every push hands the post-push unkey count (drops and u8 wrap settled in
/// the ring first) to the firmware hook, through key and release, drops and wrap included. Only this test
/// sets the hook, so its static recorder sees no other pushes.
#[test]
fn tx_l1_publish_counts_every_push() {
    use std::sync::Mutex;
    use std::vec::Vec;
    static PUBLISHED: Mutex<Vec<u8>> = Mutex::new(Vec::new());
    fn record(n: u8) {
        PUBLISHED.lock().unwrap().push(n);
    }
    fn published() -> Vec<u8> {
        core::mem::take(PUBLISHED.lock().unwrap().as_mut())
    }

    let off = |slot| RadioCmd::Transmit { slot, on: false };
    // A key publishes the unchanged count; its release publishes one more; any other push republishes as is.
    let mut t = ready();
    t.app.set_unkeys_publisher(record);
    t.app.out.push(RadioCmd::Transmit { slot: 0, on: true });
    t.app.out.push(off(0));
    t.app.out.push(RadioCmd::Activity);
    assert_eq!(published(), [0, 1, 1]);
    assert_eq!(t.app.unkeys_asked(), 1);
    // A full ring of unkeys drops the oldest one: the count settles in the ring first, so the last two
    // publishes agree.
    let mut t = ready();
    t.app.set_unkeys_publisher(record);
    for _ in 0..32 {
        t.app.out.push(off(0));
    }
    t.app.out.push(off(0));
    let got = published();
    assert_eq!(got.len(), 33, "a publish per push");
    assert_eq!(got[got.len() - 2..], [32, 32], "the drop settled before the publish");
    assert_eq!(t.app.unkeys_asked(), 32);
    // Wrap: the count keeps going past 255, one per push, the queue drained as it goes.
    let mut t = ready();
    t.app.set_unkeys_publisher(record);
    for _ in 0..300 {
        t.app.out.push(off(0));
        t.app.pop_cmd();
    }
    let got = published();
    assert_eq!(got.len(), 300, "a publish per push");
    assert_eq!(got[254], 255);
    assert_eq!(got[255], 0, "the count wraps");
    assert_eq!(got[299], 44);
    assert_eq!(t.app.unkeys_asked(), 44);
}
