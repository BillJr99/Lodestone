//! SSTV (chapter 27a): what the App keeps while the SSTV screen is open, and what it does with the DSP task's
//! news (passed in by the UI task: [`App::sstv_event`]). The pictures themselves live in the SPI flash
//! (`ferrite_core::sstv`, SSTV-4); the App holds a few bytes.

use crate::chan::ChannelStore;
use crate::data::{DataWrite, WatchWrite};
use crate::{App, Screen};
use ferrite_core::msg::RadioCmd;
use ferrite_core::sstv::{self, Event, Header, HEADER_LEN, ROW_LEN, SLOTS, WIDTH};

/// The modes a picture is sent in (SSTV-5.1), their VIS codes in the Send page's order. PD120 (95) last,
/// so the earlier modes keep their places. Its 128 s still has to fit the transmit timeout at Send. This slice
/// receives more modes than it sends, so the Send list is not [`FORCE_MODES`].
pub const SEND_MODES: [u8; 5] = [8, 44, 60, 99, 95];
/// The modes # starts by hand (SSTV-2.5), in order, then Auto (the VIS picks). Append new modes to preserve saved profile numbers.
pub const FORCE_MODES: [u8; 9] = [8, 44, 60, 99, 95, 40, 56, 76, 93];
/// M4: the capture profile's names (0 4 1), Auto first, then [`FORCE_MODES`] in order.
pub const PROFILE_NAMES: ferrite_core::strtab::List =
    ferrite_core::strtab::List("Auto\x00Robot 36\x00Martin M1\x00Scottie S1\x00PD90\x00PD120\x00Martin M2\x00Scottie S2\x00Scottie DX\x00PD50\x00");

/// M4: a capture profile's VIS, or None for Auto (and for an out-of-range stored value).
pub fn profile_vis(profile: u8) -> Option<u8> {
    FORCE_MODES.get(profile.checked_sub(1)? as usize).copied()
}

/// Whether a queued `SstvForce` may be applied now (H1): the decoder slot is claimed for SSTV, and the lease the
/// DSP task holds is that generation's own lease, Manual (the SSTV screen) or Watch (the background watch, which
/// is the only sender that needs the forced profile while no screen is open). Still `Claim::Sstv` only.
pub fn force_lease_ok(claim: ferrite_core::decoders::Claim, lease: sstv::Lease, generation: u8) -> bool {
    claim == ferrite_core::decoders::Claim::Sstv
        && lease.generation == generation
        && matches!(lease.owner, sstv::Owner::Manual | sstv::Owner::Watch)
}
/// [`SstvState::forced`]'s flag: # has been pressed since the screen opened (one bit, not a field: the App's RAM).
/// This byte is never persisted: the only SSTV value a record keeps is the capture profile
/// (`Settings::sstv_profile`), whose numbers are append-only, so an older record still names the same
/// mode ([`profile_vis`]). [`App::sstv_enter`] drops every pick bit on entry.
pub const PICKED: u8 = 0x80;
/// The mode picked, in the low nibble: an index into [`FORCE_MODES`] plus one, 0 Auto. Nine modes take four bits;
/// the nibble's top bit is free because [`PICKED`] sits at bit 7.
const MODE_INDEX: u8 = 0x0F;
const WATCH_CLAIMED: u8 = 1 << 4;
const WATCH_LAST_SPARE: u8 = 1 << 5;
const WATCH_WRITES: u8 = 1 << 6;
const WATCH_FLAGS: u8 = WATCH_CLAIMED | WATCH_LAST_SPARE | WATCH_WRITES;
/// What ◀▶ show after the slots: the test card.
pub const VIEW_CARD: u8 = SLOTS;

/// A picture being received.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct Rx {
    pub vis: u8,
    pub slot: u8,
    /// Lines in so far.
    pub lines: u16,
    pub at_ms: u32,
}

