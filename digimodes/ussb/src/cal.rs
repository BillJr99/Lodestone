//! The user's PA calibration: six fixed DAC readings to the 17-entry table.
//!
//! The caller drives [`POINTS`] in order, low to high, into a dummy load, and the
//! user reads the RF power on a wattmeter. Readings are hundredths of a watt, so a
//! few watts at Low power still resolve. [`table`] turns the six readings into the
//! envelope-to-DAC table: the desired power at envelope `e` is `(e/256)^2 * Pmax`
//! (the amplitude follows the envelope, power its square), and the DAC is the
//! measured curve inverted by linear interpolation. A reading of 0 (under the
//! meter's floor) or `None` (skipped) is not a point; the low end keeps the
//! [`DEFAULT_LUT`] square-root shape, scaled to the first point. A set that is
//! not rising, or has fewer than [`MIN_POINTS`] points, is refused.
//!
//! [`drive_dac`] scales a point's full-scale DAC value down to the factory level
//! for Low power, exactly as `pa::PaBias::pa_dac` scales the stored table, so the
//! drive used for a reading never exceeds that level.

use crate::pa::DEFAULT_LUT;

/// The six fixed DAC points, low to high. The RT-950 Pro Class-C PA turns on at about
/// 54 percent (`pa::DEFAULT_LUT`, `pa.rs:14-23`), so every point sits at or above that knee
/// and the top point reaches full scale; a point under the meter's floor is skipped.
pub const POINTS: [u8; 6] = [144, 168, 192, 216, 240, 255];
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

/// The calibration drive for one point, scaled to the factory level `base_pa` for Low power
/// (`None` when `base_pa` is 0: nothing may key). This is the same scale `pa::PaBias::pa_dac`
/// applies to the stored table, so a measured point and a used point mean the same DAC.
pub fn drive_dac(point_dac: u8, base_pa: u8) -> Option<u8> {
    if base_pa == 0 {
        return None;
    }
    Some((((point_dac as u16) * (base_pa as u16) + 127) / 255) as u8)
}

/// Integer square root (Newton), for the amplitude `sqrt(P/Pmax)`.
fn isqrt(n: u32) -> u32 {
    let mut x = n;
    let mut y = x.div_ceil(2);
    while y < x {
        x = y;
        y = (x + n / x) / 2;
    }
    x
}

/// The DAC for a desired power, from the measured `(dac, power)` points, sorted by
/// DAC and strictly rising in power. Powers are hundredths of a watt; the products
/// stay in `u64` so a full-scale reading cannot overflow.
fn invert(d: &[u8], p: &[u32], want: u32) -> u8 {
    if want == 0 || p[0] == 0 {
        return 0;
    }
    if want < p[0] {
        // Below the first measured point: the default curve's square-root rise. `frac` is the amplitude in
        // Q8 (sqrt(65536)), so the scale divides by 256, not 65536.
        let frac = isqrt((want as u64 * 65536 / p[0] as u64) as u32);
        return ((d[0] as u32 * frac + 128) / 256) as u8;
    }
    for i in 1..d.len() {
        if want <= p[i] {
            let dp = p[i] - p[i - 1];
            let dd = d[i] - d[i - 1];
            // u64: a full-scale centiwatt reading times a DAC step cannot wrap (lode-pa-cal F3).
            let num = (want - p[i - 1]) as u64 * dd as u64;
            return d[i - 1] + ((num + dp as u64 / 2) / dp as u64) as u8;
        }
    }
    d[d.len() - 1]
}

