//! M13: the band heatmap, reached with 5 on the B Tracking screen, drawn from the tracking hits.

use super::*;
use ferrite_core::freq::mhz;
use ferrite_core::msg::SlotLive;

fn heard(t: &mut T, f: u32) {
    t.app.tracking.observe(&SlotLive { freq: f, rssi: -80, carrier: true, ..Default::default() });
}

fn green_px(t: &mut T) -> usize {
    t.draw();
    (20..300).flat_map(|y| (0..240).map(move |x| (x, y))).filter(|&(x, y)| t.fb.at(x, y) == ferrite_ui::gfx::GREEN).count()
}

#[test]
fn five_on_tracking_opens_the_heatmap_and_back_returns() {
    let mut t = T::ready();
    t.open(Dest::TrackB);
    t.tap(Key::Digit(5));
    assert_eq!(t.name(), "Band heatmap", "{}", t.name());
    t.tap(Key::Exit);
    assert!(matches!(t.screen(), Screen::Track(_)), "BACK returns to Tracking, not {}", t.name());
}

#[test]
fn an_empty_history_shows_no_bars_and_a_heard_band_shows_one() {
    let mut t = T::ready();
    t.open(Dest::Heatmap);
    let s = t.texts();
    for band in ["HF", "6 m", "Airband", "VHF", "Marine", "1.25 m", "UHF"] {
        assert!(s.contains(band), "{band:?} not on the page: {s}");
    }
    assert!(s.contains("no hits"), "{s}");
    assert_eq!(green_px(&mut t), 0, "no hits, so no bar");

    heard(&mut t, mhz(146) + 52_000);
    heard(&mut t, mhz(446));
    t.open(Dest::Heatmap);
    t.draw();
    assert!(!t.texts().contains("no hits"));
    assert!(green_px(&mut t) > 0, "a heard band draws a bar");
}

/// A stop is counted when the carrier drops and comes back: one `heard` after a gap.
fn stop_at(t: &mut T, f: u32, times: usize) {
    for _ in 0..times {
        heard(t, f);
        t.app.tracking.observe(&SlotLive { freq: f, carrier: false, ..Default::default() });
    }
}

/// The filled width of band `i`'s bar, read off the screen (its row is 30 px apart from y 50, the bar 16 px tall).
fn bar_px(t: &mut T, i: i32) -> usize {
    let y = 50 + i * 30 + 8;
    (76..196).filter(|&x| t.fb.at(x, y) == ferrite_ui::gfx::GREEN).count()
}

/// L3: a known mix draws bars in proportion: VHF 4 stops (full), UHF 2 (half), 6 m 1 (a quarter), HF none.
#[test]
fn a_known_mix_draws_proportional_bars() {
    let mut t = T::ready();
    stop_at(&mut t, mhz(146) + 52_000, 4);
    stop_at(&mut t, mhz(446), 2);
    stop_at(&mut t, mhz(52), 1);
    t.open(Dest::Heatmap);
    t.draw();
    assert_eq!(bar_px(&mut t, 3), 120, "VHF is the busiest: a full bar");
    assert_eq!(bar_px(&mut t, 6), 60, "UHF has half the VHF count");
    assert_eq!(bar_px(&mut t, 1), 30, "6 m has a quarter");
    assert_eq!(bar_px(&mut t, 0), 0, "HF was never heard");
    let s = t.texts();
    assert!(s.contains("hits") && !s.contains("out of band"), "{s}");
}

/// M1: hits only outside the listed bands read as such, not as "no hits".
#[test]
fn hits_outside_every_band_are_reported_as_such() {
    let mut t = T::ready();
    stop_at(&mut t, mhz(855), 2);
    stop_at(&mut t, mhz(100), 1);
    t.open(Dest::Heatmap);
    t.draw();
    let s = t.texts();
    assert!(s.contains("3 out of band"), "{s}");
    assert!(!s.contains("no hits"), "{s}");
    assert_eq!(green_px(&mut t), 0, "nothing in a listed band, so no bars");
    // Mixed: the in-band hit gets a bar and the header still counts the others.
    stop_at(&mut t, mhz(446), 1);
    t.open(Dest::Heatmap);
    t.draw();
    assert!(t.texts().contains("3 out of band"));
    assert!(green_px(&mut t) > 0);
}
