//! Host-only FT8 executor (M16 slice 2b): a [`ferrite_core::ft8tx::Plan`] carried out on the
//! recording mock, with the failure injectors the bench cannot use. `cfg(test)`, so the firmware
//! never links it, no firmware task calls it and no key path reaches the menu.
//!
//! [`ferrite_core::ft8tx`] is a pure plan. This is the other half the host gap named: one owner of
//! the transmit path, a slot deadline, a user stop and a clean exit. The five cases are the ones
//! the card's next step lists, and they reuse the `ssbexec` tools (the recording mock and the
//! action log), so no new harness is introduced.

extern crate std;

use crate::mock::block_on;
use crate::{Hw, Pin};
use bk4829::{reg, Bus};
use ferrite_core::ft8tx::{self, Plan, Refusal, Req, SYMBOL_MS, TONE_COUNT};
use ferrite_core::path::Sel;
use ferrite_core::ssbtx::{Log, Step};
use std::vec::Vec;

/// A fault carrying out one action.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Fault {
    /// A register write's read-back did not match what was written.
    Spi(u8),
    /// The chip's key read-back failed.
    ChipKey(u8),
    /// The action at the injected index never ran.
    Injected,
}

/// Applies FT8 actions to a radio and its BK4829 bus, in order, and records what it applied.
/// The tests drive it on the recording mock (`RecHw`, `RecBus`); the firmware does not link it.
pub struct Exec<'a, H: Hw, B: Bus> {
    hw: &'a mut H,
    bus: &'a mut B,
    fail_at: Option<usize>,
    n: usize,
    /// The actions actually carried out, in order, for a test's assertions.
    pub applied: Vec<Step>,
}

impl<'a, H: Hw, B: Bus> Exec<'a, H, B> {
    pub fn new(hw: &'a mut H, bus: &'a mut B) -> Self {
        Exec { hw, bus, fail_at: None, n: 0, applied: Vec::new() }
    }

    /// Fail the action at index `i` (0-based) of the next [`Exec::run`] before it runs. The
    /// injection fires once, so the exit the caller runs afterwards is carried out.
    pub fn fail_at(&mut self, i: usize) -> &mut Self {
        self.fail_at = Some(i);
        self
    }

    /// Carry out an action list in order. A fault stops the list; the caller runs the exit.
    pub fn run(&mut self, log: &Log) -> Result<(), Fault> {
        for &s in log.iter() {
            self.one(s)?;
        }
        Ok(())
    }

    fn one(&mut self, s: Step) -> Result<(), Fault> {
        if self.fail_at == Some(self.n) {
            self.fail_at = None;
            return Err(Fault::Injected);
        }
        self.n += 1;
        match s {
            Step::Reg(r, v) => {
                self.bus.write(r, v);
                if self.bus.read(r) != v {
                    return Err(Fault::Spi(r));
                }
            }
            Step::Pa(v) => self.hw.pa_set(v),
            Step::WaitUs(us) => {
                // The mock's clock ticks in milliseconds; a sub-millisecond wait moves it by none.
                let ms = us / 1000;
                if ms > 0 {
                    block_on(self.hw.wait_ms(ms));
                }
            }
            Step::TimerStart => self.hw.log(b"ft8 timer ", 1),
            Step::TimerStop => self.hw.log(b"ft8 timer ", 0),
            Step::Sel(sel, on) => self.hw.pin(Pin::Sel(sel), on),
            Step::ChipTx(n) => {
                if !self.hw.key_chip(n) {
                    self.hw.chip_fault(n);
                    return Err(Fault::ChipKey(n));
                }
            }
            Step::ChipRx(n) => self.hw.unkey_chip(n),
            Step::Mute(m) => self.hw.muted(m),
        }
        self.applied.push(s);
        Ok(())
    }
}