/// A picture being sent.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Tx {
    pub vis: u8,
    pub src: u8,
    pub at_ms: u32,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct SstvState {
    /// The screen is open: the DSP task's slot is SSTV's (SSTV-1).
    pub open: bool,
    /// For the UI task to pass to the DSP task: a mode started by hand (its VIS), or 0: stop.
    pub force: Option<u8>,
    /// SSTV-2.5: the mode # picked (an index into [`FORCE_MODES`] plus one; 0 Auto), until its picture ends; with
    /// [`PICKED`] once # has been pressed since the screen opened (the screen's last line says the mode, "Mode: Auto"
    /// too). Read through [`SstvState::forced_vis`] and [`SstvState::picked`].
    /// The three spare middle bits track watch ownership and storage handoff.
    forced: u8,
    pub rx: Option<Rx>,
    /// The picture shown: a slot, or [`VIEW_CARD`].
    pub view: u8,
    /// Moves on when a picture is saved or ends: the screen draws again.
    pub ver: u16,
    /// Just opened: the UI task reads the slots (the newest picture shown, the next slot erased).
    pub prep: bool,
    /// For the UI task: a picture to send (taken when it keys).
    pub send: Option<sstv::Send>,
    pub tx: Option<Tx>,
    /// The frame being sent (from the DSP task).
    pub frame: u16,
    /// BACK while sending: the UI task tells the DSP task.
    pub stop: bool,
    /// SSTV-2.6: the slot whose squelch a picture holds open (its monitor latched for it), plus one; 0 none.
    pub held: u8,
    /// SSTV-3.2: the picture that just ended (its slot and lines), for the screen until its header says so: the
    /// header's lines are written through the store's queue after its last rows. Slot 0 when none (slot 0 is a
    /// picture to send, never received into).
    pub ended: (u8, u16),
    /// The slot and its effective TX frequency (10 Hz) at confirmation, kept here and not in [`sstv::Send`]
    /// (which the tasks copy): keying rechecks both and cancels on any change, so a queued send can never
    /// take another slot or frequency.
    pub at: (u8, u32),
}

impl SstvState {
    pub fn watch_claimed(&self) -> bool { self.forced & WATCH_CLAIMED != 0 }
    pub fn set_watch_claimed(&mut self, claimed: bool) {
        if claimed { self.forced |= WATCH_CLAIMED; } else { self.forced &= !WATCH_CLAIMED; }
    }
    /// SSTV-2.5: the mode # picked (its VIS), or None: Auto.
    pub fn forced_vis(&self) -> Option<u8> {
        match self.forced & MODE_INDEX {
            0 => None,
            k => FORCE_MODES.get(k as usize - 1).copied(),
        }
    }

    /// SSTV-2.5: # has been pressed since the screen opened.
    pub fn picked(&self) -> bool {
        self.forced & PICKED != 0
    }
}

/// Every slot's header, read from the flash (an empty slot, or no flash: None).
pub fn headers(st: &impl ChannelStore) -> [Option<Header>; SLOTS as usize] {
    let mut out = [None; SLOTS as usize];
    for (s, h) in out.iter_mut().enumerate() {
        let mut b = [0xFFu8; HEADER_LEN];
        if st.data().data_read(sstv::slot_addr(s as u8), &mut b) {
            *h = Header::decode(&b);
        }
    }
    out
}

/// What ◀▶ step through: the received pictures newest first, then the two to send, then the test card.
pub fn views(hs: &[Option<Header>; SLOTS as usize], out: &mut [u8; SLOTS as usize + 1]) -> usize {
    let mut rx: [(u32, u8); 4] = [(0, 0); 4];
    let mut n = 0;
    for s in sstv::FIRST_RX..SLOTS {
        if let Some(h) = hs[s as usize] {
            rx[n] = (h.seq, s);
            n += 1;
        }
    }
    rx[..n].sort_unstable_by_key(|a| core::cmp::Reverse(a.0));
    let mut k = 0;
    for &(_, s) in &rx[..n] {
        out[k] = s;
        k += 1;
    }
    for s in 0..sstv::FIRST_RX {
        out[k] = s;
        k += 1;
    }
    out[k] = VIEW_CARD;
    k + 1
}

/// SSTV-2.4 (HOME-9: one line, nothing cut): a received picture's toast as it ends: whether it's whole, then its
/// mode ("Signal lost" / "Robot 36").
pub fn end_toast(vis: u8, whole: bool) -> (&'static [u8], &'static [u8]) {
    (if whole { b"Picture saved" } else { b"Signal lost" }, sstv::mode_name(vis).as_bytes())
}

/// SSTV-5 (HOME-9): a picture's toast as it's sent or stopped, then its mode ("SSTV sent" / "Martin M1").
pub fn sent_toast(vis: u8, whole: bool) -> (&'static [u8], &'static [u8]) {
    (if whole { b"SSTV sent" } else { b"SSTV stopped" }, sstv::mode_name(vis).as_bytes())
}

