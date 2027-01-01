//! Host emulation of the Radio task's transmit path (card `lode-ssb-tx`).
//!
//! The lifecycle (start, edge result, halt, recovery, cancel) is the shared
//! [`ferrite_radio::life::Life`], the same code the firmware Radio task drives; this module only
//! supplies the peripherals behind [`Hw`] and the radio's own inputs. Each test is one case from
//! the review; the last drives random event orders and checks the invariant: PA above zero only
//! while an approved key-up is active on its approved frequency, and zero after any stop.
//! `cfg(test)`, so the firmware never links it.

extern crate std;

use crate::life::{self, Life};
use ferrite_core::msg::{RadioCmd, Param};
use crate::mock::{block_on, Ev, RecHw, State};
use crate::ssbseq;
use crate::txgate::{self, Gate};
use crate::Hw;
use ferrite_core::freq::{Freq10, mhz};
use ferrite_core::ft8tx::{Context, Req as Ft8Req, TONE_COUNT};
use ferrite_core::path::Sel;
use ferrite_core::ssbtx::{KeyUp, Refusal as SsbRefusal};
use ferrite_core::txplan::{Refusal, Region};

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

/// The radio's transmit state, as the Radio task holds it. The lifecycle is shared; the methods
/// mirror the firmware's caller.
pub struct Emu {
    pub gate: Gate,
    /// RF_STATE's `RF_BUSY_KEYED` bit.
    pub rf_state: bool,
    /// The shared lifecycle: the sequencers, the pending cleanup and the stall latch.
    pub life: Life,
    /// The mic chip was put back after a key-up fault (the firmware's `ssb_mic_off`).
    pub mic_off: bool,
    pub hw: RecHw,
    /// The fake clock, microseconds.
    pub now_us: u32,
    /// The fake clock, milliseconds (the FT8 slot clock and the regular tick).
    pub now_ms: u32,
    timer: bool,
    ft8_guard: Option<life::Ft8Guard>,
    tuned: [Option<(u8, Freq10)>; 2],
    batt_us: u32,
    pub live_keyed: bool,
    pub live_slot: u8,
    pub refused: Option<Refusal>,
    pub refusals: u8,
    pub pin_locked: bool,
    pub batt_ok: bool,
    pub ptt_released: bool,
    pub ptt_pressed: bool,
    pub ssb_mode: [u8; 3],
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
            life: Life::new(),
            mic_off: false,
            hw: RecHw::new(),
            now_us: 0,
            now_ms: 0,
            timer: false, ft8_guard: None, tuned: [None; 2], batt_us: 0,
            live_keyed: false,
            live_slot: 0,
            refused: None,
            refusals: 0,
            pin_locked: false,
            batt_ok: true,
            ptt_released: true,
            ptt_pressed: false,
            ssb_mode: [0; 3],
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
        self.gate.exit_blocked = self.life.cleanup().is_some();
        self.gate.pin_locked = self.pin_locked;
        self.gate.battery_ok = self.batt_ok;
        self.gate.ptt_released = self.ptt_released;
        self.gate.in_progress = self.life.ssb_active() || self.life.ft8_active();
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

