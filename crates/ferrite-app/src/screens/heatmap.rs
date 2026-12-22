//! Band activity heatmap (M13): how often slot B's receive tracking has stopped on each band, one bar per band,
//! reached with 5 on the B Tracking screen. It reads only the 8-entry hit history M2 already keeps
//! ([`crate::tracking::Tracking::hit`], each hit with its repeat count); nothing new is stored. The per-band totals
//! are folded each frame into a [`COUNTS_BYTES`] byte stack table (7 bands of `u16`), under the 64 B cap: 8 hits
//! alone is too few to show where activity sits, but their counts (how many times each frequency came back) are.
//! Receive-only: it never tunes, scans or transmits.

use super::{Cx, HintList, View};
use crate::chan::ChannelStore;
use crate::keys::{KeyEvent, Press};
use crate::slot::{band_of, BANDS};
use crate::tracking::{self, Hit};
use crate::App;
use ferrite_core::keys::Key;
use ferrite_ui::assets::{UI_12, UI_12B};
use ferrite_ui::gfx::*;
use ferrite_ui::panel::Panel;
use ferrite_ui::text::Buf;
use ufmt::uwrite;

/// One total per band in [`BANDS`].
const N: usize = BANDS.len();
/// The whole table, for the doc and the size test.
pub const COUNTS_BYTES: usize = N * core::mem::size_of::<u16>();

/// Read-only: no state, so no cursor and no knob.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct Heatmap;

impl crate::screens::shared::MixIn for Heatmap {
    fn mix(&self, m: crate::screens::shared::Mix) -> crate::screens::shared::Mix {
        m
    }
}

/// Fold hits into per-band totals (sum of each hit's repeat count). A hit outside every band is not counted
/// anywhere: showing it under another band would mislead. Sums cannot overflow: 8 hits of at most 255.
pub fn band_counts(hits: &[Hit]) -> [u16; N] {
    let mut counts = [0u16; N];
    for h in hits {
        if let Some(b) = band_of(h.freq) {
            counts[b] = counts[b].saturating_add(u16::from(h.count));
        }
    }
    counts
}

/// The repeats of hits that are in no listed band (an empty hit is none): they have no bar, and the header says so.
pub fn outside_count(hits: &[Hit]) -> u16 {
    hits.iter().filter(|h| h.freq != 0 && band_of(h.freq).is_none()).fold(0u16, |n, h| n.saturating_add(u16::from(h.count)))
}

/// A bar's filled width out of `full`, proportional to `count / max`; a non-zero count always shows at least 1.
pub fn bar_width(count: u16, max: u16, full: i32) -> i32 {
    if max == 0 || count == 0 {
        return 0;
    }
    (i32::from(count) * full / i32::from(max)).clamp(1, full)
}

impl View for Heatmap {
    fn name(self) -> crate::text::Txt {
        txt!("Band heatmap")
    }

    fn title(self, _: &App, b: &mut Buf<10>) {
        b.set(crate::text::load(txt!("Heatmap")).as_bytes());
    }

    fn key(self, app: &mut App, e: KeyEvent, _: &impl ChannelStore) {
        if (e.key, e.press) == (Key::Exit, Press::Short) {
            app.back();
        }
    }

    fn render(self, app: &mut App, lcd: &mut impl Panel, _: &Cx<impl ChannelStore>) {
        app.page(lcd, ());
        let mut hits = [Hit::EMPTY; tracking::CAP];
        for (i, h) in hits.iter_mut().enumerate() {
            *h = app.tracking.hit(i);
        }
        let counts = band_counts(&hits);
        let outside = outside_count(&hits);
        if !app.gate((self, counts, outside)) {
            return;
        }
        let max = counts.iter().copied().max().unwrap_or(0);
        let mut head = Buf::<24>::new();
        match (max, outside) {
            (0, 0) => head.set(crate::text::load(txt!("no hits")).as_bytes()),
            (_, 0) => head.set(crate::text::load(txt!("hits")).as_bytes()),
            _ => {
                let _ = uwrite!(head, "{} out of band", outside);
            }
        }
        app.list_head(lcd, crate::text::load(txt!("Band activity")).as_bytes(),  head.as_bytes());
        const BAR_X: i32 = 76;
        const BAR_W: i32 = 120;
        const ROW_H: i32 = 30;
        const TOP: i32 = 50;
        ferrite_ui::canvas::banded(lcd, 0, TOP - 4, 240, ROW_H * N as i32 + 4, BG, |lcd| {
            for (i, &count) in counts.iter().enumerate() {
                let y = TOP + i as i32 * ROW_H;
                lcd.text4(8, y + 13, BANDS[i].name.as_bytes(), &UI_12, SUB, BG);
                lcd.fill(BAR_X, y, BAR_W, 16, LINE);
                let fill = bar_width(count, max, BAR_W);
                if fill > 0 {
                    lcd.fill(BAR_X, y, fill, 16, GREEN);
                }
                let mut n = Buf::<8>::new();
                let _ = uwrite!(n, "{}", count);
                lcd.text4(BAR_X + BAR_W + 8, y + 13, n.as_bytes(), &UI_12B, if count == 0 { SUB } else { TEXT }, BG);
            }
        });
    }

    fn hints(self, _: &App) -> HintList {
        crate::hints!("BACK" "Back").list()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ferrite_core::freq::mhz;

    fn hit(freq: u32, count: u8) -> Hit {
        Hit { freq, tone: 0, peak: -90, count }
    }

    /// The 64 B cap on the table the card allows.
    const _: () = assert!(COUNTS_BYTES <= 64);

    #[test]
    fn band_of_follows_the_band_table() {
        assert_eq!(band_of(0), None);
        assert_eq!(band_of(mhz(7) + 10_000), Some(0)); // HF
        assert_eq!(band_of(mhz(52)), Some(1)); // 6 m
        assert_eq!(band_of(mhz(146) + 52_000), Some(3)); // VHF
        assert_eq!(band_of(mhz(446)), Some(6)); // UHF
        assert_eq!(band_of(mhz(100)), None); // FM broadcast is no listed band
        assert_eq!(band_of(mhz(137)), Some(3)); // the edge belongs to the band above
    }

    #[test]
    fn counts_sum_each_hits_repeats_per_band() {
        let counts = band_counts(&[hit(mhz(14) + 25_000, 3), hit(mhz(7) + 10_000, 2), hit(mhz(52), 4), hit(mhz(446), 1), Hit::EMPTY]);
        assert_eq!(counts, [5, 4, 0, 0, 0, 0, 1]);
    }

    #[test]
    fn a_frequency_in_no_band_is_not_counted() {
        let h = [hit(mhz(100), 9), hit(mhz(300), 7), hit(mhz(446), 1), Hit::EMPTY];
        assert_eq!(band_counts(&h), [0, 0, 0, 0, 0, 0, 1]);
        assert_eq!(outside_count(&h), 16, "the dropped repeats are reported, an empty hit is not");
        assert_eq!(outside_count(&[Hit::EMPTY; 3]), 0);
    }

    #[test]
    fn counts_do_not_wrap() {
        let h = [hit(mhz(446), 255); tracking::CAP];
        assert_eq!(band_counts(&h)[6], 255 * tracking::CAP as u16);
    }

    #[test]
    fn bars_are_proportional_and_visible() {
        assert_eq!(bar_width(0, 0, 120), 0);
        assert_eq!(bar_width(0, 10, 120), 0);
        assert_eq!(bar_width(10, 10, 120), 120);
        assert_eq!(bar_width(5, 10, 120), 60);
        assert_eq!(bar_width(1, 1000, 120), 1);
    }
}
