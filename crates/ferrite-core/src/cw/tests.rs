use super::*;

#[test]
fn cw_encoder_uses_total_gaps_and_normalizes_case() {
    let mut steps = Encoder::new("  aT   e  ", 20).ok().unwrap();
    for (down, ms) in [(true, 60), (false, 60), (true, 180), (false, 180), (true, 180), (false, 420), (true, 60)] {
        assert_eq!(steps.next(), Some(Step { down, ms }));
    }
    assert_eq!(steps.next(), None);
    assert_eq!(steps.next(), None);
    assert_eq!(Encoder::new("   ", 20).ok().unwrap().next(), None);
}

#[test]
fn cw_encoder_validates_whole_message_before_returning_steps() {
    assert_eq!(Encoder::new("SOS é?", 20).err(), Some(Unsupported { offset: 4, character: 'é' }));
    assert_eq!(Encoder::new("SOS!", 20).err(), Some(Unsupported { offset: 3, character: '!' }));
    assert_eq!(Encoder::new("E", u16::MAX).ok().unwrap().next(), Some(Step { down: true, ms: 26 }));
}

#[test]
fn cw_decoder_flushes_hand_timed_sos() {
    let mut decoder = Decoder::new(20);
    for (start, end) in [(0, 60), (120, 180), (240, 300)] {
        assert_eq!(decoder.edge(start, true), [None, None]);
        assert_eq!(decoder.edge(end, false), [None, None]);
    }
    assert_eq!(decoder.edge(480, true), [Some(Symbol::Character(b'S')), None]);
    decoder.edge(660, false);
    decoder.edge(720, true);
    decoder.edge(900, false);
    decoder.edge(960, true);
    decoder.edge(1140, false);
    assert_eq!(decoder.tick(1320), Some(Symbol::Character(b'O')));
    for (start, end) in [(1320, 1380), (1440, 1500), (1560, 1620)] {
        assert_eq!(decoder.edge(start, true), [None, None]);
        decoder.edge(end, false);
    }
    assert_eq!(decoder.tick(1680), None);
    assert_eq!(decoder.tick(1800), Some(Symbol::Character(b'S')));
    assert_eq!(decoder.tick(2040), None);
}

#[test]
fn cw_decoder_distinguishes_letter_and_word_gaps() {
    let mut decoder = Decoder::new(20);
    decoder.edge(0, true);
    decoder.edge(60, false);
    assert_eq!(decoder.edge(240, true), [Some(Symbol::Character(b'E')), None]);
    decoder.edge(420, false);
    assert_eq!(decoder.edge(840, true), [Some(Symbol::Character(b'T')), Some(Symbol::Character(b' '))]);
    decoder.edge(900, false);
    assert_eq!(decoder.tick(1080), Some(Symbol::Character(b'E')));
    assert_eq!(decoder.tick(1320), None);
}

#[test]
fn cw_decoder_orders_boundary_events_and_handles_rollover() {
    let mut decoder = Decoder::new(20);
    decoder.edge(u32::MAX - 29, true);
    decoder.edge(u32::MAX - 19, true);
    decoder.edge(30, false);
    decoder.edge(31, false);
    assert_eq!(decoder.edge(450, true), [Some(Symbol::Character(b'E')), Some(Symbol::Character(b' '))]);
    decoder.edge(630, false);
    assert_eq!(decoder.tick(810), Some(Symbol::Character(b'T')));
    assert_eq!(decoder.edge(1050, true), [None, Some(Symbol::Character(b' '))]);
    decoder.reset();
    decoder.edge(1110, false);
    assert_eq!(decoder.tick(1290), None);

    decoder.edge(u32::MAX - 89, true);
    decoder.edge(u32::MAX - 29, false);
    assert_eq!(decoder.tick(150), Some(Symbol::Character(b'E')));
}

#[test]
fn cw_decoder_bounds_patterns_and_recovers_after_invalid_marks() {
    let mut decoder = Decoder::new(20);
    for index in 0..32 {
        decoder.edge(index * 120, true);
        decoder.edge(index * 120 + 60, false);
    }
    assert_eq!(decoder.tick(3960), Some(Symbol::Unrecognized));
    decoder.edge(3960, true);
    decoder.edge(3961, false);
    assert_eq!(decoder.tick(4141), Some(Symbol::Unrecognized));
    decoder.edge(4141, true);
    decoder.edge(4201, false);
    assert_eq!(decoder.tick(4381), Some(Symbol::Character(b'E')));
}

