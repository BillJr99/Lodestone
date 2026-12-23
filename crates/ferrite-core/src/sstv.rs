//! SSTV pictures in the SPI flash (SSTV-4, decisions 403 and 404): four slots past the bootloader's fonts, one to
//! send (Console writes it) and three received; each a header sector, then 320 x 256 RGB565 rows. Shared by the radio, the simulator and the host
//! tests, as Console's reader and writer follow the same layout.

use crate::layout::SSTV;

/// Slots, and the first received one (decision 404: one to send, three received, past the bootloader's fonts).
pub const SLOTS: u8 = 4;
pub const FIRST_RX: u8 = 1;
/// One slot: a header sector and 40 of pixels.
pub const SLOT_LEN: u32 = 41 * 4096;
pub const WIDTH: usize = 320;
pub const LINES: usize = 256;
pub const ROW_LEN: usize = WIDTH * 2;
/// The CRC-32 (ISO-HDLC, as the link's `DATA_READ` CRC and the layout header) of an erased slot: 41 sectors of 0xFF.
pub const ERASED_CRC: u32 = 0x56FC_74B1;
/// Where a slot's pixels start, from its header.
pub const PIXELS: u32 = 4096;
pub const HEADER_LEN: usize = 64;
const MAGIC: [u8; 4] = *b"SSTV";
const FORMAT: u8 = 1;

pub const KIND_RX: u8 = 1;
pub const KIND_SEND: u8 = 2;

const _: () = assert!(SSTV.start + SLOTS as u32 * SLOT_LEN <= SSTV.end);

pub const fn slot_addr(slot: u8) -> u32 {
    SSTV.start + slot as u32 * SLOT_LEN
}

/// Row `y` of a slot's picture.
pub const fn row_addr(slot: u8, y: u16) -> u32 {
    slot_addr(slot) + PIXELS + y as u32 * ROW_LEN as u32
}

/// Fill the four-row send cache. A failed read aborts the caller's picture and never
/// leaves partially read bytes tagged as a usable row.
pub fn prefetch_rows(wanted: &[u16], tags: &mut [u16; 4], mut read: impl FnMut(usize, u16) -> bool) -> bool {
    for &row in wanted {
        if tags.contains(&row) {
            continue;
        }
        let Some(slot) = tags.iter().position(|tag| !wanted.contains(tag)) else { return false };
        tags[slot] = u16::MAX;
        if !read(slot, row) {
            return false;
        }
        tags[slot] = row;
    }
    true
}

/// A picture's header (SSTV-4.3).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Header {
    pub kind: u8,
    /// The VIS code it came with (0: not received).
    pub vis: u8,
    pub complete: bool,
    /// Lines in it; None while it's being received.
    pub lines: Option<u16>,
    pub utc: u32,
    /// 10 Hz units; 0 none.
    pub freq: u32,
    pub name: [u8; 16],
    pub seq: u32,
}

impl Header {
    /// A received picture's header as it starts (lines and flags programmed at the end: [`Header::end`]).
    pub fn receiving(vis: u8, utc: u32, freq: u32, seq: u32) -> Header {
        Header { kind: KIND_RX, vis, complete: false, lines: None, utc, freq, name: [0; 16], seq }
    }

    pub fn encode(&self) -> [u8; HEADER_LEN] {
        let mut b = [0xFFu8; HEADER_LEN];
        b[0..4].copy_from_slice(&MAGIC);
        b[4] = FORMAT;
        b[5] = self.kind;
        b[6] = self.vis;
        b[7] = if self.complete { 0xFE } else { 0xFF };
        b[8..10].copy_from_slice(&(WIDTH as u16).to_le_bytes());
        b[10..12].copy_from_slice(&self.lines.unwrap_or(0xFFFF).to_le_bytes());
        b[12..16].copy_from_slice(&self.utc.to_le_bytes());
        b[16..20].copy_from_slice(&self.freq.to_le_bytes());
        b[20..36].copy_from_slice(&self.name);
        b[36..40].copy_from_slice(&self.seq.to_le_bytes());
        b
    }

