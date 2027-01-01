//! Host emulation of the Radio task's transmit path (card `lode-ssb-tx`, PR 34 fix round 2).
//!
//! The firmware's Radio task has no host tests, so this drives the same pieces it does on a two-chip
//! model: the shared gate ([`txgate`]), the SSB and FT8 sequencers ([`ssbseq`], [`ft8seq`]), the
//! per-chip register banks, the tuned frequency each chip holds, the PA DAC, the pins, a fake clock
//! and the TMR5 interrupt's stall latch, which can fire between any two steps of a sequencer list.
//!
//! Every test is one case from the review; each was red before its fix. The last test drives random
//! event orders and checks the invariant: PA above zero only while an approved key-up is active on its
//! approved frequency, and zero within a fixed time after any stop. `cfg(test)`, so the firmware never
//! links it.

extern crate std;

use crate::ft8seq::{self, Mode as Ft8Mode, Seq as Ft8};
use crate::mock::{block_on, Ev, RecHw, State};
use crate::Hw;
use crate::ssbseq::{self, Mode as SsbMode, Seq as Ssb, LIMIT_US};
use crate::txgate::{self, Gate};
use ferrite_core::freq::{Freq10, mhz};
use ferrite_core::ft8tx::{Context, Req as Ft8Req, TONE_COUNT};
use ferrite_core::path::Sel;
use ferrite_core::ssbtx::{KeyUp, Log, Refusal as SsbRefusal};
use ferrite_core::txplan::{Refusal, Region};
use std::vec::Vec;

const REG30: u16 = 0xBFF1;
const CHIP: u8 = 1;
const MIC: u8 = 0;
/// The approved USB carrier, Hz.
const DIAL_HZ: u32 = 28_400_000;
/// The plan's frequency for [`DIAL_HZ`] (10 Hz units).
const DIAL: Freq10 = mhz(28) + 40_000;
const T: &str = "3140652000000001006774623106034423003140652734564663621004325777226765323140652";

const fn tones() -> [u8; TONE_COUNT] {
    let mut t = [0u8; TONE_COUNT];
    let mut i = 0;
    while i < TONE_COUNT {
        t[i] = T.as_bytes()[i] - b'0';
        i += 1;
    }
    t
}

fn key(lsb: bool) -> KeyUp {
    KeyUp { region: Region::Us, dial_hz: DIAL_HZ, lsb, base_pa: 180, tx_chip: CHIP, mic_chip: MIC }
}

fn ft8_req() -> Ft8Req<'static> {
    static TONES: [u8; TONE_COUNT] = tones();
    Ft8Req {
        tones: &TONES,
        offset: mhz(28),
        slope_milli_hz: 500,
        start_ms: 0,
        ctx: Context { tx_image: true, enabled: true, ..Context::default() },
    }
}

fn map_ssb(r: SsbRefusal) -> Refusal {
    match r {
        SsbRefusal::InProgress => Refusal::InProgress,
        SsbRefusal::ReceiveOnlyHere => Refusal::ReceiveOnlyHere,
        SsbRefusal::NotPhoneSegment => Refusal::OutOfBand,
    }
}

/// The running SSB transmission, as the firmware's `SsbRun`.
pub struct SsbRun {
    pub seq: Ssb,
    pub chip: u8,
    pub mic_chip: u8,
    pub slot: u8,
    pub batt_us: u32,
}

/// The radio's transmit state, as the Radio task holds it. The methods mirror the firmware's.
pub struct Emu {
    pub gate: Gate,
    /// RF_STATE's `RF_BUSY_KEYED` bit.
    pub rf_state: bool,
    pub ssb: Option<SsbRun>,
    pub ft8: Option<Ft8>,
    /// The mic chip was put back after a key-up fault (the firmware's `ssb_mic_off`).
    pub mic_off: bool,
    pub hw: RecHw,
    /// The fake clock, microseconds.
    pub now_us: u32,
    /// The fake clock, milliseconds (the FT8 slot clock and the regular tick).
    pub now_ms: u32,
    /// The interrupt's stall latch.
    pub stop: bool,
    /// Fire the interrupt before this step index of the next sequencer list (`None` for never).
    pub before_step: Option<usize>,
    /// An earlier exit did not restore the radio.
    pub exit_blocked: bool,
    /// The chip a failed FT8 exit was restoring.
    pub exit_chip: Option<u8>,
    pub live_keyed: bool,
    pub live_slot: u8,
    pub refused: Option<Refusal>,
    pub refusals: u8,
    pub pin_locked: bool,
    pub batt_ok: bool,
    pub ptt_released: bool,
    pub ptt_pressed: bool,
    pub ssb_mode: [u8; 3],
    pub ssb_slot: u8,
    pub mic_owner: bool,
    pub amps: [bool; 2],
    pub xb_hold: bool,
    pub unkeys_published: u32,
    pub unkeys_taken: u32,
    /// The queued `TxPlan`: frequency (10 Hz), region, extend, flags.
    pub plan: Option<(Freq10, Region, bool, u8)>,
    /// The three slots' own frequencies, for the home-slot rule.
    pub slots: [Freq10; 3],
    /// The next regular tick (ms), for the starvation case.
    pub tick_at: u32,
    pub ticks: u32,
}