/// SSTV-5.1 (HOME-9): the body of "Too long" (to send): the picture's seconds and the transmit timeout's.
pub fn too_long_body(secs: u32, limit: u32) -> ferrite_ui::text::Buf<28> {
    let mut b = ferrite_ui::text::Buf::<28>::new();
    let _ = ufmt::uwrite!(b, "{} s, timeout {} s", secs, limit);
    b
}

/// The seconds a mode's transmission takes, its VIS included.
pub fn mode_secs(vis: u8) -> u32 {
    ferrite_core::usstv::Mode::by_vis(vis).map_or(0, |m| (m.image_us() + ferrite_core::usstv::mode::VIS_US).div_ceil(1_000_000))
}

impl App {
    /// SSTV-1: the screen opened (its open in `nav`): the slot to the SSTV decoder (the UI task's poll), the
    /// watch paused, the test card shown until [`App::sstv_prepare`] has read the slots.
    pub fn sstv_enter(&mut self) {
        if self.sstv.open {
            return;
        }
        self.sstv.open = true;
        self.sstv.forced &= WATCH_FLAGS;
        self.sstv.force = None;
        // M4: the capture profile seeds the mode waited for (# steps on from there, as before).
        if let Some(vis) = self.sstv_profile_vis() {
            if let Some(k) = FORCE_MODES.iter().position(|&m| m == vis) {
                self.sstv.forced |= PICKED | (k as u8 + 1);
                self.sstv.force = Some(vis);
            }
        }
        self.sstv.view = VIEW_CARD;
        self.sstv.prep = true;
        self.sstv.ver = self.sstv.ver.wrapping_add(1);
        self.out.push(RadioCmd::Watch(self.watch_mask()));
        // SSTV-1: a scan moving the slot would cut a picture: stopped where it is
        for s in 0..crate::SLOTS as u8 {
            if self.scan_mask & 1 << s != 0 {
                self.out.push(RadioCmd::Scan { slot: s, on: false });
                self.scan_mask &= !(1 << s);
            }
        }
    }

    /// After [`App::sstv_enter`], with the store (the UI task's next turn): the newest picture received shown, and
    /// the next picture's slot erased if it holds an old one.
    pub fn sstv_prepare(&mut self, st: &impl ChannelStore) {
        if self.sstv.watch_claimed() || self.sstv.forced & WATCH_WRITES != 0 && st.data().busy() || !core::mem::take(&mut self.sstv.prep) {
            return;
        }
        self.sstv.forced &= !WATCH_WRITES;
        let hs = headers(st);
        let mut v = [0u8; SLOTS as usize + 1];
        views(&hs, &mut v);
        if v[0] >= sstv::FIRST_RX && v[0] < SLOTS {
            self.sstv.view = v[0];
            self.sstv.ver = self.sstv.ver.wrapping_add(1);
        }
        Self::sstv_ready(st, &hs);
    }

    /// Both at once (the tests).
    pub fn sstv_open(&mut self, st: &impl ChannelStore) {
        self.sstv_enter();
        self.sstv_prepare(st);
    }

    /// SSTV-1: the screen that showed the picture is gone (BACK, or something took its place), so the
    /// firmware's poll ends the receive. A screen opened over the SSTV screen (the emergency prompt) counts.
    /// The radio's poll calls it; a host library has no poll, so it is allowed there.
    #[cfg_attr(not(test), allow(dead_code))]
    pub(crate) fn sstv_screen_gone(&self) -> bool {
        self.sstv.open && !matches!(self.screen, Screen::Sstv(_))
    }

    /// The screen closed: the decoders back, the watch as it was. A picture still coming in ends there, marked
    /// incomplete (SSTV-2.4), so its slot doesn't read as receiving for ever.
    pub fn sstv_close(&mut self, st: &impl ChannelStore) {
        if !self.sstv.open {
            return;
        }
        if self.sstv.watch_claimed() {
            self.sstv_hunt_end(st, false);
        } else if self.sstv.rx.is_some() {
            self.sstv_event(Event::End(false), &[0; WIDTH], st);
        }
        self.sstv.open = false;
        self.sstv.force = None;
        self.sstv.prep = false;
        self.sstv.rx = None;
        self.sstv_release();
        self.out.push(RadioCmd::Watch(self.watch_mask()));
    }

