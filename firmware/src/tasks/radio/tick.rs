//! The receive tick: the engines, the watch hop and the audio; the ADC reads and VOX.

use super::*;

/// WATCH-2.2: Lodestone is built for the RT-950 Pro alone, whose two front ends were measured with both receive
/// paths on (upstream Ferrite gates this on its board model).
fn both_bands_model() -> bool { true }

// Keep the observations from before the watch turn, even when the chip retunes.
struct Heard {
    listening: Option<u8>,
    /// WATCH-2.2: both chips were read.
    both: bool,
    sampled_tuning: Option<(u8, Freq10)>,
    sq: [bool; 2],
    heard: [bool; 2],
    toned: [bool; 2],
    rise: [bool; 2],
    /// WATCH-17.7: the chips whose slot reads empty, a bit each.
    empty: u8,
    scan_open: [bool; SLOTS],
    /// SCAN-20.4: each channel scan's stop's receive tone, and whether it is heard.
    scan_tone: [scan::Tone; SLOTS],
    /// SCAN-30: a dual scan's other chip.
    mate: Option<super::mate::Seen>,
    read_mask: u8,
    probe_mask: u8,
    open_mask: u8,
    toned_mask: u8,
}

impl Radio {
    /// The engines' tick: each listening chip's squelch, the watch turn, the scans, the chips and the path, and
    /// the audio.
    /// SBAR-20: the MCU's die temperature every 10 s, for the System page (informational; read here because the
    /// Radio task owns the ADC's software reads).
    fn mcu_temp(&mut self) {
        use crate::hal::adc;
        let now = now_ms() as u32;
        // PWR-20: the battery (PA1) every 2 s, here too, as the Radio task owns the ADC's software reads.
        if self.bat_at.is_none_or(|t| now.wrapping_sub(t) >= 2_000) {
            self.bat_at = Some(now);
            adc::init();
            crate::chan::BATTERY_RAW.store(adc::read_avg(adc::CH_PA1, 8), core::sync::atomic::Ordering::Relaxed);
        }
        if self.temp.0.is_some_and(|t| now.wrapping_sub(t) < 10_000) {
            return;
        }
        self.temp.0 = Some(now);
        adc::init();
        // The battery's PA1 read just before (every 10 s the two fall together) leaves its divider's voltage on the
        // sample capacitor: one conversion of each internal channel thrown away first.
        adc::sensors(true);
        let _ = adc::read(adc::CH_TEMP);
        let ts = adc::read_avg(adc::CH_TEMP, 4);
        let _ = adc::read(adc::CH_VREF);
        let vref = adc::read_avg(adc::CH_VREF, 4);
        adc::sensors(false);
        crate::chan::MCU_TEMP_RAW.store((ts as u32) << 16 | vref as u32, core::sync::atomic::Ordering::Relaxed);
        if let Some(c10) = ferrite_core::mcutemp::temp_c10(ts, vref) {
            let s = ferrite_core::mcutemp::smooth(self.temp.1, c10);
            self.temp.1 = Some(s);
            crate::chan::MCU_TEMP.store(s, core::sync::atomic::Ordering::Relaxed);
        }
    }

    /// VOX (VOX-2, VOX-3, VOX-5, VOX-14): every 20 ms, PA0's mic level against the level's threshold; speech
    /// (with its tail) goes to the UI in `TxLive::voice`, which keys the active slot (VOX-13). Blocked while the
    /// active slot receives and nothing is keyed, while the input task debounces a speaker-mic change, or while the
    /// UI shows anything but home (VOX-3).
    #[cfg(feature = "tx")]
    fn vox_poll(&mut self) {
        use crate::hal::adc;
        let (level, tail) = self.tx.vox;
        if level == 0 {
            return;
        }
        let now = now_ms() as u32;
        if now.wrapping_sub(self.tx.vox_at) < 20 {
            return;
        }
        self.tx.vox_at = now;
        adc::init();
        let mic = adc::read(adc::CH_PA0);
        let changing = crate::chan::ACCESSORY.load(core::sync::atomic::Ordering::Relaxed) & ferrite_core::acc::CHANGING != 0;
        // VOX-3, as stock (0x08025994): never while any audio plays (a slot heard, the broadcast, a beep: the
        // speaker on, which also turns the tap off through PB8) or any slot's squelch is open; then the 1.5 s hold.
        let audio = SPEAKER_ON.load(core::sync::atomic::Ordering::Relaxed) || self.si.mode().is_some();
        // And, as stock's UI mode (state+1 != 0), any screen but home: the detector reset, 1.5 s after home again.
        let blocked = changing || !self.tx.vox_screen || !self.tx_owns() && (audio || self.live.slots.iter().any(|s| s.squelch_open));
        self.live.tx.voice = self.tx.vox_det.step(mic, level, tail as u32 * 100, blocked, now);
    }

    pub(super) fn watch_absent(&mut self) {
        self.set_digi_rx(None);
        self.watch_sample = self.watch_sample.absent();
        // Withdrawal is safe before the corresponding snapshot: it cannot grant a claim.
        crate::tasks::sstv::put(self.watch_sample);
    }