    /// None for an empty slot (no magic) or another format.
    pub fn decode(b: &[u8; HEADER_LEN]) -> Option<Header> {
        if b[0..4] != MAGIC || b[4] != FORMAT {
            return None;
        }
        let u16_at = |i: usize| u16::from_le_bytes([b[i], b[i + 1]]);
        let u32_at = |i: usize| u32::from_le_bytes([b[i], b[i + 1], b[i + 2], b[i + 3]]);
        let lines = match u16_at(10) {
            0xFFFF => None,
            n => Some(n.min(LINES as u16)),
        };
        let mut name = [0u8; 16];
        name.copy_from_slice(&b[20..36]);
        for c in &mut name {
            if *c == 0xFF {
                *c = 0;
            }
        }
        Some(Header { kind: b[5], vis: b[6], complete: b[7] & 1 == 0, lines, utc: u32_at(12), freq: u32_at(16), name, seq: u32_at(36) })
    }

    /// The bytes programmed into the header when the picture ends (SSTV-4.4): its lines (offset 10) and, if it
    /// came whole, the complete flag (offset 7). NOR: they only clear bits of what was written at the start.
    pub fn end(lines: u16, complete: bool) -> [(u32, u8); 3] {
        let l = lines.to_le_bytes();
        [(7, if complete { 0xFE } else { 0xFF }), (10, l[0]), (11, l[1])]
    }
}

/// The slot the next received picture goes into: an empty received slot, else the oldest (SSTV-4.1); and the
/// sequence number it gets.
pub fn next_rx(headers: &[Option<Header>; SLOTS as usize]) -> (u8, u32) {
    let seq = headers.iter().flatten().filter(|h| h.kind == KIND_RX).map(|h| h.seq).max().map_or(1, |s| s.wrapping_add(1));
    let slot = (FIRST_RX..SLOTS)
        .find(|&s| headers[s as usize].is_none())
        .or_else(|| (FIRST_RX..SLOTS).min_by_key(|&s| headers[s as usize].map_or(0, |h| h.seq)))
        .unwrap_or(FIRST_RX);
    (slot, seq)
}

/// What the DSP task's decoder says, for the UI.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Event {
    /// A picture started (its VIS code).
    Start(u8),
    /// Line `y` is in the line ring at [`Event::Line::1`]: (y, ring index).
    Line(u16, u8),
    /// The picture ended: whole, or the signal went.
    End(bool),
}

/// The mode names by VIS code, for the screen.
pub fn mode_name(vis: u8) -> &'static str {
    match vis {
        8 => "Robot 36",
        44 => "Martin M1",
        40 => "Martin M2",
        60 => "Scottie S1",
        56 => "Scottie S2",
        76 => "Scottie DX",
        93 => "PD50",
        99 => "PD90",
        95 => "PD120",
        _ => "",
    }
}

/// A picture to send (SSTV-5): the mode's VIS code, the slot (or [`TEST_CARD`]), the callsign for the test card,
/// and the audio's peak.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Send {
    pub vis: u8,
    pub src: u8,
    pub call: [u8; 10],
    pub amp: i16,
}

/// [`Send::src`] for the test card (SSTV-6).
pub const TEST_CARD: u8 = 0xFF;

/// 5 x 7 glyphs for the test card: digits, capitals, '/' and '-' (a row a byte, bit 4 the left column).
static GLYPHS: [(u8, [u8; 7]); 39] = [
    (b'0', [0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E]),
    (b'1', [0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E]),
    (b'2', [0x0E, 0x11, 0x01, 0x02, 0x04, 0x08, 0x1F]),
    (b'3', [0x1F, 0x02, 0x04, 0x02, 0x01, 0x11, 0x0E]),
    (b'4', [0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02]),
    (b'5', [0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E]),
    (b'6', [0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E]),
    (b'7', [0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08]),
    (b'8', [0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E]),
    (b'9', [0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C]),
    (b'A', [0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11]),
    (b'B', [0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E]),
    (b'C', [0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E]),
    (b'D', [0x1C, 0x12, 0x11, 0x11, 0x11, 0x12, 0x1C]),
    (b'E', [0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F]),
    (b'F', [0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10]),
    (b'G', [0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F]),
    (b'H', [0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11]),
    (b'I', [0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E]),
    (b'J', [0x07, 0x02, 0x02, 0x02, 0x02, 0x12, 0x0C]),
    (b'K', [0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11]),
    (b'L', [0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F]),
    (b'M', [0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11]),
    (b'N', [0x11, 0x11, 0x19, 0x15, 0x13, 0x11, 0x11]),
    (b'O', [0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E]),
    (b'P', [0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10]),
    (b'Q', [0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D]),
    (b'R', [0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11]),
    (b'S', [0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E]),
    (b'T', [0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04]),
    (b'U', [0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E]),
    (b'V', [0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04]),
    (b'W', [0x11, 0x11, 0x11, 0x15, 0x15, 0x15, 0x0A]),
    (b'X', [0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11]),
    (b'Y', [0x11, 0x11, 0x11, 0x0A, 0x04, 0x04, 0x04]),
    (b'Z', [0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F]),
    (b'/', [0x01, 0x01, 0x02, 0x04, 0x08, 0x10, 0x10]),
    (b'-', [0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00]),
    (b' ', [0; 7]),
];

