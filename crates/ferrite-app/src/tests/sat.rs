//! Satellite mode on the App (chapter 28a): the pass page's radio commands while working a pass (SAT-8, SAT-10,
//! SAT-11), the alarm's toast and the status bar's mark (SAT-12, SAT-20), with the sample satellites predicted on
//! the host as on the radio.

use super::*;
use crate::screens::sat::SatScr;
use ferrite_core::sat::data::{Live, SatData};
use ferrite_core::sat::look::Observer;
use ferrite_core::sat::pass::Pass;

/// Ottawa, as the simulator's fix.
const HERE: (i32, i32, i32) = (454_000_000, -757_000_000, 70);

/// A pass of satellite `sat` (the sample's index) over 30°, from the start of the sample's day.
fn a_pass(sat: u8) -> Pass {
    let mut d = Live::new(crate::sat::SimSats::new(crate::sat::sample()));
    d.tick(Some(crate::sat::SIM_T0), Some(Observer::new(HERE.0, HERE.1, HERE.2)), true, u32::MAX);
    (0..d.passes()).filter_map(|i| d.pass(i)).find(|p| p.sat == sat && p.max_el > 30).expect("a high pass")
}

/// An App with the sample satellites, its clock at `utc`, transmit built and allowed anywhere.
fn sat_app(utc: u32) -> T {
    let mut t = T::new();
    t.app.set.backlight = 0;
    t.app.set.extend_tx = true;
    t.app.radio.tx_built = true;
    t.app.sat_attach(std::boxed::Box::leak(std::boxed::Box::new(Live::new(crate::sat::SimSats::new(crate::sat::sample())))));
    t.app.sat_clock(Some(utc), true, Some(HERE));
    t
}

fn sat_cmds(t: &mut T) -> Vec<RadioCmd> {
    t.cmds().into_iter().filter(|c| matches!(c, RadioCmd::SatRx(_) | RadioCmd::SatUp(_) | RadioCmd::SatTone { .. } | RadioCmd::TxPlan { .. } | RadioCmd::Transmit { .. })).collect()
}

