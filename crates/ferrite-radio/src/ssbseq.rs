//! SSB transmit sequencer: the firmware caller for [`ferrite_core::ssbtx::Ssb`].
//!
//! [`ferrite_core::ssbtx`] is a pure action list (the key-up, the running step and the exit tables). This is the
//! half that carries those actions out on the radio, as the host executor (`ssbexec`, `cfg(test)`) does on the
//! recording mock. One owner of the transmit path, a key-up clock, a time limit, a stall latch and a clean exit.
//!
//! Every action is a [`ferrite_core::ssbtx::Step`], so [`run`] carries it to the pins and the bus; nothing here
//! touches hardware. The Radio task drives it from the microphone's 6 kHz step and stops it on a PTT release, a
//! link loss, a PIN, a stall or the time limit.

use ferrite_core::ssbtx::{KeyUp, Log, Refusal, Sample, Ssb, Step};
use crate::{Hw, Pin};

#[cfg(test)]
extern crate std;

/// The time limit a key-up runs before the sequencer keys down (the design's 180 s voice timeout).
pub const LIMIT_US: u32 = 180 * 1_000_000;

/// Whether a local PTT on a slot may take the normal transmit path while an SSB run is active.
/// The run owns the transmit path; a slot whose `ssb_mode` is 0 is not the SSB slot, so the PTT
/// is refused with `InProgress` before the normal path is touched.
pub fn ptt_refused(ssb_active: bool, ssb_mode: u8) -> bool {
    ssb_active && ssb_mode == 0
}

/// A fault carrying out one SSB action.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Fault {
    /// A register write's read-back did not match what was written.
    Spi(u8),
    /// The chip's key read-back failed.
    ChipKey(u8),
}

/// How [`run`] carries a list out. A key-up (and a running step, which also writes the amplifier) stops at the
/// first fault, so a fault never reaches the amplifier step; an exit is the unkey path and never stops at a failed
/// write: it retries the write, goes on, and finishes with the hardware PA line off.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mode {
    /// A key-up or a running step: stop at the first failed register write or chip key.
    KeyUp,
    /// An exit (the unkey path): retry a failed register write up to five times, run the whole list, then the PA
    /// line off.
    Exit,
}

/// Carry out one SSB action on the radio ([`Hw`]). [`Mode::KeyUp`] returns the fault at once, so a
/// key-up never reaches the amplifier step after a failed write; [`Mode::Exit`] is the unkey path: a
/// failed register write is retried up to five times and reported, so the bias 0 V and the chip back to
/// receive always happen. `ChipTx`/`ChipRx` key and unkey the chip, as the tables ask.
pub async fn step<H: Hw>(hw: &mut H, chip: u8, mic_chip: u8, s: Step, mode: Mode) -> Result<(), Fault> {
    match s {
        Step::Reg(r, v) => {
            // An exit writes each register up to five times until it reads back; a key-up writes once and
            // stops, so a fault never reaches its amplifier step.
            let ok = if mode == Mode::KeyUp {
                hw.reg(chip, r, v)
            } else {
                crate::reg_retry(hw, chip, r, v)
            };
            if !ok {
                // The unkey's last write still disagrees: force the plain receive entry the PTT path uses
                // (`tx_off`) and show the fault.
                if mode == Mode::Exit && r == ferrite_core::ssbtx::reg::POWER {
                    hw.unkey_chip(chip);
                    hw.chip_fault(chip);
                }
                return Err(Fault::Spi(r));
            }
            Ok(())
        }
        Step::MicReg(r, v) => {
            // The microphone chip's own registers: a separate bank from the transmitting chip's.
            let ok = if mode == Mode::KeyUp {
                hw.reg(mic_chip, r, v)
            } else {
                crate::reg_retry(hw, mic_chip, r, v)
            };
            if !ok {
                return Err(Fault::Spi(r));
            }
            Ok(())
        }
        Step::Pa(v) => {
            hw.pa_set(v);
            Ok(())
        }
        Step::WaitUs(us) => {
            hw.wait_us(us).await;
            Ok(())
        }
        Step::Sel(sel, on) => {
            hw.pin(Pin::Sel(sel), on);
            Ok(())
        }
        Step::ChipTx(n) => {
            if hw.key_chip(n) {
                Ok(())
            } else {
                hw.chip_fault(n);
                Err(Fault::ChipKey(n))
            }
        }
        Step::ChipRx(n) => {
            hw.unkey_chip(n);
            Ok(())
        }
        Step::Mute(m) => {
            hw.muted(m);
            Ok(())
        }
        Step::TimerStart | Step::TimerStop => {
            hw.log(b"ssb timer ", matches!(s, Step::TimerStart) as u32);
            Ok(())
        }
    }
}

