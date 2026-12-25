use super::{store, T};
use crate::screens::nav::{menu0, Dest};
use crate::Screen;
use ferrite_core::keys::Key;
use ferrite_core::msg::RadioCmd;

fn open(t: &mut T) {
    assert_eq!(menu0(&[4, 5]), Some(Dest::CwPractice));
    t.open(Dest::CwPractice);
    assert!(matches!(t.app.screen(), Screen::CwPractice(_)));
}

#[test]
fn cw_practice_key_edges_decode_without_transmitting() {
    let mut t = T::new();
    t.tap(Key::Menu);
    for digit in [0, 4, 5] {
        t.tap(Key::Digit(digit));
    }
    assert!(matches!(t.app.screen(), Screen::CwPractice(_)));
    t.press(Key::Star, 60);
    assert!(t.app.cw.decoded().is_empty());
    t.wait(200);
    t.press(Key::Star, 180);
    t.wait(400);
    assert_eq!(t.app.cw.decoded(), b"ET");
    for ptt in [Key::Ptt(0), Key::Ptt(1), Key::Ptt(2)] {
        t.tap(ptt);
    }
    assert_eq!(t.app.remote_key(t.app.active(), 0, t.t, &store()), Err(txt!("CW practice: transmission disabled")));
    assert!(t
        .cmds()
        .iter()
        .all(|cmd| !matches!(cmd, RadioCmd::Transmit { .. } | RadioCmd::TxCut { .. } | RadioCmd::CwCall { .. })));
    assert_eq!(t.app.cw.decoded(), b"ET");
}

#[test]
fn cw_practice_clear_and_reentry_require_a_new_press() {
    let mut t = T::new();
    open(&mut t);
    let s = store();
    t.app.key_down(Key::Star, t.t, &s);
    t.app.key_down(Key::Star, t.t + 20, &s);
    t.app.key_up(Key::Star, t.t + 60, &s);
    t.t += 300;
    t.wait(100);
    assert_eq!(t.app.cw.decoded(), b"E");

    t.app.key_down(Key::Star, t.t, &s);
    t.tap(Key::Menu);
    t.app.key_down(Key::Star, t.t, &s);
    t.app.key_up(Key::Star, t.t + 60, &s);
    t.t += 300;
    t.wait(100);
    assert!(t.app.cw.decoded().is_empty());

    t.app.key_down(Key::Star, t.t, &s);
    t.tap(Key::Exit);
    open(&mut t);
    t.app.key_up(Key::Star, t.t, &s);
    t.wait(300);
    assert!(t.app.cw.decoded().is_empty());
    t.press(Key::Star, 60);
    t.wait(300);
    assert_eq!(t.app.cw.decoded(), b"E");
}

#[test]
fn cw_practice_state_has_a_fixed_ram_budget() {
    assert!(core::mem::size_of::<crate::screens::cw::State>() <= 240);
    std::println!(
        "CW working state (host, including recorder): {} bytes",
        core::mem::size_of::<crate::screens::cw::State>()
    );
    let mut t = T::new();
    open(&mut t);
    for _ in 0..30 {
        t.press(Key::Star, 60);
        t.wait(200);
    }
    assert_eq!(t.app.cw.decoded(), b"EEEEEEEEEEEEEEEEEEEEEEEE");
}

#[test]
fn cw_practice_keypad_lock_interrupts_a_mark() {
    let mut t = T::new();
    open(&mut t);
    let s = store();
    t.app.key_down(Key::Star, t.t, &s);
    t.hold(Key::Hash);
    t.app.key_up(Key::Star, t.t, &s);
    assert!(t.app.locked());
    t.tap(Key::Star);
    assert_eq!(t.app.lock_mode(), Some(crate::settings::Lock::All));
    t.hold(Key::Hash);
    assert!(!t.app.locked());
    t.press(Key::Star, 60);
    t.wait(300);
    assert_eq!(t.app.cw.decoded(), b"E");
}

