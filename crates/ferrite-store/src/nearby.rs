//! Nearby ownership is carried in both settings journals before it is advertised.

use crate::io::Flash;
use crate::settings::{self, Saved};
use crate::{Nor, Result};
use ferrite_app::chan::MAX_CHANNELS;
use ferrite_app::nearby::NearbyOwnership;

const MAGIC: [u8; 4] = *b"NBRY";
const VERSION: u8 = 1;
pub(crate) const LEN: usize = 20;

pub(crate) fn valid_indices(indices: [u16; 5]) -> bool {
    indices.iter().enumerate().all(|(i, &n)| n < MAX_CHANNELS && !indices[..i].contains(&n))
}

pub(crate) fn encode(indices: [u16; 5], generation: u32) -> [u8; LEN] {
    let mut bytes = [0; LEN];
    bytes[..4].copy_from_slice(&MAGIC);
    bytes[4] = VERSION;
    bytes[6..10].copy_from_slice(&generation.to_le_bytes());
    let (pairs, _) = bytes[10..].as_chunks_mut::<2>();
    for (pair, index) in pairs.iter_mut().zip(indices) {
        *pair = index.to_le_bytes();
    }
    bytes
}

fn decode(bytes: [u8; LEN]) -> NearbyOwnership {
    if bytes[..4] != MAGIC {
        return NearbyOwnership::Free;
    }
    let generation = u32::from_le_bytes([bytes[6], bytes[7], bytes[8], bytes[9]]);
    let indices = core::array::from_fn(|i| u16::from_le_bytes([bytes[10 + i * 2], bytes[11 + i * 2]]));
    if bytes[4] != VERSION || bytes[5] != 0 || generation == 0 || !valid_indices(indices) {
        return NearbyOwnership::Indeterminate;
    }
    NearbyOwnership::Owned { indices, generation }
}

fn read<N: Nor>(f: &Flash<N>, record: Option<Saved>) -> Result<Option<NearbyOwnership>> {
    let Some(record) = record else { return Ok(None) };
    if record.len < LEN as u32 {
        return Ok(Some(NearbyOwnership::Free));
    }
    let mut bytes = [0; LEN];
    f.raw_read(record.at + record.len - LEN as u32, &mut bytes)?;
    Ok(Some(decode(bytes)))
}

/// A proven legacy migration may be resumed unless a Nearby trailer is present.
pub(crate) fn ownership_during_update<N: Nor>(f: &Flash<N>, known_update: bool) -> Result<NearbyOwnership> {
    Ok(if !known_update || settings::has_trailer(f, MAGIC, LEN as u32)? {
        NearbyOwnership::Indeterminate
    } else {
        NearbyOwnership::Free
    })
}

pub(crate) fn ownership<N: Nor>(f: &Flash<N>) -> Result<NearbyOwnership> {
    use NearbyOwnership::*;
    let [left, right] = settings::latest_copies(f)?;
    Ok(match (read(f, left)?, read(f, right)?) {
        (Some(Owned { indices: a, generation: ga }), Some(Owned { indices: b, generation: gb }))
            if a == b && ga == gb => Owned { indices: a, generation: ga },
        (Some(Free) | None, Some(Free) | None) => {
            let config = ferrite_core::layout::SETTINGS;
            if settings::has_trailer(f, MAGIC, LEN as u32)?
                || left.is_none() && right.is_none() && !f.blank(config.start, config.end - config.start)?
            {
                Indeterminate
            } else {
                Free
            }
        }
        _ => Indeterminate,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn descriptor_requires_unique_indices_and_known_version() {
        let indices = [0, 1, 2, 3, MAX_CHANNELS - 1];
        assert!(matches!(decode(encode(indices, 1)), NearbyOwnership::Owned { indices: got, generation: 1 } if got == indices));
        assert!(matches!(decode(encode([0; 5], 1)), NearbyOwnership::Indeterminate));
        assert!(matches!(decode(encode(indices, 0)), NearbyOwnership::Indeterminate));
        let mut future = encode(indices, 1);
        future[4] += 1;
        assert!(matches!(decode(future), NearbyOwnership::Indeterminate));
    }
}
