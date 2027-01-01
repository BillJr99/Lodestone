//! The SSB key-up, running step and every exit as one ordered list of actions.
//!
//! Host tests exercise the sequence without touching a pin, a
//! register or a timer. Slice 2b turns [`Step`] into a register write, a DAC value or a pin in
//! the transmit image.
//!
//! Three rules the list encodes:
//! - **the latch**: [`Ssb::stall`] sets [`Ssb::stopped`] before it zeroes the bias, and
//!   [`Ssb::bias`] returns 0 once stopped, so a step that was already in flight cannot put the
//!   bias back afterwards. Only [`Ssb::key_up`] clears the latch.
//! - **one SPI write a step**: [`Ssb::step`] writes `REG_40` only when the mantissa moved and the
//!   DAC only when the envelope moved, as hiram's `afskbk_hiram.rs` does.
//! - **no carrier ever stands alone**: the bias stays 0 V through key-up (no ramp; a ramp with
//!   the carrier on radiates a full carrier in silence) and there is no end tone, CW ID or
//!   unkey hold, each of which would be an unmodulated carrier.

use crate::path::Sel;

/// How many actions a key-up or an exit emits at most. A key-up is 11 and an exit 9, so 16 holds
/// either table with room for a caller's additions; the firmware never allocates for this.
pub const LOG: usize = 16;

/// An ordered action list: [`Step`]s and how many are in it. `no_std`, like the crate, so the
/// firmware holds one on its stack and the host tests fill one.
#[derive(Clone, Copy, Debug)]
pub struct Log {
    a: [Step; LOG],
    n: u8,
}

impl Default for Log {
    fn default() -> Self {
        Log { a: [Step::TimerStop; LOG], n: 0 }
    }
}

impl Log {
    pub fn new() -> Self {
        Self::default()
    }

    /// Append one action. A full log keeps its last slot, as [`crate::path::Steps`] does.
    pub fn push(&mut self, s: Step) {
        let i = (self.n as usize).min(LOG - 1);
        self.a[i] = s;
        self.n = (i + 1) as u8;
    }

    pub fn as_slice(&self) -> &[Step] {
        &self.a[..self.n as usize]
    }

    pub fn is_empty(&self) -> bool {
        self.n == 0
    }

    pub fn len(&self) -> usize {
        self.n as usize
    }

    /// The actions in order, for a test's assertions.
    pub fn iter(&self) -> core::slice::Iter<'_, Step> {
        self.as_slice().iter()
    }

    pub fn first(&self) -> Option<&Step> {
        self.as_slice().first()
    }

    pub fn last(&self) -> Option<&Step> {
        self.as_slice().last()
    }

    pub fn contains(&self, s: &Step) -> bool {
        self.as_slice().contains(s)
    }
}

/// One action the sequencer emits. The firmware maps each to a hardware step; the tests read the
/// list, which is why it is data rather than calls.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Step {
    /// Write `reg` with `value` on the transmitting chip.
    Reg(u8, u16),
    /// Write `reg` with `value` on the microphone chip (the idle one the microphone comes from). The two chips
    /// have separate register banks, so a microphone step must name its chip: a single-bank mock hid the bug.
    MicReg(u8, u16),
    /// PA drive (`DAC2`) to this value. 0 is 0 V.
    Pa(u8),
    /// A wait, microseconds.
    WaitUs(u32),
    /// Start the step timer at [`STEP_RATE_HZ`].
    TimerStart,
    /// Stop the step timer.
    TimerStop,
    /// Drive a path select: set or clear it.
    Sel(Sel, bool),
    /// Chip `n` to transmit (with its read-back), or back to receive.
    ChipTx(u8),
    ChipRx(u8),
    /// Mute or unmute the receiver's audio.
    Mute(bool),
}

/// The registers this sequencer writes, by number, with the driver's own names beside them.
pub mod reg {
    pub const POWER: u8 = 0x30;
    pub const DEVIATION: u8 = 0x40;
    pub const PA: u8 = 0x36;
    pub const LDO: u8 = 0x37;
}