    pub(super) async fn tick(&mut self) {
        // Clear per-tick validity, tone reasons, and noise in working state without publishing mid-tick
        // clears to `ROUTE` across async chip settle awaits; `mod.rs` publishes on `send_if_modified`,
        // while `route_begin()` clears `ROUTE` up front on the command path.
        self.route.begin();
        // Card lode-pa-cal F-L1: a session whose five minutes ran out (a dead phone, a pulled cable)
        // must not hold the radio. Clear the arm and tell the UI, so normal transmit recovers. Never
        // keep or start a key here.
        #[cfg(feature = "tx")]
        if self.tx.pa_cal_active
            && ferrite_app::pacal::cal_expired(self.tx.pa_cal_started_us, super::ssb::now_us())
        {
            self.tx.pa_cal_active = false;
            self.tx.pa_cal_arm = None;
            self.live.pa_cal = ferrite_core::msg::PA_CAL_STOPPED;
        }
        // DEC-7.2: put back below, where the decoders have their turn; a tick that returns first leaves None.
        let decoders_at = self.decoders_at.take();
        // SAFE-14: the PTT inputs looked at every tick, so the guard learns they were let go after boot. Looked at
        // only at key-up (as until Oct 13, 2026), PTT is pressed then and every key-up was refused on the radio.
        #[cfg(feature = "tx")]
        self.ptt_seen_released();
        {
            let st = self.holds_gone(); // (in a block: not kept in the task through the tick's other waits)
            self.run(&st).await;
        }
        let hf = self.hf.is_some();
        #[cfg(feature = "tx")]
        let hf = {
            use ferrite_radio::life::{self, Turn};
            match life::service(self, now_ms() as u32, super::tx::ptt_pressed() != 0, hf).await {
                Turn::Owned => {
                    self.watch_absent();
                    return;
                }
                Turn::Hf => true,
                Turn::Receive => false,
            }
        };
        if !self.tx_owns() {
            self.mcu_temp();
            self.seek_poll();
            self.fm_poll();
            self.sq_cal();
        }
        #[cfg(feature = "tx")]
        self.vox_poll();
        #[cfg(feature = "tx")]
        self.dial_step(); // DTMF-1: the dialled sequence's next step
        if hf {
            self.unread(0); // SQL-21: HF mode reads no slot
            // Keyed from HF mode (HF-23): the keyed tick as from home (TX-30 backstop, TX-31 duty limit, TX-32
            // battery under load); the HF receiver's report waits for the unkey (TX audit M5).
            #[cfg(feature = "tx")]
            if self.tx_owns() {
                self.watch_absent();
                return self.tx_tick(now_ms() as u32).await;
            }
            // HF-23.1 (ferrite#130): after a key-up (PTT on 10 m or 6 m, a beacon) HF's receive was left off
            if core::mem::take(&mut self.hf_resume) {
                if let Some(h) = self.hf {
                    self.hf(h.freq, h.mode, true).await;
                }
                self.watch_absent();
                return;
            }
            if self.seek.is_none() {
                self.hf_poll();
            }
            self.watch_absent();
            return;
        }
        // Satellite mode owns both chips while its screen is open (SAT-1, SAT-14): no watch, scan or decoders.
        if self.sat.is_some() {
            self.unread(0); // SQL-21: the downlink is no slot
            self.watch_absent();
            return self.sat_tick().await;
        }
        // The crossband repeater owns both chips while it runs (XB-13: no watch, scan or Battery Save); local PTT
        // holds it (XB-14), and that transmission runs as any other.
        #[cfg(feature = "tx")]
        if let Some((held, sides)) = self.xb.as_ref().map(|x| (x.rep.held(), 1 << x.sides[0] | 1 << x.sides[1])) {
            self.unread(sides); // SQL-21: the repeater's two sides alone are read
            // XB-13: Battery Save stepped as busy, so its receivers stay awake and its deadline stays ahead (decision
            // 163: left unstepped, it went past 10 s after the start and the Radio task woke every 1 ms).
            let a = self.save.tick(now_ms(), true);
            self.apply(a).await;
            let now = now_ms() as u32;
            if !held {
                self.watch_absent();
                return self.xb_tick(now).await;
            }
            if self.tx_owns() {
                self.watch_absent();
                return self.tx_tick(now).await;
            }
            self.watch_absent();
            return;
        }
        // Battery Save asleep: only its phase change runs (PWR-*). Returning before it, as this did, left its wake
        // time in the past, so the main loop's wait fired at once forever: the Radio task spun above the UI and the
        // receivers never woke (on the black radio, Oct 12, 2026, once real squelch thresholds let it sleep).
        if self.save.asleep() {
            let a = self.save.tick(now_ms(), false);
            self.apply(a).await;
            // A kept slot (APRS mode's C) listens on through the sleep: the turn runs for it alone (PWR-4).
            if self.save.asleep() && self.kept() == 0 {
                self.bcast_audio(now_ms() as u32, false, None); // BCR-19: the broadcast plays on, and returns on time
                self.watch_absent();
                return;
            }
        }
        let now = now_ms() as u32;
        // SQL-21: the scope reads its strip's slot while it listens there, tone search its slot, the counter none.
        if let Some(sc) = self.scope.as_ref() {
            self.unread(sc.home.filter(|_| sc.listen != 0).map_or(0, |s| 1 << (s as usize % SLOTS)));
            self.watch_absent();
            return self.scope_tick(now);
        }
        if self.counter.is_some() {
            self.unread(0);
            self.watch_absent();
            return self.counter_tick(now).await;
        }
        if let Some((s, _)) = self.tsearch {
            self.unread(1 << (s as usize % SLOTS));
            self.watch_absent();
            return self.tsearch_tick().await;
        }
        // Keyed: the chips and paths are the transmission's (TX-29); only the sequencer's timeout, duty limit
        // and battery under load run.
        #[cfg(feature = "tx")]
        if self.tx_owns() {
            self.watch_absent();
            return self.tx_tick(now).await;
        }
        let h = self.rx_heard(now);
        // SAME on a weather channel's chip (DEC-19), then DTMF on the others (DEC-6).
        self.decoders_at = decoders_at;
        let sq = h.sq;
        self.decoders_turn(now, Some(sq)); // DEC-7.2: the same turn as during a sound
        let out = self.rx_turn(now, &h);
        self.reset_now = 0;
        // BCR-23.1: while the broadcast plays both band receive selects stay on (the path machine's hold, SAFE-24:
        // never the HF select or the relay; a key-up clears both first), so a hop between VHF and UHF moves no pin
        // WATCH-2.2: and with a kept slot on one chip and a slot on the other, so that neither waits for the path
        {
            let st = self.both_holds(now, &out);
            self.run(&st).await;
        }
        // 4. The path on the chip to listen to now, and that chip on the slot the engine names; the other asleep
        // unless a kept slot has it (WATCH-2, PWR-7, decision 111: one BK4829 awake at a time, as stock).
        let path = self.hop.next(now, &out, self.active);
        let awake = watch::awake(&out, path, self.kept());
        // PWR-21: the chip the hop turns to by the next tick has its supplies on now, so their settle overlaps
        // this dwell and the hop isn't delayed; it is tuned (receive on) at the hop as before.
        let early = if self.settle.wake_ms > 0 { self.hop.due(now, &out, self.active, TICK_MS as u32) } else { None };
        let lend = self.mate_lend(path);
        // The chips to listen with first, those to sleep after: a sleep's settle never holds up the other chip.
        for listen in [true, false] {
            for n in 0..2u8 {
                let want = out.chip[n as usize].filter(|_| awake[n as usize]).map(|s| (s, self.slots[s as usize].rx_freq()));
                // SCAN-30: the chip a dual scan's other band has
                let mate = lend.and_then(|(l, w)| w.filter(|_| l.chip == n));
                let want = mate.or(want);
                if want.is_some() != listen {
                    continue;
                }
                if want.is_none() && early == Some(n) && self.has(n) && self.tuned[n as usize].is_none() {
                    self.ldo_on(n);
                    continue;
                }
                self.tune_chip(n, want).await;
            }
        }
        if let Some(n) = path {
            if let Some((_, f)) = self.tuned[n as usize] {
                self.select_rx(f, Cause::Auto).await;
            }
        }
        if self.mate_on() || lend.is_some() {
            self.mate_air(now, lend.map(|l| l.0)).await;
        }
        let busy = self.rx_after(now, &h, &out, path);
        // SQL-8: the squelch opening or closing holds the receiver on for 10 s.
        let a = self.save.squelch(now_ms(), self.live.slots.iter().any(|s| s.squelch_open));
        self.apply(a).await;
        let a = self.save.tick(now_ms(), busy);
        self.apply(a).await;
    }

