//! Host simulation of a half-duplex voice bridge. Nothing here runs on a radio, and there is no firmware caller.
//! Frames are opaque bytes that some other step already encoded. This is not a codec layout.

/// Bytes stored for one frame. A longer slice is refused. Not a codec frame size.
pub const FRAME: usize = 8;

/// Slots in the ring. One more push drops the oldest frame.
const CAP: usize = 4;

/// Half-duplex direction, or a latched fault. `PhoneToRadio` is the only keyed state.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum State {
    /// Neither direction is active.
    Idle,
    /// Frames move from the radio side toward the phone. Unkeyed.
    RadioToPhone,
    /// Frames move from the phone toward the radio side. The keyed flag is set.
    PhoneToRadio,
    /// An injected refusal or a DMA wedge. Unkeyed until cleared.
    Fault,
}

/// Host-only bridge. `keyed` is a flag. This type does not drive a transmitter.
pub struct VoiceBridge {
    hang_ms: u32,
    max_key_ms: u32,
    keyed_at: u32,
    released_at: u32,
    slots: [[u8; FRAME]; CAP],
    overrun: u16,
    underrun: u16,
    lens: [u8; CAP],
    state: State,
    head: u8,
    count: u8,
    hanging: bool,
    keyed: bool,
}

impl VoiceBridge {
    /// `hang_ms` is the wait after the phone releases before radio-to-phone may start.
    /// `max_key_ms` is how long phone-to-radio may stay keyed. Both are arguments, not a new policy.
    pub const fn new(hang_ms: u32, max_key_ms: u32) -> Self {
        Self {
            hang_ms,
            max_key_ms,
            keyed_at: 0,
            released_at: 0,
            slots: [[0; FRAME]; CAP],
            overrun: 0,
            underrun: 0,
            lens: [0; CAP],
            state: State::Idle,
            head: 0,
            count: 0,
            hanging: false,
            keyed: false,
        }
    }

    pub fn state(&self) -> State {
        self.state
    }

    /// The keyed flag. Set only while phone-to-radio is active, never by `push`.
    pub fn keyed(&self) -> bool {
        self.keyed
    }

    pub fn overrun(&self) -> u16 {
        self.overrun
    }

    pub fn underrun(&self) -> u16 {
        self.underrun
    }

    pub fn is_empty(&self) -> bool {
        self.count == 0
    }

    pub fn len(&self) -> usize {
        self.count as usize
    }

    /// Copy one frame into the active direction. Never keys, and never leaves a fault.
    pub fn push(&mut self, _now: u32, frame: &[u8]) -> bool {
        if self.state != State::RadioToPhone && self.state != State::PhoneToRadio {
            return false;
        }
        if frame.is_empty() || frame.len() > FRAME {
            return false;
        }
        if self.count as usize == CAP {
            self.head = (self.head + 1) % CAP as u8;
            self.count -= 1;
            self.overrun = self.overrun.saturating_add(1);
        }
        let idx = (self.head as usize + self.count as usize) % CAP;
        self.slots[idx][..frame.len()].copy_from_slice(frame);
        self.lens[idx] = frame.len() as u8;
        self.count += 1;
        true
    }

    /// Copy the oldest frame into `out`. A short `out` leaves the ring alone and is not an underrun.
    pub fn pop(&mut self, out: &mut [u8]) -> Option<usize> {
        if self.count == 0 {
            self.underrun = self.underrun.saturating_add(1);
            return None;
        }
        let idx = self.head as usize;
        let n = self.lens[idx] as usize;
        if out.len() < n {
            return None;
        }
        out[..n].copy_from_slice(&self.slots[idx][..n]);
        self.head = (self.head + 1) % CAP as u8;
        self.count -= 1;
        Some(n)
    }

    /// Start radio-to-phone. Refused during a fault, and during the hang after a phone release.
    pub fn begin_radio_to_phone(&mut self, now: u32) -> bool {
        if self.state == State::Fault {
            return false;
        }
        if self.hanging && now.wrapping_sub(self.released_at) < self.hang_ms {
            return false;
        }
        if self.state != State::RadioToPhone {
            self.clear_ring();
        }
        self.state = State::RadioToPhone;
        self.keyed = false;
        self.hanging = false;
        true
    }

    /// Start phone-to-radio and set the keyed flag. Cancels a hang. Refused during a fault.
    /// Staying in this direction does not clear the ring and does not restart the key timer.
    pub fn begin_phone_to_radio(&mut self, now: u32) -> bool {
        if self.state == State::Fault {
            return false;
        }
        if self.state != State::PhoneToRadio {
            self.clear_ring();
            self.keyed_at = now;
        }
        self.state = State::PhoneToRadio;
        self.keyed = true;
        self.hanging = false;
        true
    }

    /// The phone released. Radio-to-phone waits `hang_ms` from `now`.
    pub fn release_phone(&mut self, now: u32) {
        if self.state != State::PhoneToRadio {
            return;
        }
        self.state = State::Idle;
        self.keyed = false;
        self.hanging = true;
        self.released_at = now;
    }

