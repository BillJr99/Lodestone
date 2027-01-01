//! SSB voice transmit: the firmware caller for [`ferrite_core::ssbtx::Ssb`] through
//! [`ferrite_radio::ssbseq`]. Off by default and only in the `tx` image: nothing runs unless the user keys the
//! active slot's PTT in USB or LSB, and the whole signal must sit inside a US phone segment.
//!
//! The 6 kHz step is TMR5, as `afsk-bk` uses it. The interrupt counts the step, arms the next one and, when the
//! Radio task has not taken a step for three periods (500 us), latches the stop and drives DAC2 to 0 V itself, so
//! a stuck task cannot leave the bias up. The Radio task, woken on [`EDGE`], reads the microphone, runs the
//! `ussb` modulator and the sequencer's step, and carries the log to the pins and the bus.
//!
//! Every exit is the sequencer's clean key-down: PTT release, link loss, PIN, stall and the time limit all call
//! [`Radio::ssb_stop`].

use super::*;
use core::num::NonZeroU16;
use core::sync::atomic::{AtomicBool, AtomicU32, Ordering::Relaxed};
use embassy_sync::blocking_mutex::raw::CriticalSectionRawMutex as M;
use embassy_sync::signal::Signal;
use ferrite_core::path::Sel;
use ferrite_core::ssbtx::{KeyUp, Log};
use ferrite_radio::ssbseq::{self, Fault, Seq, LIMIT_US};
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
static STOP: AtomicBool = AtomicBool::new(false);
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

/// The running SSB transmission.
pub(super) struct SsbRun {
    pub seq: Seq,
    pub chip: u8,
    pub mic_chip: u8,
    pub lsb: bool,
    pub base_pa: u8,
    pub modu: Modulator,
    pub mic: MicFrontEnd,
    pub pa: PaBias,
    pub df_err: i32,
    pub m0: u8,
    pub slope: NonZeroU16,
}

impl Radio {
    /// Whether an SSB transmission is running.
    pub(super) fn ssb_active(&self) -> bool {
        self.tx.ssb.as_ref().is_some_and(|r| r.seq.active())
    }

    /// The user's PTT on a USB or LSB slot: key the SSB path. `Radio.path.keyed()` is the owner's own occupancy
    /// flag, so a second transmission is refused before any action. The region comes from the last `TxPlan`; an
    /// unknown region is refused rather than assumed US. The whole signal must sit inside a US phone segment.
    pub(super) async fn ssb_key(&mut self, slot: u8) {
        // The two transmit paths are exclusive: stop an FT8 run first, and only key SSB when the
        // exit restored the radio.
        if self.ft8.is_some() && ferrite_radio::ft8seq::ptt_refused(self.ft8_stop().await) {
            log(b"ssb ft8 exit fault", 0);
            return;
        }
        let mode = self.tx.ssb_mode[slot as usize % SLOTS];
        if mode == 0 {
            return;
        }
        let lsb = mode == 2;
        // The shared gate: the plan, the calibration update, the common hardware checks and the
        // sequencer's own check.
        let plan = match self.tx_gate(slot, true, true, self.slots[slot as usize % 4].freq, Region::Us, false, 0, TxKind::Voice, self.tx.power[slot as usize % 4], None) {
            Ok((p, _req)) => p,
            Err(why) => {
                log(b"ssb gate refused ", why as u32);
                return;
            }
        };
        let Some((f, region, _extend, _flags)) = plan else {
            log(b"ssb no plan", 0);
            return;
        };
        let dial_hz = f * 10;
        if !ferrite_core::txplan::ssb_in_segment(dial_hz, lsb) {
            log(b"ssb segment", dial_hz);
            return;
        }
        let chip = Sel::tx(f).chip();
        if !self.has(chip) {
            log(b"ssb no chip", chip as u32);
            return;
        }
        let mic_chip = chip ^ 1;
        if !self.has(mic_chip) {
            log(b"ssb no mic chip", mic_chip as u32);
            return;
        }
        let base_pa = match self.tx.cal.map(|c| c.pa(f, self.tx.power[slot as usize % 4])) {
            Some(Ok(pa)) => pa,
            Some(Err(why)) => {
                log(b"ssb pa refused ", why as u32);
                return;
            }
            None => {
                log(b"ssb not calibrated", 0);
                return;
            }
        };
        let reg30 = self.chip(mic_chip).read(ferrite_core::ssbtx::reg::POWER);
        let k = KeyUp { region, dial_hz, lsb, base_pa, tx_chip: chip, mic_chip };
        let mut seq = Seq::new();
        let mut up = Log::new();
        let now_us = now_us();
        if let Err(why) = seq.start(&k, self.path.keyed().is_some(), reg30, now_us, LIMIT_US, &mut up) {
            log(b"ssb start refused ", why as u32);
            return;
        }
        self.ssb_mic_on(mic_chip);
        if let Err(f) = ssbseq::run(self, chip, &up, ssbseq::Mode::KeyUp).await {
            self.ssb_mic_off(mic_chip);
            let mut down = Log::new();
            seq.stop_now(&mut down);
            let _ = ssbseq::run(self, chip, &down, ssbseq::Mode::Exit).await;
            log(b"ssb key fault ", match f { Fault::Spi(r) => r as u32, Fault::ChipKey(n) => n as u32 });
            return;
        }
        log(b"ssb key ", dial_hz);
        self.live.tx.keyed = true;
        self.tx.chip = Some(chip);
        self.ssb_timer_start(chip);
        self.tx.ssb = Some(SsbRun {
            seq,
            chip,
            mic_chip,
            lsb,
            base_pa,
            modu: Modulator::new(!lsb),
            mic: MicFrontEnd::new(10),
            pa: PaBias::new(ussb::pa::DEFAULT_LUT),
            df_err: 0,
            m0: 128,
            slope: NonZeroU16::new(SLOPE_1E4).unwrap(),
        });
    }

