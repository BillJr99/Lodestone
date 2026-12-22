//! End-to-end simulator journeys for the context-aware Modulation picker (Home VFO and HF mode).

mod common;

use common::Radio;
use ferrite_core::freq::mhz;
use ferrite_core::keys::{Key, PTT_A, PTT_ACTIVE, PTT_B};
use ferrite_core::msg::RadioCmd;
use ferrite_sim::simcore::{Event, SimCore, Stored};

/// From Home on an ordinary VFO, hold ABC, open the Modulation picker, refuse HF-only USB/LSB without retuning,
/// cancel with BACK, reopen and confirm AM, and verify Home, grid knob and channel editor workflows.
#[test]
fn modulation_home_vfo_journey() {
    let mut r = Radio::new();
    r.sim.check_repaint(true);
    let f0 = r.sim.app().slot(0).freq();
    assert_eq!(r.sim.app().slot(0).cfg().mode, 0); // FM

    r.hold(Key::Slot);
    r.expect_screen("Edit");
    r.press(Key::Menu);
    r.expect_screen("Modulation").expect_text("Modulation").expect_text("Now FM");

    // Put USB under cursor and verify refusal without retuning or key-up.
    r.take_cmds();
    r.press(Key::Digit(6));
    r.expect_text("HF only").expect_text("Now FM");
    r.press(Key::Menu);
    r.expect_screen("Modulation");
    assert_eq!(r.sim.app().slot(0).cfg().mode, 0);
    assert_eq!(r.sim.app().slot(0).freq(), f0);
    let cmds = r.take_cmds();
    assert!(!cmds.iter().any(|c| matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TxPlan { .. })));

    // Put LSB under cursor then cancel with BACK: active mode stays FM.
    r.press(Key::Digit(7));
    r.press(Key::Exit);
    r.expect_screen("Edit");
    assert_eq!(r.sim.app().slot(0).cfg().mode, 0);

    // Reopen picker and confirm AM.
    r.press(Key::Menu);
    r.expect_screen("Modulation");
    r.press(Key::Digit(3));
    r.take_cmds();
    r.press(Key::Menu);
    r.expect_screen("Edit");
    assert_eq!(r.sim.app().slot(0).cfg().mode, 2);
    assert_eq!(r.sim.app().slot(0).freq(), f0);
    let cmds = r.take_cmds();
    assert!(!cmds.iter().any(|c| matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TxPlan { .. })));

    // Home card shows AM with prior frequency intact.
    r.press(Key::Exit);
    r.expect_screen("Home").expect_text("AM").expect_text("146.520");

    // Direct grid knob still steps modes live.
    r.hold(Key::Slot);
    r.knob(1);
    assert_eq!(r.sim.app().slot(0).cfg().mode, ferrite_app::slot::NAM);

    // Stored channel still uses Channel editor -> Value editor.
    r.home();
    r.press(Key::VfoMem);
    assert!(r.sim.app().slot(0).on_channel());
    r.hold(Key::Slot);
    r.expect_screen("Channel editor");
    r.press(Key::Down).press(Key::Down).press(Key::Down).press(Key::Menu);
    r.expect_screen("Value editor");

    assert!(r.sim.repaint_misses.is_empty(), "repaint misses: {:?}", r.sim.repaint_misses);
}

