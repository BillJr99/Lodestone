//! SSB voice transmit: the firmware caller for the shared [`ferrite_radio::life::Life`] lifecycle.
//! Off by default and only in the `tx` image: nothing runs unless the user keys the active slot's PTT
//! in USB or LSB, and the whole signal must sit inside a US phone segment.
//!
//! The 6 kHz step is TMR5, as `afsk-bk` uses it. The interrupt counts the step, arms the next one and, when the
//! Radio task has not taken a step for three periods (500 us), latches the stop and drives DAC2 to 0 V itself, so
//! a stuck task cannot leave the bias up. The Radio task, woken on [`EDGE`], reads the microphone, runs the
//! `ussb` modulator and the sequencer's step, and carries the log to the pins and the bus.
//!
//! Every exit is the sequencer's clean key-down: PTT release, link loss, PIN, stall and the time limit all call
//! [`Radio::ssb_stop`]. The lifecycle itself (start, edge result, halt, recovery, cancel) lives in
//! `ferrite_radio::life`, so the firmware and the host emulation cannot drift.

use super::*;
use core::num::NonZeroU16;
use core::sync::atomic::{AtomicBool, AtomicU32, Ordering::Relaxed};
use embassy_sync::blocking_mutex::raw::CriticalSectionRawMutex as M;
use embassy_sync::signal::Signal;
use ferrite_core::path::Sel;
use ferrite_core::ssbtx::KeyUp;
use ussb::{MicFrontEnd, Modulator, PaBias};

/// TMR5's priority: the time driver's (4), above every executor.
const PRIO: u8 = 4;
/// One 6 kHz step in TMR5 ticks: 1.2 MHz / 6 kHz.
const STEP_TICKS: u16 = 200;
/// Three periods with no serviced step is a stall (500 us).
const STALL_STEPS: u32 = 3;
/// The `REG_40` slope in 1e-4 Hz per mantissa bit. Hiram measured 15.61x his `exp = 2` slope; ours is a bench
/// number, so it is a named constant the bench replaces, not a copied one.
const SLOPE_1E4: u16 = 10_000;

/// Steps the timer has raised.
static CHANGES: AtomicU32 = AtomicU32::new(0);
/// Steps the Radio task has carried out.
static SENT: AtomicU32 = AtomicU32::new(0);
/// The interrupt's stall latch.
pub(crate) static STOP: AtomicBool = AtomicBool::new(false);
/// The SSB step timer is armed: the TMR5 interrupt belongs to it (a bench `afsk-bk` otherwise).
static ARMED: AtomicBool = AtomicBool::new(false);
/// A step was raised: the Radio task's wake.
pub(super) static EDGE: Signal<M, ()> = Signal::new();

/// TMR5's interrupt: count the step, latch and zero the bias on a stall, arm the next step, wake the Radio task.
pub fn on_interrupt() {
    crate::hal::edge::ack();
    let n = CHANGES.fetch_add(1, Relaxed) + 1;
    if !STOP.load(Relaxed) && n.saturating_sub(SENT.load(Relaxed)) >= STALL_STEPS {
        STOP.store(true, Relaxed);
        // The one bias write that does not need the bus: DAC2 to 0 V, in the interrupt.
        crate::hal::pa::zero();
    }
    crate::hal::edge::arm(crate::hal::edge::now().wrapping_add(STEP_TICKS));
    EDGE.signal(());
}

/// Whether the interrupt's stall latch is set: no positive PA drive may be written after it.
pub(crate) fn stopped() -> bool {
    STOP.load(Relaxed)
}

/// The running SSB transmission's DSP state. The lifecycle (sequencer, chips, cleanup) is
/// [`crate::Tx::life`], shared with the host emulation.
pub(super) struct SsbRun {
    pub lsb: bool,
    pub base_pa: u8,
    pub modu: Modulator,
    pub mic: MicFrontEnd,
    pub pa: PaBias,
    pub df_err: i32,
    pub m0: u8,
    pub slope: NonZeroU16,
    /// When the battery was last sampled (the running SSB backstop reads it at a bounded interval).
    pub batt_us: u32,
}