/// SAT-8, SAT-10, SAT-11: working SO-50 overhead: the downlink corrected and retuned, the uplink corrected at the
/// key-up; the first key-up of the pass sends the arming tone (74.4 Hz) for 2 s, then the access tone (67.0 Hz);
/// the next key-up the access tone only; * switches half duplex, even keyed; the trim moves the downlink.
#[test]
fn working_so50_overhead() {
    let p = a_pass(1);
    let mut t = sat_app(p.aos + 120);
    t.open(crate::screens::nav::Dest::Satellites);
    t.wait(3000); // predicted
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(1100);
    let c = sat_cmds(&mut t);
    let down = c.iter().rev().find_map(|c| if let RadioCmd::SatRx(f) = c { Some(*f) } else { None }).expect("the downlink tuned");
    assert!(down.abs_diff(43_679_500) < 1_200 && down != 43_679_500, "436.795 corrected by Doppler: {down}");
    let s = store();
    t.app.key_down(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    let c = sat_cmds(&mut t);
    assert!(c.contains(&RadioCmd::SatTone { tone: 744, hd: false, power: 0 }), "the arming tone first: {c:?}");
    let up = c.iter().find_map(|c| if let RadioCmd::TxPlan { tx, .. } = c { Some(*tx) } else { None }).expect("the uplink planned");
    assert!(up.abs_diff(14_585_000) < 400 && up != 14_585_000, "145.850 corrected: {up}");
    assert!(c.contains(&RadioCmd::Transmit { slot: crate::sat::SAT_SLOT, on: true }));
    assert_eq!(t.app.radio.keyed, Some(crate::sat::SAT_SLOT));
    t.wait(2500);
    let c = sat_cmds(&mut t);
    assert!(c.contains(&RadioCmd::SatTone { tone: 670, hd: false, power: 0 }), "then the access tone: {c:?} {:?} {:?} {:?}", t.app.radio.keyed, (t.app.sat.arm_until, t.app.now, t.app.sat.sent), t.app.screen());
    t.tap(Key::Star);
    assert!(sat_cmds(&mut t).contains(&RadioCmd::SatTone { tone: 670, hd: true, power: 0 }), "* while keyed: half duplex");
    t.app.key_up(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    t.wait(200);
    assert!(sat_cmds(&mut t).contains(&RadioCmd::Transmit { slot: crate::sat::SAT_SLOT, on: false }));
    t.app.key_down(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    let c = sat_cmds(&mut t);
    assert!(!c.contains(&RadioCmd::SatTone { tone: 744, hd: true, power: 0 }), "no arming tone the second time: {c:?}");
    t.app.key_up(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    t.wait(1100);
    let _ = t.cmds();
    t.tap(Key::Right);
    let c = sat_cmds(&mut t);
    let d2 = c.iter().find_map(|c| if let RadioCmd::SatRx(f) = c { Some(*f) } else { None }).expect("retuned");
    assert!((d2 as i32 - down as i32).abs() < 1_000, "the trim and a second's Doppler: {down} -> {d2}");
    assert_eq!(t.app.sat_data().prefs(1).trim, 10, "100 Hz, kept with the satellite");
    t.hold(Key::Exit);
    assert!(t.cmds().contains(&RadioCmd::SatRx(0)), "home: both chips given back (SAT-1)");
}

/// TX-22 (ferrite#935): PTT held on a pass stays on the satellite's screen; let go, hold BACK goes home as ever.
#[test]
fn hold_back_stays_on_a_keyed_pass() {
    let p = a_pass(1);
    let mut t = sat_app(p.aos + 120);
    t.open(crate::screens::nav::Dest::Satellites);
    t.wait(3000); // predicted
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(1100);
    let s = store();
    t.app.key_down(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    assert_eq!(t.app.radio.keyed, Some(crate::sat::SAT_SLOT));
    t.hold(Key::Exit);
    assert!(matches!(t.app.screen(), Screen::Sat(_)) && t.app.radio.keyed == Some(crate::sat::SAT_SLOT), "{}", t.app.screen().name());
    t.app.key_up(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    t.wait(200);
    t.hold(Key::Exit);
    assert_eq!((t.app.screen(), t.app.radio.keyed), (Screen::Home, None));
}

/// SAT-12, SAT-20: an alarm 5 minutes before the rise: the status bar's mark counts down, the toast comes at its
/// lead with the alert tone (never taking the screen), OK on it opens the pass page; the mark goes after the pass.
#[test]
fn alarm_toast_and_mark() {
    let p = a_pass(0);
    let mut t = sat_app(p.aos - 3600);
    t.app.sat_set_alarm(p, 2);
    t.wait(200);
    let m = t.app.sat_mark() & ferrite_ui::widgets::SAT_UP;
    assert!((60..=61).contains(&m), "an hour to the rise: {m}");
    t.app.sat_clock(Some(p.aos - 299), true, Some(HERE));
    t.wait(200);
    assert!(t.app.toast.is_some_and(|x| x.head.as_bytes().starts_with(b"ISS 5 min")), "the toast");
    assert!(t.cmds().iter().any(|c| matches!(c, RadioCmd::Beep { .. })), "the alert tone (0 7 5 3 on)");
    assert_eq!(t.app.screen(), Screen::Home, "it never takes the screen");
    // T2/SAT-21: OK on the toast is refused while keyed: the uplink would move to the alarm's satellite.
    t.app.radio.keyed = Some(crate::sat::SAT_SLOT);
    assert!(!t.app.sat_toast_ok(), "refused while keyed");
    t.app.radio.keyed = None;
    t.tap(Key::Menu);
    assert!(matches!(t.app.screen(), Screen::Sat(s) if s.page == 1 && s.aos == p.aos), "OK on it: the pass page");
    t.app.sat_clock(Some(p.aos + 30), true, Some(HERE));
    t.wait(200);
    assert_eq!(t.app.sat_mark() & ferrite_ui::widgets::SAT_UP, ferrite_ui::widgets::SAT_UP, "UP while overhead");
    t.app.sat_clock(Some(p.los() + 5), true, Some(HERE));
    t.hold(Key::Exit);
    t.wait(200);
    assert_eq!(t.app.sat_mark(), 0, "gone after the pass");
}

/// SAT-22: hold MENU on a pass page opens the satellite's options: Doppler on the 70 cm side only, the uplink's
/// power (Low to start, a press each: Mid, High), duplex, the transponder, the trim back to 0; each kept with the
/// satellite and sent to the radio at once; BACK returns to the page.
#[test]
fn options_page() {
    let p = a_pass(1);
    let mut t = sat_app(p.aos + 120);
    t.open(crate::screens::nav::Dest::Satellites);
    t.wait(3000);
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(1100);
    t.tap(Key::Right);
    let _ = t.cmds();
    t.hold(Key::Menu);
    assert!(matches!(t.app.screen(), Screen::Sat(s) if s.opt == 1), "{:?}", t.app.screen());
    assert_eq!(t.app.sat_data().prefs(1).power, 0, "Low to start");
    t.tap(Key::Digit(2));
    t.tap(Key::Menu);
    assert_eq!(t.app.sat_data().prefs(1).power, 1);
    assert!(sat_cmds(&mut t).contains(&RadioCmd::SatTone { tone: 670, hd: false, power: 1 }), "the next key-up's power");
    t.tap(Key::Up);
    t.tap(Key::Menu);
    assert!(t.app.sat_data().prefs(1).uhf_only, "Doppler on the 70 cm side only");
    t.tap(Key::Digit(3));
    t.tap(Key::Menu);
    assert!(t.app.sat_data().prefs(1).hd);
    t.tap(Key::Digit(5));
    assert_eq!(t.app.sat_data().prefs(1).trim, 10);
    t.tap(Key::Menu);
    assert_eq!(t.app.sat_data().prefs(1).trim, 0, "OK on the trim: back to 0");
    t.tap(Key::Exit);
    assert!(matches!(t.app.screen(), Screen::Sat(s) if s.opt == 0 && s.page == 1), "back on the pass page");
}


/// The satellite source counting its record reads (each one an SPI flash read on the radio).
struct Counting(crate::sat::SimSats, core::cell::Cell<u32>);

impl ferrite_core::sat::SatSource for Counting {
    fn count(&self) -> u8 {
        self.0.count()
    }
    fn get(&self, i: u8) -> Option<ferrite_core::sat::Sat> {
        self.1.set(self.1.get() + 1);
        self.0.get(i)
    }
    fn declination(&self) -> Option<i16> {
        self.0.declination()
    }
    fn prefs(&self, i: u8) -> Option<ferrite_core::sat::data::Prefs> {
        self.0.prefs(i)
    }
    fn set_prefs(&self, i: u8, p: ferrite_core::sat::data::Prefs) {
        self.0.set_prefs(i, p)
    }
}

/// SAT-6 (the radio's key-to-screen time, modelled on the host): ◀▶ on the pass page, while predicting and after:
/// the pixels sent to the panel (0.24 µs a byte on the radio, TERM-40) and the satellite records read (an SPI
/// flash read each), per key and per idle redraw.
#[test]
fn pass_key_to_screen_model() {
    let src: &'static Counting = std::boxed::Box::leak(std::boxed::Box::new(Counting(crate::sat::SimSats::new(crate::sat::sample()), core::cell::Cell::new(0))));
    struct Ref(&'static Counting);
    impl ferrite_core::sat::SatSource for Ref {
        fn count(&self) -> u8 {
            self.0.count()
        }
        fn get(&self, i: u8) -> Option<ferrite_core::sat::Sat> {
            self.0.get(i)
        }
        fn declination(&self) -> Option<i16> {
            self.0.declination()
        }
        fn prefs(&self, i: u8) -> Option<ferrite_core::sat::data::Prefs> {
            self.0.prefs(i)
        }
        fn set_prefs(&self, i: u8, p: ferrite_core::sat::data::Prefs) {
            self.0.set_prefs(i, p)
        }
    }
    let mut t = T::new();
    t.app.set.backlight = 0;
    t.app.sat_attach(std::boxed::Box::leak(std::boxed::Box::new(Live::new(Ref(src)))));
    t.app.sat_clock(Some(crate::sat::SIM_T0), true, Some(HERE));
    let mut fb = FrameBuffer::new();
    t.open(crate::screens::nav::Dest::Satellites);
    t.render(&mut fb);
    let mut keys = 0;
    let (mut px, mut reads) = (0u64, 0u32);
    let (mut ipx, mut ireads, mut idle) = (0u64, 0u32, 0);
    for k in 0..40 {
        // an idle redraw (the frame every 50 ms), then a key and its redraw
        fb.begin_pass();
        let r0 = src.1.get();
        t.wait(100);
        t.render(&mut fb);
        let rep = fb.end_pass(false);
        (ipx, ireads, idle) = (ipx + rep.writes, ireads + src.1.get() - r0, idle + 1);
        if k % 2 == 0 {
            fb.begin_pass();
            let r0 = src.1.get();
            t.tap(Key::Right);
            t.render(&mut fb);
            let rep = fb.end_pass(false);
            (px, reads, keys) = (px + rep.writes, reads + src.1.get() - r0, keys + 1);
        }
    }
    let ms = |p: u64, n: u32| p as f64 * 2.0 * 0.24 / 1000.0 / n as f64;
    std::println!(
        "SAT-6 model: a key {:.1} ms of panel bus and {:.1} records read; an idle redraw {:.1} ms and {:.1} records",
        ms(px, keys),
        reads as f64 / keys as f64,
        ms(ipx, idle),
        ireads as f64 / idle as f64
    );
    assert!(ireads <= idle * 8, "{ireads} records in {idle} idle redraws");
    assert!(reads <= keys * 32, "the pass page reads a bounded number of records a key");
}

/// MENU-25, SAT-22: hold MENU opens the satellite's options from the pass page before the rise and overhead, and
/// from the alarm picker (which it closes); keyed it says so and stays; 0 there is the full menu.
#[test]
fn hold_menu_on_every_satellite_page() {
    let p = a_pass(1);
    let mut t = sat_app(p.aos - 600);
    let opts = |t: &T| matches!(t.app.screen(), Screen::Sat(s) if s.opt == 1);
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(200);
    t.hold(Key::Menu);
    assert!(opts(&t), "the pass page before the rise: {:?}", t.app.screen());
    t.tap(Key::Digit(0));
    assert!(matches!(t.app.screen(), Screen::Advanced(_)), "0: the full menu");
    t.tap(Key::Exit);
    assert!(matches!(t.app.screen(), Screen::Sat(s) if s.opt == 0), "BACK: the pass page: {:?}", t.app.screen());
    t.tap(Key::Hash);
    assert!(matches!(t.app.screen(), Screen::Sat(s) if s.picker != 0));
    t.hold(Key::Menu);
    assert!(matches!(t.app.screen(), Screen::Sat(s) if s.opt == 1 && s.picker == 0), "the picker: closed, the options");
    t.tap(Key::Exit);
    t.app.sat_clock(Some(p.aos + 60), true, Some(HERE));
    t.wait(1100);
    t.hold(Key::Menu);
    assert!(opts(&t), "the pass page overhead");
    t.tap(Key::Exit);
    let s = store();
    t.app.key_down(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    t.wait(200);
    assert!(matches!(t.app.screen(), Screen::Sat(s) if s.page & 0x80 != 0), "keyed");
    t.hold(Key::Menu);
    assert!(matches!(t.app.screen(), Screen::Sat(s) if s.opt == 0 && s.page & 0x80 != 0), "keyed: no options");
    assert!(t.app.toast.is_some_and(|x| x.body.as_bytes().starts_with(b"after you release")), "it says why");
    t.app.key_up(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
}

/// SAT-6, SAT-22 (decision 341): the options' Lowest pass, 10° to start: no pass under it is listed; OK steps it
/// (15°) and the passes are predicted again without the lower ones; 0° lists them all.
#[test]
fn minimum_elevation_on_the_options_page() {
    let p = a_pass(0);
    let mut t = sat_app(crate::sat::SIM_T0);
    t.open(crate::screens::nav::Dest::Satellites);
    t.wait(3000);
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(200);
    let d = |t: &T| (0..t.app.sat_data().passes()).filter_map(|i| t.app.sat_data().pass(i)).collect::<Vec<_>>();
    let ten = d(&t);
    assert!(!ten.is_empty() && ten.iter().all(|p| p.max_el >= 10), "10° to start");
    t.hold(Key::Menu);
    t.tap(Key::Digit(6));
    let mut v = Buf::<16>::new();
    crate::screens::sat::opt_value(&t.app, 0, 6, &mut v);
    assert_eq!(v.as_bytes(), "10\u{b0}".as_bytes());
    t.tap(Key::Menu);
    assert_eq!(t.app.settings().sat_min_el, 3);
    t.wait(3000);
    let fifteen = d(&t);
    assert!(fifteen.iter().all(|p| p.max_el >= 15) && fifteen.len() < ten.len(), "predicted again, the lower ones gone");
    for _ in 0..3 {
        t.tap(Key::Menu); // 20, then round to 0, 5
    }
    assert_eq!(t.app.settings().sat_min_el, 1);
    for _ in 0..4 {
        t.tap(Key::Menu); // 10, 15, 20, then 0
    }
    assert_eq!(t.app.settings().sat_min_el, 0);
    t.wait(3000);
    assert!(d(&t).iter().any(|p| p.max_el < 10), "0°: the low ones too");
}

/// SAT-6, PWR-26.1: the radio predicts in time slices ([`App::sat_work`]): a slice runs while the platform says
/// there is time, a long enough one finishes; closed, nothing is predicted and the governor's reason is gone.
#[test]
fn prediction_in_time_slices() {
    let mut t = sat_app(crate::sat::SIM_T0);
    t.wait(200);
    // until Nov 3 the source said busy whenever the screen wasn't open: the governor's predict reason held the
    // build's speed from power on whenever satellites, a clock and a position were there
    assert!(!t.app.sat_busy(), "closed: not predicting (the clock may drop)");
    t.open(crate::screens::nav::Dest::Satellites);
    assert!(t.app.sat_busy());
    let mut n = 0;
    assert!(t.app.sat_work(&mut || {
        n += 1;
        n <= 3
    }));
    assert_eq!(n, 4, "three chunks, then out of time");
    assert!(!t.app.sat_work(&mut || true), "a long slice finishes it");
    assert!(t.app.sat_data().passes() > 10);
    assert_eq!(t.app.clock_reasons(&t.live, t.t) & ferrite_core::clocktree::why::PREDICT, 0);
    t.hold(Key::Exit);
    assert!(!t.app.sat_busy(), "closed again");
}

/// SAT-1 to SAT-22 (DISP-25): the pass page draws a whole screen in each of its states: before the rise (its
/// timeline), overhead, keyed (the transmit page), the alarm picker, each option row; and BACK lands home.
#[test]
fn every_satellite_page_draws() {
    let p = a_pass(1);
    let mut t = sat_app(p.aos - 600);
    let mut fb = FrameBuffer::new();
    let mut drew = |t: &mut T, what: &str| {
        t.render(&mut fb);
        let n = count_px(&fb, 20, 300, |c| c != ferrite_ui::gfx::BG);
        assert!(n > 500, "{what}: drew little ({n} px): {:?}", t.app.screen());
    };
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(1100);
    drew(&mut t, "the pass page before the rise");
    t.tap(Key::Hash);
    drew(&mut t, "the alarm picker");
    assert_eq!(t.app.screen().hints(&t.app).as_slice(), [("OK", "Set"), ("\x18\x19", "Choose"), ("BACK", "Cancel")]);
    for _ in 0..3 {
        t.tap(Key::Down);
        drew(&mut t, "the picker, another row");
    }
    t.tap(Key::Exit);
    t.app.sat_clock(Some(p.aos + (p.los() - p.aos) / 2), true, Some(HERE));
    t.wait(1100);
    drew(&mut t, "the pass page overhead");
    assert_eq!(t.app.screen().hints(&t.app).as_slice(), [("PTT", "Talk"), ("\x1b\x1a", "Trim"), ("1-5", "Mode")]);
    t.hold(Key::Menu);
    for _ in 0..8 {
        drew(&mut t, "an option row");
        t.tap(Key::Down);
    }
    t.tap(Key::Exit);
    let s = store();
    t.app.radio.tx_built = true; // the harness's device report clears it on the way
    t.app.key_down(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    t.wait(1100);
    assert!(matches!(t.app.screen(), Screen::Sat(x) if x.page & 0x80 != 0), "keyed: {:?} {:?}", t.app.screen(), t.app.radio.keyed);
    drew(&mut t, "keyed: the transmit page");
    t.tap(Key::Right);
    t.wait(300);
    drew(&mut t, "keyed, the trim moved");
    t.app.key_up(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    t.wait(300);
    t.app.sat_clock(Some(p.los() + 60), true, Some(HERE));
    t.wait(1100);
    drew(&mut t, "the pass page after the set");
    t.hold(Key::Exit);
    assert_eq!(t.app.screen(), Screen::Home);
}

/// The closed-squelch threshold is always 250 Hz. Open squelch follows the selected threshold
/// and leaves at least two seconds between tunes, even with the 250 Hz step selected.
#[test]
fn downlink_squelch_thresholds_and_dwell() {
    let p = a_pass(1);
    let peak = p.aos + p.tmax as u32;
    for (open, keyed, idx, step) in [
        (false, false, 3, 25), (true, false, 0, 100), (true, false, 1, 50),
        (true, false, 2, 25), (true, false, 3, 250), (true, true, 1, 100), (true, true, 2, 100),
    ] {
        let mut t = sat_app(peak - 100);
        t.app.set.sat_doppler = idx << 1;
        t.live.mode = ferrite_core::msg::ModeLive::Sat { open, rssi: 0 };
        t.live.tx.keyed = keyed;
        t.app.sat.cur = Some(p);
        t.app.screen = Screen::Sat(SatScr::pass_of(&p));
        t.wait(100);
        let mut last = t.app.sat.sent.0;
        let _ = sat_cmds(&mut t);
        let mut last_tune = t.app.sat_now().unwrap();
        let mut count = 0;
        for second in peak - 99..=peak + 100 {
            t.app.sat_clock(Some(second), true, Some(HERE));
            t.wait(100);
            for c in sat_cmds(&mut t) {
                if let RadioCmd::SatRx(f) = c {
                    assert!(f.abs_diff(last) >= step, "step {step}, from {last} to {f}");
                    assert!(!open || second - last_tune >= 2, "dwell from {last_tune} to {second}");
                    (last, last_tune) = (f, second);
                    count += 1;
                }
            }
            let (_, _, tp, pr) = t.app.sat_cur().unwrap();
            let look = t.app.sat_data().look(p.sat, second).unwrap();
            let (want, _) = crate::sat::corrected(&tp, &look, &pr);
            if !open || second - last_tune >= 2 {
                assert!(want.abs_diff(last) < step, "step {step}, wanted {want}, sent {last}");
            }
        }
        assert!(count >= 2, "expected a retune sequence for step {step}");
    }
}

fn auto_fixture(p: Pass, utc: u32) -> T {
    let mut t = sat_app(utc);
    t.app.set.sat_doppler = 1;
    t.app.sat_set_alarm(p, 2);
    t
}

fn assert_no_tx(cmds: &[RadioCmd]) {
    assert!(!cmds.iter().any(|c| matches!(c, RadioCmd::TxPlan { .. } | RadioCmd::Transmit { .. })), "{cmds:?}");
}

#[test]
fn sat_auto_engage_alarm_to_los_keeps_operator_slot_without_transmitting() {
    let p = a_pass(1);
    let mut t = auto_fixture(p, p.aos - 300);
    t.app.active = 1;
    t.wait(100);
    assert_eq!(t.app.screen, Screen::Home);
    assert!(t.app.toast.is_some_and(|x| x.head.as_bytes().ends_with(b"5 min")));
    assert_no_tx(&sat_cmds(&mut t));

    t.app.sat_clock(Some(p.aos - 16), true, Some(HERE));
    t.wait(100);
    assert_eq!(t.app.screen, Screen::Home);
    t.app.sat_clock(Some(p.aos - 15), true, Some(HERE));
    t.wait(100);
    assert!(matches!(t.app.screen, Screen::Sat(s) if s.aos == p.aos));
    let (_, _, tp, pref) = t.app.sat_cur().unwrap();
    let look = t.app.sat_data().look(p.sat, p.aos).unwrap();
    let down = crate::sat::corrected(&tp, &look, &pref).0;
    let cmds = sat_cmds(&mut t);
    assert!(cmds.contains(&RadioCmd::SatRx(down)), "{cmds:?}");
    assert_no_tx(&cmds);
    t.app.sat_clock(Some(p.aos - 1), true, Some(HERE));
    t.wait(100);
    assert_eq!(t.app.sat.sent.0, down, "hold the AOS frequency before rise");

    t.app.sat_clock(Some(p.aos + p.tmax as u32), true, Some(HERE));
    t.wait(100);
    let cmds = sat_cmds(&mut t);
    assert!(cmds.iter().any(|c| matches!(c, RadioCmd::SatRx(f) if *f != down)));
    assert_no_tx(&cmds);

    t.app.sat_clock(Some(p.los() + 14), true, Some(HERE));
    t.wait(100);
    assert!(t.app.sat_auto_active());
    assert_no_tx(&sat_cmds(&mut t)); // Drain any previous sampled-frequency command before the return tick.
    t.app.active = 0; // The operator changed slots during the pass.
    t.app.sat_clock(Some(p.los() + 15), true, Some(HERE));
    t.wait(100);
    assert_eq!(t.app.screen, Screen::Home);
    assert_eq!(t.app.active, 0);
    let cmds = t.cmds();
    assert!(!cmds.iter().any(|c| matches!(c, RadioCmd::Active(_))));
    assert_eq!(cmds.iter().filter(|c| matches!(c, RadioCmd::SatRx(_))).collect::<Vec<_>>(), [&RadioCmd::SatRx(0)]);
    assert_no_tx(&cmds);
    let mut label = ferrite_ui::text::Buf::<16>::new();
    crate::screens::sat::opt_value(&t.app, p.sat, 7, &mut label);
    assert_eq!(label.as_bytes(), b"On (re-arm)");
    t.app.sat_set_alarm(p, 2);
    crate::screens::sat::opt_value(&t.app, p.sat, 7, &mut label);
    assert_eq!(label.as_bytes(), b"On");
}

#[test]
fn sat_auto_engage_respects_busy_gates_and_manual_back() {
    let p = a_pass(1);
    for block in 0..7 {
        let mut t = auto_fixture(p, p.aos);
        match block {
            0 => t.app.set.sat_doppler = 0,
            1 => t.live.tx.keyed = true,
            2 => t.app.radio.data_keyed = true,
            3 => t.live.slots[0].scanning = true,
            4 => t.live.slots[0].squelch_open = true,
            5 => t.app.set.lpm = 1,
            _ => t.open(crate::screens::nav::Dest::Group(3)),
        }
        t.wait(100);
        assert!(!t.app.sat_auto_active(), "gate {block}");
        assert!(!sat_cmds(&mut t).iter().any(|c| matches!(c, RadioCmd::SatRx(_))), "gate {block}");
    }

    let mut t = auto_fixture(p, p.aos);
    t.app.watch = 1;
    t.live.slots[1].squelch_open = true;
    t.wait(100);
    assert!(t.app.watched_rx(), "receiving on watched B while A is quiet");
    assert_eq!(t.app.screen(), Screen::Home);
    assert!(sat_cmds(&mut t).is_empty(), "watched reception must keep its receivers");
    t.live.slots[1].squelch_open = false;
    t.app.sstv.set_watch_claimed(true);
    t.wait(100);
    assert_eq!(t.app.screen(), Screen::Home, "do not interrupt an SSTV capture");
    t.app.sstv.set_watch_claimed(false);
    t.wait(100);
    assert!(t.app.sat_auto_active(), "start when the watched reception clears during the pass");
    t.tap(Key::Exit);
    assert_eq!(t.app.screen(), Screen::Home);
    t.wait(1000);
    assert!(!t.app.sat_auto_active());
    t.app.sat_set_alarm(p, 2);
    t.wait(100);
    assert!(t.app.sat_auto_active(), "explicit re-arm clears suppression");
}

#[test]
fn sat_auto_return_defers_while_radio_is_still_keyed() {
    let p = a_pass(1);
    let mut t = auto_fixture(p, p.aos);
    t.wait(100);
    assert!(t.app.sat_auto_active());
    let engaged = t.app.sat.cur.expect("the actual pass at engagement, after forecast refinement");
    t.live.tx.keyed = true;
    t.app.sat_clock(Some(engaged.los() + 45), true, Some(HERE));
    t.wait(100);
    assert_eq!(t.app.sat.cur, Some(engaged));
    assert!(t.app.sat_auto_active());
    t.live.tx.keyed = false;
    t.wait(100);
    assert_eq!(t.app.screen(), Screen::Home);
}

#[test]
fn sat_auto_owned_pass_uses_refined_los_before_return() {
    let p = a_pass(1);
    let mut t = auto_fixture(p, p.aos - 15);
    t.wait(3000);
    let Screen::Sat(screen) = t.app.screen else { panic!("auto-owned pass page") };
    let data = t.app.sat_data();
    let refined = (0..data.passes()).filter_map(|i| data.pass(i))
        .find(|q| q.sat == p.sat && q.aos.abs_diff(screen.aos) < 120)
        .expect("the predictor has refreshed the engaged pass");
    let original = Pass { dur: refined.dur - 30, ..refined };
    t.app.sat.cur = Some(original);
    t.app.sat_follow(screen);
    assert_eq!(t.app.sat.cur, Some(refined));
    t.app.sat_clock(Some(original.los() + 15), true, Some(HERE));
    t.wait(100);
    assert!(t.app.sat_auto_active(), "the old LOS must not end the pass");
    t.app.sat_clock(Some(refined.los() + 15), true, Some(HERE));
    t.wait(100);
    assert_eq!(t.app.screen(), Screen::Home);
}

#[test]
fn satellite_option_rows_keep_their_independent_values() {
    let p = a_pass(1);
    let mut t = auto_fixture(p, p.aos);
    t.wait(100);
    t.hold(Key::Menu);
    t.tap(Key::Digit(8));
    for step in [1, 2, 3, 0] {
        t.tap(Key::Menu);
        assert_eq!(t.app.sat_rx_step_index(), step);
        assert!(t.app.sat_auto_enabled());
    }
    t.tap(Key::Digit(7));
    t.tap(Key::Menu);
    assert!(!t.app.sat_auto_enabled());
    assert_eq!(t.app.sat_rx_step_index(), 0);
}

/// SAT-22.1: hold 2 on the pass page cycles the satellite's uplink power, Low, Mid, High and round, as hold 2 cycles
/// TX power on home (KEY-11): a popup names it, the options page shows the same value, the radio gets it for the
/// next key-up; a tap of 2 still picks the second transponder.
#[test]
fn hold_2_cycles_the_uplink_power() {
    let p = a_pass(1);
    let mut t = sat_app(p.aos + 120);
    t.open(crate::screens::nav::Dest::Satellites);
    t.wait(3000);
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(1100);
    let _ = t.cmds();
    assert_eq!(t.app.sat_data().prefs(1).power, 0, "Low to start");
    for want in [1u8, 2, 0] {
        t.hold(Key::Digit(2));
        let pop = t.app.toast.filter(|x| x.center).map(|x| (std::string::String::from_utf8_lossy(x.head.as_bytes()).into_owned(), std::string::String::from_utf8_lossy(x.body.as_bytes()).into_owned()));
        assert_eq!(pop.as_ref().map(|p| p.0.as_str()), Some("Uplink power"), "{pop:?}");
        assert_eq!(pop.map(|p| p.1).as_deref(), Some(["Low", "Mid", "High"][want as usize]));
        assert_eq!(t.app.sat_data().prefs(1).power, want);
        t.wait(1100);
        assert!(sat_cmds(&mut t).iter().any(|c| matches!(c, RadioCmd::SatTone { power, .. } if *power == want)), "the next key-up's power: {want}");
    }
    assert!(matches!(t.app.screen(), Screen::Sat(s) if s.page == 1 && s.opt == 0), "still on the pass page");
}

/// SAT-24: the satellite screen keeps the display lit from 5 minutes before a pass's rise to 5 minutes after its
/// set: dark before the window (the 5 s backlight time), woken as it opens, lit through the pass and the 5 minutes
/// after, dark again past them; never with the screen closed.
#[test]
fn display_stays_lit_around_a_pass() {
    let p = a_pass(1);
    let mut t = sat_app(p.aos - 900);
    t.app.set.backlight = 1; // 5 s
    t.open(crate::screens::nav::Dest::Satellites);
    while t.app.sat_data().state() == ferrite_core::sat::data::State::Busy || t.app.sat_data().passes() == 0 {
        t.wait(100);
    }
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    // the clock set: a jump predicts again (SAT-6), waited for
    let at = |t: &mut T, utc: u32| {
        t.app.sat_clock(Some(utc), true, Some(HERE));
        t.wait(100);
        while t.app.sat_data().state() == ferrite_core::sat::data::State::Busy {
            t.wait(100);
        }
    };
    // the pass page
    at(&mut t, p.aos - 600);
    t.wait(6000);
    assert!(t.app.dark(), "10 min before the rise: the usual timer");
    at(&mut t, p.aos - 290);
    t.wait(200);
    assert!(!t.app.dark(), "5 min before: woken");
    t.wait(10_000);
    assert!(!t.app.dark(), "and kept lit");
    at(&mut t, p.aos + 60);
    t.wait(10_000);
    assert!(!t.app.dark(), "during the pass");
    at(&mut t, p.los() + 280);
    t.wait(10_000);
    assert!(!t.app.dark(), "up to 5 min after the set (the page has moved on to the next pass)");
    at(&mut t, p.los() + 310);
    t.wait(6000);
    assert!(t.app.dark(), "past the 5 min: the usual timer");
    // closed
    t.wake();
    t.hold(Key::Exit);
    assert!(!matches!(t.app.screen(), Screen::Sat(_)));
    t.wait(6000);
    assert!(t.app.dark(), "the screen closed: the usual timer, pass or not");
    assert_eq!(t.app.sat.awake_until, 0, "the window's end let go with the screen");
}
/// SAT-1, SAT-25 (decision 503): with no pass open the Radio task is told satellite mode with nothing tuned
/// (`SAT_IDLE`), never left on home with the open downlink's monitor latched on the active slot (its route and the
/// amp open on the noise); a pass page tunes its downlink at once.
#[test]
fn no_pass_tunes_no_downlink() {
    let idle = RadioCmd::SatRx(ferrite_core::msg::SAT_IDLE);
    let down = |c: &[RadioCmd]| c.iter().any(|c| matches!(c, RadioCmd::SatRx(f) if *f > ferrite_core::msg::SAT_IDLE));
    let p = a_pass(1);
    // a satellite since deleted: the page is open, the pass is gone
    let mut t = sat_app(p.aos + 120);
    t.app.sat.cur = Some(Pass { sat: 200, ..p });
    t.open(crate::screens::nav::Dest::Satellites);
    t.wait(1100);
    let c = sat_cmds(&mut t);
    assert!(c.contains(&idle) && !down(&c), "a gone satellite's pass: {c:?}");
    // a pass tunes it
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(1100);
    assert!(down(&sat_cmds(&mut t)), "the pass: its downlink");
}
/// LINK-20.16: remote PTT on a satellite screen (a pass page) is refused before anything is pressed:
/// nothing keyed, no uplink tuned; the satellite's PTT is the radio's own. (It used to key the uplink for a moment,
/// then let go: black, Nov 30, 2026.)
#[test]
fn remote_ptt_refused_on_the_satellite_screens() {
    let p = a_pass(1);
    let mut t = sat_app(p.aos + (p.los() - p.aos) / 2);
    let s = store();
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(1100);
    let _ = t.cmds();
    let now = t.t;
    let a = t.app.active();
    assert_eq!(t.app.remote_key(a, crate::remote::BY_CABLE, now, &s), Err(txt!("satellites: PTT on the radio")));
    assert!(t.app.radio.keyed.is_none(), "nothing keyed");
    assert!(!sat_cmds(&mut t).iter().any(|c| matches!(c, RadioCmd::Transmit { .. } | RadioCmd::SatUp(_))), "nothing transmitted");
}

/// SAT-10.1, APRS-18 (upstream `d3d0f943`): satellite mode opened with C the active APRS slot: PTT on the pass
/// page keys the uplink, never opens Send Message. RED: compose opens instead.
#[test]
fn ptt_on_a_pass_keys_with_c_the_aprs_slot() {
    let p = a_pass(1);
    let mut t = sat_app(p.aos + 120);
    t.app.set_aprs_mode(true);
    t.app.active = crate::aprs::APRS_SLOT;
    assert!(t.app.aprs_slot(t.app.active));
    t.open(crate::screens::nav::Dest::Satellites);
    t.wait(3000);
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(1100);
    let _ = t.cmds();
    let s = store();
    t.app.key_down(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    assert!(matches!(t.app.screen(), Screen::Sat(_)), "still on the pass: {:?}", t.app.screen());
    assert_eq!(t.app.radio.keyed, Some(crate::sat::SAT_SLOT), "the uplink keyed");
    assert!(sat_cmds(&mut t).contains(&RadioCmd::Transmit { slot: crate::sat::SAT_SLOT, on: true }));
    t.app.key_up(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    assert_eq!(t.app.radio.keyed, None);
    assert!(sat_cmds(&mut t).contains(&RadioCmd::Transmit { slot: crate::sat::SAT_SLOT, on: false }));
    t.wait(200);
    assert_eq!(t.app.screen(), Screen::Sat(SatScr::pass_of(&p)));
}

/// SAT-10.1: the empty pass screen owns PTT too. Without a pass there is no uplink to key.
#[test]
fn ptt_without_a_pass_neither_keys_nor_opens_compose() {
    let mut t = sat_app(crate::sat::SIM_T0);
    t.app.set_aprs_mode(true);
    t.app.active = crate::aprs::APRS_SLOT;
    t.app.screen = Screen::Sat(SatScr::OPEN);
    t.app.sat.cur = None;
    let _ = t.cmds();
    let s = store();
    t.app.key_down(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    assert_eq!(t.app.screen(), Screen::Sat(SatScr::OPEN));
    assert!(t.app.radio.keyed.is_none());
    t.app.key_up(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    assert_no_tx(&sat_cmds(&mut t));
}

/// A two-satellite source whose order can be swapped or one removed (SAT-21's list rewritten under an open page).
static SWAP_MODE: core::sync::atomic::AtomicU8 = core::sync::atomic::AtomicU8::new(0);
static SWAP_VER: core::sync::atomic::AtomicU32 = core::sync::atomic::AtomicU32::new(1);
#[inline] fn mode() -> u8 { SWAP_MODE.load(core::sync::atomic::Ordering::Relaxed) }
#[inline] fn version() -> u32 { SWAP_VER.load(core::sync::atomic::Ordering::Relaxed) }

struct SwapSrc;

impl ferrite_core::sat::SatSource for SwapSrc {
    fn count(&self) -> u8 {
        if mode() == 2 { 1 } else { 2 }
    }
    fn get(&self, i: u8) -> Option<ferrite_core::sat::Sat> {
        if i >= self.count() {
            return None;
        }
        let all = crate::sat::sample();
        let k = match mode() {
            1 if i < 2 => 1 - i,
            // only the second satellite is left
            2 => i + 1,
            _ => i,
        } as usize;
        Some(all[k])
    }
    fn version(&self) -> u32 {
        version()
    }
}

/// SAT-21: the keyed uplink follows its catalogue number when the list order is written again, and ends when the
/// satellite is gone from the list.
#[test]
fn keyed_uplink_follows_its_catalogue_number_and_ends_when_it_is_gone() {
    use ferrite_core::sat::SatSource as _;
    SWAP_MODE.store(0, core::sync::atomic::Ordering::Relaxed);
    SWAP_VER.store(1, core::sync::atomic::Ordering::Relaxed);
    let mut probe = Live::new(SwapSrc);
    probe.tick(Some(crate::sat::SIM_T0), Some(Observer::new(HERE.0, HERE.1, HERE.2)), true, u32::MAX);
    let p = (0..probe.passes()).filter_map(|i| probe.pass(i)).find(|p| p.sat == 0 && p.max_el > 30).expect("a high pass");
    let id0 = probe.sat(0).unwrap().id;
    assert_eq!(probe.sat(1).unwrap().id != id0, true, "two distinct satellites");
    let mut t = sat_app(p.aos + 120);
    t.app.sat_attach(std::boxed::Box::leak(std::boxed::Box::new(Live::new(SwapSrc))));
    t.open(crate::screens::nav::Dest::Satellites);
    t.wait(3000);
    t.app.sat.cur = Some(p);
    t.app.screen = Screen::Sat(SatScr::pass_of(&p));
    t.wait(1100);
    let s = store();
    t.app.key_down(Key::Ptt(ferrite_core::keys::PTT_A), t.t, &s);
    assert_eq!(t.app.radio.keyed, Some(crate::sat::SAT_SLOT));
    let up0 = t.app.sat.sent.1;
    assert!(up0 != 0, "an uplink planned");

    // the list is written again with the two places swapped: the page and the uplink stay with the catalogue number
    SWAP_MODE.store(1, core::sync::atomic::Ordering::Relaxed);
    SWAP_VER.fetch_add(1, core::sync::atomic::Ordering::Relaxed);
    t.wait(600);
    assert_eq!(t.app.sat.cur.and_then(|q| t.app.sat_data().sat(q.sat)).map(|x| x.id), Some(id0), "still the same satellite");
    assert_eq!(t.app.sat.sent.1, up0, "the transmit frequency does not move");
    assert_eq!(t.app.radio.keyed, Some(crate::sat::SAT_SLOT));

    // that satellite is gone while keyed: no pass, and the transmitter ends
    SWAP_MODE.store(2, core::sync::atomic::Ordering::Relaxed);
    SWAP_VER.fetch_add(1, core::sync::atomic::Ordering::Relaxed);
    assert_eq!(mode(), 2);
    assert_eq!(t.app.sat_data().sats(), 1, "only the second satellite is left");
    assert!(t.app.sat_data().sat(1).is_none(), "the open satellite's place is empty");
    t.wait(600);
    assert!(t.app.sat_cur().is_none(), "no satellite, no pass");
    assert!(sat_cmds(&mut t).iter().any(|c| matches!(c, RadioCmd::Transmit { slot, on: false } if *slot == crate::sat::SAT_SLOT)), "unkeyed");
    assert_eq!(t.app.radio.keyed, None, "never left keyed on the old frequency");
}