/// HF mode Modulation picker: 7.1 MHz without patch disables SSB/CW, injected patch enables USB/LSB/CW and
/// emits RadioCmd::Hf, 20 MHz shows FM and experimental SSB notice, 30 MHz+ disables SSB, stale patch is
/// guarded on OK, BACK leaves mode unchanged, and SIDE2 + knob keeps 1 MHz tuning.
#[test]
fn modulation_hf_journey() {
    let mut r = Radio::new();
    r.sim.device_mut().selftest.ssb_patch = false;
    r.sim.check_repaint(true);
    r.menu("0 3 3").wait(3000);
    r.expect_screen("HF mode");
    r.type_("7100").press(Key::Menu).wait(300);
    assert_eq!(r.sim.app().settings().hf.freq, 710_000);

    // 7.1 MHz without patch.
    r.press(Key::Side(2));
    r.expect_text("Modulation").expect_text("Patch needed").expect_text("18 MHz+");
    r.press(Key::Digit(3)).press(Key::Menu);
    assert_eq!(r.sim.app().settings().hf.mode, 2); // AM unchanged
    r.press(Key::Exit);
    r.expect_no_text("Modulation");

    // Inject patch: verify USB, LSB, CW emit RadioCmd::Hf and set label.
    r.sim.device_mut().selftest.ssb_patch = true;
    r.wait(100);
    for (digit, mode_id, label) in [(3u8, 3u8, "USB"), (4, 4, "LSB"), (5, 5, "CW")] {
        r.press(Key::Side(2));
        r.press(Key::Digit(digit));
        r.take_cmds();
        r.press(Key::Menu);
        assert_eq!(r.sim.app().settings().hf.mode, mode_id);
        r.expect_text(label);
        let cmds = r.take_cmds();
        assert!(cmds.iter().any(|c| matches!(c, RadioCmd::Hf { freq: 710_000, mode, on: true } if *mode == mode_id)));
        assert!(!cmds.iter().any(|c| matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TxPlan { .. })));
    }

    // 20 MHz: FM available, USB experimental.
    r.type_("20.0").press(Key::Menu).wait(300);
    r.press(Key::Side(2));
    r.press(Key::Digit(1)); // FM
    r.press(Key::Menu);
    assert_eq!(r.sim.app().settings().hf.mode, 0);
    r.press(Key::Side(2));
    r.press(Key::Digit(3)); // USB
    r.expect_text("SI4732 exp");
    r.press(Key::Menu);
    assert_eq!(r.sim.app().settings().hf.mode, 3);
    r.expect_text("Experimental");

    // 30 MHz: USB/LSB/CW disabled.
    r.type_("30.0").press(Key::Menu).wait(300);
    r.press(Key::Side(2));
    r.press(Key::Digit(3));
    r.expect_text("Below 30 MHz");
    r.press(Key::Menu);
    assert_eq!(r.sim.app().settings().hf.mode, 0); // fell back to FM
    r.press(Key::Exit);

    // Stale patch check before OK.
    r.type_("7100").press(Key::Menu).wait(300);
    r.press(Key::Side(2));
    r.press(Key::Digit(3));
    r.sim.device_mut().selftest.ssb_patch = false;
    r.wait(100);
    r.press(Key::Menu);
    assert_eq!(r.sim.app().settings().hf.mode, 2); // still AM
    r.press(Key::Exit);

    // SIDE2 + knob 1 MHz step retained.
    let f_before = r.sim.app().settings().hf.freq;
    r.down(Key::Side(2)).knob(1).up(Key::Side(2)).wait(200);
    assert_eq!(r.sim.app().settings().hf.freq, f_before + mhz(1));
    assert_eq!(r.screen(), "HF mode");
    assert!(r.sim.repaint_misses.is_empty(), "repaint misses: {:?}", r.sim.repaint_misses);
}

/// PTT while either the VFO or HF Modulation picker is open must not start a transmission.
#[test]
fn modulation_ptt_safety_in_simulator() {
    let mut r = Radio::new();
    r.hold(Key::Slot);
    r.press(Key::Menu);
    r.expect_screen("Modulation");
    r.take_cmds();
    r.down(Key::Ptt(0)).wait(300);
    assert!(!r.sim.radio().live.tx.keyed);
    assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));
    r.up(Key::Ptt(0)).wait(100);
    r.press(Key::Exit);

    r.home();
    r.menu("0 3 3").wait(3000);
    r.type_("29.6").press(Key::Menu).wait(300);
    r.press(Key::Side(2));
    r.expect_text("Modulation");
    r.take_cmds();
    r.down(Key::Ptt(0)).wait(300);
    assert!(!r.sim.radio().live.tx.keyed);
    assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));
    r.up(Key::Ptt(0)).wait(100);
}