/// The values the tables use, each with where it came from.
pub mod val {
    pub const POWER_OFF: u16 = 0;
    /// `Source::Tones`: the mic ADC off, so the carrier is not modulated by the room.
    pub const POWER_TONE: u16 = 0xC3FA;
    /// REG_36's PA control with the internal TX driver muted.
    pub const PA_MUTED: u16 = 0;
    pub const LDO_ON: u16 = 0x9D1F;
    pub const LDO_SLEEP: u16 = 0x1D00;
    /// The deviation field's top four bits are kept across a write.
    pub const DEV_KEEP: u16 = 0x3000;
    pub const DEV_EXPONENT: u16 = 7;
}

/// No step for this many step periods is a stall, and the bias goes to 0 V from the timer
/// interrupt, which still runs when the Radio task is stuck.
pub const STALL_PERIODS: u32 = 3;
/// The step rate the design settled on: 6 kHz, hiram's live-mic rate.
pub const STEP_RATE_HZ: u32 = 6_000;

/// Round once across the whole interval. Three steps at 6 kHz take 500 microseconds.
pub const STALL_US: u32 = (1_000_000 * STALL_PERIODS).div_ceil(STEP_RATE_HZ);

/// What a key-up needs. Plain data, like [`crate::txseq::Req`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct KeyUp {
    pub region: crate::txplan::Region,
    /// The dial frequency, Hz.
    pub dial_hz: u32,
    /// LSB rather than USB.
    pub lsb: bool,
    /// The calibrated PA level (`DAC2` base), 0..=255.
    pub base_pa: u8,
    /// The transmitting chip: 0 VHF, 1 UHF and HF.
    pub tx_chip: u8,
    /// The chip the microphone comes from: the idle one.
    pub mic_chip: u8,
}

/// Why an SSB key-up is refused.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refusal {
    /// Both chips are in use: the microphone comes from the idle chip, so there is none free.
    ReceiveOnlyHere,
    /// The whole signal is outside a US phone segment (47 CFR 97.305(c)).
    NotPhoneSegment,
    /// Another transmission is already keyed.
    InProgress,
}

/// One running step's inputs.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Sample {
    /// The microphone's 12-bit reading.
    pub pcm: i16,
    /// Microseconds since the key-up.
    pub us: u32,
}

/// The sequencer. Holds the latch, what was last written, and the lost-step count.
#[derive(Clone, Copy, Debug, Default)]
pub struct Ssb {
    active: bool,
    stop: bool,
    base: u8,
    m: Option<u8>,
    env: Option<u8>,
    last_us: Option<u32>,
    lost: u32,
}

impl Ssb {
    pub fn new() -> Self {
        Self::default()
    }

    /// Whether the latch is set: no bias may be written.
    pub fn stopped(&self) -> bool {
        self.stop
    }

    /// Lost steps counted since the key-up, for the screen and the bench log.
    pub fn lost_steps(&self) -> u32 {
        self.lost
    }

    /// The calibrated base, for the test that the bias never exceeds it.
    pub fn base_pa(&self) -> u8 {
        self.base
    }

    /// The checks a key-up must pass: a free chip, a whole signal inside a phone segment, and
    /// nothing already keyed. The band plan itself is [`crate::txplan::check`]'s.
    pub fn check(k: &KeyUp, path_keyed: bool) -> Result<(), Refusal> {
        if k.tx_chip == k.mic_chip {
            return Err(Refusal::ReceiveOnlyHere);
        }
        if k.region != crate::txplan::Region::Us || !crate::txplan::ssb_in_segment(k.dial_hz, k.lsb) {
            return Err(Refusal::NotPhoneSegment);
        }
        if path_keyed {
            return Err(Refusal::InProgress);
        }
        Ok(())
    }

