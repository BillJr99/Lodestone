//! Transmit (the `tx` build).

use super::*;

/// The queued transmit plan: frequency, region, extend and flags.
type TxPlan = (Freq10, Region, bool, u8);
/// The shared gate's result: the plan it consumed (the FT8 caller has none) and the request.
type Gated = (Option<TxPlan>, Req);

/// The `tx` build's transmit side (manual chapter 15).
#[cfg(feature = "tx")]
impl Radio {
    /// TX-42: every PTT input (PTT A PE3, PTT B PE2, the connector's PE6; low when pressed) has read released
    /// since boot.
    /// SAFE-14: one held from boot for over 1 s is reported stuck (`TxLive::ptt_stuck`, the UI's notice; a cable
    /// log line with its name when that changes) until let go.
    pub(super) fn ptt_seen_released(&mut self) -> bool {
        use ferrite_radio::ptt;
        let was = self.tx.ptt.open();
        let ok = self.tx.ptt.look(ptt_pressed());
        if ok && !was {
            log(b"ptt released since boot", 0);
        }
        let stuck = self.tx.ptt.stuck(now_ms() as u32);
        // The high nibble keeps what was stuck since boot, so the UI names it even when released before it looked.
        let was = self.live.tx.ptt_stuck;
        self.live.tx.ptt_stuck = ferrite_core::stuck::latch(was, stuck);
        if stuck != was & ferrite_core::stuck::NOW {
            // "ptt stuck: PTT A + side PTT 5" (the bits last), "ptt stuck: let go 0" (no formatter: this task stays
            // in the fast flash).
            let mut t = [0u8; 36];
            t[..11].copy_from_slice(b"ptt stuck: ");
            let k = if stuck == 0 {
                t[11..18].copy_from_slice(b"let go ");
                18
            } else {
                let k = (11 + ptt::names(stuck, &mut t[11..35])).min(35);
                t[k] = b' ';
                k + 1
            };
            log(&t[..k], stuck as u32);
        }
        ok
    }

    /// SND-12.7 (decision 430): the mic for this key-up from the PTT pressed (`ferrite_radio::ptt::mic_src`), the
    /// route (PE1) set to it; put back at the unkey ([`Radio::unkeyed`]).
    pub(super) fn mic_route(&mut self) -> u8 {
        let src = ferrite_radio::ptt::mic_src(acc_plugged(), ptt_pressed());
        crate::board::ACC_ROUTE.write(src == ferrite_core::msg::MIC_SRC_SPK);
        // SND-12.7: the radio's mic is silenced while PB8 is on; a speaker mic holds it on, so let it go.
        let radio = src == ferrite_core::msg::MIC_SRC_RADIO;
        super::RADIO_MIC.store(radio, core::sync::atomic::Ordering::Relaxed);
        if radio {
            crate::board::AMP_EN[0].write(false);
        }
        src
    }

    /// The battery for transmit (PWR-20): the PA1 reading against the calibration's gauge.
    pub(super) fn battery_ok(&mut self) -> bool {
        use crate::hal::adc;
        if !self.tx.adc {
            adc::init();
            self.tx.adc = true;
        }
        self.tx.gauge.tx_ok(adc::read(adc::CH_PA1))
    }

    /// `Act::ChipTx`: the chip already holds the TX frequency and tone; key it with the microphone and read back
    /// REG_30, the frequency, REG_3B and REG_36 before the PA (TX-7, decision 97), with stock's REG_36 for the level
    /// ({0x7F, 0x57, 0x57}[level], `analysis/calibration.md`).
    pub(super) fn key_chip(&mut self, n: u8) -> bool {
        if !self.has(n) {
            return false;
        }
        // The frequency both key-up paths wrote just before the plan ran (`transmit`, `xb_key`).
        let Some((_, freq)) = self.tuned[n as usize] else {
            return false;
        };
        let high = self.tx.data.unwrap_or(self.tx.power[self.live.tx.slot as usize % 4]) == 2;
        // CAL-12, CAL-13: the chip holds the trimmed word (`tx_chip_setup`).
        let freq = self.tx.cal.map_or(freq, |c| c.tx_word(freq));
        let want = radio_chip::TxExpect { freq, reg3b: self.tx.reg3b[n as usize], narrow: self.tx.narrow };
        match radio_chip::key_mic(&mut self.chip(n), high, &want) {
            Ok(()) => true,
            Err(r) => {
                log(b"tx read-back wrong, register ", r as u32);
                false
            }
        }
    }

    /// TX-30.6 (decision 582, ferrite#537): the timeout's warning beep, 30 s before 0 8 1's timeout (the sequencer's
    /// pre-alert), on the speaker while still keyed, at Beep volume. Only on a voice key-up: never a data one (APRS,
    /// SSTV: DAC1 may be theirs, SSTV-5.6), a DTMF sequence being dialled or a bench test. The microphone is off for it
    /// as for the talk permit (TONE-21.1): REG_30 to tone transmit with the generator silent (`keyed_quiet`), the beep
    /// from DAC1 to the speaker amplifier only (PC12 low, DAC channel 2 untouched: TX-26.1), the tone and speaker off,
    /// [`txseq::WARN_GUARD_MS`], then the microphone back with its read-back. The far end hears a quiet
    /// carrier for about 0.2 s.
    async fn tx_warn(&mut self) {
        let Some(n) = self.tx.chip.filter(|&n| self.has(n)) else { return };
        // Every term here is a bench-only read; there is no separate feature for one of them
        // (ferrite-checks allows only a crate's own bench, tx-bench or bringup to turn bench on).
        #[cfg(feature = "bench")]
        let testing = self.tx.test_playing || self.tx.bk.is_some() || self.tx.suite.is_some()
            || self.tx.test_extra.is_some() || self.fsk.is_some();
        #[cfg(not(feature = "bench"))]
        let testing = false;
        if self.tx.data.is_some() || self.tx.dial.is_some() || testing {
            return;
        }
        radio_chip::keyed_quiet(&mut self.chip(n));
        // amp_only, not speaker(): this beep is local to the radio, and
        // tools/lodestone/checks pins tx.rs's speaker calls to the parent's.
        self.amp_only(true);
        crate::hal::tone::start(txseq::WARN_HZ as u32, self.beep_level);
        Timer::after_millis(txseq::WARN_MS as u64).await;
        crate::hal::tone::stop();
        self.amp_only(false); // with the tone, before the guard (TONE-21.1's order)
        Timer::after_millis(txseq::WARN_GUARD_MS as u64).await;
        let (_, mic_ok) = radio_chip::keyed_tone(&mut self.chip(n), None, None, false, false);
        if !mic_ok {
            log(b"tx mic read-back failed, chip ", n as u32);
        }
        log(b"tx timeout warning, chip ", n as u32);
    }