#[test]
fn cw_codec_round_trips_every_callsign_symbol() {
    let input = "abcdefghijklmnopqrstuvwxyz0123456789/";
    let mut decoder = Decoder::new(20);
    let mut expected = input.bytes().map(|byte| byte.to_ascii_uppercase());
    let mut now = 0;
    for step in Encoder::new(input, 20).ok().unwrap() {
        for symbol in decoder.edge(now, step.down).into_iter().flatten() {
            assert_eq!(Some(symbol), expected.next().map(Symbol::Character));
        }
        now += u32::from(step.ms);
    }
    decoder.edge(now, false);
    assert_eq!(decoder.tick(now + 180), expected.next().map(Symbol::Character));
    assert_eq!(expected.next(), None);
}

use KeyerMode::{IambicA, IambicB};

/// UI input at the timestamp is delivered before the periodic tick.
fn fixture(wpm: u16, mode: KeyerMode, inputs: &[(u32, u8)], expected: &[(u32, bool)]) {
    let mut keyer = IambicKeyer::new(wpm, mode, false);
    let mut inputs = inputs.iter().copied().peekable();
    let mut edges = expected.iter().copied();
    let end = expected.last().unwrap().0 + 1200;
    for now in 0..=end {
        while let Some((_, mask)) = inputs.next_if(|&(t, _)| t == now) {
            if let Some(edge) = keyer.set_paddles(mask & 1 != 0, mask & 2 != 0, now) {
                assert_eq!(edges.next(), Some((now, edge)), "{mode:?}, paddle at {now}");
            }
        }
        if let Some(edge) = keyer.tick(now) {
            assert_eq!(edges.next(), Some((now, edge)), "{mode:?}, tick at {now}");
        }
    }
    assert_eq!(inputs.next(), None);
    assert_eq!(edges.next(), None);
}

#[test]
fn cw_paddle_taps_during_mark_and_space() {
    let dit = [(0, true), (60, false)];
    let dit_dah = [(0, true), (60, false), (120, true), (300, false)];
    for mode in [IambicA, IambicB] {
        fixture(20, mode, &[(0, 1), (20, 0)], &dit);
        fixture(20, mode, &[(0, 1), (20, 0), (30, 2), (40, 0)], &dit_dah);
        fixture(20, mode, &[(0, 1), (20, 0), (80, 2), (90, 0)], &dit_dah);
        fixture(20, mode, &[(0, 1), (80, 3), (85, 1), (90, 0)], &dit_dah);
        fixture(20, mode, &[(0, 1), (30, 2), (40, 0)], &dit_dah);
        fixture(20, mode, &[(0, 1), (30, 0), (30, 2), (40, 0)], &dit_dah);
    }
}

#[test]
fn cw_squeeze_release_in_mark_gap_and_at_deadline() {
    let dit = [(0, true), (60, false)];
    let dit_dah = [(0, true), (60, false), (120, true), (300, false)];
    let dit_dah_dit = [(0, true), (60, false), (120, true), (300, false), (360, true), (420, false)];
    for inputs in [&[(0, 1), (30, 3), (40, 1), (50, 0)][..], &[(0, 3), (90, 0)][..]] {
        fixture(20, IambicA, inputs, &dit);
        fixture(20, IambicB, inputs, &dit_dah);
    }
    for inputs in [&[(0, 3), (120, 0)][..], &[(0, 1), (0, 3), (120, 0)][..]] {
        fixture(20, IambicA, inputs, &dit_dah);
        fixture(20, IambicB, inputs, &dit_dah_dit);
    }
    fixture(20, IambicA, &[(0, 2), (0, 3), (240, 0)], &[(0, true), (180, false), (240, true), (300, false)]);
    fixture(20, IambicB, &[(0, 2), (0, 3), (240, 0)], &[(0, true), (180, false), (240, true), (300, false), (360, true), (540, false)]);
    // Mode A forgets the squeeze once. A fresh opposite tap survives a repeated neutral sample.
    fixture(20, IambicA, &[(0, 3), (30, 0), (40, 2), (50, 0), (55, 0)], &dit_dah);
}

