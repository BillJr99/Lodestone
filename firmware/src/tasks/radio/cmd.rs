//! The UI's commands.

use super::*;

impl Radio {
    /// MODE-3: the UI stopped renewing the exclusive mode (an app bug, or a UI too busy to run): stop it here and
    /// go back to normal receive, and tell the UI through the snapshot's drop count.
    pub(super) async fn lease_check(&mut self) {
        // Commands still queued (this task was busy, say loading the SSB patch) may hold the renewals.
        if !crate::chan::RADIO.is_empty() {
            return;
        }
        let Some(h) = self.lease.expired(now_ms() as u32) else { return };
        log(b"mode lease ran out, stopped ", h as u32);
        let c = h.stop_cmd();
        #[cfg(feature = "tx")]
        if !self.admit(c).await { return; }
        self.cmd(c).await;
        self.live.lease_drops = self.live.lease_drops.wrapping_add(1);
    }

    /// Account for every release, including one consumed by cleanup. The gate
    /// checks the normalized target. Keep the original managed flag for routing.
    #[cfg(feature = "tx")]
    pub(super) async fn admit(&mut self, c: RadioCmd) -> bool {
        self.tx.unkeys.take(&c);
        let active = self.active;
        ferrite_radio::life::command(self, c, active).await.is_some()
    }

    /// Card lode-pa-cal H3: end a running calibration key-up by the complete exit path.
    #[cfg(feature = "tx")]
    async fn pa_cal_exit(&mut self) {
        if self.tx.ssb.as_ref().is_some_and(|r| r.cal_point.is_some()) {
            ferrite_radio::life::finalize(self).await;
        }
    }

