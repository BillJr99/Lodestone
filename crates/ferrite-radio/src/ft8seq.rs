//! FT8 transmit sequencer (M16 slice 3): the firmware caller for the planner's plan.
//!
//! [`ferrite_core::ft8tx`] turns a request into a [`ferrite_core::ft8tx::Plan`] and refuses what may not go.
//! This is the half that carries a plan out: one owner of the transmit path, a slot deadline, a user stop and a
//! clean exit, as the host executor (`ft8exec`, `cfg(test)`) does on the recording mock. The Radio task drives it
//! from its own tick and stops it on a link loss, a Stop, a PTT release or the slot clock.
//!
//! Every action is a [`ferrite_core::ssbtx::Step`], so the Radio task's ordinary `Steps` runner carries it to the
//! pins and the bus; nothing here touches hardware.

use bk4829::{reg, tx::{TX_DEVIATION, TX_ON_GAP_US}};
use ferrite_core::ft8tx::{self, Plan, Refusal, Req, SYMBOL_MS, TONE_COUNT};
use ferrite_core::path::Sel;
use ferrite_core::ssbtx::{Log, Step};
use crate::{Hw, Pin};

/// A fault carrying out one FT8 action.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Fault {
    /// A register write's read-back did not match what was written.
    Spi(u8),
}

/// How [`run`] treats a fault. A key-up stops at the first one: the amplifier step ([`Step::Pa`] with the
/// calibrated level) must never run on a wrong carrier, mode or deviation. An exit runs on past faults, so it
/// always reaches the bias off and the chip back to receive.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mode {
    KeyUp,
    Exit,
}

/// Whether a local PTT may key the normal transmit path after an FT8 exit. The exit must have
/// restored the radio (PA off, registers restored, retries included), so a failed restore refuses
/// the PTT instead of keying over a run that is still up.
pub fn ptt_refused(exit_ok: bool) -> bool {
    !exit_ok
}

/// Carry out an FT8 action list on the radio ([`Hw`]), in order. [`Mode::KeyUp`] stops at the first register
/// read-back that disagrees, so the key-up never reaches its amplifier step; [`Mode::Exit`] records the first
/// fault and runs the rest, so an exit always reaches its last step (the bias, the tone off and the chip back to
/// receive). `ChipTx`/`ChipRx` are deliberately no-ops: the sequencer's own `POWER` writes key and unkey the chip,
/// so a microphone key-up never clobbers the tone mode.
pub async fn run<H: Hw>(hw: &mut H, chip: u8, log: &Log, mode: Mode) -> Result<(), Fault> {
    run_steps(hw, chip, log.as_slice(), mode).await
}

pub(crate) async fn run_steps<H: Hw>(hw: &mut H, chip: u8, steps: &[Step], mode: Mode) -> Result<(), Fault> {
    let mut first: Option<Fault> = None;
    for &s in steps {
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
                    if first.is_none() {
                        first = Some(Fault::Spi(r));
                    }
                    if mode == Mode::KeyUp {
                        break;
                    }
                    // The unkey's last write still disagrees: force the plain receive entry the PTT path uses
                    // (`tx_off`) and show the fault.
                    if r == reg::POWER {
                        hw.unkey_chip(chip);
                        hw.chip_fault(chip);
                    }
                }
            }
            Step::Pa(v) => hw.pa_set(v),
            Step::WaitUs(us) => hw.wait_us(us).await,
            Step::Sel(sel, on) => hw.pin(Pin::Sel(sel), on),
            Step::ChipTx(_) | Step::ChipRx(_) => {}
            // FT8 has no microphone chip: the shared action list carries the variant, this runner never
            // emits it.
            Step::MicReg(_, _) => {}
            Step::Mute(m) => hw.muted(m),
            Step::TimerStart | Step::TimerStop => {}
        }
    }
    match first {
        Some(f) => Err(f),
        None => Ok(()),
    }
}