    /// SSTV-4.1: the slot the next picture goes into erased now unless it is (about 2 s: done long before a picture
    /// comes, as the screen opens and as each picture ends). Erased means all of it: a slot with no picture in it can
    /// still hold old bytes (the range was free before decision 403, and a radio's flash had something there).
    fn sstv_ready(st: &impl ChannelStore, hs: &[Option<Header>; SLOTS as usize]) {
        let (slot, _) = sstv::next_rx(hs);
        if hs[slot as usize].is_some() || !Self::sstv_blank(st, slot) {
            st.data().picture_erase(slot);
        }
    }

    /// The slot holds nothing but 0xFF (its CRC; no flash here counts as blank).
    fn sstv_blank(st: &impl ChannelStore, slot: u8) -> bool {
        st.data().data_crc(sstv::slot_addr(slot), sstv::SLOT_LEN).is_none_or(|c| c == sstv::ERASED_CRC)
    }

    /// SSTV-2.6: the squelch a picture held open, closed again.
    fn sstv_release(&mut self) {
        if self.sstv.held != 0 {
            let slot = self.sstv.held - 1;
            self.sstv.held = 0;
            if self.monitor & 1 << slot == 0 {
                self.out.push(RadioCmd::Monitor { slot, on: false });
            }
        }
    }

    /// M4: the capture profile's mode (0 4 1), or None: Auto.
    pub fn sstv_profile_vis(&self) -> Option<u8> {
        if cfg!(all(feature = "bringup", target_os = "none")) { None } else { profile_vis(self.set.sstv_profile) }
    }

    /// # (SSTV-2.5): the next mode by hand, then Auto; the decoder waits for that mode's next sync.
    pub fn sstv_force_next(&mut self) {
        let k = ((self.sstv.forced & MODE_INDEX) + 1) % (FORCE_MODES.len() as u8 + 1);
        self.sstv.forced = (self.sstv.forced & WATCH_FLAGS) | PICKED | k;
        self.sstv.force = Some(self.sstv.forced_vis().unwrap_or(0));
    }

    /// The DSP task's news (the UI task passes it on, a row with each [`Event::Line`]).
    pub fn sstv_event(&mut self, ev: Event, row: &[u16; WIDTH], st: &impl ChannelStore) {
        match ev {
            Event::Start(vis) => {
                let hs = headers(st);
                let (slot, seq) = sstv::next_rx(&hs);
                if !Self::sstv_blank(st, slot) {
                    // not ready (it should have been, SSTV-4.1): erased now, the first rows may be lost meanwhile
                    st.data().picture_erase(slot);
                }
                let freq = self.tuned_freq(self.active);
                let h = Header::receiving(vis, self.sat_now().unwrap_or(0), freq, seq);
                let mut bytes = [0xFFu8; ferrite_core::link::data::PROGRAM_MAX];
                bytes.copy_from_slice(&h.encode()[..ferrite_core::link::data::PROGRAM_MAX]);
                st.data().picture_write(DataWrite::Program { addr: sstv::slot_addr(slot), len: HEADER_LEN as u8, bytes });
                self.sstv.rx = Some(Rx { vis, slot, lines: 0, at_ms: self.now });
                self.sstv.ended = (0, 0);
                // SSTV-2.6: a squelch closing for a moment would cut the picture: held open until it ends (not a
                // monitor the user latched, which stays theirs)
                let a = self.active;
                if self.sstv.held == 0 && self.monitor & 1 << a == 0 {
                    self.out.push(RadioCmd::Monitor { slot: a, on: true });
                    self.sstv.held = a + 1;
                }
                // SSTV-2.5: the mode # picked stays shown while its picture waits and comes in; a header heard
                // instead (another mode) is the decoder's own
                if self.sstv.forced_vis().is_some_and(|f| f != vis) {
                    self.sstv.forced &= !MODE_INDEX;
                }
                self.sstv.view = slot;
                self.sstv.ver = self.sstv.ver.wrapping_add(1);
            }
            Event::Line(y, _) => {
                let Some(rx) = self.sstv.rx.as_mut() else { return };
                if y as usize >= sstv::LINES {
                    return;
                }
                write_row(st, rx.slot, y, row);
                rx.lines = rx.lines.max(y + 1);
            }
            Event::End(whole) => {
                self.sstv_release();
                let Some(rx) = self.sstv.rx.take() else { return };
                // SSTV-2.5: the decoder is back on Auto (the VIS) once the mode # picked ends; a picture # itself
                // ended (the next mode picked) leaves the new pick
                if self.sstv.forced_vis() == Some(rx.vis) {
                    self.sstv.forced &= !MODE_INDEX;
                }
                if rx.lines == 0 {
                    // SSTV-2.5: a mode # picked that never found its sync (# again, or the screen closed): no
                    // picture, no toast; its slot erased again so the older pictures stay
                    st.data().picture_erase(rx.slot);
                    // the newest picture received shown again (the erase is queued: that slot's header may still read)
                    let mut v = [0u8; SLOTS as usize + 1];
                    let n = views(&headers(st), &mut v);
                    self.sstv.view = v[..n].iter().copied().find(|&s| (sstv::FIRST_RX..SLOTS).contains(&s) && s != rx.slot).unwrap_or(VIEW_CARD);
                    self.sstv.ver = self.sstv.ver.wrapping_add(1);
                    return;
                }
                self.sstv.ended = (rx.slot, rx.lines);
                // SSTV-4.4: the flags and lines programmed over the header written at the start
                st.data().picture_write(header_finish(rx.slot, rx.lines, whole));
                self.sstv.ver = self.sstv.ver.wrapping_add(1);
                let (head, body) = end_toast(rx.vis, whole);
                self.show_toast(head, body, false);
                // the picture just written counts now: the slot after it gets ready
                let mut hs = headers(st);
                if hs[rx.slot as usize].is_none() {
                    hs[rx.slot as usize] = Some(Header::receiving(rx.vis, 0, 0, u32::MAX));
                }
                Self::sstv_ready(st, &hs);
            }
        }
    }

