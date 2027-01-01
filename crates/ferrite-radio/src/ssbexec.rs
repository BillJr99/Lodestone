//! Host-only SSB executor: carry a [`ferrite_core::ssbtx::Log`] out on the recording mock, with
//! the failure injectors the bench cannot use. `cfg(test)`, so the firmware never links it.
//!
//! `ferrite_core::ssbtx` is a pure action list. This is the other half the host gap named
//! (`outputs/dispatch-1208/ssb-host-gap-1000.md`): which action reaches which register, pin, DAC
//! value or chip, and what an executor does when one of them fails. Six of the twelve missing
//! cases live here; the rest need a timer interrupt, a calibration fault or the firmware's safe
//! state and stay bench work.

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

/// Applies SSB actions to a radio and its BK4829 bus, in order, and records what it applied.
/// The tests drive it on the recording mock (`RecHw`, `RecBus`); the firmware does not link it.
pub struct Exec<'a, H: Hw, B: Bus> {
    hw: &'a mut H,
    bus: &'a mut B,
    /// The microphone chip's bus: a separate register bank from the transmitting chip's.
    bus2: &'a mut B,
    fail_at: Option<usize>,
    n: usize,
    /// The actions actually carried out, in order, for a test's assertions.
    pub applied: Vec<Step>,
}

