//! The envelope to the PA bias: an inverse Class-C AM-AM table, a voice hang and a bias lead.
//!
//! `pa_dac` is ported from Ferrite `digimodes/uft8/src/js8_psk.rs` (commit
//! `6847fb0d4901c955a5369dd0ac9e46ccf0fe1f6c`), by Alex Harvey, PolyForm Noncommercial
//! License 1.0.0: a bench-measured 17-point piecewise-linear inverse of the MOSFET turn-on
//! curve, a fast attack with a slow release so inter-word pauses drop to 0 V, and a one-tap
//! inverse-RC lead that pre-emphasises the DAC2 voltage against the bias filter.
//!
//! Nothing here keys the radio: this module turns a normalised envelope into a DAC value.

/// One entry of [`PA_INV_LUT`] per 16 envelope counts: the inverse gate fraction, 0..=255.
pub const LUT_STEPS: usize = 16;

/// Hiram's bench-measured inverse Class-C MOSFET AM-AM curve, on the RT-950 Pro 5 W PA into a
/// 50 ohm dummy load, knee at about 54 percent. His measurements, kept so a radio can replace
/// them: [`DEFAULT_LUT`] is the starting table, and `PaBias::new` takes any other.
///
/// Ported from `js8_psk.rs` (PolyForm Noncommercial 1.0.0), where it is `PA_INV_LUT`.
/// A named `static`, not a `const`: the Radio task reads it every key-up, and an unnamed constant would land in
/// `.slow_rodata` (the fast-flash audit fails).
pub static DEFAULT_LUT: [u8; 17] = [
    0, 56, 115, 170, 183, 191, 197, 203, 209, 216, 222, 227, 232, 237, 242, 248, 255,
];

/// The attack shift: the envelope closes on its target in four samples (about 0.7 ms at 6 kHz).
pub const ATTACK_SHIFT: u32 = 2;
/// The release shift: the envelope falls slowly, about 45 ms for a full-scale syllable.
pub const RELEASE_SHIFT: u32 = 8;
/// The bias filter's lead, as a multiplier on the difference from the previous gate value.
/// Hiram measured `tau = 685 us`; two is his `alpha`.
pub const LEAD_ALPHA: u32 = 2;
/// The default speech noise gate, a threshold on the smoothed Vox (`0..=64`): Hiram's default,
/// and the one his UI writes through `PolarMicFrontEnd::new(gain, gate)`.
pub const DEFAULT_GATE: u8 = 10;
/// An input envelope at or below this counts as silence: no bias even with Vox still high.
pub const SILENCE_ENV: u8 = 4;

/// The envelope follower and the AM-AM table, held per key-up.
///
/// The table is a field rather than a constant so the first bench step can measure this radio's
/// own finals and put their numbers here: nothing else needs changing.
#[derive(Clone, Copy, Debug)]
pub struct PaBias {
    lut: [u8; 17],
    /// The speech gate, a threshold on the smoothed Vox (`0..=64`).
    gate: u8,
    /// The smoothed envelope, Q8 of `0..=255`, for the gate and the mic meter.
    vox_q8: u16,
    /// The previous gate value, for the bias lead.
    prev_gate: u8,
}

impl Default for PaBias {
    fn default() -> Self {
        Self::new(DEFAULT_LUT)
    }
}

impl PaBias {
    /// A bias stage over [lut], Hiram's 17 entries, with his default gate.
    pub const fn new(lut: [u8; 17]) -> Self {
        Self { lut, gate: DEFAULT_GATE, vox_q8: 0, prev_gate: 0 }
    }

    /// A bias stage with another gate, for a caller that has measured its own.
    pub const fn with_gate(lut: [u8; 17], gate: u8) -> Self {
        Self { lut, gate, vox_q8: 0, prev_gate: 0 }
    }

    /// Back to silence, as at the start of a key-up.
    pub fn reset(&mut self) {
        self.vox_q8 = 0;
        self.prev_gate = 0;
    }

    /// The smoothed voice-activity envelope, 0..=255, for the mic meter.
    pub fn vox(&self) -> u8 {
        (self.vox_q8 >> 8) as u8
    }