/// Carry out an SSB action list on the radio ([`Hw`]), in order. [`Mode::KeyUp`] returns at the first fault, so a
/// key-up never reaches the amplifier step after a failed write; [`Mode::Exit`] is the unkey path: a failed
/// register write is retried up to five times and the list runs on, so the bias 0 V and the chip back to receive
/// always happen, and the hardware PA line is driven off at the end.
pub async fn run<H: Hw>(hw: &mut H, chip: u8, mic_chip: u8, log: &Log, mode: Mode) -> Result<(), Fault> {
    let first = run_range(hw, chip, mic_chip, log, 0, log.len(), mode).await;
    if mode == Mode::Exit {
        // The hardware PA line off, after every step, so a fault cannot leave the amplifier driven.
        hw.pa_zero();
    }
    first
}

/// Carry out `log[from..to]` with the same fault rules as [`run`], without the exit's final PA zero. A
/// key-up list is split at its chip-key step so the caller can recheck a cancellation between the two
/// halves: a release published during the pre-key wait must not key the chip.
pub async fn run_range<H: Hw>(hw: &mut H, chip: u8, mic_chip: u8, log: &Log, from: usize, to: usize, mode: Mode) -> Result<(), Fault> {
    let mut first: Option<Fault> = None;
    for &s in log.iter().skip(from).take(to.saturating_sub(from)) {
        if let Err(f) = step(hw, chip, mic_chip, s, mode).await {
            if mode == Mode::KeyUp {
                return Err(f);
            }
            if first.is_none() {
                first = Some(f);
            }
        }
    }
    match first {
        Some(f) => Err(f),
        None => Ok(()),
    }
}

/// The SSB transmit sequencer. One instance owns the transmit path; a second start while one runs is refused.
#[derive(Clone, Copy, Debug)]
pub struct Seq {
    ssb: Ssb,
    k: KeyUp,
    chip: u8,
    mic_chip: u8,
    reg30: u16,
    start_us: u32,
    limit_us: u32,
    active: bool,
}

impl Default for Seq {
    fn default() -> Self {
        Seq {
            ssb: Ssb::new(),
            k: KeyUp { region: ferrite_core::txplan::Region::Us, dial_hz: 0, lsb: false, base_pa: 0, tx_chip: 0, mic_chip: 0 },
            chip: 0,
            mic_chip: 0,
            reg30: 0,
            start_us: 0,
            limit_us: LIMIT_US,
            active: false,
        }
    }
}

impl Seq {
    pub fn new() -> Self {
        Self::default()
    }

    /// Whether it holds the transmit path.
    pub fn active(&self) -> bool {
        self.active && !self.ssb.stopped()
    }

    /// Lost steps counted since the key-up, for the screen and the bench log.
    pub fn lost_steps(&self) -> u32 {
        self.ssb.lost_steps()
    }

    /// The calibrated base, for the test that the bias never exceeds it.
    pub fn base_pa(&self) -> u8 {
        self.ssb.base_pa()
    }

    /// The chip the transmission keys.
    pub fn chip(&self) -> u8 {
        self.chip
    }

    /// The chip the microphone comes from.
    pub fn mic_chip(&self) -> u8 {
        self.mic_chip
    }

    /// The saved REG_30 of the mic chip, which the exit restores.
    pub fn reg30(&self) -> u16 {
        self.reg30
    }

