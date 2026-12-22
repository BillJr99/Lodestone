//! Simulator clock contract (`decision 36`): unset vs `set_clock` vs `set_gps_time`.
//!
//! The contract is read from the App (the anchor, `clock_by_gps`) and from group 6 6's Date row; the Status
//! page that used to show the clock's source is gone (lode-slim-9).

mod common;

use common::Radio;

const T_UTC: u64 = 1_796_040_000; // 2026-11-30 12:00:00Z

#[test]
fn clock_contract_unset_hand_and_gps() {
    // 1. Fresh SimCore with neither set_clock nor set_gps_time: no anchor, Date "--".
    let mut r = Radio::without_clock();
    assert!(!r.sim.app().clock_by_gps());
    assert_eq!(r.sim.app().sat_now(), None);
    r.menu("0 6 6");
    r.expect_text("Date");
    r.expect_text("--");

    // 2. Hand-set clock via set_clock: civil date, clock_by_gps false, dev.clock_min agrees with sat_now.
    r.sim.set_clock(T_UTC);
    r.wait(40);
    assert!(!r.sim.app().clock_by_gps());
    let sat_t = r.sim.app().sat_now().expect("sat_now present after set_clock");
    assert_eq!(r.sim.device().clock_min, Some(((sat_t / 60) % 1440) as u16));
    r.expect_text("2026-11-30");

    // 3. GPS time via set_gps_time while the Clock row's GPS part is on: clock_by_gps true, next civil date.
    r.sim.set_gps_time(Some(T_UTC + 86_400));
    r.wait(40);
    assert!(r.sim.app().clock_by_gps());
    let sat_g = r.sim.app().sat_now().expect("sat_now present after set_gps_time");
    assert_eq!(r.sim.device().clock_min, Some(((sat_g / 60) % 1440) as u16));
    r.expect_text("2026-12-01");
}

#[test]
fn clock_contract_gps_only_survives_gps_loss() {
    let mut r = Radio::without_clock();
    r.sim.set_gps_time(Some(T_UTC + 86_400)); // 2026-12-01
    r.wait(1_000);
    assert!(r.sim.app().clock_by_gps());
    let before = r.sim.app().sat_now().expect("sat_now present with GPS");

    // Losing GPS preserves the GPS-seeded anchor and drops clock_by_gps back to false.
    r.sim.set_gps_time(None);
    r.wait(2_000);
    assert!(!r.sim.app().clock_by_gps());
    let after = r.sim.app().sat_now().expect("sat_now kept after GPS loss");
    assert!(after >= before + 2, "clock did not keep running: before={before} after={after}");
    assert_eq!(r.sim.device().clock_min, Some(((after / 60) % 1440) as u16));

    r.menu("0 6 6");
    r.expect_text("Date");
    r.expect_text("2026-12-01");
}

#[test]
fn clock_contract_gps_only_survives_gps_disable() {
    let mut r = Radio::without_clock();
    r.sim.set_gps_time(Some(T_UTC + 86_400)); // 2026-12-01
    r.wait(1_000);
    assert!(r.sim.app().clock_by_gps());
    let before = r.sim.app().sat_now().expect("sat_now present with GPS");

    // Disable "from GPS" at 0 6 6 1 while gps_time remains Some.
    r.menu("0 6 6");
    r.knob(1);
    assert!(!r.sim.app().settings().clock_gps);
    r.wait(2_000);
    assert!(!r.sim.app().clock_by_gps());
    let after = r.sim.app().sat_now().expect("sat_now kept after disabling GPS clock");
    assert!(after >= before + 2, "clock did not keep running: before={before} after={after}");
    r.expect_text("2026-12-01");
}

#[test]
fn clock_contract_manual_then_gps_does_not_revert_on_gps_loss() {
    let mut r = Radio::without_clock();
    r.sim.set_clock(T_UTC); // 2026-11-30
    r.wait(1_000);
    assert!(!r.sim.app().clock_by_gps());

    // GPS supersedes manual clock with 2026-12-01.
    r.sim.set_gps_time(Some(T_UTC + 86_400));
    r.wait(1_000);
    assert!(r.sim.app().clock_by_gps());
    let before = r.sim.app().sat_now().expect("sat_now present with GPS");

    // GPS disappears: running clock stays on GPS-seeded 2026-12-01 (never reverts to 2026-11-30).
    r.sim.set_gps_time(None);
    r.wait(2_000);
    assert!(!r.sim.app().clock_by_gps());
    let after = r.sim.app().sat_now().expect("sat_now kept after GPS loss");
    assert!(after >= before + 2, "clock did not keep running: before={before} after={after}");

    r.menu("0 6 6");
    r.expect_text("Date");
    r.expect_text("2026-12-01");
}

#[test]
fn clock_contract_manual_then_gps_does_not_revert_on_gps_disable() {
    let mut r = Radio::without_clock();
    r.sim.set_clock(T_UTC); // 2026-11-30
    r.wait(1_000);

    // GPS supersedes manual clock with 2026-12-02.
    r.sim.set_gps_time(Some(T_UTC + 2 * 86_400));
    r.wait(1_000);
    assert!(r.sim.app().clock_by_gps());
    let before = r.sim.app().sat_now().expect("sat_now present with GPS");

    // Disable "from GPS" at 0 6 6 1: running clock stays on 2026-12-02 (never reverts to 2026-11-30).
    r.menu("0 6 6");
    r.knob(1);
    assert!(!r.sim.app().settings().clock_gps);
    r.wait(2_000);
    assert!(!r.sim.app().clock_by_gps());
    let after = r.sim.app().sat_now().expect("sat_now kept after disabling GPS clock");
    assert!(after >= before + 2, "clock did not keep running: before={before} after={after}");
    r.expect_text("2026-12-02");
}