/// The FT8 transmit sequencer. One instance owns the transmit path; a second start while one runs is refused.
#[derive(Clone, Copy, Debug)]
pub struct Seq {
    pub(crate) active: bool,
    pub(crate) stop: bool,
    pub(crate) plan: Option<Plan>,
    pub(crate) tones: [u8; TONE_COUNT],
    pub(crate) start_ms: u32,
    pub(crate) chip: u8,
    pub(crate) base_pa: u8,
    pub(crate) last_gain: Option<u8>,
}

impl Default for Seq {
    fn default() -> Self {
        Seq { active: false, stop: false, plan: None, tones: [0; TONE_COUNT], start_ms: 0, chip: 0, base_pa: 0, last_gain: None }
    }
}

impl Seq {
    pub fn new() -> Self {
        Self::default()
    }

    /// Whether it holds the transmit path.
    pub fn active(&self) -> bool {
        self.active
    }

    /// Start a planned transmission. `path_keyed` is the transmit path's own state, supplied by its owner:
    /// another transmission already holds the path, so the start is refused with [`Refusal::InProgress`] before
    /// any action. The plan is built here from the same `req`, so the request and the plan cannot differ; the
    /// planner's refusal rules run inside [`ft8tx::plan`].
    pub fn start(&mut self, req: &Req, path_keyed: bool, chip: u8, base_pa: u8, out: &mut Log) -> Result<(), Refusal> {
        self.start_at(req, req.start_ms, path_keyed, chip, base_pa, out)
    }

    /// As [`start`], with the slot clock's zero at [clock_zero]: the time of key-up, so a caller that ticks with an
    /// absolute clock (the firmware's uptime) does not see the whole slot as already elapsed. `req.start_ms` stays the
    /// planner's start into the slot.
    pub fn start_at(&mut self, req: &Req, clock_zero: u32, path_keyed: bool, chip: u8, base_pa: u8, out: &mut Log) -> Result<(), Refusal> {
        if self.active || path_keyed {
            return Err(Refusal::InProgress);
        }
        let plan = ft8tx::plan(req)?;
        self.active = true;
        self.stop = false;
        self.plan = Some(plan);
        self.tones = *req.tones;
        self.start_ms = clock_zero;
        self.chip = chip;
        self.base_pa = base_pa;
        self.last_gain = None;
        // Key-up: the bias 0 V first, then the HF path, the chip, tone mode and the carrier word.
        out.push(Step::Pa(0));
        out.push(Step::Sel(Sel::HfTx, true));
        out.push(Step::ChipTx(chip));
        // Bk4829::tx_on's wide-channel pre-key (REG_30 0x0200), the 50 us gap, then tone mode
        // (POWER_TX_TONE 0xC3FA: the mic ADC off, the generator on).
        out.push(Step::Reg(reg::POWER, 0x0200));
        out.push(Step::WaitUs(TX_ON_GAP_US));
        out.push(Step::Reg(reg::POWER, 0xC3FA));
        out.push(Step::Reg(reg::FREQ_LO, plan.carrier_word as u16));
        out.push(Step::Reg(reg::FREQ_HI, (plan.carrier_word >> 16) as u16));
        out.push(Step::Reg(reg::DEVIATION, TX_DEVIATION));
        out.push(Step::Pa(base_pa));
        Ok(())
    }

