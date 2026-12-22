//! B receiver activity and repeater candidates. No allocation or I/O in the sample path.

use crate::chan::{Channel, ChannelStore, FLAG_IMPORTED};
use crate::slot::{SlotCfg, SQ_GLOBAL};
use crate::Slot;
use ferrite_core::freq::Freq10;
use ferrite_core::msg::SlotLive;

pub const B: u8 = 1;
pub const CAP: usize = 8;
pub const SCRATCH: usize = 3;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct Hit {
    pub freq: Freq10,
    pub tone: u16,
    pub peak: i16,
    pub count: u8,
}

impl Hit {
    pub const EMPTY: Self = Self { freq: 0, tone: 0, peak: 0, count: 0 };
}

/// 7-byte packed hit: 27b freq + 14b tone + 7b peak (-140..=-13 dBm) + 8b count.
#[derive(Clone, Copy, Default, PartialEq, Eq, Hash)]
struct PackedHit([u8; 7]);

impl crate::screens::shared::MixIn for PackedHit {
    fn mix(&self, m: crate::screens::shared::Mix) -> crate::screens::shared::Mix {
        m.b(&self.0)
    }
}

impl PackedHit {
    const EMPTY: Self = Self([0; 7]);

    fn pack(h: Hit) -> Self {
        if h.freq == 0 {
            return Self::EMPTY;
        }
        let f = u64::from(h.freq & 0x07FF_FFFF);
        let t = u64::from((h.tone & 0x0FFF) | ((h.tone >> 2) & 0x3000));
        let p = u64::from((h.peak.clamp(-140, -13) + 140) as u8 & 0x7F);
        let c = u64::from(h.count);
        let word = f | (t << 27) | (p << 41) | (c << 48);
        let b = word.to_le_bytes();
        Self([b[0], b[1], b[2], b[3], b[4], b[5], b[6]])
    }

    fn unpack(self) -> Hit {
        let mut b = [0u8; 8];
        b[..7].copy_from_slice(&self.0);
        let word = u64::from_le_bytes(b);
        let freq = (word & 0x07FF_FFFF) as Freq10;
        if freq == 0 {
            return Hit::EMPTY;
        }
        let t = ((word >> 27) & 0x3FFF) as u16;
        let tone = (t & 0x0FFF) | ((t & 0x3000) << 2);
        let peak = (((word >> 41) & 0x7F) as i16) - 140;
        let count = ((word >> 48) & 0xFF) as u8;
        Hit { freq, tone, peak, count }
    }
}

/// The saved B VFO while a receive-only recall temporarily owns its live state (16 bytes).
#[derive(Clone, Copy, Default)]
pub(crate) struct PreviewBase {
    vfo: Freq10,
    offset: i32,
    rx_tone: u16,
    tx_tone: u16,
    flags: u32,
}

const FLAG_NARROW: u32 = 1 << 3;
const FLAG_BUSY: u32 = 1 << 14;
const FLAG_REVERSE: u32 = 1 << 15;
const FLAG_SPLIT: u32 = 1 << 16;
const FLAG_VFO_MODE: u32 = 1 << 17;
const FLAG_PREVIEW: u32 = 1 << 18;
const FLAG_ACTIVE: u32 = 1 << 19;

impl PreviewBase {
    const fn empty() -> Self {
        Self { vfo: 0, offset: 0, rx_tone: 0, tx_tone: 0, flags: 0 }
    }

    fn pack_slot(slot: &Slot, active_bit: u32) -> Self {
        let c = &slot.cfg;
        let flags = u32::from(c.mode & 7)
            | if c.narrow { FLAG_NARROW } else { 0 }
            | (u32::from(c.power & 3) << 4)
            | (u32::from(c.step & 0xF) << 6)
            | (u32::from(c.squelch.min(SQ_GLOBAL) & 0xF) << 10)
            | if c.busy != 0 { FLAG_BUSY } else { 0 }
            | if c.reverse { FLAG_REVERSE } else { 0 }
            | if c.split { FLAG_SPLIT } else { 0 }
            | if slot.vfo_mode { FLAG_VFO_MODE } else { 0 }
            | FLAG_PREVIEW
            | active_bit;
        Self { vfo: slot.vfo, offset: c.offset, rx_tone: c.rx_tone, tx_tone: c.tx_tone, flags }
    }