    /// SAFE-24: the holds on both receive paths let go when a mode takes the chips: the dual scan's (SCAN-30.4: for the
    /// broadcast or the APRS slot too) and the kept slot's (WATCH-2.2: or no slot is kept now).
    #[inline(never)]
    fn holds_gone(&mut self) -> Steps {
        let mut st = Steps::default();
        if self.mate_on() && !self.mate_allowed() {
            self.mate_drop(&mut st);
        }
        if self.path.holds(Hold::Kept) && (self.kept() == 0 || self.exclusive()) {
            let _ = self.path.hold_both(Hold::Kept, false, &mut st);
            if self.si.mode().is_none() {
                self.ldo_release();
            }
        }
        st
    }

    /// WATCH-2.2: both chips are listened to, a kept slot's and the other: the hold on both receive paths is on.
    pub(super) fn kept_both(&self) -> bool {
        self.path.holds(Hold::Kept) && self.path.both_live()
    }

    /// SAFE-24: the watch's holds on both band receive selects after its turn: the broadcast's (BCR-23.1) and the kept
    /// slot's (WATCH-2.2, `watch::both_wanted`; refused, the path takes turns as before). A chip just given its path
    /// starts its squelch afresh, and settles as a tuned one.
    #[inline(never)]
    fn both_holds(&mut self, now: u32, out: &watch::Out) -> Steps {
        let mut st = Steps::default();
        let chips = self.has(0) && self.has(1);
        let _ = self.path.hold_both(Hold::Bcast, self.fm.is_some() && chips, &mut st);
        let was = self.path.holds(Hold::Kept);
        let scanning = self.scans[self.active as usize].running() && !self.save.asleep();
        let want = both_bands_model() && chips && self.swap == 0 && self.kept() != 0 && watch::both_wanted(out, was, scanning);
        let _ = self.path.hold_both(Hold::Kept, want, &mut st);
        if !was && self.path.holds(Hold::Kept) {
            for n in 0..2u8 {
                if self.hop.chip() != Some(n) {
                    self.sq_key[n as usize] = None;
                    self.tuned_at[n as usize] = now;
                }
            }
        }
        st
    }

    #[inline(never)]
    fn sq_cal(&mut self) {
        if self.tx_owns() { return; }
        // SQL-1: the calibration's squelch tables, once the UI task has read them: every tuned chip again; with
        // a factory crystal trim (CAL-12), its frequency too.
        if let Some(c) = crate::chan::SQ_CAL.try_take() {
            let retune = c.trim() != self.sqcal.trim();
            self.sqcal = c;
            if retune {
                self.set_digi_rx(None);
            }
            for n in 0..2u8 {
                if let Some((s, f)) = self.tuned[n as usize] {
                    if retune {
                        let w = self.sqcal.rx_word(f);
                        let mut bk = self.chip(n);
                        bk.set_freq(w * 10);
                        bk.rx_on();
                    }
                    let level = self.slots.get(s as usize).map_or(self.slots[self.active as usize].sq, |sl| sl.sq);
                    let regs = self.sqcal.regs(f, level);
                    radio_chip::squelch(&mut self.chip(n), regs);
                    self.sq_regs[n as usize] = Some(regs);
                }
            }
        }
    }

    /// A mode that owns the chips and their audio, not ordinary receive: HF, the satellite screen, the crossband
    /// repeater, the scope, the counter or tone search. A call's tail mute does not look between ticks then.
    pub(super) fn exclusive(&self) -> bool {
        #[cfg(feature = "tx")]
        let xb = self.xb.is_some();
        #[cfg(not(feature = "tx"))]
        let xb = false;
        xb || self.hf.is_some() || self.sat.is_some() || self.scope.is_some() || self.counter.is_some() || self.tsearch.is_some()
    }

    /// SQL-22: forget a call's tail-mute state. Every path that clears [`Self::tuned`] calls this, so an exclusive
    /// mode or a retune cannot leave an armed mute waking the task every 3 ms or holding a chip muted. The chip that
    /// had the speaker is unmuted first: the reset never leaves it silent.
    pub(super) fn tail_reset(&mut self) {
        self.tail_reset_as(false);
    }

    /// A mode change clears the chips: the scans they carried lose their tone waits and a priority look under way.
    pub(super) fn tail_reset_cancel(&mut self) {
        self.tail_reset_as(true);
    }