#[test]
fn cw_fractional_speed_edges_and_idle_restart() {
    for mode in [IambicA, IambicB] {
        fixture(5, mode, &[(0, 1), (500, 0)], &[(0, true), (240, false), (480, true), (720, false)]);
        fixture(45, mode, &[(0, 1), (165, 0), (300, 1), (305, 0)],
                &[(0, true), (26, false), (53, true), (80, false), (106, true), (133, false), (160, true), (186, false), (300, true), (326, false)]);
    }
    let mut cursor = EncoderCursor::new(45);
    for (down, ms) in [(true, 26), (false, 27), (true, 27), (false, 26), (true, 27), (false, 27), (true, 26), (false, 80), (true, 80), (false, 187), (true, 27)] {
        assert_eq!(cursor.next(b"  Ht E "), Some(Step { down, ms }));
    }
    assert_eq!(cursor.next(b"  Ht E "), None);
    let mut cursor = EncoderCursor::new(45);
    assert_eq!(cursor.next(b"I"), Some(Step { down: true, ms: 26 }));
    cursor.reset_remainder();
    assert_eq!(cursor.next(b"I"), Some(Step { down: false, ms: 26 }));
}

#[test]
fn cw_late_poll_and_wrap_preserve_full_phases() {
    let mut keyer = IambicKeyer::new(45, IambicB, false);
    assert_eq!(keyer.wake_ms(0), u32::MAX);
    assert_eq!(keyer.set_paddles(true, false, u32::MAX - 10), Some(true));
    assert_eq!(keyer.wake_ms(u32::MAX - 10), 26);
    assert_eq!(keyer.wake_ms(15), 1);
    assert_eq!(keyer.tick(14), None);
    assert_eq!(keyer.tick(15), Some(false));
    assert_eq!(keyer.tick(41), None);
    assert_eq!(keyer.tick(42), Some(true));
    assert_eq!(keyer.tick(300), Some(false)); // overdue mark ends now
    assert_eq!(keyer.tick(300), None);
    assert_eq!(keyer.tick(325), None);
    assert_eq!(keyer.tick(326), Some(true));
    assert_eq!(keyer.tick(353), Some(false));
    assert_eq!(keyer.tick(500), Some(true)); // overdue space ends now
    assert_eq!(keyer.tick(525), None);
    assert_eq!(keyer.tick(526), Some(false));
}

#[test]
fn cw_reset_drops_pending_edges_and_restores_initial_fraction() {
    for reset_in_gap in [false, true] {
        let mut keyer = IambicKeyer::new(45, IambicB, true);
        assert_eq!(keyer.set_paddles(true, false, 0), Some(true)); // swapped to dah
        assert_eq!(keyer.set_paddles(true, true, 20), None);
        assert_eq!(keyer.set_paddles(false, false, 30), None);
        if reset_in_gap {
            assert_eq!(keyer.tick(80), Some(false));
        }
        keyer.reset();
        assert_eq!(keyer.tick(1200), None);
        assert_eq!(keyer.set_paddles(false, true, 1300), Some(true));
        assert_eq!(keyer.tick(1326), Some(false));
    }
    fixture(20, KeyerMode::Straight, &[(0, 1), (20, 3), (90, 2), (100, 0)], &[(0, true), (100, false)]);
}

#[test]
fn cw_decoder_fractional_thresholds_and_long_gap() {
    for (ms, symbol) in [(13, Symbol::Unrecognized), (14, Symbol::Character(b'E')),
                         (53, Symbol::Character(b'E')), (54, Symbol::Character(b'T')),
                         (106, Symbol::Character(b'T')), (107, Symbol::Unrecognized)] {
        let mut decoder = Decoder::new(45);
        decoder.edge(0, true);
        decoder.edge(ms, false);
        assert_eq!(decoder.tick(ms + 53), None);
        assert_eq!(decoder.tick(ms + 54), Some(symbol));
    }
    for (gap, space) in [(133, None), (134, Some(Symbol::Character(b' '))), (u32::MAX - 26, Some(Symbol::Character(b' ')))] {
        let mut decoder = Decoder::new(45);
        decoder.edge(0, true);
        decoder.edge(26, false);
        assert_eq!(decoder.edge(26 + gap, true), [Some(Symbol::Character(b'E')), space]);
    }
}
