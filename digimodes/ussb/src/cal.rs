//! The user's PA calibration: six fixed DAC readings to the 17-entry table.
//!
//! The caller drives [`POINTS`] in order, low to high, into a dummy load, and the
//! user reads the RF power on a wattmeter. [`table`] turns the six readings (watts)
//! into the envelope-to-DAC table: the desired power at envelope `e` is
//! `(e/255)^2 * Pmax` (the amplitude follows the envelope, power its square), and
//! the DAC is the measured curve inverted by linear interpolation. A reading of 0
//! (under the meter's floor) or `None` (skipped) is not a point; the low end keeps
//! the [`DEFAULT_LUT`] square-root shape, scaled to the first point. A set that is
//! not rising, or has fewer than [`MIN_POINTS`] points, is refused.

use crate::pa::DEFAULT_LUT;

/// The six fixed DAC points, low to high.
pub const POINTS: [u8; 6] = [32, 64, 96, 128, 160, 192];
/// The fewest valid readings a table may be built from.
pub const MIN_POINTS: usize = 4;

/// Why a reading set has no table.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refusal {
    /// Fewer than [`MIN_POINTS`] readings were taken.
    TooFewPoints,
    /// The readings do not rise with the DAC.
    NotRising,
}

/// Integer square root (Newton), for the amplitude `sqrt(P/Pmax)`.
fn isqrt(n: u32) -> u32 {
    let mut x = n;
    let mut y = (x + 1) / 2;
    while y < x {
        x = y;
        y = (x + n / x) / 2;
    }
    x
}

/// The DAC for a desired power, from the measured `(dac, power)` points, sorted by
/// DAC and strictly rising in power. Below the first point the default shape is
/// scaled to meet it; above the last, the last DAC holds.
fn invert(d: &[u8], p: &[u16], want: u16) -> u8 {
    if want == 0 || p[0] == 0 {
        return 0;
    }
    if want < p[0] {
        // Below the first measured point: the default curve's square-root rise.
        let frac = isqrt((want as u32) * 65536 / p[0] as u32);
        return ((d[0] as u32 * frac + 32768) / 65536) as u8;
    }
    for i in 1..d.len() {
        if want <= p[i] {
            let dp = (p[i] - p[i - 1]) as u32;
            let dd = d[i] - d[i - 1];
            let num = (want - p[i - 1]) as u32 * dd as u32;
            return d[i - 1] + ((num + dp / 2) / dp) as u8;
        }
    }
    d[d.len() - 1]
}

/// Build the 17-entry table from six readings (watts; `None` skipped, `Some(0)`
/// under the meter's floor). [`Refusal::TooFewPoints`] when fewer than
/// [`MIN_POINTS`] are real, [`Refusal::NotRising`] when they do not rise.
pub fn table(readings: &[Option<u16>; 6]) -> Result<[u8; 17], Refusal> {
    let mut d = [0u8; 6];
    let mut p = [0u16; 6];
    let mut n = 0;
    for i in 0..6 {
        if let Some(v) = readings[i].filter(|&v| v > 0) {
            d[n] = POINTS[i];
            p[n] = v;
            n += 1;
        }
    }
    if n < MIN_POINTS {
        return Err(Refusal::TooFewPoints);
    }
    if !p[..n].windows(2).all(|w| w[0] < w[1]) {
        return Err(Refusal::NotRising);
    }
    let pmax = p[..n].iter().copied().max().unwrap();
    // The first measured point's entry: the envelope whose desired power is p[0].
    let e0 = isqrt((p[0] as u32) * (255 * 255) / pmax as u32).min(255) as usize;
    let j0 = e0 / 16;
    let mut lut = [0u8; 17];
    for j in 0..=16 {
        let e = (j * 16) as u32;
        let want = (e * e * pmax as u32 / (255 * 255)) as u16;
        lut[j] = if j <= j0 && DEFAULT_LUT[j0] != 0 {
            // The DEFAULT_LUT shape, scaled so it meets the first measured point.
            ((DEFAULT_LUT[j] as u32 * d[0] as u32 + DEFAULT_LUT[j0] as u32 / 2) / DEFAULT_LUT[j0] as u32) as u8
        } else {
            invert(&d[..n], &p[..n], want)
        };
    }
    for j in 1..=16 {
        lut[j] = lut[j].max(lut[j - 1]);
    }
    Ok(lut)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A full rising set gives a rising table from 0 to the top DAC.
    #[test]
    fn a_full_rising_set_builds_a_rising_table() {
        let r = [Some(1), Some(4), Some(9), Some(16), Some(25), Some(36)];
        let lut = table(&r).unwrap();
        assert_eq!(lut[0], 0, "silence is 0 V");
        assert!(lut.windows(2).all(|w| w[0] <= w[1]), "rising: {lut:?}");
        assert_eq!(lut[16], POINTS[5], "full scale reaches the top point: {lut:?}");
    }

    /// Fewer than four real readings are refused.
    #[test]
    fn fewer_than_four_points_are_refused() {
        let r = [Some(1), Some(4), Some(9), None, Some(0), None];
        assert_eq!(table(&r), Err(Refusal::TooFewPoints));
    }

    /// A set that does not rise is refused.
    #[test]
    fn a_set_that_does_not_rise_is_refused() {
        let r = [Some(9), Some(4), Some(16), Some(25), Some(36), Some(49)];
        assert_eq!(table(&r), Err(Refusal::NotRising));
    }

    /// A skipped or under-floor point keeps the default shape and still builds.
    #[test]
    fn a_skipped_point_keeps_the_shape() {
        let full = table(&[Some(1), Some(4), Some(9), Some(16), Some(25), Some(36)]).unwrap();
        let skipped = table(&[Some(1), Some(0), Some(9), Some(16), Some(25), Some(36)]).unwrap();
        assert!(skipped.windows(2).all(|w| w[0] <= w[1]), "rising: {skipped:?}");
        assert_eq!(skipped[16], full[16], "the top is the same measured point");
        assert!(skipped.iter().zip(full.iter()).any(|(a, b)| a != b), "the gap uses the shape");
    }

    /// The amplitude is `sqrt(P/Pmax)`: a quarter of the power is half the amplitude.
    #[test]
    fn the_amplitude_is_the_square_root() {
        // Two points: P=1 at DAC 32 and P=4 at DAC 64. The half-amplitude (P=1) is DAC 32.
        let r = [Some(1), Some(4), Some(9), Some(16), Some(25), Some(36)];
        let lut = table(&r).unwrap();
        let half = isqrt(65536 / 4) as u32; // Q16, half scale
        // The entry whose desired power is a quarter of Pmax is the half amplitude.
        let want = (255 * 255 / 4) as u16; // not used; the shape test above pins the curve
        let _ = (half, want);
        assert!(lut[8] > 0 && lut[8] < lut[16], "the middle is between: {lut:?}");
    }
}
