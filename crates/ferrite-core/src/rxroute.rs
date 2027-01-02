//! Atomic RX route publication: one 32-bit word (`spk`, `valid`, `tone`, `noise`) written by the Radio task
//! and read back by its own squelch and SSTV routing.

use crate::freq::Freq10;
use crate::msg::SLOTS;

/// Sentinel stored in the noise byte when no valid software-squelch sample exists (`bk.noise()` is 7-bit, 0..=0x7F).
pub const NOISE_ABSENT: u8 = 0xFF;

/// Who last routed the speaker amplifier (or muted it).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum Why {
    #[default]
    Off = 0,
    Slot(u8),
    Bcast = 4,
    Beep = 5,
    Hf = 6,
    Xb = 7,
    Sat = 8,
    Tx = 10,
}

impl Why {
    #[cfg(test)]
    fn code(self) -> u8 {
        match self {
            Why::Off => 0,
            Why::Slot(s) if (s as usize) < SLOTS => s + 1,
            Why::Slot(_) => 0,
            Why::Bcast => 4,
            Why::Beep => 5,
            Why::Hf => 6,
            Why::Xb => 7,
            Why::Sat => 8,
            Why::Tx => 10,
        }
    }

    fn from_code(c: u8) -> Why {
        match c {
            1..=3 => Why::Slot(c - 1),
            4 => Why::Bcast,
            5 => Why::Beep,
            6 => Why::Hf,
            7 => Why::Xb,
            8 => Why::Sat,
            10 => Why::Tx,
            _ => Why::Off,
        }
    }
}

/// Per-slot tone gate outcome (two bits per slot).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum ToneReason {
    #[default]
    None = 0,
    Wait = 1,
    Search = 2,
}

impl ToneReason {
    fn from_bits(bits: u8) -> ToneReason {
        match bits & 0b11 {
            1 => ToneReason::Wait,
            2 => ToneReason::Search,
            _ => ToneReason::None,
        }
    }
}

/// Pack `(on, why)` into byte 0 of the route word (`pack(false, Why::Off) == 0`; bit 7 always matches `on`).
pub const fn pack(on: bool, why: Why) -> u8 {
    let tag = match why {
        Why::Off => 0,
        Why::Slot(0) => 1,
        Why::Slot(1) => 2,
        Why::Slot(2) => 3,
        Why::Slot(_) => 0,
        Why::Bcast => 4,
        Why::Beep => 5,
        Why::Hf => 6,
        Why::Xb => 7,
        Why::Sat => 8,
        Why::Tx => 10,
    };
    ((on as u8) << 7) | (tag & 0x0F)
}

/// Unpack byte 0 of the route word back into `(on, why)`.
pub fn unpack(byte: u8) -> (bool, Why) {
    ((byte & 0x80) != 0, Why::from_code(byte & 0x0F))
}

/// Pure classifier for per-slot tone state at the final audio decision.
/// "Tone wait" is reported only when the slot was the router's candidate, its chip was read this tick,
/// monitor did not bypass tone, it is not probing a tone, carrier squelch was open, and tone had not matched.
pub const fn tone_reason(
    is_candidate: bool,
    read: bool,
    monitor_active: bool,
    probing: bool,
    open: bool,
    toned: bool,
) -> ToneReason {
    if probing {
        ToneReason::Search
    } else if is_candidate && read && !monitor_active && open && !toned {
        ToneReason::Wait
    } else {
        ToneReason::None
    }
}

/// Radio task's working state for the atomic route word (`ROUTE: AtomicU32`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Publish {
    spk: u8,
    valid: u8,
    tone: u8,
    noise: u8,
}

impl Default for Publish {
    fn default() -> Self {
        Self::new()
    }
}

impl Publish {
    pub const fn new() -> Self {
        Self { spk: 0, valid: 0, tone: 0, noise: NOISE_ABSENT }
    }

    /// Start of a tick or command: clears per-tick validity, tone reasons, and noise while keeping `spk`.
    pub fn begin(&mut self) {
        self.valid = 0;
        self.tone = 0;
        self.noise = NOISE_ABSENT;
    }

    /// Record the speaker router decision.
    pub fn route(&mut self, on: bool, why: Why) {
        self.spk = pack(on, why);
    }

    /// Current raw packed speaker byte (saved before `amp_only(true)`).
    pub const fn spk(&self) -> u8 {
        self.spk
    }

    /// Restore raw packed speaker byte (on `amp_only(false)`).
    pub fn restore_spk(&mut self, saved: u8) {
        self.spk = saved;
    }