    /// SSTV-5: send the picture shown in mode `vis` on the active slot: refused (a toast) when it's longer than the
    /// transmit timeout (SSTV-5.1). The UI task keys and plays it.
    pub fn sstv_send(&mut self, vis: u8, src: u8) {
        // The ARISS profile owns C for packet listening: no picture leaves from its slot.
        if self.active() == crate::aprs::APRS_SLOT && self.ariss_active() {
            return self.toast_rr(txtr!("Not sent"), txtr!("ARISS listening on C"), false);
        }
        let secs = mode_secs(vis);
        let limit = self.set.tx_timeout_s();
        if secs > limit {
            return self.show_toast(crate::text::load(txt!("Too long")).as_bytes(), too_long_body(secs, limit).as_bytes(), false);
        }
        let mut call = [0u8; 10];
        let c = self.set.callsign.as_bytes();
        call[..c.len().min(10)].copy_from_slice(&c[..c.len().min(10)]);
        let slot = self.active();
        let freq = crate::screens::transmit::tx_freq(self, slot);
        self.sstv.send = Some(sstv::Send { vis, src, call, amp: ferrite_core::audio::AFSK_AMP });
        self.sstv.at = (slot, freq);
        self.sstv.stop = false;
        self.sstv.frame = 0;
    }

    /// The UI task keyed and handed the picture over.
    pub fn sstv_sending(&mut self, s: &sstv::Send) {
        self.sstv.tx = Some(Tx { vis: s.vis, src: s.src, at_ms: self.now });
    }