    /// Unkey when phone-to-radio has been keyed for `max_key_ms`. That is a hang, not a fault.
    pub fn tick(&mut self, now: u32) {
        if self.state != State::PhoneToRadio {
            return;
        }
        if now.wrapping_sub(self.keyed_at) >= self.max_key_ms {
            self.state = State::Idle;
            self.keyed = false;
            self.hanging = true;
            self.released_at = now;
        }
    }

    /// Any injected [`crate::txplan::Refusal`] is a fault. The variant is not a new reason of ours.
    pub fn note_refusal(&mut self, why: crate::txplan::Refusal) {
        let _ = why;
        self.enter_fault();
    }

    /// An injected DMA wedge is a fault, same as a refusal.
    pub fn note_dma_wedge(&mut self) {
        self.enter_fault();
    }

    /// Leave a fault for idle. Does nothing in any other state.
    pub fn clear_fault(&mut self) {
        if self.state != State::Fault {
            return;
        }
        self.state = State::Idle;
        self.keyed = false;
        self.hanging = false;
    }

    fn clear_ring(&mut self) {
        self.head = 0;
        self.count = 0;
    }

    fn enter_fault(&mut self) {
        self.state = State::Fault;
        self.keyed = false;
        self.hanging = false;
        self.clear_ring();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::txplan::Refusal;

    #[test]
    fn ring_wrap_drops_oldest() {
        let mut b = VoiceBridge::new(0, 5_000);
        assert!(b.begin_radio_to_phone(0));
        for n in 0u8..4 {
            assert!(b.push(0, &[n]));
        }
        assert!(b.push(0, &[9]));
        assert_eq!(b.overrun(), 1);
        assert_eq!(b.len(), 4);
        let mut out = [0u8; FRAME];
        for expect in [1u8, 2, 3, 9] {
            assert_eq!(b.pop(&mut out), Some(1));
            assert_eq!(out[0], expect);
        }
        assert_eq!(b.pop(&mut out), None);
        assert_eq!(b.underrun(), 1);
    }

    #[test]
    fn direction_switch_ends_the_first() {
        let mut b = VoiceBridge::new(0, 5_000);
        assert!(b.begin_radio_to_phone(0));
        assert!(b.push(0, &[7, 8]));
        assert_eq!(b.len(), 1);
        assert!(!b.keyed());
        assert!(b.begin_phone_to_radio(1));
        assert_eq!(b.state(), State::PhoneToRadio);
        assert!(b.keyed());
        assert_eq!(b.len(), 0);
        assert!(b.is_empty());
        assert_eq!(b.pop(&mut [0u8; FRAME]), None);
    }

    #[test]
    fn fault_drops_ring_and_stays_unkeyed_until_cleared() {
        let mut b = VoiceBridge::new(0, 5_000);
        assert!(b.begin_phone_to_radio(0));
        assert!(b.push(0, &[1, 2, 3]));
        assert!(b.keyed());
        b.note_dma_wedge();
        assert_eq!(b.state(), State::Fault);
        assert!(!b.keyed());
        assert_eq!(b.len(), 0);
        assert!(!b.begin_phone_to_radio(1));
        assert!(!b.keyed());
        assert_eq!(b.state(), State::Fault);
        b.clear_fault();
        assert_eq!(b.state(), State::Idle);
        assert!(!b.keyed());
        assert!(b.begin_phone_to_radio(2));
        assert!(b.keyed());
        assert_eq!(b.state(), State::PhoneToRadio);
    }

    #[test]
    fn every_refusal_forces_fault() {
        let reasons = [
            Refusal::OutOfBand,
            Refusal::NotCalibrated,
            Refusal::RxOnlyChannel,
            Refusal::Busy,
            Refusal::Battery,
            Refusal::Locked,
            Refusal::InProgress,
            Refusal::NoCallsign,
            Refusal::RxOnlyBuild,
            Refusal::ReceiveOnlyHere,
            Refusal::Crossband,
            Refusal::RelayMismatch,
            Refusal::AmRxOnly,
            Refusal::WfmRxOnly,
            Refusal::Emergency,
            Refusal::ReleasePtt,
            Refusal::PttAtBoot,
            Refusal::Hot,
            Refusal::Broadcast,
            Refusal::Cable,
            Refusal::CleanupPending,
            Refusal::SstvRx,
            Refusal::CalSession,
        ];
        assert_eq!(reasons.len(), 23);
        for why in reasons {
            // Each arm is named so a new Refusal fails to compile. The values differ so clippy
            // does not fold the arms together.
            let covered = match why {
                Refusal::OutOfBand => 1,
                Refusal::NotCalibrated => 2,
                Refusal::RxOnlyChannel => 3,
                Refusal::Busy => 4,
                Refusal::Battery => 5,
                Refusal::Locked => 6,
                Refusal::InProgress => 7,
                Refusal::NoCallsign => 8,
                Refusal::RxOnlyBuild => 9,
                Refusal::ReceiveOnlyHere => 10,
                Refusal::Crossband => 11,
                Refusal::RelayMismatch => 12,
                Refusal::AmRxOnly => 13,
                Refusal::WfmRxOnly => 14,
                Refusal::Emergency => 15,
                Refusal::ReleasePtt => 16,
                Refusal::PttAtBoot => 17,
                Refusal::Hot => 18,
                Refusal::Broadcast => 19,
                Refusal::Cable => 20,
                Refusal::CleanupPending => 21,
                Refusal::SstvRx => 22,
                Refusal::CalSession => 23,
            };
            assert_ne!(covered, 0);
            let mut b = VoiceBridge::new(10, 1_000);
            assert!(b.begin_phone_to_radio(0));
            assert!(b.push(1, &[4, 4, 4, 4]));
            b.note_refusal(why);
            assert_eq!(b.state(), State::Fault);
            assert!(!b.keyed());
            assert_eq!(b.len(), 0);
        }
    }

    #[test]
    fn late_frame_after_fault_does_not_key() {
        let mut b = VoiceBridge::new(0, 5_000);
        assert!(b.begin_phone_to_radio(0));
        b.note_refusal(Refusal::ReleasePtt);
        assert!(!b.push(5, &[9]));
        assert_eq!(b.state(), State::Fault);
        assert!(!b.keyed());
        assert_eq!(b.len(), 0);
        assert!(!b.begin_phone_to_radio(6));
        assert!(!b.keyed());
        assert_eq!(b.state(), State::Fault);
    }

    #[test]
    fn bridge_is_at_most_300_bytes() {
        let n = core::mem::size_of::<VoiceBridge>();
        assert!(n <= 300, "voice bridge is {n} bytes");
    }

    #[test]
    fn hang_blocks_radio_to_phone_until_elapsed() {
        let mut b = VoiceBridge::new(100, 1_000);
        assert!(b.begin_phone_to_radio(0));
        b.release_phone(50);
        assert_eq!(b.state(), State::Idle);
        assert!(!b.keyed());
        assert!(!b.begin_radio_to_phone(149));
        assert_eq!(b.state(), State::Idle);
        assert!(b.begin_radio_to_phone(150));
        assert_eq!(b.state(), State::RadioToPhone);
        assert!(!b.keyed());
    }

    #[test]
    fn max_key_unkeys_at_the_limit() {
        let mut b = VoiceBridge::new(100, 80);
        assert!(b.begin_phone_to_radio(10));
        b.tick(89);
        assert!(b.keyed());
        assert_eq!(b.state(), State::PhoneToRadio);
        b.tick(90);
        assert!(!b.keyed());
        assert_eq!(b.state(), State::Idle);
    }

    #[test]
    fn staying_in_one_direction_keeps_the_ring_and_the_key_time() {
        let mut b = VoiceBridge::new(0, 80);
        assert!(b.begin_phone_to_radio(10));
        assert!(b.push(10, &[5]));
        assert!(b.begin_phone_to_radio(20));
        assert_eq!(b.len(), 1);
        assert!(b.keyed());
        b.tick(89);
        assert!(b.keyed());
        assert_eq!(b.state(), State::PhoneToRadio);
        b.tick(90);
        assert!(!b.keyed());
        assert_eq!(b.state(), State::Idle);
    }

    #[test]
    fn phone_during_hang_replaces_the_wait() {
        let mut b = VoiceBridge::new(100, 1_000);
        assert!(b.begin_phone_to_radio(0));
        b.release_phone(50);
        assert!(!b.begin_radio_to_phone(60));
        assert!(b.begin_phone_to_radio(60));
        assert!(b.keyed());
        b.release_phone(60);
        assert!(!b.begin_radio_to_phone(150));
        assert!(b.begin_radio_to_phone(160));
        assert_eq!(b.state(), State::RadioToPhone);
        assert!(!b.keyed());
    }

    #[test]
    fn push_refuses_an_empty_or_long_frame_and_idle() {
        let mut b = VoiceBridge::new(0, 1_000);
        assert!(!b.push(0, &[1]));
        assert_eq!(b.len(), 0);
        assert!(b.begin_radio_to_phone(0));
        assert!(!b.push(0, &[]));
        assert!(!b.push(0, &[0; FRAME + 1]));
        assert_eq!(b.len(), 0);
        assert_eq!(b.overrun(), 0);
    }

    #[test]
    fn short_out_does_not_consume() {
        let mut b = VoiceBridge::new(0, 1_000);
        assert!(b.begin_radio_to_phone(0));
        assert!(b.push(0, &[1, 2, 3]));
        assert_eq!(b.pop(&mut [0u8; 2]), None);
        assert_eq!(b.underrun(), 0);
        assert_eq!(b.len(), 1);
        let mut out = [0u8; 3];
        assert_eq!(b.pop(&mut out), Some(3));
        assert_eq!(out, [1, 2, 3]);
    }

    #[test]
    fn clear_fault_when_idle_does_nothing() {
        let mut b = VoiceBridge::new(0, 1_000);
        assert!(b.begin_radio_to_phone(0));
        assert!(b.push(0, &[1]));
        b.clear_fault();
        assert_eq!(b.state(), State::RadioToPhone);
        assert_eq!(b.len(), 1);
    }
}