    /// The Radio task's `refuse`: a transmission that is actually running keeps its live state.
    pub fn refuse(&mut self, slot: u8, why: Refusal) {
        self.plan = None;
        self.refusals = self.refusals.wrapping_add(1);
        let active = self.live_keyed || self.life.ssb_active() || self.life.ft8_active();
        if why == Refusal::InProgress || active {
            self.refused = Some(why);
            return;
        }
        self.rf_state = false;
        self.live_keyed = false;
        self.live_slot = slot;
        self.refused = Some(why);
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

    /// The chip set-up the firmware does before it keys: the chip tuned to the approved carrier.
    fn tune_chip(&mut self, chip: u8, dial_hz: u32) {
        self.tuned[chip as usize] = Some((self.live_slot, dial_hz / 10));
        self.hw.tuned[chip as usize] = Some(dial_hz);
        self.hw.want_freq[chip as usize] = Some(dial_hz);
    }

    /// The Radio task's cancellation check during SSB setup: a published release, the PIN lock or
    /// the battery.
    pub fn ssb_cancelled(&mut self) -> bool {
        let over = self.unkeys_published > self.unkeys_taken;
        if over {
            self.plan = None;
        }
        over || self.pin_locked || !self.batt_ok
    }

    /// The SSB key-up: an FT8 run is cut first, then the shared gate, the chip set-up and the
    /// sequencer's key-up, split at its chip-key step so a cancellation during the pre-key wait is
    /// rechecked before the chip keys.
    pub fn ssb_key(&mut self, slot: u8) -> Result<(), Refusal> {
        // TX-L1: a release published before the key-up is processed means the key-up is not made.
        if self.unkeys_published > self.unkeys_taken {
            self.plan = None;
            return Err(Refusal::Locked);
        }
        if !self.dispatch(RadioCmd::Transmit { slot, on: true }) {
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
        if let Err(r) = self.decide() {
            self.refuse(slot, r);
            return Err(r);
        }
        let Some((f, region, _extend, _flags)) = self.plan.take() else {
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
        self.tune_chip(chip, dial_hz);
        // The firmware reads the mic chip's REG_30 and the exit restores it.
        let reg30 = self.hw.regs[MIC as usize][ferrite_core::ssbtx::reg::POWER as usize];
        let up = match self.life.ssb_start(slot, &KeyUp { region, dial_hz, ..key(lsb) }, false, reg30, self.now_us) {
            Ok(up) => up,
            Err(r) => {
                self.refuse(slot, map_ssb(r));
                return Err(map_ssb(r));
            }
        };
        self.mic_owner = true;
        if !block_on(life::setup(self, &up)) {
            self.refuse(slot, Refusal::Locked);
            return Err(Refusal::Locked);
        }
        self.live_keyed = true;
        self.live_slot = slot;
        self.publish();
        Ok(())
    }

    /// The TMR5 interrupt: latch the stop and drive DAC2 to 0 V itself.
    pub fn interrupt(&mut self) {
        if !self.timer || self.ft8_guard.is_some() { return; }
        self.hw.stop = true;
        self.hw.pa_zero();
    }

    /// One 6 kHz step. The stall latch ends it; otherwise the sequencer steps run one at a time, so
    /// the interrupt can fire between any two of them. A running SSB also enforces the PIN lock and
    /// the battery at a bounded interval.
    pub fn ssb_edge(&mut self) {
        if self.hw.stop {
            self.ssb_halt();
            return;
        }
        if self.now_us.wrapping_sub(self.batt_us) >= 250_000 {
            self.batt_us = self.now_us;
            if !self.batt_ok {
                self.ssb_halt();
                return;
            }
        }
        if self.pin_locked {
            self.ssb_halt();
            return;
        }
        let now = self.now_us;
        block_on(life::edge(self, now, 1_000, 90, 130));
        if self.hw.stop && self.life.ssb_active() { self.ssb_halt(); }
    }

    pub fn ssb_stop(&mut self) { self.ssb_halt(); }

    pub fn ssb_halt(&mut self) { block_on(life::finalize(self)); }

    /// The FT8 key-up, for the cases that need a run to stop.
    pub fn ft8_key(&mut self) -> Result<(), Refusal> {
        if !self.dispatch(RadioCmd::Ft8Tx(1)) { return Err(Refusal::Locked); }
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
        let chip = Sel::tx(req.offset).chip();
        let base_pa = 180;
        let up = match self.life.ft8_start(slot, &req, false, chip, base_pa, self.now_ms) {
            Ok(up) => up,
            Err(_) => {
                self.rf_state = false;
                return Err(Refusal::Locked);
            }
        };
        self.tune_chip(chip, (mhz(28) * 10) as u32);
        if !block_on(life::setup(self, &up)) {
            self.refuse(slot, Refusal::Locked);
            return Err(Refusal::Locked);
        }
        self.live_keyed = true;
        self.live_slot = slot;
        self.publish();
        Ok(())
    }

    /// The FT8 stop: the shared exit, or the retained cleanup's exact list. It returns whether the
    /// radio was restored, so a caller keys only on `true`.
    pub fn ft8_stop(&mut self) -> bool {
        block_on(life::finalize(self))
    }

    /// The FT8 slot clock: a local PTT press ends it at once; a fault runs the exit and keeps the
    /// cleanup.
    pub fn ft8_tick(&mut self, now_ms: u32) {
        let ptt = self.ptt_pressed;
        block_on(life::service(self, now_ms, ptt, false));
    }

    fn dispatch(&mut self, c: RadioCmd) -> bool {
        let active = self.live_slot;
        block_on(life::command(self, c, active)).is_some()
    }

    pub fn cmd(&mut self, c: Cmd) {
        match c {
            Cmd::SsbtxOff(slot) => {
                if self.dispatch(RadioCmd::SlotParam { slot, param: Param::SsbTx, value: 0 }) {
                    self.ssb_mode[slot as usize % 3] = 0;
                }
            }
            Cmd::SlotOff(m) => { self.dispatch(RadioCmd::SlotOff(m)); }
            Cmd::TxCut => { self.dispatch(RadioCmd::TxCut { slot: self.live_slot }); }
            Cmd::Pin(on) => self.pin_locked = on,
            Cmd::Battery(ok) => self.batt_ok = ok,
            Cmd::Release => {
                self.unkeys_published = self.unkeys_published.wrapping_add(1);
                self.dispatch(RadioCmd::Transmit { slot: self.live_slot, on: false });
            }
            Cmd::Tick => self.ticks += 1,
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

impl life::Driver for Emu {
    type Io = RecHw;
    fn io(&mut self) -> &mut RecHw { &mut self.hw }
    fn life(&mut self) -> &mut Life { &mut self.life }
    fn cancelled(&mut self, _: u8) -> bool {
        match self.hw.published.take() {
            Some(0) => self.unkeys_published += ferrite_core::cmdq::is_unkey(&RadioCmd::Transmit { slot: 1, on: false }) as u32,
            Some(1) => self.unkeys_published += ferrite_core::cmdq::is_unkey(&RadioCmd::TxCut { slot: 1 }) as u32,
            Some(2) => self.pin_locked = true,
            Some(3) => self.batt_ok = false,
            _ => {}
        }
        self.ssb_cancelled()
    }
    fn guard(&mut self, ft8: Option<life::Ft8Guard>) { self.timer = ft8.is_none(); self.ft8_guard = ft8; }
    fn beat(&mut self, now: u32, sample_battery: bool) -> bool {
        (!sample_battery || self.batt_ok) && !self.hw.stop && self.ft8_guard.as_mut().is_some_and(|g| g.beat(now))
    }
    fn disable_ssb(&mut self, index: usize) { self.ssb_mode[index] = 0; }
    fn reject(&mut self, slot: u8) {
        self.refuse(slot, Refusal::CleanupPending);
    }
    fn retire(&mut self) { self.ft8_guard = None; self.timer = false; self.hw.stop = false; }
    async fn release(&mut self, mic: Option<u8>) {
        crate::chip::release_rx(&mut self.tuned, &mut [None; 2], &mut [Some(true); 2], &mut [Some(1); 2], &mut 3, mic);
        if mic.is_some() {
            self.mic_off = true;
            self.mic_owner = false;
            self.amps = [false, false];
        }
        self.live_keyed = false;
        self.xb_hold = false;
        self.publish();
    }
}

impl Default for Emu {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::vec::Vec;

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
        assert!(e.life.ssb_active(), "the run is keyed");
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

    /// D5: the halt zeroes the PA synchronously before the backstop is retired.
    #[test]
    fn d5_the_halt_zeroes_the_pa_before_the_backstop() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        e.now_us += 167;
        e.ssb_edge();
        assert!(e.hw.evs().iter().any(|v| matches!(v, Ev::Pa(v) if *v > 0)), "the run raises drive");
        // The halt's first event is the synchronous PA zero; the timer stop follows it.
        let at = e.hw.evs().len();
        e.ssb_halt();
        let evs = &e.hw.evs()[at..];
        assert!(matches!(evs.first(), Some(Ev::Pa(0))), "PA zero first: {evs:?}");
        let st = e.hw.check(&State::default());
        assert_eq!(st.pa, 0, "the bias ends at 0 V");
    }

    /// F1: the interrupt's stop lands between the initial check and a positive PA step; no positive
    /// DAC write occurs after the interrupt's zero.
    #[test]
    fn f1_no_positive_pa_after_the_interrupt_stop() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        // The first running step writes REG_40 then the bias. Fire the interrupt before the bias step.
        e.hw.stall_on_bias = true;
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
        assert!(e.life.cleanup().is_some() || !e.life.ssb_active(), "the stop led to the exit");
        e.invariant();
    }

    /// F2: the chip is keyed on the approved carrier, not the last tuned one.
    #[test]
    fn f2_the_chip_is_keyed_on_the_approved_frequency() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 1;
        e.hw.tuned[CHIP as usize] = Some(28_100_000);
        e.ssb_key(1).expect("the key-up");
        assert_eq!(e.hw.tuned[CHIP as usize], Some(DIAL_HZ), "the approved carrier was programmed");
        assert_eq!(e.hw.want_freq[CHIP as usize], Some(DIAL_HZ), "the read-back checks the approved carrier");
        assert_eq!(e.hw.check(&State::default()).keyed, Some(CHIP), "the chip keyed");
        e.ssb_stop();
    }

    /// F3: the HF slot's frequency comes from the plan, so a normal HF key-up never indexes past the
    /// three-entry slot array.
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
        e.hw.regs[MIC as usize][ferrite_core::ssbtx::reg::POWER as usize] = 0x1111;
        e.hw.regs[MIC as usize][ferrite_core::ssbtx::reg::LDO as usize] = 0x2222;
        e.hw.regs[CHIP as usize][ferrite_core::ssbtx::reg::POWER as usize] = 0x3333;
        e.hw.regs[CHIP as usize][ferrite_core::ssbtx::reg::LDO as usize] = 0x4444;
        e.ssb_key(1).expect("the key-up");
        use ferrite_core::ssbtx::{reg, val};
        assert_eq!(e.hw.reg_last(MIC, reg::LDO), Some(val::LDO_ON), "the mic LDO is woken");
        assert_eq!(e.hw.reg_last(MIC, reg::POWER), Some(val::POWER_TONE & !0x4008), "the mic POWER is set");
        assert_eq!(e.hw.regs[CHIP as usize][reg::LDO as usize], 0x4444, "the transmitting chip's LDO is untouched");
        assert_eq!(e.hw.reg_last(CHIP, reg::LDO), None, "no LDO write reached the transmitting chip");
        assert_eq!(e.hw.regs[CHIP as usize][reg::POWER as usize], val::POWER_OFF, "the transmitting chip's POWER is the key-up's out-of-receive, not the mic's tone mode");
        e.ssb_stop();
        assert_eq!(e.hw.reg_last(MIC, reg::POWER), Some(0x1111), "the mic chip's saved register is restored");
        assert_eq!(e.hw.reg_last(MIC, reg::LDO), Some(val::LDO_SLEEP), "the mic chip goes back to sleep");
    }

    /// F5: a failed exit blocks every later key-up, on every path, until a later exit restores the
    /// radio.
    #[test]
    fn f5_a_failed_exit_blocks_every_key_up() {
        let mut e = Emu::new();
        e.ready();
        e.ft8_key().expect("the FT8 key-up");
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        assert!(!e.ft8_stop(), "the FT8 exit fails");
        assert!(e.life.cleanup().is_some());
        assert_eq!(e.state().0, 0, "the exit still drives the PA line off");
        e.ssb_mode[1] = 1;
        assert_eq!(e.ssb_key(1), Err(Refusal::Locked), "SSB is blocked");
        // A later stop re-runs the retained list: a success is the verified recovery.
        e.hw.reg_fail = None;
        assert!(e.ft8_stop(), "the recovery exit succeeds");
        assert!(e.life.cleanup().is_none(), "a verified recovery clears the inhibit");
        assert!(e.plan.is_none());
        e.ready();
        e.ssb_key(1).expect("SSB keys with a fresh plan after recovery");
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
        assert!(e.life.cleanup().is_some(), "the failed SSB exit blocks");
        assert_eq!(e.ft8_key(), Err(Refusal::Locked), "FT8 is blocked");
    }

    /// agy M1: a failed FT8 exit in the key-up or the PTT/tick path records the cleanup, so a later
    /// stop can run the recovery that clears the inhibit.
    #[test]
    fn agy_a_failed_exit_in_the_key_up_and_tick_paths_records_the_chip() {
        let mut e = Emu::new();
        e.ready();
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        assert_eq!(e.ft8_key(), Err(Refusal::Locked));
        assert!(e.life.cleanup().is_some());
        assert_eq!(e.life.cleanup().map(|c| c.chip), Some(CHIP), "the key-up fault recorded the chip");
        e.hw.reg_fail = None;
        assert!(e.ft8_stop(), "the recovery exit succeeds");
        assert!(e.life.cleanup().is_none());

        let mut e = Emu::new();
        e.ready();
        e.ft8_key().expect("the FT8 key-up");
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        e.ptt_pressed = true;
        e.ft8_tick(e.now_ms);
        assert_eq!(e.life.cleanup().map(|c| c.chip), Some(CHIP), "the PTT path recorded the chip");
        e.hw.reg_fail = None;
        assert!(e.ft8_stop(), "the recovery exit succeeds");
        assert!(e.life.cleanup().is_none());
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
        assert_eq!(e.state().0, 0, "the exit drove the PA line off");

        e.ft8_key().expect("the FT8 key-up");
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        e.ptt_pressed = true;
        e.ft8_tick(e.now_ms);
        assert!(e.life.cleanup().is_some(), "the failed exit on the PTT path blocks");
        e.ssb_mode[1] = 1;
        assert_eq!(e.ssb_key(1), Err(Refusal::Locked));
    }

    /// D1: a failed SSB timeout exit is not converted into a successful empty recovery.
    #[test]
    fn d1_a_failed_timeout_exit_keeps_the_inhibit() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        // Reach the time limit, with every mic restoration register failing.
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::LDO, 99));
        e.now_us += ssbseq::LIMIT_US + 1;
        e.ssb_edge();
        assert!(e.life.cleanup().is_some(), "the failed timeout exit keeps the cleanup open");
        assert!(e.life.cleanup().map(|c| c.ssb) == Some(true), "the cleanup is an SSB exit");
        // A later stop re-runs the same list; it cannot clear on an empty log.
        e.ssb_stop();
        assert!(e.life.cleanup().is_some(), "a still-failing cleanup stays open");
        e.hw.reg_fail = None;
        e.ssb_stop();
        assert!(e.life.cleanup().is_none(), "a verified recovery clears it");
    }

    /// D2: a failed SSB stop leaves the cleanup open and a later stop recovers it.
    #[test]
    fn d2_a_failed_ssb_stop_leaves_the_cleanup_for_a_later_stop() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99));
        e.ssb_stop();
        let c = e.life.cleanup().expect("the cleanup is open");
        assert_eq!((c.chip, c.mic_chip, c.ssb), (CHIP, MIC, true));
        assert!(!c.log.is_empty(), "the cleanup carries the exact exit list");
        e.hw.reg_fail = None;
        assert!(e.ft8_stop(), "an FT8 stop recovers an SSB cleanup");
        assert!(e.life.cleanup().is_none());
    }

    /// D3: disabling the mode entry an HF slot actually uses stops the run.
    #[test]
    fn d3_disabling_the_normalized_mode_entry_stops_an_hf_run() {
        let mut e = Emu::new();
        e.ready();
        // HF slot 3 reads ssb_mode[0].
        e.ssb_mode[0] = 1;
        e.ssb_key(3).expect("the HF key-up");
        assert!(e.life.ssb_active());
        e.cmd(Cmd::SsbtxOff(0));
        assert_eq!(e.state(), (0, None, false), "the run ended");
        assert_eq!(e.ssb_mode[0], 0);
    }

    /// D4: a release published during the pre-key wait cancels the key-up before the chip keys.
    #[test]
    fn d4_a_release_during_setup_cancels_before_the_chip_keys() {
        for cause in 0..4 {
            let mut e = Emu::new();
            e.ready();
            e.ssb_mode[1] = 1;
            e.hw.during_wait = Some(cause);
            assert_eq!(e.ssb_key(1), Err(Refusal::Locked));
            assert!(e.hw.evs().contains(&Ev::WaitUs(50)));
            assert!(!e.hw.evs().iter().any(|ev| matches!(ev, Ev::Key(_))));
            assert_eq!(e.state(), (0, None, false));
            assert!(!e.life.ssb_active() && !e.timer && !e.mic_owner);
        }
    }

    /// F6: a release published before the key-up is processed means no key-up at all.
    #[test]
    fn f6_a_release_before_the_key_up_keys_nothing() {
        let mut e = Emu::new();
        e.ready();
        e.ssb_mode[1] = 1;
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
            assert!(!e.life.ssb_active(), "pin {pin}: the run ended");
        }
    }

    /// F8: turning SSB off or the slot off ends the run before the command is applied.
    #[test]
    fn f8_ssb_off_and_slot_off_end_the_run() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        e.cmd(Cmd::SsbtxOff(1));
        assert_eq!(e.state(), (0, None, false), "SSB off ends the run");
        assert_eq!(e.ssb_mode[1], 0);

        let mut e = Emu::new();
        keyed_usb(&mut e);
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

    /// D6: the PIN lock refuses a person's key-up but not automatic APRS data. Master's
    /// `transmit` had no PIN check at all (`origin/master:firmware/src/tasks/radio/tx.rs:244-248`
    /// checks only `nearby_locked` and `ptt_seen_released`), so automatic data keeps that behaviour.
    #[test]
    fn d6_pin_lock_keeps_master_behaviour_for_data() {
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

    /// F10: a planless competing request during an SSB run leaves the live transmission untouched.
    #[test]
    fn f10_in_progress_wins_over_a_missing_plan() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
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

    /// F13: a refusal reaches the live state, with the counter, and nothing is keyed.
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

    /// The invariant over random event orders: PA above zero only while an approved key-up is active
    /// on its approved frequency, and zero after any stop.
    #[test]
    fn the_invariant_holds_over_random_event_orders() {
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
                    0 => { e.ready(); let _ = e.ssb_key(1); }
                    1 => e.ssb_edge(),
                    2 => e.ssb_stop(),
                    3 => { e.pin_locked = true; e.ssb_edge(); e.pin_locked = false; }
                    4 => { e.batt_ok = false; e.now_us += 300_000; e.ssb_edge(); e.batt_ok = true; }
                    5 => { e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::POWER, 99)); e.ssb_stop(); e.hw.reg_fail = None; }
                    6 => { e.interrupt(); e.ssb_edge(); }
                    _ => { e.now_us += 167; e.ssb_edge(); }
                }
                e.invariant();
                let st = e.hw.check(&State::default());
                if !(e.live_keyed && e.life.ssb_active()) {
                    assert_eq!(st.pa, 0, "seed {seed}: PA up with no active key-up");
                }
            }
        }
    }

    #[test]
    fn every_command_at_each_phase_and_exit_fault() {
        use RadioCmd::*;
        let cases = [
            Tune(DIAL),
            RxPpm(7),
            Squelch(0),
            BatterySave(ferrite_core::rxsleep::Level::L1),
            Activity,
            LowPower(true),
            Broadcast(ferrite_core::msg::BroadcastCmd::Off),
            BcastSlot(None),
            Shutdown,
            TuneSlot { slot: 1, freq: DIAL },
            TuneManaged { slot: 1, freq: DIAL },
            NearbyCheck { freq: DIAL, token: 0 },
            NearbyRelease(0),
            SlotParam { slot: 1, param: Param::SsbTx, value: 0 },
            Active(0),
            Watch(0),
            Awake(0),
            AprsSlot(0),
            Scan { slot: 1, on: true },
            ScanRangeSet { slot: 1, what: 0, f: DIAL },
            ScanTx(true),
            ToneLevel(0),
            TxTimeout(0),
            MicGain(0, 0),
            AudioFilters(ferrite_core::msg::AudioFilters::STOCK),
            BeepVol(0),
            Vox { level: 0, tail: 0 },
            VoxScreen(true),
            PauseWatch(0),
            Transmit { slot: 1, on: true },
            TxCut { slot: 1 },
            TransmitData { slot: 1, power: 0, on: true },
            DigiKey { id: 0, power: 0, requested_ms: 0 },
            DigiUnkey(0),
            TxPlan { tx: DIAL, region: 0, extend: true, confirmed: true },
            ScanSkip { slot: 1, hits: 0 },
            ScanSet { slot: 1, len: 0 },
            ScanPrio { slot: 1, k: 0, pos: 0 },
            ScanChans { slot: 1, from: 0, prio_s: 0 },
            ScanResume { slot: 1, code: 0 },
            ScanEntry { slot: 1, pos: 0, rx: DIAL },
            ScanEntryLook { slot: 1, pos: 0, mode: 0, rx_tone: 0 },
            ScanEntryTx { slot: 1, pos: 0, tx: DIAL },
            ToneBurst { on: true },
            Dtmf { key: 0, on: true },
            Monitor { slot: 1, on: true },
            Mute(0),
            SlotOff(0),
            ScanDir { slot: 1, up: true, resume: true },
            Sweep { centre: DIAL, step: 0, on: true },
            ScopeCfg { bars: 0, dwell: 0, strip: true },
            SweepHold,
            ScopeListen { freq: DIAL, mode: 0 },
            ToneSearch { slot: 1, on: true },
            Counter(true),
            Lease,
            Same(true),
            DtmfRx(true),
            Hf { freq: DIAL, mode: 0, on: true },
            SiOpts(Default::default()),
            HfSeek { up: true },
            Beep { hz: 0, ms: 0 },
            Chime { sound: 0, level: 0 },
            BootSound { at: 0 },
            Crossband(None),
            TxTones { phase: 0, cw: 0, sidetone: true },
            CwCall { chunk: 0, text: [0; 5] },
            DtmfTiming { ms: 0, delay_10ms: 0 },
            DtmfSeq { chunk: 0, keys: [0; 5] },
            DtmfSend { len: 0 },
            Accessory(true),
            SatRx(DIAL),
            SatUp(DIAL),
            SatTone { tone: 0, hd: true, power: 0 },
            Ft8Tx(0),
            Ft8Stop,
            Transmit { slot: 1, on: false },
            TransmitData { slot: 1, power: 0, on: false },
            SlotOff(2),
            SlotParam { slot: 1, param: Param::Mode, value: 1 },
        ];
        for ssb in [true, false] {
            // Five register operations on SSB (including the final read-back), two on FT8.
            for fault in 0..=if ssb { 5 } else { 2 } {
                for phase in 0..5 {
                    for cmd in cases {
                        let mut e = Emu::new();
                        e.ready();
                        if phase != 0 {
                            let up = if ssb {
                                e.life.ssb_start(1, &key(false), false, 0, 0).unwrap()
                            } else {
                                e.life.ft8_start(1, &ft8_req(), false, CHIP, 180, 0).unwrap()
                            };
                            if phase >= 2 {
                                assert!(block_on(life::setup(&mut e, &up)));
                                e.live_keyed = true;
                                e.xb_hold = true;
                            }
                            if phase == 3 { e.life.exit().unwrap(); }
                            if phase == 4 {
                                e.hw.reg_fail = Some((bk4829::reg::POWER, 99));
                                assert!(!e.ft8_stop());
                                e.hw.reg_fail = None;
                            }
                        }
                        if fault != 0 {
                            let at = e.hw.reg_calls + fault - 1;
                            e.hw.fail_window = Some(at..at + 5);
                        }
                        let start = e.hw.log.len();
                        let allowed = block_on(life::command(&mut e, cmd, 1));
                        let events = &e.hw.log[start..];
                        assert!(!events.iter().any(|(_, ev)| matches!(ev, Ev::Key(_) | Ev::Pa(1..))));
                        assert!(!matches!(allowed, Some(Tune(_) | TuneManaged { .. })));
                        if phase == 0 {
                            assert!(allowed.is_some() && events.is_empty(), "idle FM command {cmd:?}");
                        }
                        if phase == 4 && matches!(cmd, Transmit { on: true, .. } | Ft8Tx(_) | DigiKey { .. } | TransmitData { on: true, .. }) {
                            assert!(allowed.is_none() && events.is_empty());
                        }
                        if phase != 0 && (ferrite_core::cmdq::is_unkey(&cmd) || matches!(cmd, Tune(_) | SlotOff(2) | SlotParam { param: Param::SsbTx, .. })) {
                            assert!(!events.is_empty(), "{cmd:?} missed phase {phase}");
                        }
                        if !events.is_empty() {
                            assert_eq!(events[0].1, Ev::Pa(0));
                            assert_eq!(e.life.cleanup().is_some(), fault != 0, "{cmd:?} phase {phase} fault {fault}");
                            assert!(!e.live_keyed && !e.xb_hold);
                            assert_eq!(e.state(), (0, None, false));
                            if ssb && phase == 2 && fault == 3 {
                                assert!(e.timer, "failed chip confirmation must leave the guard armed");
                            }
                            if fault == 0 {
                                assert_eq!(e.hw.reg_last(CHIP, bk4829::reg::POWER), Some(0));
                                assert!(!e.timer);
                            }
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn timeout_after_ft8_runs_one_ssb_exit_and_releases_hold() {
        let mut e = Emu::new();
        e.ready();
        e.ft8_key().unwrap();
        assert_eq!(e.state(), (180, Some(CHIP), true));
        e.ft8_tick(20_000);
        assert_eq!(e.state(), (0, None, false));
        keyed_usb(&mut e);
        e.xb_hold = true;
        e.now_us = ssbseq::LIMIT_US + 1;
        e.ssb_edge();
        assert_eq!(e.hw.evs().iter().filter(|ev| **ev == Ev::WaitUs(100_000)).count(), 1);
        assert!(!e.timer && !e.xb_hold && !e.mic_owner && !e.hw.stop);
        assert!(e.life.cleanup().is_none());
    }

    #[test]
    fn ft8_retries_one_bad_tone_write_then_exits_on_a_persistent_fault() {
        let mut e = Emu::new();
        e.ready();
        e.ft8_key().unwrap();
        e.hw.reg_fail_at = Some(e.hw.reg_calls);
        e.ft8_tick(0);
        assert_eq!(e.state(), (180, Some(CHIP), true));
        assert!(e.hw.reg_last(CHIP, bk4829::reg::TONE).is_some());
        e.hw.reg_fail = Some((bk4829::reg::TONE, 99));
        e.ft8_tick(160);
        assert_eq!(e.state(), (0, None, false));
        assert!(e.life.cleanup().is_some());
        e.hw.reg_fail = None;
        e.dispatch(RadioCmd::Ft8Stop);
        assert!(e.life.cleanup().is_none());
    }

    #[test]
    fn setup_register_faults_and_chip_rejection_use_the_same_exit() {
        for ssb in [true, false] {
            // Both lists write five registers. Only SSB also calls key_chip.
            for at in 0..5 + usize::from(ssb) {
                let mut e = Emu::new();
                e.ready();
                e.ssb_mode[1] = 1;
                e.xb_hold = true;
                if ssb && at == 5 {
                    e.hw.key_ok = false;
                } else {
                    e.hw.reg_fail_at = Some(at);
                }
                let result = if ssb { e.ssb_key(1) } else { e.ft8_key() };
                assert_eq!(result, Err(Refusal::Locked), "ssb {ssb} at {at}");
                assert_eq!(e.state(), (0, None, false));
                assert!(!e.timer && !e.mic_owner && !e.xb_hold);
                assert!(e.life.cleanup().is_none());
            }
        }
    }

    #[test]
    fn watchdog_threshold_survives_clock_wrap() {
        let t = u32::MAX - 123;
        assert!(!life::overdue(t.wrapping_add(250_000), t));
        assert!(life::overdue(t.wrapping_add(250_001), t));
    }

    #[test]
    fn settings_do_not_interrupt_voice_or_a_slot() {
        for voice in [false, true] {
            let mut e = Emu::new();
            e.ready();
            if voice { keyed_usb(&mut e); } else { e.ft8_key().unwrap(); }
            let slot = e.live_slot;
            for param in [Param::Power, Param::TxTone, Param::EndTone, Param::Squelch,
                Param::BusyLock, Param::RxOnly, Param::Offset, Param::Reverse, Param::Split, Param::Tail, Param::SsbTx] {
                assert!(e.dispatch(RadioCmd::SlotParam { slot, param, value: 1 }));
                assert!(e.live_keyed, "{param:?}");
            }
            assert!(e.dispatch(RadioCmd::Squelch(1)));
            assert!(e.dispatch(RadioCmd::RxPpm(7)));
            assert!(e.dispatch(RadioCmd::LowPower(true)));
            assert!(e.dispatch(RadioCmd::BatterySave(ferrite_core::rxsleep::Level::L1)));
            e.dispatch(RadioCmd::Active(slot));
            assert!(e.live_keyed);
        }
    }

    #[test]
    fn no_speaker_work_while_transmitting() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        for c in [RadioCmd::Beep { hz: 1000, ms: 100 }, RadioCmd::Chime { sound: 1, level: 1 }, RadioCmd::BootSound { at: 0 }] {
            assert!(!e.dispatch(c));
            assert!(e.live_keyed);
        }
    }

    #[test]
    fn failed_exit_preserves_disable_and_rejects_a_new_plan() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        e.hw.reg_fail = Some((bk4829::reg::POWER, 99));
        e.cmd(Cmd::SsbtxOff(1));
        assert_eq!(e.ssb_mode[1], 0);
        e.ready();
        assert!(!e.dispatch(RadioCmd::Transmit { slot: 1, on: true }));
        assert_eq!(e.refusals, 1);
        assert!(e.plan.is_none());
        assert!(e.dispatch(RadioCmd::Shutdown));
        assert!(e.life.cleanup().is_some());
        e.hw.reg_fail = None;
        e.cmd(Cmd::Release);
        assert!(e.life.cleanup().is_none());
        assert_eq!(e.ssb_mode[1], 0);
        assert_eq!(e.state(), (0, None, false));
    }

    #[test]
    fn ft8_requires_a_guard_and_rechecks_cut_before_power() {
        let mut e = Emu::new();
        e.ready();
        e.ft8_key().unwrap();
        assert!(!e.timer && e.ft8_guard.is_some());
        e.hw.reg_fail = Some((bk4829::reg::POWER, 99));
        assert!(!e.ft8_stop());
        assert!(!e.timer && e.ft8_guard.is_some());
        e.hw.reg_fail = None;
        assert!(e.ft8_stop());
        assert!(!e.timer && e.ft8_guard.is_none());
        e.hw.during_wait = Some(1);
        let start = e.hw.log.len();
        assert!(e.ft8_key().is_err());
        assert!(!e.hw.log[start..].iter().any(|(_, v)| matches!(v, Ev::Key(_) | Ev::Pa(1..))));
    }

    #[test]
    fn owner_defers_watch_and_trim_until_a_full_same_frequency_tune() {
        for ssb in [true, false] {
            let mut e = Emu::new();
            e.ready();
            if ssb { keyed_usb(&mut e); } else { e.ft8_key().unwrap(); }
            let want = Some((e.live_slot, DIAL));
            e.tuned[CHIP as usize] = want;
            let mut trim = Some(42);
            let mut watched = false;
            for now in (0..=12_700).step_by(100) {
                assert!(e.life.owns(false));
                if block_on(life::service(&mut e, now, false, !ssb)) != life::Turn::Owned {
                    watched = true;
                    trim.take();
                }
            }
            assert!(!watched);
            assert_eq!(trim, Some(42));
            if ssb { e.ssb_stop(); }
            assert!(!e.life.owns(false));
            assert!(e.life.owns(true));
            assert_eq!(block_on(life::service(&mut e, 12_800, false, !ssb)), if ssb { life::Turn::Receive } else { life::Turn::Hf });
            assert_eq!(trim.take(), Some(42));
            assert!(!crate::chip::tune_unchanged(e.tuned[CHIP as usize], want, false, false));
        }
    }

    #[test]
    fn independent_ft8_deadline_survives_wrap_and_a_stopped_task() {
        let mut e = Emu::new();
        e.ready();
        let t = u32::MAX - 100;
        e.now_ms = t;
        e.ft8_key().unwrap();
        let mut g = e.ft8_guard.unwrap();
        assert!(!g.expired(t.wrapping_add(250)));
        assert!(g.expired(t.wrapping_add(251)));
        assert!(!g.beat(t.wrapping_add(251)));
        for dt in (100..=12_800).step_by(100) { assert!(g.beat(t.wrapping_add(dt))); }
        assert!(g.expired(t.wrapping_add(12_891)));
        assert!(!e.ft8_guard.unwrap().watchdog_ok(t.wrapping_add(251), e.hw.stop, || {
            e.hw.stop = true;
            e.hw.pa_zero();
        }));
        assert_eq!(e.state().0, 0);
        assert!(!e.timer && e.ft8_guard.is_some());
        e.ft8_tick(t.wrapping_add(251));
        assert_eq!(e.state(), (0, None, false));
    }

    #[test]
    fn cleanup_recovers_from_five_ldo_failures_without_a_command() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        let r = ferrite_core::ssbtx::reg::LDO;
        e.hw.reg_writes[MIC as usize][r as usize] = 0;
        e.hw.reg_fail = Some((r, 5));
        e.ssb_stop();
        assert!(e.life.cleanup().is_some());
        let t = u32::MAX - 50;
        let mut last = None;
        for ms in 0..=700 {
            let count = e.hw.reg_calls;
            let turn = block_on(life::service(&mut e, t.wrapping_add(ms), false, false));
            if e.hw.reg_calls != count {
                if let Some(prev) = last { assert!(ms - prev >= 100); }
                last = Some(ms);
            }
            if turn == life::Turn::Receive {
                assert!(!e.life.owns(false));
                assert_eq!(e.state(), (0, None, false));
                return;
            }
        }
        panic!("no receive tick after the LDO recovered");
    }

    #[test]
    fn persistent_cleanup_failure_is_rate_limited() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        e.hw.reg_fail = Some((ferrite_core::ssbtx::reg::LDO, 99));
        e.ssb_stop();
        let mut attempts = 0;
        for now in 0..=350 {
            let before = e.hw.reg_calls;
            assert_eq!(block_on(life::service(&mut e, now, false, false)), life::Turn::Owned);
            if e.hw.reg_calls != before {
                attempts += 1;
                assert_eq!(now, attempts * 100);
            }
            assert_eq!(e.state().0, 0);
        }
        assert_eq!(attempts, 3);
        assert!(e.life.cleanup().is_some());
    }

    #[test]
    fn stop_behind_ft8_start_inhibits_tone_power() {
        use ferrite_core::cmdq::{CmdRing, Unkeys};
        let mut q = CmdRing::<4>::new();
        q.push(RadioCmd::Ft8Tx(1));
        q.push(RadioCmd::Ft8Stop);
        let mut taken = Unkeys::default();
        taken.take(&q.pop().unwrap());
        assert!(taken.over(q.unkeys()));
        let mut e = Emu::new();
        e.ready();
        e.unkeys_published = q.unkeys() as u32;
        assert!(e.ft8_key().is_err());
        assert!(!e.hw.log.iter().any(|(_, v)| matches!(v, Ev::Key(_) | Ev::Pa(1..))));
        assert!(!e.hw.reg_log.iter().any(|&(_, r, v)| r == bk4829::reg::POWER && v == ferrite_core::ssbtx::val::POWER_TONE));
        taken.take(&q.pop().unwrap());
        assert!(!taken.over(q.unkeys()));
    }

    #[test]
    fn battery_drop_during_ft8_stops_the_slot() {
        let mut e = Emu::new();
        e.ready();
        e.ft8_key().unwrap();
        e.batt_ok = false;
        e.ft8_tick(100);
        e.ft8_tick(200);
        assert!(e.life.ft8_active());
        e.ft8_tick(250);
        assert!(!e.life.owns(false));
        assert_eq!(e.state(), (0, None, false));
    }

    #[test]
    fn failed_cleanup_is_not_an_active_transmission() {
        let mut e = Emu::new();
        keyed_usb(&mut e);
        e.hw.reg_fail = Some((bk4829::reg::POWER, 99));
        assert!(!e.dispatch(RadioCmd::Broadcast(ferrite_core::msg::BroadcastCmd::Off)));
        assert!(e.life.cleanup().is_some());
        assert_eq!(e.refused, Some(Refusal::CleanupPending));
    }
}
