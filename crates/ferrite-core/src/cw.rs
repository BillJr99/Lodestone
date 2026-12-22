//! Allocation-free Morse timing for messages and timestamped key edges.

pub const CW_WPM_MIN: u16 = 5;
pub const CW_WPM_MAX: u16 = 45;
pub const CW_WPM_DEFAULT: u16 = 20;

#[derive(Clone, Copy, Debug)]
struct Timing {
    wpm: u8,
    remainder: u8,
}

impl Timing {
    fn new(wpm: u16) -> Self {
        Self { wpm: wpm.clamp(CW_WPM_MIN, CW_WPM_MAX) as u8, remainder: 0 }
    }

    fn duration(&mut self, units: u16) -> u16 {
        let total = u16::from(self.remainder) + 1200 * units;
        self.remainder = (total % u16::from(self.wpm)) as u8;
        total / u16::from(self.wpm)
    }
}

/// One dit at `wpm` (PARIS: 1200 / wpm ms).
pub const fn dit_ms(wpm: u16) -> u16 {
    1200 / if wpm == 0 { 1 } else { wpm }
}

/// Morse for A-Z, 0-9 and / (the callsign's characters), as dits (1) and dahs (3) packed from the low bits: each
/// element 2 bits (1 dit, 3 dah, 0 end).
pub(crate) fn morse(c: u8) -> u16 {
    const LETTERS: [&[u8]; 26] = [
        b".-", b"-...", b"-.-.", b"-..", b".", b"..-.", b"--.", b"....", b"..", b".---", b"-.-", b".-..", b"--",
        b"-.", b"---", b".--.", b"--.-", b".-.", b"...", b"-", b"..-", b"...-", b".--", b"-..-", b"-.--", b"--..",
    ];
    const DIGITS: [&[u8]; 10] =
        [b"-----", b".----", b"..---", b"...--", b"....-", b".....", b"-....", b"--...", b"---..", b"----."];
    let pat: &[u8] = match c.to_ascii_uppercase() {
        b'A'..=b'Z' => LETTERS[(c.to_ascii_uppercase() - b'A') as usize],
        b'0'..=b'9' => DIGITS[(c - b'0') as usize],
        b'/' => b"-..-.",
        _ => return 0,
    };
    pat.iter().rev().fold(0, |acc, &e| acc << 2 | if e == b'-' { 3 } else { 1 })
}

/// One mark or gap in an encoded message.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Step {
    pub down: bool,
    pub ms: u16,
}

/// The first unsupported character in the message.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Unsupported {
    pub offset: usize,
    pub character: char,
}

/// A validated message borrowed from the caller. ASCII spaces separate words.
/// Runs of spaces count as one separator. Leading and trailing spaces are ignored.
pub struct Encoder<'a> {
    text: &'a [u8],
    cursor: EncoderCursor,
}

impl<'a> Encoder<'a> {
    pub fn new(text: &'a str, wpm: u16) -> Result<Self, Unsupported> {
        for (offset, character) in text.char_indices() {
            if character != ' ' && (!character.is_ascii() || morse(character as u8) == 0) {
                return Err(Unsupported { offset, character });
            }
        }
        Ok(Self { text: text.as_bytes(), cursor: EncoderCursor::new(wpm) })
    }
}

impl Iterator for Encoder<'_> {
    type Item = Step;

    fn next(&mut self) -> Option<Self::Item> {
        self.cursor.next(self.text)
    }
}

/// Playback position for callers that own their validated message.
#[derive(Clone, Copy, Debug)]
pub struct EncoderCursor {
    pos: usize,
    left: u16,
    gap: u8,
    timing: Timing,
}

impl EncoderCursor {
    pub fn new(wpm: u16) -> Self {
        Self { pos: 0, left: 0, gap: 0, timing: Timing::new(wpm) }
    }

    pub fn reset_remainder(&mut self) {
        self.timing.remainder = 0;
    }