    /// The Radio task woken by [`EDGE`]: one 6 kHz step. The stall latch ends it; otherwise the microphone is
    /// read, the modulator and the sequencer step run, and the log reaches the pins and the bus.
    pub(super) async fn ssb_edge(&mut self) {
        let Some(mut run) = self.tx.ssb.take() else { return };
        let now_us = now_us();
        if STOP.load(Relaxed) {
            self.ssb_halt(&mut run).await;
            log(b"ssb stall", 0);
            return;
        }
        let chip = run.chip;
        SENT.store(CHANGES.load(Relaxed), Relaxed);
        let raw = crate::hal::adc::read(crate::hal::adc::CH_PA2);
        let pcm = run.mic.sample_pcm(raw);
        let (env, df) = run.modu.step_6k(pcm);
        let df = ussb::df::limit(df, run.lsb);
        let m = ussb::df::step(df, run.lsb, run.m0, run.slope, &mut run.df_err);
        run.m0 = m;
        let bias = run.pa.pa_dac(run.base_pa, env);
        let out = run.seq.tick(now_us, pcm, bias, m);
        // A tick that keys down (the time limit) has already run the exit: it must use the unkey path, which
        // retries a failed write and drives the PA line off, never the key-up path that stops at the first fault.
        let mode = if run.seq.active() { ssbseq::Mode::KeyUp } else { ssbseq::Mode::Exit };
        if let Err(f) = ssbseq::run(self, chip, &out, mode).await {
            self.ssb_halt(&mut run).await;
            log(b"ssb fault ", match f { Fault::Spi(r) => r as u32, Fault::ChipKey(n) => n as u32 });
            return;
        }
        if run.seq.active() {
            self.tx.ssb = Some(run);
        } else {
            self.ssb_halt(&mut run).await;
            log(b"ssb done", 0);
        }
    }

    /// The user's release, a link loss, a PIN or the time limit: the sequencer's clean key-down, at once.
    pub(super) async fn ssb_stop(&mut self) {
        let Some(mut run) = self.tx.ssb.take() else { return };
        self.ssb_halt(&mut run).await;
        log(b"ssb stop", 0);
    }

    /// Stop the timer, run the exit and put the microphone chip back.
    async fn ssb_halt(&mut self, run: &mut SsbRun) {
        crate::hal::edge::stop();
        CHANGES.store(0, Relaxed);
        SENT.store(0, Relaxed);
        STOP.store(false, Relaxed);
        ARMED.store(false, Relaxed);
        EDGE.reset();
        let mut down = Log::new();
        run.seq.stop_now(&mut down);
        let chip = run.chip;
        let mic_chip = run.mic_chip;
        let _ = ssbseq::run(self, chip, &down, ssbseq::Mode::Exit).await;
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

    /// The microphone chip back to sleep, after the exit.
    fn ssb_mic_off(&mut self, mic_chip: u8) {
        if self.has(mic_chip) {
            self.chip(mic_chip).tx_off();
        }
        crate::board::ACC_ROUTE.write(super::tx::acc_plugged());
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
