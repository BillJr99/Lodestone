//! Receive a clean Robot 36 picture when the decoder starts during the first VIS leader tone.

use usstv::color::from565;
use usstv::mode::{Mode, ROBOT36, WIDTH};
use usstv::{Decoder, Encoder, Picture, Sink};

struct TwoBars;

impl Picture for TwoBars {
    fn rgb(&mut self, x: usize, _y: usize) -> (u8, u8, u8) {
        if x < WIDTH / 2 { (0, 0, 0) } else { (255, 255, 255) }
    }
}

#[derive(Default)]
struct Reception {
    vis: Vec<u8>,
    rows: Vec<(u16, u16, u16)>,
    ends: Vec<bool>,
}

impl Sink for Reception {
    fn start(&mut self, mode: &'static Mode) {
        self.vis.push(mode.vis);
    }

    fn line(&mut self, y: u16, pixels: &[u16; WIDTH]) {
        self.rows.push((y, pixels[WIDTH / 4], pixels[3 * WIDTH / 4]));
    }

    fn end(&mut self, complete: bool) {
        self.ends.push(complete);
    }
}

#[test]
fn watch_claim_late_in_the_leader_still_finds_the_vis() {
    const RATE: u32 = 24_000;
    let mut encoder = Encoder::new(&ROBOT36, RATE, 8000);
    // Sample zero is the first leader sample. Give the decoder time to finish after the last row.
    let mut audio: Vec<i16> = std::iter::from_fn(|| encoder.next(&mut TwoBars)).collect();
    audio.resize(audio.len() + RATE as usize / 2, 0);

    for delay_ms in [50, 150, 250] {
        let first_sample = (delay_ms * RATE / 1000) as usize;
        let mut got = Reception::default();
        Decoder::new(RATE).feed(&audio[first_sample..], &mut got);

        assert_eq!(got.vis, [ROBOT36.vis], "VIS after {delay_ms} ms");
        assert_eq!(got.ends, [true], "picture completion after {delay_ms} ms");
        assert_eq!(got.rows.len(), ROBOT36.lines as usize, "row count after {delay_ms} ms");
        for (expected_y, &(y, dark, bright)) in got.rows.iter().enumerate() {
            assert_eq!(y as usize, expected_y, "row order after {delay_ms} ms");
            let (_, dark_green, _) = from565(dark);
            let (_, bright_green, _) = from565(bright);
            assert!(dark_green < 32 && bright_green > 223, "bar levels after {delay_ms} ms on row {y}: {dark_green}, {bright_green}");
        }
    }
}