/// A PTT press started inside the VFO or HF Modulation picker remains suppressed across BACK/OK exit,
/// repeated down events, and screen transitions until released; only a fresh press after release keys.
#[test]
fn modulation_ptt_held_through_picker_exit_never_keys() {
    let mut r = Radio::new();

    // VFO picker on eligible FM 146.520 MHz for all three PTT inputs (PTT_A, PTT_B, PTT_ACTIVE).
    for k in [PTT_A, PTT_B, PTT_ACTIVE] {
        r.home();
        r.hold(Key::Slot);
        r.expect_screen("Edit");
        r.press(Key::Menu);
        r.expect_screen("Modulation");
        r.take_cmds();

        // First PTT down inside picker: never keys.
        r.down(Key::Ptt(k)).wait(100);
        assert!(!r.sim.radio().live.tx.keyed);
        assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));

        // Close picker with BACK while PTT remains held, then deliver repeated down on Edit.
        r.press(Key::Exit).wait(50);
        r.expect_screen("Edit");
        r.down(Key::Ptt(k)).wait(200);
        assert!(!r.sim.radio().live.tx.keyed);
        assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));

        // Return to Home while the same PTT stays held, then deliver repeated down on Home.
        r.press(Key::Exit).wait(50);
        r.expect_screen("Home");
        r.down(Key::Ptt(k)).wait(200);
        assert!(!r.sim.radio().live.tx.keyed);
        assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));

        // Release and deliver a fresh press: now normal TX keys and unkeys cleanly.
        r.up(Key::Ptt(k)).wait(100);
        r.take_cmds();
        r.down(Key::Ptt(k)).wait(400);
        assert!(r.sim.radio().live.tx.keyed, "fresh press after release must key (k={k})");
        assert!(r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));
        r.up(Key::Ptt(k)).wait(400);
        assert!(!r.sim.radio().live.tx.keyed);
    }

    // Closing the VFO picker with OK while PTT stays held also suppresses repeated down until release.
    r.home();
    r.hold(Key::Slot);
    r.press(Key::Menu);
    r.expect_screen("Modulation");
    r.press(Key::Digit(2)); // highlight NFM
    r.down(Key::Ptt(PTT_A)).wait(50);
    assert!(!r.sim.radio().live.tx.keyed);
    r.press(Key::Menu).wait(50); // OK closes picker while PTT_A is still held
    r.expect_screen("Edit");
    assert_eq!(r.sim.app().slot(0).cfg().mode, 1); // NFM
    r.take_cmds();
    r.down(Key::Ptt(PTT_A)).wait(200);
    assert!(!r.sim.radio().live.tx.keyed);
    assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));
    r.up(Key::Ptt(PTT_A)).wait(100);
    r.down(Key::Ptt(PTT_A)).wait(400);
    assert!(r.sim.radio().live.tx.keyed);
    r.up(Key::Ptt(PTT_A)).wait(400);
    assert!(!r.sim.radio().live.tx.keyed);
    // Restore FM on slot A.
    r.hold(Key::Slot);
    r.press(Key::Menu).press(Key::Digit(1)).press(Key::Menu).wait(50);
    r.home();

    // HF picker on eligible 10m FM (29.6 MHz) for all three PTT inputs.
    r.menu("0 3 3").wait(3000);
    r.type_("29.6").press(Key::Menu).wait(300);
    for k in [PTT_A, PTT_B, PTT_ACTIVE] {
        r.press(Key::Side(2));
        r.expect_text("Modulation");
        r.take_cmds();

        r.down(Key::Ptt(k)).wait(100);
        assert!(!r.sim.radio().live.tx.keyed);
        assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));

        // Exit HF picker while PTT remains held and deliver repeated down on HF screen.
        r.press(Key::Exit).wait(50);
        r.expect_no_text("Modulation");
        r.down(Key::Ptt(k)).wait(200);
        assert!(!r.sim.radio().live.tx.keyed);
        assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));

        // Release and deliver fresh press on 29.6 FM: keys and unkeys cleanly.
        r.up(Key::Ptt(k)).wait(100);
        r.take_cmds();
        r.down(Key::Ptt(k)).wait(400);
        assert!(r.sim.radio().live.tx.keyed, "fresh HF press after release must key (k={k})");
        r.up(Key::Ptt(k)).wait(400);
        assert!(!r.sim.radio().live.tx.keyed);
    }
}

