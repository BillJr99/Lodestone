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
use bk4829::Bus;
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
                // The mock's clock ticks in milliseconds; a sub-millisecond wait rounds up, so a 50 us
                // gap is at least 50 us and never a zero wait.
                let ms = us.div_ceil(1_000);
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
            // FT8 has no microphone chip: the shared action list carries the variant, this runner never
            // emits it.
            Step::MicReg(_, _) => {}
            Step::Mute(m) => self.hw.muted(m),
        }
        self.applied.push(s);
        Ok(())
    }
}

use crate::ft8seq::Seq as Ft8;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mock::{Ev, RecBus, RecHw, State};
    use bk4829::reg;
    use ferrite_core::freq::{Freq10, mhz};
    use ferrite_core::ft8tx::{self, Context, Refusal, Req, SYMBOL_MS, TONE_COUNT};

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

    fn gain_writes(log: &Log) -> Vec<u16> {
        log.iter().filter_map(|s| match s {
            Step::Reg(r, v) if *r == reg::TONE => Some(*v),
            _ => None,
        }).collect()
    }

    /// The owner's flag and the first sequencer's own state both refuse a second start, before any
    /// action is written.
    #[test]
    fn a_second_start_is_refused_while_the_first_is_keyed() {
        let t = tones(T);
        let r = req(&t, ok_ctx());
        let mut f = Ft8::new();
        let mut up = Log::new();
        f.start(&r, false, CHIP, BASE_PA, &mut up).unwrap();
        assert!(f.active());

        let mut out = Log::new();
        assert_eq!(f.start(&r, true, CHIP, BASE_PA, &mut out), Err(Refusal::InProgress));
        assert!(out.is_empty(), "the refused start wrote {out:?}");

        let mut out = Log::new();
        assert_eq!(f.start(&r, false, CHIP, BASE_PA, &mut out), Err(Refusal::InProgress));
        assert!(out.is_empty(), "the refused restart wrote {out:?}");
    }

    /// A conflict that appears after planning (here: the channel goes busy) is refused at start,
    /// before any action.
    #[test]
    fn a_conflict_after_planning_is_refused_at_start() {
        let t = tones(T);
        // the same request plans when it is not busy
        ft8tx::plan(&req(&t, ok_ctx())).unwrap();
        let late = req(&t, Context { busy: true, ..ok_ctx() });
        let mut f = Ft8::new();
        let mut out = Log::new();
        assert_eq!(f.start(&late, false, CHIP, BASE_PA, &mut out), Err(Refusal::Busy));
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
        f.start(&r, false, CHIP, BASE_PA, &mut up).unwrap();

        let first = f.tick(0);
        let gain0 = p.gain(t[0]).unwrap();
        assert_eq!(gain_writes(&first), [u16::from(gain0) << 8], "the first tone's gain: {first:?}");

        let second = f.tick(SYMBOL_MS);
        let gain1 = p.gain(t[1]).unwrap();
        assert_eq!(gain_writes(&second), [u16::from(gain1) << 8], "the second tone's gain: {second:?}");

        let end = f.tick(TONE_COUNT as u32 * SYMBOL_MS);
        assert!(end.iter().any(|s| matches!(s, Step::Pa(0))), "the slot end keys down: {end:?}");
        assert!(!f.active(), "the slot end releases the path");

        let mut f = Ft8::new();
        let mut up = Log::new();
        f.start(&r, false, CHIP, BASE_PA, &mut up).unwrap();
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

        for fail_at in [2usize, 5, 7] {
            let mut f = Ft8::new();
            let mut up = Log::new();
            f.start(&r, false, CHIP, BASE_PA, &mut up).unwrap();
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
        f.start(&r, false, CHIP, BASE_PA, &mut up).unwrap();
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
        f.start(&r, false, CHIP, BASE_PA, &mut up).unwrap();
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
        let mut f = Ft8::new();
        let mut up = Log::new();
        f.start(&r, false, CHIP, BASE_PA, &mut up).unwrap();

        let mut out = Log::new();
        assert_eq!(f.start(&r, false, CHIP, BASE_PA, &mut out), Err(Refusal::InProgress));
        assert!(out.is_empty());

        let mut down = Log::new();
        f.stop_now(&mut down);
        let mut up2 = Log::new();
        assert!(f.start(&r, false, CHIP, BASE_PA, &mut up2).is_ok());
        assert!(!up2.is_empty(), "the accepted start wrote nothing");
    }

    /// L2: a tick writes the tone's gain exactly once, and a tick on the same tone writes nothing.
    /// A duplicated `out.push` would fail the count.
    #[test]
    fn a_tick_writes_the_gain_exactly_once() {
        let t = tones(T);
        let r = req(&t, ok_ctx());
        let p = ft8tx::plan(&r).unwrap();
        let mut f = Ft8::new();
        f.start(&r, false, CHIP, BASE_PA, &mut Log::new()).unwrap();

        let out = f.tick(0);
        assert_eq!(gain_writes(&out), [u16::from(p.gain(t[0]).unwrap()) << 8],
            "one gain write for the first tone: {out:?}");
        let same = f.tick(SYMBOL_MS / 2);
        assert!(same.is_empty(), "the same tone writes nothing: {same:?}");
        let next = f.tick(SYMBOL_MS);
        assert_eq!(gain_writes(&next), [u16::from(p.gain(t[1]).unwrap()) << 8],
            "one gain write for the second tone: {next:?}");
    }

    /// The early tick: the Radio task's first tick can land anywhere in the first 160 ms symbol, and it writes
    /// that symbol's gain at once, so the carrier is never left at the previous level.
    #[test]
    fn the_first_tick_writes_the_first_gain() {
        let t = tones(T);
        let r = req(&t, ok_ctx());
        let p = ft8tx::plan(&r).unwrap();
        for at in [0u32, 1, 80, 159] {
            let mut f = Ft8::new();
            f.start(&r, false, CHIP, BASE_PA, &mut Log::new()).unwrap();
            let out = f.tick(at);
            assert_eq!(gain_writes(&out), [u16::from(p.gain(t[0]).unwrap()) << 8], "at {at} ms: {out:?}");
        }
    }

    /// H1 (lode-ft8s3-review): the slot clock's zero is the time of key-up, not the slot-relative start. A firmware
    /// that has been on for 300 s keys at its uptime and ticks with the uptime; the first tick must write the first
    /// tone, not end the slot.
    #[test]
    fn the_slot_clock_starts_at_key_up_not_at_zero() {
        let t = tones(T);
        let r = req(&t, ok_ctx());
        let p = ft8tx::plan(&r).unwrap();
        let uptime = 300_000u32;
        let mut f = Ft8::new();
        f.start_at(&r, uptime, false, CHIP, BASE_PA, &mut Log::new()).unwrap();
        let out = f.tick(uptime);
        assert_eq!(gain_writes(&out), [u16::from(p.gain(t[0]).unwrap()) << 8],
            "the first tick at the key-up time writes the first tone: {out:?}");
        assert!(f.active(), "a radio on for over a slot does not end at once");
    }

    /// L4: a whole slot's gain changes all reach the caller. `tick` returns a fresh `Log`, so a
    /// caller that applies each tick's log cannot overflow the 16-step `Log`.
    #[test]
    fn a_whole_slots_gain_steps_all_reach_the_caller() {
        let t = tones(T);
        let r = req(&t, ok_ctx());
        let p = ft8tx::plan(&r).unwrap();
        let mut f = Ft8::new();
        f.start(&r, false, CHIP, BASE_PA, &mut Log::new()).unwrap();

        let mut writes = 0;
        for i in 0..TONE_COUNT as u32 {
            writes += gain_writes(&f.tick(i * SYMBOL_MS)).len();
        }
        let mut want = 0;
        let mut last = None;
        for &tone in t.iter() {
            let g = p.gain(tone).unwrap();
            if last != Some(g) {
                want += 1;
                last = Some(g);
            }
        }
        assert_eq!(writes, want, "every gain change reaches the caller");
    }

    /// L5: a slot clock that wraps mid-slot still cuts off on time. The planner refuses a start
    /// later than one second, so the test sets the sequencer's clock directly to a start near the
    /// wrap and ticks one step past the slot end, wrapping past zero.
    #[test]
    fn a_clock_wrap_mid_slot_still_cuts_off_on_time() {
        let t = tones(T);
        let r = req(&t, ok_ctx());
        let p = ft8tx::plan(&r).unwrap();
        let mut f = Ft8::new();
        f.active = true;
        f.stop = false;
        f.plan = Some(p);
        f.tones = t;
        f.start_ms = u32::MAX - 1_000;
        f.chip = CHIP;
        f.base_pa = BASE_PA;

        let at = f.start_ms.wrapping_add(TONE_COUNT as u32 * SYMBOL_MS).wrapping_add(1);
        let out = f.tick(at);
        assert!(!f.active, "the wrap does not keep the path keyed");
        assert!(out.iter().any(|s| matches!(s, Step::Pa(0))), "the exit keys down: {out:?}");
    }
}