#[test]
fn cw_text_preview_uses_normal_keys_and_never_keys_the_radio() {
    let mut t = T::new();
    open(&mut t);
    t.tap(Key::Hash);
    assert!(matches!(t.app.screen(), Screen::Text(editor)
        if editor.to == crate::screens::text::TextFor::CwDraft));
    t.tap(Key::PTT);
    assert_eq!(t.app.remote_key(t.app.active(), 0, t.t, &store()), Err(txt!("CW practice: transmission disabled")));

    // The normal text editor enters ET E. Morse timing is dit, letter gap, dah, word gap, dit.
    for key in [Key::Digit(3), Key::Digit(3), Key::Digit(8), Key::Star, Key::Digit(3), Key::Digit(3)] {
        t.tap(key);
    }
    t.tap(Key::Menu);
    assert!(matches!(t.app.screen(), Screen::CwPractice(cw) if cw.preview));
    assert_eq!(t.app.cw.draft.as_bytes(), b"ET E");
    assert_eq!(t.app.cw.duration_ms(), 60 + 180 + 180 + 420 + 60);
    t.tap(Key::PTT);
    assert_eq!(t.app.remote_key(t.app.active(), 0, t.t, &store()), Err(txt!("CW practice: transmission disabled")));
    assert!(t.cmds().iter().all(|cmd| !matches!(
        cmd,
        RadioCmd::Transmit { .. } | RadioCmd::TxCut { .. } | RadioCmd::CwCall { .. } | RadioCmd::TxTones { .. }
    )));
    t.tap(Key::Exit);
    t.tap(Key::Hash);
    assert_eq!(t.app.text.as_bytes(), b"ET E");
}

#[test]
fn cw_text_preview_rejects_empty_and_unsupported_drafts() {
    let mut t = T::new();
    open(&mut t);
    t.tap(Key::Hash);
    t.tap(Key::Menu);
    assert!(matches!(t.app.screen(), Screen::Text(_)));
    assert_eq!(t.app.toast.unwrap().head.as_bytes(), b"No Morse text");
    t.tap(Key::Digit(1)); // the generic editor's first character on 1 is a dot
    t.tap(Key::Menu);
    assert!(matches!(t.app.screen(), Screen::Text(_)));
    assert_eq!(t.app.toast.unwrap().head.as_bytes(), b"Bad Morse text");
    assert!(t.app.cw.draft.is_empty());
}

fn step(t: &mut T, end: u32) {
    while t.t < end {
        t.t += 1;
        t.app.tick(t.t, &t.live, &store());
    }
}

fn tap_now(t: &mut T, key: Key) {
    t.app.key_down(key, t.t, &store());
    t.app.key_up(key, t.t, &store());
}

fn assert_no_cw_commands(t: &mut T) {
    for cmd in t.cmds() {
        assert!(
            !matches!(
                cmd,
                RadioCmd::Transmit { .. } | RadioCmd::TxCut { .. } | RadioCmd::CwCall { .. } | RadioCmd::TxTones { .. }
            ),
            "{cmd:?}"
        );
    }
}

#[test]
fn cw_macro_practice_expands_validates_and_decodes_each_slot_without_transmit() {
    for (call, slot, expected) in [
        ("K1ABC", 1, "CQ CQ DE K1ABC K"),
        ("K1ABC", 2, "K1ABC"),
        ("K1ABC", 3, "73 DE K1ABC"),
        ("", 1, "CQ CQ"),
        ("", 3, "73"),
        ("BAD!", 1, "CQ CQ"),
        ("BAD!", 3, "73"),
        ("", 2, "No callsign"),
        ("BAD!", 2, "Bad callsign"),
    ] {
        let mut t = T::new();
        t.app.settings_mut().callsign.set(call.as_bytes());
        open(&mut t);
        t.cmds(); // radio-wide callsign configuration occurs independently on tick
        tap_now(&mut t, Key::VfoMem);
        tap_now(&mut t, Key::Digit(slot));
        if expected.ends_with("callsign") {
            assert_eq!(t.app.toast.unwrap().head.as_bytes(), expected.as_bytes());
        } else {
            let until = t.t + 19_000;
            step(&mut t, until);
            assert_eq!(t.app.cw.decoded(), expected.as_bytes());
        }
        assert_no_cw_commands(&mut t);
        assert!(t.app.cw_recorder().is_none());
    }
}

