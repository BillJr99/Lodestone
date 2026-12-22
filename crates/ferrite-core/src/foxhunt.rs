//! Fox Hunt screen support (M13): a rising-pitch tone (pitch rises with signal strength, local speaker only, never
//! TX) plus an S-meter, and a fixed-size log of GPS fixes with timestamps for the Companion app to plot on a
//! bearing/strength map. All logic here is plain and host-testable: it never touches a register or a radio, so it
//! builds and tests on the PC like the rest of `ferrite-core`.
//!
//! RAM: the pitch mapping is a `const fn` with no state. The log ring is fixed-size and generic over its capacity;
//! the firmware picks [`DEFAULT_CAP`] (15 entries). A reading is 16 B as stored (alignment pads 13 bytes of fields
//! to 16), so fifteen readings are 240 B and the whole `Log<15>`, 3-byte header included and padded, is 244 B,
//! inside the 256 B budget. A test pins that exact size.

/// The highest strength the S-meter reports (bins 0..=9, as the bar meter draws them).
pub const STRENGTH_MAX: u8 = 9;
/// The lowest pitch the Fox Hunt tone plays (strength 0), in Hz.
pub const PITCH_MIN_HZ: u16 = 200;
/// The highest pitch the Fox Hunt tone plays (full strength), in Hz.
pub const PITCH_MAX_HZ: u16 = 800;

/// Strength → tone pitch in Hz: rises with strength. Strength 0 plays [`PITCH_MIN_HZ`], [`STRENGTH_MAX`] and above
/// play [`PITCH_MAX_HZ`], and each step is strictly higher than the one below it (a monotonic map, so the ear always
/// hears a stronger station as a higher note). Zero RAM: no table, integer arithmetic only.
pub const fn pitch_hz(strength: u8) -> u16 {
    let s = if strength > STRENGTH_MAX { STRENGTH_MAX } else { strength } as u32;
    let span = (PITCH_MAX_HZ - PITCH_MIN_HZ) as u32; // 600
    // s in 0..=9, span/9 steps: 0 -> 200, 9 -> 800, strictly increasing between.
    PITCH_MIN_HZ + (s * span / STRENGTH_MAX as u32) as u16
}

/// One logged reading: the signal strength at a GPS fix and the fix's time. The Companion plots these.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Reading {
    /// S-meter strength (0..=STRENGTH_MAX).
    pub strength: u8,
    /// Latitude in degrees × 1e7 (the GPS fix's `lat_e7`).
    pub lat_e7: i32,
    /// Longitude in degrees × 1e7 (the GPS fix's `lon_e7`).
    pub lon_e7: i32,
    /// Seconds since the Unix epoch (UTC) at the fix (0 when the time is unknown).
    pub time_s: u32,
}

/// A fixed-size ring of [`Reading`]s. `CAP` is the small number of fixes kept for the Companion (15 by default,
/// [`DEFAULT_CAP`]). Pushing when full drops the oldest. No allocation. Occupancy lives in `count` alone: the
/// buffer holds plain readings (no `Option` wrapper), and head, tail and count are `u8`, so the header is 3 bytes
/// on both the host and a 32-bit target.
#[derive(Clone, Copy, Debug)]
pub struct Log<const CAP: usize> {
    buf: [Reading; CAP],
    /// The oldest entry's index.
    head: u8,
    /// The next slot to write.
    tail: u8,
    /// How many entries are stored (0..=CAP); the only occupancy state.
    count: u8,
}

impl<const CAP: usize> Log<CAP> {
    /// Rejected unless 1..=255: a zero-capacity ring has nowhere to write, and the u8 indices cap at 255.
    const CAP_OK: () = assert!(CAP >= 1 && CAP <= 255, "foxhunt Log capacity must be between 1 and 255");

    /// An empty log. `CAP` must be at least 1 (see `CAP_OK`).
    pub const fn new() -> Self {
        let () = Self::CAP_OK;
        Log { buf: [Reading { strength: 0, lat_e7: 0, lon_e7: 0, time_s: 0 }; CAP], head: 0, tail: 0, count: 0 }
    }

    /// Add a reading; when full the oldest is dropped. Returns true if something was dropped.
    pub fn push(&mut self, r: Reading) -> bool {
        let full = self.count as usize == CAP;
        self.buf[self.tail as usize] = r;
        self.tail = ((self.tail as usize + 1) % CAP) as u8;
        if full {
            // The slot just written was the oldest's successor; step head past the dropped oldest.
            self.head = ((self.head as usize + 1) % CAP) as u8;
            true
        } else {
            self.count += 1;
            false
        }
    }

    /// How many readings are stored (0..=CAP).
    pub fn len(&self) -> usize {
        self.count as usize
    }