    /// Validate `slot`'s sample only when the chip's tuned tuple still matches `slot_freq`.
    pub fn sample(&mut self, slot: u8, tuned: Option<(u8, Freq10)>, slot_freq: Freq10) {
        if (slot as usize) < SLOTS && tuned == Some((slot, slot_freq)) {
            self.valid |= 1 << slot;
        }
    }

    /// Withdraw freshness for `slot` after a frequency change in the same tick/command.
    pub fn withdraw(&mut self, slot: u8) {
        if (slot as usize) < SLOTS {
            self.valid &= !(1 << slot);
            self.tone &= !(0b11 << (slot * 2));
            if self.valid == 0 {
                self.noise = NOISE_ABSENT;
            }
        }
    }

    /// Store per-slot tone state (2 bits per slot).
    pub fn tone(&mut self, slot: u8, reason: ToneReason) {
        if (slot as usize) < SLOTS {
            let shift = slot * 2;
            self.tone = (self.tone & !(0b11 << shift)) | ((reason as u8 & 0b11) << shift);
        }
    }

    /// Publish 7-bit software-squelch noise only when `slot` has a valid sample in this generation.
    /// A single byte suffices because only one listening chip is read per tick (`tick.rs`), so at most
    /// one slot is valid when noise is written; a future two-chip read would need per-slot noise bytes.
    pub fn noise(&mut self, slot: u8, value: u8) {
        if (slot as usize) < SLOTS && (self.valid & (1 << slot)) != 0 && value != NOISE_ABSENT {
            self.noise = value & 0x7F;
        }
    }

    /// Encode all four fields into a single 32-bit word for atomic publication.
    pub const fn into_word(&self) -> u32 {
        (self.spk as u32)
            | ((self.valid as u32) << 8)
            | ((self.tone as u32) << 16)
            | ((self.noise as u32) << 24)
    }

    /// Re-expose `Why::code` cleanly for unit tests without expanding public API surface.
    #[cfg(test)]
    fn why_code(why: Why) -> u8 {
        why.code()
    }
}

/// Extract speaker state `(on, why)` from a published route word.
pub fn word_spk(word: u32) -> (bool, Why) {
    unpack((word & 0xFF) as u8)
}

/// Extract freshness bit for `slot` from a published route word.
pub const fn word_valid(word: u32, slot: u8) -> bool {
    (slot as usize) < SLOTS && (((word >> 8) as u8) & (1 << slot)) != 0
}

/// Extract tone reason for `slot` from a published route word.
pub fn word_tone(word: u32, slot: u8) -> ToneReason {
    if (slot as usize) >= SLOTS {
        return ToneReason::None;
    }
    ToneReason::from_bits(((word >> 16) >> (slot * 2)) as u8)
}