    fn tail_reset_as(&mut self, cancel: bool) {
        let muted = self.tail_chip.filter(|&n| self.tail_mute[n as usize].1);
        self.tail_mute = [(ferrite_core::softsq::TailMute::DEFAULT, false); 2];
        self.tail_chip = None;
        // SCAN-20.4: a mode change or retune ends any tone wait on a chip's slot. The tick's own clock, not a later
        // one: the same tick evaluates the scan, and a start time ahead of it reads as an age past the dwell.
        let now = if self.reset_now != 0 { self.reset_now } else { now_ms() as u32 };
        for n in 0..2u8 {
            if let Some((s, _)) = self.tuned[n as usize] {
                if (s as usize) < SLOTS {
                    if cancel {
                        self.scans[s as usize].end_look();
                    }
                    self.scans[s as usize].break_step(now);
                }
            }
        }
        if let Some(n) = muted {
            self.chip(n).af_out(AfOut::Normal);
        }
    }

    /// SQL-22: whether a call is on whose drop is looked for between ticks: ordinary receive only, not keyed.
    pub(super) fn tail_armed(&self) -> bool {
        ferrite_core::softsq::allowed(self.tail_mute.iter().any(|t| t.0.armed()), self.exclusive(), self.path.keyed().is_some())
    }

    /// SQL-22 (ferrite#103): the look between ticks: a strong carrier gone mutes its chip now, not at the next tick.
    #[inline(never)]
    pub(super) fn tail_peek(&mut self) {
        for n in 0..2u8 {
            if !self.tail_mute[n as usize].0.armed() || self.tuned[n as usize].is_none() {
                continue;
            }
            let (raw, noise) = {
                let mut bk = self.chip(n);
                (bk.rssi(), bk.noise())
            };
            let Some(mute) = self.tail_mute[n as usize].0.peek(raw, noise) else { continue };
            self.tail_mute[n as usize].1 = mute;
            #[cfg(feature = "bench-core")]
            if mute {
                self.tail_from = now_ms() as u32;
                log(b"tail peek, noise ", noise as u32);
            } else {
                log(b"tail back, ms ", (now_ms() as u32).wrapping_sub(self.tail_from));
            }
            // only the chip the last tick put on the speaker: the SI4732's broadcast, the bench raw route and the
            // modes' own paths are not ours to touch
            if self.tail_chip == Some(n) {
                self.chip(n).af_out(if mute { AfOut::Mute } else { AfOut::Normal });
            }
        }
    }