    /// Start a key-up. `path_keyed` is the transmit path's own state, supplied by its owner: another transmission
    /// already holds the path, so the start is refused with [`Refusal::InProgress`] before any action. `now_us` is
    /// the clock's zero, the time of key-up, so a caller that ticks with an absolute microsecond clock does not see
    /// the whole limit as already elapsed (the FT8 caller's H1). `limit_us` is the time limit.
    pub fn start(
        &mut self,
        k: &KeyUp,
        path_keyed: bool,
        reg30: u16,
        now_us: u32,
        limit_us: u32,
        out: &mut Log,
    ) -> Result<(), Refusal> {
        self.ssb.key_up(k, path_keyed, reg30, out)?;
        self.k = *k;
        self.chip = k.tx_chip;
        self.mic_chip = k.mic_chip;
        self.reg30 = reg30;
        self.start_us = now_us;
        self.limit_us = limit_us;
        self.active = true;
        Ok(())
    }

    /// One running step. `now_us` is the same absolute clock as [`start`](Seq::start)'s; `pcm` is the microphone
    /// sample (the modulator consumed it), `env` the envelope count and `m` the `REG_40` mantissa. A step past the
    /// time limit runs the exit instead. A step after a stop writes nothing.
    pub fn tick(&mut self, now_us: u32, pcm: i16, env: u8, m: u8) -> Log {
        let mut out = Log::new();
        if !self.active || self.ssb.stopped() {
            return out;
        }
        let elapsed = now_us.wrapping_sub(self.start_us);
        if elapsed >= self.limit_us {
            self.ssb.stop_now(&self.k, self.reg30, &mut out);
            self.active = false;
            return out;
        }
        self.ssb.step(Sample { pcm, us: elapsed }, env, m, &mut out);
        out
    }

    /// The timer interrupt's stall: latch first, then 0 V. A later step writes nothing.
    pub fn stall(&mut self, out: &mut Log) {
        self.ssb.stall(out);
    }