    /// The picture's end (whole, or stopped, or refused).
    pub fn sstv_sent(&mut self, whole: bool) {
        let Some(t) = self.sstv.tx.take() else { return };
        let (head, body) = sent_toast(t.vis, whole);
        self.show_toast(head, body, false);
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Phase { Idle, Pending, Hunting, Picture, Between }

pub struct Hunt {
    pub phase: Phase,
    at: u32,
    pub sample: u8,
    epoch: u8,
    quiet: u8,
    needs_quiet: bool,
    ready_slot: u8,
    ready_epoch: u8,
}

impl Default for Hunt {
    fn default() -> Self { Self::new() }
}

impl Hunt {
    pub const fn new() -> Self {
        Self { phase: Phase::Idle, at: 0, sample: 0, epoch: 0, quiet: 0, needs_quiet: false, ready_slot: 3, ready_epoch: 0 }
    }
    pub fn release(&mut self) {
        self.phase = Phase::Idle;
        self.needs_quiet = true;
        self.quiet = 0;
    }
    fn quiet_on(&mut self, sample: sstv::WatchSample) {
        self.needs_quiet = false;
        self.ready_slot = sample.adc_slot();
        self.ready_epoch = sample.epoch().wrapping_add(u8::from(sample.slot() == 3));
    }
    pub fn remaining(&self, now: u32) -> Option<u32> {
        let limit: u32 = match self.phase { Phase::Idle => return None, Phase::Picture => 8_000, _ => 12_000 };
        Some(limit.saturating_sub(now.wrapping_sub(self.at)))
    }
    pub fn observe(&mut self, s: sstv::WatchSample, hard: bool, soft: bool, now: u32) {
        let changed = self.epoch != s.epoch();
        let fresh = self.sample != s.id() && s.carrier().is_some();
        if fresh { self.sample = s.id(); }
        self.epoch = s.epoch();
        if s.slot() >= 3 && s.adc_slot() < 3 && s.carrier() == Some(false) && !hard && !soft {
            if self.phase != Phase::Idle { self.release(); }
            if fresh { self.quiet_on(s); }
            return;
        }
        if hard || s.slot() >= 3 || soft && self.phase != Phase::Picture || self.remaining(now) == Some(0)
            || changed && self.phase != Phase::Idle {
            if self.phase != Phase::Idle || self.ready_slot < 3 { self.release(); }
            return;
        }
        if !fresh { return; }
        if s.carrier() == Some(false) {
            self.quiet = self.quiet.saturating_add(1);
            if self.phase != Phase::Idle && self.quiet >= 2 {
                self.release();
                // This very observation completed the quiet interval.
            }
            if self.phase == Phase::Idle { self.quiet_on(s); }
        } else {
            self.quiet = 0;
            let same_route = self.ready_slot == 3 || (self.ready_slot, self.ready_epoch) == (s.slot(), s.epoch());
            if self.phase == Phase::Idle && !self.needs_quiet && same_route {
                self.phase = Phase::Pending;
                self.at = now;
            }
        }
    }
    /// The route and deadline still admit a VIS after the store checked its slots.
    pub fn admits_start(&self, sample: sstv::WatchSample, now: u32) -> bool {
        matches!(self.phase, Phase::Hunting | Phase::Between) && sample.slot() < 3
            && sample.epoch() == self.epoch && self.remaining(now) != Some(0)
    }
    pub fn applied(&mut self, now: u32) {
        if self.phase == Phase::Pending && self.remaining(now) != Some(0) {
            self.phase = Phase::Hunting;
            self.at = now;
        }
    }
    pub fn progress(&mut self, phase: Phase, now: u32) {
        self.phase = phase;
        self.at = now;
    }
}

/// A failed read cannot establish that a slot is blank or rank it by age.
fn watch_headers(st: &impl ChannelStore) -> Option<[Option<Header>; SLOTS as usize]> {
    let mut hs = [None; SLOTS as usize];
    let mut bytes = [0; HEADER_LEN];
    for slot in sstv::FIRST_RX..SLOTS {
        if !st.data().data_read(sstv::slot_addr(slot), &mut bytes) { return None; }
        hs[slot as usize] = Header::decode(&bytes);
    }
    Some(hs)
}

fn spare(st: &impl ChannelStore, hs: &[Option<Header>; SLOTS as usize], except: u8) -> (Option<u8>, Option<u8>) {
    let mut first_blank = None;
    let mut oldest = None;
    let mut may_evict = true;
    for slot in (sstv::FIRST_RX..SLOTS).filter(|&s| s != except) {
        if let Some(header) = hs[slot as usize] {
            let candidate = (header.seq, slot);
            if oldest.is_none_or(|previous| candidate < previous) { oldest = Some(candidate); }
        } else {
            match st.data().data_crc(sstv::slot_addr(slot), sstv::SLOT_LEN) {
                Some(sstv::ERASED_CRC) if first_blank.is_none() => first_blank = Some(slot),
                Some(sstv::ERASED_CRC) | None => may_evict = false,
                Some(_) => {}
            }
        }
    }
    (first_blank, oldest.filter(|_| may_evict).map(|(_, slot)| slot))
}

impl App {
    pub fn sstv_watch_gates(&self, live: &ferrite_core::msg::LiveAll) -> (bool, bool) {
        use crate::screens::activity::Mode;
        let active = self.active() as usize;
        let sl = &live.slots[active];
        let hard = !self.set.sstv_watch || self.sstv.open || self.tx_busy() || live.tx.keyed || self.low_power()
            || self.scan_mask & (1 << active) != 0 || sl.scanning || sl.held
            || self.auto_tx_paused() || self.radio.mode != Mode::Off;
        let afsk = (self.aprs_on() || self.kiss_on() || self.aprs_flag_decode())
            && live.slots.iter().enumerate().any(|(s,v)| (self.aprs_slot(s as u8) || self.aprs_flag_decode() && s == self.active() as usize) && v.squelch_open);
        (hard, afsk)
    }

    pub fn sstv_watch_enable(&self, st: &impl ChannelStore) {
        if !st.data().busy() && st.data().layout_found() == 0 {
            let Some(hs) = watch_headers(st) else { return };
            if let (None, Some(oldest)) = spare(st, &hs, 0) { st.data().picture_erase(oldest); }
        }
    }
    pub fn sstv_watch_start(&mut self, st: &impl ChannelStore, vis: u8, freq: u32) -> bool {
        self.sstv_watch_start_with(st, vis, freq, |header| st.data().picture_watch(header))
    }

    /// Verify the spare first. The caller can fence its lease and enqueue the
    /// header atomically without masking interrupts during the full-slot CRC.
    pub fn sstv_watch_start_with(&mut self, st: &impl ChannelStore, vis: u8, freq: u32, submit: impl FnOnce(WatchWrite) -> bool) -> bool {
        if st.data().busy() || st.data().layout_found() != 0 || self.sstv.rx.is_some() { return false; }
        let Some(hs) = watch_headers(st) else { return false };
        let (slot, oldest) = spare(st, &hs, 0);
        let Some(slot) = slot else { return false };
        let h = Header::receiving(vis, self.sat_now().unwrap_or(0), freq, sstv::next_rx(&hs).1);
        if !submit(WatchWrite::Header(DataWrite::Program { addr: sstv::slot_addr(slot), bytes: h.encode(), len: HEADER_LEN as u8 })) {
            return false;
        }
        self.sstv.forced |= WATCH_WRITES;
        if oldest.is_some() { self.sstv.forced |= WATCH_LAST_SPARE; } else { self.sstv.forced &= !WATCH_LAST_SPARE; }
        self.sstv.rx = Some(Rx { slot, vis, lines: 0, at_ms: self.now });
        true
    }
    pub fn sstv_watch_line(&mut self, st: &impl ChannelStore, y: u16, row: &[u16; WIDTH]) -> bool {
        let Some(rx) = self.sstv.rx.as_mut() else { return false };
        if y != rx.lines || usize::from(y) >= sstv::LINES { return false; }
        if !write_row(st, rx.slot, y, row) { return false; }
        rx.lines += 1;
        true
    }
    pub fn sstv_hunt_end(&mut self, st: &impl ChannelStore, whole: bool) {
        let last = self.sstv.forced & WATCH_LAST_SPARE != 0;
        self.sstv.forced &= !WATCH_LAST_SPARE;
        let Some(rx) = self.sstv.rx.take() else { return };
        if rx.lines == 0 { return; }
        let complete = whole && ferrite_core::usstv::Mode::by_vis(rx.vis).is_some_and(|m| m.lines == rx.lines);
        // The header being finished may not be visible yet. Re-read the other
        // slots at End so link writes since Start cannot leave an obsolete victim.
        let oldest = if complete && last {
            watch_headers(st).and_then(|hs| {
                match spare(st, &hs, rx.slot) { (None, oldest) => oldest, _ => None }
            })
        } else { None };
        let room = oldest.is_none() || st.data().picture_room() >= 2;
        let complete = complete && room;
        let finish = WatchWrite::Finish { slot: rx.slot, vis: rx.vis, lines: rx.lines, whole: complete };
        if st.data().picture_watch(finish) {
            if let Some(slot) = oldest.filter(|_| complete) { st.data().picture_watch(WatchWrite::Erase(slot)); }
            self.sstv_watch_feedback(st);
        } else {
            let (head, body) = end_toast(rx.vis, false);
            self.show_toast(head, body, false);
        }
    }

    pub fn sstv_watch_feedback(&mut self, st: &impl ChannelStore) {
        if let Some((vis, whole)) = st.data().picture_watch_result() {
            let (head, body) = end_toast(vis, whole);
            self.show_toast(head, body, false);
        }
    }
}

#[inline(never)]
fn write_row(st: &impl ChannelStore, slot: u8, y: u16, row: &[u16; WIDTH]) -> bool {
    let mut b = [0u8; ROW_LEN];
    for (pair, pixel) in b.as_chunks_mut::<2>().0.iter_mut().zip(row) { *pair = pixel.to_le_bytes(); }
    st.data().picture_row(sstv::row_addr(slot, y), &b)
}

fn header_finish(slot: u8, lines: u16, whole: bool) -> DataWrite {
    let [lo, hi] = lines.to_le_bytes();
    let [wlo, whi] = (WIDTH as u16).to_le_bytes();
    let mut bytes = [0xFFu8; ferrite_core::link::data::PROGRAM_MAX];
    bytes[..5].copy_from_slice(&[if whole { 0xFE } else { 0xFF }, wlo, whi, lo, hi]);
    DataWrite::Program { addr: sstv::slot_addr(slot) + 7, len: 5, bytes }
}

/// A queued command may still be waiting in the DSP's input queue. Only a
/// matching acknowledgment grants access, even when the next route is identical.
pub struct Ownership {
    desired: sstv::Lease,
    sent: sstv::Lease,
}
impl Default for Ownership { fn default() -> Self { Self::new() } }
impl Ownership {
    pub const fn new() -> Self {
        let off = sstv::Lease { owner: sstv::Owner::Off, generation: 0 };
        Self { desired: off, sent: off }
    }
    pub fn want(&mut self, owner: sstv::Owner) {
        if owner != self.desired.owner {
            self.desired = sstv::Lease { owner, generation: self.desired.generation.wrapping_add(1) };
        }
    }
    /// A different owner gets a fresh decoder only after the old stop completes.
    pub fn transition(&mut self, owner: sstv::Owner, applied: sstv::Lease) {
        if owner == sstv::Owner::Off || self.desired.owner != sstv::Owner::Off && self.desired.owner != owner {
            self.want(sstv::Owner::Off);
        } else if self.desired.owner != sstv::Owner::Off || self.settled(applied) {
            self.want(owner);
        }
    }
    pub fn synchronize(&mut self, applied: sstv::Lease, send: impl FnOnce(sstv::Lease) -> bool) {
        if applied.generation == self.sent.generation && self.desired != self.sent && send(self.desired) {
            self.sent = self.desired;
        }
    }
    pub fn granted(&self, applied: sstv::Lease) -> bool {
        applied.owner != sstv::Owner::Off && self.desired == applied && self.sent == applied
    }
    pub fn rejected(&self, applied: sstv::Lease) -> bool {
        self.desired.owner == sstv::Owner::Watch && self.desired == self.sent
            && applied.generation == self.sent.generation && applied.owner != self.sent.owner
    }
    pub fn settled(&self, applied: sstv::Lease) -> bool {
        self.desired == self.sent && self.sent == applied
    }
}

#[cfg(test)]
mod force_lease_tests {
    use super::force_lease_ok;
    use ferrite_core::decoders::Claim;
    use ferrite_core::sstv::{Lease, Owner};

    fn lease(owner: Owner, generation: u8) -> Lease {
        Lease { owner, generation }
    }

    #[test]
    fn watch_with_matching_generation_is_accepted() {
        assert!(force_lease_ok(Claim::Sstv, lease(Owner::Watch, 7), 7));
    }

    #[test]
    fn watch_with_wrong_generation_is_refused() {
        assert!(!force_lease_ok(Claim::Sstv, lease(Owner::Watch, 7), 8));
    }

    #[test]
    fn manual_with_matching_generation_is_still_accepted() {
        assert!(force_lease_ok(Claim::Sstv, lease(Owner::Manual, 3), 3));
        assert!(!force_lease_ok(Claim::Sstv, lease(Owner::Manual, 3), 4));
    }

    #[test]
    fn a_claim_other_than_sstv_is_refused() {
        assert!(!force_lease_ok(Claim::None, lease(Owner::Watch, 7), 7));
        assert!(!force_lease_ok(Claim::None, lease(Owner::Manual, 7), 7));
        assert!(!force_lease_ok(Claim::Sstv, lease(Owner::Off, 7), 7));
    }
}