fn glyph(c: u8) -> [u8; 7] {
    let c = c.to_ascii_uppercase();
    GLYPHS.iter().find(|g| g.0 == c).map_or([0; 7], |g| g.1)
}

/// Whether text at (x0, y0), `scale` pixels a dot (6 dots a character), covers (x, y).
fn text_at(text: &[u8], x0: i32, y0: i32, scale: i32, x: i32, y: i32) -> bool {
    let (dx, dy) = (x - x0, y - y0);
    if dx < 0 || dy < 0 || dy >= 7 * scale {
        return false;
    }
    let (ci, col) = ((dx / scale) / 6, (dx / scale) % 6);
    if ci as usize >= text.len() || col == 5 {
        return false;
    }
    glyph(text[ci as usize])[(dy / scale) as usize] >> (4 - col) & 1 != 0
}

/// The test card (SSTV-6), 320 x 256: colour bars over the top, the callsign large in white on black, "LODESTONE"
/// and a grey ramp under it. `call` is 0-padded ("NO CALL" when empty).
/// The test card's tables: named statics, as the DSP task reads them for every sample (slowcheck).
static BARS: [(u8, u8, u8); 8] = [(255, 255, 255), (255, 255, 0), (0, 255, 255), (0, 255, 0), (255, 0, 255), (255, 0, 0), (0, 0, 255), (0, 0, 0)];
static NO_CALL: [u8; 7] = *b"NO CALL";
static WORDMARK: [u8; 9] = *b"LODESTONE";

pub fn test_card(x: usize, y: usize, call: &[u8]) -> (u8, u8, u8) {
    let (xi, yi) = (x as i32, y as i32);
    match y {
        0..=63 => BARS[x * 8 / WIDTH],
        64..=191 => {
            let n = call.iter().position(|&c| c == 0).unwrap_or(call.len());
            let call: &[u8] = if n == 0 { &NO_CALL } else { &call[..n] };
            // as big as fits: 6 dots a character at up to 6 pixels a dot
            let scale = (WIDTH as i32 - 16) / (6 * call.len() as i32).max(1);
            let scale = scale.clamp(2, 6);
            let w = call.len() as i32 * 6 * scale - scale;
            if text_at(call, (WIDTH as i32 - w) / 2, 80, scale, xi, yi) {
                return (255, 255, 255);
            }
            let f = &WORDMARK;
            if text_at(f, (WIDTH as i32 - (f.len() as i32 * 18 - 3)) / 2, 160, 3, xi, yi) {
                return (255, 140, 0);
            }
            (0, 0, 0)
        }
        _ => {
            let v = (x * 255 / (WIDTH - 1)) as u8;
            (v, v, v)
        }
    }
}

/// One radio observation. An absent route has no slot, sample ID, or carrier.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct WatchSample(pub u32);

impl WatchSample {
    pub const ABSENT: Self = Self(15);
    pub fn adc_slot(self) -> u8 { self.0 as u8 & 3 }
    pub fn slot(self) -> u8 { (self.0 >> 2) as u8 & 3 }
    pub fn epoch(self) -> u8 { (self.0 >> 4) as u8 }
    pub fn id(self) -> u8 { (self.0 >> 12) as u8 }
    pub fn carrier(self) -> Option<bool> {
        match self.0 >> 20 { 1 => Some(false), 2 => Some(true), _ => None }
    }
    pub fn absent(self) -> Self {
        Self(15 | (self.epoch().wrapping_add((self.adc_slot() < 3) as u8) as u32) << 4)
    }
}

#[derive(Clone, Copy)]
pub struct RouteFacts {
    pub active: u8,
    pub audio: Option<u8>,
    pub audio_chip: Option<u8>,
    pub decode_chip: Option<u8>,
    pub normal: bool,
    pub monitor: bool,
    pub exclusive: bool,
    /// A fresh physical quiet reading on the selected receiver, with no fallback or mute requested.
    pub rearm_only: bool,
    pub carrier: Option<bool>,
}

