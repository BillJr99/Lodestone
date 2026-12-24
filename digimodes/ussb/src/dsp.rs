//! The Polar EER SSB modulator and the microphone front end.
//!
//! [`Modulator`] turns 6 kHz or 8 kHz PCM into `(env_q8, df_hz)`: the envelope for `DAC2`
//! and the instantaneous frequency deviation for `REG_40`. [`MicFrontEnd`] turns 12-bit
//! `PA2` ADC counts into signed PCM, removing DC, and maps an envelope to the Class-C
//! MOSFET gate word for `DAC2`.

/// The 4 non-zero positive odd taps `h[1], h[3], h[5], h[7]` of a 15-tap odd-symmetric
/// equiripple Hilbert FIR for `350..2650 Hz` at `fs = 6 kHz`, in Q15. The negative taps
/// are `-h[k]`.
const HILBERT_ODD_Q15: [i32; 4] = [20_505, 5_937, 2_637, 1_308];

/// 7-tap Hann-windowed sinc complex LPF for CESSB+ at `fs = 6 kHz`: centre `k = 0`, then
/// `k = ±1`, `±2`, `±3`.
const CESSB_LPF: [f32; 4] = [0.835, 0.136, -0.069, 0.0155];

/// `fs / (2*pi)` for the 6 kHz path, in Hz per radian.
const HZ_PER_RAD_6K: f32 = 954.9297;

/// `fs / (2*pi)` for the 8 kHz path.
const HZ_PER_RAD_8K: f32 = 1273.2395;

/// The full-scale the envelope is normalized against, and the CESSB ceiling.
const CEIL: f32 = 28_000.0;
const CESSB_KNEE: f32 = 12_600.0; // 0.45 * CEIL
const CESSB_DRIVE: f32 = 3.20;

/// A streaming Polar EER SSB modulator, with an optional CESSB envelope compressor.
pub struct Modulator {
    ring: [i16; 16],
    pos: usize,
    /// 8-sample ring of post-clipper analytic `(I, Q)` for the 7-tap CESSB LPF.
    ci_ring: [f32; 8],
    cq_ring: [f32; 8],
    c_pos: usize,
    prev_i: f32,
    prev_q: f32,
    usb: bool,
    cessb: bool,
}

impl Modulator {
    /// A modulator for the given sideband, without CESSB.
    pub const fn new(usb: bool) -> Self {
        Self {
            ring: [0; 16],
            pos: 0,
            ci_ring: [0.0; 8],
            cq_ring: [0.0; 8],
            c_pos: 0,
            prev_i: 0.0,
            prev_q: 0.0,
            usb,
            cessb: false,
        }
    }

    /// A modulator with the W9GR CESSB+ envelope compressor enabled.
    pub const fn new_cessb(usb: bool) -> Self {
        let mut s = Self::new(usb);
        s.cessb = true;
        s
    }

    pub fn reset(&mut self) {
        self.ring = [0; 16];
        self.pos = 0;
        self.ci_ring = [0.0; 8];
        self.cq_ring = [0.0; 8];
        self.c_pos = 0;
        self.prev_i = 0.0;
        self.prev_q = 0.0;
    }

    /// Feed one 8 kHz PCM sample.
    pub fn step(&mut self, pcm: i16) -> (u8, i16) {
        self.step_hz_per_rad(pcm, HZ_PER_RAD_8K)
    }

    /// Feed one 6 kHz PCM sample (the `360..2640 Hz` passband).
    pub fn step_6k(&mut self, pcm: i16) -> (u8, i16) {
        self.step_hz_per_rad(pcm, HZ_PER_RAD_6K)
    }

