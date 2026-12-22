//! M2: simulated PTT and power cycling around an unaccepted and an accepted B recall.

mod common;

use common::Radio;
use ferrite_app::chan::{Channel, ChanWrite, FLAG_IMPORTED, NO_ZONE};
use ferrite_app::slot::{DEFAULT_CFG, SlotCfg};
use ferrite_core::keys::{Key, PTT_B};
use ferrite_core::msg::{Param, RadioCmd};
use ferrite_core::txplan::Region;
use ferrite_sim::simcore::Event;

const B: u8 = 1;
const ORIGINAL: u32 = 14_652_000;
const HIT: u32 = 14_688_000;

fn open_preview(r: &mut Radio) {
    r.sim.radio_mut().quiet = true;
    r.sim.app_mut().set_watch(0);
    while r.sim.app().active() != B {
        r.press(Key::Slot);
    }
    r.sim.app_mut().set_vfo(B, HIT);
    r.wait(300);
    r.sim.radio_mut().carrier_on = 1 << B;
    r.wait(300);
    let heard = &r.sim.radio().live.slots[B as usize];
    assert_eq!(heard.freq, HIT);
    assert!(heard.squelch_open && heard.carrier, "B must hear the candidate carrier");
    r.sim.radio_mut().carrier_on = 0;
    r.wait(300);
    r.sim.app_mut().set_vfo(B, ORIGINAL);
    r.wait(300);
    r.menu("0 1 6 6").expect_screen("B Tracking");
    r.press(Key::Menu).expect_text("Candidate TX");
    assert_eq!(r.sim.app().slot(B).freq(), HIT);
    assert!(r.take_cmds().contains(&RadioCmd::SlotParam { slot: B, param: Param::RxOnly, value: 1 }));
}

fn power_cycle(r: &mut Radio) {
    r.event(Event::PowerSwitch).wait(1600).expect_screen("Off");
    r.event(Event::PowerSwitch).wait(3000).expect_screen("Home");
}

fn assert_ptt_b(r: &mut Radio, expected_keyed: bool) {
    let ptt = Key::Ptt(PTT_B);
    r.take_cmds();
    r.down(ptt).wait(200);
    assert_eq!(r.sim.radio().live.tx.keyed, expected_keyed, "B key-up screen: {}", r.screen());
    if expected_keyed {
        assert_eq!(r.sim.radio().live.tx.slot, B);
    }
    assert_eq!(r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { slot: B, on: true })), expected_keyed);
    r.up(ptt);
    assert!(!r.sim.radio().live.tx.keyed);
}

#[test]
fn b_preview_is_receive_only_and_only_the_accepted_tune_survives_restart() {
    let mut r = Radio::new();
    r.sim.app_mut().set_region(Some(Region::Us), false);
    r.sim.app_mut().set_vfo(B, ORIGINAL);
    r.sim.app_mut().set_vfo_cfg(B, DEFAULT_CFG);
    assert!(r.sim.store().apply(ChanWrite::Put {
        ch: Channel {
            num: 310,
            zone: NO_ZONE,
            rx: HIT,
            name: [0; 16],
            cfg: SlotCfg { offset: -60_000, tx_tone: 885, ..DEFAULT_CFG },
            flags: FLAG_IMPORTED,
            tones: 0,
        },
        from: None,
    }));

    open_preview(&mut r);
    assert_ptt_b(&mut r, false);
    power_cycle(&mut r);
    assert_eq!(r.sim.app().slot(B).freq(), ORIGINAL);
    assert_eq!(r.sim.app().slot(B).cfg(), &DEFAULT_CFG);
    assert_ptt_b(&mut r, true);

    open_preview(&mut r);
    r.press(Key::Menu);
    assert_eq!(r.sim.app().slot(B).cfg().offset, -60_000);
    assert_eq!(r.sim.app().slot(B).cfg().tx_tone, 885);
    assert_ptt_b(&mut r, true);
    power_cycle(&mut r);
    assert_eq!(r.sim.app().slot(B).freq(), HIT);
    assert_eq!(r.sim.app().slot(B).cfg().offset, -60_000);
    assert_eq!(r.sim.app().slot(B).cfg().tx_tone, 885);
    assert_ptt_b(&mut r, true);
}