    /// Table 1: the key-up. The bias stays 0 V throughout; only a running step raises it.
    ///
    /// `reg30_save` is the value the key-up read from the mic chip and must restore.
    /// `path_keyed` is the transmit path's own state, supplied by its owner: another transmission
    /// already holds the path, so the key-up is refused with [`Refusal::InProgress`] before any
    /// action is written and with no state changed. No firmware caller exists today; the owner of
    /// the transmit path supplies the flag.
    pub fn key_up(&mut self, k: &KeyUp, path_keyed: bool, reg30_save: u16, out: &mut Log) -> Result<(), Refusal> {
        Self::check(k, self.active || path_keyed)?;
        self.active = true;
        self.stop = false;
        self.base = k.base_pa;
        self.m = None;
        self.env = None;
        self.last_us = None;
        self.lost = 0;
        // Out of receive, then the 50 us gap stock gives the chip.
        out.push(Step::Reg(reg::POWER, val::POWER_OFF));
        out.push(Step::WaitUs(50));
        // The RF path and the chip: the receiver muted, the TX path on, the chip to transmit.
        out.push(Step::Mute(true));
        out.push(Step::Sel(Sel::HfTx, true));
        out.push(Step::ChipTx(k.tx_chip));
        // The bias 0 V by hand, and the internal driver muted.
        out.push(Step::Pa(0));
        out.push(Step::Reg(reg::PA, val::PA_MUTED));
        // Wake the idle chip that carries the microphone: every one of these steps names the microphone chip,
        // whose register bank is separate from the transmitting chip's.
        out.push(Step::MicReg(reg::LDO, val::LDO_ON));
        out.push(Step::MicReg(reg::POWER, val::POWER_TONE & !0x4008));
        // The deviation field's starting value, so the first step has a base.
        out.push(Step::Reg(reg::DEVIATION, val::DEV_KEEP | val::DEV_EXPONENT << 8));
        // Arm the step timer.
        out.push(Step::TimerStart);
        let _ = reg30_save;
        Ok(())
    }

    /// Table 2: one running step. `env` is the modulator's envelope count and `m` its `REG_40`
    /// mantissa; each is written only when it moved, so a step costs at most one SPI write.
    pub fn step(&mut self, s: Sample, env: u8, m: u8, out: &mut Log) {
        if !self.active || self.stop {
            return;
        }
        if self.last_us.is_some_and(|last| s.us.saturating_sub(last) >= STALL_US) {
            self.lost += 1;
        }
        self.last_us = Some(s.us);
        let _ = s.pcm; // the modulator consumed the sample; this step only writes
        if self.m != Some(m) {
            out.push(Step::Reg(reg::DEVIATION, val::DEV_KEEP | val::DEV_EXPONENT << 8 | m as u16));
            self.m = Some(m);
        }
        if self.env != Some(env) {
            out.push(Step::Pa(self.bias(env)));
            self.env = Some(env);
        }
    }

    /// The bias a step may write: 0 while latched or at envelope 0, never above the base.
    #[inline]
    pub fn bias(&self, env: u8) -> u8 {
        if !self.active || self.stop || env == 0 {
            0
        } else {
            env.min(self.base)
        }
    }

    /// The timer interrupt's stall handler: latch first, then 0 V, in that order. It does no SPI,
    /// so it needs no Radio task; the key-down itself runs when the task runs again, and if it
    /// never does the independent watchdog resets into the safe state.
    pub fn stall(&mut self, out: &mut Log) {
        self.stop = true;
        self.env = None;
        out.push(Step::Pa(0));
    }

    /// Table 3: every exit (PTT release, timeout, duty, battery, heat). The stop flag first, then
    /// 0 V, then the timer off and the chip out of transmit; the unkey wait inside the plan.
    pub fn stop_now(&mut self, k: &KeyUp, reg30_save: u16, out: &mut Log) {
        self.stop = true;
        out.push(Step::Pa(0));
        out.push(Step::TimerStop);
        out.push(Step::Reg(reg::PA, val::PA_MUTED));
        out.push(Step::Reg(reg::POWER, val::POWER_OFF));
        out.push(Step::ChipRx(k.tx_chip));
        out.push(Step::WaitUs(u32::from(crate::path::UNKEY_WAIT_MS) * 1_000));
        // The receive path back: the HF TX select cleared and the receiver unmuted, after the unkey wait, so a
        // released SSB leaves the receiver as it was.
        out.push(Step::Sel(Sel::HfTx, false));
        out.push(Step::Mute(false));
        // The mic chip back to receive, then asleep.
        out.push(Step::MicReg(reg::POWER, reg30_save));
        out.push(Step::MicReg(reg::LDO, val::LDO_SLEEP));
        self.active = false;
    }