    /// Every exit (PTT release, link loss, PIN, stall, time limit): the same clean key-down.
    pub fn stop_now(&mut self, out: &mut Log) {
        if !self.active {
            return;
        }
        self.ssb.stop_now(&self.k, self.reg30, out);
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
    use crate::mock::{Ev, RecHw, State};
    use ferrite_core::ssbtx::{reg, val};
    use ferrite_core::txplan::Region;
    use std::vec::Vec;

    const REG30: u16 = 0xBFF1;
    const LIMIT: u32 = 180 * 1_000_000;

    fn key() -> KeyUp {
        KeyUp { region: Region::Us, dial_hz: 28_400_000, lsb: false, base_pa: 180, tx_chip: 1, mic_chip: 0 }
    }

    fn started(now_us: u32) -> (Seq, Log) {
        let mut s = Seq::new();
        let mut up = Log::new();
        s.start(&key(), false, REG30, now_us, LIMIT, &mut up).unwrap();
        (s, up)
    }

    /// Table 1: the key-up writes out of receive, the RF path, the chip and the bias 0 V first, then the LDO and
    /// the deviation field; the PA is never ramped.
    #[test]
    fn key_up_writes_the_table_in_order_with_the_bias_at_zero_first() {
        let (_s, up) = started(1_000);
        let mut hw = RecHw::new();
        crate::mock::block_on(run(&mut hw, 1, 0, &up, Mode::KeyUp)).unwrap();

        let regs: Vec<u8> = hw.reg_log.iter().map(|w| w.1).collect();
        let pos = |chip: u8, r: u8| hw.reg_log.iter().position(|w| w.0 == chip && w.1 == r).unwrap();
        assert!(pos(1, reg::POWER) < pos(1, reg::PA), "out of receive before the PA: {regs:?}");
        assert!(pos(1, reg::PA) < pos(0, reg::LDO), "the PA before the mic LDO: {regs:?}");
        assert!(pos(0, reg::LDO) < pos(1, reg::DEVIATION), "the mic LDO before REG_40: {regs:?}");
        let pa = hw.evs().into_iter().find(|e| matches!(e, Ev::Pa(_)));
        assert_eq!(pa, Some(Ev::Pa(0)), "the first bias write is 0 V");
        assert_eq!(hw.reg_last(1, reg::DEVIATION), Some(val::DEV_KEEP | val::DEV_EXPONENT << 8));
        assert_eq!(hw.check(&State::default()).keyed, Some(1), "the chip is keyed");
    }

    /// Table 3: the exit puts the bias 0 V first, then the timer off, then the chip back to receive, and restores
    /// the mic chip's saved REG_30.
    #[test]
    fn the_exit_zeroes_the_bias_then_puts_the_chip_back_and_restores_the_mic_register() {
        let (s, _up) = started(1_000);
        let mut down = Log::new();
        let mut s2 = s;
        s2.stop_now(&mut down);
        let mut hw = RecHw::new();
        crate::mock::block_on(run(&mut hw, 1, 0, &down, Mode::Exit)).unwrap();

        let pa0 = down.iter().position(|s| *s == Step::Pa(0)).unwrap();
        let timer = down.iter().position(|s| *s == Step::TimerStop).unwrap();
        assert!(pa0 < timer, "0 V before the timer off: {down:?}");
        let chips: Vec<&Step> =
            down.iter().filter(|&s| matches!(s, Step::ChipTx(_) | Step::ChipRx(_))).collect();
        assert_eq!(chips.last(), Some(&&Step::ChipRx(1)), "the keyed chip goes back last: {down:?}");
        assert_eq!(hw.reg_last(0, reg::POWER), Some(REG30), "the mic chip's saved register is restored");
        assert_eq!(hw.check(&State::default()).keyed, None, "no chip left keyed");
        assert_eq!(hw.evs().last(), Some(&Ev::Pa(0)), "the hardware PA line is driven off last: {:?}", hw.evs());
    }

    /// One running step writes REG_40 only when the mantissa moved, and the bias only when the envelope moved.
    #[test]
    fn one_spi_write_per_step_and_only_on_a_change() {
        let (mut s, _up) = started(1_000);
        let mut hw = RecHw::new();

        let first = s.tick(1_000, 1_000, 90, 130);
        crate::mock::block_on(run(&mut hw, 1, 0, &first, Mode::KeyUp)).unwrap();
        let writes = hw.reg_log.len();
        assert!(first.iter().any(|st| matches!(st, Step::Reg(r, _) if *r == reg::DEVIATION)), "{first:?}");
        assert!(first.iter().any(|st| matches!(st, Step::Pa(v) if *v > 0)), "{first:?}");

        let same = s.tick(1_167, 1_000, 90, 130);
        assert!(same.is_empty(), "an unchanged step wrote {same:?}");
        assert_eq!(hw.reg_log.len(), writes, "no register write for an unchanged step");
    }

    /// A stall latches and zeroes; a late step writes nothing and cannot put the bias back.
    #[test]
    fn a_stall_zeroes_the_bias_and_a_late_step_writes_nothing() {
        let (mut s, _up) = started(1_000);
        let mut stall = Log::new();
        s.stall(&mut stall);
        assert!(stall.iter().any(|st| *st == Step::Pa(0)), "{stall:?}");
        let late = s.tick(2_000, 9_000, 250, 200);
        assert!(late.is_empty(), "the late step wrote {late:?}");
        assert!(!s.active(), "the latch holds");
    }

    /// The time limit runs the exit, and the clock's zero is the key-up time, so a large uptime does not end the
    /// transmission at once (the FT8 caller's H1).
    #[test]
    fn the_clock_zero_is_the_key_up_time_and_the_limit_ends_it() {
        let (mut s, _up) = started(300_000_000);
        let early = s.tick(300_001_000, 1_000, 90, 130);
        assert!(!early.is_empty(), "a large uptime must not look like the whole limit: {early:?}");
        assert!(s.active(), "still keyed one second in");

        let at_limit = s.tick(300_000_000 + LIMIT, 1_000, 90, 130);
        assert!(!s.active(), "the limit keys down");
        assert!(at_limit.iter().any(|st| *st == Step::Pa(0)), "the limit runs the exit: {at_limit:?}");
    }

    /// A second key-up while one runs is refused, and so is one while the path is already keyed.
    #[test]
    fn a_second_key_up_is_refused() {
        let (mut s, _up) = started(1_000);
        let mut again = Log::new();
        assert_eq!(s.start(&key(), false, REG30, 2_000, LIMIT, &mut again), Err(Refusal::InProgress));
        assert!(again.is_empty(), "the refused key-up wrote {again:?}");

        let mut other = Seq::new();
        let mut out = Log::new();
        assert_eq!(other.start(&key(), true, REG30, 1_000, LIMIT, &mut out), Err(Refusal::InProgress));
        assert!(out.is_empty(), "the path-keyed refusal wrote {out:?}");
    }

    /// Both chips busy and a non-US or out-of-segment dial are refused before any action.
    #[test]
    fn busy_chips_non_us_and_out_of_segment_are_refused() {
        let mut s = Seq::new();
        let mut out = Log::new();
        let busy = KeyUp { tx_chip: 1, mic_chip: 1, ..key() };
        assert_eq!(s.start(&busy, false, REG30, 1_000, LIMIT, &mut out), Err(Refusal::ReceiveOnlyHere));

        let mut out = Log::new();
        let canada = KeyUp { region: Region::Canada, ..key() };
        assert_eq!(s.start(&canada, false, REG30, 1_000, LIMIT, &mut out), Err(Refusal::NotPhoneSegment));

        let mut out = Log::new();
        let data = KeyUp { dial_hz: 28_003_000, ..key() };
        assert_eq!(s.start(&data, false, REG30, 1_000, LIMIT, &mut out), Err(Refusal::NotPhoneSegment));
        assert!(out.is_empty(), "a refused key-up wrote {out:?}");
    }

    /// The whole signal must stay inside a US phone segment: the edges are in, one hertz outside is out, USB and
    /// LSB differ by the 3 kHz sideband.
    #[test]
    fn band_edges_are_checked_to_one_hertz() {
        let mut s = Seq::new();
        let mut out = Log::new();
        let edge = KeyUp { dial_hz: 28_300_000, ..key() };
        assert!(s.start(&edge, false, REG30, 1_000, LIMIT, &mut out).is_ok());

        let mut s = Seq::new();
        let mut out = Log::new();
        let out_by_one = KeyUp { dial_hz: 28_299_999, ..key() };
        assert_eq!(s.start(&out_by_one, false, REG30, 1_000, LIMIT, &mut out), Err(Refusal::NotPhoneSegment));

        let mut s = Seq::new();
        let mut out = Log::new();
        let lsb_edge = KeyUp { dial_hz: 28_303_000, lsb: true, ..key() };
        assert!(s.start(&lsb_edge, false, REG30, 1_000, LIMIT, &mut out).is_ok());

        let mut s = Seq::new();
        let mut out = Log::new();
        let lsb_out = KeyUp { dial_hz: 28_302_999, lsb: true, ..key() };
        assert_eq!(s.start(&lsb_out, false, REG30, 1_000, LIMIT, &mut out), Err(Refusal::NotPhoneSegment));
    }

    /// The bias a step may write never exceeds the calibrated base.
    #[test]
    fn the_bias_never_exceeds_the_base() {
        let (mut s, _up) = started(1_000);
        let out = s.tick(1_167, 1_000, 255, 130);
        assert!(
            out.iter().all(|st| match st {
                Step::Pa(v) => *v <= 180,
                _ => true,
            }),
            "{out:?}"
        );
        assert_eq!(s.base_pa(), 180);
    }

    /// The stall threshold is 500 us at the 6 kHz step rate.
    #[test]
    fn the_stall_threshold_is_three_periods() {
        assert_eq!(ferrite_core::ssbtx::STALL_US, 500);
    }

    /// The FT8 caller's lesson: a key-up stops at the first failed register write and never reaches the amplifier
    /// step (the PA drive), so a fault cannot leave the path half set up with the bias raised.
    #[test]
    fn a_key_up_stops_at_the_first_failed_register_write_before_the_amplifier_step() {
        let (_s, up) = started(1_000);
        let mut hw = RecHw::new();
        hw.reg_fail = Some((reg::POWER, 5));
        let err = crate::mock::block_on(run(&mut hw, 1, 0, &up, Mode::KeyUp)).unwrap_err();
        assert_eq!(err, Fault::Spi(reg::POWER));
        assert!(!hw.evs().iter().any(|e| matches!(e, Ev::Pa(_))), "the amplifier step ran: {:?}", hw.evs());
        assert!(!hw.evs().iter().any(|e| matches!(e, Ev::Key(_))), "a chip was keyed: {:?}", hw.evs());
        assert!(hw.reg_log.is_empty(), "the failed write is not retried or followed: {:?}", hw.reg_log);
    }

    /// The unkey writes each register up to five times until it reads back: a write that fails once and then works
    /// leaves no fault, and a POWER write that never reads back forces the plain receive entry and shows the fault.
    #[test]
    fn an_exit_retries_a_write_and_falls_back_when_power_sticks() {
        let (s, _up) = started(1_000);
        let mut down = Log::new();
        let mut s2 = s;
        s2.stop_now(&mut down);

        // The first PA write fails, the retry reads back: no fault and no fallback.
        let mut hw = RecHw::new();
        hw.reg_fail = Some((reg::PA, 1));
        crate::mock::block_on(run(&mut hw, 1, 0, &down, Mode::Exit)).expect("the retry reads back");
        assert_eq!(hw.regs[1][reg::PA as usize], val::PA_MUTED, "the retry wrote PA muted");
        assert!(!hw.evs().iter().any(|e| matches!(e, Ev::Fault(_))), "no fallback: {:?}", hw.evs());

        // Every POWER write fails: the receive entry is forced and the fault is shown.
        let mut hw = RecHw::new();
        hw.reg_fail = Some((reg::POWER, 5));
        let err = crate::mock::block_on(run(&mut hw, 1, 0, &down, Mode::Exit)).unwrap_err();
        assert_eq!(err, Fault::Spi(reg::POWER));
        assert!(hw.evs().iter().any(|e| matches!(e, Ev::Fault(n) if *n == 1)), "the fault is shown: {:?}", hw.evs());
        assert!(hw.evs().iter().any(|e| matches!(e, Ev::Unkey(n) if *n == 1)), "the receive entry ran: {:?}", hw.evs());
        assert_eq!(hw.check(&State::default()).keyed, None, "nothing left keyed");
    }

    /// A key-up that stops at a failed write is followed by the whole unkey path: the chip ends not keyed.
    #[test]
    fn a_key_up_failure_runs_the_whole_unkey_and_leaves_nothing_keyed() {
        let (mut s, up) = started(1_000);
        let mut hw = RecHw::new();
        hw.reg_fail = Some((reg::POWER, 5));
        assert_eq!(crate::mock::block_on(run(&mut hw, 1, 0, &up, Mode::KeyUp)), Err(Fault::Spi(reg::POWER)));

        let mut down = Log::new();
        s.stop_now(&mut down);
        let _ = crate::mock::block_on(run(&mut hw, 1, 0, &down, Mode::Exit));
        assert_eq!(hw.check(&State::default()).keyed, None, "the unkey left nothing keyed");
        assert_eq!(hw.evs().last(), Some(&Ev::Pa(0)), "the PA line is off: {:?}", hw.evs());
    }

    /// The unkey never stops at a failed write: each register that fails is retried, the list runs on, and the
    /// last state is always not keyed with the PA line off.
    #[test]
    fn an_unkey_retries_each_failed_write_and_always_ends_not_keyed() {
        for &fail in &[reg::PA, reg::POWER, reg::LDO] {
            let (s, _up) = started(1_000);
            let mut down = Log::new();
            let mut s2 = s;
            s2.stop_now(&mut down);
            let mut hw = RecHw::new();
            hw.reg_fail = Some((fail, 5));
            let err = crate::mock::block_on(run(&mut hw, 1, 0, &down, Mode::Exit)).unwrap_err();
            assert_eq!(err, Fault::Spi(fail), "the fault is {fail}");
            // PA and POWER are written on the transmitting chip, LDO on the microphone chip: five
            // tries each.
            let chip = if fail == reg::LDO { 0 } else { 1 };
            assert_eq!(hw.reg_writes[chip as usize][fail as usize], 5, "fail {fail}: five tries per write");
            assert_eq!(hw.check(&State::default()).keyed, None, "fail {fail}: nothing keyed");
            assert_eq!(hw.evs().last(), Some(&Ev::Pa(0)), "fail {fail}: the PA line is off");
        }
    }

    /// The time limit keys down through the unkey path: the tick's log runs with [`Mode::Exit`] and leaves
    /// nothing keyed, even when a write fails.
    #[test]
    fn a_timeout_runs_the_unkey_and_leaves_nothing_keyed() {
        let (mut s, up) = started(1_000);
        let mut hw = RecHw::new();
        crate::mock::block_on(run(&mut hw, 1, 0, &up, Mode::KeyUp)).unwrap();
        assert_eq!(hw.check(&State::default()).keyed, Some(1), "keyed before the limit");

        hw.reg_fail = Some((reg::PA, 5));
        hw.reg_writes[1][reg::PA as usize] = 0;
        let down = s.tick(1_000 + LIMIT, 1_000, 90, 130);
        assert!(!s.active(), "the limit keys down");
        let mode = if s.active() { Mode::KeyUp } else { Mode::Exit };
        assert_eq!(mode, Mode::Exit);
        let err = crate::mock::block_on(run(&mut hw, 1, 0, &down, mode)).unwrap_err();
        assert_eq!(err, Fault::Spi(reg::PA));
        assert_eq!(hw.check(&State::default()).keyed, None, "the timeout unkey left nothing keyed");
        assert_eq!(hw.evs().last(), Some(&Ev::Pa(0)), "the PA line is off: {:?}", hw.evs());
    }

    /// An unknown region refuses, and index 0 is the US, not the unknown one: the caller receives the region from
    /// `TxPlan`, whose index 0 maps to [`Region::Us`].
    #[test]
    fn an_unknown_region_is_refused_and_index_zero_is_the_us() {
        assert_eq!(Region::ALL[0], Region::Us, "index 0 is the US");
        let mut s = Seq::new();
        let mut out = Log::new();
        let unknown = KeyUp { region: Region::Other, ..key() };
        assert_eq!(s.start(&unknown, false, REG30, 1_000, LIMIT, &mut out), Err(Refusal::NotPhoneSegment));
        assert!(out.is_empty(), "the refused key-up wrote {out:?}");
    }

    /// The real path-keyed state is passed to the sequencer, not a fixed false: a keyed path refuses, a free one
    /// keys.
    #[test]
    fn the_real_path_keyed_state_is_passed_not_a_fixed_false() {
        let mut s = Seq::new();
        let mut out = Log::new();
        assert!(s.start(&key(), false, REG30, 1_000, LIMIT, &mut out).is_ok(), "a free path keys");

        let mut s = Seq::new();
        let mut out = Log::new();
        assert_eq!(s.start(&key(), true, REG30, 1_000, LIMIT, &mut out), Err(Refusal::InProgress), "a keyed path refuses");
        assert!(out.is_empty(), "the refused key-up wrote {out:?}");
    }

    /// L2: a local PTT on a slot that is not the SSB slot is refused while a run is active, and a
    /// run that is not active leaves the normal path free.
    #[test]
    fn a_ptt_on_another_slot_is_refused_while_an_ssb_run_is_active() {
        assert!(ptt_refused(true, 0), "a non-SSB slot during an SSB run");
        assert!(!ptt_refused(true, 1), "the SSB slot keys SSB, not the normal path");
        assert!(!ptt_refused(true, 2), "the LSB slot too");
        assert!(!ptt_refused(false, 0), "no run: the normal path keys");
    }
}
