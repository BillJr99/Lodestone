//! The RAM-ring cuts (`lodestone/ram-rings`): the GPS UART receive ring (512 B) and the terminal output ring (512 B).
//! The firmware's own `Ring` is compiled in here, so the sizes are checked against the real drop behaviour on the host.
#![allow(dead_code)]
#[path = "../../../firmware/src/ring.rs"]
mod ring;

use core::sync::atomic::AtomicU8;
use ring::Ring;

use ferrite_core::ringcfg::{GPS_BAUD, GPS_POLL_MS, GPS_RING, MAX_STALL_MS, TERM_OUT_RING};
/// 8N1: 10 bit times a byte, in microseconds (1041 at 9600 baud).
const BYTE_US: u64 = 10_000_000 / GPS_BAUD as u64;
const POLL_MS: u64 = GPS_POLL_MS;

/// A second of the busiest NMEA set (GGA, RMC, GSA and GP+BD GSV, about 700 B at most, 470 B typical) arriving at the
/// line rate. The consumer drains every `POLL_MS`, except that one drain is `stall_ms` late. Returns (dropped, peak count).
fn run(stall_ms: u64, burst: u64) -> (u32, u16) {
    static BUF: [AtomicU8; GPS_RING] = [const { AtomicU8::new(0) }; GPS_RING];
    let ring = Ring::new(&BUF);
    ring.reset();
    let mut peak = 0u16;
    let mut next_drain_us = POLL_MS * 1000;
    let mut stalled = false;
    for n in 0..burst {
        let t = n * BYTE_US;
        while t >= next_drain_us {
            // the worst case: the stall starts as the first drain falls due, mid-burst
            if !stalled && next_drain_us >= 300_000 {
                stalled = true;
                next_drain_us += stall_ms * 1000;
                continue;
            }
            while ring.get().is_some() {}
            next_drain_us += POLL_MS * 1000;
        }
        ring.put(b'$');
        peak = peak.max(ring.count());
    }
    (ring.dropped(), peak)
}

#[test]
fn a_second_of_nmea_with_50_ms_drains_drops_nothing() {
    let (dropped, peak) = run(0, 960);
    assert_eq!(dropped, 0);
    assert!(peak <= 64, "peak {peak}");
}

#[test]
fn a_200_ms_stall_drops_nothing() {
    let (dropped, peak) = run(MAX_STALL_MS, 960);
    assert_eq!(dropped, 0);
    // 200 ms stall + 50 ms poll at 960 B/s: about 240 B of the 511 usable.
    assert!(peak <= 250, "peak {peak}");
}

#[test]
fn the_stall_sweep_pins_the_first_drop() {
    let first = (0..2000u64).find(|&s| run(s, 1920).0 > 0).expect("some stall overruns");
    // 511 B at 960 B/s is about 532 ms undrained; the 50 ms poll slack leaves a stall of about 480 ms. The 800 ms
    // HF-mode redraw is a known residual (it overruns). A size or poll change moves this number: look at it.
    // usable bytes / line rate, less the poll slack, within a few ms for the byte rounding
    let expect = (GPS_RING as u64 - 1) * 1000 / (GPS_BAUD as u64 / 10) - POLL_MS;
    assert!(first.abs_diff(expect) <= 5, "first drop at a {first} ms stall, expected about {expect}");
    assert!(first > MAX_STALL_MS);
    assert!(run(800, 1920).0 > 0);
}

#[test]
fn two_link_frames_fit_in_the_terminal_ring() {
    // link/sub.rs and dsp.rs `to_cable` wait for room for a frame plus one more.
    const { assert!(2 * ferrite_core::link::MAX_WIRE < TERM_OUT_RING) };
}