    /// One admitted command.
    pub(super) async fn cmd(&mut self, c: RadioCmd) {
        // Card lode-pa-cal H2: while a session runs only the person's local PTT may key it. Every remote
        // or automatic key-up (PTT from the link, VOX, beacon, crossband, FT8, APRS and satellite) waits.
        #[cfg(feature = "tx")]
        if self.tx.pa_cal_active && cal_blocks(&c) {
            let slot = match c {
                RadioCmd::Transmit { slot, .. } | RadioCmd::TransmitData { slot, .. } => slot,
                _ => self.active,
            };
            self.refuse(slot, Refusal::CalSession);
            return;
        }
        let managed = matches!(c, RadioCmd::TuneManaged { .. });
        let Some(c) = self.cmd_now(c) else { return };
        match c {
            RadioCmd::TuneSlot { slot, freq } => {
                let i = slot as usize % SLOTS;
                #[cfg(feature = "tx")]
                if self.slots[i].managed || managed {
                    self.tx.plan = None;
                }
                self.slots[i].managed = managed;
                (self.slots[i].freq, self.slots[i].clar) = (freq, 0); // VFO-22: a retune clears the clarifier
                self.scans[i].stop();
                self.chans_off(i);
                let sl = &mut self.live.slots[i];
                (sl.freq, sl.scanning) = (freq, false);
                if slot == self.active && self.hf.is_none() && !self.tx_owns() {
                    self.select_rx(freq, Cause::ActiveSlot).await; // the active slot may move the relay
                }
                self.retune(slot);
                self.save.activity(now_ms());
            }
            RadioCmd::Active(a) => {
                if self.tx_owns() && self.active == a % SLOTS as u8 { return; }
                self.active = a % SLOTS as u8;
                if self.hf.is_none() {
                    let f = self.slots[self.active as usize].freq;
                    self.select_rx(f, Cause::ActiveSlot).await;
                }
            }
            RadioCmd::BatterySave(level) => {
                let a = self.save.set_level(level, now_ms());
                self.apply(a).await;
            }
            RadioCmd::LowPower(on) => {
                let a = self.save.set_cycle(on.then_some(ferrite_core::rxsleep::LOW_POWER), now_ms());
                self.apply(a).await;
            }
            RadioCmd::Activity => {
                let a = self.save.activity(now_ms());
                self.apply(a).await;
            }
            RadioCmd::Broadcast(BroadcastCmd::Seek { up }) => self.bcast_seek(up).await,
            RadioCmd::Broadcast(b) => {
                self.seek_cancel(); // a station, AM or off ends a seek
                // Errors: the UI shows no station. The cable log (TERM-28) says what the SI4732 did.
                let r = self.broadcast(b).await;
                // BCR-2, BCR-5: FM's live report (frequency, signal, stereo, RDS) from here on; the tick polls it.
                self.fm = match (b, &r) {
                    (BroadcastCmd::Off, _) | (BroadcastCmd::Am(_), _) | (_, Err(_)) => None,
                    (_, Ok(f)) => Some(FmRx { freq: *f, rds: si4732::rds::Rds::init(), poll_at: 0, rds_turn: false }),
                };
                // A new station (or none): nothing of the last one's RDS carries over.
                if matches!(self.live.mode, ModeLive::Fm { .. }) {
                    self.live.mode = ModeLive::Off;
                }
                match (b, r.is_ok()) {
                    (BroadcastCmd::Off, _) => log(b"si off", 0),
                    (BroadcastCmd::Fm(f), true) => log(b"si fm ok, 10 khz ", f as u32),
                    (BroadcastCmd::Am(k), true) => log(b"si am ok, khz ", k as u32),
                    (BroadcastCmd::Seek { .. }, true) => {} // its own arm above
                    (_, false) => log(b"si FAILED, cmd ", match b { BroadcastCmd::Fm(_) => 1, BroadcastCmd::Am(_) => 2, _ => 3 }),
                }
                if r.is_ok() && b != BroadcastCmd::Off {
                    if let Ok(q) = self.si.rsq(&mut BusyDelay) {
                        log(b"si rssi dbuv ", q.rssi as u32);
                        log(b"si snr db ", q.snr as u32);
                    }
                }
            }
            RadioCmd::Hf { freq, mode, on } => self.hf(freq, mode, on).await,
            RadioCmd::Shutdown => {
                // TX-33: power off while keyed (a pass of the repeater too) unkeys first: PA drive 0, the chip out
                // of transmit, the unkey wait, every select off, before any chip sleeps or the SI4732 is touched
                // (TX audit M6). Stock unkeys nothing at power off (PE0, the save, then PA11 cleared).
                // Each step in the cable log at its time (ms since boot, as the UI's "power off" lines).
                log(b"shutdown: start at ms ", now_ms() as u32);
                #[cfg(feature = "tx")]
                if self.path.keyed().is_some() || self.tx.seq.keyed() {
                    let mut s = Steps::default();
                    self.tx.seq.safe(&mut self.path, now_ms() as u32, &mut s);
                    self.run(&s).await;
                    self.unkeyed();
                    log(b"shutdown: unkeyed at ms ", now_ms() as u32);
                }
                for n in 0..2u8 {
                    self.tune_chip(n, None).await;
                }
                self.seek_cancel();
                let _ = self.broadcast(BroadcastCmd::Off).await;
                let mut s = Steps::default();
                self.path.safe(now_ms() as u32, &mut s);
                self.run(&s).await;
                self.speaker(false, Why::Off);
                log(b"shutdown: chips off at ms ", now_ms() as u32);
            }
            RadioCmd::Counter(on) => self.counter(on).await,
            RadioCmd::Beep { hz, ms } => self.beep(hz, ms).await,
            RadioCmd::Chime { sound, level } => self.chime(sound, level).await,
            RadioCmd::BootSound { at } => self.boot_sound(at).await,
            RadioCmd::Sweep { centre, step, on } => {
                self.sweep_hold.clear();
                self.scope(centre, step, on).await
            }
            RadioCmd::ScopeListen { freq, mode } => self.scope_listen(freq, mode).await,
            #[cfg(feature = "tx")]
            RadioCmd::Crossband(c) => self.crossband(c).await,
            RadioCmd::SatRx(f) => self.sat_rx(f).await,
            RadioCmd::SatUp(f) => self.sat_up(f).await,
            #[cfg(feature = "tx")]
            RadioCmd::Transmit { slot: sat::SAT_SLOT, on } if self.sat.is_some() => {
                if on {
                    self.sat_key().await;
                } else {
                    self.sat_unkey().await;
                }
            }
            #[cfg(feature = "tx")]
            RadioCmd::Transmit { slot, on } => {
                // The SSB polar path: the user's PTT on a USB/LSB slot whose SsbTx parameter is on. Off by
                // default; the caller refuses an unknown region and a non-phone segment. The published-unkey
                // check comes first: a release that already happened must not key the radio afterwards.
                if on && (self.tx.ssb_mode[slot as usize % SLOTS] != 0 || self.tx.pa_cal_arm.is_some()) {
                    if self.key_up_over(slot) {
                        return;
                    }
                    self.xb_hold(true).await;
                    self.ssb_key(slot).await;
                    if !self.ssb_active() { self.xb_hold(false).await; }
                    return;
                }
                // L2: an SSB run owns the transmit path. A PTT on a slot that is not the SSB slot is
                // refused with a clear message before the normal transmit path is touched.
                if on && ferrite_radio::ssbseq::ptt_refused(self.ssb_active(), self.tx.ssb_mode[slot as usize % SLOTS]) {
                    return self.refuse(slot, Refusal::InProgress);
                }
                // XB-14: local PTT interrupts a pass (unkeyed first) and holds the repeater until it's released.
                if on {
                    self.xb_hold(true).await;
                }
                self.transmit(slot, on, None).await;
                if !on {
                    self.xb_hold(false).await;
                }
            }
            #[cfg(feature = "tx")]
            RadioCmd::Ft8Tx(gen) => self.ft8_key(gen).await,
            #[cfg(feature = "tx")]
            RadioCmd::PaCalArm(arm) => {
                // Card lode-pa-cal: the phone arms a point; the person’s local PTT keys it. The first arm
                // starts the session clock; a disarm ends the session and drops any running carrier.
                match arm {
                    Some(_) => {
                        // Card lode-pa-cal F1/K1: a transmission already running (the crossband keyed, a
                        // remote PTT, an SSB or FT8 run, a satellite pass) blocks the arm. The session is
                        // told it stopped so the screen cancels instead of waiting for a point that never keys.
                        let running = self.tx_owns() || self.sat.is_some();
                        if !ferrite_app::pacal::cal_arm_ok(running) {
                            self.live.pa_cal = ferrite_core::msg::PA_CAL_STOPPED;
                            return self.refuse(self.active, Refusal::CalSession);
                        }
                        if !self.tx.pa_cal_active {
                            self.tx.pa_cal_started_us = super::ssb::now_us();
                            self.tx.pa_cal_had_key = false;
                        }
                        self.tx.pa_cal_slot = self.active;
                        self.tx.pa_cal_active = true;
                        self.tx.pa_cal_arm = arm;
                        self.live.pa_cal = ferrite_core::msg::PA_CAL_ARMED;
                    }
                    None => {
                        self.tx.pa_cal_arm = None;
                        if self.tx.pa_cal_active {
                            self.tx.pa_cal_active = false;
                            self.pa_cal_exit().await;
                        }
                        self.live.pa_cal = ferrite_core::msg::PA_CAL_NONE;
                    }
                }
            }
            #[cfg(feature = "tx")]
            RadioCmd::PaCalKey(which) => {
                // 0xFF: any front-panel key except PTT stops the calibration: disarm, drop the carrier and
                // tell the UI. A slot number: the person's local PTT on that slot keys the armed point.
                if which == ferrite_app::pacal::FRONT_KEY {
                    self.tx.pa_cal_arm.take();
                    if self.tx.pa_cal_active {
                        self.tx.pa_cal_active = false;
                        self.pa_cal_exit().await;
                    }
                    self.live.pa_cal = ferrite_core::msg::PA_CAL_STOPPED;
                    return;
                }
                let slot = self.tx.pa_cal_slot;
                if !self.tx.pa_cal_active || self.tx.pa_cal_arm.is_none() {
                    return self.refuse(slot, Refusal::CalSession);
                }
                // F8: a PTT on another slot is refused with the plain reason.
                if which != slot {
                    return self.refuse(which, Refusal::CalSession);
                }
                let now = super::ssb::now_us();
                if !ferrite_app::pacal::cal_session_ok(self.tx.pa_cal_started_us, now) {
                    self.tx.pa_cal_active = false;
                    self.tx.pa_cal_arm = None;
                    self.pa_cal_exit().await;
                    self.live.pa_cal = ferrite_core::msg::PA_CAL_STOPPED;
                    return self.refuse(slot, Refusal::CalSession);
                }
                if !ferrite_app::pacal::cal_gap_ok(self.tx.pa_cal_had_key, self.tx.pa_cal_last_key_us, now) {
                    return self.refuse(slot, Refusal::CalSession);
                }
                self.tx.pa_cal_local = true;
                self.ssb_key(slot).await;
                self.tx.pa_cal_local = false;
            }
            #[cfg(feature = "tx")]
            RadioCmd::Ft8Stop => {}
            #[cfg(feature = "tx")]
            RadioCmd::TxCut { .. } => {
                // LINK-20, TX-47: a remote key-up lost: unkeyed as a cut, the carrier dropped at once.
                self.transmit_cut().await;
                self.xb_hold(false).await;
            }
            #[cfg(feature = "tx")]
            RadioCmd::TransmitData { slot, power, on } => self.transmit(slot, on, Some(power)).await,
            #[cfg(feature = "tx")]
            RadioCmd::DigiKey { id, power, requested_ms } => self.digi_key(id, power, requested_ms).await,
            #[cfg(feature = "tx")]
            RadioCmd::DigiUnkey(id) => self.digi_unkey(id).await,
            RadioCmd::RxPpm(ppm) => {
                // M15 row 95: store the correction, and retune a live SSB/CW HF receiver at once so the new
                // value is heard now. Never while keyed: the unkey retunes HF on the next tick (tx.rs:610 sets
                // hf_resume, tick.rs:118 retunes), so the new value is taken then.
                let changed = self.rx_ppm != ppm;
                self.rx_ppm = ppm;
                if changed {
                    if let Some(h) = self.hf {
                        if h.si && matches!(h.mode, super::hf::MODE_USB | super::hf::MODE_LSB | super::hf::MODE_CW) {
                            #[cfg(feature = "tx")]
                            let tx_keyed = self.tx.seq.keyed();
                            #[cfg(not(feature = "tx"))]
                            let tx_keyed = false;
                            if ferrite_core::msg::rx_ppm_retunes(self.tx_owns(), tx_keyed) {
                                self.hf(h.freq, h.mode, true).await;
                            }
                        }
                    }
                }
            }
            _ => {} // cmd_now handles synchronous commands.
        }
    }