    #[inline(never)]
    fn rx_heard(&mut self, now: u32) -> Heard {
        let both = self.kept_both();
        self.reset_now = now;
        self.rx_setup = 0;
        let listening = self.hop.chip();
        // The active slot's tuning as read this tick: with both paths on either chip may carry it, so this looks at
        // every chip [`watch::chip_read`] names, not just the hop's.
        let sampled_tuning = (0..2u8)
            .find(|&n| watch::chip_read(both, listening, n) && self.tuned[n as usize].is_some_and(|(s, _)| s == self.active))
            .and_then(|n| self.tuned[n as usize]);
        // 1. What each chip heard for the slot it was on: the carrier squelch (watch) and the tone (audio); for a
        // scan's fast step, the RSSI over the floor (SCAN-21).
        let mut sq = [false; 2];
        let mut heard = [false; 2]; // the chips read this tick: the others keep their slot's last state (HOME-15)
        let mut toned = [false; 2];
        // WATCH-17.5: each chip's squelch rising, from the decision this tick used (never a stale one)
        let mut rise = [false; 2];
        let mut empty = 0u8; // WATCH-17.7: the chips whose slot reads empty
        let mut scan_open = [false; SLOTS];
        let mut scan_tone = [scan::Tone::Off; SLOTS];
        let mut read_mask = 0u8;
        let mut probe_mask = 0u8;
        let mut open_mask = 0u8;
        let mut toned_mask = 0u8;
        for n in 0..2u8 {
            let Some((s, _)) = self.tuned[n as usize] else { continue };
            if !watch::chip_read(both, listening, n) || s >= SLOTS as u8 {
                continue;
            }
            // SQL-18.7: the chip's own decision with stock's debounce (the default, 0 9 5 Chip, and always on AM);
            // 0 9 5 Software: the software squelch (SQL-18, decision 269) on FM, with the thresholds the chip was
            // given. The APRS slot keeps its own over the chip's bit (SQL-18.4, SQL-19).
            let aprs = self.aprs_slots & 1 << s != 0;
            let soft = (!ferrite_core::softsq::chip_decides() && !self.slots[s as usize].am && !aprs).then_some(()).and(self.sq_regs[n as usize]);
            // SQL-22: an open squelch reads its noise too (the drop leaves the band's noise behind), not only the
            // software squelch
            let (sq_now, was_open) = (self.slots[s as usize].sq, self.live.slots[s as usize].squelch_open);
            let listen = soft.is_some() || sq_now != 0 && was_open;
            let mut bk = self.chip(n);
            let (raw, st) = (bk.rssi(), bk.status());
            let noise = if listen { bk.noise() } else { 0 };
            self.route.sample(s, self.tuned[n as usize], self.slots[s as usize].rx_freq());
            if soft.is_some() {
                self.route.noise(s, noise);
            }
            let rssi = raw as i16 / 2 - 160;
            if self.sq_key[n as usize] != self.tuned[n as usize] {
                // retuned: a fresh squelch, closed
                (self.soft_sq[n as usize], self.sq_key[n as usize]) = (Default::default(), self.tuned[n as usize]);
                self.sq_at[n as usize] = now; // SQL-18.5: the first reading counts no time
                (self.chip_sq[n as usize], self.tone_hold[n as usize]) = (Default::default(), Default::default());
                self.tail_reset(); // SQL-22: a fresh tune starts from its own level
                #[cfg(feature = "bench-core")]
                {
                    self.sq_tuned[n as usize] = (now, false); // the squelch timing log: from this retune
                }
                self.aprs_sq[n as usize].retuned(now); // SQL-19.2: settling
            }
            // SQL-18.5: this reading counts for the time since the last (10 ms in watch or scan, 50 ms alone)
            let dt = now.wrapping_sub(self.sq_at[n as usize]).min(1000) as u16;
            self.sq_at[n as usize] = now;
            let fast = self.scans.get(s as usize).is_some_and(|sc| sc.listening()) || aprs;
            let decided = match soft {
                Some(regs) => {
                    #[cfg(feature = "bench-core")]
                    let was = self.soft_sq[n as usize].open();
                    let now_open = self.soft_sq[n as usize].step(&ferrite_core::softsq::Limits::from_regs(regs), raw, noise, fast, dt);
                    rise[n as usize] = self.soft_sq[n as usize].rising();
                    #[cfg(feature = "bench-core")]
                    if now_open != was {
                        // the bench's check against the chip: each change, its readings, and what the chip said
                        log(if now_open { b"sq open, noise " } else { b"sq shut, noise " }, noise as u32);
                        log(b"  rssi dBm + 200: ", (rssi + 200).max(0) as u32);
                        log(b"  chip says open: ", st.squelch_open as u32);
                    }
                    now_open
                }
                // SQL-19: the APRS slot over the chip's decision: no spikes, nothing while the retune settles
                None if aprs => {
                    let (o, _ended) = self.aprs_sq[n as usize].step(now, st.squelch_open);
                    crate::tasks::dsp::SQ_LAG_MS.store(self.aprs_sq[n as usize].lag_ms, core::sync::atomic::Ordering::Relaxed); // APRS-56.4
                    #[cfg(feature = "bench-core")]
                    if let Some(ms) = _ended {
                        log(b"aprs sq open ms ", ms);
                    }
                    o
                }
                None => {
                    #[cfg(feature = "bench-core")]
                    let was = self.chip_sq[n as usize].open();
                    let o = self.chip_sq[n as usize].step(st.squelch_open, fast, dt);
                    rise[n as usize] = self.chip_sq[n as usize].rising();
                    #[cfg(feature = "bench-core")]
                    if st.squelch_open && !self.sq_tuned[n as usize].1 {
                        self.sq_tuned[n as usize].1 = true;
                        log(b"sq bit open, ms after tune ", now.wrapping_sub(self.sq_tuned[n as usize].0));
                    }
                    #[cfg(feature = "bench-core")]
                    if o != was && o {
                        log(b"sq chip open, ms after tune ", now.wrapping_sub(self.sq_tuned[n as usize].0));
                    }
                    #[cfg(feature = "bench-core")]
                    if o != was {
                        log(if o { b"sq open (chip), rssi dBm + 200 " } else { b"sq shut (chip), rssi dBm + 200 " }, (rssi + 200).max(0) as u32);
                    }
                    o
                }
            };
            let open = decided || self.slots[s as usize].sq == 0;
            // SQL-13.1: the carrier itself, apart from level 0's always-open (kept per slot across watch turns)
            if decided {
                self.carrier |= 1 << s;
            } else {
                self.carrier &= !(1 << s);
            }
            let fl = &mut self.floor[n as usize];
            if !decided {
                *fl += (rssi - *fl) / 8; // a slow average of the quiet RSSI
            }
            sq[n as usize] = open;
            heard[n as usize] = true;
            // TSRCH-12: while the tone hint probes, the detectors scan: their reading, not a match, so the audio
            // stays shut this tick.
            let probing = self.hints[s as usize].probing();
            let matched = self.slots[s as usize].toned(open, &st);
            toned[n as usize] = !probing && self.tone_hold[n as usize].step(matched, open, dt); // SQL-18.8
            self.toned_slots = self.toned_slots & !(1 << s) | (toned[n as usize] as u8) << s; // DISP-15.10
            read_mask |= 1 << s;
            if probing {
                probe_mask |= 1 << s;
            }
            if open {
                open_mask |= 1 << s;
            }
            if toned[n as usize] {
                toned_mask |= 1 << s;
            }
            let sl = &mut self.live.slots[s as usize];
            // SQL-12.4: home's and the watch's meters show the level while the squelch is open or the slot is
            // monitored, else empty (as stock); the squelch screen reads `rssi_raw`, the level as read (SQL-12.1).
            sl.rssi = if open || self.monitor & 1 << s != 0 { rssi } else { rssi.min(-121) };
            sl.rssi_raw = rssi; // SQL-12.1
            scan_open[s as usize] = match self.scans[s as usize].check() {
                Check::Rssi => rssi > *fl + FAST_MARGIN_DB,
                Check::Squelch => open,
            };
            // SCAN-20.4 (decision 585): a channel scan's stop with a receive tone hits only once the chip hears it;
            // range scans stop on any carrier, as before
            if self.chans.is_on(s as usize) {
                let tone = self.slots[s as usize].rx_tone;
                scan_tone[s as usize] = scan::Tone::of(tone, !probing && radio_chip::tone_heard(tone, &st));
            }
            if probing {
                let (c, d) = self.chip(n).subtone_scan();
                let heard = radio_chip::heard_tone(c, d, &ferrite_app::slot::CTCSS, &ferrite_app::slot::DCS);
                if heard.is_some_and(|w| self.hints[s as usize].found(now, w) == HintAct::Restore) {
                    let sl = self.slots[s as usize];
                    radio_chip::subtone(&mut self.chip(n), sl.rx_tone, sl.rx_tail);
                }
            }
            // SCAN-29: an empty stop says so by its RSSI and noise long before the chip's squelch bit
            // settles. FM only: AM's noise reading isn't measured.
            // WATCH-17.7: so does an empty slot of the watch.
            let (on, want) = (self.tuned[n as usize].map_or(0, |t| t.1), self.slots[s as usize].rx_freq());
            if fast && !aprs {
                self.scans[s as usize].read(on, want, false); // SCAN-29.4: only ever this tick's reading
            }
            if (fast || self.watch_set & !(1 << s) != 0) && !open && !aprs && !self.slots[s as usize].am && now.wrapping_sub(self.tuned_at[n as usize]) >= scan::QUIET_MS {
                if let Some(regs) = self.sq_regs[n as usize] {
                    let z = if soft.is_some() { noise } else { self.chip(n).noise() };
                    let q = ferrite_core::softsq::Limits::from_regs(regs).quiet(raw, z);
                    if fast {
                        self.scans[s as usize].read(on, want, q);
                    } else {
                        empty |= (q as u8) << n;
                    }
                }
            }
            // SQL-22 (ferrite#103): a strong carrier's drop mutes at once; not AM (no FM noise), the APRS slot (the
            // decoder wants the packet's end, SQL-18.4), an always-open squelch or a monitored slot
            let quick = decided && !aprs && !self.slots[s as usize].am && self.slots[s as usize].sq != 0 && self.monitor & 1 << s == 0 && noise != 0;
            let was = self.tail_mute[n as usize].1;
            self.tail_mute[n as usize].1 = self.tail_mute[n as usize].0.step(quick, raw, noise, dt);
            #[cfg(feature = "bench-core")]
            match (was, self.tail_mute[n as usize].1) {
                (false, true) => self.tail_from = now,
                // the call back (a fade), or the squelch closed
                (true, false) => log(if quick { b"tail back, ms " } else { b"tail closed, ms " }, now.wrapping_sub(self.tail_from)),
                _ => {}
            }
            #[cfg(not(feature = "bench-core"))]
            let _ = was;
        }
        // PWR-26.9: the APRS slot's squelch to the DSP task, whose AFSK capture (and so the build's speed) runs only
        // while it is open: the chip read above, or the one APRS mode keeps awake beside the hop (APRS-16).
        let mut aprs_open = false;
        for n in 0..2u8 {
            let Some((s, _)) = self.tuned[n as usize] else { continue };
            if self.aprs_slots & 1 << s != 0 {
                // APRS-56.5: the capture from the chip's first open reading, a tick before the slot opens
                aprs_open |= if watch::chip_read(both, listening, n) { sq[n as usize] || self.aprs_sq[n as usize].arming() } else { self.kept() & 1 << s != 0 && self.chip(n).status().squelch_open };
            }
        }
        if aprs_open != self.aprs_open_sent && crate::chan::DSP.try_send(ferrite_core::msg::DspCmd::Squelch(aprs_open)).is_ok() {
            self.aprs_open_sent = aprs_open;
        }
        Heard { listening, both, sampled_tuning, sq, heard, toned, rise, empty, scan_open, scan_tone, mate: self.mate_heard(now), read_mask, probe_mask, open_mask, toned_mask }
    }