/// A PTT press started inside either Modulation picker while `Lock::All` is active retains the locked toast,
/// latches `ptt_block` before returning, stays suppressed across unlock + BACK/exit + repeated `down`,
/// and only permits normal transmit after that PTT is released.
#[test]
fn modulation_ptt_held_through_lock_all_unlock_and_picker_exit_never_keys() {
    let mut r = Radio::new();

    // VFO picker under Lock::All -> unlock while held -> BACK to Edit -> BACK to Home -> release -> fresh press.
    for k in [PTT_A, PTT_B, PTT_ACTIVE] {
        r.home();
        r.hold(Key::Slot);
        r.expect_screen("Edit");
        r.press(Key::Menu);
        r.expect_screen("Modulation");

        r.hold(Key::Hash);
        r.press(Key::Star);
        assert_eq!(r.sim.app().lock_mode(), Some(ferrite_app::settings::Lock::All));
        r.take_cmds();

        // PTT down inside locked picker: retains locked toast and never keys.
        r.down(Key::Ptt(k)).wait(100);
        assert!(!r.sim.radio().live.tx.keyed);
        assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));
        r.expect_text("Locked:").expect_text("hold # to unlock");

        // Unlock while the same PTT stays held, exit picker to Edit and Home, and deliver repeated downs.
        r.hold(Key::Hash);
        assert_eq!(r.sim.app().lock_mode(), None);
        r.press(Key::Exit).wait(50);
        r.expect_screen("Edit");
        r.down(Key::Ptt(k)).wait(200);
        assert!(!r.sim.radio().live.tx.keyed);
        assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));

        r.press(Key::Exit).wait(50);
        r.expect_screen("Home");
        r.down(Key::Ptt(k)).wait(200);
        assert!(!r.sim.radio().live.tx.keyed);
        assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));

        // Release and deliver a fresh press: now normal TX keys and unkeys cleanly.
        r.up(Key::Ptt(k)).wait(100);
        r.take_cmds();
        r.down(Key::Ptt(k)).wait(400);
        assert!(r.sim.radio().live.tx.keyed, "fresh press after unlock+release must key (k={k})");
        assert!(r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));
        r.up(Key::Ptt(k)).wait(400);
        assert!(!r.sim.radio().live.tx.keyed);
    }

    // HF picker on 29.6 MHz FM under Lock::All -> unlock while held -> exit picker -> release -> fresh press.
    r.menu("0 3 3").wait(3000);
    r.type_("29.6").press(Key::Menu).wait(300);
    for k in [PTT_A, PTT_B, PTT_ACTIVE] {
        r.press(Key::Side(2));
        r.expect_text("Modulation");

        r.hold(Key::Hash);
        r.press(Key::Star);
        assert_eq!(r.sim.app().lock_mode(), Some(ferrite_app::settings::Lock::All));
        r.take_cmds();

        r.down(Key::Ptt(k)).wait(100);
        assert!(!r.sim.radio().live.tx.keyed);
        assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));
        r.expect_text("Locked:").expect_text("hold # to unlock");

        r.hold(Key::Hash);
        assert_eq!(r.sim.app().lock_mode(), None);
        r.press(Key::Exit).wait(50);
        r.expect_no_text("Modulation");
        r.down(Key::Ptt(k)).wait(200);
        assert!(!r.sim.radio().live.tx.keyed);
        assert!(!r.take_cmds().iter().any(|c| matches!(c, RadioCmd::Transmit { on: true, .. })));

        r.up(Key::Ptt(k)).wait(100);
        r.take_cmds();
        r.down(Key::Ptt(k)).wait(400);
        assert!(r.sim.radio().live.tx.keyed, "fresh HF press after unlock+release must key (k={k})");
        r.up(Key::Ptt(k)).wait(400);
        assert!(!r.sim.radio().live.tx.keyed);
    }
}

fn sim_reboot_keeping_flash(r: &mut Radio, ssb_patch: bool) {
    r.wait(3000);
    r.event(Event::PowerSwitch);
    r.wait(3000);
    assert_eq!(r.screen(), "Off");
    r.event(Event::PowerSwitch);
    r.sim.device_mut().selftest.ssb_patch = ssb_patch;
    r.wait(4000);
    r.expect_screen("Home");
}

