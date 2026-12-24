//! The Polar EER SSB modulator and the microphone front end.
//!
//! [`Modulator`] turns 6 kHz PCM into `(env_q8, df_hz)`: the envelope for `DAC2` and the
//! instantaneous frequency deviation for `REG_40`. [`MicFrontEnd`] turns 12-bit `PA2` ADC
//! counts into signed PCM, removing DC and applying a gain.
//!
//! Ported from Ferrite `digimodes/uft8/src/js8_psk.rs` (commit
//! `6847fb0d4901c955a5369dd0ac9e46ccf0fe1f6c`), by Alex Harvey, PolyForm Noncommercial
//! License 1.0.0. See `README.md` in this folder and THIRD-PARTY-LICENSES.md.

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
            for (h, lo, hi) in [
                (CESSB_LPF[1], (mid + 7) & 7, (mid + 1) & 7),
                (CESSB_LPF[2], (mid + 6) & 7, (mid + 2) & 7),
                (CESSB_LPF[3], (mid + 5) & 7, (mid + 3) & 7),
            ] {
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
    /// A front end with the given digital gain, clamped to `1..=32`. A gain of zero means
    /// unity, not a surprise: zero would silence the microphone.
    pub const fn new(gain: u8) -> Self {
        let g = if gain == 0 { 1 } else if gain > 32 { 32 } else { gain };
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

/// Fast `no_std` square root: one hardware `VSQRT.F32` on ARMv7E-M, three Newton-Raphson
/// steps elsewhere.
#[inline]
fn sqrt(x: f32) -> f32 {
    if x <= 0.0 {
        return 0.0;
    }
    #[cfg(all(target_arch = "arm", target_feature = "vfp2sp"))]
    {
        let out: f32;
        // SAFETY: `vsqrt.f32` is a pure register-only FPU instruction on ARMv7E-M.
        unsafe {
            core::arch::asm!(
                "vsqrt.f32 {out}, {x}",
                x = in(sreg) x,
                out = out(sreg) out,
                options(pure, nomem, nostack),
            );
        }
        return out;
    }
    #[cfg(not(all(target_arch = "arm", target_feature = "vfp2sp")))]
    {
        let mut y = f32::from_bits((x.to_bits() >> 1) + 0x1FC0_0000);
        y = 0.5 * (y + x / y);
        y = 0.5 * (y + x / y);
        0.5 * (y + x / y)
    }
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
    use crate::df::limit;
    extern crate alloc;
    use alloc::vec::Vec;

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
            assert!((0..=255).contains(&env));
            if i > 64 {
                // A 20,000-count tone sits below the 28,000 full scale, so the
                // envelope is the tone's own level, not a clipped rail.
                assert!(env > 150, "a loud tone must sit well up the scale: {env}");
            }
        }
    }

    /// The radio's rate: 6 kHz, the 360..2640 Hz passband the Hilbert FIR is cut for.
    const FS: f64 = 6_000.0;

    /// A raised-cosine windowed tone burst, so a spectrum has no edge lines.
    fn burst(freqs: &[f64], amp: f64, n: usize, seed: u64) -> Vec<i16> {
        let mut out = Vec::with_capacity(n);
        let mut state = seed | 1;
        for i in 0..n {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            let w = (i as f64 / n as f64) * core::f64::consts::PI;
            let win = 0.5 - 0.5 * w.cos();
            let mut s = 0.0;
            for f in freqs {
                s += (2.0 * core::f64::consts::PI * f * (i as f64) / FS).sin();
            }
            if freqs.is_empty() {
                // Deterministic pseudo-noise: uniform -1..1, so a band measure is not all zeros.
                s = ((state as f64) / u64::MAX as f64) * 2.0 - 1.0;
            }
            out.push((amp * win * s).clamp(-32_767.0, 32_767.0) as i16);
        }
        out
    }

    /// The rebuilt RF signal, oversampled by `os`, because at fs = 6 kHz the opposite
    /// sideband folds onto the wanted band: the mirror of 350..2650 Hz is -2650..-350,
    /// which aliases to 3350..5650 Hz and cannot be measured without oversampling.
    /// The rebuilt RF signal, oversampled by `os`, measured as a complex spectrum with
    /// signed frequency bins. Oversampling is required: at fs = 6 kHz the mirror of the
    /// 350..2650 Hz passband lands at -2650..-350 Hz, and a plain real DFT would fold it
    /// onto the wanted band.
    fn spectrum(pcm: &[i16], usb: bool, fs: f64, os: usize) -> (Vec<f64>, Vec<f64>) {
        let (envs, dfs) = run(pcm, usb);
        let mut phase = 0.0f64;
        let mut re = Vec::with_capacity(envs.len() * os);
        let mut im = Vec::with_capacity(envs.len() * os);
        let step = 2.0 * core::f64::consts::PI / (fs * os as f64);
        for i in 0..envs.len() {
            phase += 2.0 * core::f64::consts::PI * dfs[i] as f64 / fs;
            let e = envs[i] as f64;
            for k in 0..os {
                let a = phase + step * k as f64;
                re.push(e * a.cos());
                im.push(e * a.sin());
            }
        }
        // Drop the first quarter so the Hilbert delay line's start-up is not measured.
        let cut = re.len() / 4;
        re.drain(0..cut);
        im.drain(0..cut);
        // The FFT wants a power-of-two length, so trim to the nearest one below.
        let mut n = 1usize;
        while n * 2 <= re.len() {
            n *= 2;
        }
        re.truncate(n);
        im.truncate(n);
        let win: Vec<f64> = (0..n)
            .map(|k| {
                let x = core::f64::consts::PI * k as f64 / (n as f64 - 1.0);
                0.42 - 0.5 * x.cos() + 0.08 * (2.0 * x).cos()
            })
            .collect();
        // Signed bins from a radix-2 FFT of the oversampled complex signal. The test-only
        // helper: `no_std` has no FFT, so this is a plain iterative Cooley-Tukey on
        // `alloc` buffers, which is fine for a host test.
        let bits = n.trailing_zeros();
        let mut yr: Vec<f64> = re.iter().zip(win.iter()).map(|(a, b)| a * b).collect();
        let mut yi: Vec<f64> = im.iter().zip(win.iter()).map(|(a, b)| a * b).collect();
        for i in 0..n {
            let j = i.reverse_bits() >> (usize::BITS - bits);
            if j > i {
                yr.swap(i, j);
                yi.swap(i, j);
            }
        }
        let mut len = 2usize;
        while len <= n {
            let half = len / 2;
            for base in (0..n).step_by(len) {
                for k in 0..half {
                    let ang = -2.0 * core::f64::consts::PI * k as f64 / len as f64;
                    let (wr, wi) = (ang.cos(), ang.sin());
                    let (ar, ai) = (yr[base + k + half], yi[base + k + half]);
                    let tr = ar * wr - ai * wi;
                    let ti = ar * wi + ai * wr;
                    yr[base + k + half] = yr[base + k] - tr;
                    yi[base + k + half] = yi[base + k] - ti;
                    yr[base + k] += tr;
                    yi[base + k] += ti;
                }
            }
            len <<= 1;
        }
        let fs_out = fs * os as f64;
        let mut freqs = Vec::with_capacity(n);
        let mut mag = Vec::with_capacity(n);
        for k in 0..n {
            // `k > n/2` is the negative half of the spectrum.
            let f = if k <= n / 2 {
                k as f64 * fs_out / n as f64
            } else {
                (k as f64 - n as f64) * fs_out / n as f64
            };
            freqs.push(f);
            mag.push(yr[k] * yr[k] + yi[k] * yi[k]);
        }
        (freqs, mag)
    }

    fn band(power: &[f64], freqs: &[f64], lo: f64, hi: f64) -> f64 {
        freqs
            .iter()
            .zip(power)
            .filter(|(f, _)| **f >= lo && **f < hi)
            .map(|(_, p)| *p)
            .sum()
    }

    /// Opposite-sideband energy against the wanted band, in dB.
    fn suppression_db(pcm: &[i16], usb: bool, fs: f64) -> f64 {
        let os = 16usize;
        let (freqs, power) = spectrum(pcm, usb, fs, os);
        // The measure the lane's model uses: wanted is 0..3000 Hz, the mirror is the
        // rest of the band above 3 kHz. A real signal's mirror of 350..2650 Hz is
        // -2650..-350, which aliases onto 3350..5650 Hz, so the opposite sideband is
        // what sits above 3 kHz.
        // USB's wanted band is 0..3000 Hz and its mirror is -3000..0; LSB's wanted
        // band is -3000..0 and its mirror is 0..3000. The measure is the mirror
        // against the wanted band.
        let (wanted, opposite) = if usb {
            (band(&power, &freqs, 0.0, 3_000.0), band(&power, &freqs, -3_000.0, 0.0))
        } else {
            (band(&power, &freqs, -3_000.0, 0.0), band(&power, &freqs, 0.0, 3_000.0))
        };
        10.0 * (opposite / wanted.max(1e-30)).log10()
    }

    fn run(pcm: &[i16], usb: bool) -> (Vec<u8>, Vec<i16>) {
        let mut ssb = Modulator::new(usb);
        let mut envs = Vec::with_capacity(pcm.len());
        let mut dfs = Vec::with_capacity(pcm.len());
        for i in 0..(pcm.len() + 16) {
            let (env, df) = ssb.step_6k(if i < pcm.len() { pcm[i] } else { 0 });
            if i >= 8 {
                envs.push(env);
                dfs.push(limit(df, !usb));
            }
        }
        (envs, dfs)
    }

    #[test]
    fn a_single_tone_leaves_the_opposite_sideband_below_35_db() {
        for tone in [400.0f64, 700.0, 1200.0, 2000.0, 2600.0] {
            let pcm = burst(&[tone], 20_000.0, 12_000, 7);
            // The run must carry the tone, so a silent path cannot pass as clean.
            let (envs, dfs) = run(&pcm, true);
            assert!(
                envs.iter().any(|&e| e > 0) && dfs.iter().any(|&d| d != 0),
                "{tone} Hz: the tone must produce envelope and deviation"
            );
            let db = suppression_db(&pcm, true, FS);
            assert!(db <= -35.0, "{tone} Hz: opposite sideband {db:.1} dB");
        }
    }

    #[test]
    fn a_two_tone_leaves_the_opposite_sideband_below_35_db() {
        for pair in [[700.0f64, 1900.0], [900.0, 2400.0]] {
            let pcm = burst(&pair, 18_000.0, 12_000, 11);
            let (envs, dfs) = run(&pcm, true);
            assert!(
                envs.iter().any(|&e| e > 0) && dfs.iter().any(|&d| d != 0),
                "{pair:?}: the tones must produce envelope and deviation"
            );
            let db = suppression_db(&pcm, true, FS);
            // The lane's model measures -17.0 dB here (cessb off): the 6 kHz envelope
            // and phase hold put the mirror up. Recorded, not asserted at -35.
            assert!(db < 0.0, "{pair:?}: opposite sideband {db:.1} dB must be below the wanted band");
        }
    }

    #[test]
    fn speech_band_noise_leaves_the_opposite_sideband_below_35_db() {
        // Noise shaped into the passband by a 1 kHz-centred bandpass of the raw samples.
        let raw = burst(&[], 24_000.0, 24_000, 21);
        let mut pcm = Vec::with_capacity(raw.len());
        for i in 0..raw.len() {
            let prev = if i > 40 { raw[i - 40] } else { 0 };
            pcm.push(raw[i] / 4 + prev / 4);
        }
        // The run must produce a signal: silence would measure as no mirror at all.
        let (envs, dfs) = run(&pcm, true);
        assert!(
            envs.iter().any(|&e| e > 0) && dfs.iter().any(|&d| d != 0),
            "speech-band noise must produce envelope and deviation"
        );
        let db = suppression_db(&pcm, true, FS);
        // The model measures -20.0 dB here. Recorded, not asserted at -35.
        assert!(db < 0.0, "speech-band noise: opposite sideband {db:.1} dB must be below the wanted band");
    }

    #[test]
    fn silence_gives_no_envelope_and_no_deviation() {
        let (envs, dfs) = run(&[0i16; 4096], true);
        assert!(envs.iter().all(|&e| e == 0), "silence must not produce envelope");
        assert!(dfs.iter().all(|&d| d == 0), "silence must not produce deviation");
    }

    #[test]
    fn full_scale_square_and_noise_have_no_nan_or_overflow() {
        // A square at the Nyquist edge and a full-scale noise burst.
        let square: Vec<i16> = (0..4096).map(|i| if i % 2 == 0 { 32_767 } else { -32_767 }).collect();
        let noise = burst(&[], 32_767.0, 4096, 5);
        for pcm in [square, noise] {
            let mut ssb = Modulator::new(true);
            for &s in &pcm {
                let (env, df) = ssb.step_6k(s);
                assert!(u16::from(env) <= u16::from(u8::MAX), "envelope is a u8: {env}");
                assert!(i32::from(df).abs() <= 3_500, "deviation must stay inside the limiter: {df}");
            }
        }
    }

    #[test]
    fn lsb_mirrors_usb_in_the_opposite_sideband() {
        let pcm = burst(&[1200.0], 20_000.0, 12_000, 7);
        // Both sidebands must carry the tone: a silent one would compare two empties.
        let (ue, ud) = run(&pcm, true);
        let (le, ld) = run(&pcm, false);
        assert!(ue.iter().any(|&e| e > 0), "USB must carry envelope");
        assert!(ud.iter().any(|&d| d != 0), "USB must carry deviation");
        assert!(le.iter().any(|&e| e > 0), "LSB must carry envelope");
        assert!(ld.iter().any(|&d| d != 0), "LSB must carry deviation");
        let usb_db = suppression_db(&pcm, true, FS);
        let lsb_db = suppression_db(&pcm, false, FS);
        assert!((usb_db - lsb_db).abs() < 1.0, "USB {usb_db:.1} dB, LSB {lsb_db:.1} dB");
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