    #[inline(never)]
    fn rx_turn(&mut self, now: u32, h: &Heard) -> watch::Out {
        let Heard { listening, both, mut sq, mut heard, mut toned, rise, empty, scan_open, scan_tone, mate, .. } = *h;
        let a = self.active as usize;
        self.chans.dual_plan(a, &self.scans[a], now, self.mate_allowed());
        // 2. Scans step while their slot has a chip, on the answer from that chip. Before the watch turn, so the
        // turn gives a step to the other band that band's chip in this tick (decision 166): after it, as until Oct
        // 15, 2026, the old band's chip was tuned to the new frequency for a tick and the right one a tick late,
        // so a 70 cm channel after a 2 m one had 10 ms less of its step, from a chip just woken.
        for i in 0..SLOTS {
            // APRS-21.2.1 (ferrite#487): a stop on the APRS slot's frequency while that slot listens there has no chip
            // (APRS-21.2): it steps on as a quiet one, C hearing what is there.
            let deferred = self.deferred & 1 << i != 0;
            if !self.scans[i].running() || !deferred && !self.tuned.iter().any(|t| t.is_some_and(|(s, _)| s as usize == i)) {
                continue;
            }
            let open = scan_open[i] && !deferred;
            // SCAN-21.3: its step runs from when it could be heard; without the path, it waits
            if !deferred {
                match (0..2u8).find(|&n| watch::chip_read(both, listening, n) && self.tuned[n as usize].is_some_and(|(s, _)| s as usize == i)) {
                    Some(n) => self.scans[i].heard_from(self.tuned_at[n as usize]),
                    None => continue,
                }
            }
            let mut o = if self.chans.is_on(i) {
                self.chans.tick(i, &mut self.scans[i], now, open, scan_tone[i])
            } else {
                let r = Range { skipped: if self.preset_slot as usize == i { &self.preset_skips[..self.preset_n as usize] } else { &[] }, ..self.ranges[i] };
                self.scans[i].tick(&scan::Walk::Range(r), now, open)
            };
            // SCAN-30.2: the other chip's step; stopped on a call there, the slot is on it from here
            if let (Some(m), Some(s)) = (self.mate_step(i, now, mate), mate) {
                o = m;
                let n = s.chip as usize;
                (sq[n], heard[n], toned[n]) = (true, true, s.toned);
            }
            if o.ended {
                self.chans_end(i, o.hit.is_some()); // SCAN-28: ended on a hit (Resume "Stop"), it keeps the hit's
            } else if o.tune.is_some() {
                self.scan_look(i); // SCAN-28: the stop receives as its channel does
            }
            let sl = &mut self.live.slots[i];
            if let Some(f) = o.tune {
                self.slots[i].freq = f;
                sl.freq = f;
                self.route.withdraw(i as u8);
            }
            sl.held = self.scans[i].on_hit();
            sl.chan = if self.chans.is_on(i) { self.chans.chan(&self.scans[i]) + 1 } else { 0 };
            if o.hit.is_some() {
                sl.hits = sl.hits.wrapping_add(1);
                sl.last_hit = sl.freq;
                sl.hit_chan = sl.chan;
                log([b"scan hit A ", b"scan hit B ", b"scan hit C "][i % 3], sl.freq); // its frequency, 10 Hz
            }
            sl.skips = self.scans[i].skips.max(sl.skips);
            if o.ended {
                (sl.scanning, sl.held) = (false, o.hit.is_some());
            }
        }
        // 3. The watch turn, on the frequencies the scans just stepped to.
        let asleep = if self.save.asleep() { !self.kept() } else { 0 };
        let cfg = watch::Cfg { set: self.watch_set, active: self.active, freq: self.slots.map(|s| s.freq), muted: self.user_mute, off: self.bcast_off() | asleep | self.user_off, held: self.monitor, prio: self.kept(), aprs: self.aprs_slots, scan: self.range_scans(), steps: (0..SLOTS).fold(0, |m, i| m | (self.scans[i].running() as u8) << i), first: watch::aprs_first(), swap: self.swap, both };
        let keyed = self.tx_owns();
        // WATCH-17.5: a chip whose own squelch bit reads open with stock's count running keeps its turn
        self.watcher.rising(rise);
        self.watcher.quiet(empty);
        let out = self.watcher.turn(now, &cfg, sq, heard, keyed);
        self.deferred = out.defer;
        self.live.set_dropped(out.dropped);
        // 2a. The tone hint (TSRCH-12, TSRCH-15): on the chip listening, for the slot the watch holds for audio.
        self.hint_tick(now, listening, &sq, &toned, out.audio);
        // The channel the channel scans need next, for the UI to answer (LiveAll::wants).
        self.live.set_wants(self.chans.wants(&self.scans));
        out
    }

