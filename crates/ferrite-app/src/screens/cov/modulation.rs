//! Context-aware Modulation picker tests (VFO slot editor and HF mode).

use super::*;
use crate::screens::hf::{self, Hf};
use crate::screens::modulation::Modulation;
use crate::slot::{MODES, NAM, WFM};
use ferrite_core::freq::mhz;
use ferrite_core::msg::{ModeLive, Param};
use ferrite_ui::widgets::hint_width;

fn check_bar_and_hints(t: &mut T) {
    let mut b = ferrite_ui::text::Buf::<10>::new();
    t.app.screen().title(&t.app, &mut b);
    let title = core::str::from_utf8(b.as_bytes()).unwrap_or("");
    assert!(b.as_bytes().len() <= 8, "status title {title:?} over 8 chars");
    let h = t.app.screen().hints(&t.app);
    assert!(hint_width(&mut t.fb, h.as_slice()) <= 224, "hint bar overflows");
}

fn hf_live(t: &mut T, loading: u8) {
    let f = t.app.set.hf.freq;
    t.live.mode = ModeLive::Hf { freq: f, rssi: -80, snr: 12, si4732: true, loading };
}

fn open_hf(patch: bool, freq: u32) -> T {
    let mut t = T::ready();
    t.dev.selftest.ssb_patch = patch;
    t.app.set.hf.freq = freq;
    t.app.set.hf.mode = hf::AM;
    t.draw();
    hf_live(&mut t, 255);
    t.open(Dest::HfMode);
    t.wait(100);
    assert_eq!(t.name(), "HF mode");
    t
}

/// VFO slot editor OK on Mode opens the Modulation picker, confirms AM while keeping frequency and channel
/// metadata intact, and leaves the direct grid knob and channel editor workflow untouched.
#[test]
fn modulation_vfo_picker_confirms_am_and_preserves_legacy_paths() {
    let mut t = T::ready();
    t.tune(mhz(146) + 52_000);
    t.app.slots[0].cfg.mode = 1; // NFM
    t.app.slots[0].cfg.narrow = true;
    t.app.slots[0].cfg.squelch = 6;
    let freq_before = t.app.slot(0).freq();
    let ch_before = t.app.slot(0).ch;

    t.hold(Key::Slot);
    assert_eq!(t.name(), "Edit");
    t.cmds();
    t.tap(Key::Menu); // cell 0 is Mode
    assert!(matches!(t.screen(), Screen::Modulation(Modulation { slot: 0, row: 1 })));
    check_bar_and_hints(&mut t);
    t.shows("Modulation");
    t.shows("Now NFM");
    t.reads("modulation ctx=slot slot=A active=\"NFM\"");
    assert!(
        !t.cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TxPlan { .. } | RadioCmd::SlotParam { param: Param::Mode, .. })),
        "opening the picker never changes mode or emits key-up"
    );

    t.tap(Key::Down); // row 2 = AM
    t.shows("Now NFM"); // indicator never tracks cursor
    assert_eq!(t.app.slot(0).cfg().mode, 1);

    t.tap(Key::Menu); // OK confirms AM and returns to Edit
    assert_eq!(t.name(), "Edit");
    assert_eq!(t.app.slot(0).cfg().mode, 2, "AM confirmed");
    assert_eq!(t.app.slot(0).freq(), freq_before);
    assert_eq!(t.app.slot(0).ch, ch_before);
    assert_eq!(t.app.slot(0).cfg().squelch, 6);
    let cmds = t.cmds();
    assert!(cmds.iter().any(|c| matches!(c, RadioCmd::SlotParam { slot: 0, param: Param::Mode, value: 2 })));
    assert!(!cmds.iter().any(|c| matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TxPlan { .. })));

    // Direct grid knob still steps modes live on Edit.
    t.knob(1);
    assert_eq!(t.app.slot(0).cfg().mode, NAM);
    t.knob(1);
    assert_eq!(t.app.slot(0).cfg().mode, WFM);

    // Home mode chip displays the active mode; stored channel editor still opens Value editor.
    t.tap(Key::Exit);
    assert_eq!(t.name(), "Home");
    t.shows("WFM");
    t.tap(Key::VfoMem); // channel mode
    assert!(t.app.slot(0).on_channel());
    t.hold(Key::Slot);
    assert_eq!(t.name(), "Channel editor");
    t.tap(Key::Down);
    t.tap(Key::Down);
    t.tap(Key::Down); // GRID0 = Mode
    t.tap(Key::Menu);
    assert_eq!(t.name(), "Value editor");
}