/// The FT8 transmit sequencer: one owner of the transmit path, a slot deadline and a clean exit.
/// Host-only (`cfg(test)`); the firmware has no caller and the menu has no key path.
#[derive(Clone, Copy, Debug)]
pub struct Ft8 {
    active: bool,
    stop: bool,
    plan: Option<Plan>,
    tones: [u8; TONE_COUNT],
    start_ms: u32,
    chip: u8,
    base_pa: u8,
    last_gain: Option<u8>,
}

impl Default for Ft8 {
    fn default() -> Self {
        Ft8 { active: false, stop: false, plan: None, tones: [0; TONE_COUNT], start_ms: 0, chip: 0, base_pa: 0, last_gain: None }
    }
}

impl Ft8 {
    pub fn new() -> Self {
        Self::default()
    }

    /// Whether it holds the transmit path.
    pub fn active(&self) -> bool {
        self.active
    }

    /// Start a planned transmission. `path_keyed` is the transmit path's own state, supplied by its
    /// owner: another transmission already holds the path, so the start is refused with
    /// [`Refusal::InProgress`] before any action. The planner's rules run again here, so a conflict
    /// that appeared after planning (busy, PIN, CAT, remote, dry, a late start) is refused too.
    pub fn start(
        &mut self,
        req: &Req,
        plan: &Plan,
        path_keyed: bool,
        chip: u8,
        base_pa: u8,
        out: &mut Log,
    ) -> Result<(), Refusal> {
        if self.active || path_keyed {
            return Err(Refusal::InProgress);
        }
        if let Some(refusal) = ft8tx::refusal(&req.ctx, req.offset, req.slope_milli_hz, req.start_ms) {
            return Err(refusal);
        }
        self.active = true;
        self.stop = false;
        self.plan = Some(*plan);
        self.tones = *req.tones;
        self.start_ms = req.start_ms;
        self.chip = chip;
        self.base_pa = base_pa;
        self.last_gain = None;
        // Key-up: the bias 0 V first, then the HF path, the chip, tone mode and the carrier word.
        out.push(Step::Pa(0));
        out.push(Step::Sel(Sel::HfTx, true));
        out.push(Step::ChipTx(chip));
        out.push(Step::Reg(reg::POWER, 0x0200));
        out.push(Step::WaitUs(50));
        out.push(Step::Reg(reg::POWER, 0xC3FA));
        out.push(Step::Reg(reg::FREQ_LO, plan.carrier_word as u16));
        out.push(Step::Reg(reg::FREQ_HI, (plan.carrier_word >> 16) as u16));
        out.push(Step::Reg(reg::DEVIATION, 0x050A));
        out.push(Step::Pa(base_pa));
        Ok(())
    }

    /// One tick of the slot clock. Cuts off at the slot end (the 79th tone's 160 ms) and writes the
    /// tone's gain when it moved. A tick before the start or after a stop writes nothing.
    pub fn tick(&mut self, now_ms: u32, out: &mut Log) {
        if !self.active || self.stop {
            return;
        }
        if now_ms >= self.start_ms + TONE_COUNT as u32 * SYMBOL_MS {
            self.stop_now(out);
            return;
        }
        let Some(tone) = ft8tx::tone_at(&self.tones, self.start_ms, now_ms) else {
            return;
        };
        let Some(plan) = self.plan else {
            return;
        };
        let Some(gain) = plan.gain(tone) else {
            return;
        };
        if self.last_gain != Some(gain) {
            out.push(Step::Reg(reg::TONE, u16::from(gain) << 8));
            self.last_gain = Some(gain);
        }
    }

    /// The user's stop: the same clean exit as the slot end.
    pub fn stop(&mut self, out: &mut Log) {
        self.stop_now(out);
    }

    /// Every exit: the bias 0 V and the tone off first, then the chip back to receive. A second
    /// start is accepted only after this ran.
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
    use crate::mock::{Ev, RecBus, RecHw, State};
    use ferrite_core::freq::{Freq10, mhz};
    use ferrite_core::ft8tx::Context;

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

