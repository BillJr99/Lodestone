//! Fox Hunt render: a pure text rendering of strength, pitch and reading count.

use ferrite_core::foxhunt::{pitch_hz, STRENGTH_MAX};

/// Writes a bar meter for `strength` (0..=9, clamped), the pitch in Hz, and `count/cap`.
pub fn render(strength: u8, count: usize, cap: usize, out: &mut impl core::fmt::Write) {
    let filled = strength.min(STRENGTH_MAX);
    for i in 0..=STRENGTH_MAX {
        let _ = out.write_char(if i < filled { '#' } else { '-' });
    }
    let _ = write!(out, " {}Hz {}/{}", pitch_hz(strength), count, cap);
}

#[cfg(test)]
mod tests {
    use super::render;
    use core::fmt::Write as _;
    use ferrite_core::foxhunt::pitch_hz;

    #[derive(Default)]
    struct Buf { bytes: [u8; 32], len: usize }
    impl core::fmt::Write for Buf {
        fn write_str(&mut self, s: &str) -> core::fmt::Result {
            self.bytes[self.len..self.len + s.len()].copy_from_slice(s.as_bytes());
            self.len += s.len();
            Ok(())
        }
    }
    impl Buf {
        fn text(&self) -> &str { core::str::from_utf8(&self.bytes[..self.len]).unwrap() }
        fn render(&mut self, strength: u8, count: usize, cap: usize) {
            self.len = 0;
            render(strength, count, cap, self);
        }
    }

    #[test]
    fn meter_fills_to_strength() {
        let mut b = Buf::default();
        for (strength, filled) in [(0u8, 0usize), (5, 5), (9, 9), (255, 9)] {
            b.render(strength, 0, 9);
            let t = b.text();
            assert_eq!(t[..10].bytes().filter(|&c| c == b'#').count(), filled, "{t}");
        }
    }

    #[test]
    fn pitch_text_matches_foxhunt_pitch_hz() {
        let mut b = Buf::default();
        b.render(5, 0, 9);
        let mut want = Buf::default();
        let _ = write!(want, "{}Hz", pitch_hz(5));
        assert!(b.text().contains(want.text()), "{}", b.text());
    }

    #[test]
    fn count_text_shows_n_of_cap() {
        let mut b = Buf::default();
        b.render(1, 7, 15);
        assert!(b.text().contains("7/15"), "{}", b.text());
    }
}