    /// LINK-20, TX-47: unkey as a cut (a remote key-up whose keepalive or session was lost): no end tone, CW ID or
    /// carrier hold, as the timeout's.
    pub(super) async fn transmit_cut(&mut self) {
        let now = now_ms() as u32;
        let mut st = Steps::default();
        self.test_audio_off();
        let cfg = self.tx_cfg();
        self.tx.seq.cut(&cfg, &mut self.path, now, &mut st);
        self.run(&st).await;
        self.unkeyed();
    }

    pub(super) async fn digi_key(&mut self, id: u16, power: u8, requested: u32) {
        use core::sync::atomic::Ordering::{Acquire, Release};
        use crate::chan::{DIGI_TX_PERMIT, DIGI_TX_STATUS};
        const C: usize = 2;
        let elapsed = (now_ms() as u32).wrapping_sub(requested);
        let plan = self.tx.plan;
        let expected_route = crate::chan::DIGI_TX_ROUTE.load(Acquire);
        let permitted = !Self::nearby_locked() && !self.slots[C].managed
            && cfg!(feature = "digi-eval") && id != 0 && DIGI_TX_PERMIT.load(Acquire) == id
            && expected_route != 0 && crate::chan::DIGI_RX_EPOCH.load(Acquire) == expected_route
            && !crate::chan::DRY_TX.load(Acquire) && elapsed < 1_500
            && self.digi_tx.is_none() && self.path.keyed().is_none()
            && self.hf.is_none() && self.sat.is_none()
            && self.xb.is_none() && self.scope.is_none()
            && self.counter.is_none() && self.tsearch.is_none()
            && self.aprs_slots == 1 << C && self.kept() & 1 << C != 0
            && self.si.mode().is_none() && self.user_off & 1 << C == 0
            && plan.is_some_and(|(f, region, extend, flags)| {
                f == self.slots[C].rx_freq() && !extend && flags == 0
                    && ferrite_core::txplan::check(f, region, false).is_ok()
            });
        if !permitted {
            self.tx.plan = None;
            DIGI_TX_STATUS.store(4 << 16 | u32::from(id), Release);
            return;
        }
        self.route_begin();
        self.digi_tx = Some((id, requested));
        self.transmit(C as u8, true, Some(power)).await;
        if self.live.tx.keyed && self.path.keyed().is_some() && DIGI_TX_PERMIT.load(Acquire) == id
            && (now_ms() as u32).wrapping_sub(requested) < 1_500
        {
            DIGI_TX_STATUS.store(1 << 16 | u32::from(id), Release);
        } else {
            self.digi_unkey(id).await;
        }
    }

    pub(super) async fn digi_unkey(&mut self, id: u16) {
        use core::sync::atomic::Ordering::Release;
        if self.digi_tx.is_none_or(|(owner, _)| owner != id) {
            return;
        }
        crate::chan::DIGI_TX_PERMIT.store(0, Release);
        self.transmit_cut().await;
        #[cfg(feature = "digi-eval")]
        let modem_off = {
            use core::sync::atomic::Ordering::Acquire;
            let start = now_ms();
            while crate::chan::DIGI_MODEM_ACTIVE.load(Acquire) && now_ms() - start < 20 {
                embassy_time::Timer::after_millis(1).await;
            }
            !crate::chan::DIGI_MODEM_ACTIVE.load(Acquire)
        };
        #[cfg(not(feature = "digi-eval"))]
        let modem_off = true;
        self.digi_tx = None;
        let phase = if self.path.keyed().is_none() && !self.tx.fault && modem_off { 2 } else { 3 };
        crate::chan::DIGI_TX_STATUS.store(phase << 16 | u32::from(id), Release);
    }

    pub(super) async fn poll_digi_tx(&mut self) {
        use core::sync::atomic::Ordering::Acquire;
        let Some((id, requested)) = self.digi_tx else { return };
        if (now_ms() as u32).wrapping_sub(requested) >= 7_500
            || crate::chan::DIGI_TX_PERMIT.load(Acquire) != id
            || self.path.keyed().is_none()
        {
            self.digi_unkey(id).await;
        }
    }

    /// TX-L1: the key-up being taken waited behind a long command (the SSB patch's load, a crossband unkey) and its
    /// unkey is already queued: not made, and its plan dropped. The unkey then finds nothing keyed. It goes by the
    /// unkey, not the PTT: VOX, data, the dialer and a remote key have no PTT to look at.
    pub(super) fn key_up_over(&mut self, slot: u8) -> bool {
        let over = self.tx.unkeys.over(ferrite_app::UNKEYS_PUBLISHED.load(core::sync::atomic::Ordering::SeqCst));
        if over {
            self.tx.plan = None;
            log(b"tx dropped, already let go, slot ", u32::from(slot));
        }
        over
    }

