//! The PA calibration record: the user-measured envelope-to-DAC table, kept in
//! Lodestone's own storage, never the factory calibration or option bytes.
//!
//! One fixed record with a CRC-32. A bad or missing record reads as
//! [`PaCal::decode`] `None`: the caller falls back to `ussb::pa::DEFAULT_LUT` and
//! shows "Not calibrated".

use crate::part::crc32;
use core::sync::atomic::{AtomicU8, Ordering};

/// The default envelope-to-DAC curve (`ussb::pa::DEFAULT_LUT`). Kept here so the table is published to the
/// Radio task even in a receive-only build.
pub const DEFAULT_TABLE: [u8; 17] = [0, 56, 115, 170, 183, 191, 197, 203, 209, 216, 222, 227, 232, 237, 242, 248, 255];

/// The stored user table as byte atomics (lode-pa-cal H5). Byte-wise on purpose: one signal-style wake here
/// would be an indirect call the TX stack analyzer cannot resolve.
pub static PA_TABLE: [AtomicU8; 17] = {
    const D: [u8; 17] = DEFAULT_TABLE;
    let mut t = [const { AtomicU8::new(0) }; 17];
    let mut i = 0;
    while i < 17 {
        t[i] = AtomicU8::new(D[i]);
        i += 1;
    }
    t
};

/// Publish `table` to the Radio task.
pub fn set_pa_table(table: [u8; 17]) {
    for (i, b) in table.iter().enumerate() {
        PA_TABLE[i].store(*b, Ordering::Relaxed);
    }
}

/// Read the published table.
pub fn pa_table() -> [u8; 17] {
    let mut t = [0u8; 17];
    for (i, b) in t.iter_mut().enumerate() {
        *b = PA_TABLE[i].load(Ordering::Relaxed);
    }
    t
}

/// The record magic ("PA").
pub const MAGIC: u16 = 0x4150;
/// The record version.
pub const VERSION: u8 = 1;
/// The table's entries.
pub const LUT: usize = 17;
/// The record's bytes: magic, version, gate, table, flags, CRC-32.
pub const LEN: usize = 2 + 1 + 1 + LUT + 1 + 4;
/// The flags' calibrated bit.
pub const CALIBRATED: u8 = 1;

/// The stored calibration: the speech gate and the 17-entry envelope-to-DAC table.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PaCal {
    /// The speech gate (the calibrated table does not change it).
    pub gate: u8,
    /// The envelope-to-DAC table.
    pub table: [u8; LUT],
    /// Flag bits ([`CALIBRATED`]).
    pub flags: u8,
}

impl PaCal {
    /// A calibrated record.
    pub const fn new(gate: u8, table: [u8; LUT]) -> Self {
        Self { gate, table, flags: CALIBRATED }
    }

    /// Whether the calibrated bit is set.
    pub const fn calibrated(&self) -> bool {
        self.flags & CALIBRATED != 0
    }

    /// Write the record into `out`.
    pub fn encode(&self, out: &mut [u8; LEN]) {
        out[0..2].copy_from_slice(&MAGIC.to_le_bytes());
        out[2] = VERSION;
        out[3] = self.gate;
        out[4..4 + LUT].copy_from_slice(&self.table);
        out[4 + LUT] = self.flags;
        let crc = crc32(0, &out[..4 + LUT + 1]);
        out[4 + LUT + 1..].copy_from_slice(&crc.to_le_bytes());
    }

    /// Read a record, or `None` for a bad magic, version or CRC.
    pub fn decode(b: &[u8; LEN]) -> Option<Self> {
        if u16::from_le_bytes([b[0], b[1]]) != MAGIC || b[2] != VERSION {
            return None;
        }
        let flags = b[4 + LUT];
        let crc = u32::from_le_bytes(b[4 + LUT + 1..].try_into().ok()?);
        if crc32(0, &b[..4 + LUT + 1]) != crc {
            return None;
        }
        let mut table = [0u8; LUT];
        table.copy_from_slice(&b[4..4 + LUT]);
        // A table that keys the bias on silence, falls, or carries unknown flags is no record.
        if table[0] != 0 || !table.windows(2).all(|w| w[0] <= w[1]) || flags & !CALIBRATED != 0 {
            return None;
        }
        Some(Self { gate: b[3], table, flags })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A record round-trips.
    #[test]
    fn a_record_round_trips() {
        let c = PaCal::new(10, [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16]);
        let mut b = [0u8; LEN];
        c.encode(&mut b);
        assert_eq!(PaCal::decode(&b), Some(c));
        assert!(c.calibrated());
    }

    /// A bad magic, version or CRC reads as no record.
    #[test]
    fn a_bad_record_reads_as_none() {
        let c = PaCal::new(10, [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16]);
        let mut b = [0u8; LEN];
        c.encode(&mut b);
        let mut bad = b;
        bad[0] = 0;
        assert_eq!(PaCal::decode(&bad), None, "magic");
        let mut bad = b;
        bad[2] = 9;
        assert_eq!(PaCal::decode(&bad), None, "version");
        let mut bad = b;
        bad[LEN - 1] ^= 0xFF;
        assert_eq!(PaCal::decode(&bad), None, "crc");
    }

    /// N2: the published table goes out byte for byte and reads back the same.
    #[test]
    fn the_published_table_round_trips() {
        let table = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 255];
        set_pa_table(table);
        assert_eq!(pa_table(), table);
        set_pa_table(DEFAULT_TABLE);
        assert_eq!(pa_table(), DEFAULT_TABLE);
    }

    /// A table that keys the bias on silence, falls, or carries unknown flags is no record.
    #[test]
    fn a_bad_table_reads_as_none() {
        let mut b = [0u8; LEN];
        PaCal::new(10, [255, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]).encode(&mut b);
        assert_eq!(PaCal::decode(&b), None, "table[0] must be 0");
        PaCal::new(10, [0, 1, 2, 3, 4, 0, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16]).encode(&mut b);
        assert_eq!(PaCal::decode(&b), None, "the table must not fall");
        let mut c = PaCal::new(10, [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16]);
        c.flags = 0xFF;
        c.encode(&mut b);
        assert_eq!(PaCal::decode(&b), None, "unknown flags");
    }
}