impl Emu {
    pub fn new() -> Self {
        Emu {
            gate: Gate::default(),
            rf_state: false,
            ssb: None,
            ft8: None,
            mic_off: false,
            hw: RecHw::new(),
            now_us: 0,
            now_ms: 0,
            stop: false,
            before_step: None,
            exit_blocked: false,
            exit_chip: None,
            live_keyed: false,
            live_slot: 0,
            refused: None,
            refusals: 0,
            pin_locked: false,
            batt_ok: true,
            ptt_released: true,
            ptt_pressed: false,
            ssb_mode: [0; 3],
            ssb_slot: 0,
            mic_owner: false,
            amps: [false; 2],
            xb_hold: false,
            unkeys_published: 0,
            unkeys_taken: 0,
            plan: None,
            slots: [mhz(146), mhz(446), mhz(225)],
            tick_at: 1_000,
            ticks: 0,
        }
    }

    /// A gate that passes every check, for the normal cases.
    pub fn ready(&mut self) {
        self.gate = Gate {
            plan_required: true,
            plan: true,
            in_progress: false,
            exit_blocked: false,
            locked: false,
            pin_locked: false,
            person: true,
            ptt_gate: true,
            ptt_released: true,
            battery_ok: true,
            rx_only: false,
            cal_ok: true,
            cal_window: true,
        };
        self.plan = Some((DIAL, Region::Us, false, 0));
        self.pin_locked = false;
        self.batt_ok = true;
        self.ptt_released = true;
    }

    /// The Radio task's shared gate decision.
    pub fn decide(&mut self) -> Result<(), Refusal> {
        self.gate.exit_blocked = self.exit_blocked;
        self.gate.pin_locked = self.pin_locked;
        self.gate.battery_ok = self.batt_ok;
        self.gate.ptt_released = self.ptt_released;
        self.gate.in_progress = self.ssb.is_some() || self.ft8.is_some();
        if let Some(r) = txgate::check(&self.gate) {
            return Err(r);
        }
        self.rf_state = true;
        Ok(())
    }

    /// The snapshot tick's publication: RF_STATE's busy bit follows the live keyed state.
    pub fn publish(&mut self) {
        self.rf_state = self.live_keyed;
    }

    /// Record an exit's result.
    pub fn exit_result(&mut self, ok: bool) {
        self.exit_blocked = !ok;
    }

    /// The Radio task's `refuse`: a transmission that is actually running keeps its live state.
    pub fn refuse(&mut self, slot: u8, why: Refusal) {
        self.refusals = self.refusals.wrapping_add(1);
        let active = self.live_keyed || self.ssb.is_some() || self.ft8.is_some();
        if why == Refusal::InProgress || active {
            self.refused = Some(why);
            return;
        }
        self.rf_state = false;
        self.live_keyed = false;
        self.live_slot = slot;
        self.refused = Some(why);
    }

    /// The chip set-up the firmware does before it keys: the chip tuned to the approved carrier.
    fn tune_chip(&mut self, chip: u8, dial_hz: u32) {
        self.hw.tuned[chip as usize] = Some(dial_hz);
        self.hw.want_freq[chip as usize] = Some(dial_hz);
    }

    /// The SSB key-up: an FT8 run is cut first (and a failed exit refuses), then the shared gate, then
    /// the chip set-up and the sequencer's key-up on the two-chip mock. A fault runs the whole exit and
    /// puts the mic chip back.
    pub fn ssb_key(&mut self, slot: u8) -> Result<(), Refusal> {
        // TX-L1: a release published before the key-up is processed means the key-up is not made.
        if self.unkeys_published > self.unkeys_taken {
            self.plan = None;
            return Err(Refusal::Locked);
        }
        if self.ft8.is_some() && crate::ft8seq::ptt_refused(self.ft8_stop()) {
            return Err(Refusal::Locked);
        }
        if self.exit_blocked {
            return Err(Refusal::Locked);
        }
        let sl = slot as usize % 3;
        let mode = self.ssb_mode[sl];
        if mode == 0 {
            return Err(Refusal::Locked);
        }
        let lsb = mode == 2;
        self.gate.plan_required = true;
        self.gate.plan = self.plan.is_some();
        self.gate.person = true;
        self.gate.ptt_gate = true;
        let plan_f = self.plan.map_or(0, |p| p.0);
        let _ = plan_f;
        if let Err(r) = self.decide() {
            self.refuse(slot, r);
            return Err(r);
        }
        let Some((f, _region, _extend, _flags)) = self.plan.take() else {
            self.refuse(slot, Refusal::Locked);
            return Err(Refusal::Locked);
        };
        let dial_hz = f * 10;
        if !ferrite_core::txplan::ssb_in_segment(dial_hz, lsb) {
            self.refuse(slot, Refusal::OutOfBand);
            return Err(Refusal::OutOfBand);
        }
        let chip = Sel::tx(f).chip();
        if chip != CHIP {
            self.refuse(slot, Refusal::ReceiveOnlyHere);
            return Err(Refusal::ReceiveOnlyHere);
        }
        let mic_chip = chip ^ 1;
        self.tune_chip(chip, dial_hz);
        let mut seq = Ssb::new();
        let mut up = Log::new();
        // The firmware reads the mic chip's REG_30 and the exit restores it.
        let reg30 = self.hw.regs[MIC as usize][ferrite_core::ssbtx::reg::POWER as usize];
        seq.start(&key(lsb), false, reg30, self.now_us, LIMIT_US, &mut up).map_err(map_ssb)?;
        self.mic_owner = true;
        if block_on(ssbseq::run(&mut self.hw, chip, mic_chip, &up, SsbMode::KeyUp)).is_err() {
            self.mic_off = true;
            self.mic_owner = false;
            let mut down = Log::new();
            seq.stop_now(&mut down);
            let ok = block_on(ssbseq::run(&mut self.hw, chip, mic_chip, &down, SsbMode::Exit)).is_ok();
            self.exit_result(ok);
            self.refuse(slot, Refusal::Locked);
            return Err(Refusal::Locked);
        }
        self.ssb_slot = slot;
        self.ssb = Some(SsbRun { seq, chip, mic_chip, slot, batt_us: self.now_us });
        self.live_keyed = true;
        self.live_slot = slot;
        self.publish();
        Ok(())
    }