/// The caller checks the sampled chip's tuned tuple against the final frequency.
pub fn qualify_watch_sample(prev: WatchSample, changed: bool, last_id: u8, f: RouteFacts) -> WatchSample {
    if f.active >= 3 || f.monitor || f.exclusive { return prev.absent(); }
    if f.rearm_only && f.audio.is_none() && f.audio_chip.is_none() && f.decode_chip.is_none() && f.carrier == Some(false) {
        // A closed squelch has no audio route. Keep this observation separate
        // from normal audio: it may rearm an idle hunt, never retain a lease.
        let epoch = prev.epoch().wrapping_add(u8::from(changed || prev.slot() < 3 || prev.adc_slot() != f.active));
        let id = last_id.wrapping_add(1).max(1);
        return WatchSample(u32::from(f.active) | (3 << 2) | (u32::from(epoch) << 4) | (u32::from(id) << 12) | (1 << 20));
    }
    if f.audio != Some(f.active) || f.audio_chip.is_none() || f.audio_chip != f.decode_chip
        || !f.normal || f.carrier.is_none() {
        return prev.absent();
    }
    let epoch = prev.epoch().wrapping_add(u8::from(changed)).wrapping_add(u8::from(prev.slot() != f.active));
    let sample = last_id.wrapping_add(1).max(1);
    let slot = u32::from(f.active);
    WatchSample(slot | (slot << 2) | (u32::from(epoch) << 4) | (u32::from(sample) << 12)
        | ((if f.carrier == Some(true) { 2 } else { 1 }) << 20))
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
#[repr(u8)]
pub enum Owner { #[default] Off, Manual, Watch }

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Lease { pub owner: Owner, pub generation: u8 }

/// The queue shares the four rows with the arena. Tickets also detect a row
/// overwritten by a later line in the very same picture.
pub enum RowAccess { Place, Take }
pub fn ring_row(tags: &mut [u8; 4], access: RowAccess, ticket: u8, tag: u8, next: u8) -> Option<usize> {
    let index = usize::from(ticket & 3);
    match access {
        RowAccess::Place => tags[index] = tag,
        RowAccess::Take if tags[index] != tag || !(1..=4).contains(&(next.wrapping_sub(ticket) & 15)) => return None,
        RowAccess::Take => {}
    }
    Some(index)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn watch_rejects_unqualified_routes() {
        let f = RouteFacts { active: 1, audio: Some(1), audio_chip: Some(0), decode_chip: Some(0),
            normal: true, monitor: false, exclusive: false, rearm_only: false, carrier: Some(true) };
        let first = qualify_watch_sample(WatchSample::ABSENT, false, 0, f);
        assert_eq!((first.slot(),first.id(),first.carrier()), (1,1,Some(true)));
        let second = qualify_watch_sample(first, false, first.id(), f);
        assert_eq!((second.epoch(),second.id()), (first.epoch(),2));
        for invalid in [RouteFacts { audio: Some(0), ..f }, RouteFacts { decode_chip: Some(1), ..f },
            RouteFacts { audio_chip: None, ..f }, RouteFacts { monitor: true, ..f },
            RouteFacts { normal: false, ..f }, RouteFacts { exclusive: true, ..f }, RouteFacts { carrier: None, ..f }] {
            let absent = qualify_watch_sample(second, false, second.id(), invalid);
            assert_eq!((absent.slot(),absent.id(),absent.carrier()), (3,0,None));
            let returned = qualify_watch_sample(absent, false, second.id(), f);
            assert_ne!(returned.epoch(), second.epoch());
        }
        assert_ne!(qualify_watch_sample(second, true, second.id(), f).epoch(), second.epoch());
    }

    #[test]
    fn sstv_watch_discards_stale_generation_events() {
        let mut tags = [0;4];
        assert_eq!(ring_row(&mut tags, RowAccess::Place, 0, 0x10, 0), Some(0));
        assert_eq!(ring_row(&mut tags, RowAccess::Place, 4, 0x21, 4), Some(0));
        assert_eq!(ring_row(&mut tags, RowAccess::Take, 0, 0x10, 5), None);
        assert_eq!(ring_row(&mut tags, RowAccess::Take, 0, 0x21, 5), None);
        assert_eq!(ring_row(&mut tags, RowAccess::Take, 4, 0x21, 5), Some(0));
    }

    #[test]
    fn sstv_4_3_header_round_trip() {
        let mut h = Header::receiving(44, 1_700_000_000, 14_580_000, 7);
        h.name[..4].copy_from_slice(b"ISS!");
        let b = h.encode();
        assert_eq!(&b[0..4], b"SSTV");
        assert_eq!(b[7], 0xFF);
        assert_eq!(&b[10..12], &[0xFF, 0xFF]);
        assert_eq!(Header::decode(&b), Some(h));
        // the end, programmed over it
        let mut e = b;
        for (at, v) in Header::end(256, true) {
            e[at as usize] &= v;
        }
        let d = Header::decode(&e).unwrap();
        assert_eq!((d.lines, d.complete), (Some(256), true));
        assert_eq!(Header::decode(&[0xFF; HEADER_LEN]), None, "an erased slot is empty");
    }

    #[test]
    fn sstv_4_1_next_slot() {
        let mut hs = [None; SLOTS as usize];
        hs[0] = Some(Header { kind: KIND_SEND, ..Header::receiving(0, 0, 0, 0) });
        assert_eq!(next_rx(&hs), (1, 1));
        for (s, q) in [(1, 5), (2, 9), (3, 3)] {
            hs[s] = Some(Header::receiving(8, 0, 0, q));
        }
        assert_eq!(next_rx(&hs), (3, 10), "the oldest, the next number");
        hs[2] = None;
        assert_eq!(next_rx(&hs).0, 2, "an empty one first");
    }

    #[test]
    fn sstv_6_test_card() {
        let call = *b"VA7XYZ\0\0\0\0";
        assert_eq!(test_card(0, 0, &call), (255, 255, 255));
        assert_eq!(test_card(319, 10, &call), (0, 0, 0));
        // some of the callsign is white in the middle band
        let lit = (64..192).flat_map(|y| (0..WIDTH).map(move |x| (x, y))).filter(|&(x, y)| test_card(x, y, &call) == (255, 255, 255)).count();
        assert!(lit > 2000, "{lit}");
        assert_eq!(test_card(0, 255, &call), (0, 0, 0));
        assert_eq!(test_card(319, 255, &call), (255, 255, 255));
        let empty = [0u8; 10];
        assert!((64..192).any(|y| (0..WIDTH).any(|x| test_card(x, y, &empty) == (255, 255, 255))), "NO CALL");
    }

    #[test]
    fn sstv_4_4_erased_crc() {
        let mut c = 0xFFFF_FFFFu32;
        for _ in 0..SLOT_LEN {
            c ^= 0xFF;
            for _ in 0..8 {
                c = if c & 1 != 0 { (c >> 1) ^ 0xEDB8_8320 } else { c >> 1 };
            }
        }
        assert_eq!(!c, ERASED_CRC);
    }

    #[test]
    fn sstv_4_slots_fit() {
        // decision 404: past the bootloader's fonts, inside the SSTV region
        assert_eq!(slot_addr(0), crate::layout::BOOT_FONTS.end);
        assert!(slot_addr(SLOTS - 1) + SLOT_LEN <= SSTV.end);
        assert_eq!(row_addr(1, 255) + ROW_LEN as u32, slot_addr(2));
        for s in 0..SLOTS {
            assert!(crate::layout::writable(slot_addr(s), SLOT_LEN), "slot {s}");
        }
    }
}

#[cfg(test)]
#[test]
fn pd120_read_failure_aborts() {
    use crate::usstv::{mode::map_row, Mode};

    let mode = Mode::by_vis(95).unwrap();
    let mapped = |frame| {
        let (y, _) = mode.source_rows(frame);
        [0, 1, 2, 3].map(|n| map_row(y + n, mode.logical_lines(), 248))
    };
    let mut tags = [u16::MAX; 4];
    assert!(prefetch_rows(&mapped(0), &mut tags, |_, _| true));
    let wanted = mapped(101);
    let mut requested = 0;
    assert!(!prefetch_rows(&wanted, &mut tags, |_, row| {
        requested += 1;
        row != 102
    }));
    assert_eq!(requested, 2);
    assert!(tags.contains(&101));
    assert!(!tags.contains(&102), "a failed read cannot become a hit");
}
