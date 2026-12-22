//! Keying envelope for CW transmit (M14, slice 2a): a pure state machine that
//! feeds from the [`cw::Encoder`] steps and turns them into a click-free
//! envelope (0..=255), one millisecond per call.
//!
//! Host-only for now: nothing here calls transmit, PTT or any hardware path.

use crate::cw;

/// The longest message the keyer accepts, in milliseconds.
pub const MAX_MS: u32 = 60_000;

/// The envelope steps by this much each millisecond: 255 in 5 ms.
const STEP: u8 = 255 / 5;
/// The linear ramp on every mark edge, in milliseconds.
const RAMP_MS: u16 = 5;

/// How a message is keyed. Both produce the same envelope; the mode says what
/// the envelope gates downstream.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mode {
    /// A1A: the envelope is the carrier on/off.
    A1A,
    /// MCW: a carrier stays on and the envelope gates an audio tone.
    Mcw,
}

/// Why a message cannot be keyed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    /// A character the CW encoder does not know.
    Unsupported(cw::Unsupported),
    /// The message would take longer than [`MAX_MS`] to send.
    TooLong,
}

/// Where the envelope is in its 5 ms ramp.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Phase {
    Rise,
    Hold,
    Fall,
}

/// A pure keying-envelope generator. Each [`Keyer::gain`] call advances one
/// millisecond of the message and returns the envelope (0..=255); [`None`] once
/// the message is finished.
pub struct Keyer<'a> {
    encoder: cw::Encoder<'a>,
    mode: Mode,
    level: u8,
    /// Whether the current step is a mark.
    down: bool,
    /// Milliseconds left in the current step.
    left: u16,
    phase: Phase,
    abort: bool,
}

impl<'a> Keyer<'a> {
    /// A keyer for `text` at `wpm`, keyed in `mode`. Refused when a character
    /// is unsupported or the message takes longer than [`MAX_MS`].
    pub fn new(text: &'a str, wpm: u16, mode: Mode) -> Result<Self, Error> {
        let probe = cw::Encoder::new(text, wpm).map_err(Error::Unsupported)?;
        let mut total = 0u32;
        for step in probe {
            total = total.checked_add(u32::from(step.ms)).ok_or(Error::TooLong)?;
        }
        if total > MAX_MS {
            return Err(Error::TooLong);
        }
        Ok(Self {
            encoder: cw::Encoder::new(text, wpm).map_err(Error::Unsupported)?,
            mode,
            level: 0,
            down: false,
            left: 0,
            phase: Phase::Hold,
            abort: false,
        })
    }

    /// The mode the keyer was built with.
    pub fn mode(self) -> Mode {
        self.mode
    }

    /// One millisecond of the message: the envelope now (0..=255), or [`None`]
    /// once the message is finished (and after an [`abort`](Self::abort)
    /// release has reached zero).
    ///
    /// `sample_index_step_ms` is the caller's audio sample period in
    /// milliseconds; the envelope advances one whole millisecond per call, so
    /// it is accepted for the audio-rate API and not used here.
    pub fn gain(&mut self, sample_index_step_ms: u16) -> Option<u8> {
        let _ = sample_index_step_ms;
        if self.abort {
            if self.level == 0 {
                return None;
            }
            self.level = self.level.saturating_sub(STEP);
            return Some(self.level);
        }
        if self.left == 0 {
            let step = self.encoder.next()?;
            self.left = step.ms;
            self.down = step.down;
            self.phase = if step.down { Phase::Rise } else { Phase::Hold };
        }
        match self.phase {
            Phase::Rise => {
                self.level = self.level.saturating_add(STEP);
                if self.level == 255 {
                    self.phase = Phase::Hold;
                }
            }
            Phase::Hold => {
                // The fall starts 5 ms before a mark ends: no click at the edge.
                if self.down && self.left <= RAMP_MS {
                    self.phase = Phase::Fall;
                    self.level = self.level.saturating_sub(STEP);
                    if self.level == 0 {
                        self.phase = Phase::Hold;
                    }
                }
            }
            Phase::Fall => {
                self.level = self.level.saturating_sub(STEP);
                if self.level == 0 {
                    self.phase = Phase::Hold;
                }
            }
        }
        self.left = self.left.saturating_sub(1);
        Some(self.level)
    }