/// Extract software-squelch noise byte for `slot` if and only if valid and present (`!= 0xFF`).
pub const fn word_noise(word: u32, slot: u8) -> Option<u8> {
    if !word_valid(word, slot) {
        return None;
    }
    let n = (word >> 24) as u8;
    if n == NOISE_ABSENT {
        None
    } else {
        Some(n)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::msg::LiveAll;

    const ALL_WHYS: [Why; 10] = [
        Why::Off,
        Why::Slot(0),
        Why::Slot(1),
        Why::Slot(2),
        Why::Bcast,
        Why::Beep,
        Why::Hf,
        Why::Xb,
        Why::Sat,
        Why::Tx,
    ];

    #[test]
    fn liveall_size() {
        let sz = core::mem::size_of::<LiveAll>();
        std::println!("LiveAll size: {sz}");
        // 372 before SCAN-30's second ask and the PA calibration arm (lode-pa-cal): 4 bytes with alignment.
        assert_eq!(sz, 376);
    }

    #[test]
    fn rxroute_valid_only_for_read_tuple() {
        let mut p = Publish::new();
        p.begin();
        // Chip tuned to slot 0 on old frequency F1, slot 0 now moved to F2 (scan step or user tune).
        let f1 = 14_652_000;
        let f2 = 14_655_000;
        p.sample(0, Some((0, f1)), f2);
        assert!(!word_valid(p.into_word(), 0));
        // Wrong slot on chip (slot 1 tuned, sampling slot 0).
        p.sample(0, Some((1, f2)), f2);
        assert!(!word_valid(p.into_word(), 0));
        // Exact match validates slot 0 only.
        p.sample(0, Some((0, f2)), f2);
        let w = p.into_word();
        assert!(word_valid(w, 0));
        assert!(!word_valid(w, 1));
        assert!(!word_valid(w, 2));
    }

    #[test]
    fn rxroute_frequency_write_clears_valid() {
        let mut p = Publish::new();
        p.begin();
        let f = 44_600_000;
        p.sample(1, Some((1, f)), f);
        p.noise(1, 27);
        p.tone(1, ToneReason::Wait);
        assert!(word_valid(p.into_word(), 1));
        // Frequency write in same tick withdraws validity, tone, and noise if no slot remains valid.
        p.withdraw(1);
        let w = p.into_word();
        assert!(!word_valid(w, 1));
        assert_eq!(word_tone(w, 1), ToneReason::None);
        assert_eq!(word_noise(w, 1), None);
    }

    #[test]
    fn rxroute_begin_clears_retained_sample() {
        let mut p = Publish::new();
        let f = 14_500_000;
        p.begin();
        p.sample(0, Some((0, f)), f);
        p.noise(0, 12);
        p.tone(0, ToneReason::Wait);
        p.route(true, Why::Slot(0));
        assert!(word_valid(p.into_word(), 0));
        assert_eq!(word_noise(p.into_word(), 0), Some(12));

        // Next tick doesn't read slot 0 (even at the same F): begin clears retained validity/tone/noise, keeping spk.
        p.begin();
        let w = p.into_word();
        assert!(!word_valid(w, 0));
        assert_eq!(word_tone(w, 0), ToneReason::None);
        assert_eq!(word_noise(w, 0), None);
        assert_eq!(word_spk(w), (true, Why::Slot(0)));
    }

    #[test]
    fn rxroute_exclusive_paths_publish_no_unread_sample() {
        let f0 = 14_652_000;
        let f1 = 44_600_000;
        // Simulate tick N having valid samples, then exclusive early-return ticks (keyed, HF, sat,
        // Battery Save asleep, counter, tone search) only calling begin() + mode route: none of slots 0..3 stay valid.
        for why in [Why::Tx, Why::Hf, Why::Sat, Why::Bcast, Why::Off] {
            let mut p = Publish::new();
            p.begin();
            p.sample(0, Some((0, f0)), f0);
            p.begin();
            p.route(why != Why::Off, why);
            let w = p.into_word();
            for s in 0..3u8 {
                assert!(!word_valid(w, s), "slot {s} leaked validity in {why:?}");
            }
        }
        // Scope validates only when home tuple matches; counter/other slot remains invalid.
        let mut p = Publish::new();
        p.begin();
        p.sample(0, Some((0, 14_500_000)), f0); // centre != slot freq -> not valid
        assert!(!word_valid(p.into_word(), 0));
        p.sample(0, Some((0, f0)), f0);
        assert!(word_valid(p.into_word(), 0));
        assert!(!word_valid(p.into_word(), 1));

        // Crossband validates only the side actually read whose tuple matches.
        p.begin();
        p.sample(1, Some((1, f1)), f1);
        assert!(!word_valid(p.into_word(), 0));
        assert!(word_valid(p.into_word(), 1));
        assert!(!word_valid(p.into_word(), 2));
    }

    #[test]
    fn rxroute_tone_wait_only_on_route_rejection() {
        assert_eq!(tone_reason(true, true, false, false, true, false), ToneReason::Wait);
        assert_eq!(tone_reason(true, true, false, false, true, true), ToneReason::None);
        assert_eq!(tone_reason(true, true, false, false, false, false), ToneReason::None);
        assert_eq!(tone_reason(true, false, false, false, true, false), ToneReason::None);
    }

    #[test]
    fn rxroute_no_tone_wait_for_monitor_bypass() {
        assert_eq!(tone_reason(true, true, true, false, true, false), ToneReason::None);
    }

    #[test]
    fn rxroute_no_tone_wait_for_unselected_candidate() {
        assert_eq!(tone_reason(false, true, false, false, true, false), ToneReason::None);
    }

    #[test]
    fn rxroute_probe_reports_search_not_wait() {
        assert_eq!(tone_reason(true, true, false, true, true, false), ToneReason::Search);
        assert_eq!(tone_reason(false, true, true, true, false, true), ToneReason::Search);
    }

    #[test]
    fn rxroute_speaker_tag_pack_roundtrip() {
        assert_eq!(pack(false, Why::Off), 0);
        for &why in &ALL_WHYS {
            for on in [false, true] {
                let packed = pack(on, why);
                assert_eq!(unpack(packed), (on, why), "roundtrip failed for ({on}, {why:?})");
                assert_eq!(Publish::why_code(why), packed & 0x0F);
            }
        }
        assert_eq!(unpack(pack(true, Why::Slot(99))), (true, Why::Off));
        assert_eq!(unpack(pack(true, Why::Off)), (true, Why::Off));
        assert_ne!(pack(true, Why::Off), pack(false, Why::Off));
    }

    #[test]
    // Models the save/restore tag state machine (`firmware::tune::amp_only`); the firmware
    // `SPEAKER_ON.store` requirement is enforced separately by `tools/lodestone/checks/check.py`.
    fn rxroute_amp_only_sets_beep_then_restores() {
        let mut p = Publish::new();
        let mut speaker_on;

        // Before beep: broadcast is playing.
        p.route(true, Why::Bcast);
        assert_eq!(word_spk(p.into_word()), (true, Why::Bcast));

        // amp_only(true): saves previous spk, sets Beep, sets SPEAKER_ON = true.
        let beep_saved = p.spk();
        p.route(true, Why::Beep);
        speaker_on = true;
        assert!(speaker_on);
        assert_eq!(word_spk(p.into_word()), (true, Why::Beep));

        // amp_only(false): restores saved tag, sets SPEAKER_ON = false.
        speaker_on = false;
        p.restore_spk(beep_saved);
        assert!(!speaker_on);
        assert_eq!(word_spk(p.into_word()), (true, Why::Bcast));

        // A non-amp_only path (e.g., ordinary off) does not overwrite beep_saved or get stuck on Beep.
        let mut p2 = Publish::new();
        p2.route(false, Why::Off);
        assert_eq!(word_spk(p2.into_word()), (false, Why::Off));
    }

    #[test]
    fn rxroute_speaker_amp_stores_sat_and_xb() {
        let mut p = Publish::new();
        p.route(true, Why::Sat);
        assert_eq!(word_spk(p.into_word()), (true, Why::Sat));
        p.route(false, Why::Off);
        assert_eq!(word_spk(p.into_word()), (false, Why::Off));
        p.route(true, Why::Xb);
        assert_eq!(word_spk(p.into_word()), (true, Why::Xb));
        p.route(false, Why::Off);
        assert_eq!(word_spk(p.into_word()), (false, Why::Off));
    }

    #[test]
    fn rxroute_into_word_is_one_store() {
        assert_eq!(pack(false, Why::Off), 0);
        let mut p = Publish::new();
        p.begin();
        p.route(true, Why::Slot(2));
        p.sample(2, Some((2, 14_652_000)), 14_652_000);
        p.tone(1, ToneReason::Search);
        p.tone(2, ToneReason::Wait);
        p.noise(2, 42);
        let w = p.into_word();
        assert_eq!(word_spk(w), (true, Why::Slot(2)));
        assert!(!word_valid(w, 0));
        assert!(!word_valid(w, 1));
        assert!(word_valid(w, 2));
        assert_eq!(word_tone(w, 0), ToneReason::None);
        assert_eq!(word_tone(w, 1), ToneReason::Search);
        assert_eq!(word_tone(w, 2), ToneReason::Wait);
        assert_eq!(word_noise(w, 2), Some(42));
        assert_eq!(word_noise(w, 0), None);
    }

    #[test]
    fn rxroute_pack_does_not_change_on() {
        for &why in &ALL_WHYS {
            assert_ne!(pack(true, why) & 0x80, 0, "on=true lost for {why:?}");
            assert_eq!(pack(false, why) & 0x80, 0, "on=false set for {why:?}");
        }
    }

    #[test]
    fn rxroute_noise_absent_is_ff() {
        let mut p = Publish::new();
        assert_eq!((p.into_word() >> 24) as u8, NOISE_ABSENT);
        p.begin();
        assert_eq!((p.into_word() >> 24) as u8, NOISE_ABSENT);
        let f = 14_652_000;
        p.sample(0, Some((0, f)), f);
        // Not soft: noise stays NOISE_ABSENT (0xFF).
        assert_eq!(word_noise(p.into_word(), 0), None);
        assert_eq!((p.into_word() >> 24) as u8, NOISE_ABSENT);
        // 0 is a valid soft noise sample and not treated as absent sentinel.
        p.noise(0, 0);
        assert_eq!((p.into_word() >> 24) as u8, 0);
        assert_eq!(word_noise(p.into_word(), 0), Some(0));
        // Passed NOISE_ABSENT directly cannot overwrite valid byte with 0xFF.
        p.noise(0, NOISE_ABSENT);
        assert_eq!(word_noise(p.into_word(), 0), Some(0));
    }
}
