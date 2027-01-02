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
//! the shared finalizer. The lifecycle itself (start, edge result, halt, recovery, cancel) lives in
//! `ferrite_radio::life`, so the firmware and the host emulation cannot drift.

use super::*;
use ferrite_radio::life;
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
/// First missed deadline, retained until the transmit chip acknowledges POWER off.
static STALLED_AT: AtomicU32 = AtomicU32::new(0);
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
        STALLED_AT.store(now_us(), Relaxed);
        STOP.store(true, core::sync::atomic::Ordering::Release);
        // The one bias write that does not need the bus: DAC2 to 0 V, in the interrupt.
        crate::hal::pa::zero();
    }
    crate::hal::edge::arm(crate::hal::edge::now().wrapping_add(STEP_TICKS));
    EDGE.signal(());
}

// Only the slot tick refreshes this clock. The main executor can sample it without the bus.
static FT8: critical_section::Mutex<core::cell::Cell<Option<life::Ft8Guard>>> =
    critical_section::Mutex::new(core::cell::Cell::new(None));

/// The independent watchdog must expire if the radio task cannot complete the unkey.
pub(crate) fn watchdog_ok() -> bool {
    critical_section::with(|cs| {
        if let Some(g) = FT8.borrow(cs).get() {
            g.watchdog_ok(now_ms() as u32, stopped(), || {
                STOP.store(true, Relaxed);
                crate::hal::pa::zero();
            })
        } else {
            !stopped() || !life::overdue(now_us(), STALLED_AT.load(Relaxed))
        }
    })
}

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
    /// Card lode-pa-cal: the armed calibration point, if this key-up is a calibration one.
    pub cal_point: Option<u8>,
    /// The point’s DAC scaled to the factory Low level; never above it (lode-pa-cal H1).
    pub cal_dac: u8,
    /// When the calibration key-up started (the three-second limit).
    pub cal_start_us: u32,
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
        let sl = slot as usize % SLOTS;
        let s4 = slot as usize % 4;
        // The stored user table is published by the store as bytes (lode-pa-cal H5).
        self.tx.pa_table = ferrite_core::pacal::pa_table();
        // Card lode-pa-cal: an armed point keys USB on the lowest power, whatever the slot’s SsbTx setting.
        let cal = self.tx.pa_cal_arm;
        let mode = if cal.is_some() { 1 } else { self.tx.ssb_mode[sl] };
        if mode == 0 {
            return;
        }
        let lsb = mode == 2;
        // The shared gate: the plan, the calibration update, the common hardware checks and the
        // sequencer's own check. The HF slot (3) has no entry in the three-slot array, so its frequency
        // comes from the queued plan.
        let plan_f = self.tx.plan.map_or(0, |p| p.0);
        // Card lode-pa-cal: the radio’s own region must be the US; an unknown or other region refuses.
        if cal.is_some() && !matches!(self.tx.region, Some((Region::Us, _))) {
            return self.refuse(slot, Refusal::OutOfBand);
        }
        let (plan, _req) = match self.tx_gate(slot, true, true, true, plan_f, Region::Us, false, 0, TxKind::Voice, if cal.is_some() { 0 } else { self.tx.power[s4] }, None) {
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
        let power = if cal.is_some() { 0 } else { self.tx.power[s4] };
        let base_pa = match self.tx.cal.map(|c| c.pa(f, power)) {
            Some(Ok(pa)) => pa,
            Some(Err(why)) => return self.refuse(slot, why),
            None => return self.refuse(slot, Refusal::NotCalibrated),
        };
        // The calibration point drives DAC2 at its share of the factory Low level, never above it
        // (lode-pa-cal H1). A zero level refuses: nothing may key.
        let cal_drive = match cal {
            Some((_, dac)) => match ferrite_app::pacal::cal_drive(dac, base_pa) {
                Some(v) => v,
                None => return self.refuse(slot, Refusal::NotCalibrated),
            },
            None => 0,
        };
        // SCAN-30.5, WATCH-2.2: the second receive paths off before the transmit select, as every key-up.
        self.tx_paths_off().await;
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
        if !life::setup(self, &up).await {
            return self.refuse(slot, Refusal::Locked);
        }
        log(b"ssb key ", dial_hz);
        // The arm is taken by this key-up; the session’s own clock starts here (lode-pa-cal H4).
        if cal.is_some() {
            if !self.tx.pa_cal_had_key {
                self.tx.pa_cal_started_us = now_us;
            }
            self.tx.pa_cal_last_key_us = now_us;
            self.tx.pa_cal_had_key = true;
            self.tx.pa_cal_arm = None;
        }
        self.live.tx.keyed = true;
        self.tx.chip = Some(chip);
        self.tx.ssb = Some(SsbRun {
            lsb,
            base_pa,
            modu: Modulator::new(!lsb),
            mic: MicFrontEnd::new(10),
            pa: PaBias::new(self.tx.pa_table),
            df_err: 0,
            m0: 128,
            slope: NonZeroU16::new(SLOPE_1E4).unwrap(),
            batt_us: now_us,
            cal_point: cal.map(|(p, _)| p),
            cal_dac: cal_drive,
            cal_start_us: now_us,
        });
    }

    /// The Radio task woken by [`EDGE`]: one 6 kHz step. The stall latch ends it; otherwise the microphone is
    /// read, the modulator and the sequencer step run, and the log reaches the pins and the bus. A running SSB
    /// also enforces the PIN lock and the battery, sampled at a bounded interval.
    pub(super) async fn ssb_edge(&mut self) {
        let Some(mut run) = self.tx.ssb.take() else { return };
        let now_us = now_us();
        if STOP.load(Relaxed) {
            life::finalize(self).await;
            log(b"ssb stall", 0);
            return;
        }
        // The running backstop: a PIN-locked radio or a battery under load ends the transmission, through the
        // complete exit. The battery is sampled at a bounded interval, not at every 6 kHz step.
        if now_us.wrapping_sub(run.batt_us) >= BATT_SAMPLE_US {
            run.batt_us = now_us;
            if !self.battery_ok() {
                life::finalize(self).await;
                log(b"ssb battery", 0);
                return;
            }
        }
        if crate::chan::PIN_LOCKED.load(Relaxed) {
            life::finalize(self).await;
            log(b"ssb pin", 0);
            return;
        }
        SENT.store(CHANGES.load(Relaxed), Relaxed);
        let (pcm, m, bias) = if let Some(p) = run.cal_point {
            // Card lode-pa-cal: DAC2 at the scaled point, no microphone, for at most three seconds and
            // inside the session’s five minutes. The exit is the sequencer’s own clean key-down.
            if ferrite_app::pacal::cal_limit_reached(run.cal_start_us, now_us)
                || !ferrite_app::pacal::cal_session_ok(self.tx.pa_cal_started_us, now_us)
            {
                life::finalize(self).await;
                log(b"pa cal limit", p as u32);
                return;
            }
            (0i16, run.m0, run.cal_dac)
        } else {
            let raw = crate::hal::adc::read(crate::hal::adc::CH_PA2);
            let pcm = run.mic.sample_pcm(raw);
            let (env, df) = run.modu.step_6k(pcm);
            let df = ussb::df::limit(df, run.lsb);
            let m = ussb::df::step(df, run.lsb, run.m0, run.slope, &mut run.df_err);
            run.m0 = m;
            let bias = run.pa.pa_dac(run.base_pa, env);
            (pcm, m, bias)
        };
        life::edge(self, now_us, pcm, bias, m).await;
        if self.ssb_active() {
            if stopped() {
                life::finalize(self).await;
            } else {
                self.tx.ssb = Some(run);
            }
        }
    }

    fn ssb_timer_start(&mut self) {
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
pub(crate) fn now_us() -> u32 {
    embassy_time::Instant::now().as_micros() as u32
}

impl life::Driver for Radio {
    type Io = Self;
    fn io(&mut self) -> &mut Self { self }
    fn life(&mut self) -> &mut life::Life { &mut self.tx.life }
    fn cancelled(&mut self, slot: u8) -> bool { self.ssb_cancelled(slot) }
    fn guard(&mut self, ft8: Option<life::Ft8Guard>) {
        if ft8.is_some() {
            critical_section::with(|cs| FT8.borrow(cs).set(ft8));
        } else {
            self.ssb_timer_start();
        }
    }
    fn beat(&mut self, now: u32, sample_battery: bool) -> bool {
        if sample_battery && !self.battery_ok() { return false; }
        critical_section::with(|cs| {
            let cell = FT8.borrow(cs);
            let Some(mut g) = cell.get() else { return false };
            if stopped() || !g.beat(now) { return false; }
            cell.set(Some(g));
            true
        })
    }
    fn disable_ssb(&mut self, index: usize) { self.tx.ssb_mode[index] = 0; }
    fn reject(&mut self, slot: u8) { self.refuse(slot, Refusal::CleanupPending); }
    fn retire(&mut self) {
        critical_section::with(|cs| {
            FT8.borrow(cs).set(None);
            if ARMED.swap(false, Relaxed) {
                crate::hal::edge::stop();
                EDGE.reset();
            }
            STOP.store(false, Relaxed);
        });
    }
    async fn release(&mut self, mic: Option<u8>) {
        self.tx.ssb = None;
        if let Some(n) = mic { self.ssb_mic_off(n); }
        radio_chip::release_rx(&mut self.tuned, &mut self.sq_key, &mut self.rx_set, &mut self.woke, &mut self.maybe_awake, mic);
        // release_rx invalidates both tunes. Put every kept receiver and supply to sleep
        // before clearing its bookkeeping. Wake uses the next tick to tune again.
        self.ldo_release();
        self.save.activity(now_ms());
        self.live.rx_asleep = self.save.asleep();
        self.hf_resume = self.hf.is_some();
        self.light = [None; 2];
        self.sq_regs = [None; 2];
        self.live.tx.mic_src = 0;
        self.live.tx.keyed = false;
        self.tx.chip = None;
        self.gate_busy_clear();
        self.xb_hold(false).await;
    }
}