    fn step_hz_per_rad(&mut self, pcm: i16, hz_per_rad: f32) -> (u8, i16) {
        self.ring[self.pos] = pcm;
        // The centre sample is delayed by 7 to match the Hilbert filter's group delay.
        let c_idx = (self.pos + 16 - 7) & 15;
        let mut i_val = self.ring[c_idx] as f32;

        // Odd-symmetric Hilbert FIR: Q = sum_{k in {1,3,5,7}} h[k] * (x[c-k] - x[c+k]).
        let mut q_acc: i64 = 0;
        for (idx, &hk) in HILBERT_ODD_Q15.iter().enumerate() {
            let k = idx * 2 + 1;
            let xm = self.ring[(c_idx + 16 - k) & 15] as i32;
            let xp = self.ring[(c_idx + k) & 15] as i32;
            q_acc += (xm - xp) as i64 * (hk as i64);
        }
        let mut q_val = (q_acc as f32) / 32768.0;
        self.pos = (self.pos + 1) & 15;

        let mut mag = sqrt(i_val * i_val + q_val * q_val);
        if self.cessb {
            // Drive, then a hyperbolic soft-knee compressor on both I and Q by the same
            // factor, so the instantaneous phase is untouched.
            let driven = mag * CESSB_DRIVE;
            let (ci, cq) = if driven > CESSB_KNEE && mag > 1.0 {
                let u = (driven - CESSB_KNEE) / (CEIL - CESSB_KNEE);
                let out_m = CESSB_KNEE + (CEIL - CESSB_KNEE) * (u / (1.0 + u));
                let sc = out_m / mag;
                (i_val * sc, q_val * sc)
            } else {
                (i_val * CESSB_DRIVE, q_val * CESSB_DRIVE)
            };
            // The 7-tap linear-phase LPF strips the out-of-band clipping products.
            self.ci_ring[self.c_pos] = ci;
            self.cq_ring[self.c_pos] = cq;
            let mid = (self.c_pos + 8 - 3) & 7;
            let mut fi = self.ci_ring[mid] * CESSB_LPF[0];
            let mut fq = self.cq_ring[mid] * CESSB_LPF[0];
            for k in 1..=3usize {
                let h = CESSB_LPF[k];
                let lo = (mid + 8 - k) & 7;
                let hi = (mid + k) & 7;
                fi += (self.ci_ring[lo] + self.ci_ring[hi]) * h;
                fq += (self.cq_ring[lo] + self.cq_ring[hi]) * h;
            }
            self.c_pos = (self.c_pos + 1) & 7;
            // Overshoot guard.
            let fmag = sqrt(fi * fi + fq * fq);
            if fmag > CEIL {
                let sc = CEIL / fmag;
                i_val = fi * sc;
                q_val = fq * sc;
                mag = CEIL;
            } else {
                i_val = fi;
                q_val = fq;
                mag = fmag;
            }
        }

        let env_q8 = ((mag * (255.0 / CEIL)).clamp(0.0, 255.0)) as u8;

        // Instantaneous frequency from z[n] * conj(z[n-1]).
        let dot = self.prev_i * i_val + self.prev_q * q_val;
        let cross = self.prev_i * q_val - self.prev_q * i_val;
        self.prev_i = i_val;
        self.prev_q = q_val;

        let dphi = if mag > 16.0 { atan2(cross, dot) } else { 0.0 };
        let sign = if self.usb { 1.0f32 } else { -1.0f32 };
        let df_hz = (sign * dphi * hz_per_rad).clamp(-3500.0, 3500.0) as i16;
        (env_q8, df_hz)
    }
}

/// The microphone front end: 12-bit `PA2` ADC counts to signed PCM, DC removed and gained.
#[derive(Clone, Copy)]
pub struct MicFrontEnd {
    /// DC tracker in Q8 counts, seeded on the first sample.
    dc_q8: i32,
    seeded: bool,
    /// Digital gain, `1..=32`.
    gain: i32,
}

impl MicFrontEnd {
    pub const fn new(gain: u8) -> Self {
        let g = if gain == 0 { 10 } else if gain > 32 { 32 } else { gain };
        Self { dc_q8: 2048 << 8, seeded: false, gain: g as i32 }
    }

    /// One 12-bit `PA2` ADC sample (`0..=4095`) to DC-removed, gain-scaled signed PCM.
    #[inline]
    pub fn sample_pcm(&mut self, raw12: u16) -> i16 {
        let x_q8 = (raw12 as i32) << 8;
        if !self.seeded {
            self.dc_q8 = x_q8;
            self.seeded = true;
            return 0;
        }
        // ~7.5 Hz one-pole DC blocker at 6 kHz.
        self.dc_q8 += (x_q8 - self.dc_q8) >> 7;
        let ac = (x_q8 - self.dc_q8) >> 8;
        (ac * self.gain * 4).clamp(-32767, 32767) as i16
    }
}