/// The running SSB battery sample interval: the 6 kHz step must not read the ADC every step.
const BATT_SAMPLE_US: u32 = 250_000;

/// Map the sequencer's own refusal onto the radio's.
fn map_ssb_refusal(r: ferrite_core::ssbtx::Refusal) -> Refusal {
    match r {
        ferrite_core::ssbtx::Refusal::InProgress => Refusal::InProgress,
        ferrite_core::ssbtx::Refusal::ReceiveOnlyHere => Refusal::ReceiveOnlyHere,
        ferrite_core::ssbtx::Refusal::NotPhoneSegment => Refusal::OutOfBand,
    }
}

impl Radio {
    /// Whether an SSB transmission is running.
    pub(super) fn ssb_active(&self) -> bool {
        self.tx.life.ssb_active()
    }

    /// Whether a command ends the running SSB transmission: the slot's SSB mode turned off, the slot turned off,
    /// the slot's channel or the radio's mode changed, or power save or power off. The command is applied only
    /// after the exit completes, so the transmission never carries on with its feature or slot gone.
    pub(super) fn ssb_disabled_by(&self, c: &RadioCmd) -> bool {
        let slot = self.tx.life.slot();
        match c {
            // The mode entry is indexed modulo SLOTS, exactly as `ssb_key` reads it: an HF slot 3
            // aliases entry 0, so slot 0's SsbTx parameter is the one that controls it.
            RadioCmd::SlotParam { slot: s, param: Param::SsbTx, value: 0 } => *s as usize % SLOTS == slot as usize % SLOTS,
            RadioCmd::SlotOff(m) => m & 1 << slot != 0,
            RadioCmd::TuneSlot { slot: s, .. } | RadioCmd::TuneManaged { slot: s, .. } => *s == slot,
            RadioCmd::Hf { on: true, .. } => true,
            RadioCmd::Broadcast(BroadcastCmd::Fm(_) | BroadcastCmd::Am(_)) => true,
            RadioCmd::Crossband(Some(_)) => true,
            RadioCmd::SatRx(_) | RadioCmd::SatUp(_) => true,
            RadioCmd::Shutdown => true,
            RadioCmd::BatterySave(_) | RadioCmd::LowPower(_) => true,
            _ => false,
        }
    }

    /// A release, a link cut, the PIN lock or the battery ending the run during its setup: the key-up is not
    /// made, the radio is cleaned up and no run is installed.
    fn ssb_cancelled(&mut self, slot: u8) -> bool {
        self.key_up_over(slot)
            || crate::chan::PIN_LOCKED.load(Relaxed)
            || !self.battery_ok()
    }