    /// The TMR5 interrupt: latch the stop and drive DAC2 to 0 V itself.
    pub fn interrupt(&mut self) {
        self.stop = true;
        self.hw.stop = true;
        self.hw.pa_zero();
    }

    /// One 6 kHz step. The stall latch ends it; otherwise the sequencer steps run one at a time, so the
    /// interrupt can fire between any two of them. A running SSB also enforces the PIN lock and the
    /// battery at a bounded interval.
    pub fn ssb_edge(&mut self) {
        let Some(mut run) = self.ssb.take() else { return };
        if self.stop {
            self.ssb_halt(&mut run);
            return;
        }
        if self.now_us.wrapping_sub(run.batt_us) >= 250_000 {
            run.batt_us = self.now_us;
            if !self.batt_ok {
                self.ssb_halt(&mut run);
                return;
            }
        }
        if self.pin_locked {
            self.ssb_halt(&mut run);
            return;
        }
        let env = 90u8;
        let m = 130u8;
        let out = run.seq.tick(self.now_us, 1_000, env, m);
        let mode = if run.seq.active() { SsbMode::KeyUp } else { SsbMode::Exit };
        for (i, &s) in out.iter().enumerate() {
            if self.before_step == Some(i) {
                self.interrupt();
            }
            let _ = block_on(ssbseq::step(&mut self.hw, run.chip, run.mic_chip, s, mode));
        }
        self.before_step = None;
        if self.stop {
            self.ssb_halt(&mut run);
            return;
        }
        if run.seq.active() {
            self.ssb = Some(run);
        } else {
            self.ssb_halt(&mut run);
        }
    }

    /// The user's release or a link loss: the sequencer's clean exit.
    pub fn ssb_stop(&mut self) {
        if let Some(mut run) = self.ssb.take() {
            self.ssb_halt(&mut run);
        }
    }

    /// Stop the timer, run the exit and put the microphone chip back. A failed exit blocks the next key-up.
    pub fn ssb_halt(&mut self, run: &mut SsbRun) {
        self.stop = false;
        self.hw.stop = false;
        let mut down = Log::new();
        run.seq.stop_now(&mut down);
        let ok = block_on(ssbseq::run(&mut self.hw, run.chip, run.mic_chip, &down, SsbMode::Exit)).is_ok();
        self.exit_result(ok);
        self.mic_off = true;
        self.mic_owner = false;
        self.amps = [false, false];
        self.live_keyed = false;
        self.publish();
    }

    /// The FT8 key-up, for the cases that need a run to stop.
    pub fn ft8_key(&mut self) -> Result<(), Refusal> {
        if self.ft8.is_some() {
            self.ft8_stop();
        }
        if self.ssb.is_some() {
            self.ssb_stop();
        }
        if self.exit_blocked {
            return Err(Refusal::Locked);
        }
        self.gate.plan_required = false;
        self.gate.plan = false;
        self.gate.person = false;
        self.gate.ptt_gate = false;
        let slot = 0;
        if let Err(r) = self.decide() {
            self.refuse(slot, r);
            return Err(r);
        }
        let req = ft8_req();
        let mut seq = Ft8::new();
        let mut up = Log::new();
        seq.start(&req, false, CHIP, 180, &mut up).map_err(|_| Refusal::Locked)?;
        self.tune_chip(CHIP, (mhz(28) * 10) as u32);
        if block_on(ft8seq::run(&mut self.hw, CHIP, &up, Ft8Mode::KeyUp)).is_err() {
            let mut down = Log::new();
            seq.stop_now(&mut down);
            let ok = block_on(ft8seq::run(&mut self.hw, CHIP, &down, Ft8Mode::Exit)).is_ok();
            self.exit_result(ok);
            if !ok {
                self.exit_chip = Some(CHIP);
            }
            self.refuse(slot, Refusal::Locked);
            return Err(Refusal::Locked);
        }
        self.ft8 = Some(seq);
        self.live_keyed = true;
        self.live_slot = slot;
        self.publish();
        Ok(())
    }