    #[inline(never)]
    fn rx_after(&mut self, now: u32, h: &Heard, out: &watch::Out, path: Option<u8>) -> bool {
        let Heard { listening, both, sampled_tuning, sq, toned, rise, read_mask, probe_mask, open_mask, toned_mask, .. } = *h;
        // SQL-17: a chip on a scanning slot's step or priority look, or on the APRS slot (decision 181: it must
        // catch a packet's carrier within its turn), opens at once; ordinary receive keeps stock's open delay.
        for n in 0..2u8 {
            if let Some((s, _)) = self.tuned[n as usize] {
                let fast = self.scans.get(s as usize).is_some_and(|sc| sc.listening()) || self.aprs_slots & 1 << s != 0 || s == super::mate::MATE_SLOT;
                self.open_delay(n, fast);
            }
        }
        // 5. Audio (WATCH-3): the slot the engine picks, if its tone matches; a latched monitor on the active
        // slot opens it whatever it hears (SQL-2).
        let heard_chip = |s: u8| (0..2u8).find(|&n| self.tuned[n as usize].is_some_and(|(t, _)| t == s));
        // Lodestone M1: with slot roles on the monitor is B's (the tracked slot), and A's voice still comes first.
        let roles = ferrite_core::watch::roles();
        let mon = if roles { 1 } else { self.active };
        let monitor_on = self.monitor & !(self.user_mute | self.user_off) & 1 << mon != 0; // HOME-15: muted or off, not heard
        let audio = if monitor_on && !(roles && out.audio == Some(0)) { Some(mon) } else { out.audio };
        let monitor_active = monitor_on && audio == Some(mon);
        let audio_chip = audio.and_then(heard_chip).filter(|&n| {
            // a set-up changed under it this tick: the captured tone match is the old channel's
            monitor_active || (toned[n as usize] && self.tuned[n as usize].is_none_or(|(s, _)| self.rx_setup & 1 << s == 0))
        });
        for s in 0..SLOTS {
            let b = 1u8 << s;
            self.route.tone(
                s as u8,
                rxroute::tone_reason(
                    audio == Some(s as u8),
                    read_mask & b != 0,
                    monitor_active,
                    probe_mask & b != 0,
                    open_mask & b != 0,
                    toned_mask & b != 0,
                ),
            );
        }
        // APRS-21.1, APRS-16: a priority slot holding its chip for a packet with nothing on the speaker (muted, or
        // another slot's tone) still sends its audio to the decoder (EARO, PA2); the speaker stays off. Not beside a
        // broadcast, whose audio shares the speaker's path.
        // APRS-56.5: and the APRS slot's chip from its first open reading, before the slot opens (the capture starts
        // then too): muted until the watch picked it, the decoder lost a packet's first 40-50 ms of flags.
        let aprs_arming = (0..2u8).find(|&n| {
            (out.both || listening == Some(n)) && self.tuned[n as usize].is_some_and(|(s, _)| self.aprs_slots & 1 << s != 0) && (sq[n as usize] || self.aprs_sq[n as usize].arming())
        });
        let decode_chip = audio_chip.or(out.hold).or(aprs_arming).filter(|_| self.si.mode().is_none() || audio_chip.is_some());
        let digi_rx = (0..2u8).find_map(|n| {
            let (s, freq) = self.tuned[n as usize]?;
            (s == 2 && self.aprs_slots == 1 << 2 && self.kept() & 1 << 2 != 0
                && freq == self.slots[2].rx_freq() && self.si.mode().is_none()
                && !monitor_active && !self.scans[2].running()
                && crate::chan::DIGI_RX_REQUEST.load(core::sync::atomic::Ordering::Acquire))
                .then_some((n, freq))
        });
        let digi_audio = digi_rx.is_some_and(|(n, _)| Some(n) == decode_chip);
        if self.digi_rx != digi_rx {
            self.set_digi_rx(None);
        }
        if !digi_audio {
            crate::chan::DIGI_RX_AUDIO.store(false, core::sync::atomic::Ordering::Release);
        }
        self.tail_chip = decode_chip; // SQL-22
        let mut normal_audio = false;
        for n in 0..2u8 {
            if self.tuned[n as usize].is_some() {
                // TERM-42.1: a bench `bk rxaf` route (its top nibble) in place of the normal one
                #[cfg(feature = "bench-core")]
                let normal = match self.rxaf.map(|b| (b >> 12) as u8) {
                    Some(r @ 1..) => AfOut::Raw(r),
                    _ => AfOut::Normal,
                };
                #[cfg(not(feature = "bench-core"))]
                let normal = AfOut::Normal;
                normal_audio |= Some(n) == decode_chip && matches!(normal, AfOut::Normal);
                let on = Some(n) == decode_chip && !self.tail_mute[n as usize].1; // SQL-22
                self.chip(n).af_out(if on { normal } else { AfOut::Mute });
            }
        }
        self.bcast_audio(now, audio_chip.is_some(), audio.filter(|_| audio_chip.is_some()));
        self.set_digi_rx(digi_rx);
        crate::chan::DIGI_RX_AUDIO.store(digi_audio && normal_audio, core::sync::atomic::Ordering::Release);
        // 6. The snapshot.
        let [a, b] = self.aprs_sq.map(|q| q.counts);
        let add = |x: u16, y: u16| x.saturating_add(y);
        self.live.aprs_sq = ferrite_core::aprssq::Counts { opens: add(a.opens, b.opens), short: add(a.short, b.short), spikes: add(a.spikes, b.spikes), settle: add(a.settle, b.settle) };
        let active_relay = Sel::rx(self.slots[self.active as usize].freq).relay();
        // SQL-12.4: the slots read at all (the active one, the watched ones, any a chip is on): one listened to by
        // no chip keeps no reading, so its meter is emptied rather than frozen at its last level.
        let listened = self.listened_slots();
        let mut hushed = 0;
        for (i, sl) in self.live.slots.iter_mut().enumerate() {
            if listened & 1 << i == 0 {
                (sl.rssi, sl.rssi_raw) = (-121, -121);
            }
            // The level as read, open or closed: a closed slot's meter shows the signal (or the band's noise) under
            // the threshold, dimmed, as an operator expects from a radio's S-meter.
            let open = self.watcher.open(i as u8) || self.monitor & 1 << i != 0;
            sl.squelch_open = open;
            sl.carrier = open && self.carrier & 1 << i != 0; // SQL-13.1
            sl.heard_tone = self.hints[i].heard;
            // DISP-15.10: a carrier without the slot's receive tone wakes the screen the first few times only; a latched
            // monitor (a key) never hushes it.
            let rx = &self.slots[i];
            let watched = self.watcher.open(i as u8);
            let hush = self.hush[i].tick(now, rx.freq, rx.rx_tone, watched, watched && self.toned_slots & 1 << i != 0);
            hushed |= ((hush && self.monitor & 1 << i == 0) as u8) << i;
            sl.relay = out.cancelled && self.watch_set & 1 << i != 0 && Sel::rx(self.slots[i].freq).relay() != active_relay;
        }
        self.live.set_hushed(hushed);
        let slot = self.active;
        let bit = 1 << slot;
        let tuned = (slot, self.slots[slot as usize].rx_freq());
        let receiver = (0..2u8).find(|&n| watch::chip_read(both, listening, n) && self.tuned[n as usize] == Some(tuned));
        let fresh = receiver.is_some() && sampled_tuning == Some(tuned) && read_mask & bit != 0
            && rxroute::word_valid(self.route.into_word(), slot);
        let quiet = fresh && receiver == path && self.carrier & bit == 0 && !self.scans[slot as usize].running()
            && !monitor_on && (self.user_mute | self.user_off) & bit == 0 && out.hold.is_none() && aprs_arming.is_none();
        let facts = ferrite_core::sstv::RouteFacts {
            active: slot, audio, audio_chip, decode_chip, normal: normal_audio, monitor: monitor_active,
            exclusive: self.si.mode().is_some() || self.slots[slot as usize].sq == 0,
            rearm_only: quiet,
            carrier: (fresh && (audio_chip == receiver || quiet)).then_some(self.live.slots[slot as usize].carrier),
        };
        let chip = receiver.unwrap_or(3);
        self.watch_sample = ferrite_core::sstv::qualify_watch_sample(self.watch_sample, self.watch_chip != chip, self.watch_sample_id, facts);
        if self.watch_sample.id() != 0 { self.watch_sample_id = self.watch_sample.id(); }
        self.watch_chip = chip;
        // APRS-21.2: a slot deferring to the APRS slot shows its signal (the watch already gave it its squelch).
        if let Some(p) = out.defer_to {
            let rssi = self.live.slots[p as usize].rssi;
            for (i, sl) in self.live.slots.iter_mut().enumerate() {
                if out.defer & 1 << i != 0 {
                    sl.rssi = rssi;
                }
            }
        }
        // Battery Save: anything open or scanning keeps the receivers awake. So does broadcast FM while a slot other
        // than the broadcast slot needs a BK4829 (BCR-19, decision 413): each BK4829 wake and sleep clicked in the
        // broadcast (every 300 ms once the 10 s hold after a key ran out), as stock avoids by skipping Battery Save in
        // its broadcast modes. With no such slot the BK4829s stay asleep for the whole broadcast: nothing switches.
        let broadcast = self.si.mode().is_some() && self.hf.is_none() && self.bcast_slot.is_some();
        let others = (self.watch_set | 1 << self.active) & !self.bcast_slot.map_or(0, |b| 1 << b) != 0;
        // WATCH-17.5, PWR: a squelch rising keeps the receivers awake too, so a watched slot at Battery Save 2 or 3
        // (a 180 ms window, the active slot's 150 ms turn first) gets to open (the 0.9.5 review)
        self.live.slots.iter().any(|s| s.squelch_open || s.scanning) || broadcast && others || rise.iter().any(|&r| r)
    }