    /// The user's PTT on a USB or LSB slot: key the SSB path. `Radio.path.keyed()` is the owner's own occupancy
    /// flag, so a second transmission is refused before any action. The region comes from the last `TxPlan`; an
    /// unknown region is refused rather than assumed US. The whole signal must sit inside a US phone segment.
    pub(super) async fn ssb_key(&mut self, slot: u8) {
        // The two transmit paths are exclusive: stop an FT8 run first, and only key SSB when the
        // exit restored the radio. A failed exit blocks this key-up like every other.
        if self.tx.life.ft8_active() && ferrite_radio::ft8seq::ptt_refused(self.ft8_stop().await) {
            return self.refuse(slot, Refusal::Locked);
        }
        if self.tx.life.cleanup.is_some() {
            return self.refuse(slot, Refusal::Locked);
        }
        let sl = slot as usize % SLOTS;
        let s4 = slot as usize % 4;
        let mode = self.tx.ssb_mode[sl];
        if mode == 0 {
            return;
        }
        let lsb = mode == 2;
        // The shared gate: the plan, the calibration update, the common hardware checks and the
        // sequencer's own check. The HF slot (3) has no entry in the three-slot array, so its frequency
        // comes from the queued plan.
        let plan_f = self.tx.plan.map_or(0, |p| p.0);
        let (plan, _req) = match self.tx_gate(slot, true, true, true, plan_f, Region::Us, false, 0, TxKind::Voice, self.tx.power[s4], None) {
            Ok(v) => v,
            Err(why) => return self.refuse(slot, why),
        };
        let Some((f, region, _extend, _flags)) = plan else {
            return self.refuse(slot, Refusal::Locked);
        };
        let dial_hz = f * 10;
        if !ferrite_core::txplan::ssb_in_segment(dial_hz, lsb) {
            return self.refuse(slot, Refusal::OutOfBand);
        }
        let chip = Sel::tx(f).chip();
        if !self.has(chip) {
            return self.refuse(slot, Refusal::Locked);
        }
        let mic_chip = chip ^ 1;
        if !self.has(mic_chip) {
            return self.refuse(slot, Refusal::ReceiveOnlyHere);
        }
        let power = self.tx.power[s4];
        let base_pa = match self.tx.cal.map(|c| c.pa(f, power)) {
            Some(Ok(pa)) => pa,
            Some(Err(why)) => return self.refuse(slot, why),
            None => return self.refuse(slot, Refusal::NotCalibrated),
        };
        // The chip setup the ordinary transmit path does before it keys: tuned there, powered, quieted
        // and set up, so the key read-back checks the approved carrier rather than the last tuned one.
        self.tx.data = None;
        self.tx.pa = base_pa;
        self.tx.fault = false;
        self.tuned[chip as usize] = Some((slot, f));
        self.ldo_on(chip);
        let narrow = if slot < SLOTS as u8 { self.slots[sl].narrow } else { self.hf.is_some_and(|h| h.mode == 1) };
        let setup = self.tx_chip_setup(f, narrow, self.tx.tone[s4], false);
        radio_chip::tx_setup(&mut self.chip(chip), &setup);
        self.tx_chip_quiet(chip);
        self.rx_set[chip as usize] = None; // SQL-18.10: the next receive tune is the full one
        self.live.tx = TxLive { keyed: false, slot, mic: 0, refused: None, refusals: self.live.tx.refusals, dtmf_sent: self.live.tx.dtmf_sent, voice: self.live.tx.voice, ptt_stuck: self.live.tx.ptt_stuck, mic_src: 0 };
        let reg30 = self.chip(mic_chip).read(ferrite_core::ssbtx::reg::POWER);
        let k = KeyUp { region, dial_hz, lsb, base_pa, tx_chip: chip, mic_chip };
        let now_us = now_us();
        let up = match self.tx.life.ssb_start(slot, &k, self.path.keyed().is_some(), reg30, now_us) {
            Ok(up) => up,
            Err(why) => return self.refuse(slot, map_ssb_refusal(why)),
        };
        self.ssb_mic_on(mic_chip);
        // D4: the release, the link cut, the PIN or the battery can arrive during the pre-key wait.
        // Split the list at its chip-key step and recheck before the chip is keyed.
        let key_at = ferrite_radio::life::Life::key_step(&up).unwrap_or(up.len());
        let pre = ferrite_radio::ssbseq::run_range(self, chip, mic_chip, &up, 0, key_at, ferrite_radio::ssbseq::Mode::KeyUp).await;
        if let Err(f) = pre {
            self.ssb_mic_off(mic_chip);
            let down = self.tx.life.halt();
            let ok = ferrite_radio::ssbseq::run(self, chip, mic_chip, &down, ferrite_radio::ssbseq::Mode::Exit).await.is_ok();
            self.tx.life.finished(&down, ok, chip, mic_chip, true);
            log(b"ssb key fault ", match f { ferrite_radio::ssbseq::Fault::Spi(r) => r as u32, ferrite_radio::ssbseq::Fault::ChipKey(n) => n as u32 });
            return self.refuse(slot, Refusal::Locked);
        }
        if self.ssb_cancelled(slot) {
            self.ssb_mic_off(mic_chip);
            let down = self.tx.life.halt();
            let ok = ferrite_radio::ssbseq::run(self, chip, mic_chip, &down, ferrite_radio::ssbseq::Mode::Exit).await.is_ok();
            self.tx.life.finished(&down, ok, chip, mic_chip, true);
            self.live.tx.keyed = false;
            self.tx.chip = None;
            log(b"ssb cancelled", 0);
            return self.refuse(slot, Refusal::Locked);
        }
        if let Err(f) = ferrite_radio::ssbseq::run_range(self, chip, mic_chip, &up, key_at, up.len(), ferrite_radio::ssbseq::Mode::KeyUp).await {
            self.ssb_mic_off(mic_chip);
            let down = self.tx.life.halt();
            let ok = ferrite_radio::ssbseq::run(self, chip, mic_chip, &down, ferrite_radio::ssbseq::Mode::Exit).await.is_ok();
            self.tx.life.finished(&down, ok, chip, mic_chip, true);
            log(b"ssb key fault ", match f { ferrite_radio::ssbseq::Fault::Spi(r) => r as u32, ferrite_radio::ssbseq::Fault::ChipKey(n) => n as u32 });
            return self.refuse(slot, Refusal::Locked);
        }
        log(b"ssb key ", dial_hz);
        self.live.tx.keyed = true;
        self.tx.chip = Some(chip);
        self.ssb_timer_start(chip);
        self.tx.ssb = Some(SsbRun {
            lsb,
            base_pa,
            modu: Modulator::new(!lsb),
            mic: MicFrontEnd::new(10),
            pa: PaBias::new(ussb::pa::DEFAULT_LUT),
            df_err: 0,
            m0: 128,
            slope: NonZeroU16::new(SLOPE_1E4).unwrap(),
            batt_us: now_us,
        });
    }

