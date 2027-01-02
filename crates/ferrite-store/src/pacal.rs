//! The user's PA calibration record in SPI flash (card lode-pa-cal): the measured envelope-to-DAC
//! table, kept in Lodestone's own storage at [`ferrite_core::layout::CONFIG_FREE`], never the factory
//! calibration (0x00F000) and never option bytes.
//!
//! One fixed record with a CRC-32 ([`ferrite_core::pacal`]). A bad or missing record reads as `None`:
//! the caller falls back to `ussb::pa::DEFAULT_LUT` and the screen shows "Not calibrated". The record
//! is read back after writing; a reset erases the sector.

use crate::io::Flash;
use crate::{Nor, Result, SECTOR};
use ferrite_core::layout::CONFIG_FREE;
use ferrite_core::pacal::{set_pa_table, PaCal, DEFAULT_TABLE, LEN};

/// The record's sector: the first 4 KB of [`CONFIG_FREE`].
const AT: u32 = CONFIG_FREE.start;

/// The stored calibration, or `None` for a blank, short or bad record.
pub fn read<N: Nor>(f: &Flash<N>) -> Result<Option<PaCal>> {
    let mut b = [0xFFu8; LEN];
    f.raw_read(AT, &mut b)?;
    Ok(PaCal::decode(&b))
}

/// Writes `cal`, erasing the sector first, and reads it back: `Ok(true)` when the record is stored,
/// `Ok(false)` when the same record was already there (nothing written), `Err` when the flash refuses
/// or the read-back does not match.
pub fn write<N: Nor>(f: &Flash<N>, cal: PaCal) -> Result<bool> {
    let mut b = [0u8; LEN];
    cal.encode(&mut b);
    let mut have = [0xFFu8; LEN];
    f.raw_read(AT, &mut have)?;
    if have == b {
        return Ok(false);
    }
    if !f.blank(AT, SECTOR)? {
        f.erase(AT)?;
    }
    f.program(AT, &b)?;
    let mut back = [0u8; LEN];
    f.raw_read(AT, &mut back)?;
    if back != b {
        return Err(crate::NorError);
    }
    // Card lode-pa-cal H5: publish the stored table as soon as it is read back.
    set_pa_table(cal.table);
    Ok(true)
}

/// Erases the record's sector: the calibration is gone, the caller reads `None`.
pub fn erase<N: Nor>(f: &Flash<N>) -> Result {
    if !f.blank(AT, SECTOR)? {
        f.erase(AT)?;
    }
    set_pa_table(DEFAULT_TABLE);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sim::SimFlash;

    /// The published table is a process-wide static; the tests that write it serialize here.
    static PA_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

    fn cal() -> PaCal {
        PaCal::new(10, [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16])
    }

    #[test]
    fn a_blank_chip_reads_none() {
        let f = Flash::new(SimFlash::new());
        assert_eq!(read(&f).unwrap(), None);
    }

    #[test]
    fn a_record_round_trips_and_is_read_back() {
        let _g = PA_LOCK.lock().unwrap();
        let f = Flash::new(SimFlash::new());
        assert!(write(&f, cal()).unwrap(), "the first write stores");
        assert_eq!(read(&f).unwrap(), Some(cal()));
        assert!(!write(&f, cal()).unwrap(), "the same record writes nothing");
        assert_eq!(read(&f).unwrap(), Some(cal()));
    }

    /// N2: a write publishes the stored table and an erase publishes the default curve.
    #[test]
    fn write_and_erase_publish_the_table() {
        let _g = PA_LOCK.lock().unwrap();
        let f = Flash::new(SimFlash::new());
        let c = cal();
        assert!(write(&f, c).unwrap());
        assert_eq!(ferrite_core::pacal::pa_table(), c.table);
        erase(&f).unwrap();
        assert_eq!(ferrite_core::pacal::pa_table(), ferrite_core::pacal::DEFAULT_TABLE);
    }

    #[test]
    fn erase_leaves_none() {
        let _g = PA_LOCK.lock().unwrap();
        let f = Flash::new(SimFlash::new());
        write(&f, cal()).unwrap();
        erase(&f).unwrap();
        assert_eq!(read(&f).unwrap(), None);
    }

    #[test]
    fn the_record_stays_out_of_the_factory_calibration() {
        // CONFIG_FREE is 0xC000..0xE000; the factory calibration is 0xF000..0x10000. The helpers keep
        // these comparisons out of clippy’s constant folder.
        fn record_end() -> u32 {
            AT + LEN as u32
        }
        fn factory_start() -> u32 {
            ferrite_core::layout::CALIBRATION.start
        }
        assert!(record_end() <= CONFIG_FREE.end);
        assert!(CONFIG_FREE.end <= factory_start());
    }
}