    /// SQL-21 (ferrite#132): an exclusive mode (HF, the satellite screen, crossband, the scope, the counter, tone
    /// search) reads only the slots in `read`, and the receive tick's squelch work below never runs: every other slot
    /// is shown as not read (closed, no carrier, an empty meter) and the APRS slot's squelch goes to the DSP task as
    /// closed, which stops the AFSK capture and lets the core clock down (PWR-26.9). Frozen as the mode found them, C
    /// mid-packet kept the capture at full clock for the whole mode and its carrier made every beacon "busy".
    #[inline(never)]
    pub(super) fn unread(&mut self, read: u8) {
        self.watcher.unread(read);
        self.carrier &= read;
        self.live.unread(read);
        if self.aprs_open_sent && crate::chan::DSP.try_send(ferrite_core::msg::DspCmd::Squelch(false)).is_ok() {
            self.aprs_open_sent = false;
        }
    }

    /// The tone hint's step for the slot on the listening chip (TSRCH-12, TSRCH-15): eligible while the watch
    /// holds it for audio, it has a receive tone, and no scan or latched monitor runs on it (transmit, HF mode and
    /// the exclusive modes never reach the receive tick). The chip's detectors switch to scan, or back.
    fn hint_tick(&mut self, now: u32, listening: Option<u8>, sq: &[bool; 2], toned: &[bool; 2], audio: Option<u8>) {
        for h in &mut self.hints {
            h.age(now);
        }
        let Some(n) = listening else { return };
        let Some((s, _)) = self.tuned[n as usize].filter(|&(s, _)| (s as usize) < SLOTS) else { return };
        let i = s as usize;
        let sl = self.slots[i];
        let eligible = audio == Some(s) && !self.scans[i].running() && self.monitor & 1 << s == 0;
        match self.hints[i].tick(now, sl.freq, sl.rx_tone, sq[n as usize], toned[n as usize], eligible) {
            HintAct::Start => radio_chip::tone_probe(&mut self.chip(n)),
            HintAct::Restore => radio_chip::subtone(&mut self.chip(n), sl.rx_tone, sl.rx_tail),
            HintAct::None => {}
        }
    }
}