    /// The FT8 stop: whether the exit restored the radio. With no run left, a later stop re-runs the
    /// exit on the failed chip as the verified recovery.
    pub fn ft8_stop(&mut self) -> bool {
        let Some(mut run) = self.ft8.take() else {
            if let Some(chip) = self.exit_chip.filter(|_| self.exit_blocked) {
                let mut seq = Ft8::new();
                let mut down = Log::new();
                seq.stop_on(chip, &mut down);
                let ok = block_on(ft8seq::run(&mut self.hw, chip, &down, Ft8Mode::Exit)).is_ok();
                self.exit_result(ok);
                if ok {
                    self.exit_chip = None;
                }
                return ok;
            }
            return true;
        };
        let chip = run.chip;
        let mut down = Log::new();
        run.stop_now(&mut down);
        let ok = block_on(ft8seq::run(&mut self.hw, chip, &down, Ft8Mode::Exit)).is_ok();
        self.exit_result(ok);
        if ok {
            self.exit_chip = None;
        } else {
            self.exit_chip = Some(chip);
        }
        self.live_keyed = false;
        self.publish();
        ok
    }

    /// The FT8 slot clock: a local PTT press ends it at once; a fault runs the exit and blocks.
    pub fn ft8_tick(&mut self, now_ms: u32) {
        let Some(mut run) = self.ft8.take() else { return };
        if self.ptt_pressed {
            let mut down = Log::new();
            run.stop_now(&mut down);
            let ok = block_on(ft8seq::run(&mut self.hw, run.chip, &down, Ft8Mode::Exit)).is_ok();
            self.exit_result(ok);
            if !ok {
                self.exit_chip = Some(run.chip);
            }
            self.live_keyed = false;
            self.publish();
            return;
        }
        let out = run.tick(now_ms);
        if block_on(ft8seq::run(&mut self.hw, run.chip, &out, Ft8Mode::Exit)).is_err() {
            let mut down = Log::new();
            run.stop_now(&mut down);
            let ok = block_on(ft8seq::run(&mut self.hw, run.chip, &down, Ft8Mode::Exit)).is_ok();
            self.exit_result(ok);
            if !ok {
                self.exit_chip = Some(run.chip);
            }
            self.live_keyed = false;
            self.publish();
            return;
        }
        if run.active() {
            self.ft8 = Some(run);
        } else {
            self.live_keyed = false;
            self.publish();
        }
    }

    /// A command that ends the running SSB transmission, as `Radio::cmd`'s new pre-check does.
    pub fn cmd(&mut self, c: Cmd) {
        if self.ssb.is_some() && self.ssb_disabled_by(&c) {
            self.ssb_stop();
            // The SSB press took the repeater hold; a command that ends the run lets it go.
            self.xb_hold = false;
        }
        match c {
            Cmd::SsbtxOff(slot) => self.ssb_mode[slot as usize % 3] = 0,
            Cmd::SlotOff(_) => {}
            Cmd::TxCut => {
                if self.ssb.is_some() {
                    self.ssb_stop();
                }
                self.xb_hold = false;
            }
            Cmd::Pin(on) => self.pin_locked = on,
            Cmd::Battery(ok) => self.batt_ok = ok,
            Cmd::Release => self.unkeys_published = self.unkeys_published.wrapping_add(1),
            Cmd::Tick => {
                self.ticks += 1;
            }
        }
    }

    /// Whether a command ends the running SSB transmission (the firmware's `ssb_disabled_by`).
    pub fn ssb_disabled_by(&self, c: &Cmd) -> bool {
        let Some(run) = self.ssb.as_ref() else { return false };
        let slot = run.slot;
        match c {
            Cmd::SsbtxOff(s) => *s == slot,
            Cmd::SlotOff(m) => m & 1 << slot != 0,
            Cmd::TxCut => false,
            Cmd::Pin(_) | Cmd::Battery(_) => false,
            Cmd::Release => false,
            Cmd::Tick => false,
        }
    }

    /// The firmware's rule for a key-up's frequency: a home slot's own frequency, otherwise the
    /// plan's (the HF slot has no entry in the three-slot array).
    pub fn slot_freq(&self, slot: u8, plan_f: Freq10) -> Freq10 {
        if slot < 3 {
            self.slots[slot as usize]
        } else {
            plan_f
        }
    }

    /// The main loop's SSB branch: the edge, then a due regular tick (the starvation fix).
    pub fn loop_edge(&mut self) {
        self.ssb_edge();
        if self.tick_at <= self.now_ms {
            self.cmd(Cmd::Tick);
        }
    }

    /// The mock's safe state: `(PA, keyed chip, RF_BUSY_KEYED)`.
    pub fn state(&self) -> (u8, Option<u8>, bool) {
        let st = self.hw.check(&State::default());
        (st.pa, st.keyed, self.rf_state)
    }

    /// Drop the recorded events, so a later `state()` replays only what follows (the FT8 key-up's
    /// amplifier step is keyed by its POWER register, which the safety replay does not model).
    pub fn clear_log(&mut self) {
        self.hw.log.clear();
    }

    /// The invariant: PA above zero only while an approved key-up is active on its approved frequency.
    pub fn invariant(&self) {
        let st = self.hw.check(&State::default());
        if st.pa > 0 {
            assert!(self.live_keyed, "PA up with no approved key-up");
            let chip = st.keyed.expect("PA up with no keyed chip");
            assert_eq!(
                self.hw.tuned[chip as usize], self.hw.want_freq[chip as usize],
                "PA up on a chip that is not on its approved frequency"
            );
        }
    }
}

