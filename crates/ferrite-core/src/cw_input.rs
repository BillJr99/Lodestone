//! Scanner publication and recovery for the CW practice keys.
use crate::keys::{Key, MAP};

const fn cw_mask() -> u32 {
    let mut mask = 0;
    let mut i = 0;
    while i < MAP.len() {
        if matches!(MAP[i], Some(Key::Side(1 | 2) | Key::Left | Key::Right | Key::Star)) {
            mask |= 1 << i;
        }
        i += 1;
    }
    mask
}
const CW_KEYS: u32 = cw_mask();

/// All edges from one scan carry the generation at scan entry, even if a later enqueue fails.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Tag {
    pub seq: u32,
    pub loss: u32,
}

/// Published after all enqueue attempts, including scans with no edges.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Scan {
    pub seq: u32,
    pub loss: u32,
    pub stable: u32,
}

impl Scan {
    pub const fn tag(self) -> Tag {
        Tag { seq: self.seq, loss: self.loss }
    }

    /// Open a scan with unchanged loss. Save the returned tag for every enqueue this scan.
    pub fn begin(&mut self) -> Tag {
        self.seq = self.seq.wrapping_add(1);
        self.tag()
    }

    pub fn dropped(&mut self) {
        self.loss = self.loss.wrapping_add(1);
    }
}

fn later(seq: u32, than: u32) -> bool {
    (seq.wrapping_sub(than) as i32) > 0
}

/// Only the CW raw input route uses this filter. The global key routes receive the original events.
#[derive(Clone, Copy, Debug, Default)]
pub struct Gate {
    seq: u32,
    loss: u32,
    floor: u32,
    armed: bool,
}

impl Gate {
    pub const fn new() -> Self {
        Self { seq: 0, loss: 0, floor: 0, armed: false }
    }

    pub fn seq(&self) -> u32 {
        self.seq
    }

    pub fn loss(&self) -> u32 {
        self.loss
    }

    /// A swallowed gesture or reset requires a strictly later neutral snapshot.
    pub fn fence(&mut self, seq: u32) {
        if later(seq, self.floor) {
            self.floor = seq;
        }
        self.armed = false;
    }

    /// A knob enqueue failed between key scans. Cancel immediately, but only a completed scan can rearm.
    pub fn pending(&mut self, loss: u32) -> bool {
        if self.loss == loss {
            return false;
        }
        self.loss = loss;
        self.fence(self.seq);
        true
    }

    /// True exactly when the app must cut pending or active marks due to loss.
    pub fn observe(&mut self, scan: Scan) -> bool {
        let lost = self.loss != scan.loss;
        if lost {
            self.loss = scan.loss;
            self.armed = false;
            self.floor = scan.seq.wrapping_sub(1);
        }
        self.seq = scan.seq;
        // Keep serial comparisons valid during continuous operation, even months after the last fence.
        if self.seq.wrapping_sub(self.floor) >= i32::MAX as u32 {
            self.floor = self.seq.wrapping_sub(1 << 30);
        }
        if !self.armed && scan.stable & CW_KEYS == 0 && later(scan.seq, self.floor) {
            self.floor = scan.seq;
            self.armed = true;
        }
        lost
    }

    pub fn accepts(&self, tag: Tag) -> bool {
        self.armed && tag.loss == self.loss && later(tag.seq, self.floor) && !later(tag.seq, self.seq)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cw_loss_invalidates_partial_scan_and_lone_release() {
        let mut scan = Scan::default();
        let mut gate = Gate::new();
        scan.begin();
        gate.observe(scan);
        let prefix = scan.begin();
        scan.stable = 3;
        assert!(!gate.accepts(prefix), "scan still in progress");
        scan.dropped(); // One free queue slot accepted the first press, then the second failed.
        assert!(gate.observe(scan));
        assert!(!gate.accepts(prefix));
        scan.begin();
        scan.stable = 0;
        gate.observe(scan);
        let fresh = scan.begin();
        scan.stable = 1;
        gate.observe(scan);
        assert!(gate.accepts(fresh));
        let release = scan.begin();
        scan.dropped(); // Full queue. No further successful enqueue wakes the UI.
        scan.stable = 0;
        assert!(gate.observe(scan), "timer service must cut the mark");
        assert!(!gate.accepts(release));
        assert!(!gate.observe(scan), "one cancellation per loss generation");
        let after = scan.begin();
        scan.stable = 1;
        gate.observe(scan);
        assert!(gate.accepts(after));
    }

    #[test]
    fn cw_quarantine_requires_observed_neutral_and_later_press() {
        let mut gate = Gate::new();
        let mut scan = Scan { seq: u32::MAX - 3, loss: 1, stable: 0 };
        gate.observe(scan);
        gate.fence(scan.seq);
        gate.observe(scan); // cached neutral
        let old = scan.begin();
        scan.stable = 3;
        gate.observe(scan);
        assert!(!gate.accepts(old));
        scan.begin(); // An intermediate neutral snapshot was overwritten before UI service.
        let buffered = scan.begin();
        gate.observe(scan);
        assert!(!gate.accepts(buffered));
        scan.begin(); // wraps
        scan.stable = 1 << 24; // PTT is outside the CW key set.
        gate.observe(scan);
        assert!(!gate.accepts(buffered));
        let fresh = scan.begin();
        scan.stable = 1;
        gate.observe(scan);
        assert!(gate.accepts(fresh));
        assert_eq!(CW_KEYS, 0b11 | 3 << 4 | 1 << 13);
    }

    #[test]
    fn cw_knob_loss_waits_for_completed_key_scan() {
        let mut gate = Gate::new();
        let mut scan = Scan::default();
        scan.begin();
        gate.observe(scan);
        scan.dropped();
        assert!(gate.pending(scan.loss));
        assert!(!gate.pending(scan.loss));
        assert!(!gate.accepts(scan.tag()));
        let held = scan.begin();
        scan.stable = 1;
        gate.observe(scan);
        assert!(!gate.accepts(held));
        scan.begin();
        scan.stable = 0;
        gate.observe(scan);
        let next = scan.begin();
        scan.stable = 1;
        gate.observe(scan);
        assert!(gate.accepts(next));
    }
}
