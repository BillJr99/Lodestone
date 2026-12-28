//! HF receive anti-clip gain control (card `lode-hiram-source-1223`, item 3).
//!
//! The SI4732's own AGC keeps full sensitivity, but a loud HF signal can clip the audio ADC before
//! the chip's AVC settles. This controller watches the DSP task's clip counter and audio peak and,
//! only while the UI's HF gain is on Auto, trims the chip's RX volume first and adds RF attenuation
//! when clipping persists at the floor. It is pure arithmetic: the firmware feeds numbers and
//! applies what comes back, so the behaviour is host-tested here and needs no radio.
//!
//! The scale is the chip's: `AM_AGC_OVERRIDE` 0..=37 with 0 the most gain, `RX_VOLUME` 0..=63.

/// `AM_AGC_OVERRIDE`'s maximum: the most RF attenuation the chip takes.
pub const ATTEN_MAX: u8 = 37;
/// The receiver's resting `RX_VOLUME` (the firmware's `SI_VOLUME`).
pub const VOL_NOMINAL: u8 = 56;
/// The leveler's floor. At the floor a clip means the RF path is overloaded, so attenuation takes
/// over instead of making the audio quieter still.
pub const VOL_MIN: u8 = 44;

/// What the chip needs written back when the leveler restarts, after a tune or a gain change.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Reset {
    /// The trimmed `RX_VOLUME` must be written back to [`VOL_NOMINAL`].
    pub volume: bool,
    /// Attenuation was held, so the chip's AGC setting must be applied again.
    pub atten: bool,
}

/// Samples at the rail in one poll that drop the volume fast.
const CLIP_FAST: u32 = 8;
/// Any clipping at all trims a little.
const CLIP_SLOW: u32 = 1;
/// An after-decimation peak this high means the output stage is hot even without counted rails.
const PEAK_HIGH: u32 = 26_500;
/// A peak this low lets the volume recover.
const PEAK_LOW: u32 = 15_000;
/// dBuV at the chip where the front end is strong enough to attenuate.
const RSSI_STRONG: u8 = 62;
/// dBuV where attenuation holds its ground.
const RSSI_HOLD: u8 = 56;
/// dBuV below which attenuation recovers.
const RSSI_LOW: u8 = 54;
/// How long a trim is held before recovery starts.
const HANG_MS: u16 = 750;
/// Recovery cadence for the volume, ms per step.
const RECOVER_MS: u16 = 250;
/// Recovery cadence for the attenuation, ms per step.
const ATTEN_RECOVER_MS: u16 = 120;

/// The HF leveler's state. One lives in the Radio task while HF mode is on Auto.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RxAgc {
    atten: u8,
    vol: u8,
    vol_wait_ms: u16,
    vol_recover_ms: u16,
    atten_wait_ms: u16,
    atten_recover_ms: u16,
    last_clips: u32,
    seeded: bool,
}

impl Default for RxAgc {
    fn default() -> Self {
        Self::new()
    }
}

impl RxAgc {
    pub fn new() -> Self {
        Self {
            atten: 0,
            vol: VOL_NOMINAL,
            vol_wait_ms: 0,
            vol_recover_ms: 0,
            atten_wait_ms: 0,
            atten_recover_ms: 0,
            last_clips: 0,
            seeded: false,
        }
    }

    /// The current RF attenuation index, 0 (none) to [`ATTEN_MAX`].
    pub const fn atten(&self) -> u8 {
        self.atten
    }

    /// The current RX volume, [`VOL_MIN`] to [`VOL_NOMINAL`].
    pub const fn vol(&self) -> u8 {
        self.vol
    }

    /// Restart after the HF gain options change (Lodestone item 3, fix round 1): the trimmed volume
    /// and held attenuation belong to the old gain setting, so the run starts over. Returns whether
    /// the chip's `RX_VOLUME` must be written back to [`VOL_NOMINAL`].
    pub fn reset_for_gain_change(&mut self) -> bool {
        let trimmed = self.vol != VOL_NOMINAL;
        *self = Self::new();
        trimmed
    }

    /// Restart the run after a tune or a gain change (Lodestone item 3, fix round 2): the trimmed volume
    /// and held attenuation belong to the old run, so it starts over. Returns what the chip needs put
    /// back, so the firmware can restore `RX_VOLUME` and the AGC setting in one place.
    pub fn restart_run(&mut self) -> Reset {
        // RED STUB: the fix reports the trimmed volume and the held attenuation.
        Reset::default()
    }

