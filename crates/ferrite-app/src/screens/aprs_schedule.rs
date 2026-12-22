//! APRS beacon schedule readout (M3): the position beacon's enable
//! state, the GPS fix age, and the time until the next send, plus a note that this build has no separate `T#`
//! telemetry schedule (telemetry rides in the position comment). The next send is computed with the sender's own
//! [`crate::aprs::beacon_due`]/[`crate::aprs::LastBeacon`] rule; the screen keeps no timer of its own.

use super::{Cx, HintList, View};
use crate::aprs::LastBeacon;
use crate::chan::ChannelStore;
use crate::data::{AprsCfg, Fix};
use crate::keys::{KeyEvent, Press};
use crate::{App, MENU_TIMEOUT_MS};
use ferrite_core::keys::Key;
use ferrite_core::msg::GpsState;
use ferrite_ui::gfx::*;
use ferrite_ui::panel::Panel;
use ferrite_ui::text::Buf;
use ferrite_ui::widgets::KvStyle;
use ufmt::uwrite;

const KV_SCHEDULE: KvStyle = KvStyle { vx: 88, right: false, base: 0, line: true, wrap: false };

/// Read-only: the beacon schedule. No state, so no cursor and no knob.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct AprsSchedule;

impl crate::screens::shared::MixIn for AprsSchedule {
    fn mix(&self, m: crate::screens::shared::Mix) -> crate::screens::shared::Mix {
        m
    }
}

/// The position beacon's enable state and mode, as 0 5 6 1 names it; the colour says on, manual or off.
fn beacon_mode(c: &AprsCfg, b: &mut Buf<24>) -> u16 {
    b.clear();
    match (c.mode(), c.every_min()) {
        (0, _) => {
            b.set(crate::text::load(txt!("Off")).as_bytes());
            SUB
        }
        (_, Some(m)) => {
            let _ = uwrite!(b, "Every {} min", m);
            GREEN
        }
        _ if c.smart() => {
            b.set(crate::text::load(txt!("Smart")).as_bytes());
            GREEN
        }
        _ => {
            b.set(crate::text::load(txt!("Manual")).as_bytes());
            AMBER
        }
    }
}

/// The age of the GPS fix the next beacon would send, or the receiver's state when it has none.
fn fix_age(gps: GpsState, fix: Option<Fix>, b: &mut Buf<24>) -> u16 {
    b.clear();
    match gps {
        GpsState::Off => {
            b.set(crate::text::load(txt!("GPS off")).as_bytes());
            SUB
        }
        GpsState::Searching => {
            b.set(crate::text::load(txt!("Searching")).as_bytes());
            AMBER
        }
        GpsState::Fix => match fix {
            Some(f) if f.age_s < 2 => {
                b.set(crate::text::load(txt!("just now")).as_bytes());
                TEXT
            }
            Some(f) if f.age_s < 60 => {
                let _ = uwrite!(b, "{} s ago", f.age_s);
                TEXT
            }
            Some(f) => {
                let _ = uwrite!(b, "{} min {} s ago", f.age_s / 60, f.age_s % 60);
                TEXT
            }
            None => {
                b.set(crate::text::load(txt!("no fix")).as_bytes());
                SUB
            }
        },
    }
}

/// What the countdown shows changes once a second under a minute and once a minute above: that bucket, so the
/// render gate redraws exactly when the text would.
fn countdown_bucket(s: Option<u32>) -> u32 {
    match s {
        None => u32::MAX,
        Some(s) if s < 60 => s,
        Some(s) => 60 + s.div_ceil(60),
    }
}

