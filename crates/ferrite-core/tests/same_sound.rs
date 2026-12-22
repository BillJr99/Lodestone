//! DEC-7.2, DEC-19: the alert screen's beeps must not cost the next SAME header.
//!
//! A model of the Radio task's SAME read (`firmware/src/tasks/radio/same.rs`, `same_tick`), after Ferrite's model of
//! its pager read (`9eb4e531`): the BK4829's receive FIFO holds 8 words and drops what comes while it is full; the
//! task takes 4 words once 4 are in. Outside a sound it looks every 50 ms (`POLL_MS`, one slot listening alone).
//! Inside one it looked at nothing before DEC-7.2, and looks every `SOUND_READ_MS` since.

use ferrite_core::same_rx::{Assembler, Orient, Step, BAUD_MILLI, SOUND_READ_MS};
use std::collections::VecDeque;

/// A warning for six counties, about 1.2 s on the air after its sync.
const HEADER: &[u8] = b"ZCZC-WXR-SVR-042091-042029-042045-042101-042017-034005+0045-3521830-KPHI/NWS-";
/// The alert screen's beep, as the Radio task waits through it: 30 ms, `ALERT_MS` (500), 30 ms, once a second.
const BEEP_MS: u32 = 560;
const FIFO_WORDS: usize = 8;
const POLL_MS: u32 = 50;

/// The header read while a beep starts every second, the first `phase` ms after the sync; `gap` is how often the
/// task reads inside a beep. The text, if it came out whole.
fn receive(phase: u32, beep_ms: u32, gap: u32) -> Option<Vec<u8>> {
    let o = Orient::ALL[0];
    let air: Vec<u16> = HEADER[4..].chunks(2).map(|c| (c[0].reverse_bits() as u16) << 8 | c.get(1).unwrap_or(&0).reverse_bits() as u16).collect();
    assert_eq!(o.bytes(air[0]), *b"-W");
    let word_us = 16 * 1_000_000_000u64 / BAUD_MILLI as u64;
    let mut fifo = VecDeque::new();
    let mut asm = Assembler::new();
    asm.start();
    let mut arrived = 0usize;
    for now in 0..3000u32 {
        while (arrived as u64 + 1) * word_us <= now as u64 * 1000 {
            if fifo.len() < FIFO_WORDS {
                fifo.push_back(air.get(arrived).copied().unwrap_or(0)); // noise after the header
            }
            arrived += 1;
        }
        let into = (now + 1000 - phase) % 1000;
        if now % if into < beep_ms { gap } else { POLL_MS } != 0 || fifo.len() < 4 {
            continue;
        }
        for _ in 0..4 {
            match asm.push(fifo.pop_front().unwrap()) {
                Step::More => {}
                Step::Done => return Some(asm.text().to_vec()),
                Step::Bad => return None,
            }
        }
    }
    None
}

#[test]
fn dec_7_2_the_alert_beeps_lose_no_header() {
    for phase in (0..1000).step_by(10) {
        assert_eq!(receive(phase, 0, 1).as_deref(), Some(HEADER), "the model reads a header with no sound");
        assert_eq!(receive(phase, BEEP_MS, SOUND_READ_MS).as_deref(), Some(HEADER), "a beep {phase} ms after the sync");
    }
}

/// Before DEC-7.2 the task read nothing in a beep. This keeps the model honest: it does show the fault.
#[test]
fn dec_7_2_waiting_through_the_beeps_lost_the_header() {
    let whole = (0..1000).step_by(10).filter(|&phase| receive(phase, BEEP_MS, u32::MAX).as_deref() == Some(HEADER)).count();
    assert_eq!(whole, 0, "the old wait read the header whole at some moments");
}
