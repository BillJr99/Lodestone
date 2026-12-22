//! Host-only: turns a CW message into a millisecond envelope buffer.
//!
//! This file is only for the host; nothing here keys a transmitter.

use crate::{cw, cw_tx::{self, Error, Mode}};

/// The host-side renderer turns a message into a millisecond envelope buffer.
///
/// This is host-only: nothing here keys a transmitter.
pub fn render(text: &str, wpm: u16, mode: Mode, out: &mut [u8]) -> Result<usize, RenderError> {
    let mut keyer = cw_tx::Keyer::new(text, wpm, mode).map_err(RenderError::Keyer)?;
    let encoder = cw::Encoder::new(text, wpm).map_err(|error| RenderError::Keyer(Error::Unsupported(error)))?;
    let samples: usize = encoder.map(|step| usize::from(step.ms)).sum();
    if out.len() < samples {
        return Err(RenderError::BufferTooSmall);
    }
    let mut n = 0;
    while let Some(env) = keyer.gain(1) {
        out[n] = env;
        n += 1;
    }
    Ok(n)
}

/// Why rendering failed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RenderError {
    /// The keyer failed.
    Keyer(Error),
    /// The buffer was too small.
    BufferTooSmall,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn renders_e_at_20_wpm_with_expected_length() {
        // At 20 wpm, PARIS timing: 1 dit = 1200 / 20 = 60 ms
        // "E" is one dit, so expected length is 60 ms
        let text = "E";
        let wpm = 20;
        let mode = Mode::A1A;
        let mut out = [0u8; 1000];
        let len = render(text, wpm, mode, &mut out).unwrap();
        assert_eq!(len, 60, "expected length for 'E' at 20 wpm");
    }

    #[test]
    fn rendered_envelope_ends_at_zero() {
        let mut out = [1; 60];
        let len = render("E", 20, Mode::A1A, &mut out).unwrap();
        assert_eq!(out[..len].last(), Some(&0));
    }

    #[test]
    fn buffer_too_small_is_an_error_and_writes_nothing_past_the_end() {
        // Test that a too-small buffer results in an error and writes nothing.
        let text = "E";
        let wpm = 20;
        let mode = Mode::A1A;
        let mut out = [123; 59]; // One sample too short
        let result = render(text, wpm, mode, &mut out);
        assert!(matches!(result, Err(RenderError::BufferTooSmall)), "should return BufferTooSmall error");
        assert_eq!(out, [123; 59], "buffer should not be written to");
    }

    #[test]
    fn unsupported_character_is_a_keyer_error() {
        // Test that an unsupported character results in an error.
        let text = "E\x00"; // \x00 is an unsupported character
        let wpm = 20;
        let mode = Mode::A1A;
        let mut out = [0u8; 100];
        let result = render(text, wpm, mode, &mut out);
        assert!(matches!(result, Err(RenderError::Keyer(_))), "should return Keyer error for unsupported character");
    }

    #[test]
    fn both_modes_render_the_same_length() {
        // Test that both modes render the same length for the same text.
        let text = "PARIS";
        let wpm = 20;
        let mode_a1a = Mode::A1A;
        let mode_mcw = Mode::Mcw;
        let mut out_a1a = [0u8; 2580];
        let mut out_mcw = [0u8; 2580];
        let len_a1a = render(text, wpm, mode_a1a, &mut out_a1a).unwrap();
        let len_mcw = render(text, wpm, mode_mcw, &mut out_mcw).unwrap();
        // PARIS without a trailing word gap is 43 units at 60 ms per unit.
        assert_eq!(len_a1a, 2580);
        assert_eq!(len_mcw, len_a1a);
        assert_eq!(out_a1a, out_mcw);
    }
}
