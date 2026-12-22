//! Radio-owned exclusion of key-up while Storage commits a managed channel.

#[cfg(feature = "tx")]
use super::*;
#[cfg(feature = "tx")]
use core::sync::atomic::Ordering::{Acquire, Release};
#[cfg(feature = "tx")]
use ferrite_core::link::nearby::LEASE_GRANTED;

#[cfg(feature = "tx")]
impl Radio {
    pub(super) fn nearby_locked() -> bool {
        crate::chan::NEARBY_LEASE.load(Acquire) & LEASE_GRANTED != 0
    }

    pub(super) fn nearby_check(&mut self, freq: Freq10, token: u16) {
        if token == 0 || crate::chan::NEARBY_LEASE.load(Acquire) != 0 {
            return;
        }
        if let Some(cal) = crate::chan::TX_CAL.try_take() {
            (self.tx.cal, self.tx.gauge) = cal;
        }
        let grants = !self.tx.seq.keyed() && self.path.keyed().is_none()
            && self.tx.plan.is_none() && self.digi_tx.is_none()
            && self.xb.is_none() && self.sat.is_none() && self.hf.is_none()
            && super::tx::ptt_pressed() == 0
            && self.tx.cal.is_some_and(|cal| cal.in_window(freq) && cal.pa(freq, 0).is_ok());
        crate::chan::NEARBY_LEASE.store(u32::from(token) | if grants { LEASE_GRANTED } else { 0 }, Release);
    }

    pub(super) fn nearby_release(token: u16) {
        if token != 0 && crate::chan::NEARBY_LEASE.load(Acquire) as u16 == token {
            crate::chan::NEARBY_LEASE.store(0, Release);
        }
    }
}