    /// Force the envelope to zero within 5 ms; the keyer then finishes.
    pub fn abort(&mut self) {
        self.abort = true;
    }
}

#[cfg(test)]
mod tests {
    use std::vec::Vec;

    use super::*;

    #[test]
    fn envelope_rises_in_5ms() {
        let mut k = Keyer::new("E", 20, Mode::A1A).unwrap();
        for (i, want) in [51u8, 102, 153, 204, 255].into_iter().enumerate() {
            assert_eq!(k.gain(1), Some(want), "rise step {}", i + 1);
        }
        assert_eq!(k.gain(1), Some(255), "held after the rise");
    }

    #[test]
    fn envelope_falls_in_5ms() {
        // A 20 WPM dit is 60 ms: rise (5), hold (50), fall (5).
        let mut k = Keyer::new("E", 20, Mode::A1A).unwrap();
        let mut levels = Vec::new();
        while let Some(v) = k.gain(1) {
            levels.push(v);
        }
        assert_eq!(levels.len(), 60, "one 60 ms dit");
        assert_eq!(levels[0], 51, "the rise starts at once");
        assert_eq!(levels[4], 255, "full key-down at 5 ms");
        assert_eq!(levels[54], 255, "held until the fall");
        assert_eq!(levels[55], 204, "the fall starts 5 ms before the end");
        assert_eq!(levels[56], 153);
        assert_eq!(levels[57], 102);
        assert_eq!(levels[58], 51);
        assert_eq!(levels[59], 0, "zero at the end of the dit");
    }

    #[test]
    fn paris_at_20wpm_total_ms_matches_cw_ms() {
        let probe = cw::Encoder::new("PARIS", 20).unwrap();
        let mut cw_ms = 0u32;
        for s in probe {
            cw_ms += u32::from(s.ms);
        }
        let mut k = Keyer::new("PARIS", 20, Mode::A1A).unwrap();
        let mut keyer_ms = 0u32;
        while k.gain(1).is_some() {
            keyer_ms += 1;
        }
        assert_eq!(keyer_ms, cw_ms, "the keyer lasts exactly as long as the encoder");
        assert!(keyer_ms > 0);
    }

    #[test]
    fn a1a_and_mcw_gate_identical() {
        let mut a = Keyer::new("PARIS", 20, Mode::A1A).unwrap();
        let mut m = Keyer::new("PARIS", 20, Mode::Mcw).unwrap();
        for _ in 0..10_000 {
            match (a.gain(1), m.gain(1)) {
                (Some(x), Some(y)) => assert_eq!(x, y, "the envelope is the same in both modes"),
                (None, None) => return,
                (x, y) => panic!("mismatched end: {x:?} vs {y:?}"),
            }
        }
        panic!("PARIS did not finish within 10 s");
    }

    #[test]
    fn abort_reaches_zero_within_5ms() {
        let mut k = Keyer::new("E", 20, Mode::A1A).unwrap();
        for _ in 0..5 {
            let _ = k.gain(1);
        }
        assert_eq!(k.gain(1), Some(255), "keyed at full envelope");
        k.abort();
        let mut c = 0u32;
        loop {
            match k.gain(1) {
                Some(0) => break,
                Some(_) => c += 1,
                None => panic!("finished without reaching zero"),
            }
            assert!(c < 5, "still nonzero after {c} ms");
        }
        assert!(c < 5, "took {c} ms to reach zero");
        assert_eq!(k.gain(1), None, "finished after the release");
        assert_eq!(k.gain(1), None);
    }

    #[test]
    fn over_60s_refused() {
        // At 5 WPM, 64 dits and 63 letter gaps take 60,720 ms.
        let long = "E".repeat(64);
        assert!(matches!(Keyer::new(&long, 5, Mode::A1A), Err(Error::TooLong)));
        // At 5 WPM, 63 dits and 62 letter gaps take 59,760 ms.
        let ok = "E".repeat(63);
        assert!(Keyer::new(&ok, 5, Mode::Mcw).is_ok());
    }

    #[test]
    fn unsupported_char_reported() {
        assert!(matches!(
            Keyer::new("SOS!", 20, Mode::A1A),
            Err(Error::Unsupported(cw::Unsupported { offset: 3, character: '!' }))
        ));
        assert!(Keyer::new("E", 20, Mode::Mcw).is_ok());
    }
}