    /// The Radio task woken by [`EDGE`]: one 6 kHz step. The stall latch ends it; otherwise the microphone is
    /// read, the modulator and the sequencer step run, and the log reaches the pins and the bus. A running SSB
    /// also enforces the PIN lock and the battery, sampled at a bounded interval.
    pub(super) async fn ssb_edge(&mut self) {
        let Some(mut run) = self.tx.ssb.take() else { return };
        let now_us = now_us();
        if STOP.load(Relaxed) {
            self.tx.life.stall();
            self.ssb_halt().await;
            log(b"ssb stall", 0);
            return;
        }
        // The running backstop: a PIN-locked radio or a battery under load ends the transmission, through the
        // complete exit. The battery is sampled at a bounded interval, not at every 6 kHz step.
        if now_us.wrapping_sub(run.batt_us) >= BATT_SAMPLE_US {
            run.batt_us = now_us;
            if !self.battery_ok() {
                self.ssb_halt().await;
                log(b"ssb battery", 0);
                return;
            }
        }
        if crate::chan::PIN_LOCKED.load(Relaxed) {
            self.ssb_halt().await;
            log(b"ssb pin", 0);
            return;
        }
        let chip = self.tx.life.chip();
        SENT.store(CHANGES.load(Relaxed), Relaxed);
        let raw = crate::hal::adc::read(crate::hal::adc::CH_PA2);
        let pcm = run.mic.sample_pcm(raw);
        let (env, df) = run.modu.step_6k(pcm);
        let df = ussb::df::limit(df, run.lsb);
        let m = ussb::df::step(df, run.lsb, run.m0, run.slope, &mut run.df_err);
        run.m0 = m;
        let bias = run.pa.pa_dac(run.base_pa, env);
        let out = self.tx.life.ssb_edge(now_us, pcm, bias, m);
        // A tick that keys down (the time limit) has already run the exit: it must use the unkey path, which
        // retries a failed write and drives the PA line off, never the key-up path that stops at the first fault.
        let mode = if self.tx.life.ssb_active() { ferrite_radio::ssbseq::Mode::KeyUp } else { ferrite_radio::ssbseq::Mode::Exit };
        if let Err(f) = ferrite_radio::ssbseq::run(self, chip, self.tx.life.mic_chip(), &out, mode).await {
            let chip = self.tx.life.chip();
            let mic = self.tx.life.mic_chip();
            let down = self.tx.life.halt();
            let ok = ferrite_radio::ssbseq::run(self, chip, mic, &down, ferrite_radio::ssbseq::Mode::Exit).await.is_ok();
            self.tx.life.finished(&down, ok, chip, mic, true);
            log(b"ssb fault ", match f { ferrite_radio::ssbseq::Fault::Spi(r) => r as u32, ferrite_radio::ssbseq::Fault::ChipKey(n) => n as u32 });
            return;
        }
        // The interrupt may have latched a stall while the step ran: an observed stop leads to the complete
        // exit, and the guarded PA write cannot put drive back after the interrupt's zero.
        if STOP.load(Relaxed) {
            self.tx.life.stall();
            self.ssb_halt().await;
            log(b"ssb stall", 0);
            return;
        }
        if self.tx.life.ssb_active() {
            self.tx.ssb = Some(run);
        } else {
            self.ssb_halt().await;
            log(b"ssb done", 0);
        }
    }

