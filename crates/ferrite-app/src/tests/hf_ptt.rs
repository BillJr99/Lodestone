//! HF-23 (01680414): every PTT while HF mode is running keys the HF slot and stays in HF.
//! HF recent has no PTT of its own. It used to go home and key the active slot, which can be C.

use super::*;
use crate::aprs::APRS_SLOT;
use crate::screens::activity::Mode;
use crate::screens::hf::FM;
use crate::screens::nav::Dest;
use crate::screens::transmit::HF_SLOT;
use ferrite_core::freq::mhz;
use ferrite_core::keys::{PTT_A, PTT_ACTIVE, PTT_B};
use ferrite_core::txplan::Region;

fn ready() -> T {
    let mut t = T::new();
    t.app.radio.tx_built = true;
    t.app.set_region(Some(Region::Us), false);
    t.app.set_aprs_mode(true);
    t.app.active = APRS_SLOT;
    t.app.set.hf.freq = mhz(29) + 60_000;
    t.app.set.hf.mode = FM;
    t
}

fn ptt_keys_hf(t: &mut T, key: Key) {
    let s = store();
    t.cmds();
    t.app.key_down(key, t.t, &s);
    assert_eq!(t.app.radio.mode, Mode::Hf, "stays in HF: {:?}", t.app.screen());
    assert!(!matches!(t.app.screen(), Screen::Home | Screen::Compose(_)), "no home and no compose: {:?}", t.app.screen());
    assert_eq!(t.app.radio.keyed, Some(HF_SLOT), "{:?}", t.app.screen());
    let c = t.cmds();
    assert!(c.iter().any(|x| matches!(x, RadioCmd::Transmit { slot, on: true } if *slot == HF_SLOT)), "{c:?}");
    assert!(!c.iter().any(|x| matches!(x, RadioCmd::Transmit { slot, on: true } if *slot != HF_SLOT)), "{c:?}");
    t.app.key_up(key, t.t + 200, &s);
    t.t += 250;
    assert_eq!(t.app.radio.keyed, None, "key up unkeys");
    assert_eq!(t.app.radio.mode, Mode::Hf, "still in HF after key up");
}

/// PTT A, PTT B and the side PTT, on the HF screen and on HF recent over it.
#[test]
fn every_ptt_in_hf_keys_the_hf_slot() {
    let keys = [Key::Ptt(PTT_A), Key::Ptt(PTT_B), Key::Ptt(PTT_ACTIVE)];
    let mut t = ready();
    t.open(Dest::HfMode);
    assert_eq!(t.app.radio.mode, Mode::Hf);
    for key in keys {
        ptt_keys_hf(&mut t, key);
    }
    t.open(Dest::HfRecent);
    assert!(matches!(t.app.screen(), Screen::Recall(_)), "{:?}", t.app.screen());
    assert_eq!(t.app.radio.mode, Mode::Hf, "HF recent keeps HF mode");
    for key in keys {
        ptt_keys_hf(&mut t, key);
    }
}

/// HF mode with APRS on does not decode. go_home (reconcile_mode) may arm the decoder again.
#[test]
fn aprs_decode_off_in_hf() {
    let mut t = ready();
    t.open(Dest::HfMode);
    assert_eq!(t.app.radio.mode, Mode::Hf);
    assert!(t.app.aprs_on(), "APRS on");
    assert!(!t.app.aprs_decode_on());
}