fn prepare_draft(t: &mut T) {
    open(t);
    t.tap(Key::Hash);
    t.app.text.set(b"ET E");
    t.tap(Key::Menu);
}

#[test]
fn cw_draft_runs_exact_recording_schedule_for_carrier_and_tone() {
    use ferrite_radio::cw_record::{
        Action::{Carrier, Tone},
        Mode, Recorder,
    };
    for mode in [Mode::A1a, Mode::Mcw] {
        let mut t = T::new();
        t.app.inject_cw_recorder(Recorder::new(mode, 10_000));
        prepare_draft(&mut t);
        tap_now(&mut t, Key::VfoMem);
        let at = t.t;
        tap_now(&mut t, Key::Menu);
        step(&mut t, at + 1200);
        let edges: std::vec::Vec<_> =
            t.app.cw_recorder().unwrap().trace().iter().map(|e| (e.at - at, e.action)).collect();
        std::println!("ET E at 20 WPM {mode:?} (ms, action): {edges:?}");
        if mode == Mode::A1a {
            assert_eq!(
                edges,
                [
                    (0, Carrier(true)),
                    (60, Carrier(false)),
                    (240, Carrier(true)),
                    (420, Carrier(false)),
                    (840, Carrier(true)),
                    (900, Carrier(false))
                ]
            );
        } else {
            assert_eq!(
                edges,
                [
                    (0, Carrier(true)),
                    (0, Tone(true)),
                    (60, Tone(false)),
                    (240, Tone(true)),
                    (420, Tone(false)),
                    (840, Tone(true)),
                    (900, Tone(false)),
                    (900, Carrier(false))
                ]
            );
        }
        assert_eq!(t.app.cw.decoded(), b"ET E");
        tap_now(&mut t, Key::Menu); // single-use arm was consumed
        step(&mut t, at + 2400);
        assert_eq!(t.app.cw_recorder().unwrap().trace().len(), edges.len());
        assert_no_cw_commands(&mut t);
    }
}

#[test]
fn cw_draft_cancellation_during_dash_and_refusals_never_replay() {
    use ferrite_radio::cw_record::{Mode, Recorder};
    for reason in 0..6 {
        let mut t = T::new();
        t.app.inject_cw_recorder(Recorder::new(Mode::Mcw, if reason == 4 { 300 } else { 2000 }));
        prepare_draft(&mut t);
        tap_now(&mut t, Key::VfoMem);
        if reason == 5 {
            t.app.cw_recorder().unwrap().permit = false;
        }
        let at = t.t;
        tap_now(&mut t, Key::Menu);
        step(&mut t, at + 299);
        match reason {
            0 => tap_now(&mut t, Key::Exit),
            1 => t.app.lock_keys(false),
            2 => t.app.cw_recorder().unwrap().battery_ok = false,
            3 => t.app.cw_recorder().unwrap().owns_route = false,
            _ => (),
        }
        step(&mut t, at + 300);
        let r = t.app.cw_recorder().unwrap();
        assert!(!r.active(), "reason {reason}");
        if reason == 5 {
            assert!(r.trace().is_empty());
        }
        let n = r.trace().len();
        (r.permit, r.battery_ok, r.owns_route) = (true, true, true);
        tap_now(&mut t, Key::Star);
        step(&mut t, at + 2000);
        assert_eq!(t.app.cw_recorder().unwrap().trace().len(), n);
    }
}

#[test]
fn cw_invalid_call_and_expired_arm_cannot_arm_later_macros() {
    use ferrite_radio::cw_record::{Mode, Recorder};
    let mut t = T::new();
    t.app.inject_cw_recorder(Recorder::new(Mode::A1a, 1000));
    open(&mut t);
    tap_now(&mut t, Key::VfoMem);
    tap_now(&mut t, Key::Digit(2));
    tap_now(&mut t, Key::Digit(3));
    assert!(t.app.cw_recorder().unwrap().trace().is_empty());
    tap_now(&mut t, Key::VfoMem);
    let at = t.t;
    step(&mut t, at + 10_001);
    tap_now(&mut t, Key::Digit(3));
    assert!(t.app.cw_recorder().unwrap().trace().is_empty());
}