    /// The user's release, a link loss, a PIN or the time limit: the sequencer's clean key-down, at once.
    pub(super) async fn ssb_stop(&mut self) {
        if self.tx.ssb.take().is_none() {
            // No run, but a failed exit may still be open: a stop is the recovery.
            if self.tx.life.cleanup.is_some() {
                self.ssb_halt().await;
                log(b"ssb recover", 0);
            }
            return;
        }
        self.ssb_halt().await;
        log(b"ssb stop", 0);
    }

    /// Zero the PA, retire the step timer, run the exit and put the microphone chip back. A failed exit is
    /// retained by the shared lifecycle until a later run of its list verifies.
    async fn ssb_halt(&mut self) {
        let chip = self.tx.life.chip();
        let mic_chip = self.tx.life.mic_chip();
        let down = self.tx.life.halt();
        // D5: the bias is zeroed synchronously first, while the stall backstop is still armed; the timer
        // is retired next; the latches clear only after the exit's writes are done.
        crate::hal::pa::zero();
        crate::hal::edge::stop();
        CHANGES.store(0, Relaxed);
        SENT.store(0, Relaxed);
        EDGE.reset();
        let ok = ferrite_radio::ssbseq::run(self, chip, mic_chip, &down, ferrite_radio::ssbseq::Mode::Exit).await.is_ok();
        STOP.store(false, Relaxed);
        ARMED.store(false, Relaxed);
        self.tx.life.latch_clear();
        self.tx.life.finished(&down, ok, chip, mic_chip, true);
        self.ssb_mic_off(mic_chip);
        self.live.tx.keyed = false;
        self.tx.chip = None;
    }

    /// Arm the 6 kHz step timer.
    fn ssb_timer_start(&mut self, _chip: u8) {
        CHANGES.store(0, Relaxed);
        SENT.store(0, Relaxed);
        STOP.store(false, Relaxed);
        EDGE.reset();
        ARMED.store(true, Relaxed);
        let t0 = crate::hal::edge::start(PRIO);
        crate::hal::edge::arm(t0.wrapping_add(STEP_TICKS));
    }

    /// The microphone chip's route and the accessory amplifiers, before the key-up's log writes its registers.
    fn ssb_mic_on(&mut self, mic_chip: u8) {
        let src = self.mic_route();
        let _ = src;
        crate::board::AMP_EN[0].write(false);
        crate::board::AMP_EN[1].write(false);
        self.ldo_on(mic_chip);
        log(b"ssb mic on", mic_chip as u32);
    }

    /// The microphone chip back to sleep, after the exit. The exit list clears the HF TX select and unmutes the
    /// receiver; the microphone's own ownership and the accessory amplifier hold go back here, as the ordinary
    /// unkey does.
    fn ssb_mic_off(&mut self, mic_chip: u8) {
        if self.has(mic_chip) {
            self.chip(mic_chip).tx_off();
        }
        crate::board::ACC_ROUTE.write(super::tx::acc_plugged());
        if super::RADIO_MIC.swap(false, core::sync::atomic::Ordering::Relaxed) {
            super::pb8(false);
        }
        log(b"ssb mic off", mic_chip as u32);
    }
}

/// Whether the SSB step timer is armed (the TMR5 interrupt belongs to it).
#[allow(dead_code)]
pub fn on_timer() -> bool {
    ARMED.load(Relaxed)
}

/// The microsecond clock (TMR7), the same zero the sequencer's key-up time uses.
fn now_us() -> u32 {
    embassy_time::Instant::now().as_micros() as u32
}