    /// The sequencer's request for a key-up at `f`, from the slot's own state. Every key-up path
    /// builds the same request, so the checks cannot drift between them. `rx` overrides the slot's
    /// own receive frequency (the FT8 caller keys a frequency the slot may not be tuned to).
    fn tx_req(
        &mut self,
        slot: u8,
        f: Freq10,
        region: Region,
        extend: bool,
        flags: u8,
        kind: TxKind,
        person: bool,
        power: u8,
        rx: Option<Freq10>,
    ) -> Req {
        let s = slot as usize % 4;
        let home = slot < SLOTS as u8;
        let managed = home && self.slots[s].managed;
        let rx = rx.unwrap_or_else(|| {
            if managed {
                self.slots[s].rx_freq()
            } else if home {
                self.slots[s].freq
            } else {
                f
            }
        });
        Req {
            tx: f,
            rx,
            kind,
            person,
            confirmed: flags & 1 != 0, // only the emergency prompt's second PTT (TX-3, TX-35)
            am: if home { self.slots[s].am } else { self.hf.is_some_and(|h| h.mode == 2) },
            rx_only: home && self.slots[s].rx_only,
            busy: home && self.slots[s].busy && self.live.slots[s].carrier, // SQL-13.1: a carrier, not level 0 or monitor
            // HF mode's own slot (3): refused unless HF mode is on and it is a BK4829 HF frequency. The
            // satellite slot (4) and the other non-home slots are not HF mode's and keep `false`.
            hf_si: slot == HF_SLOT && self.hf.is_none_or(|h| h.si),
            si_on: self.si.mode().is_some() && self.hf.is_none(),
            region,
            extend,
            cal_ok: self.tx.cal.is_some(),
            cal_window: self.tx.cal.as_ref().is_some_and(|c| c.in_window(f)),
            batt_ok: self.battery_ok(),
            power: power.min(2),
        }
    }

    /// The shared transmit gate. Every key-up path (a PTT, the FT8 caller, the SSB caller, the satellite
    /// and crossband relays) runs this before it touches the radio: it takes the queued plan and the
    /// calibration update, runs the common hardware checks and the sequencer's own check, and marks
    /// RF_STATE busy. It returns the plan the path consumed (the FT8 and crossband callers have none).
    /// `ptt_gate` is the PTT-at-power-on interlock: a person's voice, data/APRS and the satellite relay
    /// carry it; the FT8 caller and the crossband relay are the explicit exceptions.
    pub(super) fn tx_gate(
        &mut self,
        slot: u8,
        person: bool,
        ptt_gate: bool,
        use_plan: bool,
        f: Freq10,
        region: Region,
        extend: bool,
        flags: u8,
        kind: TxKind,
        power: u8,
        rx: Option<Freq10>,
    ) -> Result<Gated, Refusal> {
        if let Some(c) = crate::chan::TX_CAL.try_take() {
            (self.tx.cal, self.tx.gauge) = c;
        }
        let plan = if use_plan { self.tx.plan.take() } else { None };
        let (f, region, extend, flags) = plan.unwrap_or((f, region, extend, flags));
        let req = self.tx_req(slot, f, region, extend, flags, kind, person, power, rx);
        let g = ferrite_radio::txgate::Gate {
            plan_required: use_plan,
            plan: plan.is_some(),
            in_progress: self.tx.seq.keyed()
                || self.path.keyed().is_some()
                || self.ssb_active()
                || self.ft8.is_some(),
            exit_blocked: self.tx.exit_blocked,
            locked: Self::nearby_locked(),
            pin_locked: crate::chan::PIN_LOCKED.load(core::sync::atomic::Ordering::Relaxed),
            person,
            ptt_gate,
            ptt_released: self.ptt_seen_released(),
            battery_ok: req.batt_ok,
            rx_only: req.rx_only,
            cal_ok: req.cal_ok,
            cal_window: req.cal_window,
        };
        if let Some(r) = ferrite_radio::txgate::check(&g) {
            return Err(r);
        }
        self.tx.seq.check(&req, &self.path, now_ms() as u32)?;
        crate::chan::RF_STATE.fetch_or(crate::chan::RF_BUSY_KEYED, core::sync::atomic::Ordering::Relaxed);
        Ok((plan, req))
    }

    /// Record an exit's result: a failed exit (FT8 or SSB) blocks every later key-up until a later
    /// exit restores the radio, so a new transmission cannot run on top of one that never came down.
    pub(super) fn exit_result(&mut self, ok: bool) {
        self.tx.exit_blocked = !ok;
    }