    /// One tick of the slot clock, in a fresh [`Log`] so a caller cannot overflow the 16-step log by
    /// accumulating a whole slot. The elapsed time is `now_ms.wrapping_sub(start_ms)`, so a slot clock that wraps
    /// mid-slot still cuts off on time. The returned log holds the tone's gain when it moved, or the exit steps at
    /// the slot end; a tick before the start or after a stop is empty.
    ///
    /// A tick before the first tone's gain is written (the Radio task's first tick can land anywhere in the
    /// 160 ms symbol) writes that tone's gain at once, so the carrier is never left at the previous level: the
    /// `last_gain` check below is the whole guard, and the host test `the_first_tick_writes_the_first_gain`
    /// pins it.
    pub fn tick(&mut self, now_ms: u32) -> Log {
        let mut out = Log::new();
        if !self.active || self.stop {
            return out;
        }
        let elapsed = now_ms.wrapping_sub(self.start_ms);
        if elapsed >= TONE_COUNT as u32 * SYMBOL_MS {
            self.stop_now(&mut out);
            return out;
        }
        let Some(tone) = ft8tx::tone_at(&self.tones, 0, elapsed) else {
            return out;
        };
        let Some(plan) = self.plan else {
            return out;
        };
        let Some(gain) = plan.gain(tone) else {
            return out;
        };
        if self.last_gain != Some(gain) {
            out.push(Step::Reg(reg::TONE, u16::from(gain) << 8));
            self.last_gain = Some(gain);
        }
        out
    }

    /// The user's stop: the same clean exit as the slot end.
    pub fn stop(&mut self, out: &mut Log) {
        self.stop_now(out);
    }

    /// The same clean exit on a chip other than the one this sequencer was started for: the recovery
    /// after a failed exit, when the caller holds the chip but no run.
    pub fn stop_on(&mut self, chip: u8, out: &mut Log) {
        self.chip = chip;
        self.stop_now(out);
    }