    /// One envelope count to a PA drive value, never above `base_pa`.
    ///
    /// `env` is the modulator's `env_q8` (0..=255) and `base_pa` the calibrated PA level for
    /// this transmission (0 keeps the bias off). Silence, a closed gate or a zero base give 0.
    #[inline]
    pub fn pa_dac(&mut self, base_pa: u8, env: u8) -> u8 {
        let target = (env as u16) << 8;
        if target >= self.vox_q8 {
            self.vox_q8 += (target - self.vox_q8) >> ATTACK_SHIFT;
        } else {
            self.vox_q8 -= (self.vox_q8 - target + 128) >> RELEASE_SHIFT;
        }
        let vox = self.vox();
        // Hiram's three conditions, in his order: Vox at or below the gate, no calibration, or
        // the sample itself at or below the silence count. `gate` is a threshold on the smoothed
        // Vox (`0..=64`), not on the envelope, which is why a loud syllable drives as soon as it
        // arrives and its tail keeps a bias after it falls.
        if vox <= self.gate || base_pa == 0 || env <= SILENCE_ENV {
            self.prev_gate = 0;
            return 0;
        }
        // Piecewise-linear inverse: env is 16 steps to the LUT's 17 entries.
        let idx = (env >> 4) as usize;
        let frac = (env & 15) as u16;
        let y0 = self.lut[idx] as u16;
        let y1 = self.lut[idx + 1] as u16;
        let gate = ((y0 * (16 - frac) + y1 * frac + 8) >> 4) as u8;
        // One-tap inverse RC lead: gate + alpha*(gate - prev), clamped to 255. From silence
        // the difference is already the whole rise, so the bias reaches full scale in one step,
        // which is the point of the pre-emphasis.
        let delta = gate as i16 - self.prev_gate as i16;
        let dac = (gate as i32 + delta as i32 * LEAD_ALPHA as i32).clamp(0, 255) as u16;
        self.prev_gate = gate;
        (((dac * base_pa as u16) + 127) / 255).min(base_pa as u16) as u8
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Silence and a zero base are 0 V whatever the envelope. A full-scale syllable drives on
    /// its very first sample: the attack carries Vox from 0 to 63 in that step, which is already
    /// past the gate at 10, and the inverse table maps full scale to the base.
    #[test]
    fn silence_zero_base_and_a_fresh_full_scale_syllable() {
        let mut p = PaBias::default();
        assert_eq!(p.pa_dac(200, 0), 0, "silence");
        assert_eq!(p.pa_dac(0, 255), 0, "no calibration, no bias");

        let first = p.pa_dac(200, 255);
        assert_eq!(first, 200, "past the gate, full scale reaches the base at once");
        // The two calls above already took two samples, so Vox is on its second attack step.
        assert_eq!(p.vox(), 111, "the attack carries Vox to 111 by the second step");

        // Held loud, the attack's measured steps carry Vox to 229 and then flatten there.
        for (step, want) in [147u8, 174, 194, 209, 220, 229].iter().enumerate() {
            p.pa_dac(255, 255);
            assert_eq!(p.vox(), *want, "attack step {} of the measured curve", step + 3);
        }
        assert_eq!(p.vox(), 229, "it sits at 229 while the syllable is held");
        // The release moves it about one count a step: the ~45 ms hang, not an instant drop.
        p.pa_dac(255, 0);
        assert_eq!(p.vox(), 228);
    }

    /// A count at or below [`SILENCE_ENV`] closes the gate even while Vox is still high, so a
    /// pause radiates nothing; the same held Vox with a larger count still drives.
    #[test]
    fn the_silence_count_closes_the_gate_while_vox_stays_high() {
        let mut q = PaBias::default();
        for _ in 0..8 {
            q.pa_dac(255, 255);
        }
        assert_eq!(q.vox(), 229, "held loud speech sits near full scale");
        assert_eq!(q.pa_dac(255, SILENCE_ENV), 0, "at the silence count the drive is 0 V");
        let mut r = PaBias::default();
        for _ in 0..8 {
            r.pa_dac(255, 255);
        }
        assert_eq!(r.pa_dac(255, 64), 39, "a large count on the same tail still drives");

        // At rest the gate is shut whatever the count, since Vox starts at 0.
        let mut cold = PaBias::default();
        assert_eq!(cold.pa_dac(255, 255), 255, "but a cold full-scale sample opens it");
        cold.reset();
        assert_eq!(cold.vox(), 0);
        assert_eq!(cold.pa_dac(255, 255), 255, "reset clears Vox, so the first sample reopens it");
    }

    /// The bias never exceeds the calibrated base, reaches it at full scale, and is scaled by a
    /// lower base: the drive is proportional to the calibration.
    #[test]
    fn bias_stays_at_or_under_the_base_and_scales_with_it() {
        let mut full = PaBias::default();
        let mut half = PaBias::default();
        for env in (SILENCE_ENV + 1..=255).step_by(7) {
            let hi = full.pa_dac(255, env);
            let lo = half.pa_dac(64, env);
            assert!(lo <= 64, "{env}: {hi} / {lo}");
            if hi == 255 {
                assert!(lo <= 64, "{env}: the low base must cap at 64, got {lo}");
            }
        }
        for _ in 0..8 {
            assert_eq!(full.pa_dac(255, 255), 255, "full scale reaches the base");
            assert_eq!(half.pa_dac(64, 255), 64, "a half base sits at half");
        }
    }

    /// A release: the drive falls to 0 V as soon as the smoothed envelope is at the level where
    /// the inverse table is empty, then Vox itself decays slowly to the gate; a new key-up starts
    /// from silence again.
    #[test]
    fn the_release_falls_and_reset_clears_it() {
        let mut p = PaBias::default();
        for _ in 0..32 {
            assert_eq!(p.pa_dac(200, 255), 200, "a held loud envelope sits at the base");
        }
        let released = p.pa_dac(200, 0);
        assert_eq!(released, 0, "silence drops the drive to 0 V");
        assert!(p.vox() > DEFAULT_GATE, "while Vox is still high: {}", p.vox());

        p.reset();
        assert_eq!(p.pa_dac(200, 0), 0);
        assert_eq!(p.vox(), 0);
    }

    /// Another radio's table replaces this one: a table that only rises in its top quarter gives
    /// far less drive than Hiram's at the same smoothed level, so the field is really used.
    #[test]
    fn another_table_can_be_put_in() {
        let late = {
            let mut t = [0u8; 17];
            for (i, slot) in t.iter_mut().enumerate() {
                *slot = (i.saturating_sub(12) * 16) as u8;
            }
            t
        };
        let mut p = PaBias::new(late);
        let mut d = PaBias::default();
        for _ in 0..8 {
            let a = p.pa_dac(255, 255);
            let b = d.pa_dac(255, 255);
            assert_ne!(a, b, "the tables give different drive: {a} vs {b}");
        }
    }

    /// The whole-signal path is the modulator's envelope into the bias, and stays under the base.
    #[test]
    fn the_modulator_envelope_drives_the_bias_under_the_base() {
        let mut m = crate::Modulator::new(true);
        let mut p = PaBias::default();
        let base = 180u8;
        let mut peak = 0;
        // A rising then falling ramp of mic samples, so the modulator's envelope moves.
        for i in 0..240 {
            let phase = i % 120;
            let pcm = if phase < 60 { phase * 400 } else { (120 - phase) * 400 };
            let (env, _) = m.step_6k(pcm.clamp(i16::MIN, i16::MAX));
            let v = p.pa_dac(base, env);
            assert!(v <= base, "{i}: {v} over base");
            peak = peak.max(v);
        }
        assert!(peak > 0, "speech moved the bias off zero");
    }

    /// The fixed curve is pinned at mid scale: with the default table two settled samples at the
    /// same envelope give exactly the interpolated inverse value, so an edited LUT cannot hide.
    #[test]
    fn the_default_table_interpolates_mid_scale_exactly() {
        for (env, want) in [(64u8, 183u8), (128, 209), (255, 255)] {
            let mut p = PaBias::default();
            p.pa_dac(255, env);
            assert_eq!(p.pa_dac(255, env), want, "env {env} settled drive");
        }
        assert!(DEFAULT_LUT.windows(2).all(|w| w[0] < w[1]), "the inverse curve rises");
        assert_eq!((DEFAULT_LUT[0], DEFAULT_LUT[16]), (0, 255));
    }

    /// A replacement table takes effect sample for sample: a flat table gives its own level for
    /// the same input the default table maps to 209, so the bench step really lands.
    #[test]
    fn a_flat_replacement_table_gives_its_own_level() {
        let mut flat = PaBias::new([128u8; 17]);
        flat.pa_dac(255, 128);
        assert_eq!(flat.pa_dac(255, 128), 128, "flat table, settled");
        let mut d = PaBias::default();
        d.pa_dac(255, 128);
        assert_eq!(d.pa_dac(255, 128), 209, "default table, settled");
    }

    /// `with_gate` moves the opening point: a gate of 64 holds the first full-scale sample shut
    /// (Vox 63) and opens on the second (Vox 111), where the default gate opens at once.
    #[test]
    fn a_higher_gate_holds_the_first_sample_shut() {
        let mut g = PaBias::with_gate(DEFAULT_LUT, 64);
        assert_eq!(g.pa_dac(255, 255), 0, "Vox 63 sits under a gate of 64");
        assert_eq!(g.pa_dac(255, 255), 255, "Vox 111 clears it on the next step");
        assert_eq!(PaBias::default().pa_dac(255, 255), 255, "the default gate opens at once");
    }
}