/// Time until the next automatic beacon, from [`crate::aprs::next_beacon_s`] (the sender's own rule, no timer).
fn next_send(c: &AprsCfg, last: Option<LastBeacon>, now_s: u32, fix: Option<Fix>, waiting: bool, ariss: bool, b: &mut Buf<24>) -> u16 {
    b.clear();
    if c.mode() == 0 {
        b.set(crate::text::load(txt!("Off")).as_bytes());
        return SUB;
    }
    if ariss {
        // The sender drops every automatic beacon while the ARISS profile holds slot C.
        b.set(crate::text::load(txt!("Held by ARISS")).as_bytes());
        return AMBER;
    }
    if waiting {
        b.set(crate::text::load(txt!("Waiting for relay")).as_bytes());
        return AMBER;
    }
    if c.mode() == 1 {
        b.set(crate::text::load(txt!("Manual only")).as_bytes());
        return AMBER;
    }
    match crate::aprs::next_beacon_s(c, last, now_s, fix) {
        // Due, but the sender sends nothing without a fix it may call current (`fresh`): it waits for one.
        Some(0) if crate::aprs::fresh(fix, c).is_none() => {
            b.set(crate::text::load(txt!("Waiting for GPS fix")).as_bytes());
            AMBER
        }
        Some(0) => {
            b.set(crate::text::load(txt!("Due now")).as_bytes());
            GREEN
        }
        Some(s) if s < 60 => {
            let _ = uwrite!(b, "In {} s", s);
            TEXT
        }
        Some(s) => {
            let _ = uwrite!(b, "In {} min", s.div_ceil(60));
            TEXT
        }
        None if c.smart() => {
            b.set(crate::text::load(txt!("On movement")).as_bytes());
            TEXT
        }
        None => {
            b.set(crate::text::load(txt!("Off")).as_bytes());
            SUB
        }
    }
}

impl View for AprsSchedule {
    fn name(self) -> crate::text::Txt {
        txt!("APRS schedule")
    }

    fn title(self, _: &App, b: &mut Buf<10>) {
        b.set(crate::text::load(txt!("Schedule")).as_bytes());
    }

    fn timeout(self) -> Option<u32> {
        Some(MENU_TIMEOUT_MS)
    }

    fn key(self, app: &mut App, e: KeyEvent, _: &impl ChannelStore) {
        if (e.key, e.press) == (Key::Exit, Press::Short) {
            app.back();
        }
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, cx: &Cx<impl ChannelStore>) {
        let data = cx.store.data();
        let dev = cx.dev;
        app.page(lcd, ());
        let fix = data.fix();
        let cfg = data.aprs_cfg();
        let beacon = data.beacon();
        let (last, now_s) = data.beacon_inputs().unwrap_or((None, 0));
        let left = countdown_bucket(crate::aprs::next_beacon_s(&cfg, last, now_s, fix));
        if !app.gate((self, data.version(), dev.clock_min, dev.gps as u8, fix.map(|f| f.age_s), left, beacon.waiting, beacon.ariss)) {
            return;
        }
        let row = |i: usize| 23 + i as i32 * 23;

        let mut b = Buf::<24>::new();
        let c0 = beacon_mode(&cfg, &mut b);
        let mut v = Buf::<24>::new();
        v.set(b.as_bytes());
        if beacon.waiting {
            v.push(crate::text::load(txt!(" \u{b7} waiting")).as_bytes());
        }
        app.kv(lcd,  0,  row(0),  23,  &KV_SCHEDULE, crate::text::load(txt!("Beacon")).as_bytes(),  v.as_bytes(),  if beacon.waiting { AMBER } else { c0 },  false);

        let c1 = fix_age(dev.gps, fix, &mut b);
        app.kv(lcd,  1,  row(1),  23,  &KV_SCHEDULE, crate::text::load(txt!("Fix age")).as_bytes(),  b.as_bytes(),  c1,  false);

        let c2 = next_send(&cfg, last, now_s, fix, beacon.waiting, beacon.ariss, &mut b);
        app.kv(lcd,  2,  row(2),  23,  &KV_SCHEDULE, crate::text::load(txt!("Next send")).as_bytes(),  b.as_bytes(),  c2,  false);

        // No separate `T#` telemetry schedule exists in this build: telemetry rides in the position comment.
        b.set(crate::text::load(txt!("Position only, no T#")).as_bytes());
        app.kv(lcd,  3,  row(3),  23,  &KV_SCHEDULE, crate::text::load(txt!("Telemetry")).as_bytes(),  b.as_bytes(),  SUB,  false);
    }