/// VFO picker lists USB/LSB/CW as disabled (`HF only`), refuses confirmation without retuning or changing mode,
/// and BACK cancels cleanly without modifying the active mode.
#[test]
fn modulation_vfo_refuses_hf_only_and_back_keeps_mode() {
    let mut t = T::ready();
    t.tune(mhz(146) + 52_000);
    t.app.slots[0].cfg.mode = 0; // FM
    let freq_before = t.app.slot(0).freq();
    t.hold(Key::Slot);
    t.tap(Key::Menu);
    t.cmds();

    for (digit, name) in [(6u8, "USB"), (7, "LSB"), (8, "CW")] {
        t.tap(Key::Digit(digit));
        t.shows("HF only");
        t.shows("Now FM");
        t.tap(Key::Menu);
        assert!(matches!(t.screen(), Screen::Modulation(_)), "{name} stays in picker");
        assert_eq!(t.app.slot(0).cfg().mode, 0);
        assert_eq!(t.app.slot(0).freq(), freq_before);
        let cmds = t.cmds();
        assert!(!cmds.iter().any(|c| matches!(c, RadioCmd::SlotParam { .. } | RadioCmd::Transmit { .. } | RadioCmd::TxPlan { .. })));
    }

    // Move cursor to AM, press BACK: FM remains active.
    t.tap(Key::Digit(3));
    t.tap(Key::Exit);
    assert_eq!(t.name(), "Edit");
    assert_eq!(t.app.slot(0).cfg().mode, 0);
    assert_eq!(MODES[t.app.slot(0).cfg().mode as usize], "FM");
}

/// VFO picker enforces blocked slot (APRS), key lock, active-slot change while open, PTT suppression when open,
/// and normal PTT release when a held PTT is released.
#[test]
fn modulation_vfo_guards_blocked_locked_active_change_and_ptt() {
    // 1. Blocked slot (APRS on C).
    let mut t = T::ready();
    t.app.set_aprs_mode(true);
    while t.app.active() != crate::aprs::APRS_SLOT {
        t.tap(Key::Slot);
    }
    t.wait(3500);
    t.app.screen = Screen::Edit(crate::screens::edit::Edit { cell: 0 });
    t.draw();
    t.tap(Key::Menu);
    assert!(matches!(t.screen(), Screen::Modulation(_)));
    t.shows("Blocked");
    t.tap(Key::Digit(1));
    t.tap(Key::Menu);
    assert!(matches!(t.screen(), Screen::Modulation(_)), "APRS slot refuses mode change");

    // 2. Key lock and active slot changing while picker is open.
    let mut t = T::ready();
    t.tune(mhz(146) + 52_000);
    t.app.slots[0].cfg.mode = 1;
    t.hold(Key::Slot);
    t.tap(Key::Menu);
    t.tap(Key::Digit(1)); // cursor on FM
    t.app.lock_keys(false);
    t.draw();
    t.shows("Locked");
    t.app.unlock();
    t.app.active = 1; // slot changed beneath open picker
    t.draw();
    t.shows("Slot changed");
    t.tap(Key::Menu);
    assert!(matches!(t.screen(), Screen::Modulation(_)), "slot change guard refuses confirmation");
    assert_eq!(t.app.slot(0).cfg().mode, 1);

    // 3. PTT while picker is up never keys; releasing an already-held PTT still unkeys.
    let mut t = T::ready();
    t.tune(mhz(146) + 52_000);
    t.hold(Key::Slot);
    t.tap(Key::Menu);
    t.cmds();
    t.ptt(true);
    assert!(matches!(t.screen(), Screen::Modulation(_)), "PTT down does not leave picker");
    assert!(t.app.radio.keyed.is_none());
    assert!(!t.cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { .. })));
    t.ptt(false);

    // Simulate an already-keyed radio when entering Modulation, then release PTT.
    let mut t = T::ready();
    t.app.radio.keyed = Some(0);
    t.app.screen = Screen::Modulation(Modulation::for_slot(&t.app, 0));
    t.draw();
    t.shows("Transmitting");
    t.cmds();
    t.ptt(false);
    assert!(t.app.radio.keyed.is_none());
    assert!(t.cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { slot: 0, on: false })));
}