    /// Key up or unkey a slot (3 = HF mode's frequency); `data`: a data key-up at that power level (APRS).
    pub(super) async fn transmit(&mut self, slot: u8, on: bool, data: Option<u8>) {
        let now = now_ms() as u32;
        let mut st = Steps::default();
        if !on {
            self.test_audio_off(); // TERM-33: the test signal ends at the release, before the unkey's steps
            let cfg = self.tx_cfg();
            self.tx.seq.release(&cfg, &mut self.path, now, &mut st);
            self.run(&st).await;
            if self.tx.data.is_some() && self.aprs_slots & 1 << slot != 0 {
                self.watcher.after_tx(now_ms() as u32); // APRS-21.4: listen for its digipeat or ack
            }
            self.unkeyed();
            return;
        }
        if self.key_up_over(slot) {
            return;
        }
        let s = slot as usize % 4;
        let home = slot < SLOTS as u8;
        let managed = home && self.slots[s].managed;
        // TERM-33: a PTT key-up with a test armed goes out as a data key-up (REG_7D 0x34, the audio stage after the
        // PA ramp, no end tone or ID) at the slot's power, still a person's (the emergency prompt holds); the
        // arming is used up only once the key-up is made.
        #[cfg(feature = "bench-core")]
        let test = if data.is_none() { self.tx.test } else { None };
        // TERM-43: `fsk tx`'s frames armed, Dry TX still on: a data key-up as a test's.
        #[cfg(feature = "bench-core")]
        let fsk = data.is_none() && test.is_none() && self.fsk_tx_armed();
        #[cfg(feature = "bench-core")]
        let testing = test.is_some() || fsk;
        #[cfg(not(feature = "bench-core"))]
        let testing = false; // TERM-38: `txtest` is a bench build's
        let kind = if data.is_some() || testing { TxKind::Data } else { TxKind::Voice };
        let power = data.unwrap_or(self.tx.power[s]).min(2);
        // The HF slot (3) has no entry in the three-slot array: its frequency comes from the queued
        // plan, as master's did, so the gate's fallback never indexes past the array.
        let plan_f = if home { self.slots[s].freq } else { self.tx.plan.map_or(0, |p| p.0) };
        // The shared gate takes the plan and the calibration update, runs the common hardware checks and
        // the sequencer's own check, and marks RF_STATE busy. A normal voice or data/APRS key-up carries
        // the boot-PTT interlock.
        let (plan, req) = match self.tx_gate(slot, data.is_none(), true, true, plan_f, Region::Us, false, 0, kind, power, None) {
            Ok(v) => v,
            Err(r) => return self.refuse(slot, r),
        };
        let Some((f, region, extend, flags)) = plan else {
            return self.refuse(slot, Refusal::Locked);
        };
        let rx = if managed { self.slots[s].rx_freq() } else if home { self.slots[s].freq } else { f };
        // TX audit F11: the UI's refusals made again here from the Radio task's own state. HF mode: AM on chip 1
        // is receive only; the SI4732's frequencies and modes (HF-24) and HF mode already left refuse.
        if managed != (flags & 2 != 0)
            || managed && (data.is_some() || testing || extend || self.tx.power[s] != 0 || self.slots[s].am
                || !ferrite_core::txplan::nearby_pair(rx, f, u8::from(self.slots[s].narrow), region))
        {
            return self.refuse(slot, Refusal::Locked);
        }
        // TX-11 (TX audit F16): the PA lookup refuses outside its rows, before anything is touched.
        // CAL-6.1: a band whose curves failed a check is locked (the rest of the radio transmits).
        let pa = match self.tx.cal.map(|c| c.pa(f, power)) {
            Some(Ok(pa)) => pa,
            Some(Err(why)) => return self.refuse(slot, why),
            None => return self.refuse(slot, Refusal::NotCalibrated),
        };
        // The chip for the TX frequency: tuned there with the slot's tone, before the plan keys it.
        let n = Sel::tx(f).chip();
        if !self.has(n) {
            return self.refuse(slot, Refusal::Locked);
        }
        // SSTV-5.6: a rejected key-up must not change the active transmission.
        self.tx.data = data;
        // TX-43 (TX audit F9): the cable stops before the key-up, not after it; the snapshot after this command
        // sets RF_STATE as it turned out. GPS-22 (F15): PB10 low now, as stock's PTT press (0x0801C6D4).
        crate::tasks::gps::pb10_low_now();
        self.speaker(false, Why::Off);
        // PWR-4: no Battery Save sleep from here on; decision 111: the other chip sleeps while keyed, unless a kept
        // slot (APRS mode's C) has it. The receive tick wakes what it needs after the unkey.
        let a = self.save.activity(now_ms());
        self.apply(a).await;
        let kept = self.kept();
        if !self.tuned[n as usize ^ 1].is_some_and(|(s, _)| (s as usize) < SLOTS && kept & 1 << s != 0) {
            self.tune_chip(n ^ 1, None).await;
        }
        self.tuned[n as usize] = Some((slot, f)); // not the receive frequency: retuned after the unkey
        self.ldo_on(n);
        let tone = self.tx.tone[s];
        // The keyed slot's bandwidth (HF mode's NFM is its mode 1).
        let narrow = if slot < SLOTS as u8 { self.slots[s].narrow } else { self.hf.is_some_and(|h| h.mode == 1) };
        self.tx_chip_quiet(n);
        let setup = self.tx_chip_setup(f, narrow, tone, data.is_some() || testing);
        radio_chip::tx_setup(&mut self.chip(n), &setup);
        self.tx.pre_raised = (setup.pre != ferrite_core::vox::PRE_STOCK).then_some(n); // VOX-15.3: put back at the unkey
        self.rx_set[n as usize] = None; // SQL-18.10: the next receive tune is the full one
        // APRS-14 (decision 135): an APRS burst (a data key-up) goes out with the `data` TX audio set-up, as
        // `txtest`'s `data`; a test with `flat` or `data` its own; both put back at the unkey. `afsk-bk` and `voice`
        // leave the chip's voice settings.
        #[cfg(feature = "bench-core")]
        let filters = ferrite_core::txtest::key_up_filters(data.is_some(), test);
        #[cfg(not(feature = "bench-core"))]
        let filters = ferrite_core::txfilters::aprs_filters(data.is_some());
        if let Some(f) = filters {
            self.tx.test_regs = Some((n, radio_chip::tx_test_filters(&mut self.chip(n), f)));
        }
        // TERM-33.15, TERM-33.16: a test's `bypass` (REG_47<0>, the soft limiter off) and its equaliser's gain
        // stages (REG_7D, REG_40), over the set-up just made; put back at the unkey before it.
        #[cfg(feature = "bench-core")]
        if let Some(t) = test.filter(|t| filters.is_some() && (t.bypass || t.eq != ferrite_core::txeq::Eq::Off)) {
            let dev = (t.eq != ferrite_core::txeq::Eq::Off).then(|| t.eq.deviation());
            self.tx.test_extra = Some((n, radio_chip::tx_test_extra(&mut self.chip(n), t.bypass, t.eq.mic_steps(), dev)));
        }
        // TERM-42.3: the bench's held registers over the transmit set-up too, last, so a transmit-side register can
        // be pinned for a whole key-up (the mic boost search, Nov 23, 2026); the unkey's retune writes them again.
        #[cfg(feature = "bench-core")]
        {
            let holds = self.holds;
            for (r, v) in holds.into_iter().filter(|h| h.0 != 0) {
                self.chip(n).write(r, v);
            }
        }
        self.tx.pa = pa;
        self.tx.fault = false;
        let mic_src = self.mic_route(); // SND-12.7: the PTT pressed picks the mic
        self.live.tx = TxLive { keyed: false, slot, mic: 0, refused: None, refusals: self.live.tx.refusals, dtmf_sent: self.live.tx.dtmf_sent, voice: self.live.tx.voice, ptt_stuck: self.live.tx.ptt_stuck, mic_src };
        (self.tx.slot, self.tx.dialled) = (slot, false);
        let r = self.tx.seq.key(&req, &mut self.path, now, &mut st);
        if let Err(r) = r {
            self.unkeyed();
            return self.refuse(slot, r);
        }
        log(b"tx key khz ", f / 100);
        self.run(&st).await;
        if self.tx.fault {
            let mut st = Steps::default();
            self.tx.seq.safe(&mut self.path, now_ms() as u32, &mut st);
            self.run(&st).await;
            self.unkeyed();
            return self.refuse(slot, Refusal::Locked);
        }
        self.live.tx.keyed = true;
        self.tx.chip = Some(n);
        // TERM-33: DAC1 plays the test from here to the release (PC12 high meanwhile, PB8 already on); `afsk-bk`
        // is the keyed chip's tone generator instead, timed by TMR5 (`afskbk`), DAC1 and PC12 untouched.
        // TERM-34: the suite runs step by step from here (`suite`), DAC1 and TMR5 as its steps ask.
        #[cfg(feature = "bench-core")]
        if let Some(t) = test {
            self.tx.test = None;
            if t.signal == ferrite_core::txtest::Signal::Suite {
                self.suite_start(n, &setup);
            } else if let Some(g) = ferrite_core::txtest::Gen::from_arm(&t) {
                self.tx.test_playing = true;
                crate::tasks::dsp::TXTEST.signal(Some((g, t.eq)));
            } else {
                self.afsk_bk_start(n, t.level);
            }
            log(b"txtest playing ", t.signal as u32 + 1);
        }
        #[cfg(feature = "bench-core")]
        if fsk {
            self.fsk_key_up(n);
        }
    }

