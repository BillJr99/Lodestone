//! SND-15 (0 8 8 6 to 0 8 8 9), the BK4829's voice filters: a row change tells the Radio task and
//! reads back its own value. The chip side is `crates/ferrite-radio`'s SND-15 tests.

use super::*;
use ferrite_core::msg::{AudioFilters, Device, RadioCmd};

/// Switch off one more row each turn and verify that earlier changes persist.
#[test]
fn snd_15_a_change_tells_the_radio() {
    let mut app = App::new(crate::tests::set(), crate::tests::alert());
    while app.pop_cmd().is_some() {}
    assert_eq!(app.set.audio_filters(), AudioFilters::STOCK, "on by default");
    let off = |n: u8| AudioFilters { tx_hpf: n < 1, preemph: n < 2, rx_hpf: n < 3, deemph: n < 4 };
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