#[test]
fn cw_lone_dropped_release_partial_scan_and_neutral_recovery_reach_app() {
    use ferrite_core::cw_input::{Scan, Tag};
    let mut t = T::new();
    open(&mut t);
    tap_now(&mut t, Key::Digit(0));
    let at = t.t;
    let snapshot = |seq, loss, stable| Scan { seq, loss, stable };
    t.app.cw_observe(snapshot(100, 0, 0), t.t);
    t.app.cw_observe(snapshot(101, 0, 1), t.t);
    t.app.key_down_tagged(Key::Side(1), at, &store(), Tag { seq: 101, loss: 0 });
    assert_eq!(t.app.cw_wake_ms(at), 60);
    t.app.cw_observe(snapshot(102, 1, 0), t.t); // the only release was dropped
    step(&mut t, at + 300);
    assert!(t.app.cw.decoded().is_empty());
    t.app.cw_observe(snapshot(103, 2, 3), t.t); // queued prefix of failed scan
    t.app.key_down_tagged(Key::Side(1), t.t, &store(), Tag { seq: 103, loss: 1 });
    assert_eq!(t.app.cw_wake_ms(t.t), u32::MAX);
    t.app.cw_observe(snapshot(105, 2, 1), t.t); // neutral 104 was overwritten
    t.app.key_down_tagged(Key::Side(1), t.t, &store(), Tag { seq: 105, loss: 2 });
    assert_eq!(t.app.cw_wake_ms(t.t), u32::MAX);
    t.app.cw_observe(snapshot(106, 2, 0), t.t);
    t.app.key_down_tagged(Key::Side(1), t.t, &store(), Tag { seq: 105, loss: 2 });
    assert_eq!(t.app.cw_wake_ms(t.t), u32::MAX);
    t.app.cw_observe(snapshot(107, 2, 1), t.t);
    t.app.key_down_tagged(Key::Side(1), t.t, &store(), Tag { seq: 107, loss: 2 });
    assert_eq!(t.app.cw_wake_ms(t.t), 60);
}

#[test]
fn cw_side_and_arrow_paddles_respect_locks_and_swallowed_chord_release_order() {
    use crate::settings::Lock;
    for pair in [[Key::Left, Key::Right], [Key::Side(1), Key::Side(2)]] {
        for lock in [Lock::Keypad, Lock::All, Lock::AllButPtt] {
            let mut t = T::new();
            open(&mut t);
            tap_now(&mut t, Key::Digit(0));
            t.app.lock = Some(lock);
            t.tap(pair[0]);
            t.tap(pair[1]);
            t.wait(300);
            assert!(t.app.cw.decoded().is_empty());
            t.app.unlock();
            t.press(pair[1], 20);
            let until = t.t + 400;
            step(&mut t, until);
            assert_eq!(t.app.cw.decoded(), b"T");
        }
    }
    for reverse in [false, true] {
        let mut t = T::new();
        t.app.set_lpm_mode(1);
        open(&mut t);
        tap_now(&mut t, Key::Digit(0));
        t.app.key_down(Key::Side(1), t.t, &store());
        t.app.key_down(Key::Side(2), t.t + 10, &store());
        for key in if reverse { [2, 1] } else { [1, 2] } {
            t.app.key_up(Key::Side(key), t.t + 20, &store());
        }
        t.wait(400);
        assert!(t.app.cw.decoded().is_empty());
        t.app.key_down(Key::Right, t.t, &store());
        assert_eq!(t.app.cw_wake_ms(t.t), 180);
    }
}

#[test]
fn cw_recorded_loss_cuts_at_current_service_time_before_any_next_edge() {
    use ferrite_core::cw_input::Scan;
    use ferrite_radio::cw_record::{Action, Mode, Recorder};
    for pending in [true, false] {
        let mut t = T::new();
        t.app.inject_cw_recorder(Recorder::new(Mode::A1a, 2000));
        prepare_draft(&mut t);
        tap_now(&mut t, Key::VfoMem);
        tap_now(&mut t, Key::Menu);
        let at = t.t;
        if pending {
            t.app.cw_loss_pending(1, at + 50);
        } else {
            t.app.cw_observe(Scan { seq: 100, loss: 1, stable: 0 }, at + 50);
        }
        step(&mut t, at + 1500);
        let trace = t.app.cw_recorder().unwrap().trace();
        assert_eq!(trace.len(), 2);
        assert_eq!((trace[1].at, trace[1].action), (at + 50, Action::Carrier(false)));
    }
}