    /// TERM-33: the test signal stopped (the DSP task puts DAC1 to mid-scale and PC12 low; `afsk-bk`'s timer
    /// stops and the tones go off); TERM-34: the suite ended and the registers it changed put back.
    /// Nothing in a user build (TERM-38).
    fn test_audio_off(&mut self) {
        #[cfg(feature = "bench-core")]
        {
            self.suite_stop();
            if core::mem::take(&mut self.tx.test_playing) {
                crate::tasks::dsp::TXTEST.signal(None);
            }
            self.afsk_bk_stop();
            self.fsk_tx_stop(); // TERM-43
        }
    }

    /// The chip set-up for a key-up (TX-23; TX audit F1, F2, F7, F14): the calibration's sub-tone deviation at the
    /// Subtone level (TONE-1, TONE-16), the mic gain (VOX-15) or V0.29's fixed 0x34 for a data burst (VOX-6). Notes
    /// the bandwidth for the keying steps (F3). The calibration is there: `TxSeq::check` refused before this if not.
    pub(super) fn tx_chip_setup(&mut self, freq: Freq10, narrow: bool, tone: u16, data: bool) -> radio_chip::TxSetup {
        self.tx.narrow = narrow;
        let tone_dev = self.tx.cal.map_or(0, |c| c.tone_dev(tone, self.tone_level));
        // VOX-15.2: a key-up on the speaker mic (its PTT, or VOX/the link with one plugged in, SND-12.7) one step up
        let spk = ferrite_radio::ptt::mic_src(acc_plugged(), ptt_pressed()) == ferrite_core::msg::MIC_SRC_SPK;
        // VOX-15.3: Mic gain 10 to 12 go on through the pre-emphasis gain; a data key-up keeps stock's
        let (mic, pre) = if data {
            (ferrite_core::vox::MIC_DATA, ferrite_core::vox::PRE_STOCK)
        } else {
            ferrite_core::vox::mic_regs(ferrite_core::vox::key_up_gain(self.tx.mic, self.tx.spk_mic, spk))
        };
        self.tx.meter_gain = (mic, pre); // TX-12.5
        let freq = self.tx.cal.map_or(freq, |c| c.tx_word(freq)); // CAL-12: the factory crystal trim
        // SND-15.1: a voice key-up takes the transmit filters; a data burst keeps its own set-up.
        let voice_off = if data { 0 } else { self.tx_af_off };
        radio_chip::TxSetup { freq, narrow, tone, tone_dev, mic, pre, voice_off }
    }

    /// While keyed: the sequencer's own unkeys (timeout backstop, duty limit, battery under load).
    pub(super) async fn tx_tick(&mut self, now: u32) {
        #[cfg(feature = "bench-core")]
        self.fsk_tx_poll(); // TERM-43: the next frame at each transmit-done flag
        let batt = self.battery_ok();
        // TX-12's mic meter: the keyed chip's voice amplitude (REG_64), whichever mic is in use (decision 430; PA0,
        // decision 76's tap, never hears the speaker mic).
        if let Some(n) = self.tx.chip.filter(|&n| self.has(n)) {
            // TX-12.5 (ferrite#180): with the gain applied, as REG_64 reads before it
            let (mic, pre) = self.tx.meter_gain;
            self.live.tx.mic = tonegen::mic_meter(self.chip(n).read(tonegen::REG_VOICE_AMP), mic, pre);
        }
        let mut st = Steps::default();
        let cfg = self.tx_cfg();
        if let Some(e) = self.tx.seq.tick(&cfg, batt, &mut self.path, now, &mut st) {
            self.run(&st).await;
            if e == txseq::Event::PreAlert {
                self.tx_warn().await; // TX-30.6
            } else {
                log(b"tx unkeyed by the sequencer ", e as u32);
                self.unkeyed();
                self.live.tx.refusals = self.live.tx.refusals.wrapping_add(1); // TX-50
                self.live.tx.refused = Some(match e {
                    txseq::Event::Hot => Refusal::Hot,
                    txseq::Event::Battery => Refusal::Battery,
                    _ => Refusal::ReleasePtt,
                });
            }
        }
    }

    /// The sequencer's settings from what the UI has sent: the timeout a little after the UI's own (0 8 1, sent as
    /// [`RadioCmd::TxTimeout`]: the UI unkeys first; this is the backstop, TX-30.4) with the warning beep's pre-alert
    /// 30 s before the UI's (TX-30.6); the keyed slot's end tone and tail, CW ID with a callsign (VOX-10); none of
    /// the end tone or ID after a dialled sequence (TONE-11).
    pub(super) fn tx_cfg(&self) -> txseq::Cfg {
        let s = self.tx.slot as usize % 4;
        let voice = !self.tx.dialled;
        txseq::Cfg {
            end_tone: voice && self.tx.end[s] != 0,
            cw_id: voice && self.tx.cw != 0 && self.tx.cw_len != 0,
            cw_each: self.tx.cw == 2,
            tail: self.tx.tail[s],
            timeout_s: self.tx.timeout_s + TX_BACKSTOP_S,
            prealert_s: txseq::prealert_s(self.tx.timeout_s, self.tx.timeout_s + TX_BACKSTOP_S), // TX-30.6
        }
    }