impl<'a, H: Hw, B: Bus> Exec<'a, H, B> {
    pub fn new(hw: &'a mut H, bus: &'a mut B, bus2: &'a mut B) -> Self {
        Exec { hw, bus, bus2, fail_at: None, n: 0, applied: Vec::new() }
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
            Step::MicReg(r, v) => {
                self.bus2.write(r, v);
                if self.bus2.read(r) != v {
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
            // The step timer belongs to the firmware; the applied list keeps the order.
            Step::TimerStart => self.hw.log(b"ssb timer ", 1),
            Step::TimerStop => self.hw.log(b"ssb timer ", 0),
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mock::{Ev, RecBus, RecHw, State};
    use ferrite_core::path::Sel;
    use ferrite_core::ssbtx::{reg, val, KeyUp, Refusal, Sample, Ssb, LOG};
    use ferrite_core::txplan::Region;

    const REG30: u16 = 0xBFF1;

    fn key() -> KeyUp {
        KeyUp { region: Region::Us, dial_hz: 28_400_000, lsb: false, base_pa: 180, tx_chip: 1, mic_chip: 0 }
    }

    /// Gap case 1: no executor wiring. Replay the key-up and the exit through the bus and the
    /// pins, and check the register order, the 0 V before the timer off, and the chip put back.
    #[test]
    fn key_up_and_exit_reach_the_bus_in_order() {
        let mut s = Ssb::new();
        let k = key();
        let mut up = Log::new();
        s.key_up(&k, false, REG30, &mut up).unwrap();
        let mut down = Log::new();
        s.stop_now(&k, REG30, &mut down);

        let mut hw = RecHw::new();
        let mut bus = RecBus::new();
        let mut bus2 = RecBus::new();
        let mut ex = Exec::new(&mut hw, &mut bus, &mut bus2);
        ex.run(&up).unwrap();
        ex.run(&down).unwrap();
        drop(ex);

        let tx: Vec<u8> = bus.writes.iter().map(|w| w.0).collect();
        let mic: Vec<u8> = bus2.writes.iter().map(|w| w.0).collect();
        let first = |regs: &Vec<u8>, r: u8| regs.iter().position(|&x| x == r).unwrap();
        // The transmitting chip: out of receive, the PA muted, then the deviation field.
        assert!(first(&tx, reg::POWER) < first(&tx, reg::PA), "out of receive before the PA: {tx:?}");
        assert!(first(&tx, reg::PA) < first(&tx, reg::DEVIATION), "the PA before REG_40: {tx:?}");
        // The microphone chip: its own LDO and POWER, never the transmitting chip's.
        assert!(first(&mic, reg::LDO) < first(&mic, reg::POWER), "the mic LDO before its POWER: {mic:?}");
        assert!(!tx.contains(&reg::LDO), "the mic LDO never reached the transmitting chip: {tx:?}");
        assert_eq!(bus.last(reg::DEVIATION), Some(val::DEV_KEEP | val::DEV_EXPONENT << 8));
        // The exit restores the mic chip's saved register on the mic chip.
        assert_eq!(bus2.last(reg::POWER), Some(REG30), "the mic chip's saved POWER is restored");

        let pa0 = down.iter().position(|s| *s == Step::Pa(0)).unwrap();
        let timer = down.iter().position(|s| *s == Step::TimerStop).unwrap();
        assert!(pa0 < timer, "0 V before the timer off: {down:?}");
        let chips: Vec<&Step> =
            down.iter().filter(|&s| matches!(s, Step::ChipTx(_) | Step::ChipRx(_))).collect();
        assert_eq!(chips.last(), Some(&&Step::ChipRx(1)), "the keyed chip goes back last: {down:?}");
        assert_eq!(hw.check(&State::default()).keyed, None, "no chip left keyed");
    }

    /// Gap case 2: a register read-back that disagrees fails the step, and the exit still zeroes
    /// the bias.
    #[test]
    fn a_stuck_register_read_fails_the_step_and_the_exit_still_zeroes_the_bias() {
        let mut s = Ssb::new();
        let k = key();
        s.key_up(&k, false, REG30, &mut Log::new()).unwrap();
        let mut step = Log::new();
        s.step(Sample { pcm: 1_000, us: 1 }, 90, 130, &mut step);
        let written = step
            .iter()
            .find_map(|s| match s {
                Step::Reg(r, v) if *r == reg::DEVIATION => Some(*v),
                _ => None,
            })
            .expect("the step writes REG_40");

        let mut hw = RecHw::new();
        let mut bus = RecBus::new();
        let mut bus2 = RecBus::new();
        bus.stuck = Some((reg::DEVIATION, written ^ 0xFFFF));
        let r = {
            let mut ex = Exec::new(&mut hw, &mut bus, &mut bus2);
            ex.run(&step)
        };
        assert_eq!(r, Err(Fault::Spi(reg::DEVIATION)));
        assert_eq!(bus.last(reg::DEVIATION), Some(written), "the write happened before the read");

        let mut down = Log::new();
        s.stop_now(&k, REG30, &mut down);
        {
            let mut ex = Exec::new(&mut hw, &mut bus, &mut bus2);
            ex.run(&down).unwrap();
        }
        assert_eq!(hw.check(&State::default()).pa, 0, "the exit still zeroes the bias");
    }

    /// Gap case 3: a chip whose key read-back fails leaves the bias at 0 V and keys nothing.
    #[test]
    fn a_failed_chip_key_leaves_the_bias_at_zero_and_keys_nothing() {
        let mut s = Ssb::new();
        let k = key();
        let mut up = Log::new();
        s.key_up(&k, false, REG30, &mut up).unwrap();

        let mut hw = RecHw::new();
        hw.key_ok = false;
        let mut bus = RecBus::new();
        let mut bus2 = RecBus::new();
        let r = {
            let mut ex = Exec::new(&mut hw, &mut bus, &mut bus2);
            ex.run(&up)
        };
        assert_eq!(r, Err(Fault::ChipKey(1)));
        assert!(!hw.evs().iter().any(|&e| matches!(e, Ev::Key(_))), "no chip was keyed");
        assert_eq!(hw.check(&State::default()).pa, 0);

        let mut down = Log::new();
        s.stop_now(&k, REG30, &mut down);
        {
            let mut ex = Exec::new(&mut hw, &mut bus, &mut bus2);
            ex.run(&down).unwrap();
        }
        let st = hw.check(&State::default());
        assert_eq!(st.keyed, None, "the exit leaves nothing keyed");
        assert_eq!(st.pa, 0, "and the bias at 0 V");
    }

    /// Gap case 4: a failure part-way through the key-up rolls the mic route and the bias back
    /// clean. The 6th action (the 0 V write) is injected to fail.
    #[test]
    fn a_failure_mid_key_up_rolls_the_mic_route_and_bias_back_clean() {
        let mut s = Ssb::new();
        let k = key();
        let mut up = Log::new();
        s.key_up(&k, false, REG30, &mut up).unwrap();

        let mut hw = RecHw::new();
        let mut bus = RecBus::new();
        let mut bus2 = RecBus::new();
        let mut ex = Exec::new(&mut hw, &mut bus, &mut bus2);
        ex.fail_at(5);
        let r = ex.run(&up);
        assert_eq!(r, Err(Fault::Injected));
        assert_eq!(ex.applied.len(), 5, "the first five actions ran: {:?}", ex.applied);
        assert_eq!(ex.applied[3], Step::Sel(Sel::HfTx, true));
        assert_eq!(ex.applied[4], Step::ChipTx(1));

        let mut down = Log::new();
        s.stop_now(&k, REG30, &mut down);
        let exited = ex.run(&down);
        drop(ex);
        assert!(exited.is_ok());
        let st = hw.check(&State::default());
        assert_eq!(st.pa, 0, "the bias ends clean");
        assert_eq!(st.keyed, None, "no chip is left keyed");
        assert_eq!(bus2.last(reg::POWER), Some(REG30), "the mic chip's saved register is restored");
    }

    /// Gap case 5: the exit puts the transmitting chip back and leaves no second chip in TX.
    #[test]
    fn the_exit_puts_the_keyed_chip_back_and_leaves_no_second_chip_in_tx() {
        let mut s = Ssb::new();
        let k = key();
        let mut hw = RecHw::new();
        let mut bus = RecBus::new();
        let mut bus2 = RecBus::new();
        let mut up = Log::new();
        s.key_up(&k, false, REG30, &mut up).unwrap();
        let mut down = Log::new();
        s.stop_now(&k, REG30, &mut down);

        let mut ex = Exec::new(&mut hw, &mut bus, &mut bus2);
        ex.run(&up).unwrap();
        ex.run(&down).unwrap();
        drop(ex);
        let evs = hw.evs();
        let keys: Vec<&Ev> = evs.iter().filter(|&e| matches!(e, Ev::Key(_))).collect();
        let unkeys: Vec<&Ev> = evs.iter().filter(|&e| matches!(e, Ev::Unkey(_))).collect();
        assert_eq!(keys.as_slice(), [&Ev::Key(1)], "exactly the transmitting chip was keyed");
        assert_eq!(unkeys.as_slice(), [&Ev::Unkey(1)], "and it is the one put back");
        assert_eq!(hw.check(&State::default()).keyed, None);
    }

    /// Gap case 6: a full action log keeps its first fifteen actions and the newest, which is the
    /// failure record an operator reads.
    #[test]
    fn a_full_log_keeps_its_first_fifteen_and_the_newest_action() {
        let mut out = Log::new();
        for i in 0..20u8 {
            out.push(Step::Pa(i));
        }
        assert_eq!(out.len(), LOG);
        assert_eq!(out.first(), Some(&Step::Pa(0)));
        assert_eq!(out.last(), Some(&Step::Pa(19)));
        assert!(!out.iter().any(|s| *s == Step::Pa(15)), "the dropped actions are gone: {out:?}");
    }

    /// Gap case 7: a restart after a stall, without a full shutdown, is still refused by the
    /// latch, and writes nothing.
    #[test]
    fn a_restart_after_a_stall_without_a_shutdown_is_refused() {
        let mut s = Ssb::new();
        let k = key();
        s.key_up(&k, false, REG30, &mut Log::new()).unwrap();
        s.stall(&mut Log::new());
        let mut again = Log::new();
        assert_eq!(s.key_up(&k, false, REG30, &mut again), Err(Refusal::InProgress));
        assert!(again.is_empty(), "the refused restart wrote {again:?}");
        assert_eq!(s.bias(255), 0, "the latch holds the bias at 0 V");
    }

    /// Gap case 8: the stall latches then zeroes, so a step that was already in flight writes
    /// nothing and cannot put the bias back. The mock applies the two actions in order, which is
    /// the contract the interrupt's one critical section must keep.
    #[test]
    fn a_late_step_after_the_stall_writes_nothing_and_the_bias_stays_at_zero() {
        let mut s = Ssb::new();
        let k = key();
        let mut up = Log::new();
        s.key_up(&k, false, REG30, &mut up).unwrap();
        let mut rise = Log::new();
        s.step(Sample { pcm: 1_000, us: 1 }, 90, 130, &mut rise);
        assert!(rise.iter().any(|st| matches!(st, Step::Pa(v) if *v > 0)), "{rise:?}");
        let mut stall = Log::new();
        s.stall(&mut stall);
        let mut late = Log::new();
        s.step(Sample { pcm: 9_000, us: 2 }, 250, 200, &mut late);
        assert!(late.is_empty(), "the late step wrote {late:?}");

        let mut hw = RecHw::new();
        let mut bus = RecBus::new();
        let mut bus2 = RecBus::new();
        let raised = {
            let mut ex = Exec::new(&mut hw, &mut bus, &mut bus2);
            ex.run(&up).unwrap();
            ex.run(&rise).unwrap();
            drop(ex);
            hw.check(&State::default()).pa
        };
        assert!(raised > 0, "the running step raised the bias");
        let mut ex = Exec::new(&mut hw, &mut bus, &mut bus2);
        ex.run(&stall).unwrap();
        ex.run(&late).unwrap();
        drop(ex);
        assert_eq!(hw.check(&State::default()).pa, 0, "the stall's 0 V is the last bias write");
    }

    /// Gap case 11: a second sequencer is refused while the first is keyed, and accepted after
    /// the first has shut down. The owner of the transmit path supplies `path_keyed`.
    #[test]
    fn a_second_sequencer_is_refused_while_the_first_is_keyed() {
        let k = key();
        let mut first = Ssb::new();
        first.key_up(&k, false, REG30, &mut Log::new()).unwrap();
        let mut second = Ssb::new();
        let mut out = Log::new();
        assert_eq!(second.key_up(&k, true, REG30, &mut out), Err(Refusal::InProgress));
        assert!(out.is_empty(), "the refused key-up wrote {out:?}");

        // After the first has shut down, the path is free and the second is accepted.
        first.stop_now(&k, REG30, &mut Log::new());
        let mut again = Log::new();
        assert!(second.key_up(&k, false, REG30, &mut again).is_ok());
        assert!(!again.is_empty(), "the accepted key-up wrote nothing");
    }
}
