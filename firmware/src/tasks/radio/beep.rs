//! Beeps.

use super::*;

/// DEC-7.2: the longest gap (ms) between the chip decoders' turns since the UI last took it (every 10 s,
/// `Device::decoder_gap_ms`), while SAME has a chip.
pub static DECODER_GAP_MS: core::sync::atomic::AtomicU32 = core::sync::atomic::AtomicU32::new(0);

impl Radio {
    /// A wait (`us` µs) inside a sound or a broadcast's start that keeps the decoders reading their chips: in slices
    /// of at most `same_rx::SOUND_READ_MS`, the decoders' turn after each (DEC-7.2). Waiting through a whole sound
    /// overflowed the BK4829's 8-word receive FIFO: a second SAME header under the alert screen's beeps was never
    /// decoded, and DTMF digits were missed. No turn when the last tick gave none (asleep, HF, satellite, crossband,
    /// the scope, the counter, tone search): the chips are another mode's then.
    pub(super) async fn sound_wait(&mut self, us: u64) {
        let end = Instant::now() + embassy_time::Duration::from_micros(us);
        let slice = embassy_time::Duration::from_millis(ferrite_core::same_rx::SOUND_READ_MS as u64);
        loop {
            let now = Instant::now();
            if now >= end {
                break;
            }
            Timer::after((end - now).min(slice)).await;
            if self.decoders_at.is_some() {
                self.decoders_turn(now_ms() as u32, None);
            }
        }
    }

    /// DEC-7.2: the chip decoders' reads (SAME, DTMF), from the tick (`sq`: the squelch it read) and from a wait
    /// inside a sound (None: each chip's slot's carrier from the last tick; no squelch read, the sound has the
    /// audio). The longest gap between turns while SAME has a chip goes to [`DECODER_GAP_MS`], for the readback.
    #[inline(never)] // one copy for the tick and the sound waits
    pub(super) fn decoders_turn(&mut self, now: u32, sq: Option<[bool; 2]>) {
        // SAME alone: DTMF latches one digit and has no FIFO
        if let (true, Some(t)) = (self.same.chip.is_some(), self.decoders_at) {
            DECODER_GAP_MS.fetch_max(now.wrapping_sub(t), core::sync::atomic::Ordering::Relaxed);
        }
        self.decoders_at = Some(now);
        self.same_tick(now);
        let sq = sq.unwrap_or_else(|| self.tuned.map(|t| t.is_some_and(|(s, _)| self.live.slots.get(s as usize).is_some_and(|sl| sl.carrier))));
        self.dtmf_tick(now, &sq);
    }

    /// SND-11: a local beep from a BK4829's tone generator, as stock does it (0x0801EB8C, 0x0801EB4C): the chip
    /// leaves receive for the beep (REG_30 0x0302: no PLL, no PA) and comes back. It takes the chip that disturbs
    /// least: one nobody is hearing, a sleeping one before a listening one; a heard chip only if both are heard.
    /// Never while keyed. The task waits through it (at most `tonegen::BEEP_MAX_MS`).
    pub(super) async fn beep(&mut self, hz: u16, ms: u16) {
        if self.path.keyed().is_some() || hz == 0 {
            return;
        }
        // As stock (V0.27, Oct 12, 2026 trace): key beeps come from the MCU's DAC1 (PA4) into the speaker amp, not
        // a BK4829's tone generator (taking a receiving chip into tone mode and back squawked like a squelch break
        // on the radio). The chips keep receiving; the one passing audio is only muted for the beep (REG_47), and
        // the audio decision unmutes it on the next tick. Stock's order: DAC on, 30 ms, amp on; amp off, 30 ms,
        // DAC off.
        // SND-13: with audio already playing (a slot heard, the broadcast, HF), key and refusal beeps are skipped:
        // muting the chip and switching the amp off cut the audio and sounded rough on the radio (Oct 13, 2026).
        // The alert tone still sounds: the radio audio (chips and SI4732) is muted under it and put back after,
        // the amp left on.
        let playing = SPEAKER_ON.load(core::sync::atomic::Ordering::Relaxed);
        if playing && hz != ferrite_app::ALERT_HZ {
            return;
        }
        for n in 0..2u8 {
            if self.has(n) && self.tuned[n as usize].is_some() {
                self.chip(n).af_out(AfOut::Mute);
            }
        }
        // The SI4732 playing: the broadcast heard, or HF mode on the SI4732 (`hf`).
        let si_playing = playing && self.si.mode().is_some() && self.hf.map_or(self.si_heard, |h| h.si);
        if si_playing {
            let _ = self.si.mute(true, &mut BusyDelay);
        }
        crate::hal::tone::start(hz as u32, self.beep_level);
        self.sound_wait(30_000).await;
        if !playing {
            self.amp_only(true);
        }
        self.sound_wait(ms.min(tonegen::BEEP_MAX_MS) as u64 * 1000).await;
        if !playing {
            self.amp_only(false);
        }
        self.sound_wait(30_000).await;
        crate::hal::tone::stop();
        if si_playing {
            let _ = self.si.mute(false, &mut BusyDelay);
        }
        // The receive tick puts each chip's audio back; HF mode on chip 1 has no tick doing it (`hf`).
        if playing && self.hf.is_some_and(|h| !h.si) {
            self.chip(1).af_out(AfOut::Normal);
        }
        log(b"beep hz ", hz as u32);
    }