#[test]
fn cw_restoring_screen_from_overlay_requires_new_neutral_scan() {
    use ferrite_core::cw_input::Scan;
    let mut t = T::new();
    open(&mut t);
    tap_now(&mut t, Key::Digit(0));
    t.open(Dest::Group(1));
    t.app.cw_observe(Scan { seq: 100, loss: 0, stable: 0 }, t.t);
    let batch = Scan { seq: 101, loss: 0, stable: 1 };
    t.app.cw_observe(batch, t.t);
    t.app.key_down_tagged(Key::Exit, t.t, &store(), batch.tag());
    t.app.key_up_tagged(Key::Exit, t.t, &store(), batch.tag());
    assert!(matches!(t.app.screen(), Screen::CwPractice(_)));
    t.app.key_down_tagged(Key::Side(1), t.t, &store(), batch.tag());
    assert_eq!(t.app.cw_wake_ms(t.t), u32::MAX);
}

#[test]
fn cw_preview_back_and_expiry_without_timer_service_disarm() {
    use ferrite_radio::cw_record::{Mode, Recorder};
    let mut t = T::new();
    t.app.inject_cw_recorder(Recorder::new(Mode::A1a, 1000));
    prepare_draft(&mut t);
    tap_now(&mut t, Key::VfoMem);
    tap_now(&mut t, Key::Exit);
    tap_now(&mut t, Key::Digit(3));
    assert!(t.app.cw_recorder().unwrap().trace().is_empty());
    tap_now(&mut t, Key::VfoMem);
    t.t += 10_000;
    tap_now(&mut t, Key::Digit(3));
    assert!(t.app.cw_recorder().unwrap().trace().is_empty());
}

#[test]
fn cw_wake_only_key_knob_and_crossband_stop_cancel_paddle() {
    use crate::screens::activity::Mode;
    for cause in 0..3 {
        let mut t = T::new();
        open(&mut t);
        tap_now(&mut t, Key::Digit(0));
        t.app.key_down(Key::Side(1), t.t, &store());
        assert_eq!(t.app.cw_wake_ms(t.t), 60);
        if cause < 2 {
            t.app.backlight_out();
            t.app.tick(t.t, &t.live, &store());
            assert!(t.app.dark());
            if cause == 0 {
                t.app.knob(1, t.t + 1, &store());
            } else {
                t.app.key_down(Key::Left, t.t + 1, &store());
            }
        } else {
            t.app.radio.mode = Mode::Xb;
            t.app.key_down(Key::Right, t.t + 1, &store());
            assert!(t.app.take_xb_log().is_some_and(|event| !event.on));
        }
        assert_eq!(t.app.cw_wake_ms(t.t + 1), u32::MAX);
        t.app.key_up(Key::Side(1), t.t + 30, &store());
        t.wait(300);
        assert!(t.app.cw.decoded().is_empty());
    }
}

#[test]
fn cw_swapped_paddles_and_mode_b_reach_decoder_without_monitor_or_knob() {
    let mut t = T::new();
    open(&mut t);
    tap_now(&mut t, Key::Digit(0));
    tap_now(&mut t, Key::Digit(0));
    tap_now(&mut t, Key::Slot);
    let at = t.t;
    t.app.key_down(Key::Left, at, &store()); // swapped left is dah
    t.app.key_down(Key::Side(2), at, &store()); // opposite arrives second
    t.app.key_up(Key::Left, at + 10, &store());
    t.app.key_up(Key::Side(2), at + 15, &store());
    step(&mut t, at + 500);
    assert_eq!(t.app.cw.decoded(), b"N");
    assert_eq!(t.app.monitor, 0);
    assert!(t.cmds().iter().all(|cmd| !matches!(cmd, RadioCmd::Monitor { .. })));
}
