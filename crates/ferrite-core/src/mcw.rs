//! Detect keyed 700 Hz audio in the BK receive DSP's 24 kHz stream.
//!
//! A 10 ms window keeps the edge resolution short relative to a 20 WPM dit.
//! On/off thresholds compare the 700 Hz bin with two guard bins and total energy.

use crate::cw::{Decoder, Symbol};
use crate::decoders::RATE_HZ;

const WINDOW_MS: u32 = 10;
const WINDOW: u16 = (RATE_HZ * WINDOW_MS / 1000) as u16;
const WPM: u16 = 20;
const Q: u8 = 14;
// round(2 * cos(2*pi*f/24000) * 2^14), for 500, 700 and 900 Hz.
const COEFFICIENTS: [i32; 3] = [32488, 32219, 31863];
const _: () = assert!(RATE_HZ == 24_000);
const MIN_TONE_POWER: i64 = (WINDOW as i64 * 12) * (WINDOW as i64 * 12);

#[derive(Clone, Copy, Default)]
struct Bin {
    prior: i32,
    last: i32,
}

impl Bin {
    fn push(&mut self, x: i32, coefficient: i32) {
        let next = x + ((i64::from(coefficient) * i64::from(self.last)) >> Q) as i32 - self.prior;
        self.prior = self.last;
        self.last = next;
    }

    fn power(self, coefficient: i32) -> i64 {
        let (a, b) = (i64::from(self.prior), i64::from(self.last));
        a * a + b * b - ((i64::from(coefficient) * a * b) >> Q)
    }
}

/// Incremental detector for continuous audio. Call [`Self::reset`] on a route change,
/// interrupted capture, dropped block, or any other discontinuity.
pub struct Receiver {
    bins: [Bin; 3],
    sum_squares: i64,
    count: u16,
    mark: bool,
    now_ms: u32,
    timing: Decoder,
}

impl Default for Receiver {
    fn default() -> Self {
        Self {
            bins: [Bin::default(); 3],
            sum_squares: 0,
            count: 0,
            mark: false,
            now_ms: 0,
            timing: Decoder::new(WPM),
        }
    }
}

impl Receiver {
    pub fn reset(&mut self) {
        *self = Self::default();
    }

    pub fn feed(&mut self, samples: &[i16], mut found: impl FnMut(Symbol)) {
        for &sample in samples {
            // The input scale leaves room in the recurrence on full-scale audio.
            let x = i32::from(sample) >> 4;
            self.sum_squares += i64::from(x * x);
            for (bin, coefficient) in self.bins.iter_mut().zip(COEFFICIENTS) {
                bin.push(x, coefficient);
            }
            self.count += 1;
            if self.count == WINDOW {
                self.finish_window(&mut found);
            }
        }
    }

    fn finish_window(&mut self, found: &mut impl FnMut(Symbol)) {
        let [low, tone, high] = core::array::from_fn(|i| self.bins[i].power(COEFFICIENTS[i]));
        let floor = self.sum_squares * i64::from(WINDOW);
        let (wide_ratio, guard_ratio) = if self.mark { (12, 2) } else { (8, 3) };
        let mark = tone >= MIN_TONE_POWER && tone * wide_ratio > floor && tone > guard_ratio * low.max(high);
        self.now_ms = self.now_ms.wrapping_add(WINDOW_MS);
        if mark != self.mark {
            for symbol in self.timing.edge(self.now_ms, mark).into_iter().flatten() {
                found(symbol);
            }
            self.mark = mark;
        } else if let Some(symbol) = self.timing.tick(self.now_ms) {
            found(symbol);
        }
        self.bins = [Bin::default(); 3];
        self.sum_squares = 0;
        self.count = 0;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::vec::Vec;

    fn segment(
        samples: &mut Vec<i16>,
        hz: f64,
        mark_ms: u32,
        amplitude: f64,
        noise: i32,
        seed: &mut u32,
    ) {
        for _ in 0..mark_ms * (RATE_HZ / 1000) {
            let phase = 2.0 * core::f64::consts::PI * hz * samples.len() as f64 / f64::from(RATE_HZ);
            *seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            let jitter = ((*seed >> 20) as i32 - 2048) * noise / 2048;
            samples.push((amplitude * phase.sin()) as i16 + jitter as i16);
        }
    }

    #[test]
    fn mcw_decodes_noisy_manual_timings_at_several_speeds() {
        for (wpm, hz) in [(16, 675.0), (20, 700.0), (24, 725.0)] {
            let dot = 1200 / wpm;
            let mut audio = Vec::new();
            let mut seed = 0x1234_5678;
            // Hand-written Morse for ET E. No calls into the encoder or tone generator.
            for (ms, amplitude) in [
                (23, 0.0), (dot, 4600.0), (3 * dot, 0.0), (3 * dot, 4600.0),
                (7 * dot, 0.0), (dot, 4600.0), (7 * dot, 0.0),
            ] {
                segment(&mut audio, hz, ms, amplitude, 1500, &mut seed);
            }
            let mut rx = Receiver::default();
            let mut text = Vec::new();
            for block in audio.chunks(192) {
                rx.feed(block, |symbol| text.push(symbol));
            }
            assert_eq!(text, b"ET E".map(Symbol::Character), "at {wpm} WPM");
        }
    }

    #[test]
    fn mcw_guard_bins_reject_other_tones_and_noise() {
        let mut audio = Vec::new();
        let mut seed = 81;
        segment(&mut audio, 500.0, 80, 18000.0, 2000, &mut seed);
        segment(&mut audio, 900.0, 180, 18000.0, 2000, &mut seed);
        segment(&mut audio, 0.0, 300, 0.0, 8000, &mut seed);
        Receiver::default().feed(&audio, |symbol| panic!("false mark: {symbol:?}"));
    }

    #[test]
    fn mcw_discards_an_incomplete_character_on_reset() {
        let mut audio = Vec::new();
        let mut seed = 1;
        segment(&mut audio, 700.0, 60, 6000.0, 0, &mut seed);
        let mut rx = Receiver::default();
        rx.feed(&audio, |symbol| panic!("early symbol: {symbol:?}"));
        rx.reset();
        audio.clear();
        segment(&mut audio, 700.0, 180, 6000.0, 0, &mut seed);
        segment(&mut audio, 700.0, 400, 0.0, 0, &mut seed);
        let mut text = Vec::new();
        rx.feed(&audio, |symbol| text.push(symbol));
        assert_eq!(text, [Symbol::Character(b'T')]);
    }
}
