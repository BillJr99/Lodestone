//! SND-15 (0 8 8 6 to 0 8 8 9), the BK4829's voice filters: a row change tells the Radio task and
//! reads back its own value. The chip side is `crates/ferrite-radio`'s SND-15 tests.

use super::*;
use ferrite_core::msg::{AudioFilters, Device, RadioCmd};

/// Switch off one more row each turn and verify that earlier changes persist.
#[test]
fn snd_15_a_change_tells_the_radio() {
    let mut app = App::new(crate::tests::set(), crate::tests::alert());
    while app.pop_cmd().is_some() {}
    let off = |n: u8| AudioFilters { tx_hpf: n < 1, preemph: n < 2, rx_hpf: n < 3, deemph: n < 4, rx_gate: false };
    assert_eq!(app.set.audio_filters(), off(0), "four filters on, noise gate off");
    for n in 1..=4u8 {
        let row = [8, 8, 5 + n];
        assert!(crate::screens::groups::change(&mut app, &row, 1), "{row:?} changes");
        let mut cmds = Vec::new();
        while let Some(c) = app.pop_cmd() {
            cmds.push(c);
        }
        assert!(cmds.contains(&RadioCmd::AudioFilters(off(n))), "{row:?} tells the radio");
        let mut b = ferrite_ui::text::Buf::<24>::new();
        assert!(crate::screens::groups::wired(&app, &Device::default(), &row, &mut b).is_some(), "{row:?} wired");
        assert_eq!(b.as_bytes(), b"Off", "{row:?} reads Off");
    }
}

/// SND-16 (0 7 5 7): the receive noise gate defaults off, a row change tells the Radio task at once and reads
/// back its own value, and On is kept across a save and load while a record from before the audio byte reads off.
#[test]
fn snd_16_noise_gate_setting() {
    use crate::persist::{Persist, Sink, SliceSource};
    struct V(Vec<u8>);
    impl Sink for V {
        fn put(&mut self, b: &[u8]) {
            self.0.extend_from_slice(b);
        }
    }
    let mut app = App::new(crate::tests::set(), crate::tests::alert());
    while app.pop_cmd().is_some() {}
    assert!(!app.set.snd16_rx_gate, "off by default");
    assert!(!app.set.audio_filters().rx_gate, "off in the filters too");
    assert!(crate::screens::groups::change(&mut app, &[7, 5, 7], 1), "the row changes");
    let mut cmds = Vec::new();
    while let Some(c) = app.pop_cmd() {
        cmds.push(c);
    }
    assert!(cmds.contains(&RadioCmd::AudioFilters(AudioFilters { rx_gate: true, ..AudioFilters::STOCK })), "On told at once");
    let mut b = ferrite_ui::text::Buf::<24>::new();
    assert!(crate::screens::groups::wired(&app, &Device::default(), &[7, 5, 7], &mut b).is_some(), "wired");
    assert_eq!(b.as_bytes(), b"On", "reads On");
    assert!(crate::screens::groups::change(&mut app, &[7, 5, 7], 1), "and back");
    let mut b = ferrite_ui::text::Buf::<24>::new();
    crate::screens::groups::wired(&app, &Device::default(), &[7, 5, 7], &mut b);
    assert_eq!(b.as_bytes(), b"Off", "reads Off again");

    app.set.snd16_rx_gate = true;
    let mut v = V(Vec::new());
    app.set.save(&mut v);
    assert_eq!(v.0.len(), 443, "the audio byte, the M15 ppm byte and Dual scan");
    assert_eq!(v.0[v.0.len() - 3], 0x1F, "the gate's bit set");
    assert_eq!(v.0[v.0.len() - 2], 0, "the ppm byte");
    assert_eq!(v.0[v.0.len() - 1], 0, "Dual scan's byte is the record's last");
    let mut back = crate::settings::Settings::DEFAULT;
    back.load(&mut SliceSource(&v.0));
    assert!(back.snd16_rx_gate, "kept");
    let mut old = crate::settings::Settings::DEFAULT;
    old.load(&mut SliceSource(&v.0[..v.0.len() - 3]));
    assert_eq!(old.audio_filters(), AudioFilters { rx_gate: false, ..AudioFilters::STOCK }, "an older record: off");
}