    pub(crate) fn vfo(self) -> Freq10 {
        self.vfo
    }

    pub(crate) fn vfo_mode(self) -> bool {
        self.flags & FLAG_VFO_MODE != 0
    }

    pub(crate) fn cfg(self) -> SlotCfg {
        SlotCfg {
            mode: (self.flags & 7) as u8,
            narrow: self.flags & FLAG_NARROW != 0,
            rx_tone: self.rx_tone,
            tx_tone: self.tx_tone,
            offset: self.offset,
            power: ((self.flags >> 4) & 3) as u8,
            step: ((self.flags >> 6) & 0xF) as u8,
            squelch: ((self.flags >> 10) & 0xF) as u8,
            busy: u8::from(self.flags & FLAG_BUSY != 0),
            reverse: self.flags & FLAG_REVERSE != 0,
            split: self.flags & FLAG_SPLIT != 0,
        }
    }

    pub fn restore(self, slot: &mut Slot) {
        slot.vfo_mode = self.vfo_mode();
        slot.vfo = self.vfo;
        slot.cfg = self.cfg();
    }
}

pub struct Tracking {
    hits: [PackedHit; CAP],
    scratch: [PackedHit; SCRATCH],
    preview: PreviewBase,
}

impl Default for Tracking {
    fn default() -> Self {
        Self::new()
    }
}

impl Tracking {
    pub const fn new() -> Self {
        Self { hits: [PackedHit::EMPTY; CAP], scratch: [PackedHit::EMPTY; SCRATCH], preview: PreviewBase::empty() }
    }

    pub fn hit(&self, i: usize) -> Hit {
        self.hits.get(i).copied().unwrap_or(PackedHit::EMPTY).unpack()
    }

    pub fn set_hit(&mut self, i: usize, hit: Hit) {
        if let Some(slot) = self.hits.get_mut(i) {
            *slot = PackedHit::pack(hit);
        }
    }

    pub fn scratch(&self, i: usize) -> Hit {
        self.scratch.get(i).copied().unwrap_or(PackedHit::EMPTY).unpack()
    }

    pub fn set_scratch(&mut self, i: usize, hit: Hit) {
        if let Some(slot) = self.scratch.get_mut(i) {
            *slot = PackedHit::pack(hit);
        }
    }

    pub fn set_tone_for_freq(&mut self, f: Freq10, tone: u16) {
        if f == 0 {
            return;
        }
        for arr in [&mut self.hits[..], &mut self.scratch[..]] {
            for entry in arr {
                let mut h = entry.unpack();
                if h.freq == f {
                    h.tone = tone;
                    *entry = PackedHit::pack(h);
                }
            }
        }
    }

    pub(crate) fn state_hash_into(&self, mix: crate::screens::shared::Mix) -> crate::screens::shared::Mix {
        mix.all(&self.hits).all(&self.scratch).h(&self.has_preview())
    }

    pub(crate) fn has_preview(&self) -> bool {
        self.preview.flags & FLAG_PREVIEW != 0
    }

    pub(crate) fn preview_base(&self) -> Option<PreviewBase> {
        self.has_preview().then_some(self.preview)
    }

    pub(crate) fn set_preview_slot(&mut self, slot: &Slot) {
        self.preview = PreviewBase::pack_slot(slot, self.preview.flags & FLAG_ACTIVE);
    }