/// Build the 17-entry table from six readings (hundredths of a watt; `None` skipped,
/// `Some(0)` under the meter's floor). [`Refusal::TooFewPoints`] when fewer than
/// [`MIN_POINTS`] are real, [`Refusal::NotRising`] when they do not rise.
pub fn table(readings: &[Option<u32>; 6]) -> Result<[u8; 17], Refusal> {
    let mut d = [0u8; 6];
    let mut p = [0u32; 6];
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
    let e0 = isqrt((p[0] as u64 * (256 * 256) / pmax as u64) as u32).min(255) as usize;
    // The default shape at that envelope, interpolated between the grid entries around it,
    // in Q4 (16x) units so the scale below stays exact.
    let j0 = e0 / 16;
    let base = if j0 >= 16 {
        DEFAULT_LUT[16] as u32 * 16
    } else {
        let frac = (e0 - j0 * 16) as u32;
        (DEFAULT_LUT[j0] as u32) * (16 - frac) + (DEFAULT_LUT[j0 + 1] as u32) * frac
    };
    let mut lut = [0u8; 17];
    for j in 0..=16 {
        let e = (j * 16) as u32;
        // 256 * 256, not 255 * 255: at j = 16 the exact value is pmax, so it never wraps.
        let want = (e as u64 * e as u64 * pmax as u64 / (256 * 256)) as u32;
        lut[j] = if e <= e0 as u32 && base != 0 {
            // The DEFAULT_LUT shape, scaled so it meets the first measured point at e0.
            ((DEFAULT_LUT[j] as u32 * 16 * d[0] as u32 + base / 2) / base) as u8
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
        let r = [Some(100), Some(400), Some(900), Some(1600), Some(2500), Some(3600)];
        let lut = table(&r).unwrap();
        assert_eq!(lut[0], 0, "silence is 0 V");
        assert!(lut.windows(2).all(|w| w[0] <= w[1]), "rising: {lut:?}");
        assert_eq!(lut[16], POINTS[5], "full scale reaches the top point: {lut:?}");
    }

    /// Fewer than four real readings are refused.
    #[test]
    fn fewer_than_four_points_are_refused() {
        let r = [Some(100), Some(400), Some(900), None, Some(0), None];
        assert_eq!(table(&r), Err(Refusal::TooFewPoints));
    }

    /// A set that does not rise is refused.
    #[test]
    fn a_set_that_does_not_rise_is_refused() {
        let r = [Some(900), Some(400), Some(1600), Some(2500), Some(3600), Some(4900)];
        assert_eq!(table(&r), Err(Refusal::NotRising));
    }

    /// A skipped or under-floor point keeps the default shape and still builds.
    #[test]
    fn a_skipped_point_keeps_the_shape() {
        let full = table(&[Some(100), Some(400), Some(900), Some(1600), Some(2500), Some(3600)]).unwrap();
        let skipped = table(&[Some(100), Some(0), Some(900), Some(1600), Some(2500), Some(3600)]).unwrap();
        assert!(skipped.windows(2).all(|w| w[0] <= w[1]), "rising: {skipped:?}");
        assert_eq!(skipped[16], full[16], "the top is the same measured point");
        assert!(skipped.iter().zip(full.iter()).any(|(a, b)| a != b), "the gap uses the shape");
    }

    /// The desired power is `(e/256)^2 * Pmax`: at entry 8 (envelope 128) with Pmax 36 W
    /// the desired power is 9 W, which the reading set measured at DAC 192.
    #[test]
    fn the_desired_power_is_the_square_of_the_envelope() {
        let r = [Some(100), Some(400), Some(900), Some(1600), Some(2500), Some(3600)];
        let lut = table(&r).unwrap();
        assert_eq!(lut[8], POINTS[2], "entry 8 is the DAC measured at a quarter power: {lut:?}");
    }

    /// The top entry never wraps: a full-scale reading reaches the top DAC, not a truncated
    /// integer (the old `255 * 255` denominator overflowed at `j = 16`).
    #[test]
    fn the_top_entry_never_wraps() {
        let r = [Some(10_000), Some(20_000), Some(30_000), Some(40_000), Some(50_000), Some(651_000)];
        let lut = table(&r).unwrap();
        assert_eq!(lut[16], POINTS[5], "full scale reaches the top point: {lut:?}");
        assert!(lut.windows(2).all(|w| w[0] <= w[1]), "rising: {lut:?}");
    }

    /// The six points sit at or above the documented Class-C knee and reach full scale, so a
    /// real PA gives at least four readings above the turn-on (the old low points read 0 W).
    #[test]
    fn the_points_cover_the_active_pa_range() {
        // pa::DEFAULT_LUT documents the RT-950 Pro knee at about 54 percent.
        let knee = (54 * 255 + 50) / 100;
        assert!(
            POINTS.iter().filter(|&&p| p as u32 >= knee).count() >= MIN_POINTS,
            "points {POINTS:?} leave fewer than {MIN_POINTS} above the {knee} knee"
        );
        assert_eq!(POINTS[5], 255, "full scale is covered");
    }

    /// Below the first measured point the default shape is scaled to the interpolated value at
    /// that point, not snapped to the lower grid entry.
    #[test]
    fn the_low_end_scales_to_the_first_measured_envelope() {
        // d[0] = POINTS[2], e0 = 42 (between grid entries 2 and 3).
        let r = [None, None, Some(100), Some(400), Some(900), Some(3600)];
        let lut = table(&r).unwrap();
        assert!(lut[2] < POINTS[2], "the low end is scaled, not the full first DAC: {lut:?}");
        assert_eq!(lut[2], 148, "DEFAULT_LUT[2] scaled to e0 = 42: {lut:?}");
    }

    /// A full-scale range of centiwatt readings does not overflow the inverse interpolation (lode-pa-cal F3).
    #[test]
    fn full_scale_centiwatts_do_not_overflow() {
        let r = [Some(1_000_000_000), Some(1_500_000_000), Some(2_000_000_000), Some(2_147_483_647), None, None];
        let lut = table(&r).unwrap();
        assert!(lut.windows(2).all(|w| w[0] <= w[1]), "rising: {lut:?}");
        assert!(lut.iter().any(|&v| v > 1), "the curve is not flat: {lut:?}");
        assert_eq!(lut[16], POINTS[3], "the top reaches the top measured point");
    }

    /// Hundredths of a watt resolve at Low power: a 0.99 W reading is not rounded away, and
    /// the square-law interpolation uses it.
    #[test]
    fn hundredths_of_a_watt_resolve() {
        let coarse = table(&[Some(1), Some(4), Some(9), Some(16), Some(25), Some(36)]).unwrap();
        let fine = table(&[Some(99), Some(400), Some(900), Some(1600), Some(2500), Some(3600)]).unwrap();
        assert_ne!(coarse, fine, "a tenth of a watt changes the low end");
        assert!(fine[2] < fine[3], "rising");
    }

    /// The drive for a point never exceeds the factory Low level, and a zero level refuses.
    #[test]
    fn the_drive_never_exceeds_the_low_power_level() {
        for &point in POINTS.iter() {
            for base in 1..=255u8 {
                let dac = drive_dac(point, base).expect("a nonzero level drives");
                assert!(dac <= base, "point {point} drove {dac} above level {base}");
            }
        }
        assert_eq!(drive_dac(POINTS[5], 0), None, "no level, no key");
    }
}