    /// Every exit: the bias 0 V and the tone off first, then the chip back to receive. A second start is
    /// accepted only after this ran.
    pub fn stop_now(&mut self, out: &mut Log) {
        self.stop = true;
        self.active = false;
        out.push(Step::Pa(0));
        out.push(Step::Reg(reg::TONE, 0));
        out.push(Step::ChipRx(self.chip));
        out.push(Step::Reg(reg::POWER, 0));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mock::{block_on, Ev, RecHw, State};
    use ferrite_core::freq::{mhz, Freq10};
    use ferrite_core::ft8tx::{Context, Req, TONE_COUNT};

    const OFFSET: Freq10 = mhz(28);
    const CHIP: u8 = 1;
    const BASE_PA: u8 = 180;
    const T: &str = "3140652000000001006774623106034423003140652734564663621004325777226765323140652";

    fn tones(s: &str) -> [u8; TONE_COUNT] {
        let mut t = [0u8; TONE_COUNT];
        for (i, c) in s.chars().enumerate() {
            t[i] = c.to_digit(10).expect("tone digit") as u8;
        }
        t
    }

    fn req<'a>(t: &'a [u8; TONE_COUNT]) -> Req<'a> {
        Req { tones: t, offset: OFFSET, slope_milli_hz: 500, start_ms: 0,
            ctx: Context { tx_image: true, enabled: true, ..Context::default() } }
    }

    /// H1: a key-up stops at the first failed register write and never reaches the amplifier step.
    #[test]
    fn a_key_up_stops_at_the_first_fault_before_the_amplifier_step() {
        let t = tones(T);
        let r = req(&t);
        let mut seq = Seq::new();
        let mut up = Log::new();
        seq.start(&r, false, CHIP, BASE_PA, &mut up).unwrap();
        let reg_steps = up.iter().filter(|s| matches!(s, Step::Reg(..))).count();
        assert!(reg_steps >= 2, "the key-up has register steps");

        for fail in 0..reg_steps {
            let mut hw = RecHw::new();
            hw.reg_fail_at = Some(fail);
            let err = block_on(run(&mut hw, CHIP, &up, Mode::KeyUp)).unwrap_err();
            assert!(matches!(err, Fault::Spi(_)), "fail {fail}: {err:?}");
            assert!(hw.evs().iter().all(|e| !matches!(e, Ev::Pa(v) if *v > 0)),
                "fail {fail}: the amplifier step ran: {:?}", hw.evs());
        }
    }

    /// H2: an exit writes each register up to five times until it reads back. A write that fails once and then works
    /// leaves no fault; a POWER write that never reads back forces the plain receive entry and shows the fault.
    #[test]
    fn an_exit_retries_a_write_and_falls_back_when_power_sticks() {
        let t = tones(T);
        let r = req(&t);
        let mut seq = Seq::new();
        let mut up = Log::new();
        seq.start(&r, false, CHIP, BASE_PA, &mut up).unwrap();
        let end = seq.tick(TONE_COUNT as u32 * SYMBOL_MS);

        // The first POWER write fails, the retry reads back: no fault and no fallback, the power is off.
        let mut hw = RecHw::new();
        hw.regs[CHIP as usize][bk4829::reg::POWER as usize] = 0xFFFF;
        hw.reg_fail = Some((bk4829::reg::POWER, 1));
        block_on(run(&mut hw, CHIP, &end, Mode::Exit)).expect("the retry reads back");
        assert_eq!(hw.regs[CHIP as usize][bk4829::reg::POWER as usize], 0, "the retry wrote POWER 0");
        assert!(!hw.evs().iter().any(|e| matches!(e, Ev::Fault(_))), "no fallback: {:?}", hw.evs());

        // Every POWER write fails: the receive entry is forced and the fault is shown.
        let mut hw = RecHw::new();
        hw.regs[CHIP as usize][bk4829::reg::POWER as usize] = 0xFFFF;
        hw.reg_fail = Some((bk4829::reg::POWER, 5));
        let err = block_on(run(&mut hw, CHIP, &end, Mode::Exit)).unwrap_err();
        assert!(matches!(err, Fault::Spi(bk4829::reg::POWER)), "{err:?}");
        assert!(hw.evs().iter().any(|e| matches!(e, Ev::Fault(n) if *n == CHIP)), "the fault is shown: {:?}", hw.evs());
        assert!(hw.evs().iter().any(|e| matches!(e, Ev::Unkey(n) if *n == CHIP)), "the receive entry ran: {:?}", hw.evs());
    }

    /// L2: the exit fully ends the run before a PTT may key: the bias is 0 V, the tone off, the
    /// chip back to receive and the POWER register restored. A POWER write that never reads back
    /// forces the receive entry and returns Err, so the caller refuses the PTT rather than keying.
    #[test]
    fn the_exit_fully_restores_the_radio_and_reports_a_failed_restore() {
        let t = tones(T);
        let r = req(&t);
        let mut seq = Seq::new();
        let mut up = Log::new();
        seq.start(&r, false, CHIP, BASE_PA, &mut up).unwrap();
        let end = seq.tick(TONE_COUNT as u32 * SYMBOL_MS);
        assert!(!seq.active(), "the slot end releases the path");

        // A clean exit leaves the radio fully restored.
        let mut hw = RecHw::new();
        block_on(run(&mut hw, CHIP, &end, Mode::Exit)).expect("the clean exit");
        let st = hw.check(&State::default());
        assert_eq!(st.pa, 0, "the bias is off");
        assert_eq!(st.keyed, None, "the chip is back to receive");
        assert_eq!(hw.regs[CHIP as usize][reg::POWER as usize], 0, "POWER is restored");
        assert_eq!(hw.regs[CHIP as usize][reg::TONE as usize], 0, "the tone is off");

        // A POWER write that never reads back forces the receive entry and reports the fault.
        let mut hw = RecHw::new();
        hw.regs[CHIP as usize][reg::POWER as usize] = 0xFFFF;
        hw.reg_fail = Some((reg::POWER, 5));
        let err = block_on(run(&mut hw, CHIP, &end, Mode::Exit)).unwrap_err();
        assert!(matches!(err, Fault::Spi(reg::POWER)), "{err:?}");
        let st = hw.check(&State::default());
        assert_eq!(st.pa, 0, "the bias is still off");
        assert_eq!(st.keyed, None, "the fallback unkeyed the chip");
        assert!(hw.evs().iter().any(|e| matches!(e, Ev::Unkey(n) if *n == CHIP)), "the receive entry ran");
        assert!(ptt_refused(false), "a failed restore refuses the PTT");
        assert!(!ptt_refused(true), "a clean restore lets the PTT key");
    }
}