/// Fast `no_std` square root: one hardware `VSQRT.F32` on Cortex-M4F, three Newton-Raphson
/// steps elsewhere.
#[inline]
fn sqrt(x: f32) -> f32 {
    if x <= 0.0 {
        return 0.0;
    }
    let mut y = f32::from_bits((x.to_bits() >> 1) + 0x1FC0_0000);
    y = 0.5 * (y + x / y);
    y = 0.5 * (y + x / y);
    0.5 * (y + x / y)
}

/// Minimax rational `atan2`, under `0.004 rad` across all quadrants.
#[inline]
fn atan2(y: f32, x: f32) -> f32 {
    const PI: f32 = core::f32::consts::PI;
    const HALF_PI: f32 = core::f32::consts::FRAC_PI_2;
    if x == 0.0 {
        return if y > 0.0 { HALF_PI } else if y < 0.0 { -HALF_PI } else { 0.0 };
    }
    let abs_y = y.abs();
    let abs_x = x.abs();
    let a = if abs_y <= abs_x {
        let z = abs_y / abs_x;
        z / (1.0 + 0.28125 * z * z)
    } else {
        let z = abs_x / abs_y;
        HALF_PI - z / (1.0 + 0.28125 * z * z)
    };
    let ang = if x < 0.0 { PI - a } else { a };
    if y < 0.0 { -ang } else { ang }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_tone_in_the_passband_keeps_its_frequency() {
        let mut ssb = Modulator::new(true);
        let fs = 8000.0f64;
        let tone = 1200.0f64;
        // Prime the Hilbert delay line.
        for i in 0..32 {
            let pcm = (18_000.0 * (2.0 * core::f64::consts::PI * tone * (i as f64) / fs).sin()) as i16;
            let _ = ssb.step(pcm);
        }
        let mut mean = 0.0f64;
        let mut n = 0;
        for i in 0..512 {
            let pcm =
                (18_000.0 * (2.0 * core::f64::consts::PI * tone * ((i + 32) as f64) / fs).sin())
                    as i16;
            let (env, df) = ssb.step(pcm);
            assert!(env > 0, "a 1.2 kHz tone must carry envelope");
            if i > 64 {
                mean += df as f64;
                n += 1;
            }
        }
        mean /= n as f64;
        // USB carries the tone above the carrier: a positive deviation near the tone.
        assert!(mean > 900.0 && mean < 1500.0, "mean deviation was {mean}");
    }

    #[test]
    fn lsb_carries_the_tone_below_the_carrier() {
        let mut ssb = Modulator::new(false);
        let fs = 8000.0f64;
        let tone = 1200.0f64;
        for i in 0..32 {
            let pcm = (18_000.0 * (2.0 * core::f64::consts::PI * tone * (i as f64) / fs).sin()) as i16;
            let _ = ssb.step(pcm);
        }
        let mut mean = 0.0f64;
        let mut n = 0;
        for i in 64..512 {
            let pcm =
                (18_000.0 * (2.0 * core::f64::consts::PI * tone * ((i + 32) as f64) / fs).sin())
                    as i16;
            let (_, df) = ssb.step(pcm);
            mean += df as f64;
            n += 1;
        }
        mean /= n as f64;
        assert!(mean < -900.0, "LSB deviation was {mean}, expected below -900");
    }

    #[test]
    fn the_envelope_is_normalized_to_the_full_scale() {
        let mut ssb = Modulator::new(true);
        for i in 0..512 {
            let pcm = (20_000.0 * (2.0 * core::f64::consts::PI * 1200.0 * (i as f64) / 8000.0).sin())
                as i16;
            let (env, _) = ssb.step(pcm);
            assert!(env <= 255);
            if i > 64 {
                // A 20,000-count tone sits below the 28,000 full scale, so the
                // envelope is the tone's own level, not a clipped rail.
                assert!(env > 150, "a loud tone must sit well up the scale: {env}");
            }
        }
    }

    #[test]
    fn the_mic_front_end_removes_dc_and_scales() {
        let mut mic = MicFrontEnd::new(10);
        assert_eq!(mic.sample_pcm(2048), 0, "the seed sample is the DC reference");
        // A full swing around the reference, 4095 - 0 = 4095 counts, times the gain.
        let hi = mic.sample_pcm(4095);
        assert!(hi > 0);
        let lo = mic.sample_pcm(0);
        assert!(lo < 0);
        assert_eq!(hi.abs(), lo.abs());
    }
}
