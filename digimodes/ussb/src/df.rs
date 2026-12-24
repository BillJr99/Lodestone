//! The 6 kHz circular phase limiter and the `REG_40` sigma-delta step.
//!
//! At `fs = 6,000 Hz` the instantaneous frequency deviation is periodic modulo `6,000 Hz` on the
//! complex circle, so a deviation below the passband's lower edge is often closer, modulo
//! `6,000 Hz`, to the upper edge. [`limit`] folds those onto the edge the bench expects, and
//! [`step`] turns the limited deviation into the `REG_40` mantissa with 1st-order
//! sigma-delta feedback.

use core::num::NonZeroU16;

/// Fold a deviation onto the passband edge it is closer to, modulo `6,000 Hz`.
///
/// USB keeps `[-450, +2450] Hz`; LSB keeps `[-2450, +450] Hz`. The exact ties at `-2000 Hz`
/// and `+2000 Hz` keep the edge the caller asked for.
#[inline]
pub const fn limit(df_hz: i16, lsb: bool) -> i16 {
    if lsb {
        if df_hz > 2_000 {
            -2_450
        } else if df_hz < -2_450 {
            -2_450
        } else if df_hz > 450 {
            450
        } else {
            df_hz
        }
    } else if df_hz < -2_000 {
        2_450
    } else if df_hz < -450 {
        -450
    } else if df_hz > 2_450 {
        2_450
    } else {
        df_hz
    }
}

/// One `REG_40` sigma-delta quantization of a commanded deviation.
///
/// `slope_1e4` is the `REG_40` slope in `1e-4 Hz` per `REG_40` bit; it is a `NonZeroU16`
/// because a zero slope would divide by zero in a transmit path, so a zero slope is
/// refused at construction rather than panicking while keyed.
///
/// `step_1e4` below is `slope_1e4 * 32`: the mantissa is written as `m << 5` (`exp 7` of
/// the `REG_40` field), so one mantissa step covers 32 slope units, which is
/// `slope_1e4 * 32` in `1e-4 Hz`.
///
/// Returns the clamped `0..=255` mantissa and the residual in `1e-4 Hz` for the next sample.
#[inline]
pub fn step(df_cmd: i16, lsb: bool, m0: u8, slope_1e4: NonZeroU16, err_1e4: &mut i32) -> u8 {
    let step_1e4 = (slope_1e4.get() as i32) * 32;
    let (df_lo, df_hi) = if lsb { (-2_450i16, 450i16) } else { (-450i16, 2_450i16) };
    let df_cmd = df_cmd.clamp(df_lo, df_hi);

    let want_1e4 = (df_cmd as i32) * 10_000 + *err_1e4;
    let dm = (want_1e4 + if want_1e4 >= 0 { step_1e4 / 2 } else { -step_1e4 / 2 }) / step_1e4;
    let m_raw = m0 as i32 + dm;
    let m = m_raw.clamp(0, 255) as u8;

    let next = if m_raw < 0 || m_raw > 255 {
        0
    } else {
        (want_1e4 - dm * step_1e4).clamp(-step_1e4, step_1e4)
    };
    *err_1e4 = next;
    m
}

#[cfg(test)]
mod tests {
    use core::num::NonZeroU16;

    fn nz(v: u16) -> NonZeroU16 {
        NonZeroU16::new(v).unwrap()
    }

use super::*;

    #[test]
    fn usb_keeps_the_nominal_passband() {
        assert_eq!(limit(-450, false), -450);
        assert_eq!(limit(0, false), 0);
        assert_eq!(limit(2450, false), 2450);
    }

    #[test]
    fn lsb_mirrors_through_sign_inversion() {
        assert_eq!(limit(450, true), 450);
        assert_eq!(limit(0, true), 0);
        assert_eq!(limit(-2450, true), -2450);
    }

    #[test]
    fn a_deviation_past_the_wrap_goes_to_the_far_edge() {
        // USB: -2100 Hz is closer modulo 6000 to +2450 than to -450.
        assert_eq!(limit(-2100, false), 2450);
        // LSB: +2100 Hz is closer modulo 6000 to -2450 than to +450.
        assert_eq!(limit(2100, true), -2450);
        // The ties keep the edge the caller asked for.
        assert_eq!(limit(-2000, false), -450);
        assert_eq!(limit(2000, true), 450);
    }

    #[test]
    fn a_step_mid_scale_is_the_mantissa_asked_for() {
        // One step is slope_1e4 / 32 in 1e-4 Hz: 10_000e-4 / 32 = 312.5e-4 Hz. The
        // divider truncates, so 1000 Hz wants 31 steps and carries the rest.
        let mut err = 0i32;
        let m = step(1000, false, 128, nz(10_000), &mut err);
        assert_eq!(m, 159);
        assert_eq!(err, 80_000);
    }

    #[test]
    fn a_step_that_wants_past_the_rail_saturates_and_clears_the_residual() {
        let mut err = 0i32;
        let m = step(3000, false, 250, nz(10_000), &mut err);
        assert_eq!(m, 255);
        assert_eq!(err, 0, "a saturated step clears the residual");
    }

    #[test]
    fn a_small_deviation_keeps_its_residual_for_the_next_sample() {
        // One step is 312.5e-4 Hz. 50 Hz wants 1.6 steps: the first sample rounds
        // to +2 and carries the rest, which clamps at the step; the second sample
        // starts from +2 with that carried residual, so it rounds to +3.
        let mut err = 0i32;
        let first = step(50, false, 128, nz(10_000), &mut err);
        assert_eq!(first, 130);
        assert_eq!(err, -140_000);
        let second = step(50, false, first, nz(10_000), &mut err);
        assert_eq!(second, 131);
        assert_eq!(err, 40_000);
    }
}
