//! An independent timing and pixel oracle for PD120 sending (lodestone-ariss-sstv-pd120 M2).
//!
//! It does not use the paired `Decoder`, and it takes none of its numbers from `mode.rs`: the expected wire
//! layout below is written out from the published PD120 format (VIS 95, 248 frames of 508.48 ms: sync 1200 Hz
//! 20 ms, porch 1500 Hz 2.08 ms, then four 121.6 ms scans Y, R-Y, B-Y, Y of the second line; 1500 Hz black to
//! 2300 Hz white), and the encoder's audio is measured by counting zero crossings in each interval.

use usstv::mode::PD120_MODE;
use usstv::{Encoder, Picture};

const RATE: u32 = 24_000;
const VIS_MS: f64 = 910.0; // leader 300, break 10, leader 300, start 30, seven bits 210, parity 30, stop 30
const FRAME_MS: f64 = 508.48;
const FRAMES: usize = 248;

/// The row's colours: even rows dark and odd rows light, so the Y of a frame (row 2f) and its Y of the second
/// line (row 2f + 1) differ; the top half red and the bottom half blue, so the chroma flips at row 248.
struct Rows;
impl Picture for Rows {
    fn rgb(&mut self, _x: usize, y: usize) -> (u8, u8, u8) {
        match (y < 248, y % 2 == 1) {
            (true, false) => (120, 0, 0),
            (true, true) => (255, 150, 150),
            (false, false) => (0, 0, 120),
            (false, true) => (150, 150, 255),
        }
    }
}

fn audio() -> Vec<i16> {
    let mut e = Encoder::new(&PD120_MODE, RATE, 8000);
    let mut pic = Rows;
    let mut out = Vec::new();
    while let Some(s) = e.next(&mut pic) {
        out.push(s);
    }
    out
}

/// The tone's frequency between `from_ms` and `to_ms` (edges trimmed), from its positive-going zero crossings.
fn hz(a: &[i16], from_ms: f64, to_ms: f64) -> f64 {
    let (i0, i1) = ((from_ms * RATE as f64 / 1000.0).ceil() as usize, (to_ms * RATE as f64 / 1000.0) as usize);
    let (mut first, mut last, mut n) = (None, 0.0f64, 0u32);
    for i in i0.max(1)..i1.min(a.len()) {
        if a[i - 1] < 0 && a[i] >= 0 {
            // interpolate the crossing to a fraction of a sample
            let t = i as f64 - 1.0 + (-(a[i - 1] as f64)) / (a[i] as f64 - a[i - 1] as f64);
            if first.is_none() {
                first = Some(t);
            } else {
                n += 1;
            }
            last = t;
        }
    }
    let first = first.expect("no tone in the interval");
    n as f64 * RATE as f64 / (last - first)
}

fn near(got: f64, want: f64, tol: f64, what: &str) {
    assert!((got - want).abs() <= tol, "{what}: {got:.1} Hz, wanted {want} +/- {tol}");
}

#[test]
fn pd120_wire_timing_and_vis_from_the_spec() {
    let a = audio();
    let total_ms = a.len() as f64 * 1000.0 / RATE as f64;
    assert!((total_ms - (VIS_MS + FRAME_MS * FRAMES as f64)).abs() < 1.0, "length {total_ms} ms");
    // The VIS: 95 = 1011111b, least significant bit first 1,1,1,1,1,0,1, even parity 0 (six ones).
    near(hz(&a, 20.0, 290.0), 1900.0, 25.0, "leader");
    near(hz(&a, 303.0, 307.0), 1200.0, 120.0, "break");
    near(hz(&a, 320.0, 590.0), 1900.0, 25.0, "second leader");
    let bits = [1200.0, 1100.0, 1100.0, 1100.0, 1100.0, 1100.0, 1300.0, 1100.0, 1300.0, 1200.0];
    for (k, want) in bits.iter().enumerate() {
        let t = 610.0 + 30.0 * k as f64;
        near(hz(&a, t + 4.0, t + 26.0), *want, 60.0, &format!("VIS slot {k}"));
    }
    // Frames: first, a middle one and the last, so the length of each frame and every segment edge is checked.
    for f in [0usize, 1, 100, 247] {
        let t = VIS_MS + FRAME_MS * f as f64;
        near(hz(&a, t + 2.0, t + 18.0), 1200.0, 60.0, &format!("frame {f} sync"));
        near(hz(&a, t + 20.3, t + 21.8), 1500.0, 250.0, &format!("frame {f} porch"));
        let y = hz(&a, t + 25.0, t + 140.0);
        let ry = hz(&a, t + 146.0, t + 262.0);
        let by = hz(&a, t + 268.0, t + 384.0);
        let y2 = hz(&a, t + 390.0, t + 505.0);
        // Row 2f is dark and row 2f + 1 light, in every frame, including the last.
        assert!(y < 1700.0, "frame {f} Y of the first line {y:.0} Hz");
        assert!(y2 > 1900.0, "frame {f} Y of the second line {y2:.0} Hz");
        if f < 124 {
            assert!(ry > by + 100.0, "frame {f} (red rows): R-Y {ry:.0} Hz over B-Y {by:.0} Hz");
        } else {
            assert!(by > ry + 100.0, "frame {f} (blue rows): B-Y {by:.0} Hz over R-Y {ry:.0} Hz");
        }
        // The next frame's sync starts exactly one frame later (not for the last: the audio ends).
        if f < FRAMES - 1 {
            near(hz(&a, t + FRAME_MS + 2.0, t + FRAME_MS + 18.0), 1200.0, 60.0, &format!("frame {} sync", f + 1));
        }
    }
}
