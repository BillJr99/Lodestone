//! The local ownership descriptor and the scoped Nearby Link record.

use crate::chan::{Channel, MAX_CHANNELS, NO_ZONE};
use crate::slot::SlotCfg;
use ferrite_core::freq::Freq10;
use ferrite_core::link::nearby::RECORD_LEN;
use ferrite_core::txplan::{self, Region};

/// An in-memory flag set by the store for channels it knows are managed.
pub const FLAG_MANAGED: u8 = 0x10;

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum NearbyOwnership {
    #[default]
    Free,
    Owned { indices: [u16; 5], generation: u32 },
    Indeterminate,
}

impl NearbyOwnership {
    pub fn protects(self, index: u16) -> bool {
        match self {
            Self::Free => false,
            Self::Owned { indices, .. } => indices.contains(&index),
            Self::Indeterminate => true,
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct NearbyRecord {
    pub rx: Freq10,
    pub tx: Freq10,
    pub mode: u8,
    pub rx_tone: u16,
    pub tx_tone: u16,
    pub name: [u8; 16],
}

impl NearbyRecord {
    pub fn decode(bytes: &[u8]) -> Option<Self> {
        let bytes: &[u8; RECORD_LEN] = bytes.try_into().ok()?;
        let name = bytes[13..].try_into().ok()?;
        let this = Self {
            rx: u32::from_le_bytes(bytes[..4].try_into().ok()?),
            tx: u32::from_le_bytes(bytes[4..8].try_into().ok()?),
            mode: bytes[8],
            rx_tone: u16::from_le_bytes(bytes[9..11].try_into().ok()?),
            tx_tone: u16::from_le_bytes(bytes[11..13].try_into().ok()?),
            name,
        };
        this.channel(0).map(|_| this)
    }

    pub fn encode(self) -> [u8; RECORD_LEN] {
        let mut bytes = [0; RECORD_LEN];
        bytes[..4].copy_from_slice(&self.rx.to_le_bytes());
        bytes[4..8].copy_from_slice(&self.tx.to_le_bytes());
        bytes[8] = self.mode;
        bytes[9..11].copy_from_slice(&self.rx_tone.to_le_bytes());
        bytes[11..13].copy_from_slice(&self.tx_tone.to_le_bytes());
        bytes[13..].copy_from_slice(&self.name);
        bytes
    }

    pub fn channel(self, index: u16) -> Option<Channel> {
        let tone = |t| t == 0 || (600..=2600).contains(&t);
        let name = &self.name[..self.name.iter().position(|&b| b == 0).unwrap_or(16)];
        if index >= MAX_CHANNELS || !txplan::nearby_pair(self.rx, self.tx, self.mode, Region::Us)
            || !tone(self.rx_tone) || !tone(self.tx_tone)
            || name.is_empty() || name.last() == Some(&b' ')
            || !name.iter().all(|b| (b' '..=b'~').contains(b))
            || self.name[name.len()..].iter().any(|&b| b != 0)
        {
            return None;
        }
        let offset = i32::try_from(i64::from(self.tx) - i64::from(self.rx)).ok()?;
        let cfg = SlotCfg {
            mode: self.mode,
            narrow: self.mode == 1,
            offset,
            rx_tone: self.rx_tone,
            tx_tone: self.tx_tone,
            busy: 1,
            ..SlotCfg::default()
        };
        (cfg.tx_of(self.rx) == self.tx && cfg.rx_of(self.rx) == self.rx).then_some(Channel {
            num: index,
            zone: NO_ZONE,
            rx: self.rx,
            name: self.name,
            cfg,
            // The ordinary scanner must not lose managed provenance when it requests a stop.
            flags: FLAG_MANAGED | crate::chan::FLAG_SKIP | crate::chan::FLAG_HIDDEN | crate::chan::FLAG_IMPORTED,
            tones: 9, // end tone and tail off
        })
    }

    pub fn from_channel(channel: Channel) -> Option<Self> {
        let this = Self {
            rx: channel.cfg.rx_of(channel.rx),
            tx: channel.cfg.tx_of(channel.rx),
            mode: channel.cfg.mode,
            rx_tone: channel.cfg.heard_tone(),
            tx_tone: channel.cfg.sent_tone(),
            name: channel.name,
        };
        (this.channel(channel.num) == Some(channel)).then_some(this)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nearby_rejects_disallowed_tx_record() {
        let mut name = [0; 16];
        name[..4].copy_from_slice(b"TEST");
        let valid = NearbyRecord { rx: 14_694_000, tx: 14_634_000, mode: 1, rx_tone: 885, tx_tone: 1000, name };
        let record = NearbyRecord::decode(&valid.encode()).unwrap();
        assert_eq!(record, valid);
        assert_eq!(NearbyRecord::from_channel(record.channel(3999).unwrap()), Some(valid));
        assert!(!txplan::nearby_pair(valid.rx, valid.tx, 1, Region::Canada));
        for invalid in [
            NearbyRecord { rx: 14_800_000, ..valid },
            NearbyRecord { tx: 14_800_000, ..valid },
            NearbyRecord { tx: 44_000_000, ..valid },
            NearbyRecord { tx: valid.rx, ..valid },
            NearbyRecord { mode: 2, ..valid },
            NearbyRecord { tx_tone: 0x8023, ..valid },
        ] {
            assert!(NearbyRecord::decode(&invalid.encode()).is_none());
        }
    }
}