    /// No readings yet.
    pub fn is_empty(&self) -> bool {
        self.count == 0
    }

    /// Every slot is in use: the next push drops the oldest.
    pub fn is_full(&self) -> bool {
        self.count as usize == CAP
    }

    /// The readings, oldest first.
    pub fn iter(&self) -> Iter<'_, CAP> {
        Iter { log: self, left: self.count as usize, idx: self.head }
    }
}

impl<const CAP: usize> Default for Log<CAP> {
    fn default() -> Self {
        Self::new()
    }
}

/// The forward iterator [`Log::iter`] returns.
pub struct Iter<'a, const CAP: usize> {
    log: &'a Log<CAP>,
    left: usize,
    idx: u8,
}

impl<const CAP: usize> Iterator for Iter<'_, CAP> {
    type Item = Reading;
    fn next(&mut self) -> Option<Reading> {
        if self.left == 0 {
            return None;
        }
        let r = self.log.buf[self.idx as usize];
        self.idx = ((self.idx as usize + 1) % CAP) as u8;
        self.left -= 1;
        Some(r)
    }
    fn size_hint(&self) -> (usize, Option<usize>) {
        (self.left, Some(self.left))
    }
}

impl<const CAP: usize> ExactSizeIterator for Iter<'_, CAP> {}

/// The capacity the firmware uses: 15 fixes. Sixteen aligned readings alone are 256 B, so fifteen (240 B) plus
/// the 3-byte header, padded, is 244 B as stored, inside the 256 B budget.
pub const DEFAULT_CAP: usize = 15;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pitch_rises_with_strength() {
        let mut prev = 0;
        for s in 0..=STRENGTH_MAX {
            let hz = pitch_hz(s);
            assert!(hz > prev, "strength {} -> {} Hz not above {}", s, hz, prev);
            prev = hz;
        }
        assert_eq!(pitch_hz(0), PITCH_MIN_HZ);
        assert_eq!(pitch_hz(STRENGTH_MAX), PITCH_MAX_HZ);
    }

    #[test]
    fn pitch_clamps_above_max() {
        assert_eq!(pitch_hz(10), PITCH_MAX_HZ);
        assert_eq!(pitch_hz(255), PITCH_MAX_HZ);
    }

    fn reading(s: u8, t: u32) -> Reading {
        Reading { strength: s, lat_e7: 40_000_000 + t as i32, lon_e7: -75_000_000 - t as i32, time_s: t }
    }

    #[test]
    fn log_keeps_order_and_wraps() {
        let mut log: Log<4> = Log::new();
        assert!(log.is_empty());
        assert_eq!(log.len(), 0);
        assert_eq!(log.iter().count(), 0);

        assert!(!log.push(reading(1, 10)));
        assert!(!log.push(reading(2, 20)));
        assert!(!log.push(reading(3, 30)));
        assert_eq!(log.len(), 3);
        let v: [u8; 3] = {
            let mut a = [0u8; 3];
            for (i, r) in log.iter().enumerate() {
                a[i] = r.strength;
            }
            a
        };
        assert_eq!(v, [1, 2, 3]);

        // Fourth fills exactly.
        assert!(!log.push(reading(4, 40)));
        assert_eq!(log.len(), 4);
        // Fifth overwrites the oldest (strength 1).
        assert!(log.push(reading(5, 50)));
        assert_eq!(log.len(), 4);
        let strengths: [u8; 4] = {
            let mut a = [0u8; 4];
            for (i, r) in log.iter().enumerate() {
                a[i] = r.strength;
            }
            a
        };
        assert_eq!(strengths, [2, 3, 4, 5]); // oldest first, 1 gone
        assert_eq!(log.iter().last().unwrap().time_s, 50);
    }

    #[test]
    fn log_size_fits_the_ram_budget() {
        // The whole ring, header included, measured as stored: 15 aligned readings (240 B)
        // plus the 3-byte occupancy header, padded to 244 B.
        let n = core::mem::size_of::<Log<DEFAULT_CAP>>();
        assert!(n <= 256, "fox hunt log is {n} B, over the 256 B budget");
        assert_eq!(n, 244);
    }

    #[test]
    fn log_capacity_one_is_the_smallest_legal_ring() {
        // Log::<0>::new() is rejected by the const assert in new() (CAP must be 1..=255);
        // capacity 1 is the smallest legal ring and overwrites on the second push.
        let mut log: Log<1> = Log::new();
        assert!(!log.push(reading(1, 10)));
        assert!(log.push(reading(2, 20)));
        assert_eq!(log.len(), 1);
        assert_eq!(log.iter().next().unwrap().strength, 2);
    }
}