    /// TONE-5: the tail at unkey, still keyed, for stock's 400 ms: the 55 Hz tone with no sub-tone, the phase
    /// shift (0 8 8 3) on CTCSS, the 134.4 Hz turn-off code on DCS. The 55 Hz tone at the calibration's CTCSS byte
    /// (0xF210 byte 1), as stock (TX audit F7).
    pub(super) async fn tail_elim(&mut self) {
        let Some(n) = self.tx.chip.filter(|&n| self.has(n)) else { return };
        let dev = self.tx.cal.map_or(0, |c| c.tail_dev());
        let kind = radio_chip::tail(self.tx.tone[self.tx.slot as usize % 4], self.tx.phase, dev);
        self.chip(n).tail_tx(Some(kind));
        Timer::after_millis(tonegen::TAIL_MS as u64).await;
        self.chip(n).tail_tx(None);
        log(b"tx tail", 0);
    }

    /// DTMF-1, DTMF-3: the dialled sequence on the transmission just keyed: the first digit delay, then each
    /// symbol on and off for the speed; then the UI is told and unkeys. Started here and stepped by the tick
    /// ([`Radio::dial_step`], at most 1 s + 16 x 400 ms), so an unkey or power off meanwhile is taken at once
    /// (MODE-7); it ends with the transmission.
    pub(super) fn dial(&mut self, len: u8) {
        if self.path.keyed().is_none() {
            return;
        }
        self.tx.dialled = true;
        let at = (now_ms() as u32).wrapping_add(self.tx.dtmf.1 as u32 * 10);
        self.tx.dial = Some(Dial { k: 0, len: len.min(16), on: false, at });
    }

    /// When the dial's next step is due (the main loop's wait), while one runs.
    pub(super) fn dial_due(&self) -> Option<u32> {
        self.tx.dial.map(|d| d.at)
    }

    /// The dial's next step, when due: a symbol on, its off time, or the end.
    pub(super) fn dial_step(&mut self) {
        let Some(mut d) = self.tx.dial else { return };
        let now = now_ms() as u32;
        if now.wrapping_sub(d.at) > u32::MAX / 2 {
            return; // not due
        }
        if self.path.keyed().is_none() {
            self.tx.dial = None; // cut off (unkey, timeout, battery)
            return;
        }
        let ms = self.tx.dtmf.0 as u32;
        let sym = (d.k < d.len).then(|| tonegen::dtmf_symbol(self.tx.digits[d.k as usize]));
        match (d.on, sym) {
            (false, Some(Some(c))) => {
                self.keyed_tone(None, Some(c));
                d.on = true;
            }
            (_, Some(_)) => {
                if let Some(n) = self.path.keyed().map(|s| s.chip()).filter(|&n| self.has(n)) {
                    self.chip(n).tone_tx(0);
                }
                (d.on, d.k) = (false, d.k + 1);
            }
            (_, None) => {
                self.tx.dial = None;
                self.keyed_tone(None, None);
                self.live.tx.dtmf_sent = self.live.tx.dtmf_sent.wrapping_add(1);
                log(b"tx dtmf sent ", d.len as u32);
                return;
            }
        }
        d.at = now.wrapping_add(ms);
        self.tx.dial = Some(d);
    }

    /// TX-49, TX-49.1: before any key-up of chip `n` (PTT, a beacon, a crossband pass), what shares REG_70 with the
    /// tone generator is let go. DTMF detection (DEC-6), left armed, went out as 1000 and 3300 Hz tones under every
    /// key-up (bench, Oct 27); SAME's modem likewise. The transmit set-up turns REG_70 and the modem
    /// off; each is armed again by the receive tick after the unkey's retune.
    pub(super) fn tx_chip_quiet(&mut self, n: u8) {
        self.chip(n).dtmf_rx(false);
        self.dtmf_key[n as usize] = None;
        self.same_keyed(n);
    }

    /// While keyed (TONE-13, DTMF-7, DTMF-11): the tone burst or a DTMF symbol on the keyed chip, as stock sends any
    /// internal tone: the generator set, REG_30 to tone transmit (mode 4, 0xC3FA: the microphone off) and the
    /// sidetone heard (DTMF-8, for DTMF as 0 8 5 4 says); both None goes back to
    /// the microphone (0xC1FE).
    pub(super) fn keyed_tone(&mut self, hz: Option<u16>, dtmf: Option<char>) {
        let Some(sel) = self.path.keyed() else { return };
        let n = sel.chip();
        if !self.has(n) {
            return;
        }
        let heard = dtmf.is_none() || self.tx.sidetone; // DTMF-8's setting; the burst is always heard
        let narrow = self.tx.narrow;
        let (sending, mic_ok) = radio_chip::keyed_tone(&mut self.chip(n), hz, dtmf, heard, narrow);
        if !mic_ok {
            log(b"tx mic read-back failed, chip ", n as u32);
        }
        self.speaker(sending && heard, if sending && heard { Why::Tx } else { Why::Off });
    }

    /// A tone sequence on the keyed chip, still keyed (TONE-8: end tone, CW ID): tone transmit with the microphone
    /// off and the tones' REG_40 (TONE-19), silent for [`tonegen::TONE_LEAD_MS`] while the generator settles
    /// (TONE-10), then each step's tone (0 = silence) for its time; REG_40 back after.
    pub(super) async fn play_keyed(&mut self, steps: impl Iterator<Item = tonegen::Step>) {
        let Some(n) = self.tx.chip.filter(|&n| self.has(n)) else { return };
        let narrow = self.tx.narrow;
        radio_chip::tones_begin(&mut self.chip(n), narrow);
        Timer::after_millis(tonegen::TONE_LEAD_MS as u64).await;
        for (hz, ms) in steps {
            self.chip(n).tone_tx(hz as u32);
            Timer::after_millis(ms as u64).await;
        }
        radio_chip::tones_end(&mut self.chip(n));
    }