    /// Advance by `dt_ms` with the DSP task's cumulative clip count, the last audio peak
    /// (`0..=32767`) and the SI4732's RSSI byte (dBuV at the chip).
    ///
    /// Returns `(rf, vol)`: `rf` is `None` (no write), `Some(None)` (put the chip's AGC back on,
    /// attenuation 0) or `Some(Some(index))`; `vol` is `None` or the new `RX_VOLUME`. Only a change
    /// is returned, so a steady signal costs no I2C.
    pub fn step(
        &mut self,
        dt_ms: u16,
        total_clips: u32,
        peak: u32,
        rssi_dbuv: u8,
    ) -> (Option<Option<u8>>, Option<u8>) {
        if !self.seeded {
            self.last_clips = total_clips;
            self.seeded = true;
        }
        let d = total_clips.saturating_sub(self.last_clips);
        self.last_clips = total_clips;

        // 1. The audio leveler: trim first, floor, then recover one step at a time.
        let prev_vol = self.vol;
        let mut next_vol = prev_vol;
        let mut attacked = false;
        if d >= CLIP_FAST {
            next_vol = next_vol.saturating_sub(3).max(VOL_MIN);
            attacked = true;
        } else if d >= CLIP_SLOW || peak >= PEAK_HIGH {
            next_vol = next_vol.saturating_sub(1).max(VOL_MIN);
            attacked = true;
        }
        if attacked {
            self.vol_wait_ms = HANG_MS;
            self.vol_recover_ms = 0;
        } else if next_vol < VOL_NOMINAL {
            if self.vol_wait_ms > 0 {
                self.vol_wait_ms = self.vol_wait_ms.saturating_sub(dt_ms);
            } else if peak <= PEAK_LOW {
                self.vol_recover_ms = self.vol_recover_ms.saturating_add(dt_ms);
                let steps = (self.vol_recover_ms / RECOVER_MS) as u8;
                if steps > 0 {
                    self.vol_recover_ms %= RECOVER_MS;
                    next_vol = next_vol.saturating_add(steps).min(VOL_NOMINAL);
                }
            } else {
                self.vol_recover_ms = 0; // hot but not clipping: hold
            }
        }
        self.vol = next_vol;
        let vol_upd = (next_vol != prev_vol).then_some(next_vol);

        // 2. RF attenuation: a strong front end, or clipping that survives the volume floor.
        let prev_atten = self.atten;
        if rssi_dbuv >= RSSI_STRONG {
            let target = (((rssi_dbuv.saturating_sub(58)) as u16 * 3) / 2).min(ATTEN_MAX as u16) as u8;
            if target > self.atten {
                self.atten = target;
            }
            self.atten_wait_ms = HANG_MS;
            self.atten_recover_ms = 0;
        } else if self.vol == VOL_MIN && d >= CLIP_FAST {
            self.atten = self.atten.saturating_add(4).min(ATTEN_MAX);
            self.atten_wait_ms = HANG_MS;
            self.atten_recover_ms = 0;
        } else if self.atten > 0 {
            if rssi_dbuv >= RSSI_HOLD {
                self.atten_wait_ms = self.atten_wait_ms.max(HANG_MS / 2);
                self.atten_recover_ms = 0;
            } else if self.atten_wait_ms > 0 {
                self.atten_wait_ms = self.atten_wait_ms.saturating_sub(dt_ms);
            } else if rssi_dbuv < RSSI_LOW {
                self.atten_recover_ms = self.atten_recover_ms.saturating_add(dt_ms);
                let steps = (self.atten_recover_ms / ATTEN_RECOVER_MS) as u8;
                if steps > 0 {
                    self.atten_recover_ms %= ATTEN_RECOVER_MS;
                    self.atten = self.atten.saturating_sub(steps);
                }
            }
        }
        let rf_upd = if self.atten != prev_atten {
            Some(if self.atten == 0 { None } else { Some(self.atten) })
        } else {
            None
        };
        (rf_upd, vol_upd)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn quiet(agc: &mut RxAgc, clips: u32) {
        let (rf, vol) = agc.step(250, clips, 4_000, 30);
        assert_eq!((rf, vol), (None, None), "a quiet band must not write the chip");
    }

    /// A controller whose clip counter is already seeded at zero, as the firmware's first poll does.
    fn primed() -> RxAgc {
        let mut agc = RxAgc::new();
        quiet(&mut agc, 0);
        agc
    }

    #[test]
    fn a_quiet_band_changes_nothing() {
        let mut agc = RxAgc::new();
        quiet(&mut agc, 0);
        assert_eq!(agc.atten(), 0);
        assert_eq!(agc.vol(), VOL_NOMINAL);
    }

    #[test]
    fn one_clip_trims_the_volume_once() {
        let mut agc = primed();
        let (rf, vol) = agc.step(250, 1, 4_000, 30);
        assert_eq!(rf, None);
        assert_eq!(vol, Some(VOL_NOMINAL - 1));
        assert_eq!(agc.vol(), VOL_NOMINAL - 1);
    }

    #[test]
    fn heavy_clipping_drops_the_volume_faster_and_floors_it() {
        let mut agc = primed();
        let mut clips = 0;
        for _ in 0..20 {
            clips += CLIP_FAST;
            let (_, vol) = agc.step(250, clips, 4_000, 30);
            assert!(vol.is_some() || agc.vol() == VOL_MIN);
        }
        assert_eq!(agc.vol(), VOL_MIN, "the leveler floors instead of going quiet");
    }

    #[test]
    fn a_hot_peak_trims_even_without_a_counted_rail() {
        let mut agc = primed();
        let (_, vol) = agc.step(250, 0, PEAK_HIGH, 30);
        assert_eq!(vol, Some(VOL_NOMINAL - 1));
    }

    #[test]
    fn a_strong_signal_adds_attenuation() {
        let mut agc = primed();
        let (rf, _) = agc.step(250, 0, 4_000, RSSI_STRONG);
        assert_eq!(rf, Some(Some(6)), "62 dBuV maps to (62-58)*3/2 = 6 dB");
    }

    #[test]
    fn attenuation_is_clamped_at_the_chip_maximum() {
        let mut agc = primed();
        let (rf, _) = agc.step(250, 0, 4_000, 200);
        assert_eq!(rf, Some(Some(ATTEN_MAX)));
    }

    #[test]
    fn clipping_at_the_floor_adds_attenuation() {
        let mut agc = primed();
        let mut clips = 0;
        loop {
            clips += CLIP_FAST;
            agc.step(250, clips, 4_000, 30);
            if agc.vol() == VOL_MIN {
                break;
            }
        }
        let before = agc.atten();
        let (rf, _) = agc.step(250, clips + CLIP_FAST, 4_000, 30);
        assert_eq!(rf, Some(Some(before + 4)));
    }

    #[test]
    fn quiet_afterwards_recovers_both() {
        let mut agc = primed();
        let mut clips = 0;
        for _ in 0..20 {
            clips += CLIP_FAST;
            agc.step(250, clips, 4_000, RSSI_STRONG);
        }
        assert!(agc.vol() == VOL_MIN && agc.atten() > 0);
        // Quiet conditions now drive the slow recovery, so writes are expected until both settle.
        for _ in 0..200 {
            agc.step(250, clips, 4_000, 30);
        }
        assert_eq!(agc.vol(), VOL_NOMINAL, "volume returns to nominal");
        assert_eq!(agc.atten(), 0, "attenuation returns to none");
        assert_eq!(agc.step(250, clips, 4_000, 30), (None, None));
    }

    #[test]
    fn the_first_step_only_seeds_the_clip_counter() {
        let mut agc = RxAgc::new();
        // A clip count that was already rising before HF mode opened must not look like a new clip.
        let (rf, vol) = agc.step(250, 500, 4_000, 30);
        assert_eq!((rf, vol), (None, None));
    }

    #[test]
    fn a_gain_change_restores_a_trimmed_volume() {
        let mut agc = primed();
        let (_, vol) = agc.step(250, CLIP_FAST, 4_000, 30);
        assert_eq!(vol, Some(VOL_NOMINAL - 3));
        let r = agc.restart_run();
        assert!(r.volume, "the chip's trimmed RX_VOLUME must be written back");
        assert!(!r.atten, "no attenuation was held");
        assert_eq!(agc.vol(), VOL_NOMINAL);
    }

    #[test]
    fn a_gain_change_drops_the_held_attenuation() {
        let mut agc = primed();
        let (rf, _) = agc.step(250, 0, 4_000, RSSI_STRONG);
        assert_eq!(rf, Some(Some(6)));
        let r = agc.restart_run();
        assert!(r.atten, "the chip's held attenuation must be cleared");
        assert!(!r.volume, "a nominal volume needs no write");
        assert_eq!(agc.atten(), 0);
        let mut stale_writes = 0;
        for _ in 0..4 {
            if agc.step(250, 0, 4_000, 30).0.is_some() {
                stale_writes += 1;
            }
        }
        assert_eq!(stale_writes, 0, "a fresh run must not write a stale attenuation");
    }

    #[test]
    fn a_restart_reports_both_a_trimmed_volume_and_held_attenuation() {
        let mut agc = primed();
        // One loud, clipped poll trims the volume and raises the attenuation together.
        agc.step(250, CLIP_FAST, 4_000, RSSI_STRONG);
        let r = agc.restart_run();
        assert!(r.volume && r.atten, "both restores are needed after a tune or gain change");
        assert_eq!(agc.vol(), VOL_NOMINAL);
        assert_eq!(agc.atten(), 0);
    }
}