    /// Pass the same validated byte slice throughout a message.
    pub fn next(&mut self, text: &[u8]) -> Option<Step> {
        if self.gap != 0 {
            let units = core::mem::take(&mut self.gap);
            return Some(Step { down: false, ms: self.timing.duration(u16::from(units)) });
        }
        if self.left == 0 {
            while text.get(self.pos) == Some(&b' ') {
                self.pos += 1;
            }
            self.left = morse(*text.get(self.pos)?);
            self.pos += 1;
        }

        let mark = self.left & 3;
        self.left >>= 2;
        if self.left != 0 {
            self.gap = 1;
        } else {
            let end = self.pos;
            while text.get(self.pos) == Some(&b' ') {
                self.pos += 1;
            }
            if self.pos < text.len() {
                self.gap = if end == self.pos { 3 } else { 7 };
            }
        }
        Some(Step { down: true, ms: self.timing.duration(mark) })
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum KeyerMode {
    Straight,
    IambicA,
    IambicB,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Phase {
    Idle,
    Mark,
    Space,
}

const DIT: u8 = 1;
const DAH: u8 = 2;
const BOTH: u8 = DIT | DAH;

/// Iambic paddle memory and mark/space scheduler on a wrapping millisecond clock.
/// Poll within half a clock cycle. A late poll advances one phase at its actual time.
#[derive(Clone, Copy, Debug)]
pub struct IambicKeyer {
    deadline: u32,
    timing: Timing,
    mode: KeyerMode,
    phase: Phase,
    swap: bool,
    held: u8,
    last: u8,
    pending: u8,
    squeeze: bool,
}

impl IambicKeyer {
    pub fn new(wpm: u16, mode: KeyerMode, swap: bool) -> Self {
        Self {
            deadline: 0,
            timing: Timing::new(wpm),
            mode,
            phase: Phase::Idle,
            swap,
            held: 0,
            last: 0,
            pending: 0,
            squeeze: false,
        }
    }

    pub fn reset(&mut self) {
        *self = Self::new(u16::from(self.timing.wpm), self.mode, self.swap);
    }

    fn start(&mut self, paddle: u8, now: u32) -> bool {
        self.phase = Phase::Mark;
        self.last = paddle;
        self.pending = 0;
        self.squeeze = self.held == BOTH;
        let units = if paddle == DAH { 3 } else { 1 };
        self.deadline = now.wrapping_add(u32::from(self.timing.duration(units)));
        true
    }

    pub fn set_paddles(&mut self, dit: bool, dah: bool, now: u32) -> Option<bool> {
        let (dit, dah) = if self.swap { (dah, dit) } else { (dit, dah) };
        let held = u8::from(dit) | (u8::from(dah) << 1);
        let old = self.held;
        let edge = self.tick(now);
        self.held = held;
        if self.mode == KeyerMode::Straight {
            return ((old == 0) != (held == 0)).then_some(held != 0);
        }
        if self.phase == Phase::Idle {
            return (held != 0).then(|| self.start(if dit { DIT } else { DAH }, now));
        }
        let pressed = held & !old;
        let opposite = BOTH ^ self.last;
        if pressed & opposite != 0 {
            self.pending = opposite;
        } else if self.phase == Phase::Space && pressed != 0 && self.pending == 0 {
            self.pending = pressed;
        }
        if self.phase == Phase::Mark && held == BOTH {
            self.squeeze = true;
        }
        if self.squeeze && held == 0 {
            self.squeeze = false;
            self.pending = if self.mode == KeyerMode::IambicB { opposite } else { 0 };
        }
        edge
    }

    /// Delay until the next mark transition or gap decision, in milliseconds.
    pub fn wake_ms(&self, now: u32) -> u32 {
        if self.phase == Phase::Idle {
            u32::MAX
        } else {
            (self.deadline.wrapping_sub(now) as i32).max(1) as u32
        }
    }

    pub fn tick(&mut self, now: u32) -> Option<bool> {
        if self.phase == Phase::Idle {
            return None;
        }
        let late = now.wrapping_sub(self.deadline) as i32;
        if late < 0 {
            return None;
        }
        if late > 0 {
            self.timing.remainder = 0;
        }
        if self.phase == Phase::Mark {
            self.phase = Phase::Space;
            self.deadline = now.wrapping_add(u32::from(self.timing.duration(1)));
            return Some(false);
        }
        let next = if self.held == BOTH {
            BOTH ^ self.last
        } else if self.pending != 0 {
            self.pending
        } else {
            self.held
        };
        if next == 0 {
            self.reset();
            return None;
        }
        Some(self.start(next, now))
    }
}

/// One decoded symbol. Spaces are emitted only when the next word starts.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Symbol {
    Character(u8),
    Unrecognized,
}

/// Incremental decoder for an ordered stream of key edges and periodic ticks.
/// Times are milliseconds on a wrapping clock. A measured interval must span less
/// than one full clock cycle. Reset the decoder when the stream is interrupted.
pub struct Decoder {
    wpm: u16,
    pressed_at: Option<u32>,
    released_at: Option<u32>,
    pattern: u16,
    elements: u8,
    invalid: bool,
}

impl Decoder {
    pub fn new(wpm: u16) -> Self {
        Self {
            wpm: wpm.clamp(CW_WPM_MIN, CW_WPM_MAX),
            pressed_at: None,
            released_at: None,
            pattern: 0,
            elements: 0,
            invalid: false,
        }
    }

    pub fn reset(&mut self) {
        self.pressed_at = None;
        self.released_at = None;
        self.pattern = 0;
        self.elements = 0;
        self.invalid = false;
    }

    // Compare elapsed milliseconds times WPM against the PARIS numerator.
    fn scaled(&self, elapsed: u32) -> u32 {
        elapsed.saturating_mul(u32::from(self.wpm))
    }

    /// Apply a key edge. Duplicate states are ignored. A press can finish the
    /// preceding character and emit a word separator in that order.
    pub fn edge(&mut self, now: u32, down: bool) -> [Option<Symbol>; 2] {
        if down {
            if self.pressed_at.is_some() {
                return [None, None];
            }
            let character = self.tick(now);
            // Five dots is halfway between the nominal letter and word gaps.
            let word_gap = self
                .released_at
                .take()
                .is_some_and(|last| self.scaled(now.wrapping_sub(last)) >= 6000);
            self.pressed_at = Some(now);
            return [character, word_gap.then_some(Symbol::Character(b' '))];
        }

        if let Some(start) = self.pressed_at.take() {
            let duration = self.scaled(now.wrapping_sub(start));
            if !(600..4800).contains(&duration) || self.elements == 5 {
                self.invalid = true;
            } else {
                let mark = if duration < 2400 { 1 } else { 3 };
                self.pattern |= mark << (2 * self.elements);
                self.elements += 1;
            }
            self.released_at = Some(now);
        }
        [None, None]
    }

    /// Finish a character after enough silence, including the last in a message.
    pub fn tick(&mut self, now: u32) -> Option<Symbol> {
        // Two dots is halfway between the nominal element and letter gaps.
        if !self.released_at.is_some_and(|last| self.scaled(now.wrapping_sub(last)) >= 2400)
            || (self.elements == 0 && !self.invalid)
        {
            return None;
        }

        let symbol = if self.invalid {
            None
        } else {
            (b'A'..=b'Z').chain(b'0'..=b'9').chain(core::iter::once(b'/')).find(|&c| morse(c) == self.pattern)
        };
        self.pattern = 0;
        self.elements = 0;
        self.invalid = false;
        Some(symbol.map_or(Symbol::Unrecognized, Symbol::Character))
    }
}

#[cfg(test)]
mod tests;
