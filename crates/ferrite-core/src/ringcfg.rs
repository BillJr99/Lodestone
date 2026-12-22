//! The RAM ring sizes that a stall or a rate sets (`lodestone/ram-rings`), in one place so the firmware and the
//! host test (`tests/ring_sizes.rs`) read the same numbers: change one here and the test and the firmware's
//! build-time assert see it.

/// The GPS UART receive ring, bytes (a power of two). 511 usable are about 530 ms of 9600 baud NMEA: 256 overran
/// at about 215 ms, too close to the 200 ms UI redraw stall of decision 290.
pub const GPS_RING: usize = 512;
/// The terminal output ring, bytes (a power of two).
pub const TERM_OUT_RING: usize = 512;
/// The GPS module's rate.
pub const GPS_BAUD: u32 = 9600;
/// How often the GPS task empties its ring when powered.
pub const GPS_POLL_MS: u64 = 50;
/// The longest thread-mode stall the GPS ring must ride out: the UI task's redraws took up to 200 ms (decision 290,
/// `hal::uart::tx_ring`). The HF-mode redraw (about 800 ms, `ui.rs`) is a known residual: it overruns the ring.
pub const MAX_STALL_MS: u64 = 200;
const _: () = assert!(GPS_RING as u64 > (GPS_BAUD as u64 / 10) * (MAX_STALL_MS + GPS_POLL_MS) / 1000);