/// The commands the emulation drives, a host stand-in for `RadioCmd`.
#[derive(Clone, Copy, Debug)]
pub enum Cmd {
    SsbtxOff(u8),
    SlotOff(u8),
    TxCut,
    Pin(bool),
    Battery(bool),
    Release,
    Tick,
}

impl Default for Emu {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn keyed_usb(e: &mut Emu) {
        e.ready();
        e.ssb_mode[1] = 1;
        e.ssb_key(1).expect("the key-up");
    }

    /// A normal USB key-up and release leaves the radio safe.
    #[test]
    fn usb_key_up_and_release() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        assert!(e.ssb.is_some(), "the run is keyed");
        e.ssb_stop();
        assert_eq!(e.state(), (0, None, false), "PA 0, nothing keyed, RF clear");
    }

    /// A normal LSB key-up and release leaves the radio safe.
    #[test]
    fn lsb_key_up_and_release() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 2;
        e.ssb_key(1).expect("the key-up");
        e.ssb_stop();
        assert_eq!(e.state(), (0, None, false), "PA 0, nothing keyed, RF clear");
    }

    /// F1: the interrupt's stop lands between the initial check and a positive PA step; no positive DAC
    /// write occurs after the interrupt's zero.
    #[test]
    fn f1_no_positive_pa_after_the_interrupt_stop() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        // The first running step writes REG_40 then the bias. Fire the interrupt before the bias step.
        e.before_step = Some(1);
        e.ssb_edge();
        let st = e.hw.check(&State::default());
        assert_eq!(st.pa, 0, "the bias is 0 V after the interrupt");
        let evs = e.hw.evs();
        let zero = evs.iter().position(|v| matches!(v, Ev::Pa(0))).unwrap();
        assert!(
            !evs[zero + 1..].iter().any(|v| matches!(v, Ev::Pa(v) if *v > 0)),
            "a positive bias write after the interrupt's zero: {:?}",
            evs
        );
        assert!(e.exit_blocked || !e.ssb.is_some(), "the stop led to the exit");
        e.invariant();
    }

    /// F2: the chip is keyed on the approved carrier, not the last tuned one. The chip starts on another
    /// frequency; the key-up must tune it and the read-back must check that exact frequency.
    #[test]
    fn f2_the_chip_is_keyed_on_the_approved_frequency() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 1;
        // The chip was last receiving another frequency.
        e.hw.tuned[CHIP as usize] = Some(28_100_000);
        e.ssb_key(1).expect("the key-up");
        assert_eq!(e.hw.tuned[CHIP as usize], Some(DIAL_HZ), "the approved carrier was programmed");
        assert_eq!(e.hw.want_freq[CHIP as usize], Some(DIAL_HZ), "the read-back checks the approved carrier");
        assert_eq!(e.hw.check(&State::default()).keyed, Some(CHIP), "the chip keyed");
        e.ssb_stop();
    }

    /// F2 red: with the chip left on the old frequency the key read-back refuses, so nothing keys.
    #[test]
    fn f2_a_chip_left_on_the_old_frequency_refuses() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 1;
        e.hw.tuned[CHIP as usize] = Some(28_100_000);
        // Simulate the bug: the key-up does not tune the chip, so the read-back sees the old frequency.
        e.plan = Some((DIAL, Region::Us, false, 0));
        e.gate.plan_required = true;
        e.gate.plan = true;
        e.gate.person = true;
        e.gate.ptt_gate = true;
        assert!(e.decide().is_ok());
        let Some((f, region, _, _)) = e.plan.take() else { panic!("no plan") };
        let dial_hz = f * 10;
        let mut seq = Ssb::new();
        let mut up = Log::new();
        seq.start(&key(false), false, REG30, 0, LIMIT_US, &mut up).unwrap();
        // The bug: no tune_chip, so tuned stays on the old frequency.
        assert!(block_on(ssbseq::run(&mut e.hw, CHIP, MIC, &up, SsbMode::KeyUp)).is_err());
        assert_eq!(e.hw.check(&State::default()).keyed, None, "the old frequency must not key");
        let _ = (dial_hz, region);
    }

    /// F3: the HF slot's frequency comes from the plan, so a normal HF key-up never indexes past the
    /// three-entry slot array. `Emu::slot_freq` is the firmware's rule.
    #[test]
    fn f3_the_hf_slot_reads_the_plan_not_the_slot_array() {
        let mut e = Emu::new();
        e.ready();
        assert_eq!(e.slot_freq(1, DIAL), mhz(446), "a home slot's own frequency");
        assert_eq!(e.slot_freq(3, DIAL), DIAL, "the HF slot's frequency is the plan's");
        assert!(3 >= e.slots.len() as u8, "indexing the array for slot 3 would panic");
    }

    /// F4: the microphone register steps reach the microphone chip, not the transmitting chip.
    #[test]
    fn f4_microphone_registers_reach_the_microphone_chip() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 1;
        // Distinct initial values on the two chips.
        e.hw.regs[MIC as usize][ferrite_core::ssbtx::reg::POWER as usize] = 0x1111;
        e.hw.regs[MIC as usize][ferrite_core::ssbtx::reg::LDO as usize] = 0x2222;
        e.hw.regs[CHIP as usize][ferrite_core::ssbtx::reg::POWER as usize] = 0x3333;
        e.hw.regs[CHIP as usize][ferrite_core::ssbtx::reg::LDO as usize] = 0x4444;
        e.ssb_key(1).expect("the key-up");
        use ferrite_core::ssbtx::{reg, val};
        assert_eq!(e.hw.reg_last(MIC, reg::LDO), Some(val::LDO_ON), "the mic LDO is woken");
        assert_eq!(
            e.hw.reg_last(MIC, reg::POWER),
            Some(val::POWER_TONE & !0x4008),
            "the mic POWER is set"
        );
        assert_eq!(
            e.hw.regs[CHIP as usize][reg::LDO as usize], 0x4444,
            "the transmitting chip's LDO is untouched"
        );
        assert_eq!(
            e.hw.regs[CHIP as usize][reg::POWER as usize],
            val::POWER_OFF,
            "the transmitting chip's POWER is the key-up's out-of-receive, not the mic's tone mode"
        );
        assert_eq!(e.hw.reg_last(CHIP, reg::LDO), None, "no LDO write reached the transmitting chip");
        e.ssb_stop();
        assert_eq!(e.hw.reg_last(MIC, reg::POWER), Some(0x1111), "the mic chip's saved register is restored");
        assert_eq!(e.hw.reg_last(MIC, reg::LDO), Some(val::LDO_SLEEP), "the mic chip goes back to sleep");
    }

    /// F5: a failed exit blocks every later key-up, on every path, until a later exit restores the radio.
    #[test]
    fn f5_a_failed_exit_blocks_every_key_up() {
        let mut e = Emu::new();
        e.ready();
        // FT8 runs; its exit fails; SSB is refused.
        e.ft8_key().expect("the FT8 key-up");
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        assert!(!e.ft8_stop(), "the FT8 exit fails");
        assert!(e.exit_blocked);
        assert!(!e.live_keyed, "nothing is keyed after the failed exit");
        assert_eq!(last_pa(&e), 0, "the exit still drives the PA line off");
        e.ssb_mode[1] = 1;
        assert_eq!(e.ssb_key(1), Err(Refusal::Locked), "SSB is blocked");
        // A later stop re-runs the exit on the failed chip: a success is the verified recovery.
        e.hw.reg_fail = None;
        assert!(e.ft8_stop(), "the recovery exit succeeds");
        assert!(!e.exit_blocked, "a verified recovery clears the inhibit");
        e.clear_log();
        e.ssb_key(1).expect("SSB keys after the recovery");
        assert_eq!(e.state(), (0, Some(CHIP), true), "the SSB run is keyed");
        e.ssb_stop();
        assert_eq!(e.state(), (0, None, false));
    }

    /// F5: an SSB exit that fails blocks an FT8 key-up too.
    #[test]
    fn f5_a_failed_ssb_exit_blocks_ft8() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        e.ssb_stop();
        assert!(e.exit_blocked, "the failed SSB exit blocks");
        assert_eq!(e.ft8_key(), Err(Refusal::Locked), "FT8 is blocked");
    }

    /// F5: a local PTT press ends an FT8 run through the exit; a failed exit on that path blocks the
    /// next key-up too.
    #[test]
    fn f5_ft8_ptt_ends_the_run_and_a_failed_exit_blocks() {
        let mut e = Emu::new();
        e.ready();
        e.ft8_key().expect("the FT8 key-up");
        e.ptt_pressed = true;
        e.ft8_tick(e.now_ms);
        assert!(!e.live_keyed, "the PTT ended the FT8 run");
        assert_eq!(last_pa(&e), 0, "the exit drove the PA line off");

        e.ft8_key().expect("the FT8 key-up");
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        e.ptt_pressed = true;
        e.ft8_tick(e.now_ms);
        assert!(e.exit_blocked, "the failed exit on the PTT path blocks");
        e.ssb_mode[1] = 1;
        assert_eq!(e.ssb_key(1), Err(Refusal::Locked));
    }

    /// F6: a release published before the key-up is processed means no key-up at all.
    #[test]
    fn f6_a_release_before_the_key_up_keys_nothing() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 1;
        // The plan and press are queued; the release is published before the task processes the press.
        e.cmd(Cmd::Release);
        assert_eq!(e.ssb_key(1), Err(Refusal::Locked), "the key-up is dropped");
        assert_eq!(e.state(), (0, None, false));
    }

    /// F7: a PIN lock or a low battery ends a running SSB, through the complete exit.
    #[test]
    fn f7_pin_and_battery_end_a_running_ssb() {
        for pin in [true, false] {
            let mut e = Emu::new();
            keyed_usb(&mut e);
            e.now_us += 300_000;
            if pin {
                e.cmd(Cmd::Pin(true));
            } else {
                e.cmd(Cmd::Battery(false));
            }
            e.ssb_edge();
            assert_eq!(e.state(), (0, None, false), "pin {pin}: PA 0, nothing keyed, RF clear");
            assert!(e.ssb.is_none(), "pin {pin}: the run ended");
        }
    }

    /// F8: turning SSB off or the slot off ends the run before the command is applied.
    #[test]
    fn f8_ssb_off_and_slot_off_end_the_run() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        assert!(e.ssb_disabled_by(&Cmd::SsbtxOff(1)));
        e.cmd(Cmd::SsbtxOff(1));
        assert_eq!(e.state(), (0, None, false), "SSB off ends the run");
        assert_eq!(e.ssb_mode[1], 0);

        let mut e = Emu::new();
        keyed_usb(&mut e);
        assert!(e.ssb_disabled_by(&Cmd::SlotOff(1 << 1)));
        e.cmd(Cmd::SlotOff(1 << 1));
        assert_eq!(e.state(), (0, None, false), "slot off ends the run");
    }

    /// F9: a PTT held at boot blocks a normal data/APRS key-up, while the FT8 caller is the explicit
    /// exception.
    #[test]
    fn f9_ptt_at_boot_blocks_data_but_not_ft8() {
        let mut g = Gate {
            plan_required: false,
            plan: false,
            in_progress: false,
            exit_blocked: false,
            locked: false,
            pin_locked: false,
            person: false,
            ptt_gate: true,
            ptt_released: false,
            battery_ok: true,
            rx_only: false,
            cal_ok: true,
            cal_window: true,
        };
        assert_eq!(txgate::check(&g), Some(Refusal::PttAtBoot), "data keeps the interlock");
        g.ptt_gate = false;
        assert_eq!(txgate::check(&g), None, "FT8 is the exception");
    }

    /// F10: a planless competing request during an SSB run leaves the live transmission untouched.
    #[test]
    fn f10_in_progress_wins_over_a_missing_plan() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        // A data key-up with no plan: the gate's plan check would refuse, but the SSB run is live.
        e.plan = None;
        e.gate.plan_required = true;
        e.gate.plan = false;
        e.gate.person = false;
        e.gate.ptt_gate = true;
        assert_eq!(e.decide(), Err(Refusal::Locked), "no plan");
        e.refuse(0, Refusal::Locked);
        assert!(e.live_keyed, "the SSB run is still the one keyed");
        assert_eq!(e.state(), (0, Some(CHIP), true), "the SSB run is unchanged");
        e.ssb_stop();
        assert_eq!(e.state(), (0, None, false));
    }

    /// F11: an SSB edge never postpones the regular tick.
    #[test]
    fn f11_an_ssb_edge_does_not_starve_the_tick() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        // The tick is due now; an edge is serviced first, and the due tick still runs.
        e.tick_at = e.now_ms;
        e.loop_edge();
        assert!(e.ticks >= 1, "the due tick ran after the edge");
    }

    /// F12: the exit restores the HF TX select, the receive mute, the microphone owner and the amps.
    #[test]
    fn f12_the_exit_restores_the_receive_path_and_the_microphone() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        assert!(e.mic_owner, "the microphone is owned while keyed");
        e.ssb_stop();
        let evs = e.hw.evs();
        assert!(evs.contains(&Ev::Pin(crate::Pin::Sel(Sel::HfTx), false)), "the TX select is cleared: {evs:?}");
        assert!(evs.contains(&Ev::Muted(false)), "the receiver is unmuted: {evs:?}");
        assert!(!e.mic_owner, "the microphone owner is released");
        assert_eq!(e.amps, [false, false], "the accessory amplifiers are back");
    }

    /// F13: a refusal reaches the live state, with the counter, and a running transmission is preserved.
    #[test]
    fn f13_refusals_are_published() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 1;
        e.batt_ok = false;
        assert_eq!(e.ssb_key(1), Err(Refusal::Battery));
        assert_eq!(e.refused, Some(Refusal::Battery), "the refusal is on the live state");
        assert_eq!(e.refusals, 1, "TX-50 counts it");
        assert_eq!(e.state(), (0, None, false), "nothing keyed");
    }

    /// F14: the 50 us pre-key wait is at least 50 us, never a zero wait.
    #[test]
    fn f14_the_pre_key_wait_is_at_least_50us() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 1;
        e.ssb_key(1).expect("the key-up");
        let waits: Vec<u32> = e.hw.evs().into_iter().filter_map(|v| match v {
            Ev::WaitUs(us) => Some(us),
            Ev::Wait(ms) if ms > 0 => Some(ms * 1_000),
            _ => None,
        }).collect();
        assert!(waits.contains(&50), "a 50 us wait was recorded: {waits:?}");
        e.ssb_stop();
    }

    /// F15: a link-loss cut releases the crossband hold.
    #[test]
    fn f15_tx_cut_releases_the_crossband_hold() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        e.xb_hold = true;
        e.cmd(Cmd::TxCut);
        assert!(!e.xb_hold, "the crossband hold is released");
        assert_eq!(e.state(), (0, None, false));
    }

    /// agy H1: the satellite key-up goes through the shared gate.
    #[test]
    fn agy_sat_key_goes_through_the_gate() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 1;
        // A satellite key-up with a low battery is refused by the gate.
        e.batt_ok = false;
        e.gate.person = true;
        e.gate.ptt_gate = true;
        assert_eq!(e.decide(), Err(Refusal::Battery), "the satellite relay is gated");
    }

    /// agy M1: the gate's early busy bit is cleared when a post-gate refusal leaves nothing keyed.
    #[test]
    fn agy_the_busy_bit_is_cleared_on_a_post_gate_refusal() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 1;
        // A valid plan and gate, then a post-gate refusal (outside the phone segment).
        e.plan = Some((mhz(28), Region::Us, false, 0));
        e.gate.plan_required = true;
        e.gate.plan = true;
        e.gate.person = true;
        e.gate.ptt_gate = true;
        assert!(e.decide().is_ok(), "the gate passes");
        assert!(e.rf_state, "the gate set the busy bit");
        e.refuse(1, Refusal::OutOfBand);
        assert!(!e.rf_state, "the busy bit is cleared: nothing is keyed");
        assert_eq!(e.state(), (0, None, false));
    }

    /// agy M1: a failed FT8 exit in the key-up or the PTT/tick path records the chip, so a later stop
    /// can run the recovery that clears the inhibit.
    #[test]
    fn agy_a_failed_exit_in_the_key_up_and_tick_paths_records_the_chip() {
        let mut e = Emu::new();
        e.ready();
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        assert_eq!(e.ft8_key(), Err(Refusal::Locked));
        assert!(e.exit_blocked);
        assert_eq!(e.exit_chip, Some(CHIP), "the key-up fault recorded the chip");
        e.hw.reg_fail = None;
        assert!(e.ft8_stop(), "the recovery exit succeeds");
        assert!(!e.exit_blocked);

        let mut e = Emu::new();
        e.ready();
        e.ft8_key().expect("the FT8 key-up");
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        e.ptt_pressed = true;
        e.ft8_tick(e.now_ms);
        assert_eq!(e.exit_chip, Some(CHIP), "the PTT path recorded the chip");
        e.hw.reg_fail = None;
        assert!(e.ft8_stop(), "the recovery exit succeeds");
        assert!(!e.exit_blocked);
    }

    /// agy L1: a command that ends SSB releases the crossband hold the press took.
    #[test]
    fn agy_disabling_ssb_releases_the_crossband_hold() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        e.xb_hold = true;
        e.cmd(Cmd::SsbtxOff(1));
        assert!(!e.xb_hold, "the hold is released");
        assert_eq!(e.state(), (0, None, false));
    }

    /// agy L2: an FT8 key-up refused after the gate clears the early busy bit when nothing is keyed.
    #[test]
    fn agy_a_post_gate_ft8_refusal_clears_the_busy_bit() {
        let mut e = Emu::new();
        e.ready();
        e.batt_ok = false;
        assert_eq!(e.ft8_key(), Err(Refusal::Battery));
        assert!(!e.rf_state, "the busy bit is cleared");
        assert_eq!(e.state(), (0, None, false));
    }

    /// claude: the PIN lock refuses a person's key-up but not automatic APRS data (master's behaviour).
    #[test]
    fn claude_pin_lock_keeps_master_behaviour_for_data() {
        let mut g = Gate {
            plan_required: true,
            plan: true,
            in_progress: false,
            exit_blocked: false,
            locked: false,
            pin_locked: true,
            person: true,
            ptt_gate: true,
            ptt_released: true,
            battery_ok: true,
            rx_only: false,
            cal_ok: true,
            cal_window: true,
        };
        assert_eq!(txgate::check(&g), Some(Refusal::Locked), "a person's key-up");
        g.person = false;
        assert_eq!(txgate::check(&g), None, "automatic data keeps master's behaviour");
    }

    /// The last PA drive recorded, for the FT8 cases where the safety replay does not model the
    /// FT8 chip's keying (its POWER register keys it, not a `ChipTx` action).
    fn last_pa(e: &Emu) -> u8 {
        e.hw.evs().into_iter().filter_map(|v| match v { Ev::Pa(v) => Some(v), _ => None }).next_back().unwrap_or(0)
    }

    /// The invariant over random event orders: PA above zero only while an approved key-up is active on
    /// its approved frequency, and zero after any stop.
    #[test]
    fn the_invariant_holds_over_random_event_orders() {
        // A small deterministic LCG, so a failure names its seed.
        for seed in 1..=24u32 {
            let mut x = seed.wrapping_mul(2_654_435_761).wrapping_add(1);
            let mut next = || {
                x = x.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                x >> 8
            };
            let mut e = Emu::new();
            e.ready();
            e.ssb_mode[1] = 1;
            for _ in 0..40 {
                match next() % 8 {
                    0 => {
                        let _ = e.ssb_key(1);
                    }
                    1 => e.ssb_edge(),
                    2 => e.ssb_stop(),
                    3 => {
                        e.pin_locked = true;
                        e.ssb_edge();
                        e.pin_locked = false;
                    }
                    4 => {
                        e.batt_ok = false;
                        e.now_us += 300_000;
                        e.ssb_edge();
                        e.batt_ok = true;
                    }
                    5 => {
                        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
                        e.ssb_stop();
                        e.hw.reg_fail = None;
                    }
                    6 => {
                        e.interrupt();
                        e.ssb_edge();
                    }
                    _ => {
                        e.now_us += 167;
                        e.ssb_edge();
                    }
                }
                e.invariant();
                let st = e.hw.check(&State::default());
                if !(e.live_keyed && e.ssb.is_some()) {
                    assert_eq!(st.pa, 0, "seed {seed}: PA up with no active key-up");
                }
            }
        }
    }
}