    /// After any unkey: the chips back to their slots on the next tick, the UI told.
    pub(super) fn unkeyed(&mut self) {
        // TERM-33: a test's audio off and the `flat` or `data` registers back (an APRS burst's too), on the chip
        // that was keyed.
        self.test_audio_off();
        #[cfg(feature = "bench-core")]
        if let Some((n, r)) = self.tx.test_extra.take().filter(|(n, _)| self.has(*n)) {
            radio_chip::tx_test_extra_restore(&mut self.chip(n), &r);
        }
        if let Some((n, r)) = self.tx.test_regs.take().filter(|(n, _)| self.has(*n)) {
            radio_chip::tx_test_restore(&mut self.chip(n), &r);
        }
        self.tuned = [None; 2];
        self.hf_resume = self.hf.is_some(); // HF-23.1: HF's receive back on the next tick
        self.sq_key = [None; 2]; // SQL-18.6: receive after the unkey starts closed, not as before the key-up
        self.tx.chip = None;
        self.tx.dial = None;
        self.live.tx.keyed = false;
        // SND-12.7: the speaker mic's route back to stock's (PE1 follows the detect).
        crate::board::ACC_ROUTE.write(acc_plugged());
        // SND-12.7: after a key-up on the radio's mic, PB8 held for the speaker mic again (its audio, SND-12).
        if super::RADIO_MIC.swap(false, core::sync::atomic::Ordering::Relaxed) {
            super::pb8(false);
        }
        self.live.tx.mic_src = 0;
        log(b"tx unkey", 0);
    }

    pub(super) fn refuse(&mut self, slot: u8, why: Refusal) {
        let refusals = self.live.tx.refusals.wrapping_add(1); // TX-50
        // TX-24.2: refused because a transmission is under way: that one carries on, still keyed (reporting it
        // unkeyed stopped an SSTV picture when an APRS frame or a PTT came due during it). The same holds for
        // any refusal while an SSB or FT8 run, the sequencer or the path still holds the key-up: a planless
        // competing request must not publish an unkeyed radio.
        let active = self.live.tx.keyed
            || self.ssb_active()
            || self.ft8.is_some()
            || self.tx.seq.keyed()
            || self.path.keyed().is_some();
        if why == Refusal::InProgress || active {
            (self.live.tx.refused, self.live.tx.refusals) = (Some(why), refusals);
            log(b"tx refused ", why as u32);
            return;
        }
        // Nothing is keyed: the gate's early busy bit goes with it, so a refused key-up cannot block the UI.
        self.gate_busy_clear();
        self.live.tx = TxLive { keyed: false, slot, mic: 0, refused: Some(why), refusals, dtmf_sent: self.live.tx.dtmf_sent, voice: self.live.tx.voice, ptt_stuck: self.live.tx.ptt_stuck, mic_src: 0 };
        log(b"tx refused ", why as u32);
    }