    // Keep synchronous commands out of the Radio task's poll frame (Ferrite #465).
    #[inline(never)]
    fn cmd_now(&mut self, c: RadioCmd) -> Option<RadioCmd> {
        let now = now_ms() as u32;
        // The single-receiver command is the active slot's tune.
        let c = match c {
            RadioCmd::Tune(freq) => RadioCmd::TuneSlot { slot: self.active, freq },
            RadioCmd::TuneManaged { slot, freq } => RadioCmd::TuneSlot { slot, freq },
            other => other,
        };
        // Only a change to this receiver's selection can withdraw its sample.
        // Slot parameters that actually retune pass through retune or param.
        let bit = 1 << self.active;
        let mon = if ferrite_core::watch::roles() { 1 } else { self.active };
        let withdraw = match c {
            RadioCmd::Active(a) => a % SLOTS as u8 != self.active,
            RadioCmd::TuneSlot { slot, freq } if slot == self.active => {
                let current = &self.slots[slot as usize];
                current.freq != freq || current.clar != 0
            }
            RadioCmd::Monitor { slot, on } => slot == mon && on != (self.monitor & (1 << mon) != 0),
            RadioCmd::Mute(m) => (m ^ self.user_mute) & bit != 0,
            RadioCmd::SlotOff(m) => (m ^ self.user_off) & bit != 0,
            #[cfg(feature = "tx")]
            RadioCmd::Transmit { on: true, .. } | RadioCmd::TransmitData { on: true, .. } => true,
            RadioCmd::Counter(true) | RadioCmd::Broadcast(BroadcastCmd::Fm(_) | BroadcastCmd::Am(_)) | RadioCmd::ToneSearch { on: true, .. }
            | RadioCmd::Sweep { on: true, .. } | RadioCmd::Hf { on: true, .. } | RadioCmd::Crossband(Some(_)) => true,
            RadioCmd::SatRx(f) => f != 0,
            _ => false,
        };
        if withdraw { self.watch_absent(); }
        self.lease.note(&c, now); // MODE-3
        // Channel scans: the set, priorities, resume rule, start, and the frequencies the UI answers with; one
        // a stopped scan waited for is tuned now.
        if let Some((i, f)) = self.chans.cmd(&c, &mut self.scans, now) {
            self.slots[i].freq = f;
            self.live.slots[i].freq = f;
            self.scan_look(i); // SCAN-28
            self.route.withdraw(i as u8);
        }
        match c {
            RadioCmd::ScanChans { slot, .. } => {
                self.chans_start(slot as usize % SLOTS); // SCAN-28
                let sl = &mut self.live.slots[slot as usize % SLOTS];
                (sl.scanning, sl.hits, sl.skips) = (true, 0, 0);
                log(b"scan start (channels) slot ", slot as u32);
            }
            RadioCmd::DualScan(_)
            | RadioCmd::ScanSet { .. }
            | RadioCmd::ScanPrio { .. }
            | RadioCmd::ScanResume { .. }
            | RadioCmd::ScanEntry { .. }
            | RadioCmd::ScanEntryLook { .. }
            | RadioCmd::ScanEntryTx { .. } => {}
            RadioCmd::SlotParam { slot, param, value } => {
                #[cfg(feature = "tx")]
                if self.slots[slot as usize % SLOTS].managed {
                    self.tx.plan = None;
                }
                self.param(slot, param, value);
            }
            RadioCmd::Watch(m) => self.watch_set = m,
            RadioCmd::Awake(m) => self.keep = m,
            RadioCmd::AprsSlot(m) => {
                // APRS-55: a slot that gains or loses APRS retunes, for the receive set-up (the unkey retunes anyway).
                let changed = self.aprs_slots ^ m;
                self.aprs_slots = m;
                if !self.tx_owns() {
                    (0..SLOTS as u8).filter(|s| changed & 1 << s != 0).for_each(|s| self.retune(s));
                }
            }
            // WATCH-16.3 (upstream `d2f54150`): the slot that transmitted (PTT B keys B) keeps listening with the active one
            RadioCmd::PauseWatch(secs) => self.watcher.pause(now, secs, 1 << (self.live.tx.slot as usize % SLOTS)),
            RadioCmd::Scan { slot, on } => self.scan(slot, on),
            RadioCmd::ScanRangeSet { slot, what, f } => self.scan_range_set(slot, what, f),
            RadioCmd::ScanSkip { slot, hits } => {
                let i = slot as usize % SLOTS;
                let o = if self.scans[i].hits != hits {
                    scan::Out::default() // meant for the call before
                } else if self.chans.is_on(i) {
                    self.chans.skip_once(i, &mut self.scans[i], now)
                } else {
                    let r = Range { skipped: if self.preset_slot as usize == i { &self.preset_skips[..self.preset_n as usize] } else { &[] }, ..self.ranges[i] };
                    self.scans[i].skip_once(&scan::Walk::Range(r), now)
                };
                self.scan_out(i, o);
            }
            RadioCmd::ScanDir { slot, up, .. } => {
                let i = slot as usize % SLOTS;
                let o = if self.chans.is_on(i) {
                    self.chans.dir(i, &mut self.scans[i], up, now)
                } else {
                    let r = Range { skipped: if self.preset_slot as usize == i { &self.preset_skips[..self.preset_n as usize] } else { &[] }, ..self.ranges[i] };
                    self.scans[i].dir(up, &scan::Walk::Range(r), now)
                };
                self.scan_out(i, o);
            }
            RadioCmd::Monitor { slot, on } => self.monitor = self.monitor & !(1 << slot) | (on as u8) << slot,
            RadioCmd::Mute(m) => {
                self.user_mute = m;
            }
            RadioCmd::SlotOff(m) => self.user_off = m,
            RadioCmd::ScanTx(on) => self.scan_tx = on,
            RadioCmd::ToneLevel(l) => self.tone_level = l.min(2),
            RadioCmd::RxPpm(_) => return Some(c),
            RadioCmd::BeepVol(v) => {
                // SND-3: Low, Mid, High. The DAC beep at levels 5, 7, 9 (a quiet Low; 11 would be full scale); the DTMF sidetone (on the
                // BK4829, it goes on air) at the matching points of the generator's old 1-5 scale.
                let i = v.clamp(1, 3) as usize - 1;
                self.beep_gain = tonegen::beep_gain([2, 3, 5][i]);
                self.beep_level = [5, 7, 9][i];
            }
            #[cfg(feature = "tx")]
            RadioCmd::MicGain(g, s) => (self.tx.mic, self.tx.spk_mic) = (g.clamp(1, ferrite_core::vox::MIC_MAX), s.clamp(1, ferrite_core::vox::MIC_MAX)),
            RadioCmd::AudioFilters(f) => {
                #[cfg(feature = "tx")]
                {
                    self.tx_af_off = radio_chip::tx_voice_off(&f); // the next key-up's (SND-15.1)
                }
                let rx_off = radio_chip::rx_voice_off(&f);
                if self.rx_af_off != rx_off {
                    self.rx_af_off = rx_off;
                    if self.tx_owns() { return None; }
                    // SND-15.2: each chip receiving now takes only REG_2B's voice bits live (no retune: no click,
                    // a packet not cut), where they change; a chip asleep or keyed has no receive set-up and takes
                    // them at its next tune.
                    for n in 0..2u8 {
                        // The slot's filter set-up is read before `self.chip`, which borrows this task mutably.
                        if let (Some(was), Some((s, _))) = (self.rx_set[n as usize], self.tuned[n as usize]) {
                            let off = self.voice_rx_off(s);
                            let now = radio_chip::rx_voice_switch(&mut self.chip(n), &was, off);
                            self.rx_set[n as usize] = Some(now);
                            // SND-16: a gate-only change leaves REG_2B alone, so the REG_28/REG_73 pair takes this
                            // same tail as a tune.
                            self.rx_data_sync(n, &now);
                        }
                    }
                }
            }
            #[cfg(feature = "tx")]
            RadioCmd::TxTimeout(s) => self.tx.timeout_s = s.clamp(30, 600),
            #[cfg(not(feature = "tx"))]
            RadioCmd::MicGain(..) | RadioCmd::TxTimeout(_) => {}
            #[cfg(feature = "tx")]
            RadioCmd::Vox { level, tail } => {
                self.tx.vox = (level.min(9), tail.max(1));
                if level == 0 {
                    self.tx.vox_det = ferrite_core::vox::Vox::new();
                    self.live.tx.voice = false;
                }
            }
            #[cfg(feature = "tx")]
            RadioCmd::VoxScreen(ok) => self.tx.vox_screen = ok,
            // Nothing keys in this build, so VOX has nothing to do.
            #[cfg(not(feature = "tx"))]
            RadioCmd::Vox { .. } | RadioCmd::VoxScreen(_) => {}
            // SND-12, from the input task: as stock, PE1 follows the speaker mic and PB8 goes on with it. Removed,
            // PB8 stays as it is (it may carry receive or repeat audio now) until the next speaker change clears it.
            RadioCmd::Accessory(on) => {
                ACC_ROUTE.write(on);
                if on {
                    AMP_EN[0].write(true);
                }
            }
            RadioCmd::Squelch(l) => self.param(self.active, Param::Squelch, l as i32),
            RadioCmd::BcastSlot(s) => self.bcast_slot = s,
            RadioCmd::HfSeek { up } => self.hf_seek(up),
            RadioCmd::SiOpts(o) => {
                // BCR-32, HF-35: kept for the next power-up, and applied now if the SI4732 runs
                if o != self.si_opts {
                    self.si_opts = o;
                    // Lodestone item 3: a new gain setting restarts the leveler. On an up SI4732 this puts
                    // the trimmed RX_VOLUME and held attenuation back too; `si_apply` below then sets the
                    // new options' own AGC index.
                    self.hf_leveler_restart(self.hf.as_ref().is_some_and(|h| h.si));
                    if si_apply(&mut self.si, o).is_err() {
                        log(b"si opts FAILED", 0);
                    }
                }
            }
            RadioCmd::Lease => {} // MODE-3: renewed above (`Lease::note`)
            RadioCmd::Same(on) => self.same_on = on,
            RadioCmd::DtmfRx(on) => self.dtmf_on = on,
            #[cfg(feature = "tx")]
            RadioCmd::ToneBurst { on } => self.keyed_tone(if on { Some(1750) } else { None }, None),
            #[cfg(feature = "tx")]
            RadioCmd::Dtmf { key, on } => self.keyed_tone(None, if on { tonegen::dtmf_symbol(key) } else { None }),
            // Without the `tx` build nothing is keyed, so there is nothing to send them on.
            #[cfg(not(feature = "tx"))]
            RadioCmd::ToneBurst { .. } | RadioCmd::Dtmf { .. } => {}
            #[cfg(feature = "tx")]
            RadioCmd::TxTones { phase, cw, sidetone } => (self.tx.phase, self.tx.cw, self.tx.sidetone) = (phase.min(3), cw.min(2), sidetone),
            #[cfg(feature = "tx")]
            RadioCmd::CwCall { chunk, text } => {
                let at = (chunk as usize).min(1) * 5;
                self.tx.cw_call[at..at + 5].copy_from_slice(&text);
                self.tx.cw_len = self.tx.cw_call.iter().position(|&c| c == 0).unwrap_or(10) as u8;
            }
            #[cfg(feature = "tx")]
            RadioCmd::DtmfTiming { ms, delay_10ms } => self.tx.dtmf = (ms.clamp(50, 200), delay_10ms.min(100)),
            #[cfg(feature = "tx")]
            RadioCmd::DtmfSeq { chunk, keys } => {
                let at = (chunk as usize).min(3) * 5;
                let n = (16 - at).min(5);
                self.tx.digits[at..at + n].copy_from_slice(&keys[..n]);
            }
            #[cfg(feature = "tx")]
            RadioCmd::DtmfSend { len } => self.dial(len),
            // Nothing transmits in this build.
            #[cfg(not(feature = "tx"))]
            RadioCmd::TxTones { .. }
            | RadioCmd::CwCall { .. }
            | RadioCmd::DtmfTiming { .. }
            | RadioCmd::DtmfSeq { .. }
            | RadioCmd::DtmfSend { .. } => {}
            // Not on the radio yet, each waiting on something named in the manual's Status lines: band scope,
            // tone search, crossband (chapters 21, 22, 19): their own exclusive modes, after 2d.
            RadioCmd::ScopeCfg { bars, dwell, strip } => self.scope_cfg = (bars, dwell, strip),
            // SCOPE-14: the pass starts again from its first point once the hold is over.
            RadioCmd::SweepHold => {
                let now = now_ms() as u32;
                if let Some(sc) = self.scope.as_mut().filter(|sc| sc.listen == 0) {
                    if self.sweep_hold.input(now) {
                        (sc.i, sc.started, sc.look) = (0, now, 0);
                        self.scope_point();
                    }
                }
            }
            // Tone search: its own exclusive mode (TSRCH-3); until Oct 15, 2026 this dropped it.
            RadioCmd::ToneSearch { slot, on } => self.tone_search(slot, on),
            // XB-2: no transmit in this build; the UI refuses first, and the radio says so too.
            #[cfg(not(feature = "tx"))]
            RadioCmd::Crossband(c) => {
                let stopped = ferrite_core::xb::Stop::NoTx as u8;
                self.live.mode = if c.is_some() { ModeLive::Xb(ferrite_core::msg::XbLive { stopped, ..Default::default() }) } else { ModeLive::Off };
            }
            #[cfg(feature = "tx")]
            RadioCmd::TxPlan { tx, region, extend, confirmed } => {
                let r = Region::ALL.get((region & 0x7f) as usize).copied().unwrap_or(Region::Other);
                self.tx.plan = Some((tx, r, extend, confirmed as u8 | (region >> 7) << 1));
                if region & 0x80 == 0 {
                    self.tx.region = Some((r, extend));
                }
            }
            RadioCmd::SatTone { tone, hd, power } => self.sat_tone(tone, hd, power),
            // Transmit code is out of this build: the UI refuses first (RX-only build).
            #[cfg(not(feature = "tx"))]
            RadioCmd::Transmit { .. } | RadioCmd::TxCut { .. } | RadioCmd::TransmitData { .. } | RadioCmd::TxPlan { .. } | RadioCmd::DigiKey { .. } | RadioCmd::DigiUnkey(_) | RadioCmd::Ft8Tx(_) | RadioCmd::Ft8Stop | RadioCmd::PaCalArm(_) | RadioCmd::PaCalKey(_) => {}
            #[cfg(feature = "tx")]
            RadioCmd::NearbyCheck { freq, token } => self.nearby_check(freq, token),
            #[cfg(feature = "tx")]
            RadioCmd::NearbyRelease(token) => Self::nearby_release(token),
            #[cfg(not(feature = "tx"))]
            RadioCmd::NearbyCheck { .. } | RadioCmd::NearbyRelease(_) => {}
            RadioCmd::Tune(_) | RadioCmd::TuneManaged { .. } => {}
            RadioCmd::TuneSlot { .. } | RadioCmd::Active(_) | RadioCmd::BatterySave(_) | RadioCmd::LowPower(_)
            | RadioCmd::Activity | RadioCmd::Broadcast(_) | RadioCmd::Hf { .. } | RadioCmd::Shutdown
            | RadioCmd::Counter(_) | RadioCmd::Beep { .. } | RadioCmd::Chime { .. } | RadioCmd::BootSound { .. }
            | RadioCmd::Sweep { .. } | RadioCmd::ScopeListen { .. } | RadioCmd::SatRx(_) | RadioCmd::SatUp(_) => return Some(c),
            #[cfg(feature = "tx")]
            RadioCmd::Crossband(_) | RadioCmd::Transmit { .. } | RadioCmd::TxCut { .. }
            | RadioCmd::TransmitData { .. } | RadioCmd::DigiKey { .. } | RadioCmd::DigiUnkey(_)
            | RadioCmd::Ft8Tx(_) | RadioCmd::Ft8Stop | RadioCmd::PaCalArm(_) | RadioCmd::PaCalKey(_) => return Some(c),
        }
        None
    }
}

/// Card lode-pa-cal H2: the commands that would key the radio while a calibration session runs.
#[cfg(feature = "tx")]
fn cal_blocks(c: &RadioCmd) -> bool {
    matches!(
        c,
        RadioCmd::Transmit { on: true, .. }
            | RadioCmd::TransmitData { on: true, .. }
            | RadioCmd::Ft8Tx(_)
            | RadioCmd::Crossband(Some(_))
            | RadioCmd::DigiKey { .. }
            | RadioCmd::SatUp(_)
            | RadioCmd::SatTone { .. }
            | RadioCmd::CwCall { .. }
            | RadioCmd::TxTones { .. }
    )
}