    fn ok_ctx() -> Context {
        Context { tx_image: true, enabled: true, ..Context::default() }
    }

    fn req(t: &[u8; TONE_COUNT], ctx: Context) -> Req<'_> {
        Req { tones: t, offset: OFFSET, slope_milli_hz: 500, start_ms: 0, ctx }
    }

    /// The owner's flag and the first sequencer's own state both refuse a second start, before any
    /// action is written.
    #[test]
    fn a_second_start_is_refused_while_the_first_is_keyed() {
        let t = tones(T);
        let r = req(&t, ok_ctx());
        let p = ft8tx::plan(&r).unwrap();
        let mut f = Ft8::new();
        let mut up = Log::new();
        f.start(&r, &p, false, CHIP, BASE_PA, &mut up).unwrap();
        assert!(f.active());

        let mut out = Log::new();
        assert_eq!(f.start(&r, &p, true, CHIP, BASE_PA, &mut out), Err(Refusal::InProgress));
        assert!(out.is_empty(), "the refused start wrote {out:?}");

        let mut out = Log::new();
        assert_eq!(f.start(&r, &p, false, CHIP, BASE_PA, &mut out), Err(Refusal::InProgress));
        assert!(out.is_empty(), "the refused restart wrote {out:?}");
    }

    /// A conflict that appears after planning (here: the channel goes busy) is refused at start,
    /// before any action.
    #[test]
    fn a_conflict_after_planning_is_refused_at_start() {
        let t = tones(T);
        let planned = req(&t, ok_ctx());
        let p = ft8tx::plan(&planned).unwrap();
        let late = req(&t, Context { busy: true, ..ok_ctx() });
        let mut f = Ft8::new();
        let mut out = Log::new();
        assert_eq!(f.start(&late, &p, false, CHIP, BASE_PA, &mut out), Err(Refusal::Busy));
        assert!(out.is_empty(), "the refused start wrote {out:?}");
        assert!(!f.active());
    }

    /// The slot cuts off at the 79th tone's end, a user stop ends it at once, and a tick inside the
    /// slot writes the tone's gain once.
    #[test]
    fn cutoff_at_the_slot_end_and_on_user_stop() {
        let t = tones(T);
        let r = req(&t, ok_ctx());
        let p = ft8tx::plan(&r).unwrap();
        let mut f = Ft8::new();
        let mut up = Log::new();
        f.start(&r, &p, false, CHIP, BASE_PA, &mut up).unwrap();

        let mut first = Log::new();
        f.tick(0, &mut first);
        let gain0 = p.gain(t[0]).unwrap();
        assert!(first.iter().any(|s| matches!(s, Step::Reg(r, v) if *r == reg::TONE && *v == u16::from(gain0) << 8)),
            "the first tone's gain: {first:?}");

        let mut second = Log::new();
        f.tick(SYMBOL_MS, &mut second);
        let gain1 = p.gain(t[1]).unwrap();
        assert!(second.iter().any(|s| matches!(s, Step::Reg(r, v) if *r == reg::TONE && *v == u16::from(gain1) << 8)),
            "the second tone's gain: {second:?}");

        let mut end = Log::new();
        f.tick(TONE_COUNT as u32 * SYMBOL_MS, &mut end);
        assert!(end.iter().any(|s| matches!(s, Step::Pa(0))), "the slot end keys down: {end:?}");
        assert!(!f.active(), "the slot end releases the path");

        let mut f = Ft8::new();
        let mut up = Log::new();
        f.start(&r, &p, false, CHIP, BASE_PA, &mut up).unwrap();
        let mut stop = Log::new();
        f.stop(&mut stop);
        assert!(stop.iter().any(|s| matches!(s, Step::Pa(0))), "the user stop keys down: {stop:?}");
        assert!(!f.active());
    }

    /// Every failure ends unkeyed with the bias at 0 V: an injected action, a failed chip key and a
    /// stuck register read-back each leave the radio safe after the exit.
    #[test]
    fn every_failure_ends_unkeyed_with_the_bias_at_zero() {
        let t = tones(T);
        let r = req(&t, ok_ctx());
        let p = ft8tx::plan(&r).unwrap();

        for fail_at in [2usize, 5, 7] {
            let mut f = Ft8::new();
            let mut up = Log::new();
            f.start(&r, &p, false, CHIP, BASE_PA, &mut up).unwrap();
            let mut down = Log::new();
            f.stop_now(&mut down);

            let mut hw = RecHw::new();
            let mut bus = RecBus::new();
            let mut ex = Exec::new(&mut hw, &mut bus);
            ex.fail_at(fail_at);
            assert_eq!(ex.run(&up), Err(Fault::Injected), "fail_at {fail_at}");
            let mut ex = Exec::new(&mut hw, &mut bus);
            ex.run(&down).unwrap();
            drop(ex);
            let st = hw.check(&State::default());
            assert_eq!(st.pa, 0, "fail_at {fail_at}: the bias");
            assert_eq!(st.keyed, None, "fail_at {fail_at}: nothing keyed");
        }

        // A chip whose key read-back fails keys nothing and leaves the bias at 0 V.
        let mut f = Ft8::new();
        let mut up = Log::new();
        f.start(&r, &p, false, CHIP, BASE_PA, &mut up).unwrap();
        let mut down = Log::new();
        f.stop_now(&mut down);
        let mut hw = RecHw::new();
        hw.key_ok = false;
        let mut bus = RecBus::new();
        let mut ex = Exec::new(&mut hw, &mut bus);
        assert_eq!(ex.run(&up), Err(Fault::ChipKey(CHIP)));
        let mut ex = Exec::new(&mut hw, &mut bus);
        ex.run(&down).unwrap();
        drop(ex);
        let st = hw.check(&State::default());
        assert_eq!(st.pa, 0);
        assert_eq!(st.keyed, None);
        assert!(!hw.evs().iter().any(|&e| matches!(e, Ev::Key(_))));

        // A register read-back that disagrees fails the step, and the exit still zeroes the bias.
        let mut f = Ft8::new();
        let mut up = Log::new();
        f.start(&r, &p, false, CHIP, BASE_PA, &mut up).unwrap();
        let mut down = Log::new();
        f.stop_now(&mut down);
        let mut hw = RecHw::new();
        let mut bus = RecBus::new();
        bus.stuck = Some((reg::FREQ_LO, 0xFFFF));
        let mut ex = Exec::new(&mut hw, &mut bus);
        assert_eq!(ex.run(&up), Err(Fault::Spi(reg::FREQ_LO)));
        let mut ex = Exec::new(&mut hw, &mut bus);
        ex.run(&down).unwrap();
        drop(ex);
        assert_eq!(hw.check(&State::default()).pa, 0);
    }

    /// A second start is accepted only after a clean release, and writes nothing while the first is
    /// still keyed.
    #[test]
    fn a_second_start_needs_a_clean_release() {
        let t = tones(T);
        let r = req(&t, ok_ctx());
        let p = ft8tx::plan(&r).unwrap();
        let mut f = Ft8::new();
        let mut up = Log::new();
        f.start(&r, &p, false, CHIP, BASE_PA, &mut up).unwrap();

        let mut out = Log::new();
        assert_eq!(f.start(&r, &p, false, CHIP, BASE_PA, &mut out), Err(Refusal::InProgress));
        assert!(out.is_empty());

        let mut down = Log::new();
        f.stop_now(&mut down);
        let mut up2 = Log::new();
        assert!(f.start(&r, &p, false, CHIP, BASE_PA, &mut up2).is_ok());
        assert!(!up2.is_empty(), "the accepted start wrote nothing");
    }
}