/// Modulation changes (VFO slot App::change and HF tune_to) survive context/bank switching, persistence
/// flush, power-cycle reboot, and cold flash reload, while BACK cancellations and untouched slots/bands stay intact.
#[test]
fn modulation_persistence_and_bank_switch_in_simulator() {
    let mut r = Radio::new();
    let f_a0 = r.sim.app().slot(0).freq();
    let f_b0 = r.sim.app().slot(1).freq();
    let m_b0 = r.sim.app().slot(1).cfg().mode;
    assert_eq!(r.sim.app().slot(0).cfg().mode, 0); // FM
    assert_ne!(m_b0, 2); // Slot B is not AM initially

    // VFO BACK cancellation must not persist across reboot.
    r.hold(Key::Slot);
    r.press(Key::Menu).press(Key::Digit(3)).press(Key::Exit).wait(50);
    r.expect_screen("Edit");
    assert_eq!(r.sim.app().slot(0).cfg().mode, 0);
    r.home();
    sim_reboot_keeping_flash(&mut r, false);
    assert_eq!(r.sim.app().slot(0).cfg().mode, 0);
    assert_eq!(r.sim.app().slot(1).cfg().mode, m_b0);

    // VFO OK sets AM on slot A; switch active slot to B (untouched) and back to A, then VFO<->channel and reboot.
    r.hold(Key::Slot);
    r.press(Key::Menu).press(Key::Digit(3)).press(Key::Menu).wait(50);
    assert_eq!(r.sim.app().slot(0).cfg().mode, 2); // AM
    r.home();

    r.press(Key::Slot);
    assert_eq!(r.sim.app().active(), 1);
    assert_eq!(r.sim.app().slot(1).cfg().mode, m_b0);
    assert_eq!(r.sim.app().slot(1).freq(), f_b0);
    r.press(Key::Slot);
    if r.sim.app().active() != 0 {
        r.press(Key::Slot);
    }
    assert_eq!(r.sim.app().active(), 0);
    assert_eq!(r.sim.app().slot(0).cfg().mode, 2);

    r.press(Key::VfoMem);
    assert!(r.sim.app().slot(0).on_channel());
    r.press(Key::VfoMem);
    assert!(!r.sim.app().slot(0).on_channel());
    assert_eq!(r.sim.app().slot(0).cfg().mode, 2);

    sim_reboot_keeping_flash(&mut r, false);
    assert_eq!(r.sim.app().slot(0).cfg().mode, 2);
    assert_eq!(r.sim.app().slot(0).freq(), f_a0);
    assert_eq!(r.sim.app().slot(1).cfg().mode, m_b0);

    // HF BACK cancellation must not overwrite 40m AM (2).
    r.sim.device_mut().selftest.ssb_patch = true;
    r.menu("0 3 3").wait(3000);
    r.type_("7100").press(Key::Menu).wait(300);
    assert_eq!((r.sim.app().settings().hf.freq, r.sim.app().settings().hf.mode), (710_000, 2));
    r.press(Key::Side(2)).press(Key::Digit(4)).press(Key::Exit).wait(50);
    assert_eq!(r.sim.app().settings().hf.mode, 2);
    r.home();
    sim_reboot_keeping_flash(&mut r, true);
    r.menu("0 3 3").wait(3000);
    assert_eq!((r.sim.app().settings().hf.freq, r.sim.app().settings().hf.mode), (710_000, 2));

    // HF OK sets LSB (4) on 40m (7.100 MHz); switch to another amateur band and back, then reboot & cold reload.
    r.press(Key::Side(2)).press(Key::Digit(4)).press(Key::Menu).wait(100);
    assert_eq!((r.sim.app().settings().hf.freq, r.sim.app().settings().hf.mode), (710_000, 4));

    r.press(Key::Side(1)).wait(200); // next amateur band stays independent
    let f_other = r.sim.app().settings().hf.freq;
    let m_other = r.sim.app().settings().hf.mode;
    assert_ne!(f_other, 710_000);
    r.hold(Key::Side(1)).wait(200); // back to 40m
    assert_eq!((r.sim.app().settings().hf.freq, r.sim.app().settings().hf.mode), (710_000, 4));

    // Reboot keeping flash and re-enter HF mode.
    r.home();
    sim_reboot_keeping_flash(&mut r, true);
    assert_eq!(r.sim.app().slot(0).cfg().mode, 2);
    assert_eq!(r.sim.app().slot(1).cfg().mode, m_b0);
    r.menu("0 3 3").wait(3000);
    assert_eq!((r.sim.app().settings().hf.freq, r.sim.app().settings().hf.mode), (710_000, 4));
    r.press(Key::Side(1)).wait(200);
    assert_eq!((r.sim.app().settings().hf.freq, r.sim.app().settings().hf.mode), (f_other, m_other));
    r.hold(Key::Side(1)).wait(200);
    assert_eq!((r.sim.app().settings().hf.freq, r.sim.app().settings().hf.mode), (710_000, 4));

    // Cold reload from serialized flash image confirms persisted settings on disk.
    let img = r.sim.flash_image();
    let mut cold = SimCore::with_flash(1, false, Stored::Image(img));
    cold.device_mut().selftest.ssb_patch = true;
    let mut t = 0u32;
    while t < 3000 {
        t += 100;
        cold.step(t);
    }
    assert_eq!(cold.app().slot(0).cfg().mode, 2);
    assert_eq!(cold.app().slot(0).freq(), f_a0);
    assert_eq!(cold.app().slot(1).cfg().mode, m_b0);
    assert_eq!((cold.app().settings().hf.freq, cold.app().settings().hf.mode), (710_000, 4));
}