    /// APRS-6.1: a message sound, note by note from DAC1 with the amp on throughout (no amp click between notes).
    /// It sounds over received audio as the alert tone does (SND-13): the chips' and the SI4732's audio are muted
    /// under it and come back after. Never while keyed.
    pub(super) async fn chime(&mut self, i: u8, level: u8) {
        let packet = i == tonegen::CHIME_PACKET;
        let Some(notes) = tonegen::CHIMES.get(i as usize).filter(|n| packet || n[0].1 != 0) else { return };
        if self.path.keyed().is_some() {
            return;
        }
        let playing = SPEAKER_ON.load(core::sync::atomic::Ordering::Relaxed);
        for n in 0..2u8 {
            if self.has(n) && self.tuned[n as usize].is_some() {
                self.chip(n).af_out(AfOut::Mute);
            }
        }
        let si_playing = playing && self.si.mode().is_some() && self.hf.map_or(self.si_heard, |h| h.si);
        if si_playing {
            let _ = self.si.mute(true, &mut BusyDelay);
        }
        let level = level.clamp(1, 11); // 0 7 5 6, its own volume
        crate::hal::tone::start(if packet { 1200 } else { notes[0].0.max(1) as u32 }, level);
        self.sound_wait(30_000).await;
        if !playing {
            self.amp_only(true);
        }
        if packet {
            // APRS-6.1: Packet, a fake 1200 Bd burst, the bits 1 ms each
            for _ in 0..tonegen::PACKET_REPEAT {
                for &(hz, bits) in tonegen::PACKET.iter() {
                    crate::hal::tone::start(hz as u32, level);
                    self.sound_wait(bits as u64 * 1000).await;
                }
            }
        }
        for &(hz, ms) in notes.iter().take_while(|n| n.1 != 0) {
            if hz == 0 {
                crate::hal::tone::stop();
            } else {
                crate::hal::tone::start(hz as u32, level);
            }
            self.sound_wait(ms as u64 * 1000).await;
        }
        if !playing {
            self.amp_only(false);
        }
        self.sound_wait(30_000).await;
        crate::hal::tone::stop();
        if si_playing {
            let _ = self.si.mute(false, &mut BusyDelay);
        }
        if playing && self.hf.is_some_and(|h| !h.si) {
            self.chip(1).af_out(AfOut::Normal);
        }
        log(b"chime ", i as u32);
    }

    /// BOOT-18: the boot sound under the boot animation that started at `at` (ms since power-on), step by step from
    /// DAC1 (`tonegen::BOOT_SOUND`), one tone at a time, each step at its time from `at`: if this task gets the
    /// command late (its own start-up runs first) the steps already past are skipped, so the sound stays with the
    /// picture, and none at all once too little is left. The key beep's order: DAC on, 30 ms, amp on; amp off,
    /// 30 ms, DAC off. Here, not in the UI task, because this task owns the amp (its tick switches it every pass).
    /// Nothing over audio already playing, and never while keyed. The task waits through it (at most about 1.5 s,
    /// once, at power-on): commands queue meanwhile.
    pub(super) async fn boot_sound(&mut self, at: u32) {
        let since = || (now_ms() as u32).wrapping_sub(at);
        let end = tonegen::boot_sound_end();
        let playing = SPEAKER_ON.load(core::sync::atomic::Ordering::Relaxed);
        if self.path.keyed().is_some() || playing || since() > end.saturating_sub(100) {
            return;
        }
        for n in 0..2u8 {
            if self.has(n) && self.tuned[n as usize].is_some() {
                self.chip(n).af_out(AfOut::Mute);
            }
        }
        // The DAC on 30 ms before the first note is heard (or at once when late), the amp after it.
        let t0 = Instant::from_millis(at as u64);
        let first = tonegen::BOOT_SOUND_AT - 30;
        Timer::at(t0 + embassy_time::Duration::from_millis(first as u64)).await;
        let Some((mut i, _)) = tonegen::boot_sound_step(since().max(tonegen::BOOT_SOUND_AT)) else { return };
        let (hz, level, _) = tonegen::BOOT_SOUND[i];
        crate::hal::tone::start(hz as u32, level);
        self.sound_wait(30_000).await;
        self.amp_only(true);
        let mut on = (hz, level);
        while let Some((k, until)) = tonegen::boot_sound_step(since()) {
            i = k;
            let (hz, level, _) = tonegen::BOOT_SOUND[i];
            if (hz, level) != on {
                crate::hal::tone::start(hz as u32, level);
                on = (hz, level);
            }
            Timer::at(t0 + embassy_time::Duration::from_millis(until as u64)).await;
        }
        self.amp_only(false);
        self.sound_wait(30_000).await;
        crate::hal::tone::stop();
        log(b"boot sound to step ", i as u32);
    }
}