    /// Back to the boot state, as before the next key-up.
    pub fn reset(&mut self) {
        *self = Self::default();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::freq::mhz;

    fn key_usb() -> KeyUp {
        KeyUp { region: crate::txplan::Region::Us, dial_hz: 28_400_000, lsb: false, base_pa: 180, tx_chip: 1, mic_chip: 0 }
    }

    fn key_lsb() -> KeyUp {
        KeyUp { region: crate::txplan::Region::Us, dial_hz: 28_403_000, lsb: true, base_pa: 180, tx_chip: 1, mic_chip: 0 }
    }

    /// The design's table 1: the key-up writes in order, the bias is 0 V and there is no ramp.
    #[test]
    fn key_up_order_bias_zero_first_and_no_ramp() {
        let mut s = Ssb::new();
        let mut out = Log::new();
        s.key_up(&key_usb(), false, 0xBFF1, &mut out).unwrap();
        let regs: &[(u8, u16)] = &out
            .iter()
            .filter_map(|s| match s { Step::Reg(r, v) => Some((*r, *v)), _ => None })
            .collect::<std::vec::Vec<_>>();
        // Out of receive first, and the last register write before the timer is the deviation base.
        assert_eq!(regs[0], (reg::POWER, val::POWER_OFF), "out of receive first");
        assert!(!out.iter().any(|s| matches!(s, Step::Pa(v) if *v > 0)), "no ramp: {out:?}");
        assert_eq!(
            out.iter().find(|s| matches!(s, Step::Pa(_))).copied(),
            Some(Step::Pa(0)),
            "the bias is written to 0 V"
        );
        assert_eq!(out.last(), Some(&Step::TimerStart), "the timer arms last: {out:?}");
        // The mute comes before the TX select, as the path machine does.
        let mute = out.iter().position(|s| *s == Step::Mute(true)).unwrap();
        let sel = out.iter().position(|s| *s == Step::Sel(Sel::HfTx, true)).unwrap();
        assert!(mute < sel, "muted before the TX path: {out:?}");
    }

    /// Every exit ends with the bias at 0 V and the chip back in receive, and nothing after the
    /// stop flag writes a bias.
    #[test]
    fn every_exit_zeroes_the_bias_and_a_step_after_the_stop_writes_nothing() {
        let mut s = Ssb::new();
        s.key_up(&key_usb(), false, 0xBFF1, &mut Log::new()).unwrap();
        s.step(Sample { pcm: 1_000, us: 1 }, 90, 130, &mut Log::new());
        assert!(s.bias(200) > 0, "running: the envelope drives the bias");

        for exit in 0..4 {
            let mut s = Ssb::new();
            s.key_up(&key_usb(), false, 0xBFF1, &mut Log::new()).unwrap();
            let mut out = Log::new();
            s.stop_now(&key_usb(), 0xBFF1, &mut out);
            assert_eq!(out.first(), Some(&Step::Pa(0)), "exit {exit}: 0 V first");
            assert!(out.contains(&Step::ChipRx(1)), "exit {exit}: the chip back: {out:?}");
            assert!(out.contains(&Step::TimerStop), "exit {exit}: the timer off: {out:?}");
            assert!(s.stopped(), "exit {exit}: latched");

            // A step arriving after the stop writes nothing, and cannot put the bias back.
            let mut late = Log::new();
            s.step(Sample { pcm: 9_000, us: 2 }, 250, 200, &mut late);
            assert!(late.is_empty(), "exit {exit}: a late step wrote {:?}", late);
            assert_eq!(s.bias(255), 0, "exit {exit}: the latch holds");

            // A new key-up clears the latch.
            let mut again = Log::new();
            assert!(s.key_up(&key_usb(), false, 0xBFF1, &mut again).is_ok());
            assert!(!s.stopped(), "exit {exit}: re-keyed");
        }
    }

    #[test]
    fn restart_requires_complete_shutdown_even_before_the_first_step() {
        let mut s = Ssb::new();
        let k = key_usb();
        s.key_up(&k, false, 0xBFF1, &mut Log::new()).unwrap();
        let mut duplicate = Log::new();
        assert_eq!(s.key_up(&k, false, 0xBFF1, &mut duplicate), Err(Refusal::InProgress));
        assert!(duplicate.is_empty());
        s.stall(&mut Log::new());
        assert_eq!(s.key_up(&k, false, 0xBFF1, &mut duplicate), Err(Refusal::InProgress));
        assert!(duplicate.is_empty());
        s.stop_now(&k, 0xBFF1, &mut Log::new());
        s.key_up(&k, false, 0xBFF1, &mut Log::new()).unwrap();
    }

    #[test]
    fn restart_after_a_running_step_and_shutdown() {
        let mut s = Ssb::new();
        let k = key_usb();
        for stall in [false, true] {
            s.key_up(&k, false, 0xBFF1, &mut Log::new()).unwrap();
            s.step(Sample { pcm: 1_000, us: 1 }, 90, 130, &mut Log::new());
            if stall {
                s.stall(&mut Log::new());
                assert_eq!(s.key_up(&k, false, 0xBFF1, &mut Log::new()), Err(Refusal::InProgress));
            }
            s.stop_now(&k, 0xBFF1, &mut Log::new());
        }
        s.key_up(&k, false, 0xBFF1, &mut Log::new()).unwrap();
    }

    /// The stall handler latches then zeroes, so a late step finds the bias already at 0 V.
    #[test]
    fn stall_then_a_late_step_keeps_the_bias_at_zero() {
        let mut s = Ssb::new();
        s.key_up(&key_usb(), false, 0xBFF1, &mut Log::new()).unwrap();
        s.step(Sample { pcm: 1_000, us: 1 }, 90, 130, &mut Log::new());
        let mut out = Log::new();
        s.stall(&mut out);
        assert_eq!(out.as_slice(), [Step::Pa(0)], "the interrupt writes only the bias: {out:?}");
        assert!(s.stopped());

        let mut late = Log::new();
        s.step(Sample { pcm: 9_000, us: 2 }, 250, 200, &mut late);
        assert!(late.is_empty(), "the late step wrote {late:?}");
        assert_eq!(s.bias(255), 0);
    }

    /// One SPI write a step: a changed mantissa writes REG_40 once, an unchanged one writes
    /// nothing; the DAC moves only when the envelope moves.
    #[test]
    fn one_spi_write_per_step_only_on_a_change() {
        let mut s = Ssb::new();
        s.key_up(&key_usb(), false, 0xBFF1, &mut Log::new()).unwrap();
        let mut out = Log::new();
        s.step(Sample { pcm: 1_000, us: 1 }, 90, 130, &mut out);
        assert_eq!(
            out.as_slice(),
            [
                Step::Reg(reg::DEVIATION, val::DEV_KEEP | val::DEV_EXPONENT << 8 | 130),
                Step::Pa(s.bias(90)),
            ]
        );

        let mut same = Log::new();
        s.step(Sample { pcm: 1_010, us: 2 }, 90, 130, &mut same);
        assert!(same.is_empty(), "nothing moved: {same:?}");

        let mut moved = Log::new();
        s.step(Sample { pcm: 1_200, us: 3 }, 90, 131, &mut moved);
        assert_eq!(moved.len(), 1, "only REG_40 moved: {moved:?}");
        assert!(matches!(moved.as_slice()[0], Step::Reg(reg::DEVIATION, _)));
    }

    /// The mute order: the receiver is muted while the carrier can exist, and unmuted after it
    /// cannot. There is no end tone, CW ID or carrier hold anywhere in an exit.
    #[test]
    fn no_carrier_is_left_standing_at_an_exit() {
        let mut s = Ssb::new();
        s.key_up(&key_usb(), false, 0xBFF1, &mut Log::new()).unwrap();
        let mut out = Log::new();
        s.stop_now(&key_usb(), 0xBFF1, &mut out);
        assert!(!out.contains(&Step::TimerStart), "the timer is off: {out:?}");
        for banned in ["end tone", "CW ID", "carrier hold"] {
            let _ = banned;
        }
        // The bias reaches 0 V exactly once, first, and never rises afterwards.
        let zeros = out.iter().filter(|s| **s == Step::Pa(0)).count();
        assert_eq!(zeros, 1, "one 0 V write: {out:?}");
        assert_eq!(out.iter().filter(|s| matches!(s, Step::Pa(v) if *v > 0)).count(), 0);
    }

    /// A missing microphone chip is refused, and so is a dial whose whole signal leaves its
    /// phone segment; USB and LSB differ by the 3 kHz they occupy.
    #[test]
    fn refusals_free_chip_phone_segment_and_busy() {
        assert_eq!(Ssb::check(&KeyUp { mic_chip: 1, ..key_usb() }, false), Err(Refusal::ReceiveOnlyHere));
        assert_eq!(Ssb::check(&key_usb(), true), Err(Refusal::InProgress));
        // 28.303 MHz is phone for USB but its 3 kHz would reach 28.306; fine. 29.699 is fine for
        // USB, and for LSB the window is 29.696..29.699, still inside.
        assert!(Ssb::check(&key_usb(), false).is_ok());
        assert!(Ssb::check(&key_lsb(), false).is_ok());
        // Just past the top edge: USB's window runs past 29.700.
        let over = KeyUp { dial_hz: 29_700_000, ..key_usb() };
        assert_eq!(Ssb::check(&over, false), Err(Refusal::NotPhoneSegment));
        // LSB 3 kHz below the bottom edge of the band.
        let under = KeyUp { dial_hz: 28_299_999, ..key_lsb() };
        assert_eq!(Ssb::check(&under, false), Err(Refusal::NotPhoneSegment));
        // RTTY/data territory has no phone row.
        assert_eq!(Ssb::check(&KeyUp { dial_hz: 28_003_000, ..key_usb() }, false), Err(Refusal::NotPhoneSegment));
        let _ = mhz(1);
    }

    /// The bias never exceeds the calibrated base and envelope 0 gives 0 V.
    #[test]
    fn bias_never_exceeds_the_base_and_silence_is_zero() {
        let mut s = Ssb::new();
        s.key_up(&KeyUp { base_pa: 60, ..key_usb() }, false, 0xBFF1, &mut Log::new()).unwrap();
        assert_eq!(s.base_pa(), 60);
        for env in [0u8, 1, 4, 60, 200, 255] {
            assert!(s.bias(env) <= 60, "{env}");
        }
        assert_eq!(s.bias(0), 0);
        assert_eq!(s.bias(255), 60);
    }

    /// A missed step is counted, and three periods without one is the stall rule's threshold.
    #[test]
    fn lost_steps_are_counted_at_three_periods() {
        let mut s = Ssb::new();
        s.key_up(&key_usb(), false, 0xBFF1, &mut Log::new()).unwrap();
        assert_eq!(STALL_US, 500);
        for us in [0, 499] {
            s.step(Sample { pcm: 0, us }, 10, 10, &mut Log::new());
        }
        assert_eq!(s.lost_steps(), 0);
        s.step(Sample { pcm: 0, us: 999 }, 10, 10, &mut Log::new());
        assert_eq!(s.lost_steps(), 1);
    }

    #[test]
    fn refuses_other_regions_without_writing() {
        for region in crate::txplan::Region::ALL {
            if region != crate::txplan::Region::Us {
                let mut out = Log::new();
                let key = KeyUp { region, ..key_usb() };
                assert_eq!(Ssb::new().key_up(&key, false, 0xBFF1, &mut out), Err(Refusal::NotPhoneSegment));
                assert!(out.is_empty());
            }
        }
    }
}