    pub(crate) fn clear_preview(&mut self) {
        self.preview = PreviewBase { flags: self.preview.flags & FLAG_ACTIVE, ..PreviewBase::empty() };
    }

    pub(crate) fn take_preview(&mut self) -> Option<PreviewBase> {
        let base = self.preview_base()?;
        self.clear_preview();
        Some(base)
    }

    pub fn observe(&mut self, live: &SlotLive) {
        let f = live.freq;
        if f == 0 || !(live.carrier && (!live.scanning || live.held)) {
            self.preview.flags &= !FLAG_ACTIVE;
            return;
        }
        let active = self.preview.flags & FLAG_ACTIVE != 0;
        let first = self.hits[0].unpack();
        if active && first.freq == f {
            let mut hit = first;
            hit.peak = hit.peak.max(live.rssi);
            if live.heard_tone != 0 {
                hit.tone = live.heard_tone;
            }
            self.hits[0] = PackedHit::pack(hit);
            return;
        }
        self.preview.flags |= FLAG_ACTIVE;
        let previous = self.hits.iter().position(|h| h.unpack().freq == f);
        let mut hit = previous.map_or(Hit { freq: f, peak: live.rssi, ..Hit::EMPTY }, |i| self.hits[i].unpack());
        hit.count = hit.count.saturating_add(1);
        hit.peak = hit.peak.max(live.rssi);
        if live.heard_tone != 0 {
            hit.tone = live.heard_tone;
        }
        self.hits[..=previous.unwrap_or(CAP - 1)].rotate_right(1);
        self.hits[0] = PackedHit::pack(hit);
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Source {
    Observed,
    Imported,
    Inferred,
}

crate::screens::shared::mix_enum!(Source);

impl Source {
    pub fn label(self) -> &'static [u8] {
        match self {
            Self::Observed => b"Observed",
            Self::Imported => b"Imported",
            Self::Inferred => b"Inferred",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Candidate {
    pub rx: Freq10,
    pub tx: Freq10,
    pub tone: u16,
    pub source: Source,
}

crate::screens::shared::mix_fields!(Candidate { rx, tx, tone, source });

impl Candidate {
    fn from_channel(c: Channel) -> Self {
        let mut cfg = c.cfg;
        cfg.reverse = false;
        Self {
            rx: c.rx,
            tx: cfg.tx_of(c.rx),
            tone: cfg.tx_tone,
            source: if c.flags & FLAG_IMPORTED != 0 { Source::Imported } else { Source::Observed },
        }
    }

    pub fn accept(self, mut cfg: SlotCfg) -> SlotCfg {
        cfg.offset = (i64::from(self.tx) - i64::from(self.rx)) as i32;
        cfg.split = false;
        cfg.reverse = false;
        cfg.tx_tone = self.tone;
        cfg
    }
}

/// Prefer a matching programmed memory over an imported duplicate. Only consider in-range repeater pairs.
pub fn candidate(store: &impl ChannelStore, rx: Freq10, usual: i32) -> Option<Candidate> {
    let mut imported = None;
    for i in (0..crate::chan::MAX_CHANNELS).filter(|&i| store.zone_of(i).is_some()) {
        let Some(c) = store.get(i).filter(|c| c.rx == rx) else { continue };
        let x = Candidate::from_channel(c);
        if !valid_pair(x.rx, x.tx) {
            continue;
        }
        if x.source == Source::Observed {
            return Some(x);
        }
        imported.get_or_insert(x);
    }
    imported.or_else(|| {
        let tx = u32::try_from(i64::from(rx) + i64::from(usual)).ok()?;
        valid_pair(rx, tx).then_some(Candidate { rx, tx, tone: 0, source: Source::Inferred })
    })
}

fn valid_pair(rx: Freq10, tx: Freq10) -> bool {
    rx != tx
        && ferrite_core::freq::receivable(tx)
        && ferrite_core::txplan::relay_ok(rx, tx)
}

#[cfg(test)]
mod tests;