    fn hints(self, _: &App) -> HintList {
        crate::hints!("BACK" "Back").list()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::aprs::{beacon_due, AprsCfg, LastBeacon};
    use crate::data::{Fix, Pos};
    use ferrite_core::msg::GpsState;

    fn fix(age_s: u16) -> Fix {
        Fix { pos: Pos { lat: 0, lon: 0 }, three_d: true, alt_m: 0, speed_kmh: 0, heading: 0, hdop_x10: 0, used: 0, age_s, utc_s: 0, phone: false }
    }

    fn text(f: impl FnOnce(&mut Buf<24>) -> u16) -> (Buf<24>, u16) {
        let mut b = Buf::<24>::new();
        let c = f(&mut b);
        (b, c)
    }

    #[test]
    fn beacon_mode_names_the_mode() {
        assert_eq!(text(|b| beacon_mode(&AprsCfg::DEFAULT, b)).0.as_bytes(), b"Off");
        assert_eq!(text(|b| beacon_mode(&AprsCfg { beacon: 1, ..AprsCfg::DEFAULT }, b)).0.as_bytes(), b"Manual");
        assert_eq!(text(|b| beacon_mode(&AprsCfg { beacon: 2 + 3, ..AprsCfg::DEFAULT }, b)).0.as_bytes(), b"Every 10 min");
        assert_eq!(text(|b| beacon_mode(&AprsCfg { beacon: crate::aprs::SMART as u8, ..AprsCfg::DEFAULT }, b)).0.as_bytes(), b"Smart");
    }

    #[test]
    fn fix_age_reports_the_receiver_state_and_age() {
        assert_eq!(text(|b| fix_age(GpsState::Off, None, b)).0.as_bytes(), b"GPS off");
        assert_eq!(text(|b| fix_age(GpsState::Searching, None, b)).0.as_bytes(), b"Searching");
        assert_eq!(text(|b| fix_age(GpsState::Fix, None, b)).0.as_bytes(), b"no fix");
        assert_eq!(text(|b| fix_age(GpsState::Fix, Some(fix(0)), b)).0.as_bytes(), b"just now");
        assert_eq!(text(|b| fix_age(GpsState::Fix, Some(fix(42)), b)).0.as_bytes(), b"42 s ago");
        assert_eq!(text(|b| fix_age(GpsState::Fix, Some(fix(150)), b)).0.as_bytes(), b"2 min 30 s ago");
    }

    #[test]
    fn next_send_follows_the_beacon_rule() {
        let last = Some(LastBeacon::new(100, Some(fix(0))));
        let off = AprsCfg::DEFAULT;
        assert_eq!(text(|b| next_send(&off, last, 50, None, false, false, b)).0.as_bytes(), b"Off");
        let manual = AprsCfg { beacon: 1, ..AprsCfg::DEFAULT };
        assert_eq!(text(|b| next_send(&manual, last, 50, None, false, false, b)).0.as_bytes(), b"Manual only");
        let timed = AprsCfg { beacon: 2 + 3, ..AprsCfg::DEFAULT }; // every 10 min
        // last at 100 s, interval 600 s: at now 150 s that is 550 s away, shown in whole minutes.
        assert_eq!(text(|b| next_send(&timed, last, 150, None, false, false, b)).0.as_bytes(), b"In 10 min");
        assert_eq!(text(|b| next_send(&timed, last, 690, None, false, false, b)).0.as_bytes(), b"In 10 s");
        assert_eq!(text(|b| next_send(&timed, last, 640, None, false, false, b)).0.as_bytes(), b"In 1 min");
        assert_eq!(text(|b| next_send(&timed, last, 700, Some(fix(1)), false, false, b)).0.as_bytes(), b"Due now");
        assert_eq!(text(|b| next_send(&timed, None, 5, Some(fix(1)), false, false, b)).0.as_bytes(), b"Due now");
        assert_eq!(text(|b| next_send(&timed, last, 50, None, true, false, b)).0.as_bytes(), b"Waiting for relay");
        let smart = AprsCfg { beacon: crate::aprs::SMART as u8, ..AprsCfg::DEFAULT };
        let (s, _) = text(|b| next_send(&smart, last, 50, None, false, false, b));
        assert!(s.as_bytes() == b"On movement" || s.as_bytes().starts_with(b"Due now") || s.as_bytes() == b"Waiting for GPS fix", "{:?}", core::str::from_utf8(s.as_bytes()));
    }

    /// M2: due but no fix the sender may use (none, or older than the interval): "Waiting for GPS fix"; under the
    /// ARISS profile "Held by ARISS". Both follow the sender's own predicates.
    #[test]
    fn next_send_tells_the_truth_about_the_sender() {
        let timed = AprsCfg { beacon: 2 + 3, ..AprsCfg::DEFAULT }; // every 10 min = 600 s
        let last = Some(LastBeacon::new(100, Some(fix(0))));
        let show = |fx: Option<Fix>, now: u32, ariss: bool| text(|b| next_send(&timed, last, now, fx, false, ariss, b)).0;
        assert_eq!(show(None, 700, false).as_bytes(), b"Waiting for GPS fix");
        assert_eq!(show(Some(fix(601)), 700, false).as_bytes(), b"Waiting for GPS fix"); // older than the interval
        assert_eq!(show(Some(fix(600)), 700, false).as_bytes(), b"Due now");
        assert_eq!(show(Some(fix(crate::gpsdata::FIXED_AGE)), 700, false).as_bytes(), b"Due now"); // fixed position stands in
        assert_eq!(show(Some(fix(601)), 150, false).as_bytes(), b"In 10 min"); // not due yet: a countdown, not a wait
        assert_eq!(show(Some(fix(1)), 700, true).as_bytes(), b"Held by ARISS");
        assert_eq!(show(None, 150, true).as_bytes(), b"Held by ARISS");
        let off = AprsCfg::DEFAULT;
        assert_eq!(text(|b| next_send(&off, last, 700, None, false, true, b)).0.as_bytes(), b"Off");
        let smart = AprsCfg { beacon: crate::aprs::SMART as u8, ..AprsCfg::DEFAULT };
        assert_eq!(text(|b| next_send(&smart, None, 5, None, false, true, b)).0.as_bytes(), b"Held by ARISS");
    }

    /// M1: the gate key changes whenever the shown countdown does: each second under a minute, each minute above.
    #[test]
    fn countdown_bucket_follows_the_shown_text() {
        let timed = AprsCfg { beacon: 2 + 3, ..AprsCfg::DEFAULT };
        let last = Some(LastBeacon::new(100, Some(fix(0))));
        let shown = |now: u32| {
            let k = countdown_bucket(crate::aprs::next_beacon_s(&timed, last, now, None));
            (k, text(|b| next_send(&timed, last, now, Some(fix(1)), false, false, b)).0)
        };
        // Every second under a minute: 659..=699 s are 41..1 s away; the text and the bucket both move.
        for now in 641..699 {
            let (k0, t0) = shown(now);
            let (k1, t1) = shown(now + 1);
            assert_ne!(k0, k1, "bucket flat at {now}");
            assert_ne!(t0.as_bytes(), t1.as_bytes(), "text flat at {now}");
        }
        // Above a minute the bucket is flat while the text is, and moves when the minute count does.
        assert_eq!(shown(150).0, shown(155).0); // 550 s and 545 s both read "In 10 min"
        for now in 100..640 {
            let (k0, t0) = shown(now);
            let (k1, t1) = shown(now + 1);
            assert_eq!(k0 == k1, t0.as_bytes() == t1.as_bytes(), "bucket and text disagree at {now}");
        }
        assert_eq!(countdown_bucket(None), u32::MAX);
    }

    /// The readout's "next send" uses the sender's own [`beacon_due`] rule, so the two never disagree.
    #[test]
    fn next_send_agrees_with_beacon_due() {
        for beacon in [2u8, 3, 5, crate::aprs::SMART as u8] {
            let c = AprsCfg { beacon, ..AprsCfg::DEFAULT };
            let last = Some(LastBeacon::new(100, Some(fix(0))));
            for now in [0, 50, 100, 700, 10_000] {
                let due = beacon_due(&c, last, now, Some(fix(1)));
                let (t, _) = text(|b| next_send(&c, last, now, Some(fix(1)), false, false, b));
                if due && !c.smart() {
                    assert_eq!(t.as_bytes(), b"Due now", "timed due at {now}");
                }
                if t.as_bytes() == b"Due now" && !c.smart() {
                    assert!(due, "shown due but beacon_due false at {now}");
                }
            }
        }
    }
}