    /// The gate set RF_BUSY_KEYED; a caller that refuses or faults after the gate clears it when nothing is
    /// keyed, so a refused key-up cannot block the UI until the next snapshot tick. A live transmission keeps
    /// the bit.
    pub(super) fn gate_busy_clear(&mut self) {
        let active = self.live.tx.keyed
            || self.ssb_active()
            || self.ft8.is_some()
            || self.tx.seq.keyed()
            || self.path.keyed().is_some();
        if !active {
            crate::chan::RF_STATE.fetch_and(!crate::chan::RF_BUSY_KEYED, core::sync::atomic::Ordering::Relaxed);
        }
    }

/// FT8 transmit (M16 slice 3): the Companion's request, planned and keyed. Off by default: nothing runs unless
/// the Companion asks, and the planner's refusals all apply (no measured slope, US data segment, band, busy,
/// CAT, dry TX). The chip is tuned by the sequencer's own carrier word.
pub(super) async fn ft8_key(&mut self, gen: u32) {
    if self.ft8.is_some() {
        self.ft8_stop().await;
    }
    // The two transmit paths are exclusive: stop an SSB run first.
    if self.ssb_active() {
        self.ssb_stop().await;
    }
    // A failed exit blocks the next key-up until a later exit restores the radio.
    if self.tx.exit_blocked {
        log(b"ft8 blocked, exit failed", 0);
        return;
    }
    let Some(p) = ferrite_core::ft8tx::take(gen) else {
        log(b"ft8 stale ", gen);
        return;
    };
    // The region comes with the request (M1): no US default when it is unknown.
    let Some(region) = ferrite_core::ft8tx::region_of(p.region) else {
        log(b"ft8 no region ", p.region as u32);
        return;
    };
    let extend = self.tx.region.map(|(_, e)| e).unwrap_or(false);
    let slot = self.active as usize % SLOTS;
    // The shared gate: the same hardware checks and the sequencer's own check as a PTT. The FT8 caller
    // carries its own request (no plan) and is the explicit exception to the boot-PTT interlock.
    if let Err(r) = self.tx_gate(slot as u8, false, false, false, p.offset, region, extend, 0, TxKind::Data, self.tx.power[slot], Some(p.offset)) {
        return self.refuse(slot as u8, r);
    }
    let ctx = ferrite_core::ft8tx::Context {
        tx_image: true,
        enabled: true,
        busy: self.slots[slot].busy && self.live.slots[slot].carrier,
        pin_locked: crate::chan::PIN_LOCKED.load(core::sync::atomic::Ordering::Relaxed),
        cat: crate::chan::CABLE_CAT.load(core::sync::atomic::Ordering::Relaxed)
            || crate::chan::BT_CAT.load(core::sync::atomic::Ordering::Relaxed),
        remote: false,
        dry_run: crate::chan::DRY_TX.load(core::sync::atomic::Ordering::Relaxed),
        region,
        extend,
    };
    let req = ferrite_core::ft8tx::Req {
        tones: &p.tones,
        offset: p.offset,
        slope_milli_hz: p.slope_milli_hz,
        start_ms: p.start_ms,
        ctx,
    };
    if let Err(r) = ferrite_core::ft8tx::plan(&req) {
        self.gate_busy_clear();
        log(b"ft8 refused ", r as u32);
        return;
    }
    let chip = Sel::tx(p.offset).chip();
    if !self.has(chip) {
        self.gate_busy_clear();
        log(b"ft8 no chip ", chip as u32);
        return;
    }
    let base_pa = match self.tx.cal.map(|c| c.pa(p.offset, self.tx.power[slot])) {
        Some(Ok(pa)) => pa,
        Some(Err(_)) | None => {
            self.gate_busy_clear();
            log(b"ft8 not calibrated ", p.offset);
            return;
        }
    };
    let mut seq = ferrite_radio::ft8seq::Seq::new();
    let mut up = ferrite_core::ssbtx::Log::new();
    // The slot clock's zero is the time of key-up: the firmware ticks with its uptime, not the slot-relative start.
    if let Err(r) = seq.start_at(&req, now_ms() as u32, self.path.keyed().is_some(), chip, base_pa, &mut up) {
        self.gate_busy_clear();
        log(b"ft8 start refused ", r as u32);
        return;
    }
    if let Err(f) = ferrite_radio::ft8seq::run(self, chip, &up, ferrite_radio::ft8seq::Mode::KeyUp).await {
        let mut down = ferrite_core::ssbtx::Log::new();
        seq.stop_now(&mut down);
        let ok = ferrite_radio::ft8seq::run(self, chip, &down, ferrite_radio::ft8seq::Mode::Exit).await.is_ok();
        self.exit_result(ok);
        if !ok {
            // A failed exit blocks every key-up; remember the chip so a later stop can re-run it.
            self.tx.exit_chip = Some(chip);
        }
        self.gate_busy_clear();
        log(b"ft8 key fault ", match f { ferrite_radio::ft8seq::Fault::Spi(r) => r as u32 });
        return;
    }
    log(b"ft8 key ", p.offset);
    self.live.tx.keyed = true;
    self.ft8 = Some(Ft8Run { seq, chip });
}

/// M16 slice 3: the user's stop, a link loss or a PTT press. The sequencer's clean exit, at once.
/// Returns whether the exit restored the radio: a caller taking a local PTT afterwards keys only
/// on `true`.
pub(super) async fn ft8_stop(&mut self) -> bool {
    let Some(run) = self.ft8.take() else {
        // A failed exit blocks every key-up. With no run left, a later stop re-runs the exit on the chip
        // it was restoring: a success is the verified recovery that clears the inhibit.
        if let Some(chip) = self.tx.exit_chip.filter(|_| self.tx.exit_blocked) {
            let mut seq = ferrite_radio::ft8seq::Seq::new();
            let mut down = ferrite_core::ssbtx::Log::new();
            seq.stop_on(chip, &mut down);
            let ok = ferrite_radio::ft8seq::run(self, chip, &down, ferrite_radio::ft8seq::Mode::Exit).await.is_ok();
            self.exit_result(ok);
            if ok {
                self.tx.exit_chip = None;
            }
            log(b"ft8 recovery ", ok as u32);
            return ok;
        }
        return true;
    };
    let Ft8Run { mut seq, chip, .. } = run;
    let mut down = ferrite_core::ssbtx::Log::new();
    seq.stop_now(&mut down);
    let ok = if let Err(f) = ferrite_radio::ft8seq::run(self, chip, &down, ferrite_radio::ft8seq::Mode::Exit).await {
        log(b"ft8 exit fault ", match f { ferrite_radio::ft8seq::Fault::Spi(r) => r as u32 });
        false
    } else {
        true
    };
    self.exit_result(ok);
    if ok {
        self.tx.exit_chip = None;
    } else {
        self.tx.exit_chip = Some(chip);
    }
    self.live.tx.keyed = false;
    log(b"ft8 stop", 0);
    ok
}

/// M16 slice 3: the slot clock. A local PTT press ends it at once; the sequencer's own exit ends it at the slot's
/// end. The chips and paths stay the transmission's.
pub(super) async fn ft8_tick(&mut self, now: u32) {
    let Some(mut run) = self.ft8.take() else { return };
    if ptt_pressed() != 0 {
        let mut down = ferrite_core::ssbtx::Log::new();
        run.seq.stop_now(&mut down);
        let ok = ferrite_radio::ft8seq::run(self, run.chip, &down, ferrite_radio::ft8seq::Mode::Exit).await.is_ok();
        self.exit_result(ok);
        if !ok {
            self.tx.exit_chip = Some(run.chip);
        }
        self.live.tx.keyed = false;
        log(b"ft8 ptt", 0);
        return;
    }
    let out = run.seq.tick(now);
    if let Err(f) = ferrite_radio::ft8seq::run(self, run.chip, &out, ferrite_radio::ft8seq::Mode::Exit).await {
        let mut down = ferrite_core::ssbtx::Log::new();
        run.seq.stop_now(&mut down);
        let ok = ferrite_radio::ft8seq::run(self, run.chip, &down, ferrite_radio::ft8seq::Mode::Exit).await.is_ok();
        self.exit_result(ok);
        if !ok {
            self.tx.exit_chip = Some(run.chip);
        }
        self.live.tx.keyed = false;
        log(b"ft8 fault ", match f { ferrite_radio::ft8seq::Fault::Spi(r) => r as u32 });
        return;
    }
    if run.seq.active() {
        self.ft8 = Some(run);
    } else {
        self.live.tx.keyed = false;
        log(b"ft8 done", 0);
    }
}
}

/// The PTT inputs pressed now (low when pressed): `ferrite_radio::ptt`'s PTT A (PE3), PTT B (PE2), the connector's
/// (PE6).
#[cfg(feature = "tx")]
pub(super) fn ptt_pressed() -> u8 {
    use crate::board::{KEY_PTT, KEY_SIDE1, KEY_SIDE2};
    use ferrite_radio::ptt;
    (if KEY_PTT.read() { 0 } else { ptt::PTT_A }) | (if KEY_SIDE1.read() { 0 } else { ptt::PTT_B }) | (if KEY_SIDE2.read() { 0 } else { ptt::PTT_EXT })
}

/// SND-12: a speaker mic plugged in (the input task's debounced detect).
#[cfg(feature = "tx")]
pub(super) fn acc_plugged() -> bool {
    crate::chan::ACCESSORY.load(core::sync::atomic::Ordering::Relaxed) & ferrite_core::acc::ON != 0
}