/// HF picker at 7.1 MHz without patch, with patch injected (USB/LSB/CW), at 20 MHz (FM + experimental SSB),
/// and at 30 MHz+ (SSB disabled), while retaining the HF receiver session throughout.
#[test]
fn modulation_hf_picker_respects_patch_frequency_and_session() {
    // 7.1 MHz without patch: AM allowed, USB/LSB/CW need patch, FM needs 18 MHz+.
    let mut t = open_hf(false, 710_000);
    t.tap(Key::Side(2));
    assert!(matches!(t.screen(), Screen::Hf(Hf { mod_pick: true, .. })));
    check_bar_and_hints(&mut t);
    t.shows("Patch needed");
    t.shows("18 MHz+");
    t.shows("Now AM");
    t.reads("modulation ctx=hf freq=7.10000 active=\"AM\"");
    assert_eq!(t.app.radio.mode, crate::screens::activity::Mode::Hf);
    t.tap(Key::Digit(3)); // USB
    t.tap(Key::Menu);
    assert_eq!(t.app.set.hf.mode, hf::AM);
    assert!(matches!(t.screen(), Screen::Hf(Hf { mod_pick: true, .. })));

    // Inject patch: USB, LSB, CW become selectable and emit RadioCmd::Hf on OK.
    t.dev.selftest.ssb_patch = true;
    t.app.radio.ssb_patch = true;
    t.draw();
    for (digit, expected, label) in [(3u8, hf::USB, "USB"), (4, hf::LSB, "LSB"), (5, hf::CW, "CW")] {
        if !matches!(t.screen(), Screen::Hf(Hf { mod_pick: true, .. })) {
            t.tap(Key::Side(2));
        }
        t.cmds();
        t.tap(Key::Digit(digit));
        assert!(!t.cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TxPlan { .. })));
        t.tap(Key::Menu);
        assert_eq!(t.app.set.hf.mode, expected);
        assert!(matches!(t.screen(), Screen::Hf(Hf { mod_pick: false, .. })));
        t.shows(label);
        let cmds = t.cmds();
        assert!(cmds.iter().any(|c| matches!(c, RadioCmd::Hf { freq: 710_000, mode, on: true } if *mode == expected)));
        assert!(!cmds.iter().any(|c| matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TxPlan { .. })));
    }

    // At 20 MHz: FM is available on Chip 1, and USB/LSB/CW carry the experimental notice.
    t.app.set.hf.freq = mhz(20);
    t.app.set.hf.mode = hf::AM;
    t.tap(Key::Side(2));
    t.tap(Key::Digit(1)); // FM
    t.tap(Key::Menu);
    assert_eq!(t.app.set.hf.mode, hf::FM);
    t.tap(Key::Side(2));
    t.tap(Key::Digit(3)); // USB at 20 MHz
    t.shows("SI4732 exp");
    t.tap(Key::Menu);
    assert_eq!(t.app.set.hf.mode, hf::USB);
    assert_eq!(t.toast(), "Experimental / please report");

    // At 30 MHz: USB/LSB/CW stay unavailable ("Below 30 MHz").
    t.app.set.hf.freq = mhz(30);
    t.app.set.hf.mode = hf::FM;
    t.tap(Key::Side(2));
    t.tap(Key::Digit(3)); // USB
    t.shows("Below 30 MHz");
    t.tap(Key::Menu);
    assert_eq!(t.app.set.hf.mode, hf::FM);
    t.tap(Key::Exit);
    assert!(matches!(t.screen(), Screen::Hf(Hf { mod_pick: false, .. })));
    assert_eq!(t.app.radio.mode, crate::screens::activity::Mode::Hf);
}

/// HF picker rechecks patch state on OK (rejecting stale SSB choice), suppresses new PTT while open, and
/// preserves SIDE2 + knob 1 MHz tuning.
#[test]
fn modulation_hf_stale_patch_ptt_and_side2_knob() {
    let mut t = open_hf(true, 710_000);
    t.tap(Key::Side(2));
    t.tap(Key::Digit(3)); // highlight USB while patch is present
    // Patch disappears before OK.
    t.dev.selftest.ssb_patch = false;
    t.app.radio.ssb_patch = false;
    t.draw();
    t.tap(Key::Menu);
    assert_eq!(t.app.set.hf.mode, hf::AM, "stale USB choice refused");
    assert!(matches!(t.screen(), Screen::Hf(Hf { mod_pick: true, .. })));

    // BACK leaves AM unchanged.
    t.tap(Key::Exit);
    assert_eq!(t.app.set.hf.mode, hf::AM);
    assert!(matches!(t.screen(), Screen::Hf(Hf { mod_pick: false, .. })));

    // PTT while HF picker is open does not start TX, even on a TX-eligible 29.6 MHz FM frequency.
    t.app.set.hf.freq = mhz(29) + 60_000;
    t.app.set.hf.mode = hf::FM;
    t.tap(Key::Side(2));
    t.cmds();
    t.ptt(true);
    assert!(matches!(t.screen(), Screen::Hf(Hf { mod_pick: true, .. })));
    assert!(t.app.radio.keyed.is_none());
    assert!(!t.cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { .. })));
    t.ptt(false);
    t.tap(Key::Exit);

    // SIDE2 + knob retains 1 MHz tuning shortcut.
    let f0 = t.app.set.hf.freq;
    t.app.key_down(Key::Side(2), t.t, &t.s);
    t.knob(1);
    t.app.key_up(Key::Side(2), t.t, &t.s);
    assert_eq!(t.app.set.hf.freq, f0 + 100_000);
}